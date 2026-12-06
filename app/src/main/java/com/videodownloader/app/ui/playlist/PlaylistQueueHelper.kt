package com.videodownloader.app.ui.playlist

import com.videodownloader.app.VideoDownloaderApp
import com.videodownloader.app.data.engine.PlaylistEngine
import com.videodownloader.app.data.engine.PlaylistSessionState
import com.videodownloader.app.data.model.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * Enqueues playlist items in playlist order (§2.5, §4.10) into [DownloadRepository].
 * Uses [PLAYLIST_CHOICE_STREAM_ID] placeholder when resolution happens at download time.
 */
object PlaylistQueueHelper {

    private val json = Json { ignoreUnknownKeys = true }

    fun buildDownloadItemsFromSheet(
        session: PlaylistSessionState,
        choice: PlaylistQualityChoice,
    ): List<DownloadItem> {
        val now = System.currentTimeMillis()
        val choiceJson = json.encodeToString(choice)
        val placeholderStream = StreamFormat(
            id = PLAYLIST_CHOICE_STREAM_ID,
            kind = if (choice.kind == PlaylistQualityKind.AUDIO) StreamKind.AUDIO_ONLY else StreamKind.MIX,
            qualityLabel = choice.displayLabel,
            codec = choice.codecFamily.orEmpty(),
            container = if (choice.kind == PlaylistQualityKind.AUDIO) "m4a" else "mp4",
            estimatedSizeBytes = null,
            directUrl = choiceJson,
        )
        val selection = StreamSelection(
            mix = placeholderStream,
            includeChapters = session.includeChapters,
            includeThumbnail = session.includeThumbnail,
        )
        return session.info.entries.mapIndexed { idx, entry ->
            DownloadItem(
                id = UUID.randomUUID().toString(),
                title = entry.title,
                thumbnailUrl = entry.thumbnailUrl ?: session.info.firstThumbnailUrl,
                sourceUrl = entry.url,
                selection = selection,
                headers = session.headers,
                status = DownloadStatus.QUEUED,
                outputContainer = if (choice.kind == PlaylistQualityKind.AUDIO) "m4a" else "mp4",
                durationMs = entry.durationMs,
                createdAtMillis = now + session.info.entries.size - idx,
                playlistId = session.info.playlistId,
                playlistTitle = session.info.title,
            )
        }
    }

    fun buildDownloadItemsFromPlan(
        session: PlaylistSessionState,
    ): List<DownloadItem> {
        val now = System.currentTimeMillis()
        val common = session.selectedCommonQuality
        val entries = session.info.entries
        return entries.mapIndexedNotNull { idx, entry ->
            if (!session.isEntryIncluded(entry.id)) {
                return@mapIndexedNotNull null
            }
            val createdMs = now + entries.size - idx
            val overrideSelection = session.perVideoOverrides[entry.id]
            val analysis = session.analyses[entry.id]
            val analysisState = analysis?.state

            when {
                overrideSelection != null && overrideSelection.isValid -> {
                    DownloadItem(
                        id = UUID.randomUUID().toString(),
                        title = entry.title,
                        thumbnailUrl = entry.thumbnailUrl ?: session.info.firstThumbnailUrl,
                        sourceUrl = entry.url,
                        selection = overrideSelection.copy(
                            includeChapters = session.includeChapters || overrideSelection.includeChapters,
                            includeThumbnail = session.includeThumbnail || overrideSelection.includeThumbnail,
                        ),
                        headers = session.headers,
                        status = DownloadStatus.QUEUED,
                        outputContainer = pickContainer(overrideSelection),
                        durationMs = entry.durationMs,
                        createdAtMillis = createdMs,
                        playlistId = session.info.playlistId,
                        playlistTitle = session.info.title,
                    )
                }
                analysisState == PlaylistVideoState.FAILED -> {
                    null
                }
                common != null && analysis?.fetchResult != null -> {
                    val resolved = PlaylistEngine.resolveEffectiveSelection(common, analysis.fetchResult)
                    val resolvedSelection = resolved.selection
                    if (resolvedSelection != null && resolvedSelection.isValid) {
                        val withExtras = resolvedSelection.copy(
                            includeChapters = session.includeChapters,
                            includeThumbnail = session.includeThumbnail,
                        )
                        DownloadItem(
                            id = UUID.randomUUID().toString(),
                            title = entry.title,
                            thumbnailUrl = entry.thumbnailUrl ?: session.info.firstThumbnailUrl,
                            sourceUrl = entry.url,
                            selection = withExtras,
                            headers = session.headers,
                            status = DownloadStatus.QUEUED,
                            outputContainer = pickContainer(withExtras),
                            durationMs = entry.durationMs,
                            createdAtMillis = createdMs,
                            playlistId = session.info.playlistId,
                            playlistTitle = session.info.title,
                        )
                    } else {
                        null
                    }
                }
                common != null -> {
                    val choiceJson = json.encodeToString(common)
                    val placeholderStream = StreamFormat(
                        id = PLAYLIST_CHOICE_STREAM_ID,
                        kind = if (common.kind == PlaylistQualityKind.AUDIO) StreamKind.AUDIO_ONLY else StreamKind.MIX,
                        qualityLabel = common.displayLabel,
                        codec = common.codecFamily.orEmpty(),
                        container = if (common.kind == PlaylistQualityKind.AUDIO) "m4a" else "mp4",
                        estimatedSizeBytes = null,
                        directUrl = choiceJson,
                    )
                    DownloadItem(
                        id = UUID.randomUUID().toString(),
                        title = entry.title,
                        thumbnailUrl = entry.thumbnailUrl ?: session.info.firstThumbnailUrl,
                        sourceUrl = entry.url,
                        selection = StreamSelection(
                            mix = placeholderStream,
                            includeChapters = session.includeChapters,
                            includeThumbnail = session.includeThumbnail,
                        ),
                        headers = session.headers,
                        status = DownloadStatus.QUEUED,
                        outputContainer = if (common.kind == PlaylistQualityKind.AUDIO) "m4a" else "mp4",
                        durationMs = entry.durationMs,
                        createdAtMillis = createdMs,
                        playlistId = session.info.playlistId,
                        playlistTitle = session.info.title,
                    )
                }
                else -> null
            }
        }
    }

    suspend fun enqueueItems(app: VideoDownloaderApp, items: List<DownloadItem>) {
        items.forEach { app.downloadRepository.upsert(it) }
    }

    enum class EntryDisplayTier {
        SELECTED,
        LOWER_QUALITY,
        SKIPPED,
    }

    data class EntryQualityStatus(
        val tier: EntryDisplayTier,
        val subtitle: String,
        val resolved: ResolvedEntryQuality? = null,
        val isCustomOverride: Boolean = false,
        val isUnavailable: Boolean = false,
    )

    data class PlaylistSelectionSummary(
        val totalCount: Int,
        val selectedCount: Int,
        val fallbackCount: Int,
        val overrideCount: Int,
    )

    fun evaluateEntryQuality(
        session: PlaylistSessionState,
        entry: PlaylistEntry,
        choice: PlaylistQualityChoice?,
    ): EntryQualityStatus {
        val included = session.isEntryIncluded(entry.id)
        val analysis = session.analyses[entry.id]
        val overrideSel = session.perVideoOverrides[entry.id]

        if (!included) {
            return EntryQualityStatus(
                tier = EntryDisplayTier.SKIPPED,
                subtitle = "Skipped",
            )
        }
        if (analysis?.state == PlaylistVideoState.FAILED) {
            return EntryQualityStatus(
                tier = EntryDisplayTier.SKIPPED,
                subtitle = "Unavailable",
                isUnavailable = true,
            )
        }
        if (overrideSel != null && overrideSel.isValid) {
            val label = overrideSel.mix?.qualityLabel
                ?: overrideSel.video?.qualityLabel
                ?: overrideSel.audio.firstOrNull()?.qualityLabel
                ?: choice?.displayLabel
                ?: "Custom"
            val subtitle = if (choice == null || label.equals(choice.displayLabel, ignoreCase = true)) {
                label
            } else {
                "$label · Custom"
            }
            return EntryQualityStatus(
                tier = EntryDisplayTier.SELECTED,
                subtitle = subtitle,
                isCustomOverride = true,
            )
        }
        if (choice != null && analysis?.fetchResult != null) {
            val resolved = PlaylistEngine.resolveEffectiveSelection(choice, analysis.fetchResult)
            return when {
                resolved.usedLowerFallback -> EntryQualityStatus(
                    tier = EntryDisplayTier.LOWER_QUALITY,
                    subtitle = "${resolved.matchedLabel} · ${choice.displayLabel} not available",
                    resolved = resolved,
                )
                resolved.selection != null -> EntryQualityStatus(
                    tier = EntryDisplayTier.SELECTED,
                    subtitle = resolved.matchedLabel.ifBlank { choice.displayLabel },
                    resolved = resolved,
                )
                else -> EntryQualityStatus(
                    tier = EntryDisplayTier.SKIPPED,
                    subtitle = "No stream found",
                    resolved = resolved,
                    isUnavailable = true,
                )
            }
        }
        return EntryQualityStatus(
            tier = EntryDisplayTier.SELECTED,
            subtitle = choice?.displayLabel ?: "Auto",
        )
    }

    fun evaluatePlaylistSummary(
        session: PlaylistSessionState,
        choice: PlaylistQualityChoice?,
    ): PlaylistSelectionSummary {
        var selectedCount = 0
        var fallbackCount = 0
        var overrideCount = 0
        session.info.entries.forEach { entry ->
            val st = evaluateEntryQuality(session, entry, choice)
            if (st.tier != EntryDisplayTier.SKIPPED) {
                selectedCount++
                if (st.tier == EntryDisplayTier.LOWER_QUALITY) fallbackCount++
                if (st.isCustomOverride) overrideCount++
            }
        }
        return PlaylistSelectionSummary(
            totalCount = session.info.entries.size,
            selectedCount = selectedCount,
            fallbackCount = fallbackCount,
            overrideCount = overrideCount,
        )
    }

    /** Formats sorted 0-based included indices into compact 1-based ranges like "1-5,9,12-16". */
    fun formatEntryRange(entries: List<PlaylistEntry>, excludedIds: Set<String>): String {
        val includedIndices = entries.mapIndexedNotNull { idx, entry ->
            if (entry.id !in excludedIds) idx + 1 else null
        }
        if (includedIndices.isEmpty()) return ""
        if (includedIndices.size == entries.size) return ""
        val parts = mutableListOf<String>()
        var rangeStart = includedIndices[0]
        var prev = includedIndices[0]
        for (i in 1 until includedIndices.size) {
            val cur = includedIndices[i]
            if (cur == prev + 1) {
                prev = cur
            } else {
                parts += if (rangeStart == prev) "$rangeStart" else "$rangeStart-$prev"
                rangeStart = cur
                prev = cur
            }
        }
        parts += if (rangeStart == prev) "$rangeStart" else "$rangeStart-$prev"
        return parts.joinToString(",")
    }

    private fun pickContainer(selection: StreamSelection): String {
        if (selection.audio.size > 1) return "mkv"
        val streams = listOfNotNull(selection.mix, selection.video) + selection.audio
        val allMp4 = streams.all {
            val cont = it.container.lowercase()
            val vBad = it.codec.contains("vp9", true) || it.codec.contains("av1", true) || it.codec.contains("av01", true)
            cont in listOf("mp4", "m4a", "m4v") && !vBad
        }
        return if (allMp4) "mp4" else "mkv"
    }
}
