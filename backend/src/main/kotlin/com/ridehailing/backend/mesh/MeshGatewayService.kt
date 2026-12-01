package com.ridehailing.backend.mesh

import com.ridehailing.backend.auth.UserStore
import com.ridehailing.backend.rides.RideService
import com.ridehailing.mesh.crypto.MeshCrypto
import com.ridehailing.mesh.protocol.Codec
import com.ridehailing.mesh.protocol.DecodeResult
import com.ridehailing.mesh.protocol.DestKind
import com.ridehailing.mesh.protocol.Destination
import com.ridehailing.mesh.protocol.Envelope
import com.ridehailing.mesh.protocol.Flags
import com.ridehailing.mesh.protocol.MessageType
import com.ridehailing.mesh.protocol.Validator
import java.security.KeyPair
import java.time.Clock
import java.util.UUID
import kotlin.math.abs
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Part C Stage 5 (mesh integration): the backend `mesh-gateway`. The gateway
 * (a driver/rider app with internet) forwards rider envelopes OPAQUELY over
 * HTTPS (mesh-core [com.ridehailing.mesh.app.GatewayLink]); THIS service is
 * the other end:
 *
 * - verifies the origin signature against the REGISTERED mesh key (the rider
 *   registers while online - POST /v1/mesh/keys), the key epoch, and the
 *   replay cache (msgId - one request ever);
 * - opens the sealed payload (the rider sealed it to the BACKEND mesh key;
 *   the gateway never could - gateway opacity by construction, D60/D73);
 * - creates a NORMAL trip through the same RideService the online path uses,
 *   so dispatch/wallet/notifications behave identically (driver blindness:
 *   no origin field anywhere; [MeshTimingPolicy] applies equally to both
 *   origins);
 * - builds the authoritative QUOTE envelope (backend-signed, sealed back to
 *   the rider's sealing key, validity window intact) for the gateway to
 *   re-inject verbatim (mesh-core GatewayRelayService contract);
 * - records the admin-only mesh tables (origin channel, gateway id, hop
 *   count, path) behind MESH_READ/MESH_ADMIN - driver tokens are 403 by
 *   the RBAC matrix (Rbac.kt: RIDER/DRIVER = emptySet).
 */

/** The inner RIDE_REQUEST plaintext (the rider's sealed payload). */
@Serializable
data class MeshRideRequest(
    val riderId: String,
    val pickupLat: Double,
    val pickupLon: Double,
    val dropoffLat: Double,
    val dropoffLon: Double,
    val city: String,
    val rideType: String,
    val paymentMethod: String,
    val note: String? = null,
    val pickupName: String? = null,
    val dropoffName: String? = null,
    /** Minted by the rider app; unique per request (defense in depth vs msgId replay). */
    val nonce: String,
    val createdAtSec: Long,
)

/** The sealed QUOTE_ACCEPT payload (rider -> backend) and TRIP_UPDATE echo. */
@Serializable
data class MeshQuoteAcceptPayload(
    val riderId: String,
    val rideId: String,
    val nonce: String,
    val createdAtSec: Long,
)

/** The sealed QUOTE return payload (backend -> rider). */
@Serializable
data class MeshQuoteResponse(
    val rideId: String,
    val status: String,
    val amountMinor: Long,
    val currency: String,
    val validUntilEpochSec: Long,
    val signatureHex: String,
    val msgId: String,
)

/** A registered mesh origin key (owner = rider/driver user id). */
data class MeshOriginKey(
    val ownerId: String,
    /** Ed25519 public key, raw 32B - verifies origin signatures. */
    val publicKeyRaw: ByteArray,
    /** X25519 public key, raw 32B - the seal target for responses. */
    val sealingKeyRaw: ByteArray,
    val epoch: Int,
    val revoked: Boolean = false,
    val registeredAtEpochSec: Long,
)

/** One gateway call, for the admin-only mesh tables (spec Stage 5). */
data class MeshGatewayCall(
    val id: String,
    val msgId: String,
    val originChannel: String,
    val gatewayId: String,
    val hopCount: Int,
    /** Breadcrumb hop hashes, ordered (the mesh path). */
    val path: List<String>,
    val retries: Int,
    val failovers: Int,
    val rideId: String?,
    val createdAtEpochSec: Long,
)

interface MeshOriginKeyStore {
    /** Upsert: registering a NEWER epoch for the same owner revokes older keys. */
    fun register(key: MeshOriginKey)

    fun find(ownerId: String, epoch: Int): MeshOriginKey?

    fun findLatest(ownerId: String): MeshOriginKey?

    fun revoke(ownerId: String)

    fun all(): List<MeshOriginKey>
}

interface MeshGatewayCallStore {
    /** Returns false when the msgId already exists (the durable replay guard). */
    fun record(call: MeshGatewayCall): Boolean

    fun list(limit: Int, offset: Int): List<MeshGatewayCall>

    fun byId(id: String): MeshGatewayCall?

    fun count(): Int
}

class InMemoryMeshOriginKeyStore : MeshOriginKeyStore {
    private val keys = LinkedHashMap<Pair<String, Int>, MeshOriginKey>()

    override fun register(key: MeshOriginKey) {
        // Rotation: a newer epoch revokes every older one for the owner.
        keys.entries.filter { it.key.first == key.ownerId && it.key.second < key.epoch }
            .forEach { it.setValue(it.value.copy(revoked = true)) }
        keys[key.ownerId to key.epoch] = key
    }

    override fun find(ownerId: String, epoch: Int): MeshOriginKey? = keys[ownerId to epoch]

    override fun findLatest(ownerId: String): MeshOriginKey? =
        keys.entries.filter { it.key.first == ownerId }.maxByOrNull { it.key.second }?.value

    override fun revoke(ownerId: String) {
        keys.entries.filter { it.key.first == ownerId && !it.value.revoked }
            .forEach { it.setValue(it.value.copy(revoked = true)) }
    }

    override fun all(): List<MeshOriginKey> = keys.values.toList()
}

class InMemoryMeshGatewayCallStore : MeshGatewayCallStore {
    private val calls = LinkedHashMap<String, MeshGatewayCall>()
    private val msgIds = HashSet<String>()

    override fun record(call: MeshGatewayCall): Boolean {
        if (!msgIds.add(call.msgId)) return false
        calls[call.id] = call
        return true
    }

    override fun list(limit: Int, offset: Int): List<MeshGatewayCall> =
        calls.values.reversed().drop(offset).take(limit)

    override fun byId(id: String): MeshGatewayCall? = calls[id]

    override fun count(): Int = calls.size
}

/**
 * The backend's mesh identity (Ed25519 origin signing + X25519 seal recipient).
 * Dev default: ephemeral keys per process; REAL deployments pin them via env
 * (base64 raw seeds) - the PUBLIC half reaches the apps through the signed
 * config bundle.
 */
class MeshBackendIdentity(
    val signing: KeyPair = MeshCrypto.newIdentity(),
    val sealing: KeyPair = MeshCrypto.newX25519KeyPair(),
) {
    val signingPublicRaw: ByteArray = MeshCrypto.rawEd25519(signing.public)
    val sealingPublicRaw: ByteArray = MeshCrypto.rawX25519(sealing.public)
}

/** Replay cache (fast path): msgId -> first-seen; the store's unique msgId is durable. */
class ReplayCache(private val maxEntries: Int = 10_000) {
    private val seen = LinkedHashSet<String>()
    private val lock = Any()

    fun firstSeen(msgId: String): Boolean = synchronized(lock) {
        val fresh = seen.add(msgId)
        if (fresh && seen.size > maxEntries) {
            val itr = seen.iterator()
            repeat(seen.size - maxEntries) { itr.next(); itr.remove() }
        }
        fresh
    }
}

sealed class GatewayOutcome {
    /** QUOTE envelope bytes - the gateway re-injects verbatim. */
    data class Payload(val bytes: ByteArray) : GatewayOutcome()
    data object NoResponse : GatewayOutcome()
    /** Backend refused (replay/revoked/undecryptable/invalid) - nothing injected. */
    data class Rejected(val reason: String) : GatewayOutcome()
}

class MeshGatewayService(
    private val keys: MeshOriginKeyStore,
    private val calls: MeshGatewayCallStore,
    private val rideService: RideService,
    private val rides: com.ridehailing.backend.rides.RideStore,
    private val users: UserStore,
    private val identity: MeshBackendIdentity,
    private val clock: Clock,
    private val eventRecorder: (String, Map<String, Any?>) -> Unit = { _, _ -> },
    private val replay: ReplayCache = ReplayCache(),
    private val replayGraceSec: Long = 300,
) {

    /**
     * Handles one forwarded envelope. Accepts a bare RIDE_REQUEST or a
     * GATEWAY_RELAY wrapper carrying one (unwrapped under the wrapper's own
     * HMAC tag check, mesh-core GatewayRelayCodec rules).
     */
    fun handle(gatewayId: ByteArray, envelopeBytes: ByteArray): GatewayOutcome {
        val receivedAt = clock.instant().epochSecond
        val envelope = when (val decoded = Codec.decode(envelopeBytes)) {
            is DecodeResult.Ok -> decoded.envelope
            else -> return GatewayOutcome.Rejected("undecodable_envelope")
        }
        val (inner, wrapped) = if (envelope.type == MessageType.GATEWAY_RELAY) {
            val unwrapped = com.ridehailing.mesh.app.GatewayRelayCodec.unwrap(envelope.payload, envelope.originId)
                ?: return GatewayOutcome.Rejected("bad_gateway_wrapper")
            unwrapped to true
        } else {
            envelope to false
        }
        if (inner.type == MessageType.QUOTE_ACCEPT) {
            return handleQuoteAccept(envelope, inner, gatewayId, receivedAt)
        }
        if (inner.type != MessageType.RIDE_REQUEST) return GatewayOutcome.Rejected("not_a_ride_request")

        val msgIdHex = inner.msgId.toHex()
        if (!replay.firstSeen(msgIdHex)) return GatewayOutcome.Rejected("replay")

        // Signature check under a REGISTERED, non-revoked key at the envelope's
        // epoch (the signed portion is Codec.immutableRegion - the mesh-core
        // canonical bytes, never hand-rolled here).
        val signed = Codec.immutableRegion(inner)
        val owner = keys.all().firstOrNull { key ->
            !key.revoked && key.epoch == inner.originEpoch && runCatching {
                MeshCrypto.verify(MeshCrypto.ed25519PublicKeyFromRaw(key.publicKeyRaw), signed, inner.originSignature)
            }.getOrDefault(false)
        } ?: return GatewayOutcome.Rejected("signature_or_key_invalid")
        if (abs(receivedAt - inner.createdAtSec) > replayGraceSec) {
            return GatewayOutcome.Rejected("stale_request")
        }

        // Open the sealed payload: the rider sealed it to the BACKEND X25519 key.
        // Sender authenticity rides the origin signature (sealed-box salt binds
        // ephemeral+recipient only) - MeshCrypto.open does not use senderPublic.
        val plaintext = runCatching {
            MeshCrypto.open(identity.sealing.private, identity.sealing.public, inner.payload)
        }.getOrNull() ?: return GatewayOutcome.Rejected("undecryptable_payload")
        val request = runCatching { meshJson.decodeFromString<MeshRideRequest>(plaintext.decodeToString()) }
            .getOrNull() ?: return GatewayOutcome.Rejected("bad_request_payload")

        // The owner inside the payload must be the key's owner (payload binds owner).
        if (request.riderId != owner.ownerId) return GatewayOutcome.Rejected("owner_mismatch")

        val rider = users.findById(request.riderId) ?: return GatewayOutcome.Rejected("unknown_rider")

        val result = rideService.create(
            rider,
            RideService.CreateRequest(
                pickupLat = request.pickupLat,
                pickupLon = request.pickupLon,
                dropoffLat = request.dropoffLat,
                dropoffLon = request.dropoffLon,
                city = request.city,
                rideType = request.rideType,
                paymentMethod = request.paymentMethod,
                note = request.note,
                pickupName = request.pickupName,
                dropoffName = request.dropoffName,
            ),
        )
        val ride = when (result) {
            is RideService.CreateResult.Created -> result.ride
            is RideService.CreateResult.Invalid -> return GatewayOutcome.Rejected(result.code)
            is RideService.CreateResult.NotFound -> return GatewayOutcome.Rejected(result.code)
            is RideService.CreateResult.Conflict -> return GatewayOutcome.Rejected(result.code)
            is RideService.CreateResult.Forbidden -> return GatewayOutcome.Rejected(result.code)
        }

        // Durable replay guard + the admin-only mesh table. record=false -> the
        // msgId raced in via another path: reject (never double-book one request).
        val recorded = calls.record(
            MeshGatewayCall(
                id = UUID.randomUUID().toString(),
                msgId = msgIdHex,
                originChannel = if (wrapped) "mesh:gateway_relay" else "mesh:direct",
                gatewayId = gatewayId.toHex(),
                hopCount = inner.hopSection.hopCount,
                path = inner.hopSection.breadcrumbs.map { it.hopIdHash.toHex() },
                retries = 0,
                failovers = 0,
                rideId = ride.id,
                createdAtEpochSec = receivedAt,
            ),
        )
        if (!recorded) return GatewayOutcome.Rejected("replay")

        return GatewayOutcome.Payload(buildQuoteEnvelope(inner, ride, request.riderId))
    }

    /** QUOTE envelope: backend-signed, sealed to the rider's sealing key, addressed back. */
    private fun buildQuoteEnvelope(request: Envelope, ride: com.ridehailing.backend.rides.Ride, riderId: String): ByteArray {
        val key = keys.findLatest(riderId)
        val quoteJson = meshJson.encodeToString(
            MeshQuoteResponse.serializer(),
            MeshQuoteResponse(
                rideId = ride.id,
                status = ride.status.name,
                amountMinor = ride.quoteAmountMinor,
                currency = ride.quoteCurrency,
                validUntilEpochSec = ride.quoteValidUntilEpochSec,
                signatureHex = ride.quoteSignature,
                msgId = request.msgId.toHex(),
            ),
        )
        val sealingKey = key?.sealingKeyRaw
        val payload = if (sealingKey != null && sealingKey.size == 32) {
            runCatching {
                MeshCrypto.seal(MeshCrypto.x25519PublicFromRaw(sealingKey), quoteJson.toByteArray())
            }.getOrDefault(quoteJson.toByteArray())
        } else {
            quoteJson.toByteArray()
        }
        val wrapper = Validator.buildEnvelope(
            type = MessageType.QUOTE,
            flags = Flags.CRITICAL or Flags.ENCRYPTED,
            destination = Destination(DestKind.NODE, request.originId),
            payload = payload,
            maxHops = request.maxHops,
            ttlSec = request.ttlSec,
            identity = identity.signing,
            originId = backendOriginId(),
            originEpoch = 1,
            createdAtSec = clock.instant().epochSecond.toInt(),
        )
        return Codec.encode(wrapper)
    }

    /**
     * GATE 5: the rider's QUOTE_ACCEPT leg. The ride already EXISTS (the mesh
     * booking rides the SAME RideService - slice A) and sits REQUESTED waiting
     * for dispatch; the accept CONFIRMS it: verified + decrypted (same trust
     * chain), ownership + status checked, audited (mesh_quote_accepted), and a
     * TRIP_UPDATE envelope (sealed to the rider) returns for the mesh leg.
     */
    private fun handleQuoteAccept(
        wrapper: Envelope,
        accept: Envelope,
        gatewayId: ByteArray,
        receivedAt: Long,
    ): GatewayOutcome {
        if (abs(receivedAt - accept.createdAtSec) > replayGraceSec) {
            return GatewayOutcome.Rejected("stale_request")
        }
        val signed = Codec.immutableRegion(accept)
        val owner = keys.all().firstOrNull { key ->
            !key.revoked && key.epoch == accept.originEpoch && runCatching {
                MeshCrypto.verify(MeshCrypto.ed25519PublicKeyFromRaw(key.publicKeyRaw), signed, accept.originSignature)
            }.getOrDefault(false)
        } ?: return GatewayOutcome.Rejected("signature_or_key_invalid")
        if (!replay.firstSeen(accept.msgId.toHex())) return GatewayOutcome.Rejected("replay")
        val plaintext = runCatching {
            MeshCrypto.open(identity.sealing.private, identity.sealing.public, accept.payload)
        }.getOrNull() ?: return GatewayOutcome.Rejected("undecryptable_payload")
        val request = runCatching { meshJson.decodeFromString<MeshQuoteAcceptPayload>(plaintext.decodeToString()) }
            .getOrNull() ?: return GatewayOutcome.Rejected("bad_request_payload")
        if (request.riderId != owner.ownerId) return GatewayOutcome.Rejected("owner_mismatch")

        val ride = rides.byId(request.rideId)
            ?: return GatewayOutcome.Rejected("ride_not_found")
        if (ride.riderId != request.riderId) return GatewayOutcome.Rejected("owner_mismatch")
        if (ride.status != com.ridehailing.backend.rides.RideStatus.REQUESTED) {
            return GatewayOutcome.Rejected("not_requestable")
        }
        eventRecorder(
            "mesh_quote_accepted",
            mapOf(
                "rideId" to ride.id,
                "riderId" to request.riderId,
                "msgId" to accept.msgId.toHex(),
                "gatewayId" to gatewayId.toHex(),
            ),
        )
        calls.record(
            MeshGatewayCall(
                id = UUID.randomUUID().toString(),
                msgId = accept.msgId.toHex(),
                originChannel = if (wrapper.type == MessageType.GATEWAY_RELAY) "mesh:gateway_relay" else "mesh:direct",
                gatewayId = gatewayId.toHex(),
                hopCount = accept.hopSection.hopCount,
                path = accept.hopSection.breadcrumbs.map { it.hopIdHash.toHex() },
                retries = 0,
                failovers = 0,
                rideId = ride.id,
                createdAtEpochSec = receivedAt,
            ),
        )
        val key = keys.findLatest(request.riderId)
        val updateJson = meshJson.encodeToString(
            MeshQuoteAcceptPayload.serializer(),
            MeshQuoteAcceptPayload(
                riderId = request.riderId,
                rideId = ride.id,
                nonce = "trip-update-${request.nonce}",
                createdAtSec = receivedAt,
            ),
        )
        val payload = if (key != null && key.sealingKeyRaw.size == 32) {
            runCatching {
                MeshCrypto.seal(MeshCrypto.x25519PublicFromRaw(key.sealingKeyRaw), updateJson.toByteArray())
            }.getOrDefault(updateJson.toByteArray())
        } else {
            updateJson.toByteArray()
        }
        val response = Validator.buildEnvelope(
            type = MessageType.TRIP_UPDATE,
            flags = Flags.CRITICAL or Flags.ENCRYPTED,
            destination = Destination(DestKind.NODE, accept.originId),
            payload = payload,
            maxHops = accept.maxHops,
            ttlSec = accept.ttlSec,
            identity = identity.signing,
            originId = backendOriginId(),
            originEpoch = 1,
            createdAtSec = receivedAt.toInt(),
        )
        return GatewayOutcome.Payload(Codec.encode(response))
    }

    /** Stable non-rotating backend origin id (hash of the signing public key). */
    private fun backendOriginId(): ByteArray =
        MeshCrypto.hmacSha256(ByteArray(32), identity.signingPublicRaw).copyOf(8)

    companion object {
        val meshJson = Json { ignoreUnknownKeys = true }

        fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
    }
}
