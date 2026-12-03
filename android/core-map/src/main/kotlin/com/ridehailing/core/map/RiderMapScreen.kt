package com.ridehailing.core.map

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.ridehailing.core.ui.ListRow
import com.ridehailing.core.ui.MonoBody
import com.ridehailing.core.ui.MonoCard
import com.ridehailing.core.ui.MonoChip
import com.ridehailing.core.ui.MonoIcons
import com.ridehailing.core.ui.MonoSheet
import com.ridehailing.core.ui.MonoTitle
import com.ridehailing.core.ui.SearchPill
import com.ridehailing.core.ui.StatusChip

/**
 * Rider main screen (P2-2 map + P4-4 booking; ux-overhaul board-02): full-screen
 * self-hosted mono map, floating search pill on top with saved/recents quick chips,
 * live local search results (tap = assign to the ACTIVE pickup/drop-off slot), and the
 * bottom mono sheet switching between the booking flow and the active trip. Dispatch /
 * nearby drivers land with Phase 5.
 */
@Composable
fun RiderMapScreen(
    config: MapConfig,
    modifier: Modifier = Modifier,
) {
    val placesVm: PlacesViewModel = hiltViewModel()
    val bucketsVm: PlacesCardViewModel = hiltViewModel()
    val bookingVm: BookingViewModel = hiltViewModel()
    val offlineVm: OfflineRideViewModel = hiltViewModel()
    val recents by placesVm.recentPlaces.collectAsState()
    val buckets by bucketsVm.buckets.collectAsState()
    val query by placesVm.query.collectAsState()
    val results by placesVm.results.collectAsState()
    val booking by bookingVm.state.collectAsState()
    val meshBeacons by offlineVm.meshBeacons.collectAsState()

    // M-4c slice 3: beacon markers on the cached map. Georeferencing v1 assumes the
    // rider sits at the map camera center (the city extract center) - real GPS offsets
    // land with the location work; the beacons are RELATIVE meter offsets by privacy
    // design, so the conversion is one linear deg-per-meter step.
    val beaconMarkers = remember(config, meshBeacons) {
        meshBeacons.map { b ->
            val latDeg = b.latOffsetM / 111_320.0
            val lngDeg = b.lonOffsetM / (111_320.0 * Math.cos(Math.toRadians(config.centerLat)))
            BeaconMapMarker(config.centerLat + latDeg, config.centerLng + lngDeg)
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        MapScreen(
            config = config,
            beaconMarkers = beaconMarkers,
            modifier = Modifier.fillMaxSize(),
        )

        Column(modifier = Modifier.fillMaxSize()) {
            // Board-02: floating mono search pill.
            SearchPill(
                query = query,
                onQueryChange = placesVm::onQueryChange,
                placeholder = stringResource(R.string.map_search_hint),
                // Tag via the PARAM, not modifier.semantics: SearchPill routes the param
                // onto the inner BasicTextField (the only node that can carry
                // RequestFocus); a modifier-level tag lands on the Surface wrapper and
                // performTextReplacement fails (CI rounds 4-6).
                testTag = "map_search",
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
            )
            if (results.isNotEmpty()) {
                MonoCard(modifier = Modifier.padding(horizontal = 12.dp)) {
                    results.take(3).forEach { place ->
                        ListRow(
                            title = place.name,
                            icon = MonoIcons.Pin,
                            onClick = {
                                // Same tap feeds BOTH: place history (recents) and
                                // the active booking slot (P4-4 assign flow).
                                placesVm.onPlaceSelected(place)
                                bookingVm.onPlaceTapped(
                                    BookingPlace(place.name, place.lat, place.lng),
                                )
                            },
                            testTag = "map_result_${place.placeId}",
                        )
                    }
                }
            } else if (recents.isNotEmpty()) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                ) {
                    recents.take(3).forEach { place ->
                        MonoChip(
                            text = place.name,
                            onClick = {
                                placesVm.onPlaceSelected(place)
                                bookingVm.onPlaceTapped(
                                    BookingPlace(place.name, place.lat, place.lng),
                                )
                            },
                            testTag = "home_recent_${place.placeId}",
                        )
                    }
                }
                // Board-03 sections under the quick chips: SAVED and VISITED · WORKS
                // OFFLINE (real Room buckets; visited stays empty until completed rides
                // and then renders nothing — honest zero-state, no invented places).
                Column(modifier = Modifier.padding(horizontal = 12.dp)) {
                    if (buckets.saved.isNotEmpty()) {
                        com.ridehailing.core.ui.SectionLabel(stringResource(R.string.home_saved_section))
                        buckets.saved.take(2).forEach { place ->
                            ListRow(
                                title = place.name,
                                icon = MonoIcons.Pin,
                                onClick = {
                                    placesVm.onPlaceSelected(place)
                                    bookingVm.onPlaceTapped(
                                        BookingPlace(place.name, place.lat, place.lng),
                                    )
                                },
                                testTag = "home_saved_${place.placeId}",
                            )
                        }
                    }
                    if (buckets.visited.isNotEmpty()) {
                        com.ridehailing.core.ui.SectionLabel(stringResource(R.string.home_visited_section))
                        buckets.visited.take(2).forEach { place ->
                            ListRow(
                                title = place.name,
                                icon = MonoIcons.Clock,
                                onClick = {
                                    placesVm.onPlaceSelected(place)
                                    bookingVm.onPlaceTapped(
                                        BookingPlace(place.name, place.lat, place.lng),
                                    )
                                },
                                testTag = "home_visited_${place.placeId}",
                            )
                        }
                    }
                }
            }

            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                if (booking.trip != null) {
                    Column {
                        TripCard(
                            state = booking,
                            onCancelTapped = bookingVm::cancelTapped,
                            onSelectReason = bookingVm::selectCancelReason,
                            onConfirmCancel = bookingVm::confirmCancelStep,
                            onDismissReasonStep = bookingVm::dismissCancelStep,
                            onDismissCancelError = bookingVm::clearCancelError,
                            onRateTapped = bookingVm::openRatingStep,
                            onRateStars = bookingVm::setRatingStars,
                            onRateComment = bookingVm::setRatingComment,
                            onRateTip = bookingVm::setRatingTip,
                            onRateSubmit = bookingVm::submitRating,
                            onRateDismiss = bookingVm::dismissRatingStep,
                            onReportTapped = bookingVm::openReportStep,
                            onReportCategory = bookingVm::setReportCategory,
                            onReportDescription = bookingVm::setReportDescription,
                            onReportSubmit = bookingVm::submitReport,
                            onReportDismiss = bookingVm::dismissReportStep,
                            // P8-5 live-trip comms
                            onChatOpen = bookingVm::openChat,
                            onChatClose = bookingVm::closeChat,
                            onChatInput = bookingVm::setChatInput,
                            onChatSend = bookingVm::sendChat,
                            onShareTapped = bookingVm::mintShare,
                            // P8-6 safety (SOS + check-in)
                            onSafetyOpen = bookingVm::openSafety,
                            onSafetyClose = bookingVm::closeSafety,
                            onSosArm = bookingVm::armSos,
                            onSosConfirm = bookingVm::confirmSos,
                            onSosDisarm = bookingVm::disarmSos,
                            onCheckinNote = bookingVm::setCheckinNote,
                            onCheckin = bookingVm::checkin,
                        )
                        // P8-4: back to the trips list + booking (one trip screen at a time).
                        OutlinedButton(
                            onClick = bookingVm::closeTrip,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp)
                                .semantics { testTag = "trip_screen_close" },
                        ) {
                            Text(stringResource(R.string.trip_screen_close))
                        }
                    }
                } else {
                    // Board-02: one mono bottom sheet hosting the booking surface. The
                    // greeting has no rider name behind it (no profile endpoint is
                    // consumed yet) so it stays honest - no invented persona.
                    MonoSheet {
                        Text(
                            stringResource(R.string.home_greeting),
                            style = MonoBody,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(stringResource(R.string.home_where_to), style = MonoTitle)
                        Row(
                            modifier = Modifier.padding(top = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            StatusChip(
                                text = stringResource(R.string.mesh_ride_beacons, meshBeacons.size),
                                leading = MonoIcons.Shield,
                                modifier = Modifier.semantics { testTag = "home_beacon_count" },
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        // P8-4: the rider's other active trips (empty list renders nothing).
                        ActiveTripsCard(
                            state = booking,
                            onOpenTrip = bookingVm::openTrip,
                        )
                        BookingCard(
                            state = booking,
                            recents = recents,
                            onPlace = { place ->
                                bookingVm.onPlaceTapped(place)
                                placesVm.addPlace(place.name, place.lat, place.lng)
                            },
                            onAssignTarget = bookingVm::setAssignTarget,
                            onSelectRideType = bookingVm::selectRideType,
                            onNoteChange = bookingVm::setNote,
                            onPromoChange = bookingVm::setPromo,
                            onBook = bookingVm::book,
                            onToggleSchedule = bookingVm::toggleScheduleLater,
                            onScheduleMinutes = bookingVm::setScheduleMinutes,
                            onSchedule = bookingVm::schedule,
                        )
                        // M-4c slice 3: the offline-ride surface (beacons + estimate +
                        // quote timeline). Rides the SAME pickup/dropoff/ride-type the
                        // online booking holds; the on-device estimator does the math
                        // offline from the cached signed bundle.
                        OfflineRideCard(
                            pickup = booking.pickup,
                            dropoff = booking.dropoff,
                            rideType = booking.selectedRideType,
                        )
                        // P8-3: the rider's booking intents (empty list renders nothing).
                        ScheduledTripsCard(
                            state = booking,
                            onCancel = bookingVm::cancelScheduled,
                            onReschedule = bookingVm::startReschedule,
                            onEditMinutes = bookingVm::setEditMinutes,
                            onApplyReschedule = bookingVm::applyReschedule,
                            onDismissEdit = bookingVm::cancelReschedule,
                        )
                    }
                }
            }
        }
    }
}
