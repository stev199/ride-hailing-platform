package com.ridehailing.core.map

import android.graphics.BitmapFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.ridehailing.core.map.R
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.PropertyFactory.circleColor
import org.maplibre.android.style.layers.PropertyFactory.circleOpacity
import org.maplibre.android.style.layers.PropertyFactory.circleRadius
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeColor
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeWidth
import org.maplibre.android.style.sources.GeoJsonSource

/** One nearby-driver beacon marker on the map (absolute LatLng, already offset from the rider). */
data class BeaconMapMarker(val lat: Double, val lng: Double) {
    companion object {
        /**
         * GeoJSON FeatureCollection for the runtime-styled overlay (pure, JVM-tested):
         * Point features in [lng, lat] order per the GeoJSON spec, empty FeatureCollection
         * for an empty list (source.setGeoJson accepts it - no null shimming).
         */
        fun toGeoJson(markers: List<BeaconMapMarker>): String {
            val features = markers.joinToString(",") { m ->
                """{"type":"Feature","geometry":{"type":"Point","coordinates":[${m.lng},${m.lat}]}}"""
            }
            return """{"type":"FeatureCollection","features":[$features]}"""
        }
    }
}

/**
 * MapLibre map composable (P2-2). Wraps [MapView] with full lifecycle forwarding and
 * loads the self-hosted style from [MapConfig]. The map DEGRADES GRACEFULLY offline:
 * a failed style load is logged, never crashes, and the attribution widget stays visible
 * (ODbL attribution required wherever tiles are displayed).
 *
 * M-4c slice 3: [beaconMarkers] renders the nearby-driver overlay (GeoJSON source +
 * CircleLayer via runtime styling - NO annotations plugin dependency). The layer lives
 * on the CACHED style; when the style is offline-degraded the overlay simply never
 * attaches (the card aggregate still shows the count - honest v1).
 */
@Composable
fun MapScreen(
    config: MapConfig,
    modifier: Modifier = Modifier,
    beaconMarkers: List<BeaconMapMarker> = emptyList(),
    onMapReady: (MapLibreMap) -> Unit = {},
) {
    val context = LocalContext.current
    val lifecycleOwner: LifecycleOwner = LocalLifecycleOwner.current

    val mapView = remember(config) {
        MapLibre.getInstance(context)
        MapView(context).apply { onCreate(null) }
    }

    // The GeoJsonSource becomes non-null once the style is loaded; marker updates
    // re-fire on BOTH source availability and marker-list changes.
    var beaconSource by remember(config) { mutableStateOf<GeoJsonSource?>(null) }
    val markerGeoJson = remember(beaconMarkers) { BeaconMapMarker.toGeoJson(beaconMarkers) }

    // Phone-fix: probe the self-hosted origin ONCE before the first style load. Dead
    // origin (tunnel expired / no geo profile) -> the same bundled mono style renders
    // against the public OpenFreeMap endpoints instead of a blank map. null = probe
    // still running (first frame holds the style back for at most ~2.5s).
    var publicTiles by remember(config) { mutableStateOf<Boolean?>(null) }
    var mapRef by remember(config) { mutableStateOf<MapLibreMap?>(null) }
    LaunchedEffect(config) {
        publicTiles = !StyleOriginProbe.alive(MapConfig.dataUrlFrom(config.styleUrl))
    }

    DisposableEffect(lifecycleOwner, mapView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                Lifecycle.Event.ON_DESTROY -> {
                    mapView.onDestroy()
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            // Compose may dispose the view without an ON_DESTROY pass through the owner
            // (e.g. replaced content): mirror the AndroidView teardown here.
            mapView.onDestroy()
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { _ ->
            mapView.apply {
                getMapAsync { map ->
                    mapRef = map
                    map.cameraPosition = CameraPosition.Builder()
                        .target(LatLng(config.centerLat, config.centerLng))
                        .zoom(config.zoom)
                        .build()
                    onMapReady(map)
                }
            }
        },
    )

    // ux-overhaul: display style = bundled mono JSON (board tokens). The vector data +
    // glyphs come from the SELF-HOSTED tileserver when reachable (probe above), otherwise
    // from the PUBLIC OpenFreeMap fallback so real phones keep a working map. A missing
    // style asset degrades to the remote style URL exactly as before - final failure
    // still degrades gracefully with attribution visible. config.styleUrl remains the
    // offline-region download target (OfflineMapManager) and the unit-test contract.
    LaunchedEffect(mapRef, publicTiles) {
        val map = mapRef ?: return@LaunchedEffect
        val usePublic = publicTiles ?: return@LaunchedEffect // hold until the probe verdict
        val builder = loadMonoStyleBuilder(context, config, publicFallback = usePublic)
        if (builder != null) {
            map.setStyle(builder) { style ->
                if (style != null) {
                    attachMonoMarkerImages(style, context)
                    beaconSource = attachBeaconLayer(style, config.darkMap)
                }
            }
        } else {
            map.setStyle(config.styleUrl) { style ->
                // Style load callback fires on success AND failure (null style):
                // keep the camera setup regardless, attribution stays rendered.
                if (style != null) {
                    attachMonoMarkerImages(style, context)
                    beaconSource = attachBeaconLayer(style, config.darkMap)
                }
            }
        }
    }

    LaunchedEffect(beaconSource, markerGeoJson) {
        beaconSource?.setGeoJson(markerGeoJson)
    }
}

/**
 * Bundled mono style with the runtime URL substitution: data + glyphs resolve to the
 * origin of [config.styleUrl], or to the PUBLIC OpenFreeMap endpoints when
 * [publicFallback] (probe verdict: self-hosted origin unreachable). Returns null when
 * the asset is missing/corrupt so the caller falls back to the remote style (same
 * graceful-degrade contract).
 */
private fun loadMonoStyleBuilder(context: android.content.Context, config: MapConfig, publicFallback: Boolean): Style.Builder? {
    return try {
        val raw = context.assets.open(config.monoStyleAssetPath).bufferedReader().use { it.readText() }
        val dataUrl = if (publicFallback) MapConfig.FALLBACK_DATA_URL else MapConfig.dataUrlFrom(config.styleUrl)
        val glyphsUrl = if (publicFallback) MapConfig.FALLBACK_GLYPHS_URL else MapConfig.glyphsUrlFrom(config.styleUrl)
        val substituted = raw
            .replace("__DATA_URL__", dataUrl)
            .replace("__GLYPHS_URL__", glyphsUrl)
        Style.Builder().fromJson(substituted)
    } catch (t: Throwable) {
        org.maplibre.android.log.Logger.w(TAG, "mono style asset unavailable: ${t.message}")
        null
    }
}

/**
 * Registers the mono marker bitmaps on the loaded style so trip/booking surfaces can
 * reference them via SymbolLayer icon-image (black car + white border, pickup ring,
 * drop-off square — boards 02/04/05/11).
 */
private fun attachMonoMarkerImages(style: Style, context: android.content.Context) {
    style.addImage(IMAGE_CAR, BitmapFactory.decodeResource(context.resources, R.drawable.mono_car_marker))
    style.addImage(IMAGE_PICKUP, BitmapFactory.decodeResource(context.resources, R.drawable.mono_pickup_pin))
    style.addImage(IMAGE_DROPOFF, BitmapFactory.decodeResource(context.resources, R.drawable.mono_dropoff_pin))
    style.addImage(IMAGE_RING, BitmapFactory.decodeResource(context.resources, R.drawable.mono_driver_ring))
}

/** Runtime-styled beacon overlay: one GeoJSON source + one CircleLayer, no plugin deps. */
private fun attachBeaconLayer(style: Style, darkMap: Boolean): GeoJsonSource {
    val source = GeoJsonSource(BEACON_SOURCE_ID)
    style.addSource(source)
    style.addLayer(
        CircleLayer(BEACON_LAYER_ID, BEACON_SOURCE_ID).withProperties(
            circleRadius(7f),
            // mono: beacons are black dots with a white border (dark: white dots) - the old
            // #1E88E5 blue violated the no-accent-hues token rule (board-13).
            circleColor(if (darkMap) "#FAFAFA" else "#0A0A0A"),
            circleOpacity(0.9f),
            circleStrokeWidth(2f),
            circleStrokeColor(if (darkMap) "#101010" else "#FFFFFF"),
        ),
    )
    return source
}

private const val TAG = "MonoMapScreen"
private const val BEACON_SOURCE_ID = "mesh-beacon-markers"
private const val BEACON_LAYER_ID = "mesh-beacon-layer"
const val IMAGE_CAR = "mono-car-marker"
const val IMAGE_PICKUP = "mono-pickup-pin"
const val IMAGE_DROPOFF = "mono-dropoff-pin"
const val IMAGE_RING = "mono-driver-ring"
