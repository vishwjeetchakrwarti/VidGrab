package com.videodownloader.app.ui.downloadmanager

import android.app.Application
import android.content.Intent
import android.content.IntentSender
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.videodownloader.app.VideoDownloaderApp
import com.videodownloader.app.data.engine.PlaylistStreamCache
import com.videodownloader.app.data.engine.RouteResult
import com.videodownloader.app.data.model.DownloadItem
import com.videodownloader.app.data.model.DownloadStatus
import com.videodownloader.app.data.model.FetchHandoff
import com.videodownloader.app.data.storage.StoragePublisher
import com.videodownloader.app.service.DownloadForegroundService
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.util.UUID

enum class DownloadFilter(val label: String) {
    ALL("All"),
    ACTIVE("Active"),
    COMPLETED("Completed"),
    FAILED("Failed"),
}

sealed class DownloadManagerEvent {
    data class ShowSnackbar(val message: String) : DownloadManagerEvent()
    data class RequestMediaDeletePermission(val itemId: String, val intentSender: IntentSender) : DownloadManagerEvent()
    data class OpenChooseQuality(val fetchId: String) : DownloadManagerEvent()
}

class DownloadManagerViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as VideoDownloaderApp
    private val repo = app.downloadRepository

    private val _selectedFilter = MutableStateFlow(DownloadFilter.ALL)
    val selectedFilter: StateFlow<DownloadFilter> = _selectedFilter.asStateFlow()

    private val _events = MutableSharedFlow<DownloadManagerEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<DownloadManagerEvent> = _events.asSharedFlow()

    private var pendingDeleteId: String? = null

    val allDownloads: StateFlow<List<DownloadItem>> = repo.allItems
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activeCount: StateFlow<Int> = allDownloads
        .map { list ->
            list.count {
                it.status == DownloadStatus.ACTIVE ||
                    it.status == DownloadStatus.QUEUED ||
                    it.status == DownloadStatus.MERGING ||
                    it.status == DownloadStatus.SAVING
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    /**
     * Filtered & sorted list (Design §8):
     * Active / queued / merging / saving / paused always pinned above completed / failed in All,
     * newest first within each group.
     */
    val visibleDownloads: StateFlow<List<DownloadItem>> = combine(allDownloads, _selectedFilter) { items, filter ->
        val filtered = when (filter) {
            DownloadFilter.ALL -> items
            DownloadFilter.ACTIVE -> items.filter { it.isInActiveGroup() }
            DownloadFilter.COMPLETED -> items.filter { it.status == DownloadStatus.COMPLETED }
            DownloadFilter.FAILED -> items.filter { it.status == DownloadStatus.FAILED }
        }
        val (activeGroup, finishedGroup) = filtered.partition { it.isInActiveGroup() }
        activeGroup.sortedByDescending { it.createdAtMillis } + finishedGroup.sortedByDescending { it.createdAtMillis }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun selectFilter(filter: DownloadFilter) {
        _selectedFilter.value = filter
    }

    fun pause(item: DownloadItem) {
        val intent = Intent(app, DownloadForegroundService::class.java).apply {
            action = DownloadForegroundService.ACTION_PAUSE
            putExtra(DownloadForegroundService.EXTRA_DOWNLOAD_ID, item.id)
        }
        app.startService(intent)
    }

    fun resume(item: DownloadItem) {
        val intent = Intent(app, DownloadForegroundService::class.java).apply {
            action = DownloadForegroundService.ACTION_RESUME
            putExtra(DownloadForegroundService.EXTRA_DOWNLOAD_ID, item.id)
        }
        runCatching { ContextCompat.startForegroundService(app, intent) }
    }

    fun cancelDownload(item: DownloadItem) {
        viewModelScope.launch {
            if (DownloadForegroundService.isRunning) {
                val intent = Intent(app, DownloadForegroundService::class.java).apply {
                    action = DownloadForegroundService.ACTION_CANCEL
                    putExtra(DownloadForegroundService.EXTRA_DOWNLOAD_ID, item.id)
                }
                app.startService(intent)
            } else {
                StoragePublisher.deleteStagingDir(app, item.id)
                repo.delete(item.id)
            }
            _events.tryEmit(DownloadManagerEvent.ShowSnackbar("Download cancelled"))
        }
    }

    fun retry(item: DownloadItem) {
        viewModelScope.launch {
            repo.upsert(
                item.copy(
                    status = DownloadStatus.QUEUED,
                    speedBytesPerSec = 0,
                    etaSeconds = null,
                    errorMessage = null,
                    isSkipped = false,
                    skipReason = null,
                    retryCount = 0,
                )
            )
            val intent = Intent(app, DownloadForegroundService::class.java).apply {
                action = DownloadForegroundService.ACTION_START_QUEUE
            }
            runCatching { ContextCompat.startForegroundService(app, intent) }
        }
    }

    fun chooseQualityForSkipped(item: DownloadItem) {
        viewModelScope.launch {
            val cached = PlaylistStreamCache.get(item.sourceUrl)
            val fetched = if (cached != null) {
                cached
            } else {
                val settings = runCatching { app.settingsRepository.settingsFlow.first() }.getOrNull()
                when (val res = app.downloadRouter.fetch(
                    url = item.sourceUrl,
                    headers = item.headers,
                    maxRetries = 1,
                    multiAudioEnabled = settings?.multiAudioTrackEnabled ?: false,
                    skipPlaylistUrlCheck = true,
                    sponsorBlockEnabled = settings?.sponsorBlockEnabled ?: false,
                )) {
                    is RouteResult.Fetched -> {
                        PlaylistStreamCache.put(item.sourceUrl, res.result)
                        res.result
                    }
                    else -> null
                }
            }

            if (fetched == null) {
                _events.tryEmit(DownloadManagerEvent.ShowSnackbar("Couldn't read video streams"))
                return@launch
            }
            val fetchId = UUID.randomUUID().toString()
            app.fetchResultCache[fetchId] = FetchHandoff(
                result = fetched,
                replaceDownloadId = item.id,
                playlistTitle = item.playlistTitle,
            )
            _events.tryEmit(DownloadManagerEvent.OpenChooseQuality(fetchId))
        }
    }

    fun deleteItem(item: DownloadItem, deleteDeviceFile: Boolean) {
        if (item.isInActiveGroup() && item.status != DownloadStatus.PAUSED) {
            cancelDownload(item)
            return
        }
        viewModelScope.launch {
            if (deleteDeviceFile && !item.outputUri.isNullOrBlank()) {
                when (val result = StoragePublisher.deletePublishedUri(app, item.outputUri)) {
                    is StoragePublisher.DeleteResult.Deleted -> {
                        StoragePublisher.deleteStagingDir(app, item.id)
                        repo.delete(item.id)
                    }
                    is StoragePublisher.DeleteResult.NeedsUserPermission -> {
                        pendingDeleteId = item.id
                        _events.tryEmit(
                            DownloadManagerEvent.RequestMediaDeletePermission(item.id, result.intentSender)
                        )
                    }
                    is StoragePublisher.DeleteResult.Failed -> {
                        _events.tryEmit(DownloadManagerEvent.ShowSnackbar(result.message))
                    }
                }
            } else {
                StoragePublisher.deleteStagingDir(app, item.id)
                repo.delete(item.id)
            }
        }
    }

    fun onMediaDeletePermissionResult(granted: Boolean) {
        val id = pendingDeleteId ?: return
        pendingDeleteId = null
        if (granted) {
            viewModelScope.launch {
                StoragePublisher.deleteStagingDir(app, id)
                repo.delete(id)
            }
        }
    }
}

fun DownloadItem.isInActiveGroup(): Boolean = when (status) {
    DownloadStatus.ACTIVE,
    DownloadStatus.QUEUED,
    DownloadStatus.MERGING,
    DownloadStatus.SAVING,
    DownloadStatus.PAUSED -> true
    DownloadStatus.COMPLETED,
    DownloadStatus.FAILED -> false
}
