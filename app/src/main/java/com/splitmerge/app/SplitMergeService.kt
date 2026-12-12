package com.splitmerge.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class SplitMergeService : Service() {

    companion object {
        const val ACTION_SPLIT = "com.splitmerge.app.SPLIT"
        const val ACTION_COMBINE = "com.splitmerge.app.COMBINE"
        private const val CHANNEL_ID = "splitmerge_channel"
        private const val NOTIF_ID = 2001

        sealed class Status {
            data object Idle : Status()
            data class Running(val percent: Int, val message: String) : Status()
            data class Success(val result: VideoEngine.JobResult) : Status()
            data class Error(val message: String) : Status()
        }

        @Volatile
        var currentStatus: Status = Status.Idle
            private set

        @Volatile
        var pendingSplitItem: VideoItem? = null

        @Volatile
        var pendingCombineItems: List<VideoItem> = emptyList()

        @Volatile
        var listener: ((Status) -> Unit)? = null

        private val cancelFlag = AtomicBoolean(false)

        fun requestCancel() {
            cancelFlag.set(true)
        }

        fun resetToIdle() {
            currentStatus = Status.Idle
        }

        private fun updateStatus(status: Status) {
            currentStatus = status
            listener?.invoke(status)
        }
    }

    private val executor = Executors.newSingleThreadExecutor()
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_COMBINE
        cancelFlag.set(false)

        val notif = buildNotification("Starting...", 0, ongoing = true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SplitMerge::JobLock").apply {
            acquire(6 * 60 * 60 * 1000L) // up to 6 hours for 20 GB / 10h videos
        }

        updateStatus(Status.Running(1, "Starting..."))

        executor.execute {
            try {
                var lastNotifMs = 0L
                val onProgress: (Int, String) -> Unit = { pct, msg ->
                    updateStatus(Status.Running(pct, msg))
                    val now = System.currentTimeMillis()
                    if (now - lastNotifMs > 900L || pct >= 99) {
                        lastNotifMs = now
                        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                        nm.notify(NOTIF_ID, buildNotification(msg, pct, ongoing = true))
                    }
                }

                val result = if (action == ACTION_SPLIT) {
                    val item = pendingSplitItem ?: throw IllegalStateException("No video selected")
                    VideoEngine.splitIntoChunks(applicationContext, item, { cancelFlag.get() }, onProgress)
                } else {
                    val items = pendingCombineItems.toList()
                    if (items.size < 2) throw IllegalStateException("Select at least 2 videos")
                    VideoEngine.combineVideos(applicationContext, items, { cancelFlag.get() }, onProgress)
                }

                updateStatus(Status.Success(result))
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val doneText = if (result.isSplit) {
                    "Split into ${result.partCount} parts in ${result.displayPath}"
                } else {
                    "Combined into ${result.displayPath}"
                }
                nm.notify(NOTIF_ID + 1, buildNotification(doneText, 100, ongoing = false))
            } catch (t: Throwable) {
                val errMsg = t.message ?: t.javaClass.simpleName
                updateStatus(Status.Error(errMsg))
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIF_ID + 1, buildNotification("Stopped: $errMsg", 0, ongoing = false))
            } finally {
                try {
                    if (wakeLock?.isHeld == true) wakeLock?.release()
                } catch (_: Exception) {}
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }

        return START_NOT_STICKY
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "SplitMerge Jobs",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows progress for video splitting and combining"
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String, progress: Int, ongoing: Boolean): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(if (ongoing) "SplitMerge Working" else "SplitMerge")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(pi)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)

        if (ongoing) {
            builder.setProgress(100, progress.coerceIn(0, 100), progress <= 0)
        }
        return builder.build()
    }

    override fun onDestroy() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        executor.shutdownNow()
        super.onDestroy()
    }
}
