package com.ridehailing.core.map

import com.ridehailing.core.data.db.RideStatus
import com.ridehailing.core.data.network.ChatMessageDto
import com.ridehailing.core.data.network.DeviceCancellationConfig
import com.ridehailing.core.data.network.FareBreakdownDto
import com.ridehailing.core.data.network.RideTypeEstimateDto
import com.ridehailing.core.data.pricing.FareMath
import com.ridehailing.core.data.pricing.RideTypeEstimate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM mapping: wire/offline estimate rows -> UI rows (P4-4). The composable renders
 * labels/testTags; here we pin the NUMBERS pass through untouched and the breakdown
 * lines carry STABLE keys (the localized-label contract). P8-1: the cancel fee-note
 * decision (free window / fee applies / rules unknown) is pinned bundle-driven.
 */
class BookingUiMapperTest {

    private val online = RideTypeEstimateDto(
        rideType = "standard", currency = "EUR",
        lowTotal = 18.82, highTotal = 24.75, surgeMultiplier = 1.4, surgeReason = "night",
        breakdown = FareBreakdownDto(
            base = 2.5, distanceCost = 9.42, timeCost = 5.4,
            surgeMultiplier = 1.4, surgeReason = "night", minimumApplied = false,
            bookingFee = 1.5, total = 24.75,
        ),
    )

    private val offline = RideTypeEstimate(
        rideType = "van", currency = "EUR",
        lowTotal = 24.26, highTotal = 24.26, surgeMultiplier = 1.0, surgeReason = null,
        breakdown = FareMath.FareBreakdown(
            base = 3.0, distanceCost = 12.56, timeCost = 7.2, surgeMultiplier = 1.0,
            surgeReason = null, minimumApplied = false, bookingFee = 1.5, total = 24.26,
        ),
    )

    @Test
    fun onlineMapping_passesNumbersThrough_withStableKeys() {
        val ui = BookingUiMapper.fromOnline(online)
        assertEquals("standard", ui.rideType)
        assertEquals("EUR", ui.currency)
        assertEquals(18.82, ui.lowMajor, 0.0)
        assertEquals(24.75, ui.highMajor, 0.0)
        assertEquals("night", ui.surgeReason)
        assertEquals(24.75, ui.totalMajor, 0.0)
        assertEquals(false, ui.minimumApplied)
        assertEquals(
            listOf("base", "distance", "time", "booking_fee"),
            ui.breakdown.map { it.key },
        )
        assertEquals(2.5, ui.breakdown[0].amountMajor, 0.0)
        assertEquals(1.5, ui.breakdown[3].amountMajor, 0.0)
    }

    @Test
    fun offlineMapping_passesNumbersThrough_andClearsReason() {
        val ui = BookingUiMapper.fromOffline(offline)
        assertEquals("van", ui.rideType)
        assertEquals(24.26, ui.lowMajor, 0.0)
        assertEquals(24.26, ui.highMajor, 0.0)
        assertNull(ui.surgeReason)
        assertEquals(24.26, ui.totalMajor, 0.0)
        assertEquals(listOf("base", "distance", "time", "booking_fee"), ui.breakdown.map { it.key })
    }

    // ---- P8-1 cancel fee note (bundle-driven; pinned without Android) ----

    private val cancelCfg = DeviceCancellationConfig(
        freeCancelWindowSec = 300,
        riderReasons = listOf("change_of_plans"),
        driverReasons = emptyList(),
    )

    private val bookedAt = 1_732_540_800L

    @Test
    fun cancelFeeNote_insideWindow_isFreeWithMinutesRoundedUp() {
        // 90s left -> 2 minutes shown (rounded UP, never promising free beyond the window).
        val note = BookingUiMapper.cancelFeeNote(
            config = cancelCfg, status = RideStatus.REQUESTED,
            bookedAtEpochSec = bookedAt, nowEpochSec = bookedAt + 210,
        )
        assertTrue("got $note", note is CancelFeeNote.FreeWindow)
        assertEquals(2L, (note as CancelFeeNote.FreeWindow).minutesLeft)
        // 299s elapsed -> 1s left -> still 1 minute shown.
        val note2 = BookingUiMapper.cancelFeeNote(
            config = cancelCfg, status = RideStatus.REQUESTED,
            bookedAtEpochSec = bookedAt, nowEpochSec = bookedAt + 299,
        )
        assertEquals(1L, (note2 as CancelFeeNote.FreeWindow).minutesLeft)
    }

    @Test
    fun cancelFeeNote_outsideWindow_isFeeApplies() {
        val note = BookingUiMapper.cancelFeeNote(
            config = cancelCfg, status = RideStatus.REQUESTED,
            bookedAtEpochSec = bookedAt, nowEpochSec = bookedAt + 300,
        )
        assertEquals(CancelFeeNote.FeeApplies, note)
    }

    @Test
    fun cancelFeeNote_postAccept_hasNoFreeWindow_feeAlwaysApplies() {
        // Local ACCEPTED covers server ACCEPTED and ARRIVED (statusFromServer).
        val accepted = BookingUiMapper.cancelFeeNote(
            config = cancelCfg, status = RideStatus.ACCEPTED,
            bookedAtEpochSec = bookedAt, nowEpochSec = bookedAt + 5,
        )
        assertEquals(CancelFeeNote.FeeApplies, accepted)
    }

    @Test
    fun cancelFeeNote_withoutTheBundleSection_isRulesUnknown() {
        // Older bundle / offline first launch: honest generic note, no guessed numbers.
        val note = BookingUiMapper.cancelFeeNote(
            config = null, status = RideStatus.REQUESTED,
            bookedAtEpochSec = bookedAt, nowEpochSec = bookedAt + 5,
        )
        assertEquals(CancelFeeNote.RulesUnknown, note)
    }

    // ---- P8-2 code-point helpers (round-37: ALL API length bounds count CODE POINTS) ----

    @Test
    fun codePoints_countsSurrogatePairsOnce_matchingTheServerRule() {
        // 10 emoji = 20 UTF-16 chars but exactly 10 CODE POINTS (the server's round-37 rule).
        val emoji = "\uD83E\uDD8B".repeat(10) // 🦋
        assertEquals(10, BookingUiMapper.codePoints(emoji))
        assertEquals(20, emoji.length)
        // Plain ASCII: chars == code points.
        assertEquals(5, BookingUiMapper.codePoints("hello"))
        assertEquals(0, BookingUiMapper.codePoints(""))
    }

    @Test
    fun truncateCodePoints_neverSplitsASurrogatePair() {
        val emoji = "\uD83E\uDD8B" // 🦋 = one code point, two chars
        // 150 emoji = 300 chars = 150 code points; cap at 200 code points -> unchanged.
        val big = emoji.repeat(150)
        assertEquals(150, BookingUiMapper.codePoints(BookingUiMapper.truncateCodePoints(big, 200)))
        // Cap at 20 code points -> exactly 20 emoji (40 chars, never a broken half).
        val capped = BookingUiMapper.truncateCodePoints(big, 20)
        assertEquals(20, BookingUiMapper.codePoints(capped))
        assertEquals(40, capped.length)
        // Mixed text keeps whole code points only.
        val mixed = "a" + emoji + "b" + emoji + "c"
        assertEquals("a${emoji}b", BookingUiMapper.truncateCodePoints(mixed, 3))
        // Short input passes through untouched.
        assertEquals("short", BookingUiMapper.truncateCodePoints("short", 200))
    }

    @Test
    fun parseTipMinor_acceptsOnlyNonNegativeIntegers() {
        assertEquals(300L, BookingUiMapper.parseTipMinor("300"))
        assertEquals(300L, BookingUiMapper.parseTipMinor(" 300 "))
        assertEquals(0L, BookingUiMapper.parseTipMinor("0"))
        assertEquals(null, BookingUiMapper.parseTipMinor("-1"))
        assertEquals(null, BookingUiMapper.parseTipMinor("2.50"))
        assertEquals(null, BookingUiMapper.parseTipMinor("abc"))
        assertEquals(null, BookingUiMapper.parseTipMinor(""))
    }

    // ---- P8-5 live-trip comms ----

    private fun chatMsg(seq: Long, body: String = "m$seq") = ChatMessageDto(
        id = "id-$seq", rideId = "srv-1", senderId = "u1",
        senderRole = if (seq % 2 == 0L) "DRIVER" else "RIDER",
        seq = seq, body = body, createdAtEpochSec = 1_732_540_800,
    )

    @Test
    fun mergeChat_dedupesBySeq_andStaysSeqAscending() {
        // REST history + send ack + WS replay all overlap on the same seq space.
        val merged = BookingUiMapper.mergeChat(
            existing = listOf(chatMsg(1), chatMsg(2)),
            incoming = listOf(chatMsg(2), chatMsg(3), chatMsg(1)),
        )
        assertEquals(listOf(1L, 2L, 3L), merged.map { it.seq })
    }

    @Test
    fun mergeChat_outOfOrderIncoming_isSortedIntoPlace() {
        val merged = BookingUiMapper.mergeChat(
            existing = listOf(chatMsg(5)),
            incoming = listOf(chatMsg(7), chatMsg(6)),
        )
        assertEquals(listOf(5L, 6L, 7L), merged.map { it.seq })
    }

    @Test
    fun mergeChat_emptySides_areHarmless() {
        assertEquals(listOf(1L), BookingUiMapper.mergeChat(emptyList(), listOf(chatMsg(1))).map { it.seq })
        assertEquals(listOf(1L), BookingUiMapper.mergeChat(listOf(chatMsg(1)), emptyList()).map { it.seq })
        assertTrue(BookingUiMapper.mergeChat(emptyList(), emptyList()).isEmpty())
    }

    @Test
    fun shareUrl_trimsTheTrailingSlash_andAppendsThePublicPath() {
        assertEquals(
            "http://10.0.2.2:8080/v1/share/" + "a".repeat(32),
            BookingUiMapper.shareUrl("http://10.0.2.2:8080/", "a".repeat(32)),
        )
        assertEquals(
            "https://api.example.com/v1/share/tok",
            BookingUiMapper.shareUrl("https://api.example.com", "tok"),
        )
    }
}
