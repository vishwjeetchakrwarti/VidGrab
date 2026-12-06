package com.videodownloader.app.data.repository

import com.videodownloader.app.data.local.DownloadDao
import com.videodownloader.app.data.local.DownloadItemEntity
import com.videodownloader.app.data.model.DownloadItem
import com.videodownloader.app.data.model.DownloadStatus
import com.videodownloader.app.data.model.RequestHeaders
import com.videodownloader.app.data.model.SponsorBlockStatus
import com.videodownloader.app.data.model.StreamProgressInfo
import com.videodownloader.app.data.model.StreamSelection
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class DownloadRepository(private val dao: DownloadDao) {

    private val json = Json { ignoreUnknownKeys = true }

    val allItems: Flow<List<DownloadItem>> = dao.observeAll().map { list -> list.map { it.toDomain() } }

    suspend fun onAppStart() {
        // Order matters: SAVING -> PAUSED 100% first, then ACTIVE/MERGING -> PAUSED
        dao.markStaleSavingAsPaused()
        dao.markStaleActiveAsPaused()
    }

    suspend fun findById(id: String): DownloadItem? = dao.findById(id)?.toDomain()

    suspend fun getAllIds(): Set<String> = dao.getAllIds().toSet()

    suspend fun upsert(item: DownloadItem) = dao.upsert(item.toEntity())

    suspend fun updateProgress(
        id: String,
        progress: Int,
        speed: Long,
        eta: Long?,
        streamProgress: List<StreamProgressInfo> = emptyList(),
    ) = dao.updateProgress(id, progress, speed, eta, json.encodeToString(streamProgress))

    suspend fun updateSaveProgress(id: String, progress: Int) =
        dao.updateSaveProgress(id, progress)

    suspend fun updateStatus(id: String, status: DownloadStatus) = dao.updateStatus(id, status)

    suspend fun delete(id: String) = dao.delete(id)

    suspend fun findByPlaylistId(playlistId: String): List<DownloadItem> =
        dao.findByPlaylistId(playlistId).map { it.toDomain() }

    suspend fun updateSelection(id: String, selection: StreamSelection) =
        dao.updateSelectionJson(id, json.encodeToString(selection))

    suspend fun updateSponsorBlockStatus(id: String, status: SponsorBlockStatus) =
        dao.updateSponsorBlockStatus(id, status)

    private fun DownloadItem.toEntity() = DownloadItemEntity(
        id = id,
        title = title,
        thumbnailUrl = thumbnailUrl,
        sourceUrl = sourceUrl,
        selectionJson = json.encodeToString(selection),
        headersJson = json.encodeToString(headers),
        status = status,
        progressPercent = progressPercent,
        speedBytesPerSec = speedBytesPerSec,
        etaSeconds = etaSeconds,
        finalSizeBytes = finalSizeBytes,
        outputUri = outputUri,
        displayName = displayName,
        mimeType = mimeType,
        outputContainer = outputContainer,
        durationMs = durationMs,
        retryCount = retryCount,
        errorMessage = errorMessage,
        createdAtMillis = createdAtMillis,
        playlistId = playlistId,
        playlistTitle = playlistTitle,
        isSkipped = isSkipped,
        skipReason = skipReason,
        sponsorBlockStatus = sponsorBlockStatus,
        streamProgressJson = json.encodeToString(streamProgress),
    )

    private fun DownloadItemEntity.toDomain() = DownloadItem(
        id = id,
        title = title,
        thumbnailUrl = thumbnailUrl,
        sourceUrl = sourceUrl,
        selection = runCatching { json.decodeFromString<StreamSelection>(selectionJson) }.getOrDefault(StreamSelection()),
        headers = runCatching { json.decodeFromString<RequestHeaders>(headersJson) }.getOrDefault(RequestHeaders()),
        status = status,
        progressPercent = progressPercent,
        speedBytesPerSec = speedBytesPerSec,
        etaSeconds = etaSeconds,
        streamProgress = runCatching { json.decodeFromString<List<StreamProgressInfo>>(streamProgressJson) }.getOrDefault(emptyList()),
        finalSizeBytes = finalSizeBytes,
        outputUri = outputUri,
        displayName = displayName,
        mimeType = mimeType,
        outputContainer = outputContainer,
        durationMs = durationMs,
        retryCount = retryCount,
        errorMessage = errorMessage,
        createdAtMillis = createdAtMillis,
        playlistId = playlistId,
        playlistTitle = playlistTitle,
        isSkipped = isSkipped,
        skipReason = skipReason,
        sponsorBlockStatus = sponsorBlockStatus,
    )
}
