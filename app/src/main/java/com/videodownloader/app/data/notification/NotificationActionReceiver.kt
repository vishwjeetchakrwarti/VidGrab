package com.videodownloader.app.data.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat

const val ACTION_DISMISS_NOTIFICATION = "com.videodownloader.app.action.DISMISS_NOTIFICATION"
const val EXTRA_NOTIFICATION_ID = "com.videodownloader.app.extra.NOTIFICATION_ID"

/**
 * Handles notification dismissal or actions if needed.
 */
class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0)
        if (intent.action == ACTION_DISMISS_NOTIFICATION && notificationId != 0) {
            NotificationManagerCompat.from(context).cancel(notificationId)
        }
    }
}
