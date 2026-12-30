package app.yosei.pad

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.annotation.MainThread

/** Protect the active device connection during the Activity's existing background grace period. */
class SessionKeepAliveService : Service() {
    companion object {
        private const val TAG = "YoseiKeepAlive"
        private const val CHANNEL_ID = "remote_session"
        private const val NOTIFICATION_ID = 1101

        // Service callbacks and the Activity run on the same main thread. Never hold an Activity.
        private var wanted = false
        private var starting = false

        /** Request while the Activity is visible. A denied request must not interrupt the session. */
        @MainThread
        fun start(context: Context): Boolean {
            if (wanted) return true
            if (!starting) {
                val app = context.applicationContext
                try {
                    val request = Intent(app, SessionKeepAliveService::class.java)
                    if (app.startForegroundService(request) == null) return false
                    starting = true
                } catch (e: RuntimeException) {
                    Log.w(TAG, "Session service start denied", e)
                    return false
                }
            }
            wanted = true
            return true
        }

        @MainThread
        fun stop(context: Context) {
            if (!wanted) return
            wanted = false
            // Android requires promotion even if the session closed between start and delivery.
            // Let onStartCommand finish that handshake, then stop unless a new session arrived.
            if (starting) return
            val app = context.applicationContext
            app.stopService(Intent(app, SessionKeepAliveService::class.java))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        starting = false
        try {
            startForeground(
                NOTIFICATION_ID,
                sessionNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } catch (e: RuntimeException) {
            Log.w(TAG, "Session service promotion denied", e)
            wanted = false
        }
        if (wanted) {
            Log.i(TAG, "Session service active")
        } else {
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (!starting) wanted = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        Log.i(TAG, "Session service stopped")
        super.onDestroy()
    }

    private fun sessionNotification(): Notification {
        val channel = NotificationChannel(
            CHANNEL_ID, getString(R.string.session_channel), NotificationManager.IMPORTANCE_LOW
        ).apply { setShowBadge(false) }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)
        val returnToSession = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_session)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentTitle(getString(R.string.session_active))
            .setContentText(getString(R.string.session_return))
            .setContentIntent(returnToSession)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setShowWhen(false)
            .build()
    }
}
