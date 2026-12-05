package com.ridehailing.core.map

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * Bundled venue catalog (board-03 RESULTS): real city landmarks shipped with the APK so
 * SEARCH WORKS ON A FRESH INSTALL - the local place history (Room) is empty until the
 * rider actually books something. The demo city is Monaco (the tileserver extract + the
 * seeded +377 accounts), so the catalog lists real Monaco venues with their real
 * coordinates; entries are OFFLINE by construction (no network at search time).
 */
object VenueCatalog {

    @Serializable
    data class Venue(val name: String, val address: String, val lat: Double, val lng: Double)

    /** Injectable indirection so JVM unit tests can supply a catalog without assets. */
    fun interface Source {
        fun load(): List<Venue>
    }

    /** Production source: reads the bundled asset once per process. */
    class AssetSource(private val context: Context) : Source {
        override fun load(): List<Venue> = VenueCatalog.load(context)
    }

    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var cached: List<Venue>? = null

    /** Parse the asset once per process; empty (never null) when the asset is unreadable. */
    fun load(context: Context): List<Venue> {
        cached?.let { return it }
        return try {
            val parsed = context.assets.open("venues_monaco.json").bufferedReader().use { raw ->
                json.decodeFromString(ListSerializer(Venue.serializer()), raw.readText())
            }
            cached = parsed
            parsed
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** Case-insensitive contains match against name AND address, ranked by name hit first. */
    fun matches(venues: List<Venue>, query: String): List<Venue> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val nameHits = venues.filter { it.name.contains(q, ignoreCase = true) }
        val addressHits = venues.filter { venue ->
            venue.address.contains(q, ignoreCase = true) &&
                nameHits.none { it.name == venue.name }
        }
        return nameHits + addressHits
    }

}

/** Catalog entry -> the PlaceEntity shape the booking flow already consumes. */
fun VenueCatalog.Venue.toPlaceEntity(): com.ridehailing.core.data.db.PlaceEntity =
    com.ridehailing.core.data.db.PlaceEntity(
        placeId = "cat-$lat-$lng",
        name = name,
        lat = lat,
        lng = lng,
        source = com.ridehailing.core.data.db.PLACE_SOURCE_RECENT,
        lastUsedMs = 0L,
    )
