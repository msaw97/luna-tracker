package pl.lunatracker.app.transport

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import java.util.concurrent.Executors
import pl.lunatracker.app.MainActivity
import pl.lunatracker.app.R
import pl.lunatracker.app.history.RouteHistory
import pl.lunatracker.app.localized
import pl.lunatracker.app.maps.TrailPreferences
import pl.lunatracker.app.protocol.LunaRadioLinkSession

class ReceiverService : Service() {
    private var running: Attempt? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val attempt = RadioLink.find(intent?.getStringExtra(EXTRA_ATTEMPT))
        if (attempt == null) {
            if (running == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (attempt === running) return START_NOT_STICKY
        running = attempt
        attempt.service = this
        try {
            val channel = NotificationChannel(
                CHANNEL_ID, localized().getString(R.string.transport_channel), NotificationManager.IMPORTANCE_LOW,
            )
            getSystemService(NotificationManager::class.java)!!.createNotificationChannel(channel)
            val notification = notification(attempt, LinkState("CONNECTING"))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            serial.execute { receive(attempt, RouteHistory.get(applicationContext), TrailPreferences(applicationContext)) }
        } catch (_: RuntimeException) {
            RadioLink.end(attempt, "USB_ERROR")
        }
        return START_NOT_STICKY
    }

    internal fun stop() {
        running = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        running?.let {
            it.service = null
            RadioLink.end(it, "IDLE")
        }
        running = null
        super.onDestroy()
    }

    internal fun updateNotification(attempt: Attempt, state: LinkState) {
        if (attempt !== running || !state.radio.ready) return
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        try {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(attempt, state))
        } catch (_: SecurityException) {
            // Notification permission can be revoked while USB is active.
        }
    }

    private fun notification(attempt: Attempt, state: LinkState): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val strings = localized()
        val stop = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_luna),
            strings.getString(R.string.transport_disconnect), attempt.stopAction(),
        ).build()
        val base = state.timerBaseMs()
        val text = when {
            !state.radio.ready -> R.string.transport_active
            state.radio.contactMs == null -> R.string.transport_first
            else -> R.string.transport_since
        }
        val title = if (base == null) strings.getString(R.string.app_name)
            else strings.getString(R.string.transport_packets, state.radio.packets)
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_luna)
            .setContentTitle(title)
            .setContentText(strings.getString(text))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setShowWhen(base != null)
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(stop)
        if (base != null) {
            // System UI advances this timer under lock; no periodic app wakeups or location data.
            val age = (SystemClock.elapsedRealtime() - base).coerceAtLeast(0L)
            builder.setWhen(System.currentTimeMillis() - age).setUsesChronometer(true)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    companion object {
        private const val CHANNEL_ID = "receiver_usb"
        private const val NOTIFICATION_ID = 1

        // Serialize close/reopen even across service instances.
        internal val serial = Executors.newSingleThreadExecutor()

        private fun receive(attempt: Attempt, history: RouteHistory, trail: TrailPreferences) {
            if (attempt.cancelled) return
            try {
                CdcPort.use(attempt) { port ->
                    if (attempt.cancelled) return@use
                    val session = LunaRadioLinkSession { trail.count }
                    port.sendAndClear(session.hello())
                    val start = SystemClock.elapsedRealtime()
                    var last = LinkState("HANDSHAKE")
                    RadioLink.publish(attempt, last)
                    while (!attempt.cancelled) {
                        val bytes = port.read()
                        if (attempt.cancelled) break
                        val now = SystemClock.elapsedRealtime()
                        if (bytes != null) {
                            try {
                                session.feed(bytes, now, System.currentTimeMillis()) { fix ->
                                    history.record(fix)
                                }
                            } finally {
                                bytes.fill(0)
                            }
                        } else {
                            session.tick(now)
                        }
                        val command = attempt.commands.take()
                        command?.start(session, now)?.let(port::sendAndClear)
                        val next = session.snapshot.linkState(now - start)
                        if (next.status == "REBOOTED" || next.status == "TIMEOUT") {
                            RadioLink.end(attempt, next.status, next.radio)
                            break
                        }
                        if (next != last || command != null) {
                            RadioLink.publish(attempt, next, handoff = command != null)
                            last = next
                        }
                    }
                }
            } catch (failure: Exception) {
                if (!attempt.cancelled) {
                    // A failed bulk transfer may reach us before the system detach broadcast.
                    val status = try {
                        attempt.requireDevice()
                        (failure as? LinkFailure)?.status ?: "USB_ERROR"
                    } catch (removed: Exception) {
                        (removed as? LinkFailure)?.status ?: "USB_ERROR"
                    }
                    RadioLink.end(attempt, status)
                }
            } finally {
                history.finish()
            }
        }
    }
}
