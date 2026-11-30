package com.ridehailing.backend.notifications

import com.ridehailing.backend.events.EventRecord
import com.ridehailing.backend.rides.RideStore
import com.ridehailing.backend.rides.SafetyStore
import com.ridehailing.backend.support.SupportStore

/**
 * P9-1 NotificationEventTap - the bridge from the append-only event chain to the
 * user-facing notification inbox. Registered ON the EventChain (see the onAppend
 * listener hook) so EVERY service that audits an event gets its user-facing
 * projection with ZERO edits to those services.
 *
 * Mapping (v1, honest):
 * - ride.accepted / ride.arrived / ride.in_progress -> notify the RIDER (trip
 *   state; the driver app watches the same trip screen).
 * - ride.completed -> notify rider AND driver (receipt-ready / earnings).
 * - ride.cancelled -> notify the party that did NOT cancel (payloads carry
 *   riderId + by/actorId; the ride lookup fills the driver side; admin cancels
 *   notify both).
 * - support.ticket_message where the sender is ADMIN_* -> notify the ticket
 *   creator ("ticket answered"). Participant messages produce no notification
 *   (both sides are already in the thread surface).
 * - support.ticket_resolved -> notify the creator.
 * - safety.ack / safety.resolve -> notify the incident reporter (the offline
 *   follow-up loop closure for SOS/check-in alerts).
 * - chat messages are deliberately NOT mapped (live chat has its own WS + the
 *   transcript surface; a duplicate push would be noise) - CHAT category rows
 *   only appear when a future adapter pushes them.
 *
 * Recursion guard: notification.created events are ignored (the tap runs inside
 * the chain append - a notification event must never re-trigger the tap).
 * Defensive by contract: unknown ids (store misses) SKIP silently - the audit
 * chain is the truth, the inbox is a projection.
 */
class NotificationEventTap(
    private val service: NotificationService,
    private val rides: RideStore,
    private val tickets: SupportStore,
    private val incidents: SafetyStore,
) : (EventRecord) -> Unit {

    private val handled = java.util.Collections.synchronizedSet(HashSet<String>())

    override fun invoke(event: EventRecord) {
        // The tap itself runs inside EventChain.append - never re-enter for our own rows.
        if (event.type.startsWith("notification.")) return
        // One tap per event (EventChain.onAppend registers once, but be idempotent).
        if (!handled.add("${event.seq}:${event.type}")) return
        val p = event.payloadJson // canonical JSON; parse on demand
        fun field(name: String): String? = Regex("\"$name\":\"([^\"]*)\"").find(p)?.groupValues?.get(1)

        when (event.type) {
            "ride.accepted", "ride.arrived", "ride.in_progress" -> {
                val riderId = field("riderId") ?: return
                val rideId = field("rideId") ?: return
                val verb = when (event.type) {
                    "ride.accepted" -> "Your driver accepted the ride"
                    "ride.arrived" -> "Your driver has arrived"
                    else -> "Your ride is in progress"
                }
                service.push(riderId, Notification.CATEGORY_RIDES, verb, "Ride $rideId", rideId = rideId)
            }
            "ride.completed" -> {
                val riderId = field("riderId") ?: return
                val rideId = field("rideId") ?: return
                service.push(riderId, Notification.CATEGORY_RIDES, "Ride completed", "Ride $rideId", rideId = rideId)
                val ride = rides.byId(rideId)
                val driverId = field("driverId") ?: ride?.driverId
                if (driverId != null) {
                    service.push(driverId, Notification.CATEGORY_RIDES, "Trip completed", "Ride $rideId", rideId = rideId)
                }
            }
            "ride.cancelled" -> {
                val rideId = field("rideId") ?: return
                val riderId = field("riderId") ?: return
                val by = field("by")
                val ride = rides.byId(rideId)
                when (by) {
                    "admin" -> {
                        service.push(riderId, Notification.CATEGORY_RIDES, "Ride cancelled", "Ride $rideId was cancelled by the operations team", rideId = rideId)
                        val driverId = ride?.driverId
                        if (driverId != null) {
                            service.push(driverId, Notification.CATEGORY_RIDES, "Ride cancelled", "Ride $rideId was cancelled by the operations team", rideId = rideId)
                        }
                    }
                    else -> {
                        // The rider cancelling notifies the driver (when assigned); the
                        // driver cancelling notifies the rider. `by` carries the actor
                        // kind; actorId carries the exact user - compare defensively.
                        val actorId = field("actorId")
                        val driverId = ride?.driverId
                        if (actorId != null && actorId == riderId) {
                            if (driverId != null) {
                                service.push(driverId, Notification.CATEGORY_RIDES, "Ride cancelled", "Rider cancelled ride $rideId", rideId = rideId)
                            }
                        } else {
                            service.push(riderId, Notification.CATEGORY_RIDES, "Ride cancelled", "Your driver cancelled ride $rideId", rideId = rideId)
                        }
                    }
                }
            }
            "support.ticket_message" -> {
                val ticketId = field("ticketId") ?: return
                val role = field("role") ?: return
                if (!role.startsWith("ADMIN")) return
                val ticket = tickets.ticketById(ticketId) ?: return
                service.push(
                    ticket.creatorId,
                    Notification.CATEGORY_SUPPORT,
                    "Ticket answered",
                    "Support replied to \"${ticket.subject}\"",
                    rideId = ticket.rideId,
                    ticketId = ticketId,
                )
            }
            "support.ticket_resolved" -> {
                val ticketId = field("ticketId") ?: return
                val ticket = tickets.ticketById(ticketId) ?: return
                service.push(
                    ticket.creatorId,
                    Notification.CATEGORY_SUPPORT,
                    "Ticket resolved",
                    "Your ticket \"${ticket.subject}\" was resolved",
                    rideId = ticket.rideId,
                    ticketId = ticketId,
                )
            }
            "safety.ack" -> {
                val incidentId = field("incidentId") ?: return
                val incident = incidents.byId(incidentId) ?: return
                service.push(
                    incident.reporterId,
                    Notification.CATEGORY_SAFETY,
                    "Emergency incident acknowledged",
                    "The operations team is handling your report",
                    rideId = incident.rideId,
                )
            }
            "safety.resolve" -> {
                val incidentId = field("incidentId") ?: return
                val incident = incidents.byId(incidentId) ?: return
                service.push(
                    incident.reporterId,
                    Notification.CATEGORY_SAFETY,
                    "Emergency incident resolved",
                    "Your report was resolved",
                    rideId = incident.rideId,
                )
            }
            // chat messages + everything else: not mapped in v1 (see KDoc).
        }
    }
}
