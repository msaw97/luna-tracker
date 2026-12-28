package pl.lunatracker.app.maps

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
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
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property.LINE_CAP_ROUND
import org.maplibre.android.style.layers.Property.LINE_JOIN_ROUND
import org.maplibre.android.style.layers.PropertyFactory.circleColor
import org.maplibre.android.style.layers.PropertyFactory.circleOpacity
import org.maplibre.android.style.layers.PropertyFactory.circleRadius
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeColor
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeOpacity
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeWidth
import org.maplibre.android.style.layers.PropertyFactory.lineCap
import org.maplibre.android.style.layers.PropertyFactory.lineColor
import org.maplibre.android.style.layers.PropertyFactory.lineGradient
import org.maplibre.android.style.layers.PropertyFactory.lineJoin
import org.maplibre.android.style.layers.PropertyFactory.lineWidth
import org.maplibre.android.style.sources.GeoJsonOptions
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point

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
    private val history: Boolean,
    private val onPreview: (Boolean) -> Unit,
    private val onError: () -> Unit,
) : MapView(context, offlineOptions(context)), DefaultLifecycleObserver {
    private var released = false
    private var ready: MapLibreMap? = null
    private var checking = preview
    private var follow = true
    private var previous: MapOverlay? = null
    private var lastRecenter = 0
    private var lastOverview = 0
    private val ownerSource = GeoJsonSource("walker")
    private val trackerSource = GeoJsonSource("tracker")
    private val trackerLayer = CircleLayer("tracker-dot", "tracker")
    private val trailSource = GeoJsonSource("trail", GeoJsonOptions().withLineMetrics(true))
    private val trailDots = CircleLayer("trail-dots", "trail")
    private val trailPath = LineLayer("trail-path", "trail")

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
                        style.addSource(trailSource)
                        if (history) {
                            // A light casing keeps the saved track legible on dark roads and water.
                            style.addLayer(LineLayer("route-outline", "trail").withProperties(
                                lineWidth(7f), lineColor("#ffffff"), lineCap(LINE_CAP_ROUND), lineJoin(LINE_JOIN_ROUND),
                            ))
                            trailPath.setProperties(lineColor(TRACKER_COLOR))
                        } else {
                            val alpha = Expression.get("alpha")
                            style.addLayer(trailDots.withFilter(Expression.eq(Expression.geometryType(), "Point"))
                                .withProperties(
                                    circleRadius(4f), circleColor(TRACKER_COLOR), circleOpacity(alpha),
                                    circleStrokeWidth(1f), circleStrokeColor("#ffffff"), circleStrokeOpacity(alpha),
                                ))
                        }
                        style.addLayer(trailPath.withFilter(Expression.eq(Expression.geometryType(), "LineString"))
                            .withProperties(
                                lineWidth(4f), lineCap(LINE_CAP_ROUND), lineJoin(LINE_JOIN_ROUND),
                            ))
                        style.addLayer(CircleLayer("walker-dot", "walker").withProperties(
                            circleRadius(11f), circleColor(if (history) START_COLOR else OWNER_COLOR),
                            circleStrokeWidth(2f), circleStrokeColor("#ffffff"),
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

    fun update(fixes: MapOverlay, recenter: Int, overviewRequest: Int) {
        if (released) return
        val prior = previous
        val reset = recenter != lastRecenter
        val regionRequested = overviewRequest != lastOverview
        previous = fixes
        lastRecenter = recenter
        lastOverview = overviewRequest
        val map = ready ?: return
        if (prior != fixes) drawFixes(fixes, prior)
        if (checking) return
        if (regionRequested && pack != null) {
            follow = false
            overview(map)
        } else if (reset || (follow && prior?.points != fixes.points)) {
            follow = true
            fit(map, force = reset)
        }
    }

    private fun drawFixes(fixes: MapOverlay, previous: MapOverlay? = null) {
        fun GeoJsonSource.show(point: Pair<Double, Double>?) {
            if (point == null) setGeoJson(FeatureCollection.fromFeatures(emptyArray<Feature>()))
            else setGeoJson(Point.fromLngLat(point.second, point.first))
        }
        if (fixes is RouteOverlay) {
            trailSource.setGeoJson(fixes.line)
            ownerSource.show(fixes.start.takeUnless { fixes.single })
            trackerSource.show(fixes.end)
            return
        }
        val prior = previous as? Fixes
        check(fixes is Fixes)
        if (prior?.recent != fixes.recent || prior.trail != fixes.trail || prior.stale != fixes.stale) {
            val geometry = fixes.trailGeometry()
            if (geometry.gradient.isNotEmpty()) {
                val ink = fixes.trackerColor
                val stops = geometry.gradient.map {
                    Expression.stop(it.progress, Expression.rgba(Color.red(ink), Color.green(ink), Color.blue(ink), it.alpha))
                }
                trailPath.setProperties(lineGradient(Expression.interpolate(
                    Expression.linear(), Expression.lineProgress(), *stops.toTypedArray(),
                )))
            }
            trailSource.setGeoJson(geometry.features)
        }
        if (prior?.tracker != fixes.tracker) trackerSource.show(fixes.tracker)
        if (prior?.owner != fixes.owner) ownerSource.show(fixes.owner)
        if (prior?.stale != fixes.stale) {
            trackerLayer.setProperties(circleColor(fixes.trackerColor))
            trailDots.setProperties(circleColor(fixes.trackerColor))
        }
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
        if (fixes.isEmpty() || (!history && !force && pack != null && fixes.none { it in pack.coverage })) return overview(map)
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
