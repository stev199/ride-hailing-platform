package com.ridehailing.core.map

import com.ridehailing.core.data.db.RideEntity
import com.ridehailing.core.data.db.RideStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P8-4 pure JVM mapping: local rows -> active-trip rows. Pins the ACTIVE set
 * (mirrors the server's concurrent-trip count: non-terminal only) and the
 * field pass-through; the composable renders labels/testTags.
 */
class ActiveTripsMapperTest {

    private fun row(
        id: String,
        status: RideStatus,
        serverId: String? = "srv-$id",
        createdAtMs: Long = 1,
    ) = RideEntity(
        rideId = id,
        serverId = serverId,
        riderId = "rider-1",
        driverId = null,
        status = status,
        pickupLabel = "Old Market",
        pickupLat = 36.75,
        pickupLng = 3.06,
        dropoffLabel = "Airport",
        dropoffLat = 36.76,
        dropoffLng = 3.07,
        fareMinor = 1234,
        currency = "EUR",
        createdAtMs = createdAtMs,
        updatedAtMs = createdAtMs,
    )

    @Test
    fun isActive_pinsTheNonTerminalSet() {
        // The server counts REQUESTED/ACCEPTED/ARRIVED/IN_PROGRESS (ARRIVED lands
        // on ACCEPTED locally); OFFERED is a local dispatch state - also active.
        assertTrue(ActiveTripsMapper.isActive(RideStatus.REQUESTED))
        assertTrue(ActiveTripsMapper.isActive(RideStatus.OFFERED))
        assertTrue(ActiveTripsMapper.isActive(RideStatus.ACCEPTED))
        assertTrue(ActiveTripsMapper.isActive(RideStatus.IN_PROGRESS))
        // Terminal rides never count toward the concurrent-trip list.
        assertFalse(ActiveTripsMapper.isActive(RideStatus.COMPLETED))
        assertFalse(ActiveTripsMapper.isActive(RideStatus.CANCELLED))
    }

    @Test
    fun rows_filtersTerminalAndKeepsOrder() {
        val rows = ActiveTripsMapper.rows(
            listOf(
                row("newest", RideStatus.IN_PROGRESS, createdAtMs = 4),
                row("done", RideStatus.COMPLETED, createdAtMs = 3),
                row("cancelled", RideStatus.CANCELLED, createdAtMs = 2),
                row("oldest", RideStatus.REQUESTED, createdAtMs = 1),
            ),
        )
        // Terminal rows dropped; DAO's newest-first order preserved.
        assertEquals(listOf("newest", "oldest"), rows.map { it.rideId })
    }

    @Test
    fun rows_mapsFieldsVerbatim() {
        val mapped = ActiveTripsMapper.rows(listOf(row("a", RideStatus.REQUESTED))).single()
        assertEquals("a", mapped.rideId)
        assertEquals(RideStatus.REQUESTED, mapped.status)
        assertTrue(mapped.syncedToServer)
        assertEquals("Old Market", mapped.pickupLabel)
        assertEquals("Airport", mapped.dropoffLabel)
        assertEquals(1234L, mapped.fareMinor)
        assertEquals("EUR", mapped.currency)

        val offline = ActiveTripsMapper.rows(listOf(row("b", RideStatus.ACCEPTED, serverId = null))).single()
        assertFalse(offline.syncedToServer)
    }

    @Test
    fun rows_emptyInput_emptyOutput() {
        assertTrue(ActiveTripsMapper.rows(emptyList()).isEmpty())
    }
}
