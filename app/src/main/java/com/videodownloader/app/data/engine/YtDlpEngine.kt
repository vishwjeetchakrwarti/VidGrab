package com.videodownloader.app.data.engine

import android.content.Context
import android.util.Log
import com.videodownloader.app.data.model.*
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

data class SponsorBlockDownloadOutcome(
    val engineResult: EngineDownloadResult,
    val sponsorBlockStatus: SponsorBlockStatus = SponsorBlockStatus.NONE,
)

/**
 * Wraps `io.github.junkfood02.youtubedl-android` (§2.1, §2.2).
 * Uses `--dump-single-json` for extraction so bitrates, language tags, subtitles,
 * duration, and thumbnails are captured accurately.
 */
class YtDlpEngine(private val appContext: Context) {

    private var initialized = false

    suspend fun ensureInitialized() = withContext(Dispatchers.IO) {
        if (!initialized) {
            try {
                YoutubeDL.getInstance().init(appContext)
                if (!FfmpegRemuxer.isRunningTranslatedArm(appContext)) {
                    runCatching { FFmpeg.getInstance().init(appContext) }
                }
                initialized = true
            } catch (e: Exception) {
                throw RuntimeException(
                    "yt-dlp engine failed to initialize: ${e.message}",
                    e
                )
            }
        }
    }

    suspend fun updateYtDlp(): YoutubeDL.UpdateStatus? = withContext(Dispatchers.IO) {
        ensureInitialized()
        YoutubeDL.getInstance().updateYoutubeDL(appContext, YoutubeDL.UpdateChannel.STABLE)
    }

    suspend fun extract(url: String, headers: RequestHeaders): RouteResult = withContext(Dispatchers.IO) {
        try {
            ensureInitialized()
            val request = YoutubeDLRequest(url).apply {
                addOption("--dump-single-json")
                addOption("--no-playlist")
                addOption("--no-check-certificates")
                addOption("--socket-timeout", "15")
                addOption("--no-warnings")
                headers.userAgent?.let { addOption("--user-agent", it) }
                headers.referer?.let { addOption("--referer", it) }
                headers.cookie?.let { addOption("--add-header", "Cookie:$it") }
                headers.origin?.let { addOption("--add-header", "Origin:$it") }
                headers.custom.forEach { h -> addOption("--add-header", "${h.key}:${h.value}") }
            }

            val response = YoutubeDL.getInstance().execute(request, null, null)
            val rawOut = response.out.orEmpty().trim()
            if (rawOut.isEmpty()) {
                return@withContext RouteResult.EmptyFormatList
            }

            // Pick last JSON line in case warnings preceded JSON
            val jsonLine = rawOut.lines().lastOrNull { it.trim().startsWith("{") } ?: rawOut
            val infoJson = JSONObject(jsonLine)
            val resultType = infoJson.optString("_type", "")
            if (resultType.equals("playlist", ignoreCase = true) ||
                resultType.equals("multi_video", ignoreCase = true)
            ) {
                return@withContext RouteResult.PlaylistDetected(url, headers)
            }
            val formatsArr = infoJson.optJSONArray("formats")
            if (formatsArr == null || formatsArr.length() == 0) {
                return@withContext RouteResult.EmptyFormatList
            }

            val durationSec = infoJson.optDouble("duration", 0.0).toLong()
            val durationMs = if (durationSec > 0L) durationSec * 1000L else null
            val pageTitle = infoJson.optString("title").ifBlank { null }
            val thumbnailUrl = infoJson.optString("thumbnail").ifBlank { null }
            val extractedHeaders = mergeJsonHeaders(headers, infoJson.optJSONObject("http_headers"))

            val mix = mutableListOf<StreamFormat>()
            val videoOnly = mutableListOf<StreamFormat>()
            val audioOnly = mutableListOf<StreamFormat>()
            var resolvedHeaders = extractedHeaders

            for (i in 0 until formatsArr.length()) {
                val f = formatsArr.optJSONObject(i) ?: continue
                if (resolvedHeaders.userAgent.isNullOrBlank()) {
                    resolvedHeaders = mergeJsonHeaders(resolvedHeaders, f.optJSONObject("http_headers"))
                }
                val ext = f.optString("ext", "")
                val formatId = f.optString("format_id", "")
                if (ext.equals("mhtml", ignoreCase = true) || formatId.startsWith("sb")) continue

                val vcodec = f.optString("vcodec", "none")
                val acodec = f.optString("acodec", "none")
                val hasVideo = vcodec.isNotBlank() && vcodec != "none"
                val hasAudio = acodec.isNotBlank() && acodec != "none"
                if (!hasVideo && !hasAudio) continue

                val directUrl = f.optString("url", "")
                val isManifest = directUrl.contains(".m3u8", true) || directUrl.contains(".mpd", true)

                val height = f.optInt("height", 0).let { h ->
                    when {
                        h > 0 -> h
                        formatId == "18" -> 360
                        formatId == "22" -> 720
                        else -> Regex("(\\d{3,4})p").find(f.optString("format_note"))?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    }
                }

                val abrKbps = f.optDouble("abr", 0.0).toInt()
                val tbrKbps = f.optDouble("tbr", 0.0).toInt()
                val bitrateBps = when {
                    abrKbps > 0 && !hasVideo -> abrKbps.toLong() * 1000L
                    tbrKbps > 0 -> tbrKbps.toLong() * 1000L
                    else -> 0L
                }

                val qualityLabel = when {
                    height >= 4320 -> "8K"
                    height >= 2160 -> "4K"
                    height > 0 -> "${height}p"
                    abrKbps > 0 -> "$abrKbps kbps"
                    f.optString("format_note").isNotBlank() -> f.optString("format_note")
                    else -> "media"
                }

                val filesize = f.optLong("filesize", 0L).takeIf { it > 0 }
                    ?: f.optLong("filesize_approx", 0L).takeIf { it > 0 }
                    ?: run {
                        val clen = Regex("[?&]clen=([0-9]+)").find(directUrl)?.groupValues?.get(1)?.toLongOrNull()
                        if (clen != null && clen > 0) clen
                        else if (bitrateBps > 0 && durationSec > 0) (bitrateBps * durationSec) / 8L
                        else null
                    }

                val lang = f.optString("language", "").ifBlank { null }
                val langPref = f.optInt("language_preference", 0)
                val formatNote = f.optString("format_note", "")
                val isDubbed = formatNote.contains("dubbed", true) || formatNote.contains("descriptive", true)
                val isDefaultLang = !isDubbed && (lang == null || langPref >= 0 || formatNote.contains("original", true) || formatNote.contains("default", true))
                val baseLangName = lang?.let {
                    java.util.Locale.forLanguageTag(it).getDisplayLanguage(java.util.Locale.ENGLISH).ifBlank { it }
                }
                val langLabel = when {
                    baseLangName == null -> null
                    isDubbed -> "$baseLangName (Dubbed)"
                    formatNote.contains("original", true) || formatNote.contains("default", true) -> "$baseLangName (Original)"
                    else -> baseLangName
                }

                val sf = StreamFormat(
                    id = formatId,
                    kind = when {
                        hasVideo && hasAudio -> StreamKind.MIX
                        hasVideo -> StreamKind.VIDEO_ONLY
                        else -> StreamKind.AUDIO_ONLY
                    },
                    qualityLabel = qualityLabel,
                    codec = "$vcodec / $acodec",
                    container = ext.ifBlank { if (hasVideo) "mp4" else "m4a" },
                    estimatedSizeBytes = filesize,
                    effectiveResolutionPx = height,
                    languageTag = lang,
                    languageLabel = langLabel,
                    isDefaultLanguage = isDefaultLang,
                    bitrateBps = bitrateBps,
                    directUrl = directUrl,
                    isAdaptiveManifest = isManifest,
                )

                when (sf.kind) {
                    StreamKind.MIX -> mix += sf
                    StreamKind.VIDEO_ONLY -> videoOnly += sf
                    StreamKind.AUDIO_ONLY -> audioOnly += sf
                }
            }

            if (mix.isEmpty() && videoOnly.isEmpty() && audioOnly.isEmpty()) {
                return@withContext RouteResult.EmptyFormatList
            }

            val subtitles = mutableListOf<SubtitleTrack>()
            parseSubtitlesObject(infoJson.optJSONObject("subtitles"), isAuto = false, out = subtitles)
            parseSubtitlesObject(infoJson.optJSONObject("automatic_captions"), isAuto = true, out = subtitles)

            val sortedAudioOnly = sortAudioStreamsByPreference(audioOnly)

            RouteResult.Fetched(
                FetchResult(
                    sourceUrl = url,
                    pageTitle = pageTitle,
                    thumbnailUrl = thumbnailUrl,
                    mixStreams = mix.sortedByDescending { it.effectiveResolutionPx },
                    videoOnlyStreams = videoOnly.sortedByDescending { it.effectiveResolutionPx },
                    audioOnlyStreams = sortedAudioOnly,
                    subtitles = subtitles,
                    headers = resolvedHeaders,
                    durationMs = durationMs,
                    rawStreamCount = mix.size + videoOnly.size + audioOnly.size + subtitles.size,
                )
            )
        } catch (e: Exception) {
            val rawMsg = e.message ?: e.toString()
            Log.w("YtDlpEngine", "Extraction failed: $rawMsg")
            DownloadRouter.classifyErrorMessage(rawMsg)
        }
    }

    private fun parseSubtitlesObject(
        obj: JSONObject?,
        isAuto: Boolean,
        out: MutableList<SubtitleTrack>,
    ) {
        if (obj == null) return
        val keys = obj.keys()
        while (keys.hasNext()) {
            val langCode = keys.next()
            if (langCode == "live_chat") continue
            val tracks = obj.optJSONArray(langCode) ?: continue
            var chosenUrl: String? = null
            var chosenName: String? = null
            for (i in 0 until tracks.length()) {
                val t = tracks.optJSONObject(i) ?: continue
                val ext = t.optString("ext", "")
                val u = t.optString("url", "")
                if (u.isBlank()) continue
                if (ext == "srt" || ext == "vtt" || chosenUrl == null) {
                    chosenUrl = u
                    chosenName = t.optString("name", "").ifBlank { null }
                    if (ext == "srt") break
                }
            }
            if (chosenUrl != null) {
                val label = chosenName ?: java.util.Locale.forLanguageTag(langCode).displayLanguage.ifBlank { langCode }
                out += SubtitleTrack(
                    languageCode = langCode,
                    languageLabel = label,
                    isAutoGenerated = isAuto,
                    url = chosenUrl,
                )
            }
        }
    }

    private fun mergeJsonHeaders(base: RequestHeaders, obj: JSONObject?): RequestHeaders {
        if (obj == null) return base
        var ua = base.userAgent
        var ref = base.referer
        var cookie = base.cookie
        var origin = base.origin
        val custom = base.custom.toMutableList()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optString(k, "").trim()
            if (v.isBlank()) continue
            when {
                k.equals("User-Agent", true) -> if (ua.isNullOrBlank()) ua = v
                k.equals("Referer", true) -> if (ref.isNullOrBlank()) ref = v
                k.equals("Cookie", true) -> if (cookie.isNullOrBlank()) cookie = v
                k.equals("Origin", true) -> if (origin.isNullOrBlank()) origin = v
                k.equals("Accept", true) || k.equals("Accept-Language", true) || k.equals("Accept-Encoding", true) -> Unit
                else -> if (custom.none { it.key.equals(k, ignoreCase = true) }) {
                    custom.add(CustomHeader(k, v))
                }
            }
        }
        return base.copy(userAgent = ua, referer = ref, cookie = cookie, origin = origin, custom = custom)
    }

    fun cancelDownloadProcesses(downloadId: String) {
        val suffixes = listOf("", "_mix", "_video_only", "_audio_only")
        suffixes.forEach { suf ->
            runCatching { YoutubeDL.getInstance().destroyProcessById("$downloadId$suf") }
        }
    }

    suspend fun download(
        downloadId: String,
        stream: StreamFormat,
        headers: RequestHeaders,
        outputDir: String,
        threadCount: Int,
        multiAudio: Boolean = false,
        onProgress: (percent: Int, speedBps: Long, etaSec: Long?) -> Unit,
    ): EngineDownloadResult = executeYtDlpDownload(
        downloadId = downloadId,
        target = stream.directUrl.ifEmpty { stream.id },
        formatSelector = if (stream.directUrl.isEmpty()) stream.id else null,
        stream = stream,
        headers = headers,
        outputDir = outputDir,
        threadCount = threadCount,
        httpChunkSize = "10M",
        multiAudio = multiAudio,
        onProgress = onProgress,
    )

    suspend fun downloadFromPage(
        downloadId: String,
        pageUrl: String,
        stream: StreamFormat,
        headers: RequestHeaders,
        outputDir: String,
        threadCount: Int,
        multiAudio: Boolean = false,
        formatOverride: String? = null,
        onProgress: (percent: Int, speedBps: Long, etaSec: Long?) -> Unit,
    ): EngineDownloadResult = executeYtDlpDownload(
        downloadId = downloadId,
        target = pageUrl,
        formatSelector = formatOverride ?: stream.id,
        stream = stream,
        headers = headers,
        outputDir = outputDir,
        threadCount = threadCount,
        httpChunkSize = "10M",
        multiAudio = multiAudio,
        onProgress = onProgress,
    )

    /**
     * Executes YouTube download directly against video URL + format selector with SponsorBlock
     * and chapter embedding flags (§4.11). Fails soft with UNAVAILABLE or retry without SB flags -> FAILED.
     */
    suspend fun downloadYoutubeWithSponsorBlock(
        downloadId: String,
        videoPageUrl: String,
        formatSelector: String,
        outputContainer: String,
        headers: RequestHeaders,
        outputDir: String,
        threadCount: Int,
        sbSpec: SponsorBlockFilterSpec,
        includeChapters: Boolean,
        onProgress: (percent: Int, speedBps: Long, etaSec: Long?) -> Unit,
    ): SponsorBlockDownloadOutcome = withContext(Dispatchers.IO) {
        suspend fun runOnce(applySb: Boolean, applyChapters: Boolean): Triple<Boolean, File?, String> {
            return try {
                ensureInitialized()
                val dir = File(outputDir).apply { mkdirs() }
                val outTemplate = File(dir, "sb_${downloadId}.%(ext)s").absolutePath
                val req = YoutubeDLRequest(videoPageUrl).apply {
                    addOption("-f", formatSelector)
                    val mergeableContainers = setOf("mp4", "mkv", "webm", "avi", "mov", "flv")
                    if (outputContainer.equals("mkv", ignoreCase = true) ||
                        (formatSelector.count { it == '+' } >= 2)
                    ) {
                        addOption("--audio-multistreams")
                        addOption("--merge-output-format", "mkv")
                    } else if (outputContainer.lowercase() in mergeableContainers &&
                        (formatSelector.contains("+") || formatSelector.contains("bestvideo", ignoreCase = true))
                    ) {
                        addOption("--merge-output-format", outputContainer)
                    }
                    addOption("--no-playlist")
                    addOption("--no-check-certificates")
                    addOption("--concurrent-fragments", threadCount.coerceIn(1, 32).toString())
                    addOption("--http-chunk-size", "10M")
                    addOption("--retries", "5")
                    addOption("--fragment-retries", "5")
                    addOption("--retry-sleep", "http:2")
                    addOption("-o", outTemplate)
                    addOption("--continue")
                    addOption("--no-part")
                    if (applySb && sbSpec.removeIds.isNotEmpty()) {
                        addOption("--sponsorblock-remove", sbSpec.removeIds.joinToString(","))
                    }
                    if (applySb && sbSpec.markIds.isNotEmpty()) {
                        addOption("--sponsorblock-mark", sbSpec.markIds.joinToString(","))
                    }
                    if (applyChapters || (applySb && sbSpec.markIds.isNotEmpty())) {
                        addOption("--embed-chapters")
                    }
                    headers.userAgent?.let { addOption("--user-agent", it) }
                    headers.referer?.let { addOption("--referer", it) }
                    headers.cookie?.let { addOption("--add-header", "Cookie:$it") }
                    headers.origin?.let { addOption("--add-header", "Origin:$it") }
                    headers.custom.forEach { h -> addOption("--add-header", "${h.key}:${h.value}") }
                }

                val resp = YoutubeDL.getInstance().execute(req, downloadId) { progress, etaInSeconds, line ->
                    val pct = progress.toInt().coerceIn(0, 100)
                    val speed = Regex("""at\s+(\d+(?:\.\d+)?)\s*(Ki?B|Mi?B|Gi?B)/s""", RegexOption.IGNORE_CASE)
                        .find(line)?.let { m ->
                            val v = m.groupValues[1].toDoubleOrNull() ?: 0.0
                            when {
                                m.groupValues[2].startsWith("G", true) -> (v * 1024 * 1024 * 1024).toLong()
                                m.groupValues[2].startsWith("M", true) -> (v * 1024 * 1024).toLong()
                                else -> (v * 1024).toLong()
                            }
                        } ?: 0L
                    onProgress(pct, speed, etaInSeconds.takeIf { it > 0 })
                }

                val mergedLog = (resp.out.orEmpty() + "\n" + resp.err.orEmpty())
                val produced = dir.listFiles { f ->
                    f.isFile && f.name.startsWith("sb_${downloadId}") && f.length() > 0L
                }?.maxByOrNull { it.lastModified() }

                Triple(produced != null, produced, mergedLog)
            } catch (e: Exception) {
                Triple(false, null, e.message.orEmpty())
            }
        }

        val hasSbWork = sbSpec.removeIds.isNotEmpty() || sbSpec.markIds.isNotEmpty()
        val (ok, outFile, logText) = runOnce(applySb = hasSbWork, applyChapters = includeChapters)
        val lowerLog = logText.lowercase()

        if (ok && outFile != null) {
            val sbStatus = when {
                !hasSbWork -> SponsorBlockStatus.NONE
                lowerLog.contains("sponsorblock") && (
                    lowerLog.contains("unable to") ||
                        lowerLog.contains("timed out") ||
                        lowerLog.contains("connection") ||
                        lowerLog.contains("http error") ||
                        (lowerLog.contains("sponsor.ajay.app") && lowerLog.contains("error"))
                    ) -> SponsorBlockStatus.UNAVAILABLE
                lowerLog.contains("[modifychapters]") ||
                    (lowerLog.contains("[sponsorblock]") && (
                        lowerLog.contains("removing") ||
                            lowerLog.contains("marking") ||
                            lowerLog.contains("modifying") ||
                            lowerLog.contains("found ")
                        )) -> SponsorBlockStatus.APPLIED
                else -> SponsorBlockStatus.NONE
            }
            Log.i("YtDlpEngine", "SponsorBlock run finished: ok=true status=$sbStatus file=${outFile.name}")
            return@withContext SponsorBlockDownloadOutcome(
                EngineDownloadResult.Success(outFile.absolutePath),
                sbStatus,
            )
        }

        Log.w("YtDlpEngine", "SponsorBlock run failed (${logText.takeLast(300)}); retrying without SponsorBlock")

        // §4.11: Fail soft — if SponsorBlock step failed, retry ONCE without SponsorBlock flags
        if (hasSbWork) {
            File(outputDir).listFiles { f -> f.isFile && f.name.startsWith("sb_${downloadId}") }
                ?.forEach { runCatching { it.delete() } }
            val (retryOk, retryFile, retryLog) = runOnce(applySb = false, applyChapters = includeChapters)
            if (retryOk && retryFile != null) {
                return@withContext SponsorBlockDownloadOutcome(
                    EngineDownloadResult.Success(retryFile.absolutePath),
                    SponsorBlockStatus.FAILED,
                )
            }
            return@withContext SponsorBlockDownloadOutcome(
                EngineDownloadResult.Failure(retryLog.ifBlank { "Download failed" }),
                SponsorBlockStatus.NONE,
            )
        }

        SponsorBlockDownloadOutcome(
            EngineDownloadResult.Failure(logText.ifBlank { "Download failed" }),
            SponsorBlockStatus.NONE,
        )
    }

    /** §2.1: yt-dlp's direct-URL downloader with `--http-chunk-size 10M` for NewPipe-extracted streams. */
    suspend fun downloadDirect(
        downloadId: String,
        stream: StreamFormat,
        headers: RequestHeaders,
        outputDir: String,
        threadCount: Int,
        onProgress: (percent: Int, speedBps: Long, etaSec: Long?) -> Unit,
    ): EngineDownloadResult = executeYtDlpDownload(
        downloadId = downloadId,
        target = stream.directUrl,
        formatSelector = null,
        stream = stream,
        headers = headers,
        outputDir = outputDir,
        threadCount = threadCount,
        httpChunkSize = "10M",
        onProgress = onProgress,
    )

    private suspend fun executeYtDlpDownload(
        downloadId: String,
        target: String,
        formatSelector: String?,
        stream: StreamFormat,
        headers: RequestHeaders,
        outputDir: String,
        threadCount: Int,
        httpChunkSize: String?,
        multiAudio: Boolean = false,
        onProgress: (percent: Int, speedBps: Long, etaSec: Long?) -> Unit,
    ): EngineDownloadResult = withContext(Dispatchers.IO) {
        try {
            ensureInitialized()
            val outDir = File(outputDir).apply { mkdirs() }
            val effectiveThreads = threadCount.coerceIn(1, 32)
            val isMultiAudio = multiAudio || (formatSelector != null && formatSelector.count { it == '+' } >= 2)
            val ext = if (isMultiAudio) "mkv" else stream.container.ifBlank { "mp4" }
            val safeName = stream.id.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                .ifBlank { stream.qualityLabel.replace(Regex("[^a-zA-Z0-9._-]"), "_") }
            val partType = stream.kind.name.lowercase()
            val procId = "${downloadId}_${partType}"
            val expectedOutputFile = File(outDir, "dl_${downloadId}_${partType}_${safeName}.$ext")

            val request = YoutubeDLRequest(target).apply {
                if (formatSelector != null) {
                    addOption("-f", formatSelector)
                }
                if (isMultiAudio) {
                    addOption("--audio-multistreams")
                    addOption("--merge-output-format", "mkv")
                }
                addOption("--no-playlist")
                addOption("-N", effectiveThreads.toString())
                addOption("--concurrent-fragments", effectiveThreads.toString())
                if (httpChunkSize != null) {
                    addOption("--http-chunk-size", httpChunkSize)
                }
                addOption("--retries", "5")
                addOption("--fragment-retries", "5")
                addOption("--retry-sleep", "http:2")
                addOption("--socket-timeout", "20")
                addOption("-c") // resume partial .part files
                addOption("--no-check-certificates")
                addOption("-o", expectedOutputFile.absolutePath)
                headers.userAgent?.let { addOption("--user-agent", it) }
                headers.referer?.let { addOption("--referer", it) }
                headers.cookie?.let { addOption("--add-header", "Cookie:$it") }
                headers.origin?.let { addOption("--add-header", "Origin:$it") }
                headers.custom.forEach { addOption("--add-header", "${it.key}:${it.value}") }
            }

            val speedRegex = Regex("(?i)([0-9.]+)\\s*(K|M|G)?i?B/s")
            YoutubeDL.getInstance().execute(request, procId) { progress, etaSeconds, line ->
                var speedBps = 0L
                val match = speedRegex.find(line ?: "")
                if (match != null) {
                    val value = match.groupValues[1].toFloatOrNull() ?: 0f
                    val multiplier = when (match.groupValues.getOrNull(2)?.uppercase()) {
                        "K" -> 1024L
                        "M" -> 1024L * 1024L
                        "G" -> 1024L * 1024L * 1024L
                        else -> 1L
                    }
                    speedBps = (value * multiplier).toLong()
                }
                onProgress(progress.toInt().coerceIn(0, 100), speedBps, etaSeconds.takeIf { it >= 0L })
            }

            if (expectedOutputFile.exists() && expectedOutputFile.length() > 0) {
                EngineDownloadResult.Success(expectedOutputFile.absolutePath)
            } else {
                val newest = outDir.listFiles()
                    ?.filter { it.isFile && it.length() > 0 && !it.name.endsWith(".part") && it.lastModified() >= expectedOutputFile.lastModified() - 10_000 }
                    ?.maxByOrNull { it.lastModified() }
                if (newest != null) {
                    EngineDownloadResult.Success(newest.absolutePath)
                } else {
                    EngineDownloadResult.Failure("Downloaded file not found in staging")
                }
            }
        } catch (e: Exception) {
            EngineDownloadResult.Failure(e.message ?: e.toString())
        }
    }
}
