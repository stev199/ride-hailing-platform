package com.ridehailing.core.map

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.ridehailing.core.data.db.PlaceEntity
import com.ridehailing.core.ui.ListRow
import com.ridehailing.core.ui.MonoAvatar
import com.ridehailing.core.ui.MonoBody
import com.ridehailing.core.ui.MonoBodyStrong
import com.ridehailing.core.ui.MonoCard
import com.ridehailing.core.ui.MonoChip
import com.ridehailing.core.ui.MonoIcons
import com.ridehailing.core.ui.MonoSheet
import com.ridehailing.core.ui.MonoTitle
import com.ridehailing.core.ui.SearchPill
import com.ridehailing.core.ui.StatusChip
import java.util.Calendar
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Rider main screen (P2-2 map + P4-4 booking; ux-overhaul board-02): full-screen mono
 * map, floating search pill with the profile avatar (board-02), saved-place quick chips,
 * live local search results (tap = assign to the ACTIVE pickup/drop-off slot), and the
 * bottom mono sheet in the board-02 order: time-of-day greeting (real display name when
 * signed in), "Where are we going?", a search-destination row (Now chip) that focuses
 * the pill, saved/recent venue rows with honest distance trailing, then the driver-
 * beacon chip and the booking surface.
 */
@Composable
fun RiderMapScreen(
    config: MapConfig,
    modifier: Modifier = Modifier,
    riderName: String? = null,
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
    val searchFocus = remember { FocusRequester() }

    // Board-03: the dedicated search screen + the long-press location picker.
    var searchOpen by remember { mutableStateOf(false) }
    var pickOnMap by remember { mutableStateOf(false) }
    var droppedPin by remember { mutableStateOf<MapPin?>(null) }
    val context = LocalContext.current
    val catalog = remember { VenueCatalog.load(context) }
    val droppedPinLabel = stringResource(R.string.map_dropped_pin)
    val pinPickHint = stringResource(R.string.map_pick_hint)
    val pinSetPickup = stringResource(R.string.map_pin_set_pickup)
    val pinSetDropoff = stringResource(R.string.map_pin_set_dropoff)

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
            pinMarker = droppedPin,
            onMapLongClick = { lat, lng ->
                // Board-03: long-press = drop a pin and fill the ACTIVE booking slot.
                // Snapping to a nearby catalog venue keeps the label human (250m radius).
                val snapped = catalog
                    .map { v -> Triple(v.name, v.lat, v.lng) to distanceMeters(lat, lng, v.lat, v.lng) }
                    .minByOrNull { it.second }
                    ?.takeIf { it.second <= 250.0 }
                val label = snapped?.first?.first ?: droppedPinLabel
                val place = if (snapped != null) {
                    BookingPlace(snapped.first.first, snapped.first.second, snapped.first.third)
                } else {
                    BookingPlace(label, lat, lng)
                }
                droppedPin = MapPin(place.lat, place.lng)
                pickOnMap = false
                bookingVm.onPlaceTapped(place)
                placesVm.addPlace(place.name, place.lat, place.lng)
            },
            modifier = Modifier.fillMaxSize(),
        )

        if (searchOpen) {
            // Board-03 dedicated search (full screen overlay above the map).
            SearchScreen(
                config = config,
                placesVm = placesVm,
                bucketsVm = bucketsVm,
                onBack = { searchOpen = false },
                onChooseOnMap = {
                    searchOpen = false
                    pickOnMap = true
                },
                onPick = { place ->
                    bookingVm.onPlaceTapped(BookingPlace(place.name, place.lat, place.lng))
                    searchOpen = false
                },
                modifier = Modifier.fillMaxSize(),
            )
            return@Box
        }
        if (pickOnMap) {
            // Honest hint while the picker is armed (board-03 escape hatch landing).
            MonoCard(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 70.dp),
            ) {
                Text(
                    text = stringResource(R.string.map_pick_hint),
                    style = MonoBodyStrong,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }
        if (droppedPin != null) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = if (pickOnMap) 130.dp else 70.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StatusChip(
                    text = if (booking.assigning == com.ridehailing.core.map.AssignTarget.DROPOFF) {
                        pinSetPickup
                    } else {
                        pinSetDropoff
                    },
                    leading = MonoIcons.Pin,
                    modifier = Modifier
                        .semantics { testTag = "map_pin_chip" }
                        .let { m -> m.then(Modifier.clickable { droppedPin = null }) },
                )
            }
        }

        Column(modifier = Modifier.fillMaxSize()) {
            // Board-02: floating mono search pill + profile avatar tile.
            SearchPill(
                query = query,
                onQueryChange = placesVm::onQueryChange,
                placeholder = stringResource(R.string.map_search_hint),
                // Tag via the PARAM, not modifier.semantics: SearchPill routes the param
                // onto the inner BasicTextField (the only node that can carry
                // RequestFocus); a modifier-level tag lands on the Surface wrapper and
                // performTextReplacement fails (CI rounds 4-6).
                testTag = "map_search",
                focusRequester = searchFocus,
                trailing = {
                    MonoAvatar(initial = avatarInitial(riderName), size = 34.dp)
                },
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
                            trailing = distanceLabel(config, place),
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
                // Board-02 quick chips: the real SAVED places first (the board's
                // Home/Work/Airport row), recents when nothing is saved yet.
                val chipPlaces = if (buckets.saved.isNotEmpty()) buckets.saved else recents
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                ) {
                    chipPlaces.take(3).forEach { place ->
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
                                trailing = distanceLabel(config, place),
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
                                trailing = distanceLabel(config, place),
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
                    // greeting carries the SIGNED-IN display name when the session has
                    // one - no invented persona. The sheet content scrolls (bounded
                    // height): the board adds greeting/search/place rows to the booking
                    // card, which alone overflowed small panes in CI round 15l. The
                    // sheet DRAGS DOWN to a peek bar (board-01 spring motion).
                    MonoSheet(peekLabel = stringResource(R.string.home_where_to)) {
                        Column(
                            modifier = Modifier
                                // heightIn FIRST (outer), then the scroll: the other
                                // order made the column a FIXED 520dp box whose children
                                // past the budget measured 0x0 (CI run 47410847654 dump).
                                .heightIn(max = 520.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                        Text(
                            text = greeting(riderName),
                            style = MonoBody,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(stringResource(R.string.home_where_to), style = MonoTitle)
                        // Board-02 "Search destination" row (Now chip): opens the DEDICATED
                        // search screen (board-03) - back button, filter chips, venue
                        // results and the Choose-on-map escape hatch.
                        SearchPill(
                            query = "",
                            onQueryChange = {},
                            placeholder = stringResource(R.string.home_search_destination),
                            readOnly = true,
                            onClick = { searchOpen = true },
                            testTag = "home_search_destination",
                            trailing = {
                                StatusChip(text = stringResource(R.string.home_search_now))
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 10.dp),
                        )
                        val sheetPlaces = if (buckets.saved.isNotEmpty()) buckets.saved else recents
                        sheetPlaces.take(3).forEach { place ->
                            ListRow(
                                title = place.name,
                                icon = if (buckets.saved.any { it.placeId == place.placeId }) MonoIcons.Pin else MonoIcons.Clock,
                                subtitle = if (buckets.saved.any { it.placeId == place.placeId }) {
                                    null
                                } else {
                                    stringResource(R.string.home_row_recent)
                                },
                                trailing = distanceLabel(config, place),
                                onClick = {
                                    placesVm.onPlaceSelected(place)
                                    bookingVm.onPlaceTapped(
                                        BookingPlace(place.name, place.lat, place.lng),
                                    )
                                },
                                testTag = "home_sheet_${place.placeId}",
                            )
                        }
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
}

/** Avatar initial from the signed-in display name; "?" keeps it honest when unknown. */
private fun avatarInitial(riderName: String?): String =
    riderName?.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?"

/** Time-of-day greeting (board-02): real name when the session carries one. */
@Composable
private fun greeting(riderName: String?): String {
    val hour = remember { Calendar.getInstance().get(Calendar.HOUR_OF_DAY) }
    return when {
        hour < 12 && riderName != null -> stringResource(R.string.home_greeting_morning_name, riderName)
        hour < 12 -> stringResource(R.string.home_greeting_morning)
        hour < 18 && riderName != null -> stringResource(R.string.home_greeting_afternoon_name, riderName)
        hour < 18 -> stringResource(R.string.home_greeting_afternoon)
        riderName != null -> stringResource(R.string.home_greeting_evening_name, riderName)
        else -> stringResource(R.string.home_greeting_evening)
    }
}

/** Straight-line distance from the map center (honest v1: no routing distance yet). */
private fun distanceLabel(config: MapConfig, place: PlaceEntity): String {
    val meters = distanceMeters(
        lat1 = config.centerLat,
        lon1 = config.centerLng,
        lat2 = place.lat,
        lon2 = place.lng,
    )
    return if (meters < 950) {
        String.format(Locale.US, "%.0f m", meters)
    } else {
        String.format(Locale.US, "%.1f km", meters / 1000.0)
    }
}

private fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val rad = Math.PI / 180.0
    val dLat = (lat2 - lat1) * rad
    val dLon = (lon2 - lon1) * rad
    val a = sin(dLat / 2) * sin(dLat / 2) + cos(lat1 * rad) * cos(lat2 * rad) * sin(dLon / 2) * sin(dLon / 2)
    return 6_371_000.0 * 2 * atan2(sqrt(a), sqrt(1 - a))
}
