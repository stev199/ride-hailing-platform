package com.ridehailing.mesh.android

import com.ridehailing.mesh.app.GatewayRelayCodec
import com.ridehailing.mesh.bridge.BridgeMeshTransport
import com.ridehailing.mesh.protocol.Codec
import com.ridehailing.mesh.protocol.DecodeResult
import com.ridehailing.mesh.protocol.Envelope
import com.ridehailing.mesh.protocol.MessageType
import com.ridehailing.mesh.routing.CancelHandle
import com.ridehailing.mesh.routing.Flooder
import com.ridehailing.mesh.routing.Jitter
import com.ridehailing.mesh.routing.NodeAddress
import com.ridehailing.mesh.routing.OriginRateLimiter
import com.ridehailing.mesh.routing.RealTime
import com.ridehailing.mesh.routing.SeenCache
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

/**
 * GATE 5 emulator cell (S5-C): the rider app as a REAL mesh node over the host
 * sim bridge. The HTTPS gateway leg (slice C-2) is the direct path; this
 * channel is the MESH path - the RIDE_REQUEST / QUOTE_ACCEPT envelopes leave
 * through [BridgeMeshTransport] (the same pure transport the gateway-driver
 * app embeds on real radios), flood over the simulated topology (forced relay
 * hop), and the QUOTE / TRIP_UPDATE envelopes come back the same way.
 *
 * What this class deliberately is NOT: a BLE stack. The RADIO is simulated
 * (the host bridge owns range/loss/latency - the honest X-06 boundary); the
 * PROTOCOL is real: real envelope bytes, real flood dedup (SeenCache/Flooder),
 * real GATEWAY_RELAY unwrap, real socket transport.
 *
 * The channel is transport-only: it carries OPAQUE envelope bytes both ways
 * and never sees keys or payloads (the ViewModel owns the codec - the same
 * trust chain serves both channels). GATEWAY_RELAY wrappers are unwrapped
 * HERE (the relay wrapper is a transport concern, mesh-core GatewayRelayCodec
 * rules) so the ViewModel parses clean QUOTE / TRIP_UPDATE envelopes.
 */
@Singleton
class MeshBridgeChannel @Inject constructor() {

    /** An unwrapped response envelope that came back over the mesh. */
    sealed class Incoming {
        abstract val envelopeBytes: ByteArray

        data class Quote(override val envelopeBytes: ByteArray) : Incoming()
        data class TripUpdate(override val envelopeBytes: ByteArray) : Incoming()
    }

    private val _incoming = MutableSharedFlow<Incoming>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val incoming: SharedFlow<Incoming> = _incoming.asSharedFlow()

    private val scope = CoroutineScope(Dispatchers.IO)

    @Volatile
    private var node: MeshNode? = null

    /** True while the app's mesh node is connected to the sim bridge. */
    val active: Boolean
        get() = node != null

    /**
     * Start the in-app node against the host sim bridge (emulator: 127.0.0.1
     * via adb reverse tcp:<port>). A second activation replaces the node
     * (idempotent for tests); [deactivate] returns the app to the HTTPS leg.
     */
    @Synchronized
    fun activate(host: String, port: Int, nodeId: String = "rider-" + java.util.UUID.randomUUID().toString().take(8)) {
        deactivate()
        val n = MeshNode(nodeId, host, port, scope, _incoming)
        n.start()
        node = n
    }

    @Synchronized
    fun deactivate() {
        node?.stop()
        node = null
    }

    /**
     * Originate one envelope onto the mesh (RIDE_REQUEST / QUOTE_ACCEPT built
     * by [MeshGatewayCodec]). Returns false when the channel is inactive or
     * the bytes do not decode (corrupt envelopes never enter the flood).
     *
     * THREADING HAZARD (run 46798022025): the flood is a SYNCHRONOUS TCP write
     * ([com.ridehailing.mesh.bridge.BridgeMeshTransport.broadcast] ->
     * SimBridgeFrames.writeFrame) on the CALLING thread - Android callers MUST
     * NOT invoke this from the main thread (NetworkOnMainThreadException is a
     * RuntimeException and propagates straight out of this call). The ViewModel
     * call sites wrap it in `withContext(Dispatchers.IO)`.
     */
    fun send(envelopeBytes: ByteArray): Boolean {
        val n = node ?: return false
        return n.originate(envelopeBytes)
    }

    /**
     * The in-app flood node - the app-side twin of the JVM GATE 5 proof's
     * BridgeNode (backend Gate5BridgeE2ETest): SeenCache dedup -> app delivery
     * (GATEWAY_RELAY unwrap -> QUOTE/TRIP_UPDATE) -> Flooder rebroadcast.
     */
    private class MeshNode(
        private val nodeId: String,
        host: String,
        port: Int,
        private val scope: CoroutineScope,
        val incoming: MutableSharedFlow<Incoming>,
    ) {
        private val transport = BridgeMeshTransport(nodeId, host, port)
        private val seen = SeenCache()
        private val flooder = Flooder(seen, OriginRateLimiter(), Flooder.Config(), RealTime.clock, Jitter(3L))
        private val pending = ConcurrentHashMap<SeenCache.Key, CancelHandle>()
        private val originId = ByteArray(8).also { java.util.concurrent.ThreadLocalRandom.current().nextBytes(it) }

        fun start() {
            transport.start(object : com.ridehailing.mesh.transport.MeshTransport.Listener {
                override fun onEnvelopeReceived(envelope: Envelope, from: NodeAddress) {
                    handle(envelope, from)
                }
            })
        }

        fun stop() {
            transport.stop()
            pending.keys.forEach { pending.remove(it)?.cancel() }
            pending.clear()
        }

        fun originate(envelopeBytes: ByteArray): Boolean {
            val env = when (val decoded = Codec.decode(envelopeBytes)) {
                is DecodeResult.Ok -> decoded.envelope
                else -> return false
            }
            seen.see(SeenCache.Key(env.originId, env.msgId), RealTime.clock.nowMs())
            transport.broadcast(env)
            return true
        }

        private fun handle(envelope: Envelope, from: NodeAddress) {
            val key = SeenCache.Key(envelope.originId, envelope.msgId)
            val alreadySeen = seen.seen(key, RealTime.clock.nowMs())
            if (!alreadySeen && envelope.type == MessageType.GATEWAY_RELAY) {
                val inner = GatewayRelayCodec.unwrap(envelope.payload, envelope.originId)
                if (inner != null) {
                    when (inner.type) {
                        MessageType.QUOTE -> scope.launch {
                            incoming.emit(Incoming.Quote(Codec.encode(inner)))
                        }
                        MessageType.TRIP_UPDATE -> scope.launch {
                            incoming.emit(Incoming.TripUpdate(Codec.encode(inner)))
                        }
                        else -> {}
                    }
                }
            }
            val isOriginSelf = envelope.originId.contentEquals(originId)
            when (val d = flooder.onReceive(envelope, isOriginSelf, neighborCount = 1)) {
                is Flooder.Decision.Rebroadcast -> if (!alreadySeen) {
                    pending[key] = RealTime.scheduler.schedule(d.delayMs) {
                        pending.remove(key)
                        transport.broadcast(envelope)
                    }
                }
                is Flooder.Decision.Suppress -> pending.remove(key)?.cancel()
                is Flooder.Decision.Drop -> {}
            }
        }
    }
}
