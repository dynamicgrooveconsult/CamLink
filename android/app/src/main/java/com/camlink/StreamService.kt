package com.camlink

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat

/** Foreground service so streaming and recording survive screen-off and app switching. */
class StreamService : Service() {
    companion object {
        const val ACTION_START = "com.camlink.START"          // start streaming
        const val ACTION_STOP = "com.camlink.STOP"            // stop streaming only
        const val ACTION_REC_START = "com.camlink.REC_START"  // start local recording
        const val ACTION_REC_STOP = "com.camlink.REC_STOP"    // stop + save local recording only
        const val ACTION_STOP_ALL = "com.camlink.STOP_ALL"
        private const val CH = "camlink_stream"
    }

    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var foregroundOn = false
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val ctx = applicationContext
        when (action) {
            ACTION_START, ACTION_REC_START -> {
                try { goForeground() } catch (e: Throwable) {
                    Diag.log("foreground service: ${Diag.why(e)}")
                    StreamEngine.error = "Android blocked the background service: ${Diag.why(e)}"
                }
                worker.execute {
                    try {
                        if (action == ACTION_START) {
                            StreamEngine.startStream(ctx, StreamEngine.cfg)
                            // backup copy: record the full-quality video on the phone while streaming
                            if (StreamEngine.cfg.backup && StreamEngine.streaming && !StreamEngine.recording) {
                                StreamEngine.markAutoBackup()
                                StreamEngine.startRecord(ctx, StreamEngine.cfg)
                            }
                        }
                        else StreamEngine.startRecord(ctx, StreamEngine.cfg)
                    } catch (e: Throwable) {
                        Diag.log("start crashed: ${Diag.why(e)}")
                        StreamEngine.error = Diag.why(e)
                    }
                    afterChange()
                }
            }
            ACTION_STOP -> worker.execute { StreamEngine.stopStream(); afterChange() }
            ACTION_REC_STOP -> worker.execute { StreamEngine.stopRecord(); afterChange() }
            else -> worker.execute { StreamEngine.stopAll(); afterChange() }
        }
        return START_NOT_STICKY
    }

    private fun goForeground() {
        val n = buildNotification()
        if (!foregroundOn) {
            if (android.os.Build.VERSION.SDK_INT >= 30)
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(1, n)
            foregroundOn = true
            wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "camlink:stream").apply { acquire() }
            wifi = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createWifiLock(if (android.os.Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else @Suppress("DEPRECATION") WifiManager.WIFI_MODE_FULL_HIGH_PERF, "camlink:wifi").apply { acquire() }
        } else getSystemService(NotificationManager::class.java).notify(1, n)
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "Streaming and recording", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, StreamService::class.java).setAction(ACTION_STOP_ALL), PendingIntent.FLAG_IMMUTABLE)
        val what = when {
            StreamEngine.streaming && StreamEngine.recording -> "streaming and recording"
            StreamEngine.recording -> "recording"
            else -> "streaming"
        }
        return NotificationCompat.Builder(this, CH)
            .setContentTitle("Groove CamLink is $what")
            .setContentText("Tap to open")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .setOngoing(true)
            .build()
    }

    /** After every start / stop: update the notification, or shut the service down when nothing is live any more. */
    private fun afterChange() {
        if (StreamEngine.running) {
            getSystemService(NotificationManager::class.java).notify(1, buildNotification())
        } else {
            shutdown()
        }
    }

    private fun shutdown() {
        try { wake?.release() } catch (_: Exception) {}
        try { wifi?.release() } catch (_: Exception) {}
        wake = null; wifi = null; foregroundOn = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        StreamEngine.stopAll()
        try { wake?.release() } catch (_: Exception) {}
        try { wifi?.release() } catch (_: Exception) {}
        worker.shutdown()
        super.onDestroy()
    }
}
