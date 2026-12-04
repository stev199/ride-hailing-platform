package com.ridehailing.core.map

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.ridehailing.core.data.db.PLACE_SOURCE_SAVED
import com.ridehailing.core.data.db.PLACE_SOURCE_VISITED
import com.ridehailing.core.ui.MonoBody
import com.ridehailing.core.ui.MonoBodyStrong
import com.ridehailing.core.ui.MonoButton
import com.ridehailing.core.ui.MonoCaption
import com.ridehailing.core.ui.MonoChip
import com.ridehailing.core.ui.MonoIcons
import com.ridehailing.core.ui.MonoInput
import com.ridehailing.core.ui.ListRow
import com.ridehailing.core.ui.MonoTitle

/**
 * Places card (P3-3 "visited places"; ux-overhaul board-03 Saved places section): the
 * offline-first place history bucketed by source, with save/unsave + delete. Adding
 * uses the map center in v1 (map-tap picking lands with the booking flow, Phase 4);
 * the visited bucket is empty by construction until completed rides exist (Phase 4+)
 * and says so honestly. Board-03/08 look: mono input + ListRow venue rows with chips.
 */
@Composable
fun PlacesCard(
    config: MapConfig,
    modifier: Modifier = Modifier,
) {
    val vm: PlacesCardViewModel = hiltViewModel()
    val buckets by vm.buckets.collectAsState()
    var newName by rememberSaveable { mutableStateOf("") }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(text = stringResource(R.string.places_title), style = MonoTitle)

        MonoInput(
            value = newName,
            onValueChange = { newName = it },
            label = stringResource(R.string.places_addLabel),
            modifier = Modifier.semantics { testTag = "places_add_name" },
        )
        MonoButton(
            text = stringResource(R.string.places_add),
            onClick = {
                vm.addAt(newName, config.centerLat, config.centerLng)
                newName = ""
            },
            enabled = newName.isNotBlank(),
            variant = com.ridehailing.core.ui.MonoButtonVariant.SECONDARY,
            modifier = Modifier.semantics { testTag = "places_add_submit" },
        )

        PlaceBucket(
            title = stringResource(R.string.places_saved),
            places = buckets.saved,
            emptyText = stringResource(R.string.places_savedEmpty),
            tagPrefix = "places_saved",
            onSaveLabel = stringResource(R.string.places_unsave),
            vm = vm,
        )
        PlaceBucket(
            title = stringResource(R.string.places_recent),
            places = buckets.recent,
            emptyText = stringResource(R.string.places_recentEmpty),
            tagPrefix = "places_recent",
            onSaveLabel = stringResource(R.string.places_save),
            vm = vm,
        )
        PlaceBucket(
            title = stringResource(R.string.places_visited),
            places = buckets.visited,
            emptyText = stringResource(R.string.places_visitedEmpty),
            tagPrefix = "places_visited",
            onSaveLabel = stringResource(R.string.places_save),
            vm = vm,
        )
    }
}

@Composable
private fun PlaceBucket(
    title: String,
    places: List<com.ridehailing.core.data.db.PlaceEntity>,
    emptyText: String,
    tagPrefix: String,
    onSaveLabel: String,
    vm: PlacesCardViewModel,
) {
    Column(modifier = Modifier.semantics { testTag = "$tagPrefix-bucket" }) {
        com.ridehailing.core.ui.SectionLabel(title)
        if (places.isEmpty()) {
            Text(
                text = emptyText,
                style = MonoCaption,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            places.take(3).forEach { place ->
                ListRow(
                    title = place.name,
                    icon = MonoIcons.Pin,
                    testTag = "$tagPrefix-${place.placeId}",
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(start = 54.dp)) {
                    MonoChip(text = onSaveLabel, onClick = { vm.toggleSave(place) })
                    MonoChip(text = stringResource(R.string.places_delete), onClick = { vm.delete(place) })
                }
            }
        }
    }
}
