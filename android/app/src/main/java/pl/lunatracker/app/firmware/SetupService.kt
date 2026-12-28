package pl.lunatracker.app.firmware

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import pl.lunatracker.app.MainActivity
import pl.lunatracker.app.R
import pl.lunatracker.app.localized

/** Foreground only for an explicitly confirmed write on a previously granted device. */
class SetupService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra("job")
        val lock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Luna:USB")
        fun finish() {
            if (lock.isHeld) lock.release()
            stopSelfResult(startId)
        }
        try {
            val channel = "radio_setup"
            val strings = localized()
            val title = strings.getString(R.string.setup_title)
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channel, title, NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
            startForeground(2, Notification.Builder(this, channel).setSmallIcon(R.drawable.ic_luna)
                .setContentTitle(title).setContentText(strings.getString(R.string.setup_writing))
                .setContentIntent(open).setOngoing(true).build())
            lock.acquire(12 * 60_000L)
            if (!PhoneSetup.start(id, ::finish)) finish()
        } catch (_: RuntimeException) {
            PhoneSetup.reject(id)
            finish()
        }
        return START_NOT_STICKY
    }
}
