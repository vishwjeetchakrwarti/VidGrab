package com.videodownloader.app.data.notification

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.videodownloader.app.MainActivity
import com.videodownloader.app.R
import com.videodownloader.app.data.model.DownloadItem
import com.videodownloader.app.data.model.DownloadStatus
import com.videodownloader.app.data.storage.StoragePublisher
import com.videodownloader.app.service.DownloadForegroundService

/**
 * Notifications matching Design Spec §11 & Engine Spec §5:
 * - Progress (ongoing, silent): File title | 45% · 12.4 MB/s | Pause, Cancel
 * - Complete: Download complete | File title | Open, Share (using stored content:// URI)
 * - Failed: Download failed | File title | Retry
 * - Downloads paused (Android 15 time limit): Downloads paused | Tap to resume | Resume
 * - Updates: Update ready to install / Restart to apply updates / VidGrab updated
 */
class DownloadNotificationManager(private val context: Context) {

    private val manager = NotificationManagerCompat.from(context)

    fun updateProgress(item: DownloadItem) {
        if (item.status != DownloadStatus.ACTIVE &&
            item.status != DownloadStatus.MERGING &&
            item.status != DownloadStatus.SAVING &&
            item.status != DownloadStatus.PAUSED
        ) {
            return
        }

        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_downloads", true)
        }
        val contentIntent = PendingIntent.getActivity(
            context, 0, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = Intent(context, DownloadForegroundService::class.java).apply {
            action = DownloadForegroundService.ACTION_CANCEL
            putExtra(DownloadForegroundService.EXTRA_DOWNLOAD_ID, item.id)
        }
        val cancelPendingIntent = servicePendingIntent(item.id.hashCode() + 3, cancelIntent)

        val bodyText = when (item.status) {
            DownloadStatus.MERGING -> "Merging audio and video..."
            DownloadStatus.SAVING -> "Saving... ${item.progressPercent}%"
            DownloadStatus.PAUSED -> "Paused · ${item.progressPercent}%"
            else -> {
                val speed = formatSpeed(item.speedBytesPerSec)
                "${item.progressPercent}% · $speed"
            }
        }

        val builder = NotificationCompat.Builder(context, CHANNEL_DOWNLOAD_PROGRESS)
            .setContentTitle(item.title)
            .setContentText(bodyText)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setColor(0xFF5B47FF.toInt())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent)

        when (item.status) {
            DownloadStatus.MERGING -> builder.setProgress(0, 0, true)
            else -> builder.setProgress(100, item.progressPercent.coerceIn(0, 100), false)
        }

        if (item.status == DownloadStatus.ACTIVE || item.status == DownloadStatus.PAUSED) {
            val pauseOrResumeIntent = Intent(context, DownloadForegroundService::class.java).apply {
                action = if (item.status == DownloadStatus.PAUSED) {
                    DownloadForegroundService.ACTION_RESUME
                } else {
                    DownloadForegroundService.ACTION_PAUSE
                }
                putExtra(DownloadForegroundService.EXTRA_DOWNLOAD_ID, item.id)
            }
            val actionTitle = if (item.status == DownloadStatus.PAUSED) "Resume" else "Pause"
            val reqCode = item.id.hashCode() + if (item.status == DownloadStatus.PAUSED) 1 else 2
            builder.addAction(0, actionTitle, servicePendingIntent(reqCode, pauseOrResumeIntent))
            builder.addAction(0, "Cancel", cancelPendingIntent)
        }

        try {
            manager.notify(item.id.hashCode(), builder.build())
        } catch (_: SecurityException) {}
    }

    fun notifyFinished(item: DownloadItem) {
        manager.cancel(item.id.hashCode())
        // Playlist items post no individual completion/failed notifications (§5, Design §11)
        if (!item.playlistId.isNullOrBlank()) return

        when (item.status) {
            DownloadStatus.COMPLETED -> {
                val builder = NotificationCompat.Builder(context, CHANNEL_DOWNLOAD_COMPLETE)
                    .setContentTitle("Download complete")
                    .setContentText(item.title)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setColor(0xFF5B47FF.toInt())
                    .setOngoing(false)
                    .setAutoCancel(true)

                val uri = item.outputUri
                if (!uri.isNullOrBlank()) {
                    val viewIntent = StoragePublisher.buildOpenIntent(uri, item.mimeType)
                    val viewPending = PendingIntent.getActivity(
                        context,
                        item.id.hashCode() + 10,
                        viewIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    builder.setContentIntent(viewPending)
                    builder.addAction(0, "Open", viewPending)

                    val shareChooser = Intent.createChooser(
                        StoragePublisher.buildShareIntent(uri, item.mimeType, item.title),
                        "Share"
                    )
                    val sharePending = PendingIntent.getActivity(
                        context,
                        item.id.hashCode() + 11,
                        shareChooser,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    builder.addAction(0, "Share", sharePending)
                }

                try {
                    manager.notify(item.id.hashCode(), builder.build())
                } catch (_: SecurityException) {}
            }

            DownloadStatus.FAILED -> {
                val retryIntent = Intent(context, DownloadForegroundService::class.java).apply {
                    action = DownloadForegroundService.ACTION_RESUME
                    putExtra(DownloadForegroundService.EXTRA_DOWNLOAD_ID, item.id)
                }
                val retryPending = servicePendingIntent(item.id.hashCode() + 12, retryIntent)

                val openDownloads = Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra("open_downloads", true)
                }
                val contentIntent = PendingIntent.getActivity(
                    context,
                    item.id.hashCode() + 13,
                    openDownloads,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )

                val builder = NotificationCompat.Builder(context, CHANNEL_DOWNLOAD_COMPLETE)
                    .setContentTitle("Download failed")
                    .setContentText(item.title)
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setColor(0xFF5B47FF.toInt())
                    .setOngoing(false)
                    .setAutoCancel(true)
                    .setContentIntent(contentIntent)
                    .addAction(0, "Retry", retryPending)

                try {
                    manager.notify(item.id.hashCode(), builder.build())
                } catch (_: SecurityException) {}
            }

            else -> Unit
        }
    }

    /** Android 15 dataSync 6-hour limit notification (§7, Design §11). */
    fun notifyTimedOutPaused() {
        val resumeAllIntent = Intent(context, DownloadForegroundService::class.java).apply {
            action = DownloadForegroundService.ACTION_RESUME_ALL
        }
        val resumePending = servicePendingIntent(9901, resumeAllIntent)

        val openDownloads = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_downloads", true)
        }
        val contentIntent = PendingIntent.getActivity(
            context, 9902, openDownloads,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_DOWNLOAD_COMPLETE)
            .setContentTitle("Downloads paused")
            .setContentText("Tap to resume")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setColor(0xFF5B47FF.toInt())
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .addAction(0, "Resume", resumePending)
            .build()

        try {
            manager.notify(9901, notification)
        } catch (_: SecurityException) {}
    }

    fun notifyAppUpdateReady(version: String) {
        val openUpdates = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_updates", true)
        }
        val pending = PendingIntent.getActivity(
            context, 9801, openUpdates,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_UPDATES)
            .setContentTitle("Update ready to install")
            .setContentText("VidGrab $version · tap to install")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setColor(0xFF5B47FF.toInt())
            .setAutoCancel(true)
            .setContentIntent(pending)
            .addAction(0, "Install", pending)
            .build()
        try {
            manager.notify(9801, notification)
        } catch (_: SecurityException) {}
    }

    fun notifyEnginesReady(count: Int) {
        val openUpdates = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_updates", true)
        }
        val pending = PendingIntent.getActivity(
            context, 9802, openUpdates,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val body = if (count == 1) "1 engine update is ready" else "$count engine updates are ready"
        val notification = NotificationCompat.Builder(context, CHANNEL_UPDATES)
            .setContentTitle("Restart to apply updates")
            .setContentText(body)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setColor(0xFF5B47FF.toInt())
            .setAutoCancel(true)
            .setContentIntent(pending)
            .addAction(0, "Restart app", pending)
            .build()
        try {
            manager.notify(9802, notification)
        } catch (_: SecurityException) {}
    }

    fun notifyAppUpdated() {
        val openApp = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            context, 9803, openApp,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_UPDATES)
            .setContentTitle("VidGrab updated")
            .setContentText("Tap to open")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setColor(0xFF5B47FF.toInt())
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        try {
            manager.notify(9803, notification)
        } catch (_: SecurityException) {}
    }

    fun cancel(notificationId: Int) {
        manager.cancel(notificationId)
    }

    /** §5 & Design §11: Summary notification posted once when the final item of a playlist ends. */
    fun notifyPlaylistFinished(
        playlistId: String,
        playlistTitle: String,
        savedCount: Int,
        skippedCount: Int,
        failedCount: Int,
    ) {
        val openDownloads = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_downloads", true)
        }
        val contentIntent = PendingIntent.getActivity(
            context,
            playlistId.hashCode(),
            openDownloads,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val parts = buildList {
            add("$savedCount saved")
            if (skippedCount > 0) add("$skippedCount skipped")
            if (failedCount > 0) add("$failedCount failed")
        }
        val body = "$playlistTitle · ${parts.joinToString(", ")}"
        val notification = NotificationCompat.Builder(context, CHANNEL_DOWNLOAD_COMPLETE)
            .setContentTitle("Playlist finished")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setColor(0xFF5B47FF.toInt())
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()
        try {
            manager.notify(("playlist_$playlistId").hashCode(), notification)
        } catch (_: SecurityException) {}
    }

    private fun servicePendingIntent(requestCode: Int, intent: Intent): PendingIntent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(
                context, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else {
            PendingIntent.getService(
                context, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }

    private fun formatSpeed(bytesPerSec: Long): String =
        "%.1f MB/s".format(java.util.Locale.US, bytesPerSec / 1024.0 / 1024.0)
}
