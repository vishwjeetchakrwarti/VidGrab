package com.videodownloader.app.data.engine

import android.content.Context
import android.os.Build
import android.util.Log
import com.videodownloader.app.data.model.FetchResult
import com.videodownloader.app.data.model.RequestHeaders
import com.videodownloader.app.data.model.StreamFormat
import com.videodownloader.app.data.model.StreamKind
import com.videodownloader.app.data.model.SubtitleTrack
import com.videodownloader.app.data.model.sortAudioStreamsByPreference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.StringReader
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

internal data class N3u8CliProgress(
    val percent: Int,
    val speedBps: Long,
    val etaSec: Long? = null,
)

/**
 * Wraps N_m3u8DL-RE's Bionic-linked binary (bundled in jniLibs or staged in engines/nm3u8dlre/current),
 * with a pure-Kotlin HLS/DASH manifest parser fallback for architectures or environments where
 * executing the ARM64 binary isn't supported. Also extracts child variant manifest URLs for
 * MediaDetector master-manifest deduplication (§3.3 rule 5, §3.5).
 */
class N3u8DlEngine(private val appContext: Context) {

    private val bundledBinaryPath: String
        get() = File(appContext.applicationInfo.nativeLibraryDir, "libnm3u8dlre.so").absolutePath

    private val bundledFfmpegPath: String
        get() = File(appContext.applicationInfo.nativeLibraryDir, "libffmpeg.so").absolutePath

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    companion object {
        private val ANSI_REGEX = Regex("""\u001B\[[0-9;?]*[A-Za-z]""")
        private val PCT_REGEX = Regex("""(\d{1,3}(?:\.\d+)?)\s*%""")
        private val SIZE_RATIO_REGEX = Regex("""(?i)(\d+(?:\.\d+)?)\s*(K|M|G)?i?B\s*/\s*(\d+(?:\.\d+)?)\s*(K|M|G)?i?B""")
        private val SEG_RATIO_REGEX = Regex("""\b(\d+)\s*/\s*(\d+)\b""")
        private val SPEED_REGEX = Regex("""(?i)(\d+(?:\.\d+)?)\s*(K|M|G)?i?B(?:/s|ps)\b""")
        private val ETA_HMS_REGEX = Regex("""\b(\d{1,2}):(\d{2}):(\d{2})\b""")
        private val ETA_MS_REGEX = Regex("""(?<!:)\b(\d{1,2}):(\d{2})\b(?!:)""")
        private val liveStreamUrls = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

        private fun unitScale(prefix: String?): Double = when (prefix?.uppercase()) {
            "K" -> 1024.0
            "M" -> 1024.0 * 1024.0
            "G" -> 1024.0 * 1024.0 * 1024.0
            else -> 1.0
        }

        internal fun parseCliProgressLine(rawLine: String): N3u8CliProgress? {
            val clean = rawLine.replace(ANSI_REGEX, " ").trim()
            if (clean.isEmpty()) return null
            val hasMediaMarker = clean.contains('%') ||
                SPEED_REGEX.containsMatchIn(clean) ||
                SIZE_RATIO_REGEX.containsMatchIn(clean)
            if (!hasMediaMarker) return null

            var percent: Int? = PCT_REGEX.find(clean)?.groupValues?.get(1)?.toDoubleOrNull()
                ?.roundToInt()?.coerceIn(0, 100)

            if (percent == null) {
                SIZE_RATIO_REGEX.find(clean)?.let { m ->
                    val done = (m.groupValues[1].toDoubleOrNull() ?: 0.0) * unitScale(m.groupValues[2])
                    val total = (m.groupValues[3].toDoubleOrNull() ?: 0.0) * unitScale(m.groupValues[4])
                    if (total > 0.0) {
                        percent = ((done * 100.0) / total).roundToInt().coerceIn(0, 100)
                    }
                }
            }

            if (percent == null && (clean.contains("Vid", true) || clean.contains("Aud", true) || clean.contains('/'))) {
                val segMatches = SEG_RATIO_REGEX.findAll(clean).toList()
                val segMatch = segMatches.lastOrNull()
                if (segMatch != null) {
                    val done = segMatch.groupValues[1].toLongOrNull() ?: 0L
                    val total = segMatch.groupValues[2].toLongOrNull() ?: 0L
                    if (total in 1L..100_000L && done <= total) {
                        percent = ((done * 100L) / total).toInt().coerceIn(0, 100)
                    }
                }
            }

            val finalPct = percent ?: return null
            val speedBps = SPEED_REGEX.find(clean)?.let { m ->
                val value = m.groupValues[1].toDoubleOrNull() ?: 0.0
                (value * unitScale(m.groupValues[2])).toLong()
            } ?: 0L

            val tailForEta = if (clean.contains('%')) {
                clean.substringAfterLast('%')
            } else {
                clean.replace(Regex("""\b\d{2}:\d{2}:\d{2}\.\d+\b"""), " ")
            }
            val etaSec = ETA_HMS_REGEX.findAll(tailForEta).lastOrNull()?.let { m ->
                val h = m.groupValues[1].toLongOrNull() ?: 0L
                val min = m.groupValues[2].toLongOrNull() ?: 0L
                val s = m.groupValues[3].toLongOrNull() ?: 0L
                h * 3600L + min * 60L + s
            } ?: ETA_MS_REGEX.findAll(tailForEta).lastOrNull()?.let { m ->
                val min = m.groupValues[1].toLongOrNull() ?: 0L
                val s = m.groupValues[2].toLongOrNull() ?: 0L
                min * 60L + s
            }

            return N3u8CliProgress(percent = finalPct, speedBps = speedBps, etaSec = etaSec)
        }
    }

    /** Resolves active binary path and whether /system/bin/linker64 wrapper is required (§8.1 exec probe). */
    fun resolveExecutable(): Pair<String, Boolean> {
        val stagedDir = File(appContext.filesDir, "engines/nm3u8dlre/current")
        val stagedBin = File(stagedDir, "N_m3u8DL-RE")
        val probeFlag = File(stagedDir, "probe_mode")
        if (stagedBin.exists() && stagedBin.length() > 0 && probeFlag.exists()) {
            val mode = runCatching { probeFlag.readText().trim() }.getOrDefault("")
            if (mode == "linker64") return stagedBin.absolutePath to true
            if (mode == "direct") return stagedBin.absolutePath to false
        }
        return bundledBinaryPath to false
    }

    private fun buildCommand(args: List<String>, binPath: String, useLinker: Boolean): List<String> {
        return if (useLinker) {
            listOf("/system/bin/linker64", binPath) + args
        } else {
            listOf(binPath) + args
        }
    }

    suspend fun probeManifest(url: String, headers: RequestHeaders): RouteResult = withContext(Dispatchers.IO) {
        if (!isHttpUrl(url)) {
            return@withContext RouteResult.ExtractorError("Unsupported manifest URL scheme")
        }
        val (binPath, useLinker) = resolveExecutable()

        // Fetch raw manifest text to check DRM, extract child variant URLs (§3.5), and provide Kotlin parser fallback
        val parsedManifest = parseManifestDirect(url, headers)
        if (parsedManifest?.error is RouteResult.PermanentError) {
            return@withContext parsedManifest.error
        }
        val directRes = parsedManifest?.result
        if (directRes != null && (directRes.mixStreams.isNotEmpty() || directRes.videoOnlyStreams.isNotEmpty() || directRes.audioOnlyStreams.isNotEmpty())) {
            return@withContext RouteResult.Fetched(directRes)
        }

        // Try native binary only when available and not blocked by binfmt_misc ARM translation
        val binaryResult = if (File(binPath).exists() && !FfmpegRemuxer.isRunningTranslatedArm(appContext)) {
            runCatching {
                val args = mutableListOf(
                    url,
                    "--auto-select",
                    "--skip-download",
                    "--no-log",
                    "--ffmpeg-binary-path", bundledFfmpegPath,
                )
                headers.toHeaderMap().forEach { (k, v) -> args += listOf("-H", "$k: $v") }
                val pb = ProcessBuilder(buildCommand(args, binPath, useLinker))
                    .directory(appContext.cacheDir)
                    .redirectErrorStream(true)
                FfmpegRemuxer.configureFfmpegEnv(appContext, pb)
                val process = pb.start()
                val output = process.inputStream.bufferedReader().readText()
                val exitCode = process.waitFor()
                exitCode to output
            }
        } else {
            Result.failure(IllegalStateException("Native N_m3u8DL-RE binary unavailable for current ABI"))
        }

        if (binaryResult.isSuccess) {
            val (exitCode, output) = binaryResult.getOrThrow()
            if (exitCode == 0) {
                val parsedCli = parseCliProbeOutput(url, headers, output, parsedManifest?.childUrls.orEmpty())
                if (parsedCli != null) return@withContext RouteResult.Fetched(parsedCli)
            } else {
                Log.w("N3u8DlEngine", "CLI probe failed with code $exitCode")
            }
        }

        // If native binary couldn't run or parsed empty, use the HTTP manifest parser result
        if (parsedManifest != null) {
            if (parsedManifest.result != null) {
                return@withContext RouteResult.Fetched(parsedManifest.result)
            }
            if (parsedManifest.error != null) {
                return@withContext parsedManifest.error
            }
        }

        val errMsg = binaryResult.exceptionOrNull()?.message
            ?: binaryResult.getOrNull()?.let { "N_m3u8DL-RE exited with code ${it.first}" }
            ?: "Failed to parse manifest"
        RouteResult.ExtractorError(errMsg)
    }

    private fun parseCliProbeOutput(
        url: String,
        headers: RequestHeaders,
        output: String,
        childUrls: List<String>,
    ): FetchResult? {
        val videoOnly = mutableListOf<StreamFormat>()
        val audioOnly = mutableListOf<StreamFormat>()
        val subtitles = mutableListOf<SubtitleTrack>()

        val vidRegex = Regex("(?i)(?:vid).*\\b(\\d+)x(\\d+)\\b")
        val resRegex = Regex("\\b(\\d+)x(\\d+)\\b")
        val kbpsRegex = Regex("(?i)\\b(\\d+(?:\\.\\d+)?\\s*(?:k|M)bps)\\b")

        var streamIndex = 0
        // N_m3u8DL-RE can concatenate ANSI-stripped log lines without newlines when stdout is redirected
        val logLines = output.split(Regex("""\r?\n|(?=\d{2}:\d{2}:\d{2}\.\d{3}\s+(?:INFO|WARN|ERROR)\s*:)"""))
        logLines.forEach { line ->
            val trLine = line.trim()
            if (trLine.isEmpty()) return@forEach

            if (vidRegex.containsMatchIn(trLine) || (trLine.contains("Vid") && resRegex.containsMatchIn(trLine))) {
                val match = resRegex.find(trLine)
                val height = match?.groupValues?.get(2)?.toIntOrNull() ?: 0
                val kbpsMatch = kbpsRegex.find(trLine)?.groupValues?.get(1)?.replace(" ", "")
                val bitrate = parseBitrateToBps(kbpsMatch)
                videoOnly.add(
                    StreamFormat(
                        id = "vid_${streamIndex++}",
                        kind = StreamKind.VIDEO_ONLY,
                        qualityLabel = if (height >= 2160) "4K" else if (height > 0) "${height}p" else (match?.value ?: "Video"),
                        codec = "H.264",
                        container = "mp4",
                        estimatedSizeBytes = null,
                        effectiveResolutionPx = height,
                        bitrateBps = bitrate,
                        directUrl = url,
                        isAdaptiveManifest = true
                    )
                )
            } else if (trLine.contains("Aud") || (kbpsRegex.containsMatchIn(trLine) && !trLine.contains("Selected"))) {
                val match = kbpsRegex.find(trLine)
                val kbpsStr = match?.groupValues?.get(1)?.replace(" ", "")
                val bitrate = parseBitrateToBps(kbpsStr)
                audioOnly.add(
                    StreamFormat(
                        id = "aud_${streamIndex++}",
                        kind = StreamKind.AUDIO_ONLY,
                        qualityLabel = kbpsStr ?: "Audio",
                        codec = "AAC",
                        container = "m4a",
                        estimatedSizeBytes = null,
                        effectiveResolutionPx = 0,
                        bitrateBps = bitrate,
                        directUrl = url,
                        isAdaptiveManifest = true
                    )
                )
            } else if (trLine.contains("Sub") && !trLine.contains("subtitle streams", ignoreCase = true)) {
                subtitles.add(
                    SubtitleTrack(
                        languageCode = "und",
                        languageLabel = trLine.split("\\s+".toRegex()).lastOrNull() ?: "Subtitle",
                        isAutoGenerated = false,
                        url = url
                    )
                )
            }
        }

        if (videoOnly.isEmpty() && audioOnly.isEmpty() && subtitles.isEmpty()) return null
        return FetchResult(
            sourceUrl = url,
            pageTitle = null,
            thumbnailUrl = null,
            mixStreams = emptyList(),
            videoOnlyStreams = videoOnly.sortedByDescending { it.effectiveResolutionPx },
            audioOnlyStreams = audioOnly.sortedByDescending { it.bitrateBps },
            subtitles = subtitles,
            headers = headers,
            rawStreamCount = videoOnly.size + audioOnly.size + subtitles.size,
            childManifestUrls = childUrls,
        )
    }

    private data class ManifestParseOutcome(
        val result: FetchResult? = null,
        val error: RouteResult? = null,
        val childUrls: List<String> = emptyList(),
    )

    private fun parseManifestDirect(url: String, headers: RequestHeaders): ManifestParseOutcome? {
        return try {
            val reqBuilder = Request.Builder().url(url)
            headers.toHeaderMap().forEach { (k, v) -> reqBuilder.header(k, v) }
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 403 || resp.code == 410) {
                    return ManifestParseOutcome(error = RouteResult.ExpiredLink("HTTP ${resp.code}: ${resp.message}"))
                }
                if (!resp.isSuccessful) {
                    return ManifestParseOutcome(error = RouteResult.ExtractorError("HTTP ${resp.code}: ${resp.message}"))
                }
                val body = resp.body?.string().orEmpty()
                if (body.isBlank()) {
                    return ManifestParseOutcome(error = RouteResult.EmptyFormatList)
                }

                if (body.contains("#EXTM3U")) {
                    parseHlsPlaylist(url, headers, body)
                } else if (body.contains("<MPD", ignoreCase = true)) {
                    parseDashMpd(url, headers, body)
                } else {
                    ManifestParseOutcome(error = RouteResult.EmptyFormatList)
                }
            }
        } catch (e: Exception) {
            ManifestParseOutcome(error = RouteResult.ExtractorError(e.message ?: "Manifest request failed"))
        }
    }

    private fun parseHlsPlaylist(rootUrl: String, headers: RequestHeaders, body: String): ManifestParseOutcome {
        val lines = body.lines().map { it.trim() }
        val childUrls = mutableListOf<String>()
        val mix = mutableListOf<StreamFormat>()
        val videoOnly = mutableListOf<StreamFormat>()
        val audioOnly = mutableListOf<StreamFormat>()
        val subtitles = mutableListOf<SubtitleTrack>()

        val audioGroupHasUri = mutableSetOf<String>()
        lines.forEach { line ->
            if (line.startsWith("#EXT-X-MEDIA:")) {
                val type = extractAttr(line, "TYPE")
                val groupId = extractAttr(line, "GROUP-ID")
                val uri = extractAttr(line, "URI")
                val rawName = extractAttr(line, "NAME")
                val lang = extractAttr(line, "LANGUAGE") ?: "und"
                val channels = extractAttr(line, "CHANNELS")?.trim()
                val isDefault = extractAttr(line, "DEFAULT").equals("YES", true)
                val absUri = uri?.let { resolveRelativeUrl(rootUrl, it) }
                if (absUri != null) childUrls += absUri

                val uriKbps = uri?.let {
                    Regex("""(?:^|[-_])0*(\d{2,4})k(?:[-_.]|$)""", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1)?.toIntOrNull()
                }
                val effKbps = uriKbps ?: 128
                val isGenericStreamName = rawName.isNullOrBlank() ||
                    Regex("""^(?:stream|audio)[_-]?\d+$""", RegexOption.IGNORE_CASE).matches(rawName.trim())
                val localeName = if (lang != "und") {
                    java.util.Locale.forLanguageTag(lang)
                        .getDisplayLanguage(java.util.Locale.ENGLISH)
                        .takeIf { it.isNotBlank() && !it.equals(lang, ignoreCase = true) }
                        ?: lang.uppercase()
                } else null
                val baseLangLabel = when {
                    localeName != null && !isGenericStreamName && !localeName.equals(rawName, true) ->
                        "$localeName · $rawName"
                    localeName != null -> localeName
                    !rawName.isNullOrBlank() -> rawName
                    else -> "Track ${audioOnly.size + 1}"
                }
                val labelTags = buildList {
                    if (isDefault) add("Original")
                    if (!channels.isNullOrBlank() && channels != "2") add("${channels}ch")
                }
                val displayLangLabel = if (labelTags.isEmpty()) baseLangLabel else "$baseLangLabel (${labelTags.joinToString(", ")})"
                val subtitleLabel = rawName?.takeIf { !isGenericStreamName } ?: localeName ?: lang

                val rawId = "hls_aud_${audioOnly.size}"
                var audId = rawId
                var dup = 1
                while (audioOnly.any { it.id == audId }) audId = "${rawId}_${dup++}"
                if (type.equals("AUDIO", true) && absUri != null) {
                    if (!groupId.isNullOrBlank()) audioGroupHasUri += groupId
                    audioOnly += StreamFormat(
                        id = audId,
                        kind = StreamKind.AUDIO_ONLY,
                        qualityLabel = "$effKbps kbps",
                        codec = "AAC",
                        container = "m4a",
                        estimatedSizeBytes = null,
                        languageTag = lang,
                        languageLabel = displayLangLabel,
                        isDefaultLanguage = isDefault,
                        bitrateBps = effKbps * 1000L,
                        directUrl = absUri,
                        isAdaptiveManifest = true,
                    )
                } else if (type.equals("SUBTITLES", true) && absUri != null) {
                    subtitles += SubtitleTrack(
                        languageCode = lang,
                        languageLabel = subtitleLabel,
                        isAutoGenerated = false,
                        url = absUri,
                    )
                }
            }
        }

        val isPlaylistLive = (body.contains("#EXTINF:") && !body.contains("#EXT-X-ENDLIST")) ||
            rootUrl.contains("/live", ignoreCase = true)
        if (isPlaylistLive) liveStreamUrls.add(rootUrl)

        var idx = 0
        while (idx < lines.size) {
            val line = lines[idx]
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val nextUrlLine = lines.drop(idx + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                val absUri = nextUrlLine?.let { resolveRelativeUrl(rootUrl, it) }
                if (absUri != null) {
                    childUrls += absUri
                    if (isPlaylistLive) liveStreamUrls.add(absUri)
                }

                val resAttr = extractAttr(line, "RESOLUTION")
                val height = resAttr?.substringAfter('x')?.toIntOrNull() ?: 0
                val bw = extractAttr(line, "BANDWIDTH")?.toLongOrNull() ?: 0L
                val codecs = extractAttr(line, "CODECS").orEmpty()
                val audioGroupId = extractAttr(line, "AUDIO")
                val hasSeparateAudioGroup = audioGroupId != null && audioGroupId in audioGroupHasUri
                val looksAudioLessCodec = codecs.isNotEmpty() && !codecs.contains("mp4a", true) &&
                    !codecs.contains("opus", true) && !codecs.contains("ac-3", true) &&
                    !codecs.contains("ec-3", true)
                val isVideoOnly = hasSeparateAudioGroup || (audioGroupHasUri.isNotEmpty() && looksAudioLessCodec)

                val baseVidId = "hls_vid_${mix.size + videoOnly.size}"
                var vidId = baseVidId
                var vDup = 1
                while (mix.any { it.id == vidId } || videoOnly.any { it.id == vidId } || audioOnly.any { it.id == vidId }) {
                    vidId = "${baseVidId}_${vDup++}"
                }

                val fmt = StreamFormat(
                    id = vidId,
                    kind = if (isVideoOnly) StreamKind.VIDEO_ONLY else StreamKind.MIX,
                    qualityLabel = if (height >= 2160) "4K" else if (height > 0) "${height}p" else if (bw > 0) "${bw / 1000} kbps" else "HLS",
                    codec = if (codecs.isNotBlank()) codecs else "H.264",
                    container = "mp4",
                    estimatedSizeBytes = null,
                    effectiveResolutionPx = height,
                    bitrateBps = bw,
                    directUrl = absUri ?: rootUrl,
                    isAdaptiveManifest = true,
                )
                if (fmt.kind == StreamKind.MIX) {
                    mix += fmt
                } else {
                    videoOnly += fmt
                }
            }
            idx++
        }

        // Media playlist directly (no master variants)
        if (mix.isEmpty() && videoOnly.isEmpty() && audioOnly.isEmpty() && body.contains("#EXTINF:")) {
            mix += StreamFormat(
                id = "hls_media",
                kind = StreamKind.MIX,
                qualityLabel = "HLS",
                codec = "H.264 · AAC",
                container = "mp4",
                estimatedSizeBytes = null,
                directUrl = rootUrl,
                isAdaptiveManifest = true,
            )
        }

        if (mix.isEmpty() && videoOnly.isEmpty() && audioOnly.isEmpty() && subtitles.isEmpty()) {
            return ManifestParseOutcome(error = RouteResult.EmptyFormatList, childUrls = childUrls)
        }

        val normalizedAudio = if (audioOnly.isNotEmpty() && audioOnly.none { it.isDefaultLanguage }) {
            audioOnly.map { it.copy(isDefaultLanguage = true) }
        } else {
            audioOnly
        }

        val rawCount = mix.size + videoOnly.size + normalizedAudio.size + subtitles.size
        return ManifestParseOutcome(
            result = FetchResult(
                sourceUrl = rootUrl,
                pageTitle = null,
                thumbnailUrl = null,
                mixStreams = mix.sortedByDescending { it.effectiveResolutionPx },
                videoOnlyStreams = videoOnly.sortedByDescending { it.effectiveResolutionPx },
                audioOnlyStreams = sortAudioStreamsByPreference(normalizedAudio),
                subtitles = subtitles,
                headers = headers,
                rawStreamCount = rawCount,
                childManifestUrls = childUrls.distinct(),
            ),
            childUrls = childUrls.distinct(),
        )
    }

    private fun parseDashMpd(rootUrl: String, headers: RequestHeaders, body: String): ManifestParseOutcome {
        val videoOnly = mutableListOf<StreamFormat>()
        val audioOnly = mutableListOf<StreamFormat>()
        val childUrls = mutableListOf<String>()

        if (body.contains("type=\"dynamic\"", ignoreCase = true) || rootUrl.contains("/live", ignoreCase = true)) {
            liveStreamUrls.add(rootUrl)
        }
        runCatching {
            val factory = XmlPullParserFactory.newInstance()
            val parser = factory.newPullParser()
            parser.setInput(StringReader(body))
            var currentMime = ""
            var currentLang = "und"
            var currentCodecs = ""
            while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG) {
                    when (parser.name) {
                        "AdaptationSet" -> {
                            currentMime = parser.getAttributeValue(null, "mimeType").orEmpty()
                            currentLang = parser.getAttributeValue(null, "lang") ?: "und"
                            currentCodecs = parser.getAttributeValue(null, "codecs").orEmpty()
                        }
                        "Representation" -> {
                            val mime = parser.getAttributeValue(null, "mimeType") ?: currentMime
                            val bw = parser.getAttributeValue(null, "bandwidth")?.toLongOrNull() ?: 0L
                            val height = parser.getAttributeValue(null, "height")?.toIntOrNull() ?: 0
                            val codecs = parser.getAttributeValue(null, "codecs") ?: currentCodecs
                            val rawId = (parser.getAttributeValue(null, "id") ?: "rep_${videoOnly.size + audioOnly.size}")
                                .replace(Regex("[^a-zA-Z0-9._-]"), "_")
                                .ifBlank { "rep_${videoOnly.size + audioOnly.size}" }
                            var id = rawId
                            var dupSeq = 1
                            while (videoOnly.any { it.id == id } || audioOnly.any { it.id == id }) {
                                id = "${rawId}_${dupSeq++}"
                            }
                            if (mime.startsWith("audio/") || (height == 0 && (codecs.contains("mp4a") || codecs.contains("opus")))) {
                                val kbps = if (bw > 0) (bw / 1000L).toInt() else 128
                                val langLabel = if (currentLang != "und") {
                                    java.util.Locale.forLanguageTag(currentLang)
                                        .getDisplayLanguage(java.util.Locale.ENGLISH)
                                        .takeIf { it.isNotBlank() && !it.equals(currentLang, ignoreCase = true) }
                                        ?: currentLang.uppercase()
                                } else null
                                audioOnly += StreamFormat(
                                    id = id,
                                    kind = StreamKind.AUDIO_ONLY,
                                    qualityLabel = "${kbps} kbps",
                                    codec = codecs.ifBlank { "AAC" },
                                    container = if (codecs.contains("opus")) "webm" else "m4a",
                                    estimatedSizeBytes = null,
                                    languageTag = currentLang,
                                    languageLabel = langLabel,
                                    isDefaultLanguage = true,
                                    bitrateBps = bw,
                                    directUrl = rootUrl,
                                    isAdaptiveManifest = true,
                                )
                            } else {
                                videoOnly += StreamFormat(
                                    id = id,
                                    kind = StreamKind.VIDEO_ONLY,
                                    qualityLabel = if (height >= 2160) "4K" else if (height > 0) "${height}p" else "${bw / 1000} kbps",
                                    codec = codecs.ifBlank { "H.264" },
                                    container = "mp4",
                                    estimatedSizeBytes = null,
                                    effectiveResolutionPx = height,
                                    bitrateBps = bw,
                                    directUrl = rootUrl,
                                    isAdaptiveManifest = true,
                                )
                            }
                        }
                        "BaseURL" -> {
                            val text = parser.nextText().trim()
                            if (text.isNotEmpty() && !text.startsWith("http")) {
                                childUrls += resolveRelativeUrl(rootUrl, text)
                            } else if (text.startsWith("http")) {
                                childUrls += text
                            }
                        }
                    }
                }
                parser.next()
            }
        }

        val hasDrmMarkers = body.contains("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed", ignoreCase = true) ||
            body.contains("9a04f079-9840-4286-ab92-e65be0885f95", ignoreCase = true) ||
            body.contains("urn:mpeg:dash:mp4protection:2011", ignoreCase = true) ||
            (body.contains("<ContentProtection", ignoreCase = true) && !body.contains("e2719d58-a985-b3c9-781a-b030af78d30e", ignoreCase = true))

        if (hasDrmMarkers) {
            return ManifestParseOutcome(
                error = RouteResult.PermanentError("This stream is DRM-protected and can't be downloaded"),
                childUrls = childUrls.distinct(),
            )
        }

        if (videoOnly.isEmpty() && audioOnly.isEmpty()) {
            return ManifestParseOutcome(error = RouteResult.EmptyFormatList, childUrls = childUrls)
        }

        val rawCount = videoOnly.size + audioOnly.size
        return ManifestParseOutcome(
            result = FetchResult(
                sourceUrl = rootUrl,
                pageTitle = null,
                thumbnailUrl = null,
                mixStreams = emptyList(),
                videoOnlyStreams = videoOnly.sortedByDescending { it.effectiveResolutionPx },
                audioOnlyStreams = sortAudioStreamsByPreference(audioOnly),
                subtitles = emptyList(),
                headers = headers,
                rawStreamCount = rawCount,
                childManifestUrls = childUrls.distinct(),
            ),
            childUrls = childUrls.distinct(),
        )
    }

    private fun extractAttr(line: String, attr: String): String? {
        val quoted = Regex("""$attr="([^"]*)"""").find(line)?.groupValues?.get(1)
        if (quoted != null) return quoted
        return Regex("""$attr=([^,\s]+)""").find(line)?.groupValues?.get(1)
    }

    private fun resolveRelativeUrl(baseUrl: String, rel: String): String {
        return runCatching { URI(baseUrl).resolve(rel).toString() }.getOrDefault(rel)
    }

    private fun parseBitrateToBps(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        val m = Regex("(?i)(\\d+(?:\\.\\d+)?)(k|M)bps").find(raw) ?: return 0L
        val num = m.groupValues[1].toDoubleOrNull() ?: return 0L
        return if (m.groupValues[2].equals("M", true)) (num * 1_000_000.0).toLong() else (num * 1_000.0).toLong()
    }

    suspend fun download(
        stream: StreamFormat,
        headers: RequestHeaders,
        outputDir: String,
        threadCount: Int,
        onProgress: (percent: Int, speedBps: Long, etaSec: Long?) -> Unit,
    ): EngineDownloadResult = withContext(Dispatchers.IO) {
        if (!isHttpUrl(stream.directUrl)) {
            return@withContext EngineDownloadResult.Failure("Unsupported URL: ${stream.directUrl.take(40)}")
        }
        val safeSaveName = stream.id.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "stream" }
        try {
            val outDirFile = File(outputDir).apply { mkdirs() }
            val (binPath, useLinker) = resolveExecutable()
            if (!File(binPath).exists() || FfmpegRemuxer.isRunningTranslatedArm(appContext)) {
                return@withContext downloadManifestKotlin(stream, safeSaveName, headers, outputDir, onProgress)
            }
            val args = mutableListOf(
                stream.directUrl,
                "--thread-count", threadCount.coerceIn(1, 32).toString(),
                "--save-dir", outputDir,
                "--save-name", safeSaveName,
                "--tmp-dir", outputDir,
                "--no-log",
                "--force-ansi-console",
                "--no-ansi-color",
                "--ffmpeg-binary-path", bundledFfmpegPath,
                "--auto-select",
            )
            if (stream.directUrl in liveStreamUrls || stream.directUrl.contains("/live", ignoreCase = true)) {
                args += listOf("--live-record-limit", "00:00:25")
            }
            if (FfmpegRemuxer.isX86Host()) {
                args += "--binary-merge"
            }
            headers.toHeaderMap().forEach { (k, v) -> args += listOf("-H", "$k: $v") }

            val pb = ProcessBuilder(buildCommand(args, binPath, useLinker))
                .directory(outDirFile)
                .redirectErrorStream(true)
            FfmpegRemuxer.configureFfmpegEnv(appContext, pb)
            val process = pb.start()
            onProgress(0, 0L, null)
            InputStreamReader(process.inputStream).use { reader ->
                val sb = StringBuilder()
                var lastReportedPct = -1
                var lastReportMs = 0L
                var vidPct: Int? = null
                var audPct: Int? = null

                fun flushCliBuffer() {
                    if (sb.isEmpty()) return
                    val line = sb.toString()
                    sb.setLength(0)
                    val parsed = parseCliProgressLine(line) ?: return
                    val adjustedPct = when {
                        Regex("""\bVid\b""", RegexOption.IGNORE_CASE).containsMatchIn(line) -> {
                            vidPct = parsed.percent
                            if (audPct != null) ((parsed.percent * 80 + audPct!! * 20) / 100) else parsed.percent
                        }
                        Regex("""\bAud\b""", RegexOption.IGNORE_CASE).containsMatchIn(line) -> {
                            audPct = parsed.percent
                            if (vidPct != null) ((vidPct!! * 80 + parsed.percent * 20) / 100) else parsed.percent
                        }
                        else -> parsed.percent
                    }.coerceIn(0, 100)
                    val now = System.currentTimeMillis()
                    val firstPositive = lastReportedPct <= 0 && adjustedPct > 0
                    if (firstPositive || adjustedPct != lastReportedPct || now - lastReportMs >= 200L) {
                        lastReportedPct = maxOf(lastReportedPct, adjustedPct)
                        lastReportMs = now
                        onProgress(adjustedPct, parsed.speedBps, parsed.etaSec)
                    }
                }

                while (true) {
                    val ch = reader.read()
                    if (ch == -1) break
                    when {
                        ch == '\r'.code || ch == '\n'.code -> flushCliBuffer()
                        ch == 0x1B -> {
                            // Consume ANSI CSI sequence; flush row on cursor/erase commands, strip SGR color codes
                            val next = reader.read()
                            if (next == -1) break
                            if (next == '['.code) {
                                var finalCh = -1
                                while (true) {
                                    val c = reader.read()
                                    if (c == -1) break
                                    if (c in 0x40..0x7E) {
                                        finalCh = c
                                        break
                                    }
                                }
                                if (finalCh in intArrayOf('A'.code, 'B'.code, 'C'.code, 'D'.code, 'E'.code, 'F'.code, 'G'.code, 'H'.code, 'J'.code, 'K'.code)) {
                                    flushCliBuffer()
                                }
                            } else if (next == ']'.code) {
                                while (true) {
                                    val c = reader.read()
                                    if (c == -1 || c == 0x07) break
                                }
                            }
                        }
                        ch >= 0x20 -> {
                            sb.append(ch.toChar())
                            if (sb.length >= 2048) {
                                flushCliBuffer()
                            }
                        }
                    }
                }
                flushCliBuffer()
            }
            val exitCode = process.waitFor()
            if (exitCode == 0) {
                val outFiles = outDirFile.listFiles { _, name ->
                    name.startsWith(safeSaveName) &&
                        !name.endsWith(".part", true) &&
                        !name.endsWith(".seg", true) &&
                        !name.endsWith(".json", true) &&
                        !name.startsWith(".hls_segs_") &&
                        !name.startsWith(".dash_segs_")
                }
                val actualOutFile = outFiles?.maxByOrNull { it.lastModified() }
                if (actualOutFile != null && actualOutFile.length() > 0L) {
                    return@withContext EngineDownloadResult.Success(actualOutFile.absolutePath)
                }
            }
            Log.w("N3u8DlEngine", "N_m3u8DL-RE CLI exited with code $exitCode; using Kotlin manifest downloader")
            downloadManifestKotlin(stream, safeSaveName, headers, outputDir, onProgress)
        } catch (e: Exception) {
            Log.w("N3u8DlEngine", "N_m3u8DL-RE CLI failed (${e.message}); using Kotlin manifest downloader")
            downloadManifestKotlin(stream, safeSaveName, headers, outputDir, onProgress)
        }
    }

    private fun downloadManifestKotlin(
        stream: StreamFormat,
        safeSaveName: String,
        headers: RequestHeaders,
        outputDir: String,
        onProgress: (percent: Int, speedBps: Long, etaSec: Long?) -> Unit,
    ): EngineDownloadResult {
        return try {
            val req = Request.Builder().url(stream.directUrl).apply {
                headers.toHeaderMap().forEach { (k, v) -> header(k, v) }
            }.build()
            val (code, contentType, body) = httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val msg = if (resp.code == 403) "HTTP 403: Forbidden" else if (resp.code == 410) "HTTP 410: Gone" else "HTTP ${resp.code}"
                    return EngineDownloadResult.Failure(msg)
                }
                Triple(
                    resp.code,
                    resp.header("Content-Type").orEmpty().lowercase(),
                    resp.body?.string().orEmpty(),
                )
            }
            if (code !in 200..299 || body.isBlank()) {
                return EngineDownloadResult.Failure("Failed to fetch stream manifest")
            }

            if (body.contains("#EXTM3U") || contentType.contains("mpegurl")) {
                downloadHlsKotlin(stream, safeSaveName, headers, outputDir, body, onProgress)
            } else if (body.contains("<MPD", ignoreCase = true) || contentType.contains("dash+xml")) {
                downloadDashKotlin(stream, safeSaveName, headers, outputDir, body, onProgress)
            } else {
                // Direct media URL (non-manifest)
                val ext = stream.container.ifBlank { "mp4" }
                val dest = File(outputDir, "$safeSaveName.$ext")
                downloadSingleHttpFileResumable(stream.directUrl, headers, dest, onProgress)
            }
        } catch (e: Exception) {
            Log.e("N3u8DlEngine", "Kotlin manifest download failed for ${stream.directUrl}", e)
            EngineDownloadResult.Failure(e.message ?: e.toString())
        }
    }

    private fun downloadDashKotlin(
        stream: StreamFormat,
        safeSaveName: String,
        headers: RequestHeaders,
        outputDir: String,
        mpdXml: String,
        onProgress: (percent: Int, speedBps: Long, etaSec: Long?) -> Unit,
    ): EngineDownloadResult {
        val hasDrm = mpdXml.contains("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed", ignoreCase = true) ||
            mpdXml.contains("9a04f079-9840-4286-ab92-e65be0885f95", ignoreCase = true) ||
            mpdXml.contains("urn:mpeg:dash:mp4protection:2011", ignoreCase = true) ||
            (mpdXml.contains("<ContentProtection", ignoreCase = true) && !mpdXml.contains("e2719d58-a985-b3c9-781a-b030af78d30e", ignoreCase = true))
        if (hasDrm) {
            return EngineDownloadResult.Failure("This stream is DRM-protected and can't be downloaded")
        }

        data class RepCandidate(
            val id: String,
            val mime: String,
            val height: Int,
            val bandwidth: Long,
            val baseUrl: String?,
            val segmentSpecs: List<SegmentSpec>,
        )

        val candidates = mutableListOf<RepCandidate>()
        val usedIds = mutableSetOf<String>()
        var mpdBaseUrl: String? = null
        var periodBaseUrl: String? = null
        var adaptBaseUrl: String? = null
        var currentMime = ""
        var currentInitTpl: String? = null
        var currentMediaTpl: String? = null
        var currentStartNum = 1L
        var currentTimescale = 1L
        var currentSegDuration = 0L
        val mpdDurSec = parseIsoDurationSec(Regex("""mediaPresentationDuration="([^"]+)"""").find(mpdXml)?.groupValues?.get(1))
        var periodDurSec = mpdDurSec
        val isDynamic = mpdXml.contains("type=\"dynamic\"", ignoreCase = true)
        val availStartMs = parseIsoTimestampMs(Regex("""availabilityStartTime="([^"]+)"""").find(mpdXml)?.groupValues?.get(1))

        var insideRep = false
        var insideAdapt = false
        var insidePeriod = false
        var repRawId = ""
        var repMime = ""
        var repHeight = 0
        var repBw = 0L
        var repBaseUrl: String? = null
        var repInitTpl: String? = null
        var repMediaTpl: String? = null
        var repStartNum = 1L
        var repTimescale = 1L
        var repSegDuration = 0L
        val repSegmentListUrls = mutableListOf<String>()
        val timelineSegmentTimes = mutableListOf<Pair<Long, Long>>() // (startT, d)
        var lastTimeT = 0L
        var totalIndex = 0

        runCatching {
            val factory = XmlPullParserFactory.newInstance()
            val parser = factory.newPullParser()
            parser.setInput(StringReader(mpdXml))
            while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                when (parser.eventType) {
                    XmlPullParser.START_TAG -> when (parser.name) {
                        "Period" -> {
                            insidePeriod = true
                            periodBaseUrl = null
                            val pDur = parseIsoDurationSec(parser.getAttributeValue(null, "duration"))
                            periodDurSec = if (pDur > 0.0) pDur else mpdDurSec
                        }
                        "AdaptationSet" -> {
                            insideAdapt = true
                            adaptBaseUrl = null
                            currentMime = parser.getAttributeValue(null, "mimeType").orEmpty()
                            currentInitTpl = null
                            currentMediaTpl = null
                            currentStartNum = 1L
                            currentTimescale = 1L
                            currentSegDuration = 0L
                        }
                        "Representation" -> {
                            insideRep = true
                            repRawId = (parser.getAttributeValue(null, "id") ?: "rep_$totalIndex")
                                .replace(Regex("[^a-zA-Z0-9._-]"), "_")
                                .ifBlank { "rep_$totalIndex" }
                            repMime = parser.getAttributeValue(null, "mimeType") ?: currentMime
                            repHeight = parser.getAttributeValue(null, "height")?.toIntOrNull() ?: 0
                            repBw = parser.getAttributeValue(null, "bandwidth")?.toLongOrNull() ?: 0L
                            repBaseUrl = null
                            repInitTpl = currentInitTpl
                            repMediaTpl = currentMediaTpl
                            repStartNum = currentStartNum
                            repTimescale = currentTimescale
                            repSegDuration = currentSegDuration
                            repSegmentListUrls.clear()
                            timelineSegmentTimes.clear()
                            lastTimeT = 0L
                            totalIndex++
                        }
                        "BaseURL" -> {
                            val raw = parser.nextText().trim()
                            if (raw.isNotEmpty()) {
                                val resolved = resolveRelativeUrl(stream.directUrl, raw)
                                when {
                                    insideRep -> repBaseUrl = resolved
                                    insideAdapt -> adaptBaseUrl = resolved
                                    insidePeriod -> periodBaseUrl = resolved
                                    else -> mpdBaseUrl = resolved
                                }
                            }
                        }
                        "SegmentTemplate" -> {
                            val init = parser.getAttributeValue(null, "initialization")
                            val med = parser.getAttributeValue(null, "media")
                            val sn = parser.getAttributeValue(null, "startNumber")?.toLongOrNull()
                            val ts = parser.getAttributeValue(null, "timescale")?.toLongOrNull()
                            val dur = parser.getAttributeValue(null, "duration")?.toLongOrNull()
                            if (insideRep) {
                                if (init != null) repInitTpl = init
                                if (med != null) repMediaTpl = med
                                if (sn != null) repStartNum = sn
                                if (ts != null) repTimescale = ts
                                if (dur != null) repSegDuration = dur
                            } else {
                                if (init != null) currentInitTpl = init
                                if (med != null) currentMediaTpl = med
                                if (sn != null) currentStartNum = sn
                                if (ts != null) currentTimescale = ts
                                if (dur != null) currentSegDuration = dur
                            }
                        }
                        "SegmentURL" -> {
                            val med = parser.getAttributeValue(null, "media")
                            if (!med.isNullOrBlank()) {
                                val base = repBaseUrl ?: adaptBaseUrl ?: periodBaseUrl ?: mpdBaseUrl ?: stream.directUrl
                                repSegmentListUrls += resolveRelativeUrl(base, med)
                            }
                        }
                        "S" -> {
                            val t = parser.getAttributeValue(null, "t")?.toLongOrNull() ?: lastTimeT
                            val d = parser.getAttributeValue(null, "d")?.toLongOrNull() ?: 0L
                            val r = (parser.getAttributeValue(null, "r")?.toIntOrNull() ?: 0).coerceIn(0, 5000)
                            var curT = t
                            for (rep in 0..r) {
                                timelineSegmentTimes += curT to d
                                curT += d
                            }
                            lastTimeT = curT
                        }
                    }
                    XmlPullParser.END_TAG -> when (parser.name) {
                        "Representation" -> {
                            var uniqueId = repRawId
                            var seq = 1
                            while (!usedIds.add(uniqueId)) {
                                uniqueId = "${repRawId}_${seq++}"
                            }
                            val base = repBaseUrl ?: adaptBaseUrl ?: periodBaseUrl ?: mpdBaseUrl ?: stream.directUrl
                            val expandedSegs = mutableListOf<SegmentSpec>()
                            if (repSegmentListUrls.isNotEmpty()) {
                                repSegmentListUrls.filter { isHttpUrl(it) }.forEach { expandedSegs += SegmentSpec(it) }
                            } else if (!repMediaTpl.isNullOrBlank()) {
                                val expandVars = { tpl: String, num: Long, timeVal: Long ->
                                    tpl.replace("\$RepresentationID\$", repRawId)
                                        .replace("\$Bandwidth\$", repBw.toString())
                                        .replace("\$Number\$", num.toString())
                                        .replace("\$Time\$", timeVal.toString())
                                }
                                repInitTpl?.let { init ->
                                    val resolvedInit = resolveRelativeUrl(base, expandVars(init, repStartNum, 0L))
                                    if (isHttpUrl(resolvedInit)) expandedSegs += SegmentSpec(resolvedInit)
                                }
                                val effTimescale = repTimescale.coerceAtLeast(1L)
                                if (timelineSegmentTimes.isNotEmpty()) {
                                    timelineSegmentTimes.forEachIndexed { idx, (tVal, _) ->
                                        val u = resolveRelativeUrl(base, expandVars(repMediaTpl!!, repStartNum + idx, tVal))
                                        if (isHttpUrl(u)) expandedSegs += SegmentSpec(u)
                                    }
                                } else if (repSegDuration > 0L && periodDurSec > 0.0) {
                                    val segSec = repSegDuration.toDouble() / effTimescale.toDouble()
                                    val count = Math.ceil(periodDurSec / segSec).toInt().coerceIn(1, 5000)
                                    for (i in 0 until count) {
                                        val u = resolveRelativeUrl(base, expandVars(repMediaTpl!!, repStartNum + i, i.toLong() * repSegDuration))
                                        if (isHttpUrl(u)) expandedSegs += SegmentSpec(u)
                                    }
                                } else if (isDynamic && repSegDuration > 0L) {
                                    val segSec = (repSegDuration.toDouble() / effTimescale.toDouble()).coerceAtLeast(0.5)
                                    val elapsedSec = ((System.currentTimeMillis() - availStartMs).coerceAtLeast(0L)) / 1000.0
                                    val edgeNum = repStartNum + kotlin.math.floor(elapsedSec / segSec).toLong() - 2L
                                    val firstNum = maxOf(repStartNum, edgeNum - 9L)
                                    for (num in firstNum..edgeNum) {
                                        val u = resolveRelativeUrl(base, expandVars(repMediaTpl!!, num, (num - repStartNum) * repSegDuration))
                                        if (isHttpUrl(u)) expandedSegs += SegmentSpec(u)
                                    }
                                }
                            }
                            candidates += RepCandidate(
                                id = uniqueId,
                                mime = repMime,
                                height = repHeight,
                                bandwidth = repBw,
                                baseUrl = base.takeIf { it != stream.directUrl && isHttpUrl(it) },
                                segmentSpecs = expandedSegs,
                            )
                            insideRep = false
                        }
                        "AdaptationSet" -> insideAdapt = false
                        "Period" -> insidePeriod = false
                    }
                }
                parser.next()
            }
        }

        if (candidates.isEmpty()) {
            return EngineDownloadResult.Failure("No downloadable streams found in DASH manifest")
        }

        val target = candidates.firstOrNull { it.id == stream.id }
            ?: candidates.firstOrNull {
                val wantAudio = stream.kind == StreamKind.AUDIO_ONLY
                val isAud = it.mime.startsWith("audio/") || it.height == 0
                wantAudio == isAud && (wantAudio || it.height == stream.effectiveResolutionPx)
            }
            ?: candidates.first()

        val ext = if (target.mime.contains("audio/") || stream.kind == StreamKind.AUDIO_ONLY) "m4a" else "mp4"
        val destFile = File(outputDir, "$safeSaveName.$ext")

        if (target.segmentSpecs.isNotEmpty()) {
            return downloadSegmentsResumable(
                segments = target.segmentSpecs,
                ckptDir = File(outputDir, ".dash_segs_$safeSaveName"),
                headers = headers,
                destFile = destFile,
                onProgress = onProgress,
            )
        }

        val directBase = target.baseUrl
        if (directBase != null && isHttpUrl(directBase)) {
            return downloadSingleHttpFileResumable(directBase, headers, destFile, onProgress)
        }
        return EngineDownloadResult.Failure("DASH manifest uses an unsupported segment addressing scheme")
    }

    private data class SegmentSpec(
        val url: String,
        val rangeStart: Long? = null,
        val rangeLength: Long? = null,
    )

    private fun parseByteRangeAttr(spec: String, fallbackOffset: Long): Pair<Long, Long>? {
        val parts = spec.trim().split('@')
        val len = parts.getOrNull(0)?.toLongOrNull()?.takeIf { it > 0L } ?: return null
        val offset = parts.getOrNull(1)?.toLongOrNull() ?: fallbackOffset
        return offset to len
    }

    private fun downloadHlsKotlin(
        stream: StreamFormat,
        safeSaveName: String,
        headers: RequestHeaders,
        outputDir: String,
        initialBody: String? = null,
        onProgress: (percent: Int, speedBps: Long, etaSec: Long?) -> Unit,
    ): EngineDownloadResult {
        return try {
            var playlistUrl = stream.directUrl
            var body = initialBody ?: fetchUrlText(playlistUrl, headers)
                ?: return EngineDownloadResult.Failure("Failed to fetch playlist")

            // If pointed at a master playlist, pick best matching variant URL
            if (body.contains("#EXT-X-STREAM-INF:")) {
                val lines = body.lines().map { it.trim() }
                var chosenVariant: String? = null
                var fallbackVariant: String? = null
                var idx = 0
                while (idx < lines.size) {
                    val line = lines[idx]
                    if (line.startsWith("#EXT-X-STREAM-INF:")) {
                        val nextUrl = lines.drop(idx + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                        if (nextUrl != null) {
                            if (fallbackVariant == null) fallbackVariant = nextUrl
                            val h = extractAttr(line, "RESOLUTION")?.substringAfter('x')?.toIntOrNull() ?: 0
                            if (stream.effectiveResolutionPx > 0 && h == stream.effectiveResolutionPx && chosenVariant == null) {
                                chosenVariant = nextUrl
                            }
                        }
                    }
                    idx++
                }
                val selectedRel = chosenVariant ?: fallbackVariant
                    ?: return EngineDownloadResult.Failure("No variant stream in master playlist")
                playlistUrl = resolveRelativeUrl(playlistUrl, selectedRel)
                if (!isHttpUrl(playlistUrl)) return EngineDownloadResult.Failure("Invalid variant URL in HLS playlist")
                body = fetchUrlText(playlistUrl, headers)
                    ?: return EngineDownloadResult.Failure("Failed to fetch variant playlist")
            }

            if (body.contains("#EXT-X-KEY:") && body.contains("SAMPLE-AES", ignoreCase = true)) {
                return EngineDownloadResult.Failure("This stream is DRM-protected and can't be downloaded")
            }

            val segments = mutableListOf<SegmentSpec>()
            var initMapSpec: SegmentSpec? = null
            var pendingRange: Pair<Long, Long>? = null
            val lastOffsetByUrl = mutableMapOf<String, Long>()
            for (rawLine in body.lines()) {
                val line = rawLine.trim()
                when {
                    line.startsWith("#EXT-X-MAP:") -> {
                        extractAttr(line, "URI")?.let { uriAttr ->
                            val abs = resolveRelativeUrl(playlistUrl, uriAttr)
                            if (isHttpUrl(abs)) {
                                val br = extractAttr(line, "BYTERANGE")?.let { parseByteRangeAttr(it, 0L) }
                                if (br != null) {
                                    lastOffsetByUrl[abs] = br.first + br.second
                                    initMapSpec = SegmentSpec(abs, br.first, br.second)
                                } else {
                                    initMapSpec = SegmentSpec(abs)
                                }
                            }
                        }
                    }
                    line.startsWith("#EXT-X-BYTERANGE:") -> {
                        val spec = line.substringAfter("#EXT-X-BYTERANGE:").trim()
                        // Resolve against current or default rolling offset
                        pendingRange = parseByteRangeAttr(spec, lastOffsetByUrl.values.lastOrNull() ?: 0L)
                    }
                    line.isNotEmpty() && !line.startsWith("#") -> {
                        val abs = resolveRelativeUrl(playlistUrl, line)
                        if (isHttpUrl(abs)) {
                            val activeRange = pendingRange
                            if (activeRange != null) {
                                val start = activeRange.first
                                val len = activeRange.second
                                lastOffsetByUrl[abs] = start + len
                                segments += SegmentSpec(abs, start, len)
                                pendingRange = null
                            } else {
                                segments += SegmentSpec(abs)
                            }
                        }
                    }
                }
            }
            if (segments.isEmpty()) {
                return EngineDownloadResult.Failure("No segments found in HLS playlist")
            }

            val isFmp4 = initMapSpec != null || segments.first().url.substringBefore('?').endsWith(".m4s", true)
            val ext = if (isFmp4) "mp4" else "ts"
            val outFile = File(outputDir, "$safeSaveName.$ext")
            val allParts = buildList {
                if (initMapSpec != null) add(initMapSpec!!)
                addAll(segments)
            }
            downloadSegmentsResumable(
                segments = allParts,
                ckptDir = File(outputDir, ".hls_segs_$safeSaveName"),
                headers = headers,
                destFile = outFile,
                onProgress = onProgress,
            )
        } catch (e: Exception) {
            Log.e("N3u8DlEngine", "Kotlin manifest download failed for ${stream.directUrl}", e)
            EngineDownloadResult.Failure(e.message ?: e.toString())
        }
    }

    private fun downloadSegmentsResumable(
        segments: List<SegmentSpec>,
        ckptDir: File,
        headers: RequestHeaders,
        destFile: File,
        onProgress: (percent: Int, speedBps: Long, etaSec: Long?) -> Unit,
    ): EngineDownloadResult {
        ckptDir.mkdirs()
        val startTime = System.currentTimeMillis()
        var sessionBytes = 0L
        val segFiles = ArrayList<File>(segments.size)
        var lastEmitMs = 0L
        onProgress(0, 0L, null)

        segments.forEachIndexed { idx, seg ->
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled")
            val segFile = File(ckptDir, "seg_${idx.toString().padStart(6, '0')}.bin")
            segFiles += segFile
            if (!segFile.exists() || segFile.length() == 0L) {
                val tmpSeg = File(ckptDir, "seg_${idx.toString().padStart(6, '0')}.part")
                var segDone = false
                var lastErr: String? = null
                for (attempt in 1..3) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled")
                    val req = Request.Builder().url(seg.url).apply {
                        headers.toHeaderMap().forEach { (k, v) -> header(k, v) }
                        if (seg.rangeStart != null && seg.rangeLength != null && seg.rangeLength > 0L) {
                            header("Range", "bytes=${seg.rangeStart}-${seg.rangeStart + seg.rangeLength - 1L}")
                        }
                    }.build()
                    val ok = runCatching {
                        httpClient.newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful && resp.code != 206) {
                                lastErr = if (resp.code == 403) "HTTP 403: Forbidden" else if (resp.code == 410) "HTTP 410: Gone" else "Segment HTTP ${resp.code}"
                                return@use resp.code in listOf(403, 410) // stop immediately on auth failure
                            }
                            val body = resp.body ?: run {
                                lastErr = "Empty segment body"
                                return@use false
                            }
                            val segTotal = seg.rangeLength ?: body.contentLength()
                            var segDownloaded = 0L
                            tmpSeg.outputStream().use { out ->
                                body.byteStream().use { inp ->
                                    val buf = ByteArray(16 * 1024)
                                    while (true) {
                                        if (Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled")
                                        val n = inp.read(buf)
                                        if (n < 0) break
                                        out.write(buf, 0, n)
                                        segDownloaded += n
                                        sessionBytes += n
                                        val now = System.currentTimeMillis()
                                        if (now - lastEmitMs >= 150L) {
                                            lastEmitMs = now
                                            val elapsedSec = ((now - startTime) / 1000.0).coerceAtLeast(0.1)
                                            val speedBps = (sessionBytes / elapsedSec).toLong()
                                            val segFrac = if (segTotal > 0) (segDownloaded.toDouble() / segTotal).coerceIn(0.0, 0.99) else 0.5
                                            val exactProgress = (idx + segFrac) / segments.size.toDouble()
                                            val pct = (exactProgress * 100.0).toInt().coerceIn(0, 99)
                                            val rem = if (exactProgress > 0.01) ((elapsedSec * (1.0 - exactProgress)) / exactProgress).toLong() else null
                                            onProgress(pct, speedBps, rem)
                                        }
                                    }
                                }
                                out.flush()
                            }
                            tmpSeg.renameTo(segFile)
                            segDone = true
                            true
                        }
                    }.getOrElse {
                        if (it is InterruptedException) throw it
                        lastErr = it.message ?: "Segment error"
                        false
                    }
                    if (segDone) break
                    if (lastErr?.contains("403") == true || lastErr?.contains("410") == true) {
                        return EngineDownloadResult.Failure(lastErr!!)
                    }
                    if (attempt < 3) runCatching { Thread.sleep(250L * attempt) }
                }
                if (!segDone) {
                    return EngineDownloadResult.Failure(lastErr ?: "Segment download failed")
                }
            }
            val elapsedSec = ((System.currentTimeMillis() - startTime) / 1000.0).coerceAtLeast(0.1)
            val speedBps = (sessionBytes / elapsedSec).toLong()
            val pct = (((idx + 1) * 100) / segments.size).coerceIn(0, 100)
            val rem = if (idx + 1 < segments.size && pct > 0) {
                ((elapsedSec * (segments.size - idx - 1)) / (idx + 1)).toLong()
            } else 0L
            lastEmitMs = System.currentTimeMillis()
            onProgress(pct, speedBps, rem)
        }

        destFile.parentFile?.mkdirs()
        destFile.outputStream().use { out ->
            val buf = ByteArray(64 * 1024)
            segFiles.forEach { sf ->
                sf.inputStream().use { inp ->
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
            out.flush()
        }
        runCatching { ckptDir.deleteRecursively() }
        return if (destFile.exists() && destFile.length() > 0L) {
            EngineDownloadResult.Success(destFile.absolutePath)
        } else {
            EngineDownloadResult.Failure("Assembled stream file is empty")
        }
    }

    private fun downloadSingleHttpFileResumable(
        url: String,
        headers: RequestHeaders,
        destFile: File,
        onProgress: (percent: Int, speedBps: Long, etaSec: Long?) -> Unit,
    ): EngineDownloadResult {
        if (!isHttpUrl(url)) return EngineDownloadResult.Failure("Unsupported URL")
        destFile.parentFile?.mkdirs()
        val partFile = File("${destFile.absolutePath}.part")
        var existingBytes = if (partFile.exists()) partFile.length() else 0L

        val reqBuilder = Request.Builder().url(url)
        headers.toHeaderMap().forEach { (k, v) -> reqBuilder.header(k, v) }
        if (existingBytes > 0L) {
            reqBuilder.header("Range", "bytes=$existingBytes-")
        }

        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (resp.code == 416) {
                // Server rejected range; reset partial file and restart cleanly once
                partFile.delete()
                existingBytes = 0L
                val retryReq = Request.Builder().url(url).apply {
                    headers.toHeaderMap().forEach { (k, v) -> header(k, v) }
                }.build()
                httpClient.newCall(retryReq).execute().use { r2 ->
                    if (!r2.isSuccessful) {
                        val msg = if (r2.code == 403) "HTTP 403: Forbidden" else if (r2.code == 410) "HTTP 410: Gone" else "HTTP ${r2.code}"
                        return EngineDownloadResult.Failure(msg)
                    }
                    streamResponseToFile(r2, partFile, 0L, append = false, onProgress = onProgress)
                }
            } else {
                if (!resp.isSuccessful) {
                    val msg = if (resp.code == 403) "HTTP 403: Forbidden" else if (resp.code == 410) "HTTP 410: Gone" else "HTTP ${resp.code}"
                    return EngineDownloadResult.Failure(msg)
                }
                val isPartial = resp.code == 206 && existingBytes > 0L
                if (!isPartial) existingBytes = 0L
                streamResponseToFile(resp, partFile, existingBytes, append = isPartial, onProgress = onProgress)
            }
        }

        if (destFile.exists()) destFile.delete()
        if (partFile.renameTo(destFile) && destFile.length() > 0L) {
            return EngineDownloadResult.Success(destFile.absolutePath)
        }
        return EngineDownloadResult.Failure("Failed to finalize downloaded file")
    }

    private fun streamResponseToFile(
        resp: okhttp3.Response,
        partFile: File,
        startOffset: Long,
        append: Boolean,
        onProgress: (percent: Int, speedBps: Long, etaSec: Long?) -> Unit,
    ) {
        val body = resp.body ?: return
        val contentLen = body.contentLength()
        val totalBytes = if (contentLen > 0) startOffset + contentLen else -1L
        var downloaded = startOffset
        val startMs = System.currentTimeMillis()
        java.io.FileOutputStream(partFile, append).use { out ->
            body.byteStream().use { inp ->
                val buf = ByteArray(64 * 1024)
                var lastReportMs = 0L
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled")
                    val n = inp.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    downloaded += n
                    val now = System.currentTimeMillis()
                    val elapsedSec = ((now - startMs) / 1000.0).coerceAtLeast(0.1)
                    val speed = ((downloaded - startOffset) / elapsedSec).toLong()
                    val pct = if (totalBytes > 0) {
                        ((downloaded * 100) / totalBytes).toInt().coerceIn(0, 100)
                    } else {
                        ((10L + (downloaded / (128L * 1024L)) * 3L)).toInt().coerceIn(5, 95)
                    }
                    if (lastReportMs == 0L || now - lastReportMs >= 200L || (totalBytes > 0 && downloaded >= totalBytes)) {
                        lastReportMs = now
                        val rem = if (totalBytes > 0 && speed > 0) ((totalBytes - downloaded) / speed) else null
                        onProgress(pct, speed, rem)
                    }
                }
            }
            out.flush()
        }
    }

    private fun isHttpUrl(url: String): Boolean =
        url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

    private fun parseIsoDurationSec(iso: String?): Double {
        if (iso.isNullOrBlank()) return 0.0
        val m = Regex("""^PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?$""").find(iso.trim()) ?: return 0.0
        val h = m.groupValues[1].toDoubleOrNull() ?: 0.0
        val min = m.groupValues[2].toDoubleOrNull() ?: 0.0
        val s = m.groupValues[3].toDoubleOrNull() ?: 0.0
        return h * 3600.0 + min * 60.0 + s
    }

    private fun parseIsoTimestampMs(iso: String?): Long {
        if (iso.isNullOrBlank()) return 0L
        val clean = iso.trim().replace(Regex("""\.\d+(?=Z|[+-]|$)"""), "")
        val patterns = listOf("yyyy-MM-dd'T'HH:mm:ss'Z'", "yyyy-MM-dd'T'HH:mm:ssXXX", "yyyy-MM-dd'T'HH:mm:ss")
        for (pat in patterns) {
            val parsed = runCatching {
                val sdf = java.text.SimpleDateFormat(pat, java.util.Locale.US)
                sdf.timeZone = java.util.TimeZone.getTimeZone("UTC")
                sdf.parse(clean)?.time
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return 0L
    }

    private fun fetchUrlText(url: String, headers: RequestHeaders): String? {
        if (!isHttpUrl(url)) return null
        val req = Request.Builder().url(url).apply {
            headers.toHeaderMap().forEach { (k, v) -> header(k, v) }
        }.build()
        return httpClient.newCall(req).execute().use { resp ->
            if (resp.isSuccessful) resp.body?.string() else null
        }
    }
}
