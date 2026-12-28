package pl.lunatracker.app.tracking

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.hardware.*
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.view.Surface
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlin.math.abs
import kotlin.math.round

internal enum class GpsStatus { OFF, DENIED, DISABLED, WAITING, AVAILABLE, VIRTUAL }
internal data class Phone(
    val owner: Walker?, val heading: Double?, val status: GpsStatus, val toggle: () -> Unit,
)

/** Never substitute emulator location for the person carrying the Receiver. */
@Composable
internal fun phoneSensors(activity: Activity, now: Long, finding: Boolean): Phone {
    val virtual = Build.HARDWARE in setOf("goldfish", "ranchu") || Build.PRODUCT.startsWith("sdk_")
    var enabled by rememberSaveable { mutableStateOf(false) }
    var status by remember { mutableStateOf(GpsStatus.OFF) }
    var owner by remember { mutableStateOf<Walker?>(null) }
    var compass by remember { mutableStateOf<Pair<Double, Long>?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        enabled = it[Manifest.permission.ACCESS_FINE_LOCATION] == true
        if (!enabled) status = GpsStatus.DENIED
    }
    LifecycleResumeEffect(activity, enabled) {
        val gps = activity.getSystemService(LocationManager::class.java)
        val listener = object : LocationListener {
            @Suppress("DEPRECATION")
            override fun onLocationChanged(location: Location) {
                if (location.isFromMockProvider || !location.hasAccuracy() || location.accuracy !in 0f..100f) return
                owner = Walker(location.latitude, location.longitude, location.accuracy,
                    location.elapsedRealtimeNanos / 1_000_000)
                status = GpsStatus.WAITING
            }
            override fun onProviderDisabled(provider: String) { owner = null; status = GpsStatus.DISABLED }
            override fun onProviderEnabled(provider: String) { status = GpsStatus.WAITING }
            @Deprecated("Needed for Android 8")
            override fun onStatusChanged(provider: String?, value: Int, extras: android.os.Bundle?) = Unit
        }
        var registered = false
        if (enabled && !virtual) {
            val provider = LocationManager.GPS_PROVIDER
            if (activity.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                status = GpsStatus.DENIED
            } else if (gps == null || provider !in gps.allProviders) {
                status = GpsStatus.DISABLED
            } else try {
                status = if (gps.isProviderEnabled(provider)) GpsStatus.WAITING else GpsStatus.DISABLED
                gps.requestLocationUpdates(provider, 1000, 0f, listener)
                registered = true
            } catch (_: SecurityException) { status = GpsStatus.DENIED }
        }
        onPauseOrDispose {
            if (registered) gps?.removeUpdates(listener)
            owner = null
        }
    }
    val live = owner?.takeIf { enabled && now - it.timeMs in -1000L..15_000L }
    LifecycleResumeEffect(activity, finding, live != null) {
        val sensors = activity.getSystemService(SensorManager::class.java)
        val rotation = sensors?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        val listener = Heading(activity) { compass = it }
        if (finding && live != null && rotation != null) {
            sensors.registerListener(listener, rotation, SensorManager.SENSOR_DELAY_UI)
        }
        onPauseOrDispose { sensors?.unregisterListener(listener); compass = null }
    }
    val correction = remember(live) {
        live?.let { GeomagneticField(it.lat.toFloat(), it.lon.toFloat(), 0f, System.currentTimeMillis()).declination }
    }
    val azimuth = compass?.takeIf { now - it.second in -1000L..3000L }?.first
    val heading = if (azimuth != null && correction != null) (azimuth + correction).compass() else null
    return Phone(live, heading, when {
        virtual -> GpsStatus.VIRTUAL
        live != null -> GpsStatus.AVAILABLE
        else -> status
    }) {
        if (enabled && status != GpsStatus.DENIED) {
            enabled = false
            status = GpsStatus.OFF
        } else permission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }
}

private class Heading(
    private val activity: Activity,
    private val update: (Pair<Double, Long>?) -> Unit,
) : SensorEventListener {
    private val raw = FloatArray(9)
    private val screen = FloatArray(9)
    private val angles = FloatArray(3)

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        if (accuracy < SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM) update(null)
    }

    @Suppress("DEPRECATION")
    override fun onSensorChanged(event: SensorEvent) {
        if (event.accuracy < SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM) return update(null)
        SensorManager.getRotationMatrixFromVector(raw, event.values)
        val (x, y) = when (activity.windowManager.defaultDisplay.rotation) {
            Surface.ROTATION_90 -> SensorManager.AXIS_Y to SensorManager.AXIS_MINUS_X
            Surface.ROTATION_180 -> SensorManager.AXIS_MINUS_X to SensorManager.AXIS_MINUS_Y
            Surface.ROTATION_270 -> SensorManager.AXIS_MINUS_Y to SensorManager.AXIS_X
            else -> SensorManager.AXIS_X to SensorManager.AXIS_Y
        }
        SensorManager.remapCoordinateSystem(raw, x, y, screen)
        SensorManager.getOrientation(screen, angles)
        // A vertical phone or a large estimated heading error gives misleading turns.
        if (abs(angles[1]) > 0.9f || abs(angles[2]) > 0.9f || event.values.getOrNull(4)?.let { it !in 0f..0.45f } == true) {
            return update(null)
        }
        update(round(Math.toDegrees(angles[0].toDouble())) to event.timestamp / 1_000_000)
    }
}
