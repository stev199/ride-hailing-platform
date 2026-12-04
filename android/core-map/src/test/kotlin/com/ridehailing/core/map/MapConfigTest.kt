package com.ridehailing.core.map

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ux-overhaul: the bundled mono style resolves its vector-data + glyph URLs from the
 * MAP_STYLE_URL origin (so -Pmap.styleUrl CI overrides keep working). These pins keep
 * both derived URLs self-hosted and the dark/light asset paths stable.
 */
class MapConfigTest {

    @Test
    fun dataUrl_isDerivedFromStyleOrigin() {
        assertEquals(
            "http://10.0.2.2:8081/data/city.json",
            MapConfig.dataUrlFrom("http://10.0.2.2:8081/styles/basic-preview/style.json"),
        )
        assertEquals(
            "http://localhost:8081/data/city.json",
            MapConfig.dataUrlFrom("http://localhost:8081/styles/basic-preview/style.json"),
        )
    }

    @Test
    fun glyphsUrl_isDerivedFromStyleOrigin() {
        assertEquals(
            "http://10.0.2.2:8081/fonts/{fontstack}/{range}.pbf",
            MapConfig.glyphsUrlFrom(MapConfig.EMULATOR_STYLE_URL),
        )
    }

    @Test
    fun monoStyleAsset_followsThemeVariant() {
        val config = MapConfig(styleUrl = MapConfig.EMULATOR_STYLE_URL, darkMap = true)
        assertEquals("styles/mono-dark.json", config.monoStyleAssetPath)
        val light = config.copy(darkMap = false)
        assertEquals("styles/mono-light.json", light.monoStyleAssetPath)
    }

    @Test
    fun styleUrl_staysRequired() {
        assertThrows(IllegalArgumentException::class.java) {
            MapConfig(styleUrl = " ")
        }
    }

    @Test
    fun origin_derivedUrls_staySelfHosted() {
        // The DERIVED urls (self-hosted substitution) stay self-hosted: the primary
        // data/glyph targets of a style load are our own server, never a third party.
        val data = MapConfig.dataUrlFrom(MapConfig.EMULATOR_STYLE_URL)
        val glyphs = MapConfig.glyphsUrlFrom(MapConfig.EMULATOR_STYLE_URL)
        for (url in listOf(data, glyphs)) {
            assertTrue("derived url must be self-hosted", url.startsWith("http://10.0.2.2:8081/"))
        }
    }

    @Test
    fun publicFallback_endpoints_arePinned() {
        // Phone-fix (2026-12): when the self-hosted origin is UNREACHABLE (dead tunnel),
        // the same bundled mono style renders against these PUBLIC OpenMapTiles-schema
        // endpoints so real phones keep a working map. Pins: https, OpenFreeMap, the
        // Noto Sans glyph template MapLibre expects.
        assertEquals("https://tiles.openfreemap.org/planet", MapConfig.FALLBACK_DATA_URL)
        assertEquals(
            "https://tiles.openfreemap.org/fonts/{fontstack}/{range}.pbf",
            MapConfig.FALLBACK_GLYPHS_URL,
        )
        assertTrue(MapConfig.FALLBACK_DATA_URL.startsWith("https://"))
        assertTrue(MapConfig.FALLBACK_GLYPHS_URL.startsWith("https://"))
    }

    @Test
    fun probe_deadEndpoint_returnsFalse() {
        // Port 9 (discard) refuses fast on every CI/host - the probe must never throw.
        org.junit.Assert.assertFalse(
            StyleOriginProbe.probe("http://127.0.0.1:9/data/city.json"),
        )
    }

    @Test
    fun probe_malformedUrl_returnsFalse() {
        org.junit.Assert.assertFalse(StyleOriginProbe.probe("not-a-url"))
    }
}
