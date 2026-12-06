package com.videodownloader.app.data.notification

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build

const val CHANNEL_DOWNLOAD_PROGRESS = "download_progress"
const val CHANNEL_DOWNLOAD_COMPLETE = "download_complete"
const val CHANNEL_UPDATES = "updates"

// Legacy V2 channel IDs — deleted on first V3 launch.
private val LEGACY_CHANNELS = listOf("video_detected", "vpn_service")

/** Creates V3 channels and removes defunct V2 ones. Called once from Application.onCreate(). */
fun registerNotificationChannels(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    val manager = context.getSystemService(NotificationManager::class.java)

    // --- V3 migration: delete old V2 channels if they still exist ---
    LEGACY_CHANNELS.forEach { id -> manager.deleteNotificationChannel(id) }

    manager.createNotificationChannel(
        NotificationChannel(
            CHANNEL_DOWNLOAD_PROGRESS, "Download Progress", NotificationManager.IMPORTANCE_LOW
        ).apply { setSound(null, null) }
    )
    manager.createNotificationChannel(
        NotificationChannel(
            CHANNEL_DOWNLOAD_COMPLETE, "Download Complete", NotificationManager.IMPORTANCE_DEFAULT
        )
    )
    manager.createNotificationChannel(
        NotificationChannel(
            CHANNEL_UPDATES, "Updates", NotificationManager.IMPORTANCE_LOW
        )
    )
}
