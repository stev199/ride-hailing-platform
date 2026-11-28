package com.ridehailing.core.data.network

import kotlinx.serialization.Serializable

/**
 * P4-4 rides wire DTOs - byte-mirrors of the backend rides contract (RideRoutes.kt,
 * P4-2) and the fare estimate contract (FareRoutes.kt, P4-1). Unknown keys are ignored
 * (D46) so the backend can add fields ahead of the app release.
 */
@Serializable
data class RideCreateRequestDto(
    val pickupLat: Double,
    val pickupLon: Double,
    val dropoffLat: Double,
    val dropoffLon: Double,
    val city: String,
    val rideType: String,
    val paymentMethod: String = "CASH",
    val note: String? = null,
    val pickupName: String? = null,
    val dropoffName: String? = null,
    /** P7-6: optional promo code - the server validates and discounts the charge. */
    val promoCode: String? = null,
)

/**
 * P8-1 cancel body (OPTIONAL on the wire): POST /v1/rides/{id}/cancel accepts an
 * absent body, {"reason":"..."} or {"reason":null} - the app sends the body ONLY when
 * a reason was picked, so the legacy no-body cancel stays byte-identical.
 */
@Serializable
data class CancelRequestDto(val reason: String? = null)

/**
 * P8-1 cancellation section of the device-visible signed config bundle (backend
 * CancellationConfig): freeCancelWindowSec (fee-free rider cancel from booking time),
 * riderReasons / driverReasons catalogs (empty = free-text accepted server-side).
 * Unknown keys ignored (D46) - forward-safe against bundle additions.
 */
@Serializable
data class DeviceCancellationConfig(
    val freeCancelWindowSec: Long = 60L,
    val riderReasons: List<String> = emptyList(),
    val driverReasons: List<String> = emptyList(),
)

@Serializable
data class QuoteDto(
    val amountMinor: Long,
    val currency: String,
    val mode: String,
    val meteredCapMinor: Long,
    val issuedAtEpochSec: Long,
    val validUntilEpochSec: Long,
    val payload: String,
    val signature: String,
    val publicKeyHex: String,
)

@Serializable
data class RideDto(
    val id: String,
    val status: String,
    val city: String,
    val rideType: String,
    val paymentMethod: String,
    val note: String?,
    val pickupLat: Double,
    val pickupLon: Double,
    val dropoffLat: Double,
    val dropoffLon: Double,
    val pickupName: String?,
    val dropoffName: String?,
    val quote: QuoteDto,
    val cancelFeeMinor: Long,
    val createdAtEpochSec: Long,
    val updatedAtEpochSec: Long,
    /** P7-6: promo applied at booking (null = full fare). */
    val promoCode: String? = null,
    val discountMinor: Long = 0,
    /** quote.amountMinor - discountMinor = the amount actually charged. */
    val chargeAmountMinor: Long = 0,
    /**
     * P8-2 (additive nullable): the CALLER's own rating for THIS ride (null = not
     * rated yet). Only the ride DETAIL resolves it - the list keeps myRating null.
     */
    val myRating: MyRatingDto? = null,
    /**
     * P8-5 (additive nullable): the 6-digit pickup PIN, RIDER-ONLY and only on the
     * ride DETAIL (the rider shows it to the driver; driver/admin DTOs never carry
     * it). null when the ride predates V13 or the caller is not the rider.
     */
    val riderPickupPin: String? = null,
)

@Serializable
data class RideListDto(
    val rides: List<RideDto>,
    val limit: Int,
    val offset: Int,
)

/**
 * P8-3 scheduled-ride wire DTOs - byte-mirrors of the backend scheduled-rides
 * contract (ScheduledRideRoutes.kt). A scheduled ride is a BOOKING INTENT: no quote,
 * no hold - the dispatch poller materializes the real ride inside the configured
 * lead window. Unknown keys ignored (D46).
 */
@Serializable
data class ScheduledRideCreateRequestDto(
    val pickupLat: Double,
    val pickupLon: Double,
    val dropoffLat: Double,
    val dropoffLon: Double,
    val city: String,
    val rideType: String,
    val paymentMethod: String = "CASH",
    val scheduledForEpochSec: Long,
    val note: String? = null,
    val pickupName: String? = null,
    val dropoffName: String? = null,
)

@Serializable
data class ScheduledRescheduleRequestDto(val scheduledForEpochSec: Long)

@Serializable
data class ScheduledRideDto(
    val id: String,
    val status: String,
    val city: String,
    val rideType: String,
    val paymentMethod: String,
    val note: String? = null,
    val pickupLat: Double = 0.0,
    val pickupLon: Double = 0.0,
    val dropoffLat: Double = 0.0,
    val dropoffLon: Double = 0.0,
    val pickupName: String? = null,
    val dropoffName: String? = null,
    val scheduledForEpochSec: Long,
    /** The REAL ride once the poller materialized it (null until then). */
    val rideId: String? = null,
    val attempts: Int = 0,
    val reminderSent: Boolean = false,
    val createdAtEpochSec: Long,
    val updatedAtEpochSec: Long,
)

@Serializable
data class ScheduledRideListDto(
    val scheduledRides: List<ScheduledRideDto>,
    val limit: Int,
    val offset: Int,
)

/**
 * P8-3 scheduling section of the signed config bundle (backend SchedulingConfig):
 * minLeadTimeSec / maxHorizonDays (the window the schedule UI must respect, with
 * honest server-authoritative errors for anything else), dispatchLeadTimeSec (when
 * the intent becomes a real ride) and maxAttempts. null-able upstream - older
 * bundles without the section keep the generic UI text.
 */
@Serializable
data class DeviceSchedulingConfig(
    val minLeadTimeSec: Long = 1800L,
    val maxHorizonDays: Long = 7L,
    val dispatchLeadTimeSec: Long = 600L,
    val maxAttempts: Int = 5,
)

@Serializable
data class FareEstimateRequestDto(
    val pickupLat: Double,
    val pickupLon: Double,
    val dropoffLat: Double,
    val dropoffLon: Double,
    val city: String,
    val rideType: String? = null,
)

@Serializable
data class FareBreakdownDto(
    val base: Double,
    val distanceCost: Double,
    val timeCost: Double,
    val surgeMultiplier: Double,
    val surgeReason: String?,
    val minimumApplied: Boolean,
    val bookingFee: Double,
    val total: Double,
)

@Serializable
data class RideTypeEstimateDto(
    val rideType: String,
    val currency: String,
    val lowTotal: Double,
    val highTotal: Double,
    val surgeMultiplier: Double,
    val surgeReason: String?,
    val breakdown: FareBreakdownDto,
)

@Serializable
data class FareEstimateResponseDto(
    val city: String,
    val routeSource: String,
    val distanceMeters: Double,
    val durationSeconds: Double,
    val estimates: List<RideTypeEstimateDto>,
    /** Permanent rider-facing disclaimer key - the client renders localized text. */
    val disclaimer: String = "estimated_price_not_final",
)
