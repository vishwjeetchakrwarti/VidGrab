package com.videodownloader.app.service

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.videodownloader.app.R
import com.videodownloader.app.VideoDownloaderApp
import com.videodownloader.app.data.engine.DownloadOutcome
import com.videodownloader.app.data.model.AppSettings
import com.videodownloader.app.data.model.DownloadItem
import com.videodownloader.app.data.model.DownloadStatus
import com.videodownloader.app.data.model.SponsorBlockStatus
import com.videodownloader.app.data.model.StreamProgressInfo
import com.videodownloader.app.data.notification.CHANNEL_DOWNLOAD_PROGRESS
import com.videodownloader.app.data.notification.DownloadNotificationManager
import com.videodownloader.app.data.storage.StoragePublisher
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Owns active downloads (§2.4 Staging -> Verify -> Publish -> Cleanup, §4.6, §7):
 * - Engines & FFmpeg write ONLY to staging/{downloadId}
 * - Publishes finished media + optional subtitles/thumbnail to MediaStore.Downloads or SAF tree
 * - Handles Pause/Resume (including resume from Saving · 100%), Cancel, Android 15 onTimeout()
 */
class DownloadForegroundService : Service() {

    private val serviceJob = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.IO + serviceJob)
    private lateinit var notifications: DownloadNotificationManager
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val queueMutex = Mutex()

    private val sidecarClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        notifications = DownloadNotificationManager(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    FOREGROUND_ID,
                    placeholderNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(FOREGROUND_ID, placeholderNotification())
            }
        }.onFailure {
            Log.e(TAG, "startForeground failed: ${it.message}", it)
        }

        when (intent?.action) {
            ACTION_START_QUEUE -> processQueue()
            ACTION_PAUSE -> intent.getStringExtra(EXTRA_DOWNLOAD_ID)?.let { handlePause(it) }
            ACTION_RESUME -> intent.getStringExtra(EXTRA_DOWNLOAD_ID)?.let { handleResume(it) }
            ACTION_RESUME_ALL -> handleResumeAll()
            ACTION_CANCEL -> intent.getStringExtra(EXTRA_DOWNLOAD_ID)?.let { handleCancel(it) }
        }
        return START_STICKY
    }

    /** Foreground service timeout (§7): pause all active downloads cleanly. */
    override fun onTimeout(startId: Int) {
        pauseAllOnTimeout()
        super.onTimeout(startId)
    }

    /** Android 15 dataSync 6-hour limit (§7) entrypoint when invoked by runtime. */
    @Suppress("unused")
    fun onTimeout(startId: Int, fgsType: Int) {
        pauseAllOnTimeout()
    }

    private fun pauseAllOnTimeout() {
        Log.w(TAG, "Foreground service dataSync timeout reached; pausing downloads")
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        scope.launch {
            val app = application as VideoDownloaderApp
            val items = app.downloadRepository.allItems.first()
            items.filter {
                it.status == DownloadStatus.ACTIVE ||
                    it.status == DownloadStatus.MERGING ||
                    it.status == DownloadStatus.QUEUED
            }.forEach { item ->
                app.downloadRepository.updateStatus(item.id, DownloadStatus.PAUSED)
                notifications.cancel(item.id.hashCode())
            }
            notifications.notifyTimedOutPaused()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun handlePause(downloadId: String) {
        activeJobs.remove(downloadId)?.cancel()
        val app = application as VideoDownloaderApp
        app.ytDlpEngine.cancelDownloadProcesses(downloadId)
        scope.launch {
            val existing = app.downloadRepository.findById(downloadId)
            if (existing != null && (existing.status == DownloadStatus.ACTIVE || existing.status == DownloadStatus.QUEUED)) {
                app.downloadRepository.updateStatus(downloadId, DownloadStatus.PAUSED)
                notifications.cancel(downloadId.hashCode())
            }
            processQueue()
            checkStop()
        }
    }

    private fun handleResume(downloadId: String) {
        scope.launch {
            val app = application as VideoDownloaderApp
            app.downloadRepository.updateStatus(downloadId, DownloadStatus.QUEUED)
            processQueue()
        }
    }

    private fun handleResumeAll() {
        scope.launch {
            val app = application as VideoDownloaderApp
            val items = app.downloadRepository.allItems.first()
            items.filter { it.status == DownloadStatus.PAUSED }.forEach {
                app.downloadRepository.updateStatus(it.id, DownloadStatus.QUEUED)
            }
            processQueue()
        }
    }

    private fun handleCancel(downloadId: String) {
        activeJobs.remove(downloadId)?.cancel()
        val app = application as VideoDownloaderApp
        app.ytDlpEngine.cancelDownloadProcesses(downloadId)
        scope.launch {
            val existing = app.downloadRepository.findById(downloadId)
            if (existing != null && existing.status != DownloadStatus.COMPLETED) {
                if (!existing.outputUri.isNullOrBlank()) {
                    StoragePublisher.deletePublishedUri(this@DownloadForegroundService, existing.outputUri)
                }
                app.downloadRepository.delete(downloadId)
                notifications.cancel(downloadId.hashCode())
                StoragePublisher.deleteStagingDir(this@DownloadForegroundService, downloadId)
            }
            processQueue()
            checkStop()
        }
    }

    private fun processQueue() {
        val app = application as VideoDownloaderApp
        scope.launch {
            queueMutex.withLock {
                val snapshot = app.downloadRepository.allItems.first()
                val queued = snapshot
                    .filter { it.status == DownloadStatus.QUEUED }
                    .sortedByDescending { it.createdAtMillis }

                val settings = app.settingsRepository.settingsFlow.first()
                val threadCount = settings.threadCount
                val parallelLimit = settings.parallelDownloads.coerceIn(
                    com.videodownloader.app.data.model.MIN_PARALLEL_DOWNLOADS,
                    com.videodownloader.app.data.model.MAX_PARALLEL_DOWNLOADS,
                )

                for (item in queued) {
                    if (activeJobs.size >= parallelLimit) break
                    if (activeJobs.containsKey(item.id)) continue

                    lateinit var job: Job
                    job = scope.launch(start = CoroutineStart.LAZY) {
                        runDownloadPipeline(app, item, settings.storageLocationUri, threadCount)
                    }
                    if (activeJobs.putIfAbsent(item.id, job) == null) {
                        job.start()
                    }
                }
                checkStop()
            }
        }
    }

    private suspend fun runDownloadPipeline(
        app: VideoDownloaderApp,
        initialItem: DownloadItem,
        configuredTreeUri: String?,
        threadCount: Int,
    ) {
        val isFinished = AtomicBoolean(false)
        var currentItem = initialItem
        val stagingDir = StoragePublisher.getStagingDir(this@DownloadForegroundService, currentItem.id)
        var lastProgressTime = 0L

        try {
            // Check if killed mid-Saving (§2.4): staged media already exists at 100%
            val existingStaged = if (currentItem.progressPercent >= 100) {
                StoragePublisher.findStagedMediaFile(this@DownloadForegroundService, currentItem.id)
            } else null

            val stagedMediaFile: File = if (existingStaged != null) {
                // Clean any partial published entry before repeating Step 3
                if (!currentItem.outputUri.isNullOrBlank()) {
                    StoragePublisher.deletePublishedUri(this@DownloadForegroundService, currentItem.outputUri)
                }
                existingStaged
            } else {
                // Step 1: Stage — download and optional remux into staging/{downloadId}
                var currentStreamProgress = com.videodownloader.app.data.engine.DownloadRouter.buildInitialStreamProgress(currentItem.selection)
                val highestPct = AtomicInteger(currentItem.progressPercent)
                val progressMutex = Mutex()
                currentItem = currentItem.copy(
                    status = DownloadStatus.ACTIVE,
                    errorMessage = null,
                    streamProgress = currentStreamProgress,
                )
                app.downloadRepository.upsert(currentItem)
                notifications.updateProgress(currentItem)

                val appSettings = runCatching { app.settingsRepository.settingsFlow.first() }.getOrNull() ?: AppSettings()
                val outcome = app.downloadRouter.executeManagedDownload(
                    item = currentItem,
                    settings = appSettings,
                    outputDir = stagingDir.absolutePath,
                    onSelectionUpdated = { newSelection, newContainer ->
                        currentStreamProgress = com.videodownloader.app.data.engine.DownloadRouter.buildInitialStreamProgress(newSelection)
                        currentItem = currentItem.copy(
                            selection = newSelection,
                            outputContainer = newContainer,
                            streamProgress = currentStreamProgress,
                        )
                        app.downloadRepository.upsert(currentItem)
                    },
                    onStreamProgress = { streams ->
                        currentStreamProgress = streams
                    },
                    onProgress = { percent, speed, eta ->
                        if (!isFinished.get() && activeJobs.containsKey(currentItem.id)) {
                            val now = System.currentTimeMillis()
                            val prevPct = highestPct.get()
                            val clamped = percent.coerceIn(0, 100)
                            val firstPositive = prevPct <= 0 && clamped > 0
                            if (clamped == 100 || firstPositive || now - lastProgressTime >= 200) {
                                lastProgressTime = now
                                val monotonicPct = highestPct.accumulateAndGet(clamped) { old, next -> maxOf(old, next) }
                                val snapshotStreams = currentStreamProgress
                                val updated = currentItem.copy(
                                    status = DownloadStatus.ACTIVE,
                                    progressPercent = monotonicPct,
                                    speedBytesPerSec = speed,
                                    etaSeconds = eta,
                                    streamProgress = snapshotStreams,
                                )
                                currentItem = updated
                                scope.launch {
                                    progressMutex.withLock {
                                        if (!isFinished.get() && activeJobs.containsKey(currentItem.id)) {
                                            app.downloadRepository.updateProgress(
                                                currentItem.id,
                                                monotonicPct,
                                                speed,
                                                eta,
                                                snapshotStreams,
                                            )
                                            notifications.updateProgress(updated)
                                        }
                                    }
                                }
                            }
                        }
                    },
                    onMerging = {
                        if (!isFinished.get() && activeJobs.containsKey(currentItem.id)) {
                            scope.launch {
                                val doneStreams = currentStreamProgress.map { it.copy(progressPercent = 100, speedBytesPerSec = 0L, isCompleted = true) }
                                currentItem = currentItem.copy(
                                    status = DownloadStatus.MERGING,
                                    speedBytesPerSec = 0L,
                                    progressPercent = 100,
                                    streamProgress = doneStreams,
                                )
                                app.downloadRepository.upsert(currentItem)
                                notifications.updateProgress(currentItem)
                            }
                        }
                    }
                )

                when (outcome) {
                    is DownloadOutcome.Success -> {
                        val f = File(outcome.filePath)
                        if (!f.exists() || f.length() <= 0L) {
                            throw Exception("Staged output file is empty")
                        }
                        currentItem = currentItem.copy(sponsorBlockStatus = outcome.sponsorBlockStatus)
                        f
                    }
                    is DownloadOutcome.Skipped -> {
                        isFinished.set(true)
                        activeJobs.remove(currentItem.id)
                        notifications.cancel(currentItem.id.hashCode())
                        val skippedItem = currentItem.copy(
                            status = DownloadStatus.FAILED,
                            isSkipped = true,
                            skipReason = outcome.reason,
                            errorMessage = "Skipped · ${outcome.reason}",
                            speedBytesPerSec = 0L,
                            etaSeconds = null,
                        )
                        app.downloadRepository.upsert(skippedItem)
                        notifications.notifyFinished(skippedItem)
                        checkPlaylistCompletion(skippedItem)
                        StoragePublisher.deleteStagingDir(this@DownloadForegroundService, currentItem.id)
                        return
                    }
                    is DownloadOutcome.Failure -> {
                        throw Exception(outcome.message)
                    }
                }
            }

            // Stage optional sidecars (subtitles, thumbnail) per §2.4 step 3
            val sidecars = stageSidecarFiles(currentItem, stagingDir)

            // Step 3: Publish to MediaStore.Downloads / SAF with 1 MB buffer ("Saving... {n}%")
            currentItem = currentItem.copy(status = DownloadStatus.SAVING, progressPercent = 0, speedBytesPerSec = 0L, etaSeconds = null)
            app.downloadRepository.upsert(currentItem)
            notifications.updateProgress(currentItem)

            var lastSavePct = -1
            val isAudioOnly = currentItem.selection.audio.isNotEmpty() &&
                currentItem.selection.video == null &&
                currentItem.selection.mix == null

            val published = StoragePublisher.publishDownload(
                context = this@DownloadForegroundService,
                stagedMediaFile = stagedMediaFile,
                sidecars = sidecars,
                preferredTitle = currentItem.title,
                isAudioOnly = isAudioOnly,
                customTreeUri = configuredTreeUri,
                onSaveProgress = { pct ->
                    if (pct != lastSavePct && (pct == 100 || pct - lastSavePct >= 5)) {
                        lastSavePct = pct
                        scope.launch {
                            val savingItem = currentItem.copy(status = DownloadStatus.SAVING, progressPercent = pct)
                            app.downloadRepository.updateSaveProgress(currentItem.id, pct)
                            notifications.updateProgress(savingItem)
                        }
                    }
                },
                onPickedFolderUnavailable = {
                    app.settingsRepository.setStorageLocationUri(null)
                    app.emitSnackbar("Your chosen folder isn't available. Saving to Downloads instead.")
                }
            )

            // Step 4: Record content:// URI, displayName, mimeType, size
            isFinished.set(true)
            activeJobs.remove(currentItem.id)
            notifications.cancel(currentItem.id.hashCode())

            val completedItem = currentItem.copy(
                status = DownloadStatus.COMPLETED,
                outputUri = published.contentUri,
                displayName = published.displayName,
                mimeType = published.mimeType,
                outputContainer = stagedMediaFile.extension.lowercase().ifBlank { currentItem.outputContainer },
                finalSizeBytes = published.sizeBytes,
                progressPercent = 100,
                speedBytesPerSec = 0L,
                etaSeconds = 0L,
                errorMessage = null,
            )
            app.downloadRepository.upsert(completedItem)
            notifications.notifyFinished(completedItem)
            checkPlaylistCompletion(completedItem)

            // Step 5: Clean up staging directory after step 4
            StoragePublisher.deleteStagingDir(this@DownloadForegroundService, currentItem.id)
        } catch (e: CancellationException) {
            isFinished.set(true)
            activeJobs.remove(currentItem.id)
            notifications.cancel(currentItem.id.hashCode())
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Download failed for ${currentItem.title}: ${e.message}", e)
            isFinished.set(true)
            notifications.cancel(currentItem.id.hashCode())

            // Only auto-retry transient network failures up to 2 times (avoid 403/deterministic retry loops)
            val msg = e.message.orEmpty()
            val msgLower = msg.lowercase()
            val isNoSpace = msgLower.contains("not enough storage space")
            val isDrm = msgLower.contains("drm-protected")
            val isTransient = com.videodownloader.app.data.engine.DownloadRouter.isTransientFailure(msg) ||
                msgLower.contains("unexpected end of stream") ||
                msgLower.contains("broken pipe") ||
                msgLower.contains("short slice")
            val nextRetry = currentItem.retryCount + 1
            if (isNoSpace || isDrm || !isTransient || currentItem.retryCount >= 2) {
                val failedItem = currentItem.copy(
                    status = DownloadStatus.FAILED,
                    errorMessage = msg.ifBlank { "Download failed" },
                    speedBytesPerSec = 0L,
                )
                app.downloadRepository.upsert(failedItem)
                notifications.notifyFinished(failedItem)
                checkPlaylistCompletion(failedItem)
            } else {
                val delayMs = if (nextRetry == 1) 2500L else 6000L
                val waitingItem = currentItem.copy(
                    status = DownloadStatus.ACTIVE,
                    speedBytesPerSec = 0L,
                    etaSeconds = null,
                    retryCount = nextRetry,
                )
                app.downloadRepository.upsert(waitingItem)
                delay(delayMs)
                val retryingItem = waitingItem.copy(status = DownloadStatus.QUEUED)
                app.downloadRepository.upsert(retryingItem)
            }
        } finally {
            activeJobs.remove(currentItem.id)
            processQueue()
            checkStop()
        }
    }

    private fun stageSidecarFiles(item: DownloadItem, stagingDir: File): List<Pair<File, String>> {
        val sidecars = mutableListOf<Pair<File, String>>()

        // Selected subtitles
        item.selection.subtitles.forEachIndexed { idx, track ->
            runCatching {
                val req = Request.Builder().url(track.url).build()
                sidecarClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val bytes = resp.body?.bytes()
                        if (bytes != null && bytes.isNotEmpty()) {
                            val ext = if (track.url.contains(".vtt", true)) "vtt" else "srt"
                            val lang = track.languageCode.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "sub$idx" }
                            val f = File(stagingDir, "sub_${idx}_$lang.$ext")
                            f.writeBytes(bytes)
                            sidecars += f to "$lang.$ext"
                        }
                    }
                }
            }
        }

        // Thumbnail if checked
        if (item.selection.includeThumbnail && !item.thumbnailUrl.isNullOrBlank()) {
            runCatching {
                val req = Request.Builder().url(item.thumbnailUrl).build()
                sidecarClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val bytes = resp.body?.bytes()
                        if (bytes != null && bytes.isNotEmpty()) {
                            val ct = resp.header("Content-Type").orEmpty().lowercase()
                            val ext = when {
                                ct.contains("png") -> "png"
                                ct.contains("webp") -> "webp"
                                else -> "jpg"
                            }
                            val f = File(stagingDir, "thumb.$ext")
                            f.writeBytes(bytes)
                            sidecars += f to ext
                        }
                    }
                }
            }
        }

        return sidecars
    }

    private suspend fun checkPlaylistCompletion(finishedItem: DownloadItem) {
        val pid = finishedItem.playlistId ?: return
        val app = application as VideoDownloaderApp
        val allInPlaylist = app.downloadRepository.findByPlaylistId(pid)
        if (allInPlaylist.isEmpty()) return
        val anyRemaining = allInPlaylist.any {
            it.status == DownloadStatus.QUEUED ||
                it.status == DownloadStatus.ACTIVE ||
                it.status == DownloadStatus.MERGING ||
                it.status == DownloadStatus.SAVING ||
                it.status == DownloadStatus.PAUSED
        }
        if (!anyRemaining) {
            val saved = allInPlaylist.count { it.status == DownloadStatus.COMPLETED }
            val skipped = allInPlaylist.count { it.status == DownloadStatus.FAILED && it.isSkipped }
            val failed = allInPlaylist.count { it.status == DownloadStatus.FAILED && !it.isSkipped }
            notifications.notifyPlaylistFinished(
                playlistId = pid,
                playlistTitle = finishedItem.playlistTitle ?: "Playlist",
                savedCount = saved,
                skippedCount = skipped,
                failedCount = failed,
            )
        }
    }

    private suspend fun checkStop() {
        val app = application as VideoDownloaderApp
        val snapshot = app.downloadRepository.allItems.first()
        val hasOngoing = snapshot.any {
            it.status == DownloadStatus.QUEUED ||
                it.status == DownloadStatus.ACTIVE ||
                it.status == DownloadStatus.MERGING ||
                it.status == DownloadStatus.SAVING
        }
        if (!hasOngoing && activeJobs.isEmpty()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun placeholderNotification() =
        NotificationCompat.Builder(this, CHANNEL_DOWNLOAD_PROGRESS)
            .setContentTitle(getString(R.string.app_name))
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setColor(0xFF5B47FF.toInt())
            .setOngoing(true)
            .build()

    override fun onDestroy() {
        isRunning = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        serviceJob.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "DownloadService"
        private const val MAX_CONCURRENT_DOWNLOADS = 2

        @Volatile
        var isRunning = false
            private set

        const val ACTION_START_QUEUE = "com.videodownloader.app.action.START_QUEUE"
        const val ACTION_PAUSE = "com.videodownloader.app.action.PAUSE"
        const val ACTION_RESUME = "com.videodownloader.app.action.RESUME"
        const val ACTION_RESUME_ALL = "com.videodownloader.app.action.RESUME_ALL"
        const val ACTION_CANCEL = "com.videodownloader.app.action.CANCEL"
        const val EXTRA_DOWNLOAD_ID = "download_id"
        private const val FOREGROUND_ID = 4301
    }
}
