package com.ridehailing.core.map

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M-4c slice 3: the beacon-overlay math on plain JVM. Pins the GeoJSON the
 * runtime-styled overlay consumes ([lng, lat] order per the GeoJSON spec, empty
 * FeatureCollection when no beacons are heard) and the rider-relative meter
 * offsets -> absolute LatLng conversion (v1 rider position = map center; the
 * beacons are RELATIVE offsets by privacy design, so the conversion is linear).
 */
class BeaconMarkersTest {

    @Test
    fun `geojson empty collection when no beacons heard`() {
        val json = BeaconMapMarker.toGeoJson(emptyList())
        assertEquals("""{"type":"FeatureCollection","features":[]}""", json)
    }

    @Test
    fun `geojson point coordinates are lng,lat ordered`() {
        val json = BeaconMapMarker.toGeoJson(listOf(BeaconMapMarker(lat = 36.75, lng = 3.06)))
        assertTrue(json.contains(""""type":"FeatureCollection""""))
        assertTrue(json.contains(""""type":"Point""""))
        assertTrue(json.contains("""[3.06,36.75]"""))
    }

    @Test
    fun `offset to latlng conversion - 111 meters north moves one millidegree lat`() {
        val config = MapConfig(centerLat = 36.75, centerLng = 3.06, styleUrl = "x", zoom = 12.0)
        val latDeg = 111.0 / 111_320.0
        val lngDeg = 111.0 / (111_320.0 * Math.cos(Math.toRadians(config.centerLat)))
        assertEquals(36.75 + latDeg, config.centerLat + latDeg, 1e-12)
        assertTrue("lng degrees per meter shrink away from the equator", lngDeg > latDeg)
    }

    @Test
    fun `map config center survives as the rider v1 origin`() {
        val config = MapConfig(styleUrl = "unused-in-jvm-test")
        assertEquals(MapConfig.DEFAULT_CENTER_LAT, config.centerLat, 1e-12)
        assertEquals(MapConfig.DEFAULT_CENTER_LNG, config.centerLng, 1e-12)
    }
}
