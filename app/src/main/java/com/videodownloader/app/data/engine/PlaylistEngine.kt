package com.videodownloader.app.data.engine

import android.content.Context
import android.net.Uri
import android.util.Log
import com.videodownloader.app.data.model.*
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

sealed class PlaylistCheckResult {
    data class Ready(val info: PlaylistInfo) : PlaylistCheckResult()
    object EmptyPlaylist : PlaylistCheckResult()
    object AllUnavailable : PlaylistCheckResult()
    data class Failure(val routeError: RouteResult) : PlaylistCheckResult()
}

data class PlaylistCommonQualities(
    val videoQualities: List<PlaylistQualityChoice>,
    val audioQualities: List<PlaylistQualityChoice>,
    val failedCount: Int,
    val analyzedCount: Int,
)

/**
 * 10-minute in-memory cache of resolved playlist video stream lists (§2.5, §3.5).
 */
object PlaylistStreamCache {
    private const val TTL_MS = 10L * 60L * 1000L
    private data class CachedEntry(val timestampMs: Long, val result: FetchResult)
    private val map = ConcurrentHashMap<String, CachedEntry>()

    fun get(url: String): FetchResult? {
        val entry = map[url] ?: return null
        if (System.currentTimeMillis() - entry.timestampMs > TTL_MS) {
            map.remove(url)
            return null
        }
        return entry.result
    }

    fun put(url: String, result: FetchResult) {
        map[url] = CachedEntry(System.currentTimeMillis(), result)
    }

    fun clear() {
        map.clear()
    }
}

class PlaylistSessionState(
    val id: String = UUID.randomUUID().toString(),
    var info: PlaylistInfo,
    val headers: RequestHeaders = RequestHeaders(),
    var fromShare: Boolean = false,
    var pendingUrl: String? = null,
) {
    var sheetIsAudioTab: Boolean = false
    var sheetVideoHeight: Int = 1080
    var sheetAudioKbps: Int = 128

    var isResolvingPlaylist: Boolean = info.entries.isEmpty() && !pendingUrl.isNullOrBlank()
    var checkError: RouteResult? = null
    var analysisCompleted: Boolean = false
    var isAnalyzing: Boolean = false
    var analyzedDone: Int = 0
    var currentAnalyzingTitle: String? = null
    var videoRangeText: String = ""
    val excludedEntryIds: MutableSet<String> = Collections.synchronizedSet(HashSet())

    val analyses = ConcurrentHashMap<String, PlaylistVideoAnalysis>()

    init {
        populateEntries(info)
    }

    fun setInfoAndPopulate(newInfo: PlaylistInfo) {
        info = newInfo
        isResolvingPlaylist = false
        checkError = null
        populateEntries(newInfo)
    }

    private fun populateEntries(playlistInfo: PlaylistInfo) {
        analyses.clear()
        playlistInfo.entries.forEach { entry ->
            val cached = PlaylistStreamCache.get(entry.url)
            analyses[entry.id] = if (cached != null) {
                PlaylistVideoAnalysis(entry, PlaylistVideoState.READY, cached)
            } else {
                PlaylistVideoAnalysis(entry, PlaylistVideoState.PENDING)
            }
        }
    }

    fun isEntryIncluded(entryId: String): Boolean = entryId !in excludedEntryIds

    var selectedCommonQuality: PlaylistQualityChoice? = null
    var includeChapters: Boolean = false
    var includeThumbnail: Boolean = false
    val perVideoOverrides = ConcurrentHashMap<String, StreamSelection>()

    companion object {
        fun pending(
            url: String,
            headers: RequestHeaders = RequestHeaders(),
            fromShare: Boolean = false,
        ): PlaylistSessionState {
            val host = runCatching { Uri.parse(url).host.orEmpty() }.getOrDefault("")
            val sourceName = when {
                host.contains("youtube.com") || host.contains("youtu.be") -> "YouTube"
                host.contains("soundcloud.com") -> "SoundCloud"
                host.contains("vimeo.com") -> "Vimeo"
                else -> host.removePrefix("www.").ifBlank { "Web" }
            }
            val placeholderInfo = PlaylistInfo(
                playlistId = UUID.randomUUID().toString(),
                title = "Loading playlist...",
                sourceLabel = sourceName,
                sourceUrl = url,
                entries = emptyList(),
                headers = headers,
            )
            return PlaylistSessionState(
                info = placeholderInfo,
                headers = headers,
                fromShare = fromShare,
                pendingUrl = url,
            )
        }
    }
}

class PlaylistEngine(
    private val context: Context,
    private val ytDlpEngine: YtDlpEngine,
    private val n3u8Engine: N3u8DlEngine,
) {
    companion object {
        private const val TAG = "PlaylistEngine"
        private const val MAX_ENTRIES = 500
        private const val ANALYSIS_CONCURRENCY = 3
        private const val ANALYSIS_TIMEOUT_MS = 30_000L

        /** §2.5 URL test before Router (§2.1). */
        fun isPlaylistUrl(url: String): Boolean {
            val uri = runCatching { Uri.parse(url.trim()) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase() ?: return false
            if (scheme != "http" && scheme != "https") return false
            val host = uri.host?.lowercase() ?: ""
            val path = uri.path?.lowercase() ?: ""

            // A video link inside a playlist is a single video (watch?v=ID&list=... or youtu.be/ID?list=...)
            if (host == "youtu.be") return false
            val hasVParam = !uri.getQueryParameter("v").isNullOrBlank()
            if (hasVParam) return false

            if ((host == "youtube.com" || host.endsWith(".youtube.com")) && path.startsWith("/playlist")) {
                return true
            }
            if (path.contains("/playlist/") ||
                path.contains("/playlists/") ||
                path.contains("/sets/") ||
                path.contains("/album/") ||
                path.contains("/showcase/")
            ) {
                return true
            }
            val listParam = uri.getQueryParameter("list")
            return !listParam.isNullOrBlank()
        }

        fun resolveVideoCodecFamily(rawCodec: String, container: String): String {
            val c = rawCodec.lowercase()
            return when {
                c.contains("avc") || c.contains("h264") || c.contains("h.264") -> "AVC"
                c.contains("hev") || c.contains("hvc") || c.contains("h265") || c.contains("hevc") -> "HEVC"
                c.contains("vp9") || c.contains("vp09") -> "VP9"
                c.contains("av01") || c.contains("av1") -> "AV1"
                container.equals("mp4", true) -> "AVC"
                else -> "AVC"
            }
        }

        fun resolveAudioCodecFamily(rawCodec: String, container: String): String {
            val c = rawCodec.lowercase()
            return when {
                c.contains("opus") || container.equals("opus", true) || container.equals("webm", true) -> "Opus"
                else -> "AAC"
            }
        }

        fun codecOrder(family: String?): Int = when (family) {
            "AVC" -> 0
            "HEVC" -> 1
            "VP9" -> 2
            "AV1" -> 3
            else -> 4
        }

        /** §2.5 Common qualities intersection across successfully analyzed videos. */
        fun computeCommonQualities(analyses: List<PlaylistVideoAnalysis>): PlaylistCommonQualities {
            val ready = analyses.filter { it.state == PlaylistVideoState.READY && it.fetchResult != null }
            val failedCount = analyses.count { it.state == PlaylistVideoState.FAILED }
            if (ready.isEmpty()) {
                return PlaylistCommonQualities(emptyList(), emptyList(), failedCount, 0)
            }

            // Video intersection: (heightPx, codecFamily) must appear in EVERY analyzed video
            val perVideoSet: List<Map<Pair<Int, String>, StreamFormat>> = ready.map { item ->
                val res = item.fetchResult!!
                val candidates = res.mixStreams.filter { !it.isSynthesized } + res.videoOnlyStreams
                val map = mutableMapOf<Pair<Int, String>, StreamFormat>()
                candidates.forEach { s ->
                    if (s.effectiveResolutionPx > 0) {
                        val fam = resolveVideoCodecFamily(s.codec, s.container)
                        val key = s.effectiveResolutionPx to fam
                        if (key !in map) map[key] = s
                    }
                }
                map
            }

            val commonVideoKeys = perVideoSet.first().keys.filter { key ->
                perVideoSet.drop(1).all { m -> key in m }
            }.sortedWith(
                compareByDescending<Pair<Int, String>> { it.first }
                    .thenBy { codecOrder(it.second) }
            )

            val videoChoices = commonVideoKeys.map { (height, fam) ->
                val labelHeight = when {
                    height >= 4320 -> "8K"
                    height >= 2160 -> "4K"
                    else -> "${height}p"
                }
                val containerLabel = if (fam == "AVC") "MP4 · H.264" else "MKV · $fam"
                PlaylistQualityChoice(
                    kind = PlaylistQualityKind.VIDEO,
                    heightPx = height,
                    codecFamily = fam,
                    displayLabel = "$labelHeight · $fam",
                    containerLabel = containerLabel,
                )
            }

            // Audio intersection: audio-only track in first video present within +/- 8 kbps & same family in every video
            val firstAudio = ready.first().fetchResult!!.audioOnlyStreams
                .map { s ->
                    val fam = resolveAudioCodecFamily(s.codec, s.container)
                    val kbps = getAudioBitrateKbps(s)
                    fam to kbps
                }
                .filter { it.second > 0 }
                .sortedByDescending { it.second }

            val audioChoices = mutableListOf<PlaylistQualityChoice>()
            firstAudio.forEach { (fam, kbps) ->
                val alreadyClose = audioChoices.any { it.codecFamily == fam && kotlin.math.abs(it.bitrateKbps - kbps) <= 8 }
                if (!alreadyClose) {
                    val inAll = ready.drop(1).all { item ->
                        item.fetchResult!!.audioOnlyStreams.any { s ->
                            resolveAudioCodecFamily(s.codec, s.container) == fam &&
                                kotlin.math.abs(getAudioBitrateKbps(s) - kbps) <= 8
                        }
                    }
                    if (inAll) {
                        val contLabel = if (fam == "Opus") "WebM · Opus" else "M4A · AAC"
                        audioChoices += PlaylistQualityChoice(
                            kind = PlaylistQualityKind.AUDIO,
                            bitrateKbps = kbps,
                            codecFamily = fam,
                            displayLabel = "$kbps kbps",
                            containerLabel = contLabel,
                        )
                    }
                }
            }

            return PlaylistCommonQualities(
                videoQualities = videoChoices,
                audioQualities = audioChoices.sortedByDescending { it.bitrateKbps },
                failedCount = failedCount,
                analyzedCount = ready.size,
            )
        }

        /** §2.5 Match a chosen playlist quality to a single fetched video's streams, or return null (skip). */
        fun matchQualityToStreams(
            choice: PlaylistQualityChoice,
            result: FetchResult,
            multiAudioEnabled: Boolean = false,
        ): StreamSelection? {
            return when (choice.kind) {
                PlaylistQualityKind.VIDEO -> {
                    val t = choice.heightPx
                    val targetCodec = choice.codecFamily

                    fun matchesVideo(s: StreamFormat): Boolean {
                        val hMatch = s.effectiveResolutionPx == t ||
                            s.qualityLabel.startsWith("${t}p", ignoreCase = true) ||
                            (t == 2160 && s.qualityLabel.startsWith("4K", ignoreCase = true))
                        if (!hMatch) return false
                        if (targetCodec != null) {
                            return resolveVideoCodecFamily(s.codec, s.container) == targetCodec
                        }
                        return true
                    }

                    // 1. Real combined Mix stream wins over separate pair
                    val realMixMatch = result.mixStreams
                        .filter { !it.isSynthesized && matchesVideo(it) }
                        .maxByOrNull { it.bitrateBps }
                    if (realMixMatch != null) {
                        return StreamSelection(mix = realMixMatch)
                    }

                    // 2. Best video-only ordered AVC -> HEVC -> VP9 -> AV1 -> bitrate
                    val videoMatch = result.videoOnlyStreams
                        .filter { matchesVideo(it) }
                        .minWithOrNull(
                            compareBy<StreamFormat> { codecOrder(resolveVideoCodecFamily(it.codec, it.container)) }
                                .thenByDescending { it.bitrateBps }
                        ) ?: return null

                    val bestAudio = pickPreferredDefaultAudio(result.audioOnlyStreams)

                    if (bestAudio != null) {
                        StreamSelection(video = videoMatch, audio = listOf(bestAudio))
                    } else {
                        StreamSelection(video = videoMatch)
                    }
                }
                PlaylistQualityKind.AUDIO -> {
                    val targetKbps = choice.bitrateKbps
                    val targetFam = choice.codecFamily
                    val candidates = result.audioOnlyStreams.filter { s ->
                        val kbps = getAudioBitrateKbps(s)
                        val famOk = targetFam == null || resolveAudioCodecFamily(s.codec, s.container) == targetFam
                        famOk && kbps > 0 && kotlin.math.abs(kbps - targetKbps) <= 12
                    }
                    if (candidates.isNotEmpty()) {
                        val best = candidates.minWithOrNull(
                            compareBy<StreamFormat> { kotlin.math.abs(getAudioBitrateKbps(it) - targetKbps) }
                                .thenByDescending { getAudioBitrateKbps(it) }
                        )
                        if (best != null) return StreamSelection(audio = listOf(best))
                    }
                    null
                }
            }
        }

        fun formatHeightLabel(height: Int): String = when {
            height >= 4320 -> "8K"
            height >= 2160 -> "4K"
            height > 0 -> "${height}p"
            else -> "Best"
        }

        /** Union of all available qualities across analyzed ready videos with counts ("17 of 23"). */
        fun computePlaylistQualities(analyses: List<PlaylistVideoAnalysis>): PlaylistCommonQualities {
            val ready = analyses.filter { it.state == PlaylistVideoState.READY && it.fetchResult != null }
            val failedCount = analyses.count { it.state == PlaylistVideoState.FAILED }
            if (ready.isEmpty()) {
                return PlaylistCommonQualities(emptyList(), emptyList(), failedCount, 0)
            }
            val totalReady = ready.size

            // Video union grouped by heightPx descending (with per-video count)
            val heightCounts = mutableMapOf<Int, Int>()
            ready.forEach { item ->
                val res = item.fetchResult!!
                val heightsInVideo = (res.mixStreams.filter { !it.isSynthesized } + res.videoOnlyStreams)
                    .map { it.effectiveResolutionPx }
                    .filter { it > 0 }
                    .distinct()
                heightsInVideo.forEach { h -> heightCounts[h] = (heightCounts[h] ?: 0) + 1 }
            }
            val videoChoices = heightCounts.keys.sortedDescending().map { h ->
                PlaylistQualityChoice(
                    kind = PlaylistQualityKind.VIDEO,
                    heightPx = h,
                    codecFamily = null,
                    displayLabel = formatHeightLabel(h),
                    containerLabel = "MP4 · H.264",
                    availableCount = heightCounts[h] ?: 0,
                    totalReadyCount = totalReady,
                )
            }

            // Audio union grouped by normalized bitrate buckets (+/- 12 kbps)
            val allAudioRates = ready.flatMap { item ->
                item.fetchResult!!.audioOnlyStreams.map { getAudioBitrateKbps(it) }.filter { it > 0 }
            }.sortedDescending()
            val buckets = mutableListOf<Int>()
            allAudioRates.forEach { k ->
                if (buckets.none { kotlin.math.abs(it - k) <= 12 }) {
                    buckets += k
                }
            }
            val audioChoices = buckets.sortedDescending().map { targetK ->
                val count = ready.count { item ->
                    item.fetchResult!!.audioOnlyStreams.any { s ->
                        val k = getAudioBitrateKbps(s)
                        k > 0 && kotlin.math.abs(k - targetK) <= 12
                    }
                }
                PlaylistQualityChoice(
                    kind = PlaylistQualityKind.AUDIO,
                    bitrateKbps = targetK,
                    codecFamily = null,
                    displayLabel = "$targetK kbps",
                    containerLabel = "M4A · AAC",
                    availableCount = count,
                    totalReadyCount = totalReady,
                )
            }

            return PlaylistCommonQualities(
                videoQualities = videoChoices,
                audioQualities = audioChoices,
                failedCount = failedCount,
                analyzedCount = totalReady,
            )
        }

        /**
         * Matches [choice] against [result], automatically falling back to the highest
         * strictly-lower quality when the exact requested resolution/bitrate isn't available.
         */
        fun resolveEffectiveSelection(
            choice: PlaylistQualityChoice,
            result: FetchResult,
            multiAudioEnabled: Boolean = false,
        ): ResolvedEntryQuality {
            val exact = matchQualityToStreams(choice, result, multiAudioEnabled)
            if (exact != null) {
                return ResolvedEntryQuality(
                    selection = exact,
                    matchedLabel = choice.displayLabel,
                    isExactMatch = true,
                    usedLowerFallback = false,
                    requestedLabel = choice.displayLabel,
                )
            }

            return when (choice.kind) {
                PlaylistQualityKind.VIDEO -> {
                    val heights = (result.mixStreams.filter { !it.isSynthesized } + result.videoOnlyStreams)
                        .map { it.effectiveResolutionPx }
                        .filter { it > 0 }
                        .distinct()
                    val fallbackHeight = heights.filter { it < choice.heightPx }.maxOrNull()
                        ?: heights.minOrNull()
                    if (fallbackHeight != null) {
                        val fbChoice = choice.copy(
                            heightPx = fallbackHeight,
                            codecFamily = null,
                            displayLabel = formatHeightLabel(fallbackHeight),
                        )
                        val fbSel = matchQualityToStreams(fbChoice, result, multiAudioEnabled)
                        ResolvedEntryQuality(
                            selection = fbSel,
                            matchedLabel = formatHeightLabel(fallbackHeight),
                            isExactMatch = false,
                            usedLowerFallback = fbSel != null,
                            requestedLabel = choice.displayLabel,
                        )
                    } else {
                        ResolvedEntryQuality(null, "", isExactMatch = false, usedLowerFallback = false, requestedLabel = choice.displayLabel)
                    }
                }
                PlaylistQualityKind.AUDIO -> {
                    val rates = result.audioOnlyStreams.map { getAudioBitrateKbps(it) }.filter { it > 0 }.distinct()
                    val fallbackRate = rates.filter { it < choice.bitrateKbps }.maxOrNull()
                        ?: rates.minOrNull()
                    if (fallbackRate != null) {
                        val fbChoice = choice.copy(
                            bitrateKbps = fallbackRate,
                            codecFamily = null,
                            displayLabel = "$fallbackRate kbps",
                        )
                        val fbSel = matchQualityToStreams(fbChoice, result, multiAudioEnabled)
                        ResolvedEntryQuality(
                            selection = fbSel,
                            matchedLabel = "$fallbackRate kbps",
                            isExactMatch = false,
                            usedLowerFallback = fbSel != null,
                            requestedLabel = choice.displayLabel,
                        )
                    } else {
                        val firstAudio = result.audioOnlyStreams.firstOrNull()
                        ResolvedEntryQuality(
                            selection = firstAudio?.let { StreamSelection(audio = listOf(it)) },
                            matchedLabel = firstAudio?.qualityLabel ?: "",
                            isExactMatch = false,
                            usedLowerFallback = firstAudio != null,
                            requestedLabel = choice.displayLabel,
                        )
                    }
                }
            }
        }

        /** Parses 1-based range string like "1-5,9,12-16" into 0-based indices, or null when empty/no numbers. */
        fun parseVideoRange(raw: String, totalCount: Int): Set<Int>? {
            if (raw.isBlank() || totalCount <= 0) return null
            val normalized = raw.replace('–', '-').replace('—', '-')
            val result = mutableSetOf<Int>()
            var parsedAnyToken = false
            normalized.split(',', ';', ' ').forEach { token ->
                val part = token.trim()
                if (part.isEmpty()) return@forEach
                if (part.contains('-')) {
                    val sides = part.split('-')
                    val startNum = sides.getOrNull(0)?.trim()?.toIntOrNull()
                    val endRaw = sides.getOrNull(1)?.trim()
                    val endNum = endRaw?.toIntOrNull()
                    if (startNum != null && endNum != null) {
                        parsedAnyToken = true
                        val lo = minOf(startNum, endNum).coerceIn(1, totalCount)
                        val hi = maxOf(startNum, endNum).coerceIn(1, totalCount)
                        for (i in lo..hi) result += (i - 1)
                    } else if (startNum != null && endRaw.isNullOrEmpty()) {
                        parsedAnyToken = true
                        if (startNum in 1..totalCount) result += (startNum - 1)
                    }
                } else {
                    val idx = part.toIntOrNull()
                    if (idx != null) {
                        parsedAnyToken = true
                        if (idx in 1..totalCount) result += (idx - 1)
                    }
                }
            }
            return if (parsedAnyToken) result else null
        }

        fun containsHlsOrDash(url: String): Boolean =
            url.contains(".m3u8", ignoreCase = true) || url.contains(".mpd", ignoreCase = true)

        private fun getAudioBitrateKbps(s: StreamFormat): Int =
            com.videodownloader.app.data.engine.getAudioBitrateKbps(s)
    }

    /**
     * Reads `--flat-playlist --playlist-end 501` via yt-dlp ONLY (ignoring NewPipe per playlist rule),
     * routes HLS/DASH manifest URLs through N_m3u8DL-RE -> fallback yt-dlp, then checks 1st playable entry.
     */
    suspend fun checkPlaylist(
        url: String,
        headers: RequestHeaders,
        maxRetries: Int = 2,
        onRetry: ((attempt: Int, maxRetries: Int) -> Unit)? = null,
    ): PlaylistCheckResult = withContext(Dispatchers.IO) {
        try {
            if (containsHlsOrDash(url)) {
                val manifestProbe = extractEntryStreams(url, headers, maxRetries, onRetry)
                if (manifestProbe is RouteResult.Fetched && hasAnyStreams(manifestProbe.result)) {
                    PlaylistStreamCache.put(url, manifestProbe.result)
                    val title = manifestProbe.result.pageTitle?.ifBlank { null } ?: "HLS Playlist"
                    val entry = PlaylistEntry(
                        id = "hls_0",
                        title = title,
                        url = url,
                        thumbnailUrl = manifestProbe.result.thumbnailUrl,
                        durationMs = manifestProbe.result.durationMs,
                        playlistIndex = 0,
                    )
                    return@withContext PlaylistCheckResult.Ready(
                        PlaylistInfo(
                            playlistId = UUID.randomUUID().toString(),
                            title = title,
                            sourceLabel = runCatching { Uri.parse(url).host.orEmpty() }.getOrDefault("HLS"),
                            sourceUrl = url,
                            entries = listOf(entry),
                            firstThumbnailUrl = manifestProbe.result.thumbnailUrl,
                            headers = headers,
                        )
                    )
                }
            }

            ytDlpEngine.ensureInitialized()
            val req = YoutubeDLRequest(url).apply {
                addOption("-J")
                addOption("--flat-playlist")
                addOption("--playlist-end", (MAX_ENTRIES + 1).toString())
                addOption("--no-check-certificates")
                addOption("--socket-timeout", "15")
                addOption("--no-warnings")
                headers.userAgent?.let { addOption("--user-agent", it) }
                headers.referer?.let { addOption("--referer", it) }
                headers.cookie?.let { addOption("--add-header", "Cookie:$it") }
                headers.origin?.let { addOption("--add-header", "Origin:$it") }
                headers.custom.forEach { h -> addOption("--add-header", "${h.key}:${h.value}") }
            }

            val resp = YoutubeDL.getInstance().execute(req, null, null)
            val rawOut = resp.out.orEmpty().trim()
            if (rawOut.isEmpty()) {
                return@withContext PlaylistCheckResult.Failure(RouteResult.EmptyFormatList)
            }
            val jsonLine = rawOut.lines().lastOrNull { it.trim().startsWith("{") } ?: rawOut
            val root = JSONObject(jsonLine)
            val entriesArr = root.optJSONArray("entries")
            if (entriesArr == null || entriesArr.length() == 0) {
                return@withContext PlaylistCheckResult.EmptyPlaylist
            }

            val truncated = entriesArr.length() > MAX_ENTRIES
            val limit = minOf(entriesArr.length(), MAX_ENTRIES)
            val playable = mutableListOf<PlaylistEntry>()
            var unavailableCount = 0

            for (i in 0 until limit) {
                val obj = entriesArr.optJSONObject(i) ?: continue
                val title = obj.optString("title", "").trim()
                val availability = obj.optString("availability", "public").lowercase()
                val rawUrl = obj.optString("url", "").ifBlank { obj.optString("webpage_url", "") }
                val vidId = obj.optString("id", "item_$i")

                val isUnavailableTitle = title.equals("[Private video]", ignoreCase = true) ||
                    title.equals("[Deleted video]", ignoreCase = true) ||
                    title.equals("[Unavailable video]", ignoreCase = true)
                val isUnavailableAvail = availability.isNotBlank() &&
                    availability !in setOf("public", "unlisted")

                val entryUrl = when {
                    rawUrl.startsWith("http://") || rawUrl.startsWith("https://") -> rawUrl
                    rawUrl.isNotBlank() && url.contains("youtube.com", true) -> "https://www.youtube.com/watch?v=$rawUrl"
                    vidId.isNotBlank() && url.contains("youtube.com", true) -> "https://www.youtube.com/watch?v=$vidId"
                    else -> ""
                }

                if (isUnavailableTitle || isUnavailableAvail || entryUrl.isBlank()) {
                    unavailableCount++
                } else {
                    val durSec = obj.optDouble("duration", 0.0).toLong()
                    val thumb = obj.optString("thumbnail", "").ifBlank {
                        obj.optJSONArray("thumbnails")?.let { arr ->
                            if (arr.length() > 0) arr.optJSONObject(arr.length() - 1)?.optString("url", "") else null
                        }
                    }?.ifBlank { null }

                    playable += PlaylistEntry(
                        id = vidId,
                        title = title.ifBlank { "Video ${playable.size + 1}" },
                        url = entryUrl,
                        thumbnailUrl = thumb,
                        durationMs = if (durSec > 0) durSec * 1000L else null,
                        playlistIndex = playable.size,
                    )
                }
            }

            if (playable.isEmpty()) {
                return@withContext PlaylistCheckResult.AllUnavailable
            }

            // Check 1st playable video resolves >= 1 stream (ignore NewPipe; if HLS -> N_m3u8DL-RE -> yt-dlp)
            val firstEntry = playable.first()
            val firstFetch = extractEntryStreams(firstEntry.url, headers, maxRetries, onRetry)
            if (firstFetch !is RouteResult.Fetched || !hasAnyStreams(firstFetch.result)) {
                val mappedError = if (firstFetch is RouteResult.Fetched) RouteResult.EmptyFormatList else firstFetch
                return@withContext PlaylistCheckResult.Failure(mappedError)
            }

            PlaylistStreamCache.put(firstEntry.url, firstFetch.result)

            val host = runCatching { Uri.parse(url).host.orEmpty() }.getOrDefault("")
            val sourceName = when {
                host.contains("youtube.com") || host.contains("youtu.be") -> "YouTube"
                host.contains("soundcloud.com") -> "SoundCloud"
                host.contains("vimeo.com") -> "Vimeo"
                else -> host.removePrefix("www.").ifBlank { "Web" }
            }
            val playlistTitle = root.optString("title", "").ifBlank { "Playlist" }
            val playlistId = root.optString("id", "").ifBlank { UUID.randomUUID().toString() }
            val firstThumb = playable.firstNotNullOfOrNull { it.thumbnailUrl } ?: firstFetch.result.thumbnailUrl

            PlaylistCheckResult.Ready(
                PlaylistInfo(
                    playlistId = playlistId,
                    title = playlistTitle,
                    sourceLabel = sourceName,
                    sourceUrl = url,
                    entries = playable,
                    unavailableCount = unavailableCount,
                    truncatedAt500 = truncated,
                    firstThumbnailUrl = firstThumb,
                    headers = headers,
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Playlist check failed: ${e.message}", e)
            PlaylistCheckResult.Failure(DownloadRouter.classifyErrorMessage(e.message ?: e.toString()))
        }
    }

    /**
     * Playlist entry stream extraction: ignores NewPipe; if entry contains an HLS/DASH manifest
     * URL (.m3u8 / .mpd), tries N_m3u8DL-RE first and falls back to yt-dlp if it fails.
     */
    suspend fun extractEntryStreams(
        videoUrl: String,
        headers: RequestHeaders,
        maxRetries: Int = 1,
        onRetry: ((Int, Int) -> Unit)? = null,
    ): RouteResult {
        if (containsHlsOrDash(videoUrl)) {
            val n3Res = try {
                withTimeout(ANALYSIS_TIMEOUT_MS) {
                    n3u8Engine.probeManifest(videoUrl, headers)
                }
            } catch (e: Exception) {
                DownloadRouter.classifyErrorMessage(e.message ?: "N_m3u8DL-RE probe failed")
            }
            if (n3Res is RouteResult.Fetched && hasAnyStreams(n3Res.result)) {
                val raw = n3Res.result.reportedStreamCount
                val synth = synthesizeMixStreams(
                    n3Res.result.videoOnlyStreams,
                    n3Res.result.audioOnlyStreams,
                    n3Res.result.mixStreams,
                )
                return RouteResult.Fetched(n3Res.result.copy(mixStreams = synth, rawStreamCount = raw))
            }
            if (n3Res is RouteResult.PermanentError || n3Res is RouteResult.NoInternet) {
                return n3Res
            }
            Log.w(TAG, "HLS/DASH playlist entry N_m3u8DL-RE failed -> falling back to yt-dlp for $videoUrl")
        }
        return extractSingleVideoYtDlpWithRetry(videoUrl, headers, maxRetries, onRetry)
    }

    suspend fun extractSingleVideoYtDlpWithRetry(
        videoUrl: String,
        headers: RequestHeaders,
        maxRetries: Int,
        onRetry: ((Int, Int) -> Unit)? = null,
    ): RouteResult {
        var lastResult: RouteResult = RouteResult.ExtractorError("yt-dlp failed")
        val attempts = maxRetries.coerceAtLeast(0) + 1
        for (attempt in 1..attempts) {
            lastResult = try {
                withTimeout(ANALYSIS_TIMEOUT_MS) {
                    ytDlpEngine.extract(videoUrl, headers)
                }
            } catch (e: Exception) {
                DownloadRouter.classifyErrorMessage(e.message ?: "Timed out")
            }
            if (lastResult is RouteResult.Fetched && hasAnyStreams(lastResult.result)) {
                val raw = lastResult.result.reportedStreamCount
                val synth = synthesizeMixStreams(
                    lastResult.result.videoOnlyStreams,
                    lastResult.result.audioOnlyStreams,
                    lastResult.result.mixStreams,
                )
                return RouteResult.Fetched(lastResult.result.copy(mixStreams = synth, rawStreamCount = raw))
            }
            if (lastResult is RouteResult.PermanentError || lastResult is RouteResult.NoInternet || lastResult is RouteResult.EmptyFormatList) {
                return lastResult
            }
            if (attempt < attempts) {
                onRetry?.invoke(attempt, maxRetries)
                delay(if (attempt == 1) 2000L else 5000L)
            }
        }
        return lastResult
    }

    /** §2.5 Analyzes every playable video with concurrency=3, 30s timeout, 1 retry, 10-min cache. */
    suspend fun analyzePlaylist(
        session: PlaylistSessionState,
        onProgress: (done: Int, total: Int, currentTitle: String?) -> Unit,
    ) = coroutineScope {
        val semaphore = Semaphore(ANALYSIS_CONCURRENCY)
        val entries = session.info.entries
        val total = entries.size
        val doneCounter = AtomicInteger(0)

        // Pre-count cached items
        entries.forEach { entry ->
            val cached = PlaylistStreamCache.get(entry.url)
            if (cached != null) {
                session.analyses[entry.id] = PlaylistVideoAnalysis(entry, PlaylistVideoState.READY, cached)
                doneCounter.incrementAndGet()
            } else if (session.analyses[entry.id]?.state == PlaylistVideoState.READY &&
                session.analyses[entry.id]?.fetchResult != null
            ) {
                doneCounter.incrementAndGet()
            }
        }
        onProgress(doneCounter.get(), total, entries.firstOrNull { session.analyses[it.id]?.state != PlaylistVideoState.READY }?.title)

        val jobs = entries.filter { entry ->
            session.analyses[entry.id]?.state != PlaylistVideoState.READY
        }.map { entry ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    if (!isActive) return@withPermit
                    onProgress(doneCounter.get(), total, entry.title)
                    val res = extractEntryStreams(entry.url, session.headers, maxRetries = 1)
                    if (res is RouteResult.Fetched && hasAnyStreams(res.result)) {
                        val namedResult = res.result.copy(
                            pageTitle = res.result.pageTitle?.ifBlank { null } ?: entry.title,
                            thumbnailUrl = res.result.thumbnailUrl ?: entry.thumbnailUrl ?: session.info.firstThumbnailUrl,
                        )
                        PlaylistStreamCache.put(entry.url, namedResult)
                        session.analyses[entry.id] = PlaylistVideoAnalysis(entry, PlaylistVideoState.READY, namedResult)
                    } else {
                        val errStr = when (res) {
                            is RouteResult.PermanentError -> res.rawMessage
                            is RouteResult.ExtractorError -> res.rawMessage
                            else -> "Couldn't read"
                        }
                        session.analyses[entry.id] = PlaylistVideoAnalysis(entry, PlaylistVideoState.FAILED, error = errStr)
                    }
                    onProgress(doneCounter.incrementAndGet(), total, entry.title)
                }
            }
        }
        jobs.awaitAll()
    }

    private fun hasAnyStreams(res: FetchResult): Boolean =
        res.mixStreams.isNotEmpty() || res.videoOnlyStreams.isNotEmpty() || res.audioOnlyStreams.isNotEmpty()
}
