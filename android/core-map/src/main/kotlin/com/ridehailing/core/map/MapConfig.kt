package com.ridehailing.core.map

/**
 * Configuration for every map surface (P2-2). The style URL points at the SELF-HOSTED
 * tileserver-gl instance (infra compose geo profile, OpenMapTiles MBTiles built by
 * infra/fetch-map-data.sh) - apps carry it in BuildConfig (MAP_STYLE_URL), overridable
 * per CI run with -Pmap.styleUrl=.
 *
 * ux-overhaul: display now uses the bundled MONO styles (assets/styles/mono-*.json, board
 * tokens) whose vector data + glyph fonts still come from the same self-hosted tileserver
 * — [dataUrlFrom]/[glyphsUrlFrom] derive both from the style origin, so CI overrides of
 * -Pmap.styleUrl keep working. [styleUrl] stays the offline-region download target.
 *
 * Phone-fix (2026-12): the self-hosted origin lives behind a TEMPORARY tunnel that dies,
 * which blanked the map on real phones. MapScreen now retries the same bundled mono style
 * against the PUBLIC OpenFreeMap endpoints ([FALLBACK_DATA_URL]/[FALLBACK_GLYPHS_URL]) —
 * OpenMapTiles schema + Noto Sans Regular glyphs, no API key, no account — so tiles render
 * whenever the device has internet, self-hosted or not. Self-hosted stays FIRST: the
 * offline-region download target and dev/CI path are unchanged.
 */
data class MapConfig(
    val styleUrl: String,
    val darkMap: Boolean = false,
    /** Initial camera center (defaults to the Monaco city extract used in dev/CI). */
    val centerLat: Double = DEFAULT_CENTER_LAT,
    val centerLng: Double = DEFAULT_CENTER_LNG,
    val zoom: Double = DEFAULT_ZOOM,
) {
    init {
        require(styleUrl.isNotBlank()) { "map styleUrl must not be blank" }
    }

    /** Asset path of the bundled mono style for this theme (light/dark variants). */
    val monoStyleAssetPath: String
        get() = if (darkMap) "styles/mono-dark.json" else "styles/mono-light.json"

    companion object {
        const val DEFAULT_CENTER_LAT: Double = 43.7384
        const val DEFAULT_CENTER_LNG: Double = 7.4246
        const val DEFAULT_ZOOM: Double = 12.5

        /**
         * City key sent with estimates/booking (P4-3/P4-4). v1 dev/CI stack seeds and
         * tiles exactly this city (infra compose + fetch-map-data.sh Monaco extract);
         * multi-city selection arrives with the config-driven UI (Phase 5+).
         */
        const val DEFAULT_CITY: String = "monaco"

        /**
         * Emulator -> host loopback: the compose geo profile serves tiles on :8081.
         * Style id "basic-preview" (round-12): tileserver-gl v4.6.2 bundles
         * tileserver-gl-styles@2.0.0, which ships ONLY "basic-preview" - the previously
         * hardcoded /styles/basic/style.json never existed anywhere (404 forever), so
         * every style load silently degraded to the app's graceful-offline fallback.
         * Verified empirically against a local tileserver-gl-light@4.6.2 + Planetiler
         * Monaco extract and against the image's styles package listing.
         */
        const val EMULATOR_STYLE_URL: String =
            "http://10.0.2.2:8081/styles/basic-preview/style.json"

        /** Vector TileJSON served for the MBTiles file the compose profile mounts (city.mbtiles). */
        const val TILE_DATA_PATH: String = "/data/city.json"

        /** Glyph endpoint tileserver-gl exposes for its bundled fonts (Noto Sans Regular). */
        const val GLYPHS_PATH: String = "/fonts/{fontstack}/{range}.pbf"

        fun originOf(styleUrl: String): String {
            // Pure-string origin parse (scheme://host[:port]) — no android.net.Uri so the
            // derivation stays testable on the JVM.
            val schemeEnd = styleUrl.indexOf("://")
            if (schemeEnd <= 0) return ""
            val afterScheme = styleUrl.substring(schemeEnd + 3)
            val end = afterScheme.indexOfFirst { it == '/' || it == '?' || it == '#' }
            val authority = if (end >= 0) afterScheme.substring(0, end) else afterScheme
            if (authority.isEmpty()) return ""
            return "${styleUrl.substring(0, schemeEnd)}://$authority"
        }

        fun dataUrlFrom(styleUrl: String): String = originOf(styleUrl) + TILE_DATA_PATH

        fun glyphsUrlFrom(styleUrl: String): String = originOf(styleUrl) + GLYPHS_PATH

        /**
         * Phone-fix fallback: PUBLIC OpenMapTiles-schema vector tiles (OpenFreeMap, no
         * API key) + the matching Noto Sans glyphs. Used by MapScreen ONLY when the
         * self-hosted style fails to load; verified live (TileJSON + glyph .pbf 200s).
         */
        const val FALLBACK_DATA_URL: String = "https://tiles.openfreemap.org/planet"
        const val FALLBACK_GLYPHS_URL: String = "https://tiles.openfreemap.org/fonts/{fontstack}/{range}.pbf"
    }
}
