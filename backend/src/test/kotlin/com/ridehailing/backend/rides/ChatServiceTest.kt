package com.ridehailing.backend.rides

import com.ridehailing.backend.auth.Ids
import com.ridehailing.backend.auth.Role
import com.ridehailing.backend.auth.User
import com.ridehailing.backend.auth.UserStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * P8-5a chat service edges (pure, no HTTP): participant guard, terminal-ride
 * refusal, body bounds in CODE POINTS (round-37), per-ride seq monotonicity and
 * the transcript incremental pull. Route-level flows live in ChatRoutesTest;
 * store parity in ChatStoreContractTest.
 */
class ChatServiceTest {

    private fun user(role: Role, phone: String = "+33612345678") = User(
        id = Ids.newId(), phone = phone, email = null, passwordHash = null,
        displayName = "User ${role.name}", role = role, status = UserStatus.ACTIVE,
        locale = "en", createdAtEpochSec = 0,
    )

    private fun ride(riderId: String, driverId: String, status: RideStatus): Ride = Ride(
        id = Ids.newId(), riderId = riderId, driverId = driverId, city = "monaco",
        rideType = "standard", status = status, paymentMethod = "CASH", note = null,
        pickupLat = 0.0, pickupLon = 0.0, dropoffLat = 0.0, dropoffLon = 0.0,
        pickupName = null, dropoffName = null, quoteJson = "{}", quoteSignature = "",
        quoteAmountMinor = 1000, quoteCurrency = "EUR", quoteMode = "upfront_locked",
        quoteMeteredCapMinor = 0, quoteIssuedAtEpochSec = 0, quoteValidUntilEpochSec = 1,
        cancelFeeMinor = 0, createdAtEpochSec = 0, updatedAtEpochSec = 0,
    )

    private fun service(status: RideStatus): Triple<ChatService, Ride, Pair<User, User>> {
        val rider = user(Role.RIDER)
        val driver = user(Role.DRIVER, "+33612345679")
        val store = InMemoryRideStore()
        val r = ride(rider.id, driver.id, status)
        store.insert(r)
        return Triple(ChatService(rides = store, chat = InMemoryChatStore()), r, rider to driver)
    }

    @Test
    fun `participants exchange, seq is per-ride monotonic, transcript pulls incrementally`() {
        val (svc, ride, pair) = service(RideStatus.ACCEPTED)
        val (rider, driver) = pair

        val m1 = svc.send(rider, ride.id, "Where are you?") as ChatService.SendResult.Sent
        val m2 = svc.send(driver, ride.id, "  2 minutes away  ") as ChatService.SendResult.Sent
        assertEquals(1L, m1.message.seq)
        assertEquals(2L, m2.message.seq)
        // Trimmed server-side.
        assertEquals("2 minutes away", m2.message.body)
        assertEquals("RIDER", m1.message.senderRole)
        assertEquals("DRIVER", m2.message.senderRole)

        // Incremental pull: after=0 gets everything, after=1 gets only the new one.
        assertEquals(2, svc.transcript(ride.id, 0L, 200).size)
        assertEquals(listOf(2L), svc.transcript(ride.id, 1L, 200).map { it.seq })
    }

    @Test
    fun `the documented refusals - unknown 404, non-participant 403, terminal 409, empty and long 400`() {
        val (svc, ride, pair) = service(RideStatus.ACCEPTED)
        val (rider, _) = pair
        val outsider = user(Role.RIDER, "+33612345680")
        val admin = user(Role.ADMIN_SUPER, "+33612345681")

        assertEquals(ChatService.SendResult.Error(404, "ride_not_found"), svc.send(rider, "no-such-ride", "hi"))
        assertEquals(ChatService.SendResult.Error(403, "not_your_ride"), svc.send(outsider, ride.id, "hi"))
        assertEquals(ChatService.SendResult.Error(403, "not_your_ride"), svc.send(admin, ride.id, "hi"))
        assertEquals(ChatService.SendResult.Error(400, "chat_empty"), svc.send(rider, ride.id, "   "))
        assertEquals(
            ChatService.SendResult.Error(400, "chat_too_long"),
            svc.send(rider, ride.id, "\uD83D\uDE00".repeat(501)),
            "501 code points refused (a surrogate pair counts ONCE)",
        )
        assertTrue(svc.send(rider, ride.id, "\uD83D\uDE00".repeat(500)) is ChatService.SendResult.Sent)

        // Terminal rides refuse SEND but keep the transcript readable (history).
        val (svc2, ride2, pair2) = service(RideStatus.COMPLETED)
        assertEquals(ChatService.SendResult.Error(409, "chat_not_allowed"), svc2.send(pair2.first, ride2.id, "hi"))
        assertTrue(svc2.canRead(pair2.first, ride2.id) == true)
        assertEquals(false, svc2.canRead(outsider, ride2.id))
        assertEquals(null, svc2.canRead(outsider, "no-such-ride"))
    }
}
