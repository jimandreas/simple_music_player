package com.bammellab.musicplayer.cast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.bammellab.musicplayer.MainActivity
import com.bammellab.musicplayer.R

/**
 * Lightweight foreground service running only while casting to Chromecast.
 *
 * Because this app streams local files from an in-process HTTP server ([AudioStreamServer])
 * and drives track-to-track transitions from the phone, Android Doze / App Standby /
 * Cached App Freezer would otherwise throttle the app's network sockets and CPU when
 * the screen turns off — causing Chromecast reads to time out or the receiver to hit
 * its idle timeout between songs.
 */
class CastKeepAliveService : Service() {

    companion object {
        private const val TAG = "CastKeepAliveService"
        private const val CHANNEL_ID = "cast_streaming_channel"
        private const val NOTIFICATION_ID = 1001
        private const val EXTRA_DEVICE_NAME = "extra_device_name"
        private const val EXTRA_TRACK_TITLE = "extra_track_title"
        // Safety timeout refreshed on every track update so the lock can never leak indefinitely
        private const val WAKE_LOCK_TIMEOUT_MS = 4L * 60L * 60L * 1000L // 4 hours

        fun startOrUpdate(context: Context, deviceName: String?, trackTitle: String?) {
            val intent = Intent(context, CastKeepAliveService::class.java).apply {
                putExtra(EXTRA_DEVICE_NAME, deviceName)
                putExtra(EXTRA_TRACK_TITLE, trackTitle)
            }
            try {
                ContextCompat.startForegroundService(context, intent)
                Log.d(TAG, "Requested startOrUpdate(device=$deviceName, track=$trackTitle)")
            } catch (e: Exception) {
                // On Android 12+, ForegroundServiceStartNotAllowedException can be thrown
                // if a Cast session auto-resumes while the app is strictly in the background.
                Log.w(TAG, "Could not start foreground service: ${e.message}", e)
            }
        }

        fun stop(context: Context) {
            try {
                val stopped = context.stopService(Intent(context, CastKeepAliveService::class.java))
                Log.d(TAG, "Requested stop (wasRunning=$stopped)")
            } catch (e: Exception) {
                Log.w(TAG, "Could not stop foreground service: ${e.message}", e)
            }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "onCreate()")
        createNotificationChannel()
        acquireLocks()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val deviceName = intent?.getStringExtra(EXTRA_DEVICE_NAME)
        val trackTitle = intent?.getStringExtra(EXTRA_TRACK_TITLE)

        // Refresh wake lock timeout on each track/state update
        refreshWakeLock()

        val notification = buildNotification(deviceName, trackTitle)
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
            Log.d(TAG, "Foreground active: device=$deviceName track=$trackTitle")
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            stopSelf()
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Log.i(TAG, "onDestroy() - releasing WakeLock and WifiLock")
        releaseLocks()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.cast_notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.cast_notification_channel_desc)
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(deviceName: String?, trackTitle: String?): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (!deviceName.isNullOrBlank()) {
            getString(R.string.cast_notification_title, deviceName)
        } else {
            getString(R.string.cast_notification_title_generic)
        }
        val text = trackTitle?.takeIf { it.isNotBlank() }
            ?: getString(R.string.cast_notification_streaming)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setContentIntent(pendingIntent)
            .build()
    }

    private fun acquireLocks() {
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = powerManager?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "MusicPlayer:CastKeepAliveWakeLock"
            )?.apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
            Log.i(TAG, "Acquired PARTIAL_WAKE_LOCK")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire WakeLock", e)
        }

        try {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wifiManager?.createWifiLock(lockMode, "MusicPlayer:CastKeepAliveWifiLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            Log.i(TAG, "Acquired WifiLock (mode=$lockMode)")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire WifiLock", e)
        }
    }

    private fun refreshWakeLock() {
        try {
            wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to refresh WakeLock", e)
        }
    }

    private fun releaseLocks() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release WakeLock", e)
        }
        wakeLock = null

        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release WifiLock", e)
        }
        wifiLock = null
    }
}
