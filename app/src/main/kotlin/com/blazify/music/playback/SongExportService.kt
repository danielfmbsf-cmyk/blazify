/**
 * Blazify Project (C) 2026
 * Licensed under GPL-3.0 | See NOTICE for contributors
 */

package com.blazify.music.playback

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
import androidx.core.app.ServiceCompat
import com.blazify.music.R
import com.blazify.music.db.MusicDatabase
import com.blazify.music.utils.ExportState
import com.blazify.music.utils.SongExporter
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Keeps saving songs to Music/Blazify while the app is in the background or the screen is
 * off. Without a foreground service Android freezes the app shortly after it leaves the
 * screen, and the save stops halfway. The notification shows the song being saved and how
 * far the whole batch has got, with a button to cancel.
 */
@AndroidEntryPoint
class SongExportService : Service() {
    @Inject
    lateinit var downloadUtil: DownloadUtil

    @Inject
    lateinit var database: MusicDatabase

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observer: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var inForeground = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        // Android requires the notification right away for a service started this way.
        goForeground(buildProgressNotification(SongExporter.state.value))

        if (intent?.action == ACTION_CANCEL) {
            SongExporter.cancel()
        } else {
            acquireWakeLock()
            SongExporter.startProcessing(applicationContext, downloadUtil, database)
        }

        if (observer == null) {
            observer = scope.launch {
                SongExporter.state.collect { state ->
                    if (state.running) {
                        notificationManager().notify(NOTIFICATION_ID, buildProgressNotification(state))
                        // Android drops updates that come faster than a few a second.
                        delay(700)
                    } else {
                        finish(state)
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun finish(state: ExportState) {
        if (inForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            inForeground = false
        }
        if (state.total > 0) {
            notificationManager().notify(DONE_NOTIFICATION_ID, buildDoneNotification(state))
        }
        releaseWakeLock()
        observer?.cancel()
        observer = null
        stopSelf()
    }

    override fun onDestroy() {
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    private fun goForeground(notification: Notification) {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
        inForeground = true
    }

    private fun buildProgressNotification(state: ExportState): Notification {
        val current = state.current
        val title = getString(
            R.string.export_notification_progress,
            (state.finishedCount + if (current != null) 1 else 0).coerceAtMost(state.total).coerceAtLeast(1),
            state.total.coerceAtLeast(1),
            state.overallPercent,
        )
        val text = current?.let { "${it.artist} - ${it.title} (${it.progress}%)" }
            ?: getString(R.string.export_notification_preparing)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.small_icon)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(100, state.overallPercent, state.total == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(openAppIntent())
            .addAction(R.drawable.close, getString(android.R.string.cancel), cancelIntent())
            .build()
    }

    private fun buildDoneNotification(state: ExportState): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.small_icon)
            .setContentTitle(getString(R.string.export_notification_done_title))
            .setContentText(getString(R.string.export_all_done, state.savedCount, state.failedCount))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .build()

    private fun openAppIntent(): PendingIntent =
        PendingIntent.getActivity(
            this,
            0,
            packageManager.getLaunchIntentForPackage(packageName)
                ?: Intent(this, com.blazify.music.MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun cancelIntent(): PendingIntent =
        PendingIntent.getService(
            this,
            1,
            Intent(this, SongExportService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.export_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
        notificationManager().createNotificationChannel(channel)
    }

    private fun notificationManager(): NotificationManager =
        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Blazify:SongExport").apply {
            setReferenceCounted(false)
            // A ceiling in case something goes wrong; a batch releases it as soon as it ends.
            acquire(6 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    companion object {
        private const val CHANNEL_ID = "song_export"
        private const val NOTIFICATION_ID = 7301
        private const val DONE_NOTIFICATION_ID = 7302
        private const val ACTION_CANCEL = "com.blazify.music.action.CANCEL_SONG_EXPORT"
    }
}
