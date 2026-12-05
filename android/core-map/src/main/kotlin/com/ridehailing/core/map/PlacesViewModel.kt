package com.ridehailing.core.map

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ridehailing.core.data.db.PlaceDao
import com.ridehailing.core.data.di.ClockMs
import com.ridehailing.core.data.db.PlaceEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Local search state for the map screens (P2-2). Runs against the LOCAL place history
 * FIRST (offline-first) and merges the bundled venue catalog on top - board-03 search
 * shows real results even on a FRESH INSTALL (the history is empty until the first
 * booking). The remote Photon geocoder stays a future merge source.
 */
@HiltViewModel
class PlacesViewModel @Inject constructor(
    private val placeDao: PlaceDao,
    @dagger.hilt.android.qualifiers.ApplicationContext appContext: android.content.Context,
    @ClockMs private val clockMs: () -> Long = DEFAULT_CLOCK,
) : ViewModel() {

    /** Parsed once per ViewModel (asset-backed); empty list degrades to history-only. */
    private val catalog = VenueCatalog.load(appContext)

    val recentPlaces: StateFlow<List<PlaceEntity>> =
        placeDao.recent(limit = 5).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query

    private val _results = MutableStateFlow<List<PlaceEntity>>(emptyList())
    val results: StateFlow<List<PlaceEntity>> = _results

    fun onQueryChange(raw: String) {
        _query.value = raw
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            _results.value = emptyList()
            return
        }
        viewModelScope.launch {
            val room = placeDao.searchByName(PlaceDao.escapeLike(trimmed), limit = 10)
            val catalogHits = VenueCatalog.matches(catalog, trimmed)
                .map { it.toPlaceEntity() }
                .filter { venue -> room.none { row -> row.name.equals(venue.name, ignoreCase = true) } }
            _results.value = room + catalogHits
        }
    }

    fun onPlaceSelected(place: PlaceEntity) {
        viewModelScope.launch {
            placeDao.upsert(place.copy(lastUsedMs = clockMs()))
        }
    }

    fun addPlace(name: String, lat: Double, lng: Double) {
        viewModelScope.launch {
            placeDao.upsert(
                PlaceEntity(
                    placeId = "local-${clockMs()}-${name.hashCode()}",
                    name = name.trim(),
                    lat = lat,
                    lng = lng,
                    source = com.ridehailing.core.data.db.PLACE_SOURCE_RECENT,
                    lastUsedMs = clockMs(),
                ),
            )
        }
    }

    private companion object {
        val DEFAULT_CLOCK: () -> Long = System::currentTimeMillis
    }
}
