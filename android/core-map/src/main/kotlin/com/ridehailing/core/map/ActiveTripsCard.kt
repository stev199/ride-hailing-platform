package com.ridehailing.core.map

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import com.ridehailing.core.data.db.RideStatus

/** Local RideStatus -> localized label (the two terminal values are unreachable through the filter but the when is exhaustive). */
private fun statusLabelRes(status: RideStatus): Int = when (status) {
    RideStatus.REQUESTED -> R.string.active_status_REQUESTED
    RideStatus.OFFERED -> R.string.active_status_OFFERED
    RideStatus.ACCEPTED -> R.string.active_status_ACCEPTED
    RideStatus.IN_PROGRESS -> R.string.active_status_IN_PROGRESS
    RideStatus.COMPLETED -> R.string.active_status_COMPLETED
    RideStatus.CANCELLED -> R.string.active_status_CANCELLED
}

/**
 * P8-4 active-trips card: the rider's non-terminal trips (local truth, server-synced)
 * with an "open trip" action per row - the trip selector of the multi-trip flow.
 * The honest scope note renders here (one trip screen at a time; the server refuses
 * bookings beyond its concurrent-trip limit with concurrent_limit_reached). An empty
 * list renders nothing (no trips = the booking card alone).
 */
@Composable
fun ActiveTripsCard(
    state: BookingUiState,
    onOpenTrip: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (state.activeTrips.isEmpty()) return
    Card(modifier = modifier.fillMaxWidth().padding(12.dp)) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.active_trips_title),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { testTag = "active_trips_title" },
            )

            Text(
                text = stringResource(R.string.active_trips_note),
                style = MaterialTheme.typography.bodySmall,
            )

            state.activeTrips.forEach { row ->
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.active_trip_row, row.pickupLabel, row.dropoffLabel),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.semantics { testTag = "active_trip_row_${row.rideId}" },
                    )
                    Text(
                        text = stringResource(statusLabelRes(row.status)),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { testTag = "active_status_${row.rideId}" },
                    )
                    Button(
                        onClick = { onOpenTrip(row.rideId) },
                        modifier = Modifier.semantics { testTag = "active_trip_open_${row.rideId}" },
                    ) {
                        Text(stringResource(R.string.active_trip_open))
                    }
                }
            }
        }
    }
}
