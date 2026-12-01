package com.ridehailing.core.map

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ridehailing.core.data.db.PlaceDao
import com.ridehailing.core.data.db.PlaceEntity
import com.ridehailing.core.data.db.PLACE_SOURCE_RECENT
import com.ridehailing.core.data.db.RideEntity
import com.ridehailing.core.data.db.RideStatus
import com.ridehailing.core.data.rides.RideRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * P9-5 android history surface (r52f UI half of the r52a backend + r52c core-data
 * slices). State over the LOCAL-FIRST flow: [RideRepository.history] is the Room
 * truth, the filter Apply re-syncs server-side ([RideRepository.remoteHistory] /
 * [RideRepository.driverRemoteHistory] - rows upsert by server id) and the UI
 * filters what it renders client-side, so offline rows keep rendering and a filter
 * never blanks the card silently.
 *
 * Receipt (r52c contract): [RideRepository.fetchReceipt] returns the raw PDF bytes
 * (participant-only + COMPLETED-only on the server, verbatim wire codes). THIS
 * class is the caller that writes the cache file (cacheDir/receipts, no storage
 * permission); the card shares it via FileProvider (app-manifest provider,
 * ${applicationId}.files authority).
 *
 * Rebook (r52a honesty: client-side prefill, no backend surface): seeds the ride's
 * pickup + dropoff into the local recents ([PlaceDao], source RECENT) so they are
 * one tap away in the Home-tab booking flow. Cross-tab ViewModel plumbing is
 * deliberately NOT pretended - the card says what it did.
 *
 * Honest v1 scope: the STATUS + date-window filters ride the server; the ride TYPE
 * filter is admin-side only (r52b TripsPage) - the Room row model carries no
 * rideType column, and faking a type chip that cannot render would be dishonest.
 */
@HiltViewModel
class HistoryViewModel @Inject constructor(
    private val rides: RideRepository,
    private val placeDao: PlaceDao,
    @ApplicationContext private val appContext: Context,
) : ViewModel() {

    data class UiState(
        val rows: List<RideEntity> = emptyList(),
        /** null = all statuses; else the server status name (COMPLETED / CANCELLED). */
        val statusFilter: String? = null,
        /** null = all time; else trailing days for the from bound. */
        val windowDays: Int? = null,
        val syncing: Boolean = false,
        /** receipt server-id currently being fetched (per-row busy). */
        val receiptBusyFor: String? = null,
        /** verbatim wire code of the last failed receipt fetch (receipt_not_ready / receipt_forbidden / network_error). */
        val receiptError: String? = null,
        /** File of the last successfully written receipt PDF (the card shares it). */
        val receiptReady: File? = null,
        /** rebook-seeded pickup/dropoff labels (the honest "what happened" note). */
        val rebookSeeded: String? = null,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    init {
        // Local-first: collect Room history and apply the CURRENT filter client-side.
        viewModelScope.launch {
            rides.history().collect { all ->
                _state.update { it.copy(rows = applyFilters(all, it.statusFilter, it.windowDays)) }
            }
        }
    }

    /** Apply: server sync with the chosen filters, then the local flow re-filters. */
    fun applyFilters(statusFilter: String?, windowDays: Int?, driverMode: Boolean) {
        _state.update { it.copy(statusFilter = statusFilter, windowDays = windowDays, syncing = true) }
        viewModelScope.launch {
            val fromSec = windowDays?.let { System.currentTimeMillis() / 1000 - it.toLong() * 24 * 60 * 60 }
            if (driverMode) {
                rides.driverRemoteHistory(status = statusFilter, fromSec = fromSec)
            } else {
                rides.remoteHistory(status = statusFilter, fromSec = fromSec)
            }
            _state.update { it.copy(syncing = false) }
        }
    }

    /**
     * Receipt re-download: PDF bytes -> cacheDir/receipts/ride-<serverId>.pdf (older
     * files pruned), exposed via [UiState.receiptReady] for the card's FileProvider
     * share sheet. Errors VERBATIM (r52c codes). The write is IO-dispatcher work.
     */
    fun requestReceipt(serverId: String) {
        if (_state.value.receiptBusyFor != null) return
        _state.update { it.copy(receiptBusyFor = serverId, receiptError = null, receiptReady = null) }
        viewModelScope.launch {
            when (val r = rides.fetchReceipt(serverId)) {
                is RideRepository.ReceiptResult.Pdf -> {
                    val file = withContext(Dispatchers.IO) { writeReceiptFile(r.bytes, serverId) }
                    _state.update { it.copy(receiptBusyFor = null, receiptReady = file) }
                }
                is RideRepository.ReceiptResult.Error ->
                    _state.update { it.copy(receiptBusyFor = null, receiptError = r.code) }
            }
        }
    }

    /** Rebook prefill (honest v1): seed pickup + dropoff as local recents. */
    fun rebookFromRide(ride: RideEntity) {
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            placeDao.upsert(
                PlaceEntity(
                    placeId = "rebook-${ride.rideId}-pickup", name = ride.pickupLabel,
                    lat = ride.pickupLat, lng = ride.pickupLng,
                    source = PLACE_SOURCE_RECENT, lastUsedMs = now,
                ),
            )
            placeDao.upsert(
                PlaceEntity(
                    placeId = "rebook-${ride.rideId}-dropoff", name = ride.dropoffLabel,
                    lat = ride.dropoffLat, lng = ride.dropoffLng,
                    source = PLACE_SOURCE_RECENT, lastUsedMs = now - 1,
                ),
            )
            _state.update {
                it.copy(rebookSeeded = "${ride.pickupLabel} > ${ride.dropoffLabel}")
            }
        }
    }

    fun consumeReceiptReady() = _state.update { it.copy(receiptReady = null) }

    fun consumeRebookNotice() = _state.update { it.copy(rebookSeeded = null) }

    /** Client-side filter over the Room truth (status match + trailing window). */
    private fun applyFilters(all: List<RideEntity>, status: String?, windowDays: Int?): List<RideEntity> =
        all
            .filter { row -> status == null || row.status == RideStatus.valueOf(status) }
            .filter { row ->
                val days = windowDays ?: return@filter true
                row.createdAtMs >= System.currentTimeMillis() - days.toLong() * 24 * 60 * 60 * 1000
            }
            .sortedByDescending { it.createdAtMs }

    /** PDF bytes -> cacheDir/receipts/ride-<serverId>.pdf; keeps the newest [RECEIPT_CACHE_KEEP]. */
    private suspend fun writeReceiptFile(bytes: ByteArray, serverId: String): File {
        val dir = File(appContext.cacheDir, "receipts")
        withContext(Dispatchers.IO) {
            dir.mkdirs()
            dir.listFiles()?.sortedBy { it.lastModified() }?.dropLast(RECEIPT_CACHE_KEEP - 1)
                ?.forEach { it.delete() }
            File(dir, "ride-$serverId.pdf").writeBytes(bytes)
        }
        return File(dir, "ride-$serverId.pdf")
    }

    companion object {
        const val RECEIPT_CACHE_KEEP = 5

        /** Status chips the card renders (the server-side subset the local enum keeps). */
        val STATUS_CHIPS = listOf("COMPLETED", "CANCELLED")

        /** Date-window chips (trailing days; null = all time). */
        val WINDOW_CHIPS = listOf(7, 30)
    }
}
