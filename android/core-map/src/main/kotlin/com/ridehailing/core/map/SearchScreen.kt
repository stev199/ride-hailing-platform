package com.ridehailing.core.map

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.ridehailing.core.data.db.PlaceEntity
import com.ridehailing.core.ui.ListRow
import com.ridehailing.core.ui.MonoBody
import com.ridehailing.core.ui.MonoBodyStrong
import com.ridehailing.core.ui.MonoButton
import com.ridehailing.core.ui.MonoCaption
import com.ridehailing.core.ui.MonoChip
import com.ridehailing.core.ui.MonoIcons
import com.ridehailing.core.ui.MonoTitle
import com.ridehailing.core.ui.SearchPill
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Board-03 dedicated search screen (the PDF's second flow): back button + full-width
 * query field, filter chips (All / Saved / Recent / Visited), live RESULTS (local
 * history + bundled venue catalog), SAVED, VISITED · works offline, and the
 * "Choose on map" escape hatch that hands control to the map long-press picker.
 */
@Composable
fun SearchScreen(
    config: MapConfig,
    placesVm: PlacesViewModel,
    bucketsVm: PlacesCardViewModel,
    onBack: () -> Unit,
    onChooseOnMap: () -> Unit,
    onPick: (PlaceEntity) -> Unit,
    modifier: Modifier = Modifier,
) {
    val query by placesVm.query.collectAsState()
    val results by placesVm.results.collectAsState()
    val buckets by bucketsVm.buckets.collectAsState()
    var filter by remember { mutableStateOf("all") }
    val focus = remember { FocusRequester() }
    // Catalog addresses render as the subtitle of cat- results (board-03 rows).
    val context = androidx.compose.ui.platform.LocalContext.current
    val addresses = remember(context) {
        VenueCatalog.load(context).associate { it.name to it.address }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .imePadding()
            .background(MaterialTheme.colorScheme.background),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Circular back tile (board-03 header).
            Surface(
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.surface,
                shadowElevation = 2.dp,
                modifier = Modifier
                    .size(44.dp)
                    .semantics { testTag = "search_back" }
                    .let { m -> m.then(Modifier.clickable { onBack() }) },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    androidx.compose.material3.Icon(
                        MonoIcons.Back,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            Box(Modifier.weight(1f)) {
                SearchPill(
                    query = query,
                    onQueryChange = placesVm::onQueryChange,
                    placeholder = stringResource(R.string.map_search_hint),
                    testTag = "search_field",
                    focusRequester = focus,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        androidx.compose.runtime.LaunchedEffect(Unit) {
            runCatching { focus.requestFocus() }
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
        ) {
            FilterChip("all", stringResource(R.string.search_filter_all), filter) { filter = it }
            FilterChip("saved", stringResource(R.string.search_filter_saved), filter) { filter = it }
            FilterChip("recent", stringResource(R.string.search_filter_recent), filter) { filter = it }
            FilterChip("visited", stringResource(R.string.search_filter_visited), filter) { filter = it }
        }

        Column(
            modifier = Modifier.padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (filter == "all" && results.isNotEmpty()) {
                SectionHeader(stringResource(R.string.search_results_section))
                results.take(6).forEach { place ->
                    ListRow(
                        title = place.name,
                        subtitle = venueSubtitle(place, addresses),
                        icon = MonoIcons.Pin,
                        trailing = kmLabel(config, place.lat, place.lng),
                        onClick = {
                            placesVm.onPlaceSelected(place)
                            onPick(place)
                        },
                        testTag = "search_result_${place.placeId}",
                    )
                }
            }
            if (filter == "all" || filter == "saved") {
                if (buckets.saved.isNotEmpty()) {
                    SectionHeader(stringResource(R.string.home_saved_section))
                    buckets.saved.take(4).forEach { place ->
                        ListRow(
                            title = place.name,
                            icon = MonoIcons.Pin,
                            trailing = kmLabel(config, place.lat, place.lng),
                            onClick = {
                                placesVm.onPlaceSelected(place)
                                onPick(place)
                            },
                            testTag = "search_saved_${place.placeId}",
                        )
                    }
                }
            }
            if (filter == "all" || filter == "recent") {
                if (buckets.recent.isNotEmpty()) {
                    SectionHeader(stringResource(R.string.home_row_recent))
                    buckets.recent.take(4).forEach { place ->
                        ListRow(
                            title = place.name,
                            icon = MonoIcons.Clock,
                            trailing = kmLabel(config, place.lat, place.lng),
                            onClick = {
                                placesVm.onPlaceSelected(place)
                                onPick(place)
                            },
                            testTag = "search_recent_${place.placeId}",
                        )
                    }
                }
            }
            if (filter == "all" || filter == "visited") {
                if (buckets.visited.isNotEmpty()) {
                    SectionHeader(stringResource(R.string.home_visited_section))
                    buckets.visited.take(4).forEach { place ->
                        ListRow(
                            title = place.name,
                            subtitle = stringResource(R.string.search_visited_times),
                            icon = MonoIcons.Clock,
                            trailing = stringResource(R.string.search_offline_badge),
                            onClick = {
                                placesVm.onPlaceSelected(place)
                                onPick(place)
                            },
                            testTag = "search_visited_${place.placeId}",
                        )
                    }
                }
            }
            if (filter == "all" && results.isEmpty() && buckets.saved.isEmpty() &&
                buckets.visited.isEmpty() && buckets.recent.isEmpty() && query.isBlank()
            ) {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = stringResource(R.string.search_empty_hint),
                    style = MonoBody,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(8.dp))
            // Board-03 escape hatch: hand control to the map long-press picker.
            MonoButton(
                text = stringResource(R.string.map_choose_on_map),
                onClick = onChooseOnMap,
                variant = com.ridehailing.core.ui.MonoButtonVariant.SECONDARY,
                testTag = "search_choose_on_map",
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun FilterChip(
    key: String,
    label: String,
    current: String,
    onPick: (String) -> Unit,
) {
    val selected = key == current
    MonoChip(
        text = label,
        onClick = { onPick(key) },
        // Selected chip = solid black per the mono kit (board-03 All chip).
        selected = selected,
        testTag = "search_filter_$key",
    )
}

/** MonoChip has no `selected` param - wrap: selected chips render the inverse style. */
@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text.uppercase(),
        style = MonoCaption,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 8.dp),
    )
}

/** Address line for a result: catalog venues carry their real address, history rows none. */
@Composable
private fun venueSubtitle(place: PlaceEntity, addresses: Map<String, String>): String? =
    if (place.placeId.startsWith("cat-")) addresses[place.name] else null

internal fun kmLabel(config: MapConfig, lat: Double, lng: Double): String {
    val rad = Math.PI / 180.0
    val dLat = (lat - config.centerLat) * rad
    val dLng = (lng - config.centerLng) * rad
    val a = sin(dLat / 2) * sin(dLat / 2) +
        cos(config.centerLat * rad) * cos(lat * rad) * sin(dLng / 2) * sin(dLng / 2)
    val meters = 6_371_000.0 * 2 * atan2(sqrt(a), sqrt(1 - a))
    return when {
        meters < 950 -> String.format(Locale.US, "%.0f m", meters)
        else -> String.format(Locale.US, "%.1f km", meters / 1000.0)
    }
}
