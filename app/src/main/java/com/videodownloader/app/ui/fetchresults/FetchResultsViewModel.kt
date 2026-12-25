package com.videodownloader.app.ui.fetchresults

import androidx.lifecycle.ViewModel
import com.videodownloader.app.data.model.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

data class FetchResultsUiState(
    val result: FetchResult? = null,
    val selection: StreamSelection = StreamSelection(),
    val multiAudioEnabled: Boolean = false,
    val startWithAudioExpanded: Boolean = false,
    val startWithVideoExpanded: Boolean = false,
    val playlistSessionId: String? = null,
    val playlistEntryId: String? = null,
    val replaceDownloadId: String? = null,
    val playlistTitle: String? = null,
    val playlistVideoIndex: Int = 0,
    val playlistTotalCount: Int = 0,
    val playlistFallbackNotice: String? = null,
)

class FetchResultsViewModel : ViewModel() {

    private val _uiState = MutableStateFlow(FetchResultsUiState())
    val uiState: StateFlow<FetchResultsUiState> = _uiState.asStateFlow()

    fun load(handoff: FetchHandoff, multiAudioEnabled: Boolean) {
        val res = handoff.result
        val fromAudio = handoff.initialTab == "AUDIO"
        val preId = handoff.preselectedStreamId
        val preAudioIds = handoff.preselectedAudioIds
        val matchedPreAudios = if (preAudioIds.isNotEmpty()) {
            val picked = preAudioIds.mapNotNull { id -> res.audioOnlyStreams.firstOrNull { it.id == id } }
            if (multiAudioEnabled) picked else picked.take(1)
        } else {
            emptyList()
        }

        val matchedVideoOnly = if (!fromAudio && !preId.isNullOrBlank()) {
            res.videoOnlyStreams.firstOrNull { it.id == preId }
        } else {
            null
        }
        val defaultAudioId = pickPreferredDefaultAudio(res.audioOnlyStreams)?.id
        val userChoseNonDefaultAudio = matchedPreAudios.size > 1 ||
            (matchedPreAudios.size == 1 && defaultAudioId != null && matchedPreAudios.first().id != defaultAudioId)
        val matchedMix = if (!fromAudio && matchedVideoOnly == null) {
            res.mixStreams.firstOrNull { it.id == preId } ?: res.mixStreams.firstOrNull()
        } else {
            null
        }

        val preferredAudio = matchedPreAudios.firstOrNull() ?: pickPreferredDefaultAudio(res.audioOnlyStreams)

        val initialSelection = when {
            fromAudio -> {
                val chosenAudios = if (matchedPreAudios.isNotEmpty()) {
                    matchedPreAudios
                } else {
                    listOfNotNull(res.audioOnlyStreams.firstOrNull { it.id == preId } ?: preferredAudio)
                }
                StreamSelection(
                    mix = null,
                    audio = chosenAudios,
                )
            }
            matchedVideoOnly != null -> {
                StreamSelection(
                    mix = null,
                    video = matchedVideoOnly,
                    audio = if (matchedPreAudios.isNotEmpty()) matchedPreAudios else listOfNotNull(preferredAudio),
                )
            }
            matchedMix != null && userChoseNonDefaultAudio -> {
                val voMatch = if (matchedMix.isSynthesized) {
                    val vId = matchedMix.id.removePrefix("synth_").substringBefore(":::")
                    res.videoOnlyStreams.firstOrNull { it.id == vId }
                } else {
                    res.videoOnlyStreams
                        .filter { it.effectiveResolutionPx == matchedMix.effectiveResolutionPx && it.effectiveResolutionPx > 0 }
                        .maxByOrNull { it.bitrateBps }
                }
                StreamSelection(
                    mix = null,
                    video = voMatch ?: matchedMix,
                    audio = matchedPreAudios,
                )
            }
            matchedMix != null -> {
                StreamSelection(mix = matchedMix)
            }
            res.videoOnlyStreams.isNotEmpty() -> {
                StreamSelection(
                    mix = null,
                    video = res.videoOnlyStreams.first(),
                    audio = if (matchedPreAudios.isNotEmpty()) matchedPreAudios else listOfNotNull(preferredAudio),
                )
            }
            else -> StreamSelection()
        }

        _uiState.value = FetchResultsUiState(
            result = res,
            selection = initialSelection,
            multiAudioEnabled = multiAudioEnabled,
            startWithAudioExpanded = fromAudio,
            startWithVideoExpanded = matchedVideoOnly != null || (matchedMix == null && res.videoOnlyStreams.isNotEmpty()),
            playlistSessionId = handoff.playlistSessionId,
            playlistEntryId = handoff.playlistEntryId,
            replaceDownloadId = handoff.replaceDownloadId,
            playlistTitle = handoff.playlistTitle,
            playlistVideoIndex = handoff.playlistVideoIndex,
            playlistTotalCount = handoff.playlistTotalCount,
            playlistFallbackNotice = handoff.playlistFallbackNotice,
        )
    }

    /** §4.3 / Design §6 selection rule: Mix clears Video+Audio; deselecting both Video+Audio restores best Mix. */
    fun onSelectMix(stream: StreamFormat) {
        _uiState.update { it.copy(selection = it.selection.copy(mix = stream, video = null, audio = emptyList())) }
    }

    fun onSelectVideo(stream: StreamFormat?) {
        _uiState.update { state ->
            val currentAudio = state.selection.audio
            if (stream == null && currentAudio.isEmpty()) {
                val defaultMix = state.result?.mixStreams?.firstOrNull()
                state.copy(selection = state.selection.copy(mix = defaultMix, video = null, audio = emptyList()))
            } else {
                val nextAudio = if (stream != null && state.selection.mix != null && currentAudio.isEmpty()) {
                    listOfNotNull(pickPreferredDefaultAudio(state.result?.audioOnlyStreams.orEmpty()))
                } else {
                    currentAudio
                }
                state.copy(selection = state.selection.copy(mix = null, video = stream, audio = nextAudio))
            }
        }
    }

    fun onToggleAudio(stream: StreamFormat) {
        _uiState.update { state ->
            val current = state.selection.audio
            val newAudio = if (state.multiAudioEnabled) {
                if (current.contains(stream)) current - stream else current + stream
            } else {
                if (current.contains(stream)) emptyList() else listOf(stream)
            }
            if (state.selection.video == null && newAudio.isEmpty()) {
                val defaultMix = state.result?.mixStreams?.firstOrNull()
                state.copy(selection = state.selection.copy(mix = defaultMix, video = null, audio = emptyList()))
            } else {
                state.copy(selection = state.selection.copy(mix = null, audio = newAudio))
            }
        }
    }

    fun onToggleSubtitle(track: SubtitleTrack) {
        _uiState.update { state ->
            val current = state.selection.subtitles
            val newSubs = if (current.contains(track)) current - track else current + track
            state.copy(selection = state.selection.copy(subtitles = newSubs))
        }
    }

    fun onToggleChapters(checked: Boolean) =
        _uiState.update { it.copy(selection = it.selection.copy(includeChapters = checked)) }

    fun onToggleThumbnail(checked: Boolean) =
        _uiState.update { it.copy(selection = it.selection.copy(includeThumbnail = checked)) }

    fun onSelectSponsorBlockChoice(choice: com.videodownloader.app.data.model.SponsorBlockFetchChoice) =
        _uiState.update { it.copy(selection = it.selection.copy(sponsorBlockChoice = choice)) }

    fun buildDownloadItem(): DownloadItem? {
        val state = _uiState.value
        val result = state.result ?: return null
        if (!state.selection.isValid) return null
        return DownloadItem(
            id = state.replaceDownloadId ?: UUID.randomUUID().toString(),
            title = result.pageTitle ?: result.sourceUrl,
            thumbnailUrl = result.thumbnailUrl,
            sourceUrl = result.sourceUrl,
            selection = state.selection,
            headers = result.headers,
            status = DownloadStatus.QUEUED,
            outputContainer = pickContainer(state.selection),
            durationMs = result.durationMs,
            playlistTitle = state.playlistTitle,
            isSkipped = false,
            skipReason = null,
        )
    }

    fun pickContainer(selection: StreamSelection): String {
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

private fun <T> MutableStateFlow<T>.update(block: (T) -> T) { value = block(value) }
