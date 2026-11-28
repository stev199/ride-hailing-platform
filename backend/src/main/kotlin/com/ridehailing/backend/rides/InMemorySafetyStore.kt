package com.ridehailing.backend.rides

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * P8-6 in-memory safety stores (default graph; the CI PG job double-verifies the
 * same contracts against [com.ridehailing.backend.db.PgEmergencyContactStore] /
 * [com.ridehailing.backend.db.PgSafetyStore]). The incident ack/resolve guards mirror
 * the PG single-winner UPDATEs under a lock.
 */
class InMemoryEmergencyContactStore : EmergencyContactStore {
    private val lock = ReentrantLock()
    private val byId = LinkedHashMap<String, EmergencyContact>()

    override fun insert(contact: EmergencyContact): EmergencyContact = lock.withLock {
        require(byId.putIfAbsent(contact.id, contact) == null) { "duplicate contact id" }
        contact
    }

    override fun byId(id: String): EmergencyContact? = lock.withLock { byId[id] }

    override fun list(userId: String): List<EmergencyContact> = lock.withLock {
        byId.values.filter { it.userId == userId }
    }

    override fun delete(userId: String, id: String): Boolean = lock.withLock {
        val existing = byId[id] ?: return@withLock false
        if (existing.userId != userId) return@withLock false
        byId.remove(id) != null
    }
}

class InMemorySafetyStore : SafetyStore {
    private val lock = ReentrantLock()
    private val byId = LinkedHashMap<String, SafetyIncident>()

    override fun insert(incident: SafetyIncident): SafetyIncident = lock.withLock {
        require(byId.putIfAbsent(incident.id, incident) == null) { "duplicate incident id" }
        incident
    }

    override fun byId(id: String): SafetyIncident? = lock.withLock { byId[id] }

    override fun list(status: String?, limit: Int, offset: Int): List<SafetyIncident> =
        lock.withLock {
            byId.values
                .filter { status == null || it.status == status }
                .sortedWith(compareByDescending<SafetyIncident> { it.createdAtEpochSec }.thenBy { it.id })
                .drop(offset)
                .take(limit)
        }

    override fun byRide(rideId: String): List<SafetyIncident> = lock.withLock {
        byId.values.filter { it.rideId == rideId }.sortedBy { it.createdAtEpochSec }
    }

    override fun ack(id: String, ackedBy: String, nowEpochSec: Long): SafetyIncident? = lock.withLock {
        val current = byId[id] ?: return@withLock null
        if (current.status != SafetyIncident.STATUS_OPEN) return@withLock null
        val updated = current.copy(status = SafetyIncident.STATUS_ACK, ackedBy = ackedBy, ackedAtEpochSec = nowEpochSec)
        byId[id] = updated
        updated
    }

    override fun resolve(id: String, resolvedBy: String, resolution: String, nowEpochSec: Long): SafetyIncident? =
        lock.withLock {
            val current = byId[id] ?: return@withLock null
            if (current.status == SafetyIncident.STATUS_RESOLVED) return@withLock null
            val updated = current.copy(
                status = SafetyIncident.STATUS_RESOLVED,
                resolution = resolution,
                resolvedBy = resolvedBy,
                resolvedAtEpochSec = nowEpochSec,
            )
            byId[id] = updated
            updated
        }
}
