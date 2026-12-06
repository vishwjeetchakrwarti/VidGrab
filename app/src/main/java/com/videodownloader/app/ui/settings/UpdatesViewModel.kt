package com.videodownloader.app.ui.settings

import android.app.Application
import android.content.Intent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.videodownloader.app.MainActivity
import com.videodownloader.app.VideoDownloaderApp
import com.videodownloader.app.data.model.DownloadStatus
import com.videodownloader.app.data.update.ComponentId
import com.videodownloader.app.data.update.UpdateEvent
import com.videodownloader.app.data.update.UpdatesUiState
import com.videodownloader.app.service.DownloadForegroundService
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlin.system.exitProcess

class UpdatesViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as VideoDownloaderApp
    private val updateManager = app.updateManager

    val state: StateFlow<UpdatesUiState> = updateManager.state
    val events: SharedFlow<UpdateEvent> = updateManager.events

    val activeDownloadsCount: StateFlow<Int> = app.downloadRepository.allItems
        .map { items ->
            items.count {
                it.status == DownloadStatus.ACTIVE ||
                    it.status == DownloadStatus.QUEUED ||
                    it.status == DownloadStatus.MERGING ||
                    it.status == DownloadStatus.SAVING
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    fun onEnterScreen() {
        updateManager.checkIfStale()
    }

    fun checkNow() = updateManager.checkNow()

    fun updateComponent(id: ComponentId) = updateManager.updateComponent(id)

    fun updateAll() = updateManager.updateAll()

    fun cancelDownload(id: ComponentId) = updateManager.cancelDownload(id)

    fun installAppUpdate() = updateManager.installAppUpdate()

    fun onUnknownSourcesReturned() = updateManager.onUnknownSourcesPermissionReturned()

    /**
     * Design §10 / Engine Spec §8.4:
     * Pause active downloads if any, wait briefly for graceful flush, then cold-restart process.
     */
    fun restartAppNow() {
        viewModelScope.launch {
            if (activeDownloadsCount.value > 0) {
                val items = app.downloadRepository.allItems.first()
                items.filter {
                    it.status == DownloadStatus.ACTIVE ||
                        it.status == DownloadStatus.QUEUED ||
                        it.status == DownloadStatus.MERGING
                }.forEach { item ->
                    val pauseIntent = Intent(app, DownloadForegroundService::class.java).apply {
                        action = DownloadForegroundService.ACTION_PAUSE
                        putExtra(DownloadForegroundService.EXTRA_DOWNLOAD_ID, item.id)
                    }
                    runCatching { app.startService(pauseIntent) }
                    app.downloadRepository.updateStatus(item.id, DownloadStatus.PAUSED)
                }
                delay(350)
            }
            val launchIntent = Intent(app, MainActivity::class.java)
            val componentName = launchIntent.component ?: return@launch
            val restartIntent = Intent.makeRestartActivityTask(componentName).apply {
                putExtra("open_updates", false)
            }
            app.startActivity(restartIntent)
            Runtime.getRuntime().exit(0)
            exitProcess(0)
        }
    }
}
