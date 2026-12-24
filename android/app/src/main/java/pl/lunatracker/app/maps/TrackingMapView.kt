package pl.lunatracker.app.maps

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.RectF
import android.net.Uri
import android.view.MotionEvent
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.PropertyFactory.circleColor
import org.maplibre.android.style.layers.PropertyFactory.circleRadius
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeColor
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeWidth
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point

internal val OWNER_COLOR = 0xff1255b5.toInt()
internal val TRACKER_COLOR = 0xffb30d58.toInt()
internal val STALE_COLOR = 0xff754e18.toInt()

internal data class Fixes(
    val tracker: Pair<Double, Double>?,
    val owner: Pair<Double, Double>?,
    val stale: Boolean,
) {
    val points = listOfNotNull(tracker, owner)
    val trackerColor get() = if (stale) STALE_COLOR else TRACKER_COLOR
}

private fun offlineOptions(context: Context): MapLibreMapOptions {
    MapLibre.getInstance(context)
    MapLibre.setConnected(false)
    return MapLibreMapOptions.createFromAttributes(context)
        .textureMode(true).logoEnabled(false).attributionEnabled(false)
        .rotateGesturesEnabled(false).tiltGesturesEnabled(false).compassEnabled(false)
}

private const val EMPTY_STYLE = """{"version":8,"sources":{},"layers":[{"id":"blank","type":"background","paint":{"background-color":"#e5ece8"}}]}"""

/** A new view per immutable archive, not per GPS update. The host owns the visible attribution. */
@SuppressLint("ViewConstructor") // Compose factory only; never inflated from XML.
internal class TrackingMapView(
    context: Context,
    private val lifecycle: Lifecycle,
    private val pack: MapPack?,
    preview: Boolean,
    private val onPreview: (Boolean) -> Unit,
    private val onError: () -> Unit,
) : MapView(context, offlineOptions(context)), DefaultLifecycleObserver {
    private var released = false
    private var ready: MapLibreMap? = null
    private var checking = preview
    private var follow = true
    private var previous: Fixes? = null
    private var lastRecenter = 0
    private var lastOverview = 0
    private val ownerSource = GeoJsonSource("walker")
    private val trackerSource = GeoJsonSource("tracker")
    private val trackerLayer = CircleLayer("tracker-dot", "tracker")

    init {
        onCreate(null)
        lifecycle.addObserver(this)
        addOnDidFailLoadingMapListener {
            if (!released) {
                if (checking) finishPreview(false) else onError()
            }
        }
        if (preview) addOnDidFinishRenderingFrameListener { fully, _, _ ->
            val map = ready
            if (fully && checking && !released && map != null) {
                val screen = RectF(0f, 0f, width.toFloat(), height.toFloat())
                // A background-only render (missing/corrupt tiles) is not a successful install.
                if (map.queryRenderedFeatures(screen, "land", "roads", "water", "sea", "places").isNotEmpty()) {
                    finishPreview(true)
                }
            }
        }
        getMapAsync { map ->
            if (!released) {
                val json = if (pack == null) EMPTY_STYLE else {
                    context.assets.open("maps/shortbread.json").bufferedReader().use { it.readText() }
                        .replace("LOCAL_FILE", Uri.fromFile(pack.file).toString())
                }
                map.setStyle(Style.Builder().fromJson(json)) { style ->
                    if (!released) {
                        style.addSource(ownerSource)
                        style.addSource(trackerSource)
                        style.addLayer(CircleLayer("walker-dot", "walker").withProperties(
                            circleRadius(11f), circleColor(OWNER_COLOR), circleStrokeWidth(2f), circleStrokeColor("#ffffff"),
                        ))
                        style.addLayer(trackerLayer.withProperties(
                            circleRadius(7f), circleColor(TRACKER_COLOR), circleStrokeWidth(2f), circleStrokeColor("#ffffff"),
                        ))
                        map.addOnCameraMoveStartedListener { reason ->
                            if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) follow = false
                        }
                        ready = map
                        previous?.let { drawFixes(it) }
                        if (checking) overview(map) else fit(map)
                    }
                }
            }
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        // Keep pinch/pan inside the map even when the host screen scrolls vertically.
        if (event.actionMasked == MotionEvent.ACTION_DOWN) parent?.requestDisallowInterceptTouchEvent(true)
        return super.dispatchTouchEvent(event)
    }

    private fun finishPreview(success: Boolean) {
        checking = false
        onPreview(success)
        if (success) ready?.let { fit(it) }
    }

    fun update(fixes: Fixes, recenter: Int, overviewRequest: Int) {
        if (released) return
        val prior = previous
        val reset = recenter != lastRecenter
        val regionRequested = overviewRequest != lastOverview
        previous = fixes
        lastRecenter = recenter
        lastOverview = overviewRequest
        val map = ready ?: return
        if (prior != fixes) drawFixes(fixes)
        if (checking) return
        if (regionRequested && pack != null) {
            follow = false
            overview(map)
        } else if (reset || (follow && prior?.points != fixes.points)) {
            follow = true
            fit(map, force = reset)
        }
    }

    private fun drawFixes(fixes: Fixes) {
        fun GeoJsonSource.show(point: Pair<Double, Double>?) {
            if (point == null) setGeoJson(FeatureCollection.fromFeatures(emptyArray<Feature>()))
            else setGeoJson(Point.fromLngLat(point.second, point.first))
        }
        trackerSource.show(fixes.tracker)
        ownerSource.show(fixes.owner)
        trackerLayer.setProperties(circleColor(fixes.trackerColor))
    }

    private fun overview(map: MapLibreMap) {
        val area = pack?.coverage ?: return
        val bounds = LatLngBounds.from(area.north, area.east, area.south, area.west)
        map.moveCamera(CameraUpdateFactory.newLatLngBounds(bounds, 0))
    }

    private fun fit(map: MapLibreMap, force: Boolean = false) {
        val fixes = previous?.points.orEmpty().distinct()
        // Browsing another country should show its map, not a blank screen at the last GPS fix.
        // Explicit recenter always shows the actual positions, including outside the archive.
        if (fixes.isEmpty() || (!force && pack != null && fixes.none { it in pack.coverage })) return overview(map)
        val points = fixes.map { LatLng(it.first, it.second) }
        if (points.size == 2) {
            val bounds = LatLngBounds.Builder().include(points.first()).include(points.last()).build()
            val pad = (resources.displayMetrics.density * 56).toInt().coerceAtMost(minOf(width, height) / 3)
            val camera = map.getCameraForLatLngBounds(bounds, IntArray(4) { pad })
            if (camera != null && camera.zoom <= 17.0) {
                map.moveCamera(CameraUpdateFactory.newCameraPosition(camera))
                return
            }
            map.moveCamera(CameraUpdateFactory.newLatLngZoom(bounds.center, 17.0))
        } else {
            map.moveCamera(CameraUpdateFactory.newLatLngZoom(points.first(), 15.0))
        }
    }

    override fun onStart(owner: LifecycleOwner) = onStart()
    override fun onResume(owner: LifecycleOwner) = onResume()
    override fun onPause(owner: LifecycleOwner) = onPause()
    override fun onStop(owner: LifecycleOwner) = onStop()
    override fun onDestroy(owner: LifecycleOwner) = release()

    fun release() {
        if (released) return
        released = true
        lifecycle.removeObserver(this)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) onPause()
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) onStop()
        ready = null
        onDestroy()
    }
}
