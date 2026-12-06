package com.videodownloader.app.data.model

import kotlinx.serialization.Serializable

@Serializable
data class PlaylistEntry(
    val id: String,
    val title: String,
    val url: String,
    val thumbnailUrl: String? = null,
    val durationMs: Long? = null,
    val playlistIndex: Int = 0,
)

@Serializable
data class PlaylistInfo(
    val playlistId: String,
    val title: String,
    val sourceLabel: String,
    val sourceUrl: String,
    val entries: List<PlaylistEntry>,
    val unavailableCount: Int = 0,
    val truncatedAt500: Boolean = false,
    val firstThumbnailUrl: String? = null,
    val headers: RequestHeaders = RequestHeaders(),
)

enum class PlaylistQualityKind {
    VIDEO,
    AUDIO,
}

@Serializable
data class PlaylistQualityChoice(
    val kind: PlaylistQualityKind,
    val heightPx: Int = 0,          // e.g. 2160, 1080, 720, 480, 360 (0 for audio)
    val bitrateKbps: Int = 0,       // e.g. 160, 128, 60, 48 (0 for video)
    val codecFamily: String? = null,// null = best available codec for this height/bitrate
    val displayLabel: String,
    val containerLabel: String = "",
    val availableCount: Int = 0,    // count of analyzed videos having this quality ("17 of 23")
    val totalReadyCount: Int = 0,   // total analyzed ready videos ("23")
)

data class ResolvedEntryQuality(
    val selection: StreamSelection?,
    val matchedLabel: String,
    val isExactMatch: Boolean,
    val usedLowerFallback: Boolean,
    val requestedLabel: String,
)

enum class PlaylistVideoState {
    PENDING,
    READY,
    FAILED,
}

data class PlaylistVideoAnalysis(
    val entry: PlaylistEntry,
    val state: PlaylistVideoState = PlaylistVideoState.PENDING,
    val fetchResult: FetchResult? = null,
    val error: String? = null,
)
