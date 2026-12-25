package com.videodownloader.app.data.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import com.videodownloader.app.data.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.schabi.newpipe.extractor.NewPipe
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.math.roundToInt
import kotlin.random.Random

sealed class RouteResult {
    data class Fetched(val result: FetchResult) : RouteResult()
    data class PlaylistDetected(val url: String, val headers: RequestHeaders) : RouteResult()
    object UnrecognizedLink : RouteResult()       // §7 "Couldn't recognize this link"
    object EmptyFormatList : RouteResult()        // §7 "No downloadable streams found"
    object NoInternet : RouteResult()             // §7 "No internet connection"
    data class ExpiredLink(val rawMessage: String) : RouteResult() // HTTP 403/410 (§4.5, §4.9)
    data class PermanentError(
        val rawMessage: String,
        val isSignInOrAgeGate: Boolean = false,
    ) : RouteResult()                             // §7 "Can't download this video"
    data class ExtractorError(val rawMessage: String) : RouteResult() // §7 "Couldn't read this video"
}

private val DIRECT_MEDIA_EXTENSIONS = listOf(".mp4", ".m4v", ".webm", ".mkv", ".mov", ".flv", ".3gp", ".mp3", ".m4a", ".aac", ".ogg", ".opus", ".wav", ".flac")

/** Extracts numeric bitrate in kbps from quality label or bitrateBps. */
fun getAudioBitrateKbps(stream: StreamFormat): Int {
    if (stream.bitrateBps > 0) return (stream.bitrateBps / 1000L).toInt()
    val qMatch = Regex("(\\d+)").find(stream.qualityLabel)?.groupValues?.get(1)?.toIntOrNull()
    return qMatch ?: 0
}

/**
 * Synthesizes video+audio pairings for each distinct video resolution (§4.3 "virtual mix" rule):
 * - Synthesized ONLY for resolutions where no real Mix stream exists.
 * - Uses best audio-only stream: highest bitrate; with multiAudio off, default-language track.
 * - One pair per resolution: prefer H.264/MP4 if available, else highest bitrate.
 * - Sorted by effective resolution descending.
 */
fun synthesizeMixStreams(
    videoOnlyStreams: List<StreamFormat>,
    audioOnlyStreams: List<StreamFormat>,
    existingMix: List<StreamFormat> = emptyList(),
    multiAudioEnabled: Boolean = false,
): List<StreamFormat> {
    val realMix = existingMix.filter { !it.isSynthesized }
    val existingRealResolutions = realMix
        .map {
            it.effectiveResolutionPx.takeIf { r -> r > 0 }
                ?: Regex("(\\d{3,4})p").find(it.qualityLabel)?.groupValues?.get(1)?.toIntOrNull()
                ?: 0
        }
        .filter { it > 0 }
        .toSet()

    val bestAudio = pickPreferredDefaultAudio(audioOnlyStreams)

    if (bestAudio == null) {
        return realMix.sortedByDescending { it.effectiveResolutionPx }
    }

    val synthesized = videoOnlyStreams
        .filter { it.effectiveResolutionPx > 0 }
        .groupBy { it.effectiveResolutionPx }
        .filterKeys { it !in existingRealResolutions }
        .mapNotNull { (_, streams) ->
            // §4.3: Prefer one that fits MP4 (H.264) when there is one, otherwise highest bitrate
            val mp4H264 = streams.filter {
                it.container.equals("mp4", ignoreCase = true) &&
                    (it.codec.contains("avc", ignoreCase = true) ||
                        it.codec.contains("h264", ignoreCase = true) ||
                        it.codec.contains("h.264", ignoreCase = true))
            }
            val videoStream = (mp4H264.ifEmpty { streams }).maxWithOrNull(
                compareBy<StreamFormat> { it.bitrateBps }
                    .thenBy { it.estimatedSizeBytes ?: 0L }
            ) ?: return@mapNotNull null

            val directUrl = if (videoStream.directUrl.isNotEmpty() && bestAudio.directUrl.isNotEmpty()) {
                "${videoStream.directUrl}:::${bestAudio.directUrl}:::${videoStream.container}:::${bestAudio.container}"
            } else {
                videoStream.directUrl.ifEmpty { bestAudio.directUrl }
            }

            val cleanQuality = videoStream.qualityLabel.replace(Regex("(?i)\\s*\\(auto-merged\\)"), "").trim()
            val combinedSize = if (videoStream.estimatedSizeBytes != null && bestAudio.estimatedSizeBytes != null) {
                videoStream.estimatedSizeBytes + bestAudio.estimatedSizeBytes
            } else {
                videoStream.estimatedSizeBytes ?: bestAudio.estimatedSizeBytes
            }

            val videoFitsMp4 = videoStream.container.equals("mp4", ignoreCase = true) &&
                !videoStream.codec.contains("av01", ignoreCase = true) &&
                !videoStream.codec.contains("vp9", ignoreCase = true)
            val audioFitsMp4 = bestAudio.container.lowercase() in listOf("m4a", "aac", "mp4")
            val container = if (videoFitsMp4 && audioFitsMp4) "mp4" else "mkv"

            val vCodec = formatFriendlyCodec(videoStream.codec.substringBefore('/').trim(), videoStream.container)
            val aCodec = formatFriendlyCodec(bestAudio.codec.substringAfter('/').trim(), bestAudio.container)

            StreamFormat(
                id = "synth_${videoStream.id}:::${bestAudio.id}",
                kind = StreamKind.MIX,
                qualityLabel = "$cleanQuality (auto-merged)",
                codec = "$vCodec · $aCodec",
                container = container,
                estimatedSizeBytes = combinedSize,
                isSynthesized = true,
                effectiveResolutionPx = videoStream.effectiveResolutionPx,
                bitrateBps = videoStream.bitrateBps + bestAudio.bitrateBps,
                directUrl = directUrl,
                isAdaptiveManifest = videoStream.isAdaptiveManifest,
            )
        }

    return (realMix + synthesized)
        .sortedByDescending { it.effectiveResolutionPx }
}

private fun formatFriendlyCodec(raw: String, container: String): String {
    val low = raw.lowercase()
    return when {
        low.contains("avc") || low.contains("h264") || low.contains("h.264") -> "H.264"
        low.contains("hev") || low.contains("hvc") || low.contains("h265") -> "H.265"
        low.contains("vp9") || low.contains("vp09") -> "VP9"
        low.contains("av01") || low.contains("av1") -> "AV1"
        low.contains("mp4a") || low.contains("aac") -> "AAC"
        low.contains("opus") -> "OPUS"
        low.contains("vorbis") -> "Vorbis"
        raw == "-" || raw.isBlank() -> if (container == "mp4") "H.264" else container.uppercase()
        else -> raw
    }
}

/**
 * Implements the unified §2.1 Download Router shared by Home Fetch, Share Quick Download,
 * Browser Videos-found / Fetch this page, and Detected cards.
 */
class DownloadRouter(
    private val context: Context,
    private val ytDlpEngine: YtDlpEngine,
    private val n3u8Engine: N3u8DlEngine,
    private val ffmpegRemuxer: FfmpegRemuxer,
    private val newPipeEngine: NewPipeEngine,
) {
    private val sponsorBlockProcessor by lazy { SponsorBlockProcessor(ffmpegRemuxer) }

    companion object {
        private const val TAG = "DownloadRouter"
        private const val N3U8_PARSE_TIMEOUT_MS = 35_000L
        private const val NEWPIPE_PARSE_TIMEOUT_MS = 40_000L
        private const val YTDLP_PARSE_TIMEOUT_MS = 60_000L

        fun expandStreamsForSelection(selection: StreamSelection): List<StreamFormat> {
            val list = mutableListOf<StreamFormat>()
            if (selection.mix?.isSynthesized == true) {
                val mix = selection.mix
                val idStr = mix.id.removePrefix("synth_")
                val parts = if (idStr.contains(":::")) idStr.split(":::") else if (idStr.contains("+")) idStr.split("+") else idStr.split("_")
                val videoId = parts.getOrNull(0) ?: ""
                val audioId = parts.getOrNull(1) ?: ""

                val urlParts = if (mix.directUrl.contains(":::")) mix.directUrl.split(":::") else emptyList()
                val videoUrl = urlParts.getOrNull(0) ?: ""
                val audioUrl = urlParts.getOrNull(1) ?: ""
                val videoContainer = urlParts.getOrNull(2) ?: if (mix.container == "mp4") "mp4" else "webm"
                val audioContainer = urlParts.getOrNull(3) ?: if (mix.container == "mp4") "m4a" else "webm"
                val vCodec = mix.codec.substringBefore('/').trim().ifBlank { "H.264" }
                val aCodec = mix.codec.substringAfter('/', "").trim().ifBlank { if (audioContainer == "webm") "Opus" else "AAC" }

                if (videoId.isNotEmpty()) {
                    list.add(
                        mix.copy(
                            id = videoId,
                            directUrl = videoUrl,
                            codec = vCodec,
                            container = videoContainer,
                            estimatedSizeBytes = mix.estimatedSizeBytes?.let { (it * 0.85).toLong() },
                            isSynthesized = false,
                            kind = StreamKind.VIDEO_ONLY,
                        )
                    )
                }
                if (audioId.isNotEmpty()) {
                    list.add(
                        mix.copy(
                            id = audioId,
                            directUrl = audioUrl,
                            qualityLabel = if (mix.bitrateBps in 1L..512_000L) "${mix.bitrateBps / 1000L} kbps" else "Audio",
                            codec = aCodec,
                            container = audioContainer,
                            estimatedSizeBytes = mix.estimatedSizeBytes?.let { (it * 0.15).toLong().coerceAtLeast(1L) },
                            isSynthesized = false,
                            kind = StreamKind.AUDIO_ONLY,
                        )
                    )
                }
            } else {
                selection.mix?.let { list.add(it) }
            }
            selection.video?.let { list.add(it) }
            list.addAll(selection.audio)
            return list
        }

        private fun formatStreamBarLabel(stream: StreamFormat, isAudioSlot: Boolean): String {
            val prefix = if (isAudioSlot) "Audio" else "Video"
            val qClean = stream.qualityLabel.replace(Regex("(?i)\\s*\\(auto-merged\\)"), "").trim()
            val cont = stream.container.uppercase()
            val codecShort = stream.codec.substringBefore('/').substringBefore(' ').trim()
            val parts = buildList {
                if (qClean.isNotBlank() && !qClean.equals(prefix, ignoreCase = true) && (!isAudioSlot || !qClean.endsWith("p"))) {
                    add(qClean)
                }
                if (cont.isNotBlank()) add(cont)
                if (codecShort.isNotBlank() && !codecShort.equals(cont, ignoreCase = true)) add(codecShort)
            }
            return if (parts.isEmpty()) prefix else "$prefix · ${parts.joinToString(" · ")}"
        }

        fun buildInitialStreamProgress(selection: StreamSelection): List<StreamProgressInfo> {
            val streams = expandStreamsForSelection(selection)
            if (streams.size < 2) return emptyList()
            val vid = streams.firstOrNull { it.kind != StreamKind.AUDIO_ONLY }
            val auds = streams.filter { it.kind == StreamKind.AUDIO_ONLY }
            return if (vid != null && auds.isNotEmpty()) {
                val vidBar = StreamProgressInfo(
                    label = formatStreamBarLabel(vid, isAudioSlot = false),
                    totalBytes = vid.estimatedSizeBytes,
                )
                val audLabel = if (auds.size > 1) "Audio · ${auds.size} tracks" else formatStreamBarLabel(auds.first(), isAudioSlot = true)
                val audTotal = auds.mapNotNull { it.estimatedSizeBytes }.sum().takeIf { it > 0L }
                val audBar = StreamProgressInfo(
                    label = audLabel,
                    totalBytes = audTotal,
                )
                listOf(vidBar, audBar)
            } else {
                streams.take(2).map { st ->
                    StreamProgressInfo(
                        label = formatStreamBarLabel(st, isAudioSlot = st.kind == StreamKind.AUDIO_ONLY),
                        totalBytes = st.estimatedSizeBytes,
                    )
                }
            }
        }

        fun isTransientFailure(rawMessage: String): Boolean {
            val m = rawMessage.lowercase()
            return m.contains("timeout") ||
                m.contains("timed out") ||
                m.contains("unable to resolve host") ||
                m.contains("dns") ||
                m.contains("connection reset") ||
                m.contains("econnreset") ||
                m.contains("http 429") ||
                m.contains("429") ||
                m.contains("http error 5") ||
                m.contains("http 5") ||
                m.contains("502") ||
                m.contains("503") ||
                m.contains("504") ||
                m.contains("unable to download webpage") ||
                m.contains("incompleteread") ||
                m.contains("incomplete read") ||
                m.contains("record layer failure") ||
                m.contains("sslerror")
        }

        fun classifyErrorMessage(rawMessage: String): RouteResult {
            val m = rawMessage.lowercase()
            if (m.contains("http 403") || m.contains("403 forbidden") || m.contains("http 410") || m.contains("410 gone")) {
                return RouteResult.ExpiredLink(rawMessage)
            }
            if (m.contains("unsupported url")) {
                return RouteResult.UnrecognizedLink
            }
            val isSignInOrAge = Regex("\\b(sign[- ]?in|login|cookies?|logged[- ]?in|anonymously)\\b").containsMatchIn(m) ||
                Regex("\\bage[- ]?(restricted|gated|verif(y|ication)|check)\\b").containsMatchIn(m) ||
                Regex("\\b(confirm|verify) your age\\b").containsMatchIn(m) ||
                m.contains("confirm you're not a bot") ||
                m.contains("members-only") ||
                m.contains("members of the channel") ||
                m.contains("channel's members") ||
                m.contains("join this channel") ||
                m.contains("youtube music premium")
            val isPermanent = isSignInOrAge ||
                m.contains("private video") ||
                m.contains("paid video") ||
                m.contains("requires payment") ||
                Regex("\\bgeo[- ]?(blocked|restricted)\\b").containsMatchIn(m) ||
                m.contains("not available in your country") ||
                Regex("\\b(removed|unavailable|drm|widevine|copyright)\\b").containsMatchIn(m)
            if (isPermanent) {
                return RouteResult.PermanentError(rawMessage, isSignInOrAgeGate = isSignInOrAge)
            }
            if (m.contains("no video formats found") || m.contains("no downloadable streams")) {
                return RouteResult.EmptyFormatList
            }
            return RouteResult.ExtractorError(rawMessage)
        }

        private val LOOSE_HTTP_URL_REGEX = Regex(
            """^https?://([^/?#]+)([^?#]*)(?:\?([^#]*))?""",
            RegexOption.IGNORE_CASE,
        )

        fun isYouTubeVideoUrl(url: String): Boolean {
            val trimmed = url.trim()
            val parsedUri = runCatching { java.net.URI(trimmed) }.getOrNull()
            val match = LOOSE_HTTP_URL_REGEX.find(trimmed)
            val host = (parsedUri?.host ?: match?.groupValues?.getOrNull(1)?.substringBefore(':'))
                ?.lowercase() ?: return false
            val isYt = host == "youtube.com" || host.endsWith(".youtube.com") || host == "youtu.be"
            if (!isYt) return false
            val path = parsedUri?.path ?: match?.groupValues?.getOrNull(2).orEmpty()
            if (path.startsWith("/playlist", ignoreCase = true)) return false
            val rawQuery = parsedUri?.rawQuery ?: match?.groupValues?.getOrNull(3).orEmpty()
            val hasVParam = rawQuery
                .split('&')
                .any { part ->
                    val eq = part.indexOf('=')
                    eq > 0 && part.substring(0, eq) == "v" && part.substring(eq + 1).isNotBlank()
                }
            return (host == "youtu.be" && path.trim('/').isNotEmpty()) ||
                hasVParam ||
                path.startsWith("/shorts/", ignoreCase = true) ||
                path.startsWith("/live/", ignoreCase = true) ||
                path.startsWith("/embed/", ignoreCase = true)
        }
    }

    /** §2.1 exact rule: Case-insensitive substring test for `.m3u8` or `.mpd` on full URL string. */
    fun containsManifest(url: String): Boolean {
        return url.contains(".m3u8", ignoreCase = true) || url.contains(".mpd", ignoreCase = true)
    }

    fun isDirectMedia(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return DIRECT_MEDIA_EXTENSIONS.any { path.endsWith(it) }
    }

    /** §2.1 exact rule: `NewPipe.getServiceByUrl(url)` returns a service; exception means not supported. */
    fun isNewPipeSupported(url: String): Boolean {
        return try {
            NewPipeEngine.ensureInitialized()
            NewPipe.getServiceByUrl(url) != null
        } catch (_: Exception) {
            false
        }
    }

    fun isNetworkAvailable(): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }.getOrDefault(true)
    }

    suspend fun fetch(
        url: String,
        headers: RequestHeaders,
        forceDirect: Boolean = false,
        maxRetries: Int = 2,
        multiAudioEnabled: Boolean = false,
        skipPlaylistUrlCheck: Boolean = false,
        sponsorBlockEnabled: Boolean = false,
        onRetry: ((attempt: Int, maxRetries: Int) -> Unit)? = null,
    ): RouteResult {
        if (!isNetworkAvailable()) {
            return RouteResult.NoInternet
        }

        if (forceDirect) {
            return synthesizeDirectMediaResult(url, headers)
        }

        // 0. Playlist URL test before router (§2.5) — ignore manifest (.m3u8/.mpd) URLs
        if (!skipPlaylistUrlCheck && !containsManifest(url) && PlaylistEngine.isPlaylistUrl(url)) {
            return RouteResult.PlaylistDetected(url, headers)
        }

        // 1. Contains .m3u8 or .mpd -> N_m3u8DL-RE -> fallback yt-dlp (1 attempt, no retry)
        if (containsManifest(url)) {
            return parseManifest(url, headers, multiAudioEnabled)
        }

        // 1b. Direct media URL (.mp4, .m4a, .webm, etc.) -> probe HTTP headers/Range directly first
        if (isDirectMedia(url)) {
            probeDirectMediaFallback(url, headers)?.let { return it }
        }

        // 2. Domain supported by NewPipe (unless Cookie/Auth OR SponsorBlock on YouTube -> skip NewPipe)
        val skipNewPipeForSb = sponsorBlockEnabled && isYouTubeVideoUrl(url)
        if (!headers.hasAuthOrCookie() && !skipNewPipeForSb && isNewPipeSupported(url)) {
            return parseNewPipeSupported(url, headers, multiAudioEnabled)
        }

        // 3. Other domains (or NewPipe domain with Cookie/Auth/SponsorBlock) -> yt-dlp with Retry with Backoff
        return parseWithYtDlpRetry(url, headers, maxRetries, multiAudioEnabled, onRetry)
    }

    private suspend fun parseManifest(
        url: String,
        headers: RequestHeaders,
        multiAudioEnabled: Boolean,
    ): RouteResult {
        Log.i(TAG, "Manifest (.m3u8/.mpd) -> N_m3u8DL-RE")
        val n3u8Result = try {
            withTimeout(N3U8_PARSE_TIMEOUT_MS) {
                n3u8Engine.probeManifest(url, headers)
            }
        } catch (e: Exception) {
            classifyException(e)
        }

        if (n3u8Result is RouteResult.Fetched && n3u8Result.hasStreams()) {
            val rawCount = n3u8Result.result.reportedStreamCount
            val synth = synthesizeMixStreams(
                n3u8Result.result.videoOnlyStreams,
                n3u8Result.result.audioOnlyStreams,
                n3u8Result.result.mixStreams,
                multiAudioEnabled = multiAudioEnabled,
            )
            return RouteResult.Fetched(n3u8Result.result.copy(mixStreams = synth, rawStreamCount = rawCount))
        }

        // Fallback to yt-dlp, one attempt, no retry (§2.1)
        Log.w(TAG, "N_m3u8DL-RE failed/empty -> fallback to yt-dlp (1 attempt)")
        val ytResult = try {
            withTimeout(YTDLP_PARSE_TIMEOUT_MS) {
                ytDlpEngine.extract(url, headers)
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            classifyThrowable(e)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            classifyThrowable(e)
        }

        if (ytResult is RouteResult.Fetched && ytResult.hasStreams()) {
            val rawCount = ytResult.result.reportedStreamCount
            val synth = synthesizeMixStreams(
                ytResult.result.videoOnlyStreams,
                ytResult.result.audioOnlyStreams,
                ytResult.result.mixStreams,
                multiAudioEnabled = multiAudioEnabled,
            )
            return RouteResult.Fetched(ytResult.result.copy(mixStreams = synth, rawStreamCount = rawCount))
        }

        return pickBestTerminalFailure(ytResult, n3u8Result)
    }

    private suspend fun parseNewPipeSupported(
        url: String,
        headers: RequestHeaders,
        multiAudioEnabled: Boolean,
    ): RouteResult {
        Log.i(TAG, "NewPipe-supported domain -> NewPipe Extractor")
        val npResult = try {
            withTimeout(NEWPIPE_PARSE_TIMEOUT_MS) {
                newPipeEngine.extract(url, headers)
            }
        } catch (e: Exception) {
            classifyException(e)
        }

        if (npResult is RouteResult.Fetched && npResult.hasStreams()) {
            val rawCount = npResult.result.reportedStreamCount
            val synth = synthesizeMixStreams(
                npResult.result.videoOnlyStreams,
                npResult.result.audioOnlyStreams,
                npResult.result.mixStreams,
                multiAudioEnabled = multiAudioEnabled,
            )
            return RouteResult.Fetched(npResult.result.copy(mixStreams = synth, rawStreamCount = rawCount))
        }

        // Fallback to yt-dlp, one attempt, no retry (§2.1)
        Log.w(TAG, "NewPipe failed -> fallback to yt-dlp (1 attempt)")
        val ytResult = try {
            withTimeout(YTDLP_PARSE_TIMEOUT_MS) {
                ytDlpEngine.extract(url, headers)
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            classifyThrowable(e)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            classifyThrowable(e)
        }

        if (ytResult is RouteResult.Fetched && ytResult.hasStreams()) {
            val rawCount = ytResult.result.reportedStreamCount
            val synth = synthesizeMixStreams(
                ytResult.result.videoOnlyStreams,
                ytResult.result.audioOnlyStreams,
                ytResult.result.mixStreams,
                multiAudioEnabled = multiAudioEnabled,
            )
            return RouteResult.Fetched(ytResult.result.copy(mixStreams = synth, rawStreamCount = rawCount))
        }

        return pickBestTerminalFailure(ytResult, npResult)
    }

    private suspend fun parseWithYtDlpRetry(
        url: String,
        headers: RequestHeaders,
        maxRetries: Int,
        multiAudioEnabled: Boolean,
        onRetry: ((attempt: Int, maxRetries: Int) -> Unit)?,
    ): RouteResult {
        Log.i(TAG, "Non-NewPipe domain -> yt-dlp (maxRetries=$maxRetries)")
        var lastResult: RouteResult = RouteResult.ExtractorError("yt-dlp not executed")
        val totalAttempts = maxRetries.coerceAtLeast(0) + 1

        for (attempt in 1..totalAttempts) {
            lastResult = try {
                withTimeout(YTDLP_PARSE_TIMEOUT_MS) {
                    ytDlpEngine.extract(url, headers)
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                classifyThrowable(e)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                classifyThrowable(e)
            }

            if (lastResult is RouteResult.Fetched && lastResult.hasStreams()) {
                val rawCount = lastResult.result.reportedStreamCount
                val synth = synthesizeMixStreams(
                    lastResult.result.videoOnlyStreams,
                    lastResult.result.audioOnlyStreams,
                    lastResult.result.mixStreams,
                    multiAudioEnabled = multiAudioEnabled,
                )
                return RouteResult.Fetched(lastResult.result.copy(mixStreams = synth, rawStreamCount = rawCount))
            }

            // Stop immediately on non-transient / permanent / offline / empty outcomes
            val msg = when (lastResult) {
                is RouteResult.PlaylistDetected -> return lastResult
                is RouteResult.PermanentError -> return lastResult
                is RouteResult.NoInternet -> return lastResult
                is RouteResult.ExpiredLink -> return lastResult
                is RouteResult.EmptyFormatList -> return lastResult
                is RouteResult.UnrecognizedLink -> return lastResult
                is RouteResult.ExtractorError -> lastResult.rawMessage
                is RouteResult.Fetched -> return RouteResult.EmptyFormatList
            }

            if (!isTransientFailure(msg)) {
                if (isDirectMedia(url)) {
                    probeDirectMediaFallback(url, headers)?.let { return it }
                }
                return classifyErrorMessage(msg)
            }

            if (attempt < totalAttempts) {
                val retryIndex = attempt // 1 or 2
                onRetry?.invoke(retryIndex, maxRetries)
                val baseWait = if (retryIndex == 1) 2000L else 5000L
                val jitter = Random.nextLong(0L, 501L)
                delay(baseWait + jitter)
            }
        }

        if (!isNetworkAvailable()) return RouteResult.NoInternet
        if (isDirectMedia(url)) {
            probeDirectMediaFallback(url, headers)?.let { return it }
        }
        return lastResult
    }

    private suspend fun probeDirectMediaFallback(url: String, headers: RequestHeaders): RouteResult? =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val client = okhttp3.OkHttpClient.Builder()
                    .connectTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
                    .followRedirects(true)
                    .build()
                val req = okhttp3.Request.Builder().url(url).apply {
                    header("Range", "bytes=0-0")
                    headers.toHeaderMap().forEach { (k, v) -> header(k, v) }
                }.build()
                client.newCall(req).execute().use { resp ->
                    if (resp.code == 403 || resp.code == 410) {
                        return@withContext RouteResult.ExpiredLink("HTTP ${resp.code}")
                    }
                    if (!resp.isSuccessful && resp.code != 206) return@withContext null
                    val ct = resp.header("Content-Type").orEmpty().lowercase()
                    if (ct.startsWith("text/html") || ct.startsWith("application/xhtml")) return@withContext null
                    val totalLen = resp.header("Content-Range")
                        ?.substringAfter('/')
                        ?.trim()
                        ?.toLongOrNull()
                        ?: resp.header("Content-Length")?.toLongOrNull()?.takeIf { it > 1L }
                    synthesizeDirectMediaResult(url, headers, totalLen)
                }
            }.getOrNull()
        }

    private fun pickBestTerminalFailure(fallback: RouteResult, primary: RouteResult): RouteResult {
        if (!isNetworkAvailable()) return RouteResult.NoInternet
        return when {
            fallback is RouteResult.PermanentError -> fallback
            primary is RouteResult.PermanentError -> primary
            fallback is RouteResult.ExpiredLink -> fallback
            primary is RouteResult.ExpiredLink -> primary
            fallback is RouteResult.NoInternet -> fallback
            fallback is RouteResult.EmptyFormatList && primary is RouteResult.EmptyFormatList -> RouteResult.EmptyFormatList
            fallback is RouteResult.ExtractorError -> classifyErrorMessage(fallback.rawMessage)
            primary is RouteResult.ExtractorError -> classifyErrorMessage(primary.rawMessage)
            else -> fallback
        }
    }

    private fun classifyException(e: Exception): RouteResult = classifyThrowable(e)

    private fun classifyThrowable(e: Throwable): RouteResult {
        if (!isNetworkAvailable()) return RouteResult.NoInternet
        return when (e) {
            is UnknownHostException, is ConnectException -> {
                if (!isNetworkAvailable()) RouteResult.NoInternet
                else RouteResult.ExtractorError(e.message ?: e.toString())
            }
            is SocketTimeoutException, is kotlinx.coroutines.TimeoutCancellationException ->
                RouteResult.ExtractorError("Connection timed out")
            else -> classifyErrorMessage(e.message ?: e.toString())
        }
    }

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Unified execution pipeline for DownloadForegroundService (§2.5 Playlists, §4.11 SponsorBlock,
     * §7 HTTP 403/410 transparent URL refresh while keeping .part/.journal progress).
     */
    suspend fun executeManagedDownload(
        item: DownloadItem,
        settings: AppSettings,
        outputDir: String,
        onSelectionUpdated: suspend (StreamSelection, String) -> Unit,
        onProgress: (percent: Int, speedBps: Long, etaSec: Long?) -> Unit,
        onStreamProgress: ((List<StreamProgressInfo>) -> Unit)? = null,
        onMerging: (() -> Unit)? = null,
    ): DownloadOutcome {
        var activeSelection = item.selection
        var activeContainer = item.outputContainer

        // 1. Resolve playlist placeholder at download time (§2.5; ignores NewPipe; .m3u8/.mpd uses N_m3u8DL-RE -> yt-dlp)
        if (activeSelection.mix?.id == PLAYLIST_CHOICE_STREAM_ID) {
            val choice = runCatching {
                json.decodeFromString<PlaylistQualityChoice>(activeSelection.mix!!.directUrl)
            }.getOrNull() ?: return DownloadOutcome.Skipped("No quality chosen")

            var fetched = PlaylistStreamCache.get(item.sourceUrl)
            if (fetched == null) {
                var lastErr: RouteResult = RouteResult.ExtractorError("yt-dlp failed")
                if (PlaylistEngine.containsHlsOrDash(item.sourceUrl)) {
                    val n3Res = try {
                        withTimeout(N3U8_PARSE_TIMEOUT_MS) {
                            n3u8Engine.probeManifest(item.sourceUrl, item.headers)
                        }
                    } catch (e: Exception) {
                        classifyException(e)
                    }
                    if (n3Res is RouteResult.Fetched && n3Res.hasStreams()) {
                        val raw = n3Res.result.reportedStreamCount
                        val synth = synthesizeMixStreams(
                            n3Res.result.videoOnlyStreams,
                            n3Res.result.audioOnlyStreams,
                            n3Res.result.mixStreams,
                            multiAudioEnabled = settings.multiAudioTrackEnabled,
                        )
                        fetched = n3Res.result.copy(mixStreams = synth, rawStreamCount = raw)
                        PlaylistStreamCache.put(item.sourceUrl, fetched!!)
                    } else if (n3Res is RouteResult.PermanentError) {
                        return DownloadOutcome.Skipped("Video unavailable")
                    }
                }
                if (fetched == null && !item.headers.hasAuthOrCookie() && isNewPipeSupported(item.sourceUrl)) {
                    val npRes = try {
                        withTimeout(NEWPIPE_PARSE_TIMEOUT_MS) {
                            newPipeEngine.extract(item.sourceUrl, item.headers)
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        if (e is kotlinx.coroutines.TimeoutCancellationException) classifyThrowable(e) else throw e
                    } catch (e: Exception) {
                        classifyException(e)
                    }
                    if (npRes is RouteResult.Fetched && npRes.hasStreams()) {
                        val raw = npRes.result.reportedStreamCount
                        val synth = synthesizeMixStreams(
                            npRes.result.videoOnlyStreams,
                            npRes.result.audioOnlyStreams,
                            npRes.result.mixStreams,
                            multiAudioEnabled = settings.multiAudioTrackEnabled,
                        )
                        fetched = npRes.result.copy(mixStreams = synth, rawStreamCount = raw)
                        PlaylistStreamCache.put(item.sourceUrl, fetched!!)
                    } else {
                        lastErr = npRes
                    }
                }
                if (fetched == null) {
                    for (attempt in 1..3) {
                        lastErr = try {
                            withTimeout(YTDLP_PARSE_TIMEOUT_MS) {
                                ytDlpEngine.extract(item.sourceUrl, item.headers)
                            }
                        } catch (e: Exception) {
                            classifyException(e)
                        }
                        if (lastErr is RouteResult.Fetched && lastErr.hasStreams()) {
                            val raw = lastErr.result.reportedStreamCount
                            val synth = synthesizeMixStreams(
                                lastErr.result.videoOnlyStreams,
                                lastErr.result.audioOnlyStreams,
                                lastErr.result.mixStreams,
                                multiAudioEnabled = settings.multiAudioTrackEnabled,
                            )
                            fetched = lastErr.result.copy(mixStreams = synth, rawStreamCount = raw)
                            PlaylistStreamCache.put(item.sourceUrl, fetched!!)
                            break
                        }
                        if (lastErr is RouteResult.PermanentError || lastErr is RouteResult.EmptyFormatList || lastErr is RouteResult.NoInternet) {
                            break
                        }
                        if (attempt < 3) delay(if (attempt == 1) 2000L else 5000L)
                    }
                }
                if (fetched == null) {
                    return if (lastErr is RouteResult.PermanentError) {
                        DownloadOutcome.Skipped("Video unavailable")
                    } else {
                        val errMsg = (lastErr as? RouteResult.ExtractorError)?.rawMessage ?: "Couldn't read video"
                        DownloadOutcome.Failure(errMsg)
                    }
                }
            }

            val resolved = PlaylistEngine.resolveEffectiveSelection(
                choice = choice,
                result = fetched!!,
                multiAudioEnabled = settings.multiAudioTrackEnabled,
            )
            val matched = resolved.selection ?: return DownloadOutcome.Skipped("${choice.displayLabel} not available")

            activeSelection = matched.copy(
                includeChapters = item.selection.includeChapters,
                includeThumbnail = item.selection.includeThumbnail,
            )
            activeContainer = inferOutputContainer(activeSelection)
            onSelectionUpdated(activeSelection, activeContainer)
        }

        // 2. YouTube SponsorBlock spec (§4.11 + per-video Fetch Results override)
        val sbSpec = resolveEffectiveSponsorBlockFilters(
            choice = activeSelection.sponsorBlockChoice,
            enabledInSettings = settings.sponsorBlockEnabled,
            modeInSettings = settings.sponsorBlockMode,
            customMap = settings.sponsorBlockCustom,
        )
        val hasSbWork = (sbSpec.removeIds.isNotEmpty() || sbSpec.markIds.isNotEmpty()) &&
            isYouTubeVideoUrl(item.sourceUrl) &&
            activeSelection.mix?.id != PLAYLIST_CHOICE_STREAM_ID
        val sbVideoId = if (hasSbWork) SponsorBlockProcessor.extractYouTubeVideoId(item.sourceUrl) else null

        // 3. Fast NewPipe/N_m3u8/yt-dlp download in parallel with SponsorBlock API lookup + FFmpeg trim
        return coroutineScope {
            val sbDeferred = if (sbVideoId != null) {
                async(Dispatchers.IO) {
                    sponsorBlockProcessor.fetchSegments(sbVideoId, sbSpec)
                }
            } else {
                null
            }

            var outcome = startDownload(
                downloadId = item.id,
                title = item.title,
                sourceUrl = item.sourceUrl,
                selection = activeSelection,
                headers = item.headers,
                outputDir = outputDir,
                threadCount = settings.threadCount,
                onProgress = onProgress,
                onStreamProgress = onStreamProgress,
                onMerging = onMerging,
            )

            if (outcome is DownloadOutcome.Failure &&
                isExpiredHttpError(outcome.message) &&
                (item.sourceUrl.startsWith("http://", true) || item.sourceUrl.startsWith("https://", true))
            ) {
                Log.i(TAG, "HTTP 403/410 detected — refreshing stream URLs from ${item.sourceUrl}")
                val refreshed = runCatching {
                    fetch(
                        url = item.sourceUrl,
                        headers = item.headers,
                        maxRetries = 1,
                        multiAudioEnabled = settings.multiAudioTrackEnabled,
                        skipPlaylistUrlCheck = true,
                        sponsorBlockEnabled = settings.sponsorBlockEnabled,
                    )
                }.getOrNull()

                if (refreshed is RouteResult.Fetched && refreshed.hasStreams()) {
                    val updatedSel = remapSelectionWithFreshUrls(activeSelection, refreshed.result)
                    val changedUrl = updatedSel.mix?.directUrl != activeSelection.mix?.directUrl ||
                        updatedSel.video?.directUrl != activeSelection.video?.directUrl ||
                        updatedSel.audio.firstOrNull()?.directUrl != activeSelection.audio.firstOrNull()?.directUrl
                    if (changedUrl) {
                        activeSelection = updatedSel
                        onSelectionUpdated(activeSelection, activeContainer)
                        outcome = startDownload(
                            downloadId = item.id,
                            title = item.title,
                            sourceUrl = item.sourceUrl,
                            selection = activeSelection,
                            headers = item.headers,
                            outputDir = outputDir,
                            threadCount = settings.threadCount,
                            onProgress = onProgress,
                            onStreamProgress = onStreamProgress,
                            onMerging = onMerging,
                        )
                    }
                }
            }

            if (outcome is DownloadOutcome.Success && sbDeferred != null) {
                val isAudioOnly = activeSelection.video == null &&
                    activeSelection.mix == null &&
                    activeSelection.audio.isNotEmpty()
                val sbStatus = when (val sbRes = sbDeferred.await()) {
                    is SponsorBlockFetchResult.Found -> {
                        onMerging?.invoke()
                        sponsorBlockProcessor.applyToFile(
                            filePath = outcome.filePath,
                            segments = sbRes.segments,
                            sbSpec = sbSpec,
                            isAudioOnly = isAudioOnly,
                        )
                    }
                    is SponsorBlockFetchResult.NoneAvailable -> SponsorBlockStatus.NONE
                    is SponsorBlockFetchResult.Error -> {
                        Log.w(TAG, "SponsorBlock API unavailable: ${sbRes.message}")
                        SponsorBlockStatus.UNAVAILABLE
                    }
                }
                outcome.copy(sponsorBlockStatus = sbStatus)
            } else {
                outcome
            }
        }
    }

    private fun isExpiredHttpError(msg: String): Boolean {
        val m = msg.lowercase()
        return m.contains("403") || m.contains("410") || m.contains("forbidden")
    }

    private fun inferOutputContainer(sel: StreamSelection): String {
        if (sel.audio.size > 1) return "mkv"
        if (sel.mix != null) return sel.mix.container
        if (sel.video != null && sel.audio.isNotEmpty()) {
            val vOk = sel.video.container.equals("mp4", true) &&
                !sel.video.codec.contains("av1", true) &&
                !sel.video.codec.contains("av01", true) &&
                !sel.video.codec.contains("vp9", true) &&
                !sel.video.codec.contains("vp09", true)
            val aOk = sel.audio.first().container.lowercase() in listOf("m4a", "aac", "mp4")
            return if (vOk && aOk) "mp4" else "mkv"
        }
        return sel.video?.container ?: sel.audio.firstOrNull()?.container ?: "mp4"
    }

    private fun buildYtDlpFormatSelector(sel: StreamSelection): String? {
        fun isRawYtDlpId(id: String): Boolean =
            id.isNotBlank() &&
                !id.startsWith("np_") &&
                !id.startsWith("hls_") &&
                !id.startsWith("rep_") &&
                !id.startsWith("synth_") &&
                !id.contains(":::")

        if (sel.mix != null) {
            val m = sel.mix
            val h = m.effectiveResolutionPx
            val fallbackMix = if (h > 0) "bestvideo[height<=${h}]+bestaudio/best[height<=${h}]/best" else "bestvideo+bestaudio/best"
            if (m.isSynthesized) {
                val body = m.id.removePrefix("synth_")
                val parts = body.split(":::")
                if (parts.size == 2 && isRawYtDlpId(parts[0]) && isRawYtDlpId(parts[1])) {
                    return "${parts[0]}+${parts[1]}/$fallbackMix"
                }
            } else if (isRawYtDlpId(m.id)) {
                return "${m.id}/$fallbackMix"
            }
            return fallbackMix
        }
        if (sel.video != null && sel.audio.isNotEmpty()) {
            val v = sel.video
            val h = v.effectiveResolutionPx
            val fallbackSep = if (h > 0) "bestvideo[height<=${h}]+bestaudio/best[height<=${h}]/best" else "bestvideo+bestaudio/best"
            return if (isRawYtDlpId(v.id) && sel.audio.all { isRawYtDlpId(it.id) }) {
                "${v.id}+${sel.audio.joinToString("+") { it.id }}/$fallbackSep"
            } else {
                fallbackSep
            }
        }
        if (sel.video != null) {
            val h = sel.video.effectiveResolutionPx
            val fallbackVid = if (h > 0) "bestvideo[height<=${h}]/bestvideo/best" else "bestvideo/best"
            return if (isRawYtDlpId(sel.video.id)) "${sel.video.id}/$fallbackVid" else fallbackVid
        }
        if (sel.audio.isNotEmpty()) {
            return if (sel.audio.all { isRawYtDlpId(it.id) }) {
                if (sel.audio.size > 1) sel.audio.joinToString("+") { it.id }
                else "${sel.audio.first().id}/bestaudio/best"
            } else {
                "bestaudio/best"
            }
        }
        return null
    }

    private fun remapSelectionWithFreshUrls(old: StreamSelection, fresh: FetchResult): StreamSelection {
        fun matchStream(target: StreamFormat, pool: List<StreamFormat>): StreamFormat? {
            if (pool.isEmpty()) return null
            return pool.firstOrNull { it.id == target.id }
                ?: pool.firstOrNull {
                    target.effectiveResolutionPx > 0 &&
                        it.effectiveResolutionPx == target.effectiveResolutionPx &&
                        it.container.equals(target.container, true)
                }
                ?: pool.minByOrNull { kotlin.math.abs(it.bitrateBps - target.bitrateBps) }
        }

        val freshMix = old.mix?.let { m ->
            matchStream(m, fresh.mixStreams)?.let { matched ->
                // Preserve exact original ID so .part/.journal chunk files align seamlessly
                matched.copy(id = m.id)
            }
        }
        val freshVideo = old.video?.let { v ->
            matchStream(v, fresh.videoOnlyStreams)?.let { matched ->
                matched.copy(id = v.id)
            }
        }
        val freshAudio = old.audio.map { a ->
            matchStream(a, fresh.audioOnlyStreams)?.let { matched ->
                matched.copy(id = a.id)
            } ?: a
        }
        return old.copy(mix = freshMix ?: old.mix, video = freshVideo ?: old.video, audio = freshAudio)
    }

    private fun synthesizeDirectMediaResult(
        url: String,
        headers: RequestHeaders,
        estimatedSizeBytes: Long? = null,
    ): RouteResult {
        val fileName = url.substringBefore('?').substringAfterLast('/').ifBlank { "video.mp4" }
        val ext = fileName.substringAfterLast('.', "mp4").lowercase()
        val isAudio = ext in listOf("mp3", "m4a", "aac", "ogg", "opus", "wav", "flac")
        val stream = StreamFormat(
            id = "direct",
            kind = if (isAudio) StreamKind.AUDIO_ONLY else StreamKind.MIX,
            qualityLabel = ext.uppercase(),
            codec = if (isAudio) ext.uppercase() else "H.264 / AAC",
            container = ext,
            estimatedSizeBytes = estimatedSizeBytes,
            directUrl = url,
        )
        return RouteResult.Fetched(
            FetchResult(
                sourceUrl = url,
                pageTitle = fileName,
                thumbnailUrl = null,
                mixStreams = if (isAudio) emptyList() else listOf(stream),
                videoOnlyStreams = emptyList(),
                audioOnlyStreams = if (isAudio) listOf(stream) else emptyList(),
                subtitles = emptyList(),
                headers = headers,
                rawStreamCount = 1,
            )
        )
    }

    private fun RouteResult.hasStreams(): Boolean {
        if (this !is RouteResult.Fetched) return false
        return result.mixStreams.isNotEmpty() ||
            result.videoOnlyStreams.isNotEmpty() ||
            result.audioOnlyStreams.isNotEmpty()
    }

    /**
     * Dispatches selected stream(s) to the right engine into staging directory [outputDir],
     * reporting phase transition via [onMerging] and download progress via [onProgress].
     */
    suspend fun startDownload(
        downloadId: String,
        title: String = "",
        sourceUrl: String = "",
        selection: StreamSelection,
        headers: RequestHeaders,
        outputDir: String,
        threadCount: Int,
        onProgress: (percent: Int, speedBps: Long, etaSec: Long?) -> Unit,
        onStreamProgress: ((List<StreamProgressInfo>) -> Unit)? = null,
        onMerging: (() -> Unit)? = null,
    ): DownloadOutcome = coroutineScope {
        val streamsToFetch = expandStreamsForSelection(selection)

        if (streamsToFetch.isEmpty()) {
            return@coroutineScope DownloadOutcome.Failure("No stream selected")
        }

        val initialBars = buildInitialStreamProgress(selection)
        if (initialBars.isNotEmpty()) {
            onStreamProgress?.invoke(initialBars)
        }

        val streamCount = streamsToFetch.size
        val partPct = IntArray(streamCount)
        val partSpeed = LongArray(streamCount)
        val partDone = BooleanArray(streamCount)
        val partEta = arrayOfNulls<Long>(streamCount)
        val progressLock = Any()

        fun emitAggregatedProgress() {
            val weights = DoubleArray(streamCount) { idx ->
                val est = streamsToFetch[idx].estimatedSizeBytes
                when {
                    est != null && est > 0L -> est.toDouble()
                    streamsToFetch[idx].kind == StreamKind.AUDIO_ONLY -> 15.0
                    else -> 85.0
                }
            }
            val totalWeight = weights.sum().coerceAtLeast(1.0)
            var weightedPct = 0.0
            for (i in 0 until streamCount) {
                weightedPct += weights[i] * partPct[i]
            }
            val aggPct = (weightedPct / totalWeight).roundToInt().coerceIn(0, 100)
            val aggSpeed = partSpeed.indices.sumOf { i -> if (partDone[i]) 0L else partSpeed[i] }
            val aggEta = partEta.indices.mapNotNull { i -> if (partDone[i]) null else partEta[i] }.maxOrNull()

            if (streamCount >= 2) {
                val vidIdx = streamsToFetch.indexOfFirst { it.kind != StreamKind.AUDIO_ONLY }
                val audIndices = streamsToFetch.indices.filter { streamsToFetch[it].kind == StreamKind.AUDIO_ONLY }
                val barList = if (vidIdx >= 0 && audIndices.isNotEmpty()) {
                    val vStream = streamsToFetch[vidIdx]
                    val vidBar = StreamProgressInfo(
                        label = formatStreamBarLabel(vStream, isAudioSlot = false),
                        progressPercent = partPct[vidIdx],
                        speedBytesPerSec = if (partDone[vidIdx]) 0L else partSpeed[vidIdx],
                        totalBytes = vStream.estimatedSizeBytes,
                        isCompleted = partDone[vidIdx],
                    )
                    val firstAud = streamsToFetch[audIndices.first()]
                    val audPct = if (audIndices.size == 1) partPct[audIndices.first()] else audIndices.sumOf { partPct[it] } / audIndices.size
                    val audSpeed = audIndices.sumOf { i -> if (partDone[i]) 0L else partSpeed[i] }
                    val audDone = audIndices.all { partDone[it] }
                    val audTotalEst = audIndices.mapNotNull { streamsToFetch[it].estimatedSizeBytes }.sum().takeIf { it > 0L }
                    val audLabel = if (audIndices.size > 1) {
                        "Audio · ${audIndices.size} tracks"
                    } else {
                        formatStreamBarLabel(firstAud, isAudioSlot = true)
                    }
                    val audBar = StreamProgressInfo(
                        label = audLabel,
                        progressPercent = audPct,
                        speedBytesPerSec = audSpeed,
                        totalBytes = audTotalEst,
                        isCompleted = audDone,
                    )
                    listOf(vidBar, audBar)
                } else {
                    streamsToFetch.take(2).mapIndexed { i, st ->
                        StreamProgressInfo(
                            label = formatStreamBarLabel(st, isAudioSlot = st.kind == StreamKind.AUDIO_ONLY),
                            progressPercent = partPct[i],
                            speedBytesPerSec = if (partDone[i]) 0L else partSpeed[i],
                            totalBytes = st.estimatedSizeBytes,
                            isCompleted = partDone[i],
                        )
                    }
                }
                onStreamProgress?.invoke(barList)
            } else {
                onStreamProgress?.invoke(emptyList())
            }
            onProgress(aggPct, aggSpeed, aggEta)
        }

        val deferredParts = streamsToFetch.mapIndexed { idx, stream ->
            async {
                val streamProgressCb: (Int, Long, Long?) -> Unit = { pct, spd, eta ->
                    synchronized(progressLock) {
                        if (!partDone[idx]) {
                            partPct[idx] = pct.coerceIn(0, 100)
                            partSpeed[idx] = spd.coerceAtLeast(0L)
                            partEta[idx] = eta
                            emitAggregatedProgress()
                        }
                    }
                }
                val isDirectTag = stream.id == "direct" || stream.id.startsWith("direct_")
                val extractNpFormatId: (StreamFormat) -> String = { st ->
                    if (st.id.startsWith("np_audio_")) {
                        val rawItag = st.id.split('_').getOrNull(4)?.takeIf { it.all(Char::isDigit) }
                            ?: st.id.substringAfterLast('_')
                        val lang = st.languageTag?.takeIf { it.isNotBlank() && !it.equals("und", true) }
                        if (lang != null) "$rawItag[language=$lang]/$rawItag/bestaudio[language=$lang]/bestaudio"
                        else "$rawItag/bestaudio"
                    } else if (st.id.startsWith("np_")) {
                        val rawItag = st.id.substringAfterLast('_')
                        val h = st.effectiveResolutionPx
                        if (h > 0) "$rawItag/bestvideo[height<=?$h]/bestvideo" else "$rawItag/bestvideo"
                    } else {
                        st.id
                    }
                }
                val result = if (stream.isAdaptiveManifest) {
                    val mRes = n3u8Engine.download(stream, headers, outputDir, threadCount, streamProgressCb)
                    if (mRes is EngineDownloadResult.Failure && isYouTubeVideoUrl(sourceUrl) && !stream.id.startsWith("hls_") && !stream.id.startsWith("rep_")) {
                        ytDlpEngine.downloadFromPage(downloadId, sourceUrl, stream, headers, outputDir, threadCount, onProgress = streamProgressCb)
                    } else {
                        mRes
                    }
                } else if (stream.directUrl.isNotEmpty()) {
                    // Fast multi-TCP HTTP/1.1 Kotlin downloader (<1s startup, full parallel speed); fallback to yt-dlp if direct URL fails/expires
                    val npRes = newPipeEngine.download(downloadId, stream, headers, outputDir, threadCount, streamProgressCb)
                    if (npRes is EngineDownloadResult.Success) {
                        npRes
                    } else if (!isDirectTag && isYouTubeVideoUrl(sourceUrl) && !stream.id.startsWith("hls_") && !stream.id.startsWith("rep_")) {
                        val fmtSel = extractNpFormatId(stream)
                        val ytRes = ytDlpEngine.downloadFromPage(downloadId, sourceUrl, stream, headers, outputDir, threadCount, formatOverride = fmtSel, onProgress = streamProgressCb)
                        if (ytRes is EngineDownloadResult.Success) ytRes
                        else if (npRes is EngineDownloadResult.Failure && isExpiredHttpError(npRes.message)) npRes
                        else ytRes
                    } else if (!isDirectTag && stream.id.startsWith("np_")) {
                        val ytRes = ytDlpEngine.downloadDirect(downloadId, stream, headers, outputDir, threadCount, streamProgressCb)
                        if (ytRes is EngineDownloadResult.Success) ytRes else npRes
                    } else {
                        npRes
                    }
                } else if (!isDirectTag && isYouTubeVideoUrl(sourceUrl)) {
                    ytDlpEngine.downloadFromPage(downloadId, sourceUrl, stream, headers, outputDir, threadCount, onProgress = streamProgressCb)
                } else {
                    ytDlpEngine.download(downloadId, stream, headers, outputDir, threadCount, onProgress = streamProgressCb)
                }
                if (result is EngineDownloadResult.Success) {
                    synchronized(progressLock) {
                        partPct[idx] = 100
                        partSpeed[idx] = 0L
                        partEta[idx] = 0L
                        partDone[idx] = true
                        emitAggregatedProgress()
                    }
                }
                result
            }
        }

        val downloadedParts = mutableListOf<String>()
        for (deferred in deferredParts) {
            when (val enginePath = deferred.await()) {
                is EngineDownloadResult.Success -> downloadedParts += enginePath.filePath
                is EngineDownloadResult.Failure -> return@coroutineScope DownloadOutcome.Failure(enginePath.message)
            }
        }

        val targetContainer = when {
            selection.audio.size > 1 -> "mkv"
            selection.mix != null -> selection.mix.container
            selection.video != null && selection.audio.isNotEmpty() -> {
                val vOk = selection.video.container.equals("mp4", true) &&
                    !selection.video.codec.contains("av1", true) &&
                    !selection.video.codec.contains("av01", true) &&
                    !selection.video.codec.contains("vp9", true) &&
                    !selection.video.codec.contains("vp09", true)
                val aOk = selection.audio.first().container.lowercase() in listOf("m4a", "aac", "mp4")
                if (vOk && aOk) "mp4" else "mkv"
            }
            selection.video != null -> selection.video.container
            selection.audio.isNotEmpty() -> selection.audio.first().container
            else -> "mp4"
        }

        if (downloadedParts.size > 1) {
            onMerging?.invoke()
        }

        ffmpegRemuxer.remux(
            inputPaths = downloadedParts,
            outputDir = outputDir,
            preferredTitle = title,
            targetContainer = targetContainer,
            inputStreams = streamsToFetch,
        )
    }
}

sealed class EngineDownloadResult {
    data class Success(val filePath: String) : EngineDownloadResult()
    data class Failure(val message: String) : EngineDownloadResult()
}

sealed class DownloadOutcome {
    data class Success(
        val filePath: String,
        val sponsorBlockStatus: SponsorBlockStatus = SponsorBlockStatus.NONE,
    ) : DownloadOutcome()
    data class Skipped(val reason: String) : DownloadOutcome()
    data class Failure(val message: String) : DownloadOutcome()
}
