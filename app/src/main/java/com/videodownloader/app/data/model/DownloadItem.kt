package com.videodownloader.app.data.model

import kotlinx.serialization.Serializable

enum class DownloadStatus { QUEUED, ACTIVE, MERGING, SAVING, PAUSED, COMPLETED, FAILED }

@Serializable
data class StreamProgressInfo(
    val label: String,
    val progressPercent: Int = 0,
    val speedBytesPerSec: Long = 0L,
    val totalBytes: Long? = null,
    val isCompleted: Boolean = false,
)

/** One row in the Download Manager (§4.6 / §2.4). Persisted so it survives process death (§7). */
data class DownloadItem(
    val id: String,
    val title: String,
    val thumbnailUrl: String?,
    val sourceUrl: String,
    val selection: StreamSelection,
    val headers: RequestHeaders,
    val status: DownloadStatus,
    val progressPercent: Int = 0,
    val speedBytesPerSec: Long = 0,
    val etaSeconds: Long? = null,
    val streamProgress: List<StreamProgressInfo> = emptyList(),
    val finalSizeBytes: Long? = null,
    val outputUri: String? = null,       // content:// destination URI (§2.4)
    val displayName: String? = null,     // sanitized final filename e.g. "Title.mp4"
    val mimeType: String? = null,        // e.g. "video/mp4" or "audio/mp4"
    val outputContainer: String = "mp4", // falls back to "mkv" per §4.3 container rule
    val durationMs: Long? = null,
    val retryCount: Int = 0,
    val errorMessage: String? = null,
    val createdAtMillis: Long = System.currentTimeMillis(),
    val playlistId: String? = null,
    val playlistTitle: String? = null,
    val isSkipped: Boolean = false,
    val skipReason: String? = null,
    val sponsorBlockStatus: SponsorBlockStatus = SponsorBlockStatus.NONE,
)
