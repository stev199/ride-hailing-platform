package com.ridehailing.backend.notifications

import com.ridehailing.backend.auth.Ids
import com.ridehailing.backend.auth.Role
import com.ridehailing.backend.auth.User
import com.ridehailing.backend.auth.UserStatus
import com.ridehailing.backend.events.EventChain
import com.ridehailing.backend.rides.InMemoryRideStore
import com.ridehailing.backend.rides.InMemorySafetyStore
import com.ridehailing.backend.rides.SafetyIncident
import com.ridehailing.backend.support.InMemorySupportStore
import com.ridehailing.backend.support.SupportTicket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * P9-1 NotificationService + NotificationEventTap (service-level rules + the
 * event-chain mapping through a REAL EventChain, so the recursion guard and the
 * inner notification.created link are exercised exactly as in production).
 * Pins: push gates (category opt-out is the preference contract; quiet hours mute
 * only the LIVE push - rows are ALWAYS stored), creator-scoped read receipts
 * (foreign ids 404, double-read 409), D75 full-replace prefs validation,
 * quiet-hours windows incl. midnight wrap, and the tap: ride transitions notify
 * the rider (completed also the driver), admin ticket answers/resolves notify
 * the creator, safety ack/resolve notify the reporter, chat stays unmapped.
 */
class NotificationServiceTest {

    private fun user(role: Role, id: String = Ids.newId()) = User(
        id = id, phone = null, email = null, passwordHash = null,
        displayName = "U-$id", role = role, status = UserStatus.ACTIVE,
        locale = "en", createdAtEpochSec = 0,
    )

    private fun supportTicket(id: String, creatorId: String, subject: String = "Driver never arrived") =
        SupportTicket(
            id = id, rideId = null, creatorId = creatorId, creatorRole = "RIDER",
            category = SupportTicket.CATEGORY_ISSUE, subject = subject,
            status = SupportTicket.STATUS_OPEN, resolution = null, resolvedBy = null,
            resolvedAtEpochSec = null, firstResponseAtEpochSec = null,
            createdAtEpochSec = 1_000, updatedAtEpochSec = 1_000,
        )

    private fun incident(id: String, reporterId: String) = SafetyIncident(
        id = id, rideId = "ride-1", reporterId = reporterId, reporterRole = "RIDER",
        type = SafetyIncident.TYPE_SOS, status = SafetyIncident.STATUS_OPEN,
        contactsJson = "[]", note = null, ackedBy = null, ackedAtEpochSec = null,
        resolution = null, resolvedBy = null, resolvedAtEpochSec = null, createdAtEpochSec = 1_000,
    )

    // ------------------------- push gates + prefs -------------------------

    @Test
    fun `push stores the row, unknown category is refused, opted-out category produces NO row`() {
        val service = NotificationService(InMemoryNotificationStore())
        val riderId = "rider-1"
        assertNotNull(service.push(riderId, Notification.CATEGORY_RIDES, "t", "b"))
        assertNull(service.push(riderId, "NOT_A_CATEGORY", "t", "b"), "unknown category refused")
        assertNull(service.push("", Notification.CATEGORY_RIDES, "t", "b"), "blank userId refused")
        service.putPrefs(user(Role.RIDER, riderId), setOf(Notification.CATEGORY_SAFETY), 0, 0)
        assertNull(service.push(riderId, Notification.CATEGORY_RIDES, "t", "b"), "opted-out category produces NO row (preference contract)")
        assertNotNull(service.push(riderId, Notification.CATEGORY_SAFETY, "t", "b"), "opted-in category still lands")
    }

    @Test
    fun `list carries the unread count, onlyUnread filters, read receipts are creator-scoped`() {
        val service = NotificationService(InMemoryNotificationStore())
        val rider = user(Role.RIDER, "rider-1")
        val other = user(Role.RIDER, "rider-2")
        val mine = service.push(rider.id, Notification.CATEGORY_RIDES, "t1", "b")!!
        service.push(rider.id, Notification.CATEGORY_SUPPORT, "t2", "b")
        service.push(other.id, Notification.CATEGORY_RIDES, "t3", "b")

        val page = service.list(rider, onlyUnread = false, limit = 25, offset = 0)
        assertEquals(2, page.notifications.size)
        assertEquals(2, page.unread)
        assertEquals(2, service.list(rider, onlyUnread = true, limit = 25, offset = 0).notifications.size, "both rows unread before any read")

        // Foreign id answers 404 (no enumeration), double read answers 409.
        assertEquals(404, service.markRead(other, mine.id).let { (it as NotificationService.ReadResult.Error).status })
        val read = service.markRead(rider, mine.id) as NotificationService.ReadResult.Read
        assertEquals(1, read.unread)
        assertEquals(409, service.markRead(rider, mine.id).let { (it as NotificationService.ReadResult.Error).status })
        assertEquals(1, service.markAllRead(rider), "read-all flips the one remaining unread row of the caller")
        assertEquals(0, service.list(rider, onlyUnread = false, limit = 25, offset = 0).unread)
    }

    @Test
    fun `prefs validation - invalid_categories and invalid_quiet_hours, effective default is all-on`() {
        val service = NotificationService(InMemoryNotificationStore())
        val rider = user(Role.RIDER, "rider-1")
        val defaults = service.effectivePrefs(rider)
        assertEquals(Notification.CATEGORIES.toSet(), defaults.categories, "defaults: every category on")
        assertEquals(0, defaults.quietStartHour)
        assertEquals(0, defaults.quietEndHour, "start == end disables the window")

        assertEquals(
            "invalid_categories",
            (service.putPrefs(rider, emptySet(), 0, 0) as NotificationService.PrefsResult.Error).code,
        )
        assertEquals(
            "invalid_categories",
            (service.putPrefs(rider, setOf("BOGUS"), 0, 0) as NotificationService.PrefsResult.Error).code,
        )
        assertEquals(
            "invalid_quiet_hours",
            (service.putPrefs(rider, setOf(Notification.CATEGORY_RIDES), 24, 0) as NotificationService.PrefsResult.Error).code,
        )
        assertEquals(
            "invalid_quiet_hours",
            (service.putPrefs(rider, setOf(Notification.CATEGORY_RIDES), 0, -1) as NotificationService.PrefsResult.Error).code,
        )
        val saved = service.putPrefs(
            rider,
            setOf(Notification.CATEGORY_RIDES, Notification.CATEGORY_SAFETY),
            22,
            7,
        ) as NotificationService.PrefsResult.Saved
        assertEquals(setOf(Notification.CATEGORY_RIDES, Notification.CATEGORY_SAFETY), saved.prefs.categories)
        assertEquals(22, saved.prefs.quietStartHour)
        assertEquals(7, saved.prefs.quietEndHour)
    }

    @Test
    fun `quiet-hours windows - normal, midnight wrap, disabled, and the LIVE-push gate`() {
        // 22 -> 7 wraps midnight: muted at 23, 0..6; awake 7..21.
        val wrap = NotificationPrefs("u", Notification.CATEGORIES.toSet(), 22, 7, 0)
        assertTrue(wrap.suppressesLivePush(23))
        assertTrue(wrap.suppressesLivePush(0))
        assertTrue(wrap.suppressesLivePush(6))
        assertTrue(!wrap.suppressesLivePush(7))
        assertTrue(!wrap.suppressesLivePush(12))
        assertTrue(!wrap.suppressesLivePush(21))
        // 9 -> 18 normal window.
        val normal = NotificationPrefs("u", Notification.CATEGORIES.toSet(), 9, 18, 0)
        assertTrue(normal.suppressesLivePush(9))
        assertTrue(normal.suppressesLivePush(17))
        assertTrue(!normal.suppressesLivePush(18))
        // start == end is disabled.
        val disabled = NotificationPrefs("u", Notification.CATEGORIES.toSet(), 9, 9, 0)
        assertTrue(!disabled.suppressesLivePush(9))
        assertTrue(!disabled.suppressesLivePush(12))

        // The service gate reads the STORED prefs (defaults never mute).
        val service = NotificationService(InMemoryNotificationStore())
        val rider = user(Role.RIDER, "rider-1")
        assertTrue(!service.suppressesLivePush(rider, 23), "defaults never mute")
        service.putPrefs(rider, Notification.CATEGORIES.toSet(), 22, 7)
        assertTrue(service.suppressesLivePush(rider, 23))
        assertTrue(!service.suppressesLivePush(rider, 12))
    }

    // ------------------------- the event-chain tap -------------------------

    /** A REAL EventChain + the tap: recursion guard + inner event link as in production. */
    private fun tappedGraph(
        tickets: InMemorySupportStore = InMemorySupportStore(),
        incidents: InMemorySafetyStore = InMemorySafetyStore(),
    ): Triple<EventChain, NotificationService, InMemoryNotificationStore> {
        val chain = EventChain()
        val store = InMemoryNotificationStore()
        val service = NotificationService(store, eventRecorder = { type, payload -> chain.append(type, payload) })
        chain.onAppend(
            NotificationEventTap(service = service, rides = InMemoryRideStore(), tickets = tickets, incidents = incidents),
        )
        return Triple(chain, service, store)
    }

    @Test
    fun `tap - ride transitions notify the rider, completed also the driver, cancels notify the non-cancelling side`() {
        val (chain, service, store) = tappedGraph()
        val riderId = "rider-1"
        chain.append("ride.accepted", mapOf("rideId" to "ride-9", "driverId" to "driver-1", "riderId" to riderId))
        chain.append("ride.arrived", mapOf("rideId" to "ride-9", "driverId" to "driver-1", "riderId" to riderId))
        chain.append("ride.in_progress", mapOf("rideId" to "ride-9", "driverId" to "driver-1", "riderId" to riderId))
        assertEquals(3, store.ofUser(riderId, onlyUnread = false, limit = 25, offset = 0).size)
        assertEquals(0, store.unreadCount("driver-1"))

        chain.append("ride.completed", mapOf("rideId" to "ride-9", "driverId" to "driver-2", "riderId" to riderId))
        assertEquals(4, store.unreadCount(riderId))
        assertEquals(1, store.unreadCount("driver-2"), "completed notifies the driver too")

        // Cancelled BY the rider: the driver side is notified (ride row missing ->
        // the honest defensive skip; the rider gets nothing).
        chain.append("ride.cancelled", mapOf("rideId" to "ride-9", "riderId" to riderId, "by" to "rider", "actorId" to riderId))
        assertEquals(4, store.unreadCount(riderId), "the cancelling rider is NOT notified")
        // Cancelled by admin: BOTH parties (rider side comes from the payload).
        chain.append("ride.cancelled", mapOf("rideId" to "ride-9", "riderId" to riderId, "by" to "admin", "actorId" to "admin-1"))
        assertEquals(5, store.unreadCount(riderId))

        // Recursion guard: exactly one notification.created per stored row, and the
        // chain verify still passes (the inner appends linked correctly).
        val created = chain.snapshot().count { it.type == "notification.created" }
        val stored = store.ofUser(riderId, onlyUnread = false, limit = 500, offset = 0).size +
            store.ofUser("driver-1", onlyUnread = false, limit = 500, offset = 0).size +
            store.ofUser("driver-2", onlyUnread = false, limit = 500, offset = 0).size
        assertEquals(stored, created, "one notification.created event per stored row - no tap recursion")
        assertNull(chain.verify(), "the chain stays tamper-evident with the tap active")
    }

    @Test
    fun `tap - admin ticket answer and resolve notify the creator, participant messages do not`() {
        val tickets = InMemorySupportStore()
        tickets.insertTicket(supportTicket("t-1", creatorId = "rider-1"))
        val (chain, service, store) = tappedGraph(tickets = tickets)

        chain.append("support.ticket_message", mapOf("ticketId" to "t-1", "senderId" to "admin-1", "role" to "ADMIN_SUPPORT"))
        val afterAnswer = service.list(user(Role.RIDER, "rider-1"), onlyUnread = false, limit = 25, offset = 0)
        assertEquals(1, afterAnswer.notifications.size)
        assertEquals(Notification.CATEGORY_SUPPORT, afterAnswer.notifications[0].category)
        assertEquals("t-1", afterAnswer.notifications[0].ticketId)

        chain.append("support.ticket_message", mapOf("ticketId" to "t-1", "senderId" to "rider-1", "role" to "RIDER"))
        assertEquals(1, store.unreadCount("rider-1"), "participant messages produce NO notification")

        chain.append("support.ticket_resolved", mapOf("ticketId" to "t-1", "by" to "admin-1"))
        assertEquals(2, store.unreadCount("rider-1"))
        assertNull(chain.verify(), "chain stays valid")
    }

    @Test
    fun `tap - safety ack and resolve notify the reporter, chat events are NOT mapped`() {
        val incidents = InMemorySafetyStore()
        incidents.insert(incident("inc-1", reporterId = "rider-1"))
        val (chain, service, store) = tappedGraph(incidents = incidents)

        chain.append("safety.ack", mapOf("incidentId" to "inc-1", "by" to "admin-1"))
        chain.append("safety.resolve", mapOf("incidentId" to "inc-1", "by" to "admin-1"))
        val rows = service.list(user(Role.RIDER, "rider-1"), onlyUnread = false, limit = 25, offset = 0)
        assertEquals(2, rows.notifications.size)
        assertEquals(Notification.CATEGORY_SAFETY, rows.notifications[0].category)
        assertEquals("ride-1", rows.notifications[0].rideId, "the ride reference rides the incident's ride")

        // chat events produce nothing (live chat owns its own surface).
        chain.append("chat.message", mapOf("rideId" to "ride-1", "senderId" to "rider-1"))
        assertEquals(2, service.list(user(Role.RIDER, "rider-1"), onlyUnread = false, limit = 25, offset = 0).notifications.size)
        assertNull(chain.verify())
    }
}
