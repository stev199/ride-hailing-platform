package com.ridehailing.mesh.android

import com.ridehailing.mesh.app.BeaconPayload
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M-4c slice 3: the beacon directory + offline ride flow on plain JVM.
 *
 * Directory pins: content-keyed dedup (same rotating id refreshes, NEWEST
 * position wins), TTL expiry, MAC-invalid beacons enter FLAGGED (GATE 1
 * charter: render but never trust silently), malformed never enter, and the
 * marker type carries NO driver identity (anonymous by construction).
 *
 * Flow pins: estimate -> request -> quote ordering, the quote guard (no
 * estimate overwrite after a request left), countdown clamping, and the
 * difference buckets (in-range SAME, <=10% MINOR, >10% MAJOR).
 */
class NearbyBeaconsTest {

    private var now = 1_000L
    private val dir = BeaconDirectory(nowMs = { now })

    private fun payload(
        id: Byte,
        latQ: Int = 12,
        lonQ: Int = -3,
        available: Boolean = true,
    ) = BeaconPayload(
        rotatingId = byteArrayOf(id, 1, 2, 3, 4, 5, 6, 7),
        latQuantized = latQ,
        lonQuantized = lonQ,
        rideTypeBitmap = 0b101,
        available = available,
        keyEpoch = 1,
        profile = null,
        shortMac = ByteArray(8),
    )

    @Test
    fun `offer dedups by rotating id content - newest position wins`() {
        dir.offer(payload(id = 9, latQ = 10), macVerified = true)
        dir.offer(payload(id = 9, latQ = 40), macVerified = true)
        val markers = dir.markers()
        assertEquals(1, markers.size)
        assertEquals(400.0, markers[0].latOffsetM, 0.001)
    }

    @Test
    fun `different ids are separate markers - offsets quantize to the grid`() {
        dir.offer(payload(id = 1, latQ = 5, lonQ = 7), macVerified = true)
        dir.offer(payload(id = 2, latQ = -2, lonQ = 0), macVerified = false)
        val markers = dir.markers()
        assertEquals(2, markers.size)
        assertEquals(50.0, markers[0].latOffsetM, 0.001)
        assertEquals(70.0, markers[0].lonOffsetM, 0.001)
        assertEquals(-20.0, markers[1].latOffsetM, 0.001)
        assertFalse("MAC-invalid enters flagged, never silently trusted", markers[1].macVerified)
    }

    @Test
    fun `TTL expiry drops stale beacons`() {
        dir.offer(payload(id = 3), macVerified = true)
        assertEquals(1, dir.size())
        now += BeaconDirectory.DEFAULT_TTL_MS + 1
        assertEquals(0, dir.size())
    }

    @Test
    fun `refresh inside the TTL window keeps the marker alive`() {
        dir.offer(payload(id = 4), macVerified = true)
        now += BeaconDirectory.DEFAULT_TTL_MS - 5_000
        dir.offer(payload(id = 4), macVerified = true)
        now += BeaconDirectory.DEFAULT_TTL_MS - 5_000
        assertEquals("re-heard beacons do not expire mid-window", 1, dir.size())
    }

    @Test
    fun `marker type is anonymous - no identity beyond the rotating id`() {
        val m = payload(id = 5)
        val marker = run {
            val d = BeaconDirectory(nowMs = { now })
            d.offer(m, macVerified = true)
            d.markers()[0]
        }
        // The ONLY identifier is the 8-byte rotating id; no MAC, no device id, no name.
        assertEquals(8, marker.rotatingId.size)
        assertNotEquals(m.shortMac, marker.rotatingId)
        assertTrue(marker.available)
    }

    @Test
    fun `state flow exposes directory updates`() = runTest {
        val source = MeshRideSource()
        source.onBeaconHeard(payload(id = 6, latQ = 1), macVerified = true)
        assertEquals(1, source.beacons.first().size)
        source.refreshBeacons()
        assertEquals(1, source.beacons.first().size)
    }
}

class OfflineRideFlowTest {

    private val source = MeshRideSource()

    @Test
    fun `estimate lands when idle and is overwritten until a request leaves`() = runTest {
        assertEquals(OfflineRideState.Idle, source.ride.first())
        source.onEstimateReady("standard", "DZD", 180.0, 240.0)
        val est = source.ride.first()
        assertTrue(est is OfflineRideState.EstimateReady)
        source.onEstimateReady("standard", "DZD", 190.0, 250.0)
        assertEquals("re-estimates overwrite while nothing is in flight", 190.0, (source.ride.first() as OfflineRideState.EstimateReady).lowTotal, 0.001)
    }

    @Test
    fun `after the request leaves, late estimates can no longer clobber the state`() = runTest {
        source.onEstimateReady("standard", "DZD", 180.0, 240.0)
        source.onRequestSent(sentAtMs = 5_000)
        assertTrue(source.ride.first() is OfflineRideState.RequestPending)
        source.onEstimateReady("standard", "DZD", 1.0, 2.0)
        assertTrue("guard: estimate must not reset an in-flight request", source.ride.first() is OfflineRideState.RequestPending)
    }

    @Test
    fun `quote received carries the estimate range for the difference note`() = runTest {
        source.onRequestSent()
        source.onQuoteReceived("standard", "DZD", 210.0, 180.0, 240.0, expiresAtMs = 60_000)
        val quote = source.ride.first() as OfflineRideState.QuoteReady
        assertEquals(210.0, quote.amount, 0.001)
        assertEquals(60_000, quote.expiresAtMs)
    }

    @Test
    fun `failure and expiry only touch their own states`() = runTest {
        source.onRequestSent()
        source.onRequestFailed("no gateway path")
        assertEquals(OfflineRideState.Failed("no gateway path"), source.ride.first())
        source.reset()
        source.onQuoteReceived("standard", "DZD", 210.0, 180.0, 240.0, expiresAtMs = 60_000)
        source.onRequestFailed("late failure must not clobber a quote")
        assertTrue(source.ride.first() is OfflineRideState.QuoteReady)
        source.onQuoteExpired()
        assertEquals(OfflineRideState.QuoteExpired, source.ride.first())
        source.reset()
        assertEquals(OfflineRideState.Idle, source.ride.first())
    }

    @Test
    fun `countdown clamps at zero and rounds up`() {
        assertEquals(60, QuoteCountdown.remainingSec(expiresAtMs = 60_000, nowMs = 0))
        assertEquals(1, QuoteCountdown.remainingSec(expiresAtMs = 1_500, nowMs = 501))
        assertEquals(0, QuoteCountdown.remainingSec(expiresAtMs = 1_000, nowMs = 1_000))
        assertEquals(0, QuoteCountdown.remainingSec(expiresAtMs = 999, nowMs = 5_000))
        assertTrue(QuoteCountdown.expired(expiresAtMs = 1_000, nowMs = 1_000))
        assertFalse(QuoteCountdown.expired(expiresAtMs = 1_001, nowMs = 1_000))
    }

    @Test
    fun `difference buckets - in-range same, narrow-range minor, far major`() {
        // Wide range: everything near the midpoint is IN range -> SAME.
        assertEquals(QuoteDifference.Bucket.SAME, QuoteDifference.bucket(180.0, 240.0, 200.0))
        assertEquals(QuoteDifference.Bucket.SAME, QuoteDifference.bucket(180.0, 240.0, 228.0))
        assertEquals(QuoteDifference.Bucket.SAME, QuoteDifference.bucket(180.0, 240.0, 232.0))
        // Just outside a wide range is already MAJOR (range/2 dwarfs the 10% band).
        assertEquals(QuoteDifference.Bucket.MAJOR, QuoteDifference.bucket(180.0, 240.0, 241.0))
        // Narrow range: mid=105, 10% band = 10.5 -> outside-range but within the band is MINOR.
        assertEquals(QuoteDifference.Bucket.SAME, QuoteDifference.bucket(100.0, 110.0, 105.0))
        assertEquals(QuoteDifference.Bucket.MINOR, QuoteDifference.bucket(100.0, 110.0, 114.0))
        assertEquals(QuoteDifference.Bucket.MINOR, QuoteDifference.bucket(100.0, 110.0, 94.8))
        assertEquals(QuoteDifference.Bucket.MAJOR, QuoteDifference.bucket(100.0, 110.0, 116.3))
    }
}
