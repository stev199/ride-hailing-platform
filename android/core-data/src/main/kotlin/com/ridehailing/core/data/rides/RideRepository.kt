package com.ridehailing.core.data.rides

import androidx.room.withTransaction
import com.ridehailing.core.data.db.AppDatabase
import com.ridehailing.core.data.db.RideEntity
import com.ridehailing.core.data.db.RideStatus
import com.ridehailing.core.data.db.statusFromServer
import com.ridehailing.core.data.network.ApiClient
import com.ridehailing.core.data.network.ApiJson
import com.ridehailing.core.data.network.ApiRequestException
import com.ridehailing.core.data.network.CancelRequestDto
import com.ridehailing.core.data.network.DriverRideListDto
import com.ridehailing.core.data.network.FareEstimateRequestDto
import com.ridehailing.core.data.network.FareEstimateResponseDto
import com.ridehailing.core.data.network.RatingDto
import com.ridehailing.core.data.network.RatingRequestDto
import com.ridehailing.core.data.network.RatingSummaryDto
import com.ridehailing.core.data.network.ReportCategory
import com.ridehailing.core.data.network.ReportDto
import com.ridehailing.core.data.network.ReportRequestDto
import com.ridehailing.core.data.network.RideCreateRequestDto
import com.ridehailing.core.data.network.RideDto
import com.ridehailing.core.data.network.RideListDto
import com.ridehailing.core.data.outbox.OutboxRepository
import com.ridehailing.core.data.outbox.OutboxResult
import com.ridehailing.core.data.outbox.OutboxTransport
import com.ridehailing.core.data.network.AuthRepository
import com.ridehailing.core.data.pricing.CanonicalConfigDto
import com.ridehailing.core.data.pricing.CachedRoute
import com.ridehailing.core.data.pricing.FareBundleCache
import com.ridehailing.core.data.pricing.FareBundleFetcher
import com.ridehailing.core.data.pricing.FareEstimator
import com.ridehailing.core.data.pricing.FareMath
import com.ridehailing.core.data.pricing.OfflineEstimateOutcome
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.call.body
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import java.time.Clock
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Outbox types owned by the rides domain. */
object RideOutbox {
    const val TYPE_RIDE_CREATE = "ride_create"
    const val TYPE_RIDE_CANCEL = "ride_cancel"
}

/**
 * P4-4 outbox transport for the rides domain: implements the P2-1c seam against the
 * backend rides API (P4-2 contract). Idempotency note (OutboxTransport KDoc): POST
 * /v1/rides mints a NEW server ride per call - v1 accepts that a drained create row
 * is never retried after Accept/Reject (the drain marks it terminal either way);
 * cancel retries are absorbed server-side by the REQUESTED-only state machine (409).
 *
 * On [OutboxResult.Accepted] the transport backfills the LOCAL row (serverId + quote
 * fare/currency, or CANCELLED status) - the outbox itself never touches domain truth.
 */
@Singleton
class RidesOutboxTransport @Inject constructor(
    @ApiClient private val http: HttpClient,
    private val auth: AuthRepository,
    private val db: AppDatabase,
    private val clock: Clock,
) : OutboxTransport {

    private suspend fun bearer(): String? = auth.accessToken()?.let { "Bearer $it" }

    private suspend fun rideIdFor(entityId: String): String? =
        db.rideDao().byId(entityId)?.serverId

    private suspend fun backfillCreate(entityId: String, ride: RideDto) {
        db.withTransaction {
            val local = db.rideDao().byId(entityId) ?: return@withTransaction
            db.rideDao().upsert(
                local.copy(
                    serverId = ride.id,
                    status = statusFromServer(ride.status),
                    // P7-6: the CHARGE (quote minus promo discount) is the money truth.
                    fareMinor = ride.chargeAmountMinor.takeIf { it > 0 } ?: ride.quote.amountMinor,
                    currency = ride.quote.currency,
                    updatedAtMs = clock.millis(),
                ),
            )
        }
    }

    override suspend fun send(type: String, entityId: String, payloadJson: String): OutboxResult {
        val token = bearer() ?: return OutboxResult.Rejected("auth_required: not signed in")
        return when (type) {
            RideOutbox.TYPE_RIDE_CREATE -> {
                val request = try {
                    ApiJson.decodeFromString(RideCreateRequestDto.serializer(), payloadJson)
                } catch (_: Exception) {
                    return OutboxResult.Rejected("bad_payload: unreadable ride create payload")
                }
                val response = http.post("/v1/rides") {
                    header("Authorization", token)
                    contentType(ContentType.Application.Json)
                    setBody(request)
                }
                if (response.status.isSuccess()) {
                    val ride = response.body<RideDto>()
                    backfillCreate(entityId, ride)
                    OutboxResult.Accepted(ride.id)
                } else {
                    OutboxResult.Rejected(apiErrorText(response))
                }
            }
            RideOutbox.TYPE_RIDE_CANCEL -> {
                val serverId = rideIdFor(entityId)
                    ?: return OutboxResult.Rejected("no_server_id: ride never reached the backend")
                val response = http.post("/v1/rides/$serverId/cancel") {
                    header("Authorization", token)
                    contentType(ContentType.Application.Json)
                }
                if (response.status.isSuccess()) {
                    val ride = response.body<RideDto>()
                    db.rideDao().updateStatus(entityId, statusFromServer(ride.status), clock.millis())
                    OutboxResult.Accepted(ride.id)
                } else {
                    OutboxResult.Rejected(apiErrorText(response))
                }
            }
            else -> OutboxResult.Rejected("unknown_type: $type")
        }
    }

    private suspend fun apiErrorText(response: HttpResponse): String =
        try {
            val err = response.body<com.ridehailing.core.data.network.ApiErrorDto>()
            "${err.code}: ${err.message}"
        } catch (_: Exception) {
            "http_${response.status.value}"
        }
}

/** Draft the rider UI assembles before booking. */
data class RideDraft(
    val pickupLabel: String,
    val pickupLat: Double,
    val pickupLng: Double,
    val dropoffLabel: String,
    val dropoffLat: Double,
    val dropoffLng: Double,
    val city: String,
    val rideType: String,
    val paymentMethod: String = "CASH",
    val note: String? = null,
    /** P7-6: optional promo code (server validates; the charge is discounted). */
    val promoCode: String? = null,
)

sealed class EstimateOutcome {
    /** Live server estimate (OSRM route when up). */
    data class Online(val response: FareEstimateResponseDto) : EstimateOutcome()
    /** Offline estimate from the cached signed bundle (+ cached route or straight-line). */
    data class Offline(val result: com.ridehailing.core.data.pricing.OfflineEstimateResult) : EstimateOutcome()
    /** No config cached and the server refused/absent - the verbatim error surfaces. */
    data class Unavailable(val error: String) : EstimateOutcome()
}

/**
 * P4-4 rides repository - the single booking entry point for the UI.
 *
 * Offline-first write path (spec: local truth first): book() writes the local
 * REQUESTED ride, enqueues the outbox row, then drains immediately - online gives a
 * server ack (serverId + signed quote backfilled), offline leaves the row PENDING for
 * the next drain (app start / connectivity regained, Phase 5 WorkManager).
 *
 * Estimates prefer the LIVE server math (OSRM + surge-when-known) and cache the route;
 * any failure falls back to the P4-3 on-device estimator (cached route -> calibrated
 * straight-line). The fare bundle refreshes opportunistically on every estimate.
 */
@Singleton
class RideRepository @Inject constructor(
    private val dao: com.ridehailing.core.data.db.RideDao,
    private val outbox: OutboxRepository,
    private val auth: AuthRepository,
    @ApiClient private val http: HttpClient,
    private val fareCache: FareBundleCache,
    private val bundleFetcher: FareBundleFetcher,
    private val estimator: FareEstimator,
    private val ridesTransport: RidesOutboxTransport,
    private val clock: Clock,
) {
    fun history(): kotlinx.coroutines.flow.Flow<List<RideEntity>> = dao.history()

    /**
     * P8-4: the rider's active (non-terminal) trips - the multi-trip list source.
     * Local truth (Room flow, re-emits on every write); call [refreshHistory]
     * to pull server-side transitions (driver accept, completion) into it first.
     */
    fun activeTrips(): kotlinx.coroutines.flow.Flow<List<RideEntity>> = dao.activeRides()

    /**
     * r49l: wipe every LOCAL ride row - the sign-out companion (SessionViewModel.logout).
     * Trip data is PER-USER: a shared device must never leak the previous user's active
     * trips into the next session's active-trips list. The sharded e2e caught exactly
     * that pollution: a sibling class's leftover ACCEPTED ride rendered in the fresh
     * activity's ActiveTripsCard, grew the bottom-anchored booking column and clipped
     * booking_pickup off-window ("exists, not displayed" - run 46495101941,
     * RiderLaunchInstrumentedTest). Also the honest privacy posture for real
     * shared-device riders: sign-out clears trip history from the device.
     */
    suspend fun clearLocalRides() {
        dao.clearAll()
    }

    fun observe(rideId: String): kotlinx.coroutines.flow.Flow<RideEntity?> = dao.observeById(rideId)

    /** BOOK: local write -> outbox enqueue -> immediate drain. Returns the local ride id. */
    suspend fun book(draft: RideDraft): String {
        val rideId = UUID.randomUUID().toString()
        val nowMs = clock.millis()
        dao.upsert(
            RideEntity(
                rideId = rideId,
                serverId = null,
                riderId = "",
                driverId = null,
                status = RideStatus.REQUESTED,
                pickupLabel = draft.pickupLabel,
                pickupLat = draft.pickupLat,
                pickupLng = draft.pickupLng,
                dropoffLabel = draft.dropoffLabel,
                dropoffLat = draft.dropoffLat,
                dropoffLng = draft.dropoffLng,
                fareMinor = null,
                currency = null,
                createdAtMs = nowMs,
                updatedAtMs = nowMs,
            ),
        )
        val payload = ApiJson.encodeToString(
            RideCreateRequestDto.serializer(),
            RideCreateRequestDto(
                pickupLat = draft.pickupLat,
                pickupLon = draft.pickupLng,
                dropoffLat = draft.dropoffLat,
                dropoffLon = draft.dropoffLng,
                city = draft.city,
                rideType = draft.rideType,
                paymentMethod = draft.paymentMethod,
                note = draft.note,
                pickupName = draft.pickupLabel,
                dropoffName = draft.dropoffLabel,
                promoCode = draft.promoCode,
            ),
        )
        outbox.enqueue(RideOutbox.TYPE_RIDE_CREATE, rideId, payload)
        outbox.drain(ridesTransport)
        return rideId
    }

    /**
     * CANCEL: online-only in v1 (server state machine owns the fee rules). P8-1: the
     * body is sent ONLY when a reason was picked ({"reason": "..."}); the legacy
     * no-body cancel stays byte-identical. Server errors surface VERBATIM
     * (cancel_not_allowed, cancel_reason_not_allowed, cancel_reason_too_long).
     */
    suspend fun cancel(rideId: String, reason: String? = null): Result<Unit> = runCatching {
        val local = dao.byId(rideId) ?: error("ride_not_found")
        val serverId = local.serverId ?: error("not_synced")
        val token = auth.accessToken() ?: error("auth_required")
        val response = http.post("/v1/rides/$serverId/cancel") {
            header("Authorization", "Bearer $token")
            contentType(ContentType.Application.Json)
            if (reason != null) setBody(CancelRequestDto(reason = reason))
        }
        if (!response.status.isSuccess()) {
            throw ApiRequestException(
                com.ridehailing.core.data.network.apiErrorFrom(response),
            )
        }
        val ride = response.body<RideDto>()
        dao.upsert(
            local.copy(status = statusFromServer(ride.status), updatedAtMs = clock.millis()),
        )
        Unit
    }

    /**
     * P8-1 cancellation section from the signed config bundle (WalletRepository
     * walletConfig pattern): best-effort refresh keeps it fresh while online; a
     * cached-older bundle without the section (or no bundle at all) yields null and
     * the UI falls back to honest generic fee text instead of guessing values.
     */
    suspend fun cancellationConfig(): com.ridehailing.core.data.network.DeviceCancellationConfig? {
        runCatching { bundleFetcher.refresh() } // never throws - offline stays offline
        val bundle = fareCache.bundle() ?: return null
        return try {
            ApiJson.decodeFromString(CanonicalConfigDto.serializer(), bundle.configJson).cancellation
        } catch (_: Exception) {
            null
        }
    }

    /**
     * ESTIMATE: server-first, offline fallback. Also caches the live route for the
     * offline estimator and refreshes the fare bundle (best-effort, never throws).
     */
    suspend fun estimate(
        pickupLat: Double,
        pickupLon: Double,
        dropoffLat: Double,
        dropoffLon: Double,
        city: String,
        rideType: String? = null,
    ): EstimateOutcome {
        bundleFetcher.refresh()
        val token = auth.accessToken()
        if (token != null) {
            try {
                val response = http.post("/v1/rides/estimate") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody(
                        FareEstimateRequestDto(pickupLat, pickupLon, dropoffLat, dropoffLon, city, rideType),
                    )
                }
                if (response.status.isSuccess()) {
                    val est = response.body<FareEstimateResponseDto>()
                    fareCache.saveRoute(
                        CachedRoute(
                            pickupLat = pickupLat, pickupLon = pickupLon,
                            dropoffLat = dropoffLat, dropoffLon = dropoffLon,
                            distanceMeters = est.distanceMeters,
                            durationSeconds = est.durationSeconds,
                            cachedAtEpochSec = clock.instant().epochSecond,
                        ),
                    )
                    return EstimateOutcome.Online(est)
                }
            } catch (_: Exception) {
                // fall through to offline
            }
        }
        val cachedRoute = fareCache.routeFor(pickupLat, pickupLon, dropoffLat, dropoffLon)
        val offline = estimator.estimate(
            pickupLat = pickupLat, pickupLon = pickupLon,
            dropoffLat = dropoffLat, dropoffLon = dropoffLon,
            city = city, rideType = rideType,
            cachedRoute = cachedRoute?.let {
                FareMath.RouteInput(it.distanceMeters, it.durationSeconds)
            },
        )
        return when (offline) {
            is OfflineEstimateOutcome.Ok -> EstimateOutcome.Offline(offline.result)
            is OfflineEstimateOutcome.NoConfig ->
                EstimateOutcome.Unavailable(offline.reason)
            is OfflineEstimateOutcome.UnknownCity -> EstimateOutcome.Unavailable("unknown_city: $city")
            is OfflineEstimateOutcome.UnknownRideType ->
                EstimateOutcome.Unavailable("unknown_ride_type: ${offline.rideType}")
        }
    }

    /** Full signed quote for the trip screen (online; null when unreachable/not synced). */
    suspend fun remoteRide(rideId: String): RideDto? {
        val local = dao.byId(rideId) ?: return null
        val serverId = local.serverId ?: return null
        val token = auth.accessToken() ?: return null
        return try {
            val response = http.get("/v1/rides/$serverId") {
                header("Authorization", "Bearer $token")
            }
            if (response.status == HttpStatusCode.OK) response.body<RideDto>() else null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * P8-2 ride detail by SERVER id (the driver flow has no local row - rides come
     * straight from the dispatch poll): same GET /v1/rides/{id} as [remoteRide], whose
     * additive myRating field carries the caller's own rating (null = not rated yet).
     */
    suspend fun remoteRideByServerId(serverId: String): RideDto? {
        val token = auth.accessToken() ?: return null
        return try {
            val response = http.get("/v1/rides/$serverId") {
                header("Authorization", "Bearer $token")
            }
            if (response.status == HttpStatusCode.OK) response.body<RideDto>() else null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * P8-2 RATE a COMPLETED ride (BOTH roles; the ratee is always the counterparty).
     * The rider flow passes the LOCAL ride id (serverId resolved exactly like cancel);
     * the driver flow passes the SERVER ride id straight from the dispatch poll - with
     * no local row the input is used as the server id. Driver ratings send tipMinor=0
     * (the server refuses driver tips with 400 invalid_tip). Errors surface VERBATIM
     * (already_rated / rating_not_allowed / invalid_stars / comment_too_long /
     * invalid_tip / not_your_ride, B-04 policy).
     */
    suspend fun rateRide(
        rideId: String,
        stars: Int,
        comment: String? = null,
        tipMinor: Long = 0,
    ): Result<RatingDto> = runCatching {
        val token = auth.accessToken() ?: error("auth_required")
        val serverId = dao.byId(rideId)?.serverId ?: rideId
        val response = http.post("/v1/rides/$serverId/rating") {
            header("Authorization", "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(RatingRequestDto(stars = stars, comment = comment, tipMinor = tipMinor))
        }
        if (!response.status.isSuccess()) {
            throw ApiRequestException(com.ridehailing.core.data.network.apiErrorFrom(response))
        }
        response.body<RatingDto>()
    }

    /**
     * P8-2 REPORT a ride (participant-only; any non-terminal or COMPLETED ride).
     * Server-id resolution as in [rateRide]; errors VERBATIM (report_not_allowed /
     * invalid_category / description_required / description_too_long / not_your_ride).
     */
    suspend fun reportRide(rideId: String, category: ReportCategory, description: String): Result<ReportDto> =
        runCatching {
            val token = auth.accessToken() ?: error("auth_required")
            val serverId = dao.byId(rideId)?.serverId ?: rideId
            val response = http.post("/v1/rides/$serverId/report") {
                header("Authorization", "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(ReportRequestDto(category = category, description = description))
            }
            if (!response.status.isSuccess()) {
                throw ApiRequestException(com.ridehailing.core.data.network.apiErrorFrom(response))
            }
            response.body<ReportDto>()
        }

    /** P8-2 public rating aggregate for a user (avg null when they have no ratings). */
    suspend fun ratingSummary(userId: String): Result<RatingSummaryDto> = runCatching {
        val token = auth.accessToken() ?: error("auth_required")
        val response = http.get("/v1/users/$userId/rating") {
            header("Authorization", "Bearer $token")
        }
        if (!response.status.isSuccess()) {
            throw ApiRequestException(com.ridehailing.core.data.network.apiErrorFrom(response))
        }
        response.body<RatingSummaryDto>()
    }

    /** Server history -> local store (keeps local ids, inserts unknown server rides). */
    suspend fun refreshHistory(limit: Int = 20) = remoteHistory(null, null, null, null, limit)

    /**
     * P9-5 filterable history sync (GET /v1/rides/history when ANY filter is set,
     * else the plain /v1/rides list): the rows upsert into Room by server id - the
     * local-first flow renders whatever the caller filters client-side. Silent on
     * failures (offline = local history stays as-is, the refreshHistory contract).
     */
    suspend fun remoteHistory(
        status: String? = null,
        type: String? = null,
        fromSec: Long? = null,
        toSec: Long? = null,
        limit: Int = 20,
    ) {
        val token = auth.accessToken() ?: return
        try {
            val path = if (status != null || type != null || fromSec != null || toSec != null) {
                val q = buildList {
                    if (status != null) add("status=$status")
                    if (type != null) add("type=$type")
                    if (fromSec != null) add("from=$fromSec")
                    if (toSec != null) add("to=$toSec")
                }.joinToString("&")
                "/v1/rides/history?$q&limit=$limit&offset=0"
            } else {
                "/v1/rides?limit=$limit&offset=0"
            }
            val response = http.get(path) {
                header("Authorization", "Bearer $token")
            }
            if (!response.status.isSuccess()) return
            val list = response.body<RideListDto>()
            val now = clock.millis()
            for (ride in list.rides) {
                upsertHistoryRow(
                    serverId = ride.id,
                    statusRaw = ride.status,
                    pickupName = ride.pickupName, pickupLat = ride.pickupLat, pickupLon = ride.pickupLon,
                    dropoffName = ride.dropoffName, dropoffLat = ride.dropoffLat, dropoffLon = ride.dropoffLon,
                    fareMinor = ride.quote.amountMinor, currency = ride.quote.currency,
                    createdAtEpochSec = ride.createdAtEpochSec, updatedAtEpochSec = ride.updatedAtEpochSec,
                    nowMs = now,
                )
            }
        } catch (_: Exception) {
            // offline - local history stays as-is
        }
    }

    /**
     * P9-5 filterable DRIVER history (r52f: the driver half of the r52a backend
     * slice - GET /v1/driver/rides/history, DriverRideListDto). The endpoint needs
     * no filter, so the unfiltered sync rides it too (unlike the rider side's
     * legacy /v1/rides list). Same upsert + silent-failure contract as
     * [remoteHistory]; rows land in the SAME Room store the driver app renders.
     */
    suspend fun driverRemoteHistory(
        status: String? = null,
        type: String? = null,
        fromSec: Long? = null,
        toSec: Long? = null,
        limit: Int = 20,
    ) {
        val token = auth.accessToken() ?: return
        try {
            val q = buildList {
                if (status != null) add("status=$status")
                if (type != null) add("type=$type")
                if (fromSec != null) add("from=$fromSec")
                if (toSec != null) add("to=$toSec")
                add("limit=$limit")
                add("offset=0")
            }.joinToString("&")
            val response = http.get("/v1/driver/rides/history?$q") {
                header("Authorization", "Bearer $token")
            }
            if (!response.status.isSuccess()) return
            val list = response.body<DriverRideListDto>()
            val now = clock.millis()
            for (ride in list.rides) {
                upsertHistoryRow(
                    serverId = ride.id,
                    statusRaw = ride.status,
                    pickupName = ride.pickupName, pickupLat = ride.pickupLat, pickupLon = ride.pickupLon,
                    dropoffName = ride.dropoffName, dropoffLat = ride.dropoffLat, dropoffLon = ride.dropoffLon,
                    fareMinor = ride.quote.amountMinor, currency = ride.quote.currency,
                    createdAtEpochSec = ride.createdAtEpochSec, updatedAtEpochSec = ride.updatedAtEpochSec,
                    nowMs = now,
                )
            }
        } catch (_: Exception) {
            // offline - local history stays as-is
        }
    }

    /** Shared P9-5 row mapper: a server ride summary (rider OR driver shape) -> Room upsert keeping local ids. */
    private suspend fun upsertHistoryRow(
        serverId: String,
        statusRaw: String,
        pickupName: String?,
        pickupLat: Double,
        pickupLon: Double,
        dropoffName: String?,
        dropoffLat: Double,
        dropoffLon: Double,
        fareMinor: Long,
        currency: String,
        createdAtEpochSec: Long,
        updatedAtEpochSec: Long,
        nowMs: Long,
    ) {
        val local = dao.byServerId(serverId)
        val rideId = local?.rideId ?: serverId
        dao.upsert(
            RideEntity(
                rideId = rideId,
                serverId = serverId,
                riderId = "",
                driverId = null,
                status = statusFromServer(statusRaw),
                pickupLabel = pickupName ?: "lat %.5f".format(pickupLat),
                pickupLat = pickupLat,
                pickupLng = pickupLon,
                dropoffLabel = dropoffName ?: "lat %.5f".format(dropoffLat),
                dropoffLat = dropoffLat,
                dropoffLng = dropoffLon,
                fareMinor = fareMinor,
                currency = currency,
                createdAtMs = createdAtEpochSec * 1000,
                updatedAtMs = maxOf(updatedAtEpochSec * 1000, if (local == null) nowMs else 0),
            ),
        )
    }

    /**
     * P9-5 receipt re-download (GET /v1/rides/{serverId}/receipt): participant-only,
     * COMPLETED-only on the server. Errors map to the wire code VERBATIM (the UI
     * renders them as-is); success returns the raw PDF bytes (the caller writes
     * them to a cache file and shares them - no storage permission needed for a
     * FileProvider share sheet).
     */
    sealed class ReceiptResult {
        data class Pdf(val bytes: ByteArray, val rideServerId: String) : ReceiptResult()
        data class Error(val status: Int, val code: String) : ReceiptResult()
    }

    suspend fun fetchReceipt(serverId: String): ReceiptResult {
        val token = auth.accessToken() ?: return ReceiptResult.Error(401, "auth_required")
        return try {
            val response = http.get("/v1/rides/$serverId/receipt") {
                header("Authorization", "Bearer $token")
            }
            when {
                response.status.isSuccess() -> ReceiptResult.Pdf(
                    bytes = response.body<ByteArray>(),
                    rideServerId = serverId,
                )
                else -> {
                    // Parse the documented Error body; fall back to a generic code.
                    val code = try {
                        response.body<com.ridehailing.core.data.network.ApiErrorDto>().code
                    } catch (_: Exception) {
                        "receipt_error"
                    }
                    ReceiptResult.Error(response.status.value, code)
                }
            }
        } catch (_: Exception) {
            ReceiptResult.Error(0, "network_error")
        }
    }
}
