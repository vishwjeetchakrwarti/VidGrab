package com.videodownloader.app.data.engine

import android.content.Context
import android.util.Log
import com.videodownloader.app.data.browser.BrowserCookieHelper
import com.videodownloader.app.data.model.*
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.util.zip.ZipInputStream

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

    companion object {
        // Must match the yt-dlp zipapp version placed at app/src/main/res/raw/ytdlp.
        // Older unpacked binaries (e.g. 2025.11.12 from youtubedl-android 0.18.1) are replaced on upgrade,
        // while newer user-updated binaries are preserved.
        const val BUNDLED_YTDLP_VERSION = "2026.12.12"
        const val YTDLP_RELATIVE_DIR = "youtubedl-android/yt-dlp"
        const val YTDLP_RELATIVE_BIN = "youtubedl-android/yt-dlp/yt-dlp"
        private const val YTDLP_PREFS_NAME = "youtubedl-android"
        private const val PREF_DLP_VERSION = "dlpVersion"
        private const val PREF_DLP_VERSION_NAME = "dlpVersionName"
        private const val PREF_NATIVE_LIB_ABI = "installedNativeLibAbi"
        private const val PACKAGES_RELATIVE_DIR = "youtubedl-android/packages"
        private val VERSION_REGEX = Regex("""__version__\s*=\s*['"](\d{4}\.\d{2}\.\d{2})""")

        internal fun parseYtDlpVersionFromPy(content: String): String? =
            VERSION_REGEX.find(content)?.groupValues?.get(1)

        /** Compares dotted numeric version strings (e.g. "2026.12.12" vs "2025.11.12"). */
        internal fun compareVersions(a: String, b: String): Int {
            val pa = a.removePrefix("v").split('.').mapNotNull { it.filter(Char::isDigit).toIntOrNull() }
            val pb = b.removePrefix("v").split('.').mapNotNull { it.filter(Char::isDigit).toIntOrNull() }
            if (pa.isEmpty() || pb.isEmpty()) return 0
            val max = maxOf(pa.size, pb.size)
            for (i in 0 until max) {
                val va = pa.getOrElse(i) { 0 }
                val vb = pb.getOrElse(i) { 0 }
                if (va != vb) return va.compareTo(vb)
            }
            return 0
        }

        /** Strips null bytes, ASCII control chars (keeps space), and zero-width format chars from URLs. */
        internal fun sanitizeUrlInput(raw: String): String = buildString(raw.length) {
            for (ch in raw) {
                val skip = ch < ' ' || ch == '\u007F' ||
                    ch == '\u200B' || ch == '\u200C' || ch == '\u200D' || ch == '\uFEFF'
                if (!skip) append(ch)
            }
        }

        /** Strips null bytes and CR/LF from CLI argument values passed to ProcessBuilder. */
        internal fun sanitizeCommandArg(raw: String): String = buildString(raw.length) {
            for (ch in raw) {
                if (ch != '\u0000' && ch != '\r' && ch != '\n') append(ch)
            }
        }

        internal fun readCachedYtDlpVersion(ytdlpFile: File): String? = runCatching {
            if (!ytdlpFile.exists()) return null
            BufferedInputStream(FileInputStream(ytdlpFile)).use { bis ->
                // Skip optional zipapp shebang preamble (e.g. "#!/usr/bin/env python3\n")
                // because Android's java.util.zip.ZipFile rejects non-zero preamble offsets.
                bis.mark(1024)
                val header = ByteArray(1024)
                val read = bis.read(header)
                if (read < 4) return null
                var pkOffset = -1
                for (i in 0..(read - 4)) {
                    if (header[i] == 0x50.toByte() &&
                        header[i + 1] == 0x4B.toByte() &&
                        header[i + 2] == 0x03.toByte() &&
                        header[i + 3] == 0x04.toByte()
                    ) {
                        pkOffset = i
                        break
                    }
                }
                if (pkOffset < 0) return null
                bis.reset()
                var toSkip = pkOffset.toLong()
                while (toSkip > 0L) {
                    val skipped = bis.skip(toSkip)
                    if (skipped <= 0L) break
                    toSkip -= skipped
                }
                ZipInputStream(bis).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (entry.name == "yt_dlp/version.py") {
                            return@use parseYtDlpVersionFromPy(zis.bufferedReader().readText())
                        }
                        entry = zis.nextEntry
                    }
                    null
                }
            }
        }.getOrNull()

        /**
         * Returns the real installed yt-dlp version (never the youtubedl-android library version "0.18.1").
         * Prefers whichever is newest between the updater pref, the unpacked zipapp, and the bundled version,
         * because [ensureInitialized] always replaces any unpacked binary older than [BUNDLED_YTDLP_VERSION].
         */
        fun resolveInstalledVersion(context: Context): String {
            val prefVer = runCatching { YoutubeDL.getInstance().version(context) }.getOrNull()
                ?.trim()?.takeIf { it.isNotEmpty() && it.first().isDigit() }
            val fileVer = readCachedYtDlpVersion(File(context.noBackupFilesDir, YTDLP_RELATIVE_BIN))
            var best = BUNDLED_YTDLP_VERSION
            if (fileVer != null && compareVersions(fileVer, best) > 0) best = fileVer
            if (prefVer != null && compareVersions(prefVer, best) > 0) best = prefVer
            return best
        }

        internal fun clearYtDlpVersionPrefs(context: Context) {
            runCatching {
                context.getSharedPreferences(YTDLP_PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .remove(PREF_DLP_VERSION)
                    .remove(PREF_DLP_VERSION_NAME)
                    .apply()
            }
        }

        internal fun syncYtDlpVersionPrefIfNeeded(context: Context) {
            runCatching {
                val ytdlpFile = File(context.noBackupFilesDir, YTDLP_RELATIVE_BIN)
                val actualVer = readCachedYtDlpVersion(ytdlpFile) ?: BUNDLED_YTDLP_VERSION
                val prefs = context.getSharedPreferences(YTDLP_PREFS_NAME, Context.MODE_PRIVATE)
                val storedVer = prefs.getString(PREF_DLP_VERSION, null)?.trim()
                if (storedVer.isNullOrEmpty() || compareVersions(storedVer, actualVer) < 0) {
                    prefs.edit()
                        .putString(PREF_DLP_VERSION, actualVer)
                        .putString(PREF_DLP_VERSION_NAME, actualVer)
                        .apply()
                }
            }
        }
    }

    private val initMutex = Mutex()
    @Volatile
    private var initialized = false

    private fun upgradeBundledYtDlpIfStale() {
        runCatching {
            val ytdlpFile = File(appContext.noBackupFilesDir, YTDLP_RELATIVE_BIN)
            if (!ytdlpFile.exists()) return
            val installed = readCachedYtDlpVersion(ytdlpFile)
            if (installed == null || compareVersions(installed, BUNDLED_YTDLP_VERSION) < 0) {
                Log.i("YtDlpEngine", "Replacing stale yt-dlp ($installed) with bundled $BUNDLED_YTDLP_VERSION")
                ytdlpFile.delete()
            }
        }
    }

    private fun cleanupIncompatiblePackagesIfNeeded() {
        runCatching {
            val currentAbi = File(appContext.applicationInfo.nativeLibraryDir).name
            val prefs = appContext.getSharedPreferences(YTDLP_PREFS_NAME, Context.MODE_PRIVATE)
            val prevAbi = prefs.getString(PREF_NATIVE_LIB_ABI, null)
            val packagesDir = File(appContext.noBackupFilesDir, PACKAGES_RELATIVE_DIR)
            if (prevAbi != currentAbi && packagesDir.exists()) {
                Log.i("YtDlpEngine", "Cleaning youtubedl packages after ABI change ($prevAbi -> $currentAbi)")
                packagesDir.deleteRecursively()
                prefs.edit().remove("pythonLibVersion").remove("ffmpegLibVersion").apply()
            }
            if (FfmpegRemuxer.isRunningTranslatedArm(appContext)) {
                val ffmpegPkg = File(packagesDir, "ffmpeg")
                if (ffmpegPkg.exists()) {
                    Log.i("YtDlpEngine", "Removing translated-ARM incompatible ffmpeg package")
                    ffmpegPkg.deleteRecursively()
                    prefs.edit().remove("ffmpegLibVersion").apply()
                }
            }
            prefs.edit().putString(PREF_NATIVE_LIB_ABI, currentAbi).apply()
        }
    }

    suspend fun ensureInitialized() = withContext(Dispatchers.IO) {
        if (initialized) return@withContext
        initMutex.withLock {
            if (!initialized) {
                try {
                    cleanupIncompatiblePackagesIfNeeded()
                    upgradeBundledYtDlpIfStale()
                    YoutubeDL.getInstance().init(appContext)
                    syncYtDlpVersionPrefIfNeeded(appContext)
                    if (!FfmpegRemuxer.isRunningTranslatedArm(appContext)) {
                        runCatching { FFmpeg.getInstance().init(appContext) }
                    }
                    initialized = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    throw RuntimeException(
                        "yt-dlp engine failed to initialize: ${e.message ?: e.javaClass.simpleName}",
                        e
                    )
                }
            }
        }
    }

    suspend fun updateYtDlp(): YoutubeDL.UpdateStatus? = withContext(Dispatchers.IO) {
        ensureInitialized()
        YoutubeDL.getInstance().updateYoutubeDL(appContext, YoutubeDL.UpdateChannel.STABLE)
    }

    private fun applyHeadersAndCookies(
        request: YoutubeDLRequest,
        targetUrl: String,
        headers: RequestHeaders,
    ): File? {
        runCatching {
            val cacheDir = File(appContext.cacheDir, "ytdlp_cache").apply { mkdirs() }
            request.addOption("--cache-dir", cacheDir.absolutePath)
        }
        headers.userAgent?.let { sanitizeCommandArg(it) }?.takeIf { it.isNotEmpty() }?.let {
            request.addOption("--user-agent", it)
        }
        headers.referer?.let { sanitizeUrlInput(it).trim() }?.takeIf { it.isNotEmpty() }?.let {
            request.addOption("--referer", it)
        }
        var tempCookieFile: File? = null
        val cleanCookie = headers.cookie?.let { sanitizeCommandArg(it) }?.takeIf { it.isNotEmpty() }
        if (cleanCookie != null) {
            val netscapeContent = if (targetUrl.isNotBlank() && BrowserCookieHelper.isYouTubeUrl(targetUrl)) {
                BrowserCookieHelper.buildNetscapeCookieContent(targetUrl, cleanCookie)
            } else {
                null
            }
            if (netscapeContent != null) {
                val created = runCatching {
                    File.createTempFile("vg_cookies_", ".txt", appContext.cacheDir).apply {
                        writeText(netscapeContent, Charsets.UTF_8)
                    }
                }.getOrNull()
                if (created != null) {
                    tempCookieFile = created
                    request.addOption("--cookies", created.absolutePath)
                } else {
                    request.addOption("--add-header", "Cookie:$cleanCookie")
                }
            } else {
                request.addOption("--add-header", "Cookie:$cleanCookie")
            }
        }
        headers.origin?.let { sanitizeUrlInput(it).trim() }?.takeIf { it.isNotEmpty() }?.let {
            request.addOption("--add-header", "Origin:$it")
        }
        headers.custom.forEach { h ->
            val k = sanitizeCommandArg(h.key).trim()
            val v = sanitizeCommandArg(h.value)
            if (k.isNotEmpty()) request.addOption("--add-header", "$k:$v")
        }
        return tempCookieFile
    }

    suspend fun extract(url: String, headers: RequestHeaders): RouteResult = withContext(Dispatchers.IO) {
        var tempCookieFile: File? = null
        try {
            ensureInitialized()
            val cleanUrl = sanitizeUrlInput(url).trim()
            val request = YoutubeDLRequest(cleanUrl).apply {
                addOption("--dump-single-json")
                addOption("--no-playlist")
                addOption("--no-check-certificates")
                addOption("--socket-timeout", "15")
                addOption("--no-warnings")
                tempCookieFile = applyHeadersAndCookies(this, cleanUrl, headers)
            }

            val response = YoutubeDL.getInstance().execute(request, null, null)
            val rawOut = response.out.orEmpty().trim()
            if (rawOut.isEmpty()) {
                return@withContext RouteResult.EmptyFormatList
            }

            // Pick last JSON line in case warnings preceded JSON
            val jsonLine = rawOut.lines().lastOrNull { it.trim().startsWith("{") } ?: rawOut
            parseInfoJson(url, JSONObject(jsonLine), headers)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val rawMsg = e.message ?: e.toString()
            Log.w("YtDlpEngine", "Extraction failed: $rawMsg")
            DownloadRouter.classifyErrorMessage(rawMsg)
        } finally {
            runCatching { tempCookieFile?.delete() }
        }
    }

    /**
     * Extracts metadata for multiple URLs in a SINGLE Python yt-dlp invocation to avoid
     * spawning one Python interpreter per video when analyzing non-NewPipe playlists.
     */
    suspend fun extractBatch(
        urls: List<String>,
        headers: RequestHeaders,
    ): Map<String, RouteResult> = withContext(Dispatchers.IO) {
        if (urls.isEmpty()) return@withContext emptyMap()
        val cleanUrls = urls.map { sanitizeUrlInput(it).trim() }.filter { it.isNotEmpty() }
        if (cleanUrls.isEmpty()) return@withContext emptyMap()

        var tempCookieFile: File? = null
        try {
            ensureInitialized()
            val cookieTargetUrl = cleanUrls.firstOrNull { BrowserCookieHelper.isYouTubeUrl(it) }
                ?: cleanUrls.first()
            val request = YoutubeDLRequest(cleanUrls).apply {
                addOption("-J")
                addOption("--no-playlist")
                addOption("--ignore-errors")
                addOption("--no-check-certificates")
                addOption("--socket-timeout", "15")
                addOption("--no-warnings")
                tempCookieFile = applyHeadersAndCookies(this, cookieTargetUrl, headers)
            }

            val response = YoutubeDL.getInstance().execute(request, null, null)
            val jsonLines = response.out.orEmpty().lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("{") }
                .toList()

            val results = mutableMapOf<String, RouteResult>()
            jsonLines.forEachIndexed { idx, line ->
                val obj = runCatching { JSONObject(line) }.getOrNull() ?: return@forEachIndexed
                val origUrl = if (obj.isNull("original_url")) "" else obj.optString("original_url", "")
                val webUrl = if (obj.isNull("webpage_url")) "" else obj.optString("webpage_url", "")
                val vidId = if (obj.isNull("id")) "" else obj.optString("id", "")
                val matchedUrl = cleanUrls.firstOrNull { u ->
                    (origUrl.isNotEmpty() && u == origUrl) ||
                        (webUrl.isNotEmpty() && u == webUrl) ||
                        (vidId.isNotEmpty() && u.contains(vidId))
                } ?: if (jsonLines.size == cleanUrls.size) cleanUrls[idx] else return@forEachIndexed

                results[matchedUrl] = runCatching { parseInfoJson(matchedUrl, obj, headers) }
                    .getOrElse { DownloadRouter.classifyErrorMessage(it.message ?: it.toString()) }
            }
            results
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w("YtDlpEngine", "Batch extraction failed (${cleanUrls.size} urls): ${e.message}")
            emptyMap()
        } finally {
            runCatching { tempCookieFile?.delete() }
        }
    }

    private fun parseInfoJson(
        url: String,
        infoJson: JSONObject,
        headers: RequestHeaders,
    ): RouteResult {
        val resultType = infoJson.optString("_type", "")
        if (resultType.equals("playlist", ignoreCase = true) ||
            resultType.equals("multi_video", ignoreCase = true)
        ) {
            return RouteResult.PlaylistDetected(url, headers)
        }
        val formatsArr = infoJson.optJSONArray("formats")
        if (formatsArr == null || formatsArr.length() == 0) {
            return RouteResult.EmptyFormatList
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
            return RouteResult.EmptyFormatList
        }

        val subtitles = mutableListOf<SubtitleTrack>()
        parseSubtitlesObject(infoJson.optJSONObject("subtitles"), isAuto = false, out = subtitles)
        parseSubtitlesObject(infoJson.optJSONObject("automatic_captions"), isAuto = true, out = subtitles)

        val sortedAudioOnly = sortAudioStreamsByPreference(audioOnly)

        return RouteResult.Fetched(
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
            var tempCookieFile: File? = null
            return try {
                ensureInitialized()
                val dir = File(outputDir).apply { mkdirs() }
                val outTemplate = File(dir, "sb_${downloadId}.%(ext)s").absolutePath
                val cleanPageUrl = sanitizeUrlInput(videoPageUrl).trim()
                val cleanFormat = sanitizeCommandArg(formatSelector)
                val req = YoutubeDLRequest(cleanPageUrl).apply {
                    addOption("-f", cleanFormat)
                    val mergeableContainers = setOf("mp4", "mkv", "webm", "avi", "mov", "flv")
                    if (outputContainer.equals("mkv", ignoreCase = true) ||
                        (cleanFormat.count { it == '+' } >= 2)
                    ) {
                        addOption("--audio-multistreams")
                        addOption("--merge-output-format", "mkv")
                    } else if (outputContainer.lowercase() in mergeableContainers &&
                        (cleanFormat.contains("+") || cleanFormat.contains("bestvideo", ignoreCase = true))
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
                    addOption("-o", sanitizeCommandArg(outTemplate))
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
                    tempCookieFile = applyHeadersAndCookies(this, cleanPageUrl, headers)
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
            } finally {
                runCatching { tempCookieFile?.delete() }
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
        var tempCookieFile: File? = null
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

            val cleanTarget = sanitizeUrlInput(target).trim()
            val cleanFormat = formatSelector?.let { sanitizeCommandArg(it) }
            val request = YoutubeDLRequest(cleanTarget).apply {
                if (cleanFormat != null) {
                    addOption("-f", cleanFormat)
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
                addOption("-o", sanitizeCommandArg(expectedOutputFile.absolutePath))
                tempCookieFile = applyHeadersAndCookies(this, cleanTarget, headers)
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
        } finally {
            runCatching { tempCookieFile?.delete() }
        }
    }
}
