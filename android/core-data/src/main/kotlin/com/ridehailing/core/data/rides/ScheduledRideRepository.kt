package com.ridehailing.core.data.rides

import com.ridehailing.core.data.network.ApiClient
import com.ridehailing.core.data.network.ApiJson
import com.ridehailing.core.data.network.ApiRequestException
import com.ridehailing.core.data.network.DeviceSchedulingConfig
import com.ridehailing.core.data.network.ScheduledRideCreateRequestDto
import com.ridehailing.core.data.network.ScheduledRideDto
import com.ridehailing.core.data.network.ScheduledRideListDto
import com.ridehailing.core.data.network.ScheduledRescheduleRequestDto
import com.ridehailing.core.data.network.AuthRepository
import com.ridehailing.core.data.pricing.CanonicalConfigDto
import com.ridehailing.core.data.pricing.FareBundleCache
import com.ridehailing.core.data.pricing.FareBundleFetcher
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.call.body
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import javax.inject.Inject
import javax.inject.Singleton

/**
 * P8-3 scheduled-rides repository - the rider's booking-INTENT surface (create,
 * list, reschedule, cancel BEFORE dispatch). ONLINE-ONLY in v1 (honest scope note):
 * unlike booking, a scheduled intent has no local Room truth and no outbox row -
 * the server owns the record and the dispatch poller, so a queued offline schedule
 * would be unobservable until connectivity returns anyway; the UI states this and
 * surfaces server errors VERBATIM (scheduled_too_soon / scheduled_too_far /
 * unknown_city / scheduled_not_editable / scheduled_not_cancellable, B-04 policy).
 *
 * schedulingConfig() rides the signed config bundle exactly like the P8-1
 * cancellationConfig() (WalletRepository pattern): best-effort refresh, decode of
 * the bundle's `scheduling` section, null = older bundle / offline -> the UI falls
 * back to generic honest text instead of guessing window values.
 */
@Singleton
class ScheduledRideRepository @Inject constructor(
    private val auth: AuthRepository,
    @ApiClient private val http: HttpClient,
    private val fareCache: FareBundleCache,
    private val bundleFetcher: FareBundleFetcher,
) {
    /** SCHEDULE a future pickup (booking draft + pickup time). Server validates the window. */
    suspend fun schedule(draft: RideDraft, scheduledForEpochSec: Long): Result<ScheduledRideDto> = runCatching {
        val token = auth.accessToken() ?: error("auth_required")
        val response = http.post("/v1/scheduled-rides") {
            header("Authorization", "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(
                ScheduledRideCreateRequestDto(
                    pickupLat = draft.pickupLat,
                    pickupLon = draft.pickupLng,
                    dropoffLat = draft.dropoffLat,
                    dropoffLon = draft.dropoffLng,
                    city = draft.city,
                    rideType = draft.rideType,
                    paymentMethod = draft.paymentMethod,
                    scheduledForEpochSec = scheduledForEpochSec,
                    note = draft.note,
                    pickupName = draft.pickupLabel,
                    dropoffName = draft.dropoffLabel,
                ),
            )
        }
        if (!response.status.isSuccess()) {
            throw ApiRequestException(com.ridehailing.core.data.network.apiErrorFrom(response))
        }
        response.body<ScheduledRideDto>()
    }

    /** The rider's OWN scheduled rides, newest first (server-paginated, first page). */
    suspend fun list(limit: Int = 20): Result<List<ScheduledRideDto>> = runCatching {
        val token = auth.accessToken() ?: error("auth_required")
        val response = http.get("/v1/scheduled-rides?limit=$limit&offset=0") {
            header("Authorization", "Bearer $token")
        }
        if (!response.status.isSuccess()) {
            throw ApiRequestException(com.ridehailing.core.data.network.apiErrorFrom(response))
        }
        response.body<ScheduledRideListDto>().scheduledRides
    }

    /** Reschedule the pickup time (SCHEDULED rows only; server window re-check). */
    suspend fun reschedule(id: String, scheduledForEpochSec: Long): Result<ScheduledRideDto> = runCatching {
        val token = auth.accessToken() ?: error("auth_required")
        val response = http.patch("/v1/scheduled-rides/$id") {
            header("Authorization", "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(ScheduledRescheduleRequestDto(scheduledForEpochSec = scheduledForEpochSec))
        }
        if (!response.status.isSuccess()) {
            throw ApiRequestException(com.ridehailing.core.data.network.apiErrorFrom(response))
        }
        response.body<ScheduledRideDto>()
    }

    /** Fee-free owner cancel BEFORE dispatch (nothing was ever held). */
    suspend fun cancel(id: String, reason: String? = null): Result<ScheduledRideDto> = runCatching {
        val token = auth.accessToken() ?: error("auth_required")
        val response = http.post("/v1/scheduled-rides/$id/cancel") {
            header("Authorization", "Bearer $token")
            contentType(ContentType.Application.Json)
            if (reason != null) {
                setBody(com.ridehailing.core.data.network.CancelRequestDto(reason = reason))
            }
        }
        if (!response.status.isSuccess()) {
            throw ApiRequestException(com.ridehailing.core.data.network.apiErrorFrom(response))
        }
        response.body<ScheduledRideDto>()
    }

    /**
     * P8-3 scheduling section from the signed config bundle (best-effort refresh;
     * null = older bundle without the section / offline - the UI shows generic text).
     */
    suspend fun schedulingConfig(): DeviceSchedulingConfig? {
        runCatching { bundleFetcher.refresh() } // never throws - offline stays offline
        val bundle = fareCache.bundle() ?: return null
        return try {
            ApiJson.decodeFromString(CanonicalConfigDto.serializer(), bundle.configJson).scheduling
        } catch (_: Exception) {
            null
        }
    }
}
