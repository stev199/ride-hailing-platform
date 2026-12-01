package com.ridehailing.mesh.bridge

import com.ridehailing.mesh.app.GatewayRelayService
import com.ridehailing.mesh.app.GatewayResponse
import com.ridehailing.mesh.protocol.Envelope
import com.ridehailing.mesh.protocol.Codec
import com.ridehailing.mesh.protocol.DecodeResult
import com.ridehailing.mesh.protocol.MessageType
import com.ridehailing.mesh.routing.CancelHandle
import com.ridehailing.mesh.routing.Flooder
import com.ridehailing.mesh.routing.Jitter
import com.ridehailing.mesh.routing.NodeAddress
import com.ridehailing.mesh.routing.OriginRateLimiter
import com.ridehailing.mesh.routing.RealTime
import com.ridehailing.mesh.routing.SeenCache
import com.ridehailing.mesh.sim.Position
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * GATE 5 emulator cell (S5-C) host runner: the sim bridge + the relay hop +
 * the gateway node as ONE JVM process the CI job starts before the emulator
 * boots. The rider is the REAL app on the emulator (its MeshBridgeChannel
 * connects via adb reverse tcp:<port>); this process supplies the rest of the
 * topology:
 *
 *   emulator rider app --(adb reverse)--> [bridge :port]
 *                                          rider(0) - relay(40) - gw(90), range 60
 *                                          relay node (plain flood, no internet)
 *                                          gateway node (GatewayRelayService
 *                                            -> opaque HTTPS leg -> backend)
 *
 * The gateway's HTTPS leg posts {"gatewayId","envelope"} to the backend's
 * /v1/mesh/gateway (the wire contract MeshGatewayRoutes pins) and returns the
 * response envelope bytes for re-injection - the exact GatewayLink contract
 * the JVM GATE 5 proof (Gate5BridgeE2ETest) pins.
 *
 * Usage:
 *   --port 7300                bridge TCP port (the emulator connects here)
 *   --range 60                 radio range in meters (TopologyEngine)
 *   --loss 0.0                 link loss probability
 *   --nodes rider@0,relay@40,gw@90   static node positions (x meters)
 *   --gateway-url http://localhost:8080   backend base URL (HTTPS leg)
 *   --gateway-id 0909090909090909         gateway accounting id (hex, 8B)
 *
 * Prints "bridge ready" once the server socket is bound; the CI job waits for
 * that line (or a TCP connect) before adb reverse + am instrument.
 */
object BridgeMain {

    private fun ByteArray.hx(): String = joinToString("") { "%02x".format(it) }

    private fun String.unhex(): ByteArray {
        val clean = if (length % 2 == 1) "0$this" else this
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        return out
    }

    /** The gateway's HTTPS leg over java.net (no client deps - mesh-core is dependency-light). */
    private class HttpGatewayLink(private val baseUrl: String) : com.ridehailing.mesh.app.GatewayLink {
        override fun forward(requestEnvelopeBytes: ByteArray, gatewayId: ByteArray): GatewayResponse {
            val body = """{"gatewayId":"${gatewayId.hx()}",""" +
                """"envelope":"${Base64.getEncoder().encodeToString(requestEnvelopeBytes)}"}"""
            var conn: HttpURLConnection? = null
            return try {
                conn = (URL(baseUrl.removeSuffix("/") + "/v1/mesh/gateway").openConnection() as HttpURLConnection)
                    .apply {
                        requestMethod = "POST"
                        connectTimeout = 5_000
                        readTimeout = 15_000
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json")
                    }
                conn.outputStream.use { it.write(body.toByteArray()) }
                val text = try {
                    conn.inputStream.bufferedReader().use { it.readText() }
                } catch (_: Exception) {
                    conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                }
                if (conn.responseCode !in 200..299) return GatewayResponse.Rejected
                // {"status":"ok","quote":"<b64 envelope>"} | {"status":"rejected"...} | {"status":"accepted"}
                val status = Regex("\"status\":\"([^\"]+)\"").find(text)?.groupValues?.get(1)
                    ?: return GatewayResponse.Rejected
                when (status) {
                    "ok" -> {
                        val quote = Regex("\"quote\":\"([^\"]+)\"").find(text)?.groupValues?.get(1)
                            ?: return GatewayResponse.NoResponse
                        GatewayResponse.Payload(Base64.getDecoder().decode(quote))
                    }
                    "accepted" -> GatewayResponse.NoResponse
                    else -> GatewayResponse.Rejected
                }
            } catch (_: Exception) {
                GatewayResponse.Rejected
            } finally {
                conn?.disconnect()
            }
        }
    }

    /** Host-side flood node (relay + gateway roles share the mechanics). */
    private class HostNode(
        private val nodeId: String,
        private val transport: BridgeMeshTransport,
        jitterSeed: Long,
        private val onAppEnvelope: (Envelope) -> Unit = {},
    ) {
        private val seen = SeenCache()
        private val flooder = Flooder(seen, OriginRateLimiter(), Flooder.Config(), RealTime.clock, Jitter(jitterSeed))
        private val pending = ConcurrentHashMap<SeenCache.Key, CancelHandle>()
        private val originId = ByteArray(8).also { java.util.concurrent.ThreadLocalRandom.current().nextBytes(it) }

        fun start() {
            transport.start(object : com.ridehailing.mesh.transport.MeshTransport.Listener {
                override fun onEnvelopeReceived(envelope: Envelope, from: NodeAddress) {
                    handle(envelope)
                }
            })
        }

        fun stop() {
            transport.stop()
            pending.keys.forEach { pending.remove(it)?.cancel() }
            pending.clear()
        }

        fun originate(env: Envelope) {
            seen.see(SeenCache.Key(env.originId, env.msgId), RealTime.clock.nowMs())
            transport.broadcast(env)
        }

        private fun handle(envelope: Envelope) {
            val key = SeenCache.Key(envelope.originId, envelope.msgId)
            val alreadySeen = seen.seen(key, RealTime.clock.nowMs())
            if (!alreadySeen) onAppEnvelope(envelope)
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

    fun main(args: Array<String>) {
        var port = 7300
        var range = 60.0
        var loss = 0.0
        var nodes: List<Pair<String, Double>> = listOf("rider@0.0", "relay@40.0", "gw@90.0").map { spec ->
            val parts = spec.split("@")
            parts[0] to parts[1].toDouble()
        }
        var gatewayUrl = "http://localhost:8080"
        var gatewayId = "0909090909090909"
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--port" -> port = args[++i].toInt()
                "--range" -> range = args[++i].toDouble()
                "--loss" -> loss = args[++i].toDouble()
                "--nodes" -> nodes = args[++i].split(",").mapNotNull { spec ->
                    val parts = spec.split("@")
                    if (parts.size == 2) parts[0] to parts[1].toDouble() else null
                }
                "--gateway-url" -> gatewayUrl = args[++i]
                "--gateway-id" -> gatewayId = args[++i]
                else -> System.err.println("unknown arg ${args[i]}")
            }
            i++
        }

        val engine = TopologyEngine(seed = 11, rangeMeters = range, lossProbability = loss)
        val startSec = System.currentTimeMillis() / 1000.0
        val server = SimBridgeServer(engine, port = port, clock = { (System.currentTimeMillis() / 1000.0) - startSec })
        println("bridge ready on :${server.boundPort} range=$range loss=$loss nodes=${nodes.joinToString()}")

        // The gateway node = the LAST entry; relay hops = the middle entries; the
        // RIDER = the FIRST entry (position only - the rider is the emulator app,
        // its MeshBridgeChannel connects with the SAME nodeId via adb reverse).
        // The engine delivers only to nodes it can place: every entry needs a
        // position even when no host process runs for it.
        val gwSpec = nodes.last()
        val relaySpecs = nodes.dropLast(1).filter { it.first != nodes.first().first }
        val gwId = gatewayId.unhex()
        var gatewayRelay: GatewayRelayService? = null

        engine.addStatic(nodes.first().first, Position(nodes.first().second, 0.0))
        engine.addStatic(gwSpec.first, Position(gwSpec.second, 0.0))

        val gwNode = HostNode(gwSpec.first, BridgeMeshTransport(gwSpec.first, "127.0.0.1", server.boundPort), 42L) { env ->
            gatewayRelay?.onEnvelope(env)
        }
        gatewayRelay = GatewayRelayService(
            gatewayId = gwId,
            identity = com.ridehailing.mesh.crypto.MeshCrypto.newIdentity(),
            link = HttpGatewayLink(gatewayUrl),
            forwardIntoMesh = { wrapped -> gwNode.originate(wrapped) },
            clock = { (System.currentTimeMillis() / 1000).toInt() },
        )
        engine.addStatic(gwSpec.first, Position(gwSpec.second, 0.0))
        gwNode.start()
        println("gateway node up: id=${gwId.hx()} -> $gatewayUrl")

        // Relay hops: plain flood, NO gateway handling (the spec's relay rider).
        val relayNodes = relaySpecs.map { spec ->
            engine.addStatic(spec.first, Position(spec.second, 0.0))
            HostNode(spec.first, BridgeMeshTransport(spec.first, "127.0.0.1", server.boundPort), 7L).also { it.start() }
        }
        println("relay nodes up: ${relaySpecs.map { it.first }}")

        // The rider is the emulator app (connects via adb reverse); no host node for it.
        Runtime.getRuntime().addShutdownHook(Thread {
            gwNode.stop()
            relayNodes.forEach { it.stop() }
            server.close()
        })
        // Run until killed (CI stops the process after the cell).
        while (true) Thread.sleep(1_000)
    }
}

fun main(args: Array<String>) = BridgeMain.main(args)
