package com.videodownloader.app.data.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import com.videodownloader.app.data.notification.DownloadNotificationManager
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

sealed class InstallOutcome {
    object Success : InstallOutcome()
    object Cancelled : InstallOutcome()
    object SignatureOrVersionConflict : InstallOutcome()
    object StorageFull : InstallOutcome()
    data class Failed(val message: String) : InstallOutcome()
}

object InstallEventBus {
    private val _outcomes = MutableSharedFlow<InstallOutcome>(extraBufferCapacity = 4)
    val outcomes = _outcomes.asSharedFlow()

    fun emit(outcome: InstallOutcome) {
        _outcomes.tryEmit(outcome)
    }
}

/**
 * §8.5 PackageInstaller session commit receiver.
 */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                confirmIntent?.let {
                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(it) }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                InstallEventBus.emit(InstallOutcome.Success)
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                InstallEventBus.emit(InstallOutcome.Cancelled)
            }
            PackageInstaller.STATUS_FAILURE_CONFLICT,
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> {
                InstallEventBus.emit(InstallOutcome.SignatureOrVersionConflict)
            }
            PackageInstaller.STATUS_FAILURE_STORAGE -> {
                InstallEventBus.emit(InstallOutcome.StorageFull)
            }
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "Couldn't install the update. Try again."
                InstallEventBus.emit(InstallOutcome.Failed(msg))
            }
        }
    }
}

/**
 * §8.5 / Design §11: Posts "VidGrab updated — Tap to open" after an app update succeeds.
 */
class AppReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            DownloadNotificationManager(context).notifyAppUpdated()
        }
    }
}
