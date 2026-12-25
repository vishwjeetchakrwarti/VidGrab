package com.videodownloader.app.data.browser

import android.content.Context
import android.net.Uri
import android.util.Log
import com.videodownloader.app.VideoDownloaderApp
import com.videodownloader.app.data.engine.RouteResult
import com.videodownloader.app.data.model.CustomHeader
import com.videodownloader.app.data.model.FetchResult
import com.videodownloader.app.data.model.RequestHeaders
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.StreamingService
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Core MediaDetector implementing V4 §3.3-§3.5 & §3.7 B1-B15:
 * - 10 Network Observer rules (including Rule 5 child manifest filtering)
 * - Page Observer signals
 * - Deduplication by key, keeping fresh (< 10 min) resolved stream lists
 * - Bounded HTTP Range probes (max 3 concurrent, max 20 per page group, GET Range: bytes=0-0)
 * - Bounded background Stream Resolution (max 2 concurrent, FIFO oldest-first, maxRetries=0, cancelled on destroy)
 */
class MediaDetector(
    private val context: Context,
    val sessionId: String,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val app = context.applicationContext as VideoDownloaderApp
    private val database = app.database
    private val capturedVideoDao = database.capturedVideoDao()
    private val detectPolicy = DetectPolicy.get(context)
    private val json = Json { ignoreUnknownKeys = true }

    // Probe concurrency tracking: max 3 concurrent across app, max 20 per page group (§3.7 B2)
    private val activeProbes = AtomicInteger(0)
    private val pageProbeCounts = ConcurrentHashMap<String, AtomicInteger>()

    // Background stream resolution queue: max 2 concurrent, oldest first, retries off (§3.5, B15)
    private val resolveSemaphore = Semaphore(2)
    private val resolveQueue = Channel<Long>(Channel.UNLIMITED)
    private val inFlightOrQueuedIds = ConcurrentHashMap.newKeySet<Long>()

    // Child manifest keys resolved in this browser session (§3.3 rule 5)
    private val sessionChildKeys = ConcurrentHashMap.newKeySet<String>()

    // Keys explicitly rejected by V5 Rule B6 (< 300 KB) so DOM play signals don't re-add them
    private val tinyRejectedKeys = ConcurrentHashMap.newKeySet<String>()
    private val pendingThresholdKeys = ConcurrentHashMap.newKeySet<String>()

    // Page metadata cache: pageUrl -> Pair(title, posterUrl)
    private val pageMetadata = ConcurrentHashMap<String, Pair<String?, String?>>()

    // Fallback jobs for non-NewPipe HTML5 media playing
    private val fallbackJobs = ConcurrentHashMap<String, Job>()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    init {
        startResolutionWorker()
    }

    private fun startResolutionWorker() {
        scope.launch {
            for (entryId in resolveQueue) {
                launch {
                    resolveSemaphore.withPermit {
                        try {
                            resolveEntryById(entryId)
                        } finally {
                            inFlightOrQueuedIds.remove(entryId)
                        }
                    }
                }
            }
        }
    }

    private fun enqueueResolution(entryId: Long) {
        if (entryId <= 0L) return
        if (inFlightOrQueuedIds.add(entryId)) {
            resolveQueue.trySend(entryId)
        }
    }

    private suspend fun resolveEntryById(entryId: Long) {
        val entry = capturedVideoDao.findById(entryId) ?: return
        if (detectPolicy.isIgnored(entry.host)) return
        if (entry.isStreamsFresh()) return

        val headers = buildRouterHeaders(entry)
        val multiAudio = runCatching { app.settingsRepository.settingsFlow.first().multiAudioTrackEnabled }.getOrDefault(false)

        when (val outcome = app.downloadRouter.fetch(
            url = entry.url,
            headers = headers,
            maxRetries = 0, // §3.5: retries off during background resolution
            multiAudioEnabled = multiAudio,
        )) {
            is RouteResult.Fetched -> {
                val res = outcome.result
                val count = res.reportedStreamCount
                if (count <= 0) {
                    if (!entry.drm) {
                        capturedVideoDao.deleteById(entry.id)
                    } else {
                        capturedVideoDao.updateResolution(
                            id = entry.id,
                            state = ResolveState.OK,
                            streamsJson = null,
                            streamCount = 0,
                            maxHeight = 0,
                            audioOnly = false,
                            childKeys = null,
                            resolvedAt = System.currentTimeMillis(),
                            title = res.pageTitle,
                            posterUrl = res.thumbnailUrl,
                            durationMs = res.durationMs,
                        )
                    }
                    return
                }

                val maxMixHeight = res.mixStreams.filter { !it.isSynthesized }.maxOfOrNull { it.effectiveResolutionPx } ?: 0
                val maxVidHeight = res.videoOnlyStreams.maxOfOrNull { it.effectiveResolutionPx } ?: 0
                val maxHeight = maxOf(maxMixHeight, maxVidHeight)
                val audioOnly = res.mixStreams.none { !it.isSynthesized } &&
                    res.videoOnlyStreams.isEmpty() &&
                    res.audioOnlyStreams.isNotEmpty()

                // Master manifest child keys (§3.5)
                val rawChildUrls = buildSet {
                    addAll(res.childManifestUrls)
                    if (entry.kind == CaptureKind.HLS || entry.kind == CaptureKind.DASH) {
                        res.mixStreams.filter { !it.isSynthesized }.forEach { add(it.directUrl) }
                        res.videoOnlyStreams.forEach { add(it.directUrl) }
                        res.audioOnlyStreams.forEach { add(it.directUrl) }
                    }
                }.filter { it.isNotBlank() && generateKey(it) != entry.key }

                val childKeySet = rawChildUrls.map { generateKey(it) }.toSet()
                val childKeysJson = if (childKeySet.isNotEmpty()) {
                    sessionChildKeys.addAll(childKeySet)
                    capturedVideoDao.deleteByKeysInSession(sessionId, childKeySet)
                    JSONArray(childKeySet.toList()).toString()
                } else {
                    null
                }

                // Store StreamList without header values (§3.4)
                val sanitizedResult = res.copy(headers = RequestHeaders())
                val streamsJson = json.encodeToString(sanitizedResult)

                capturedVideoDao.updateResolution(
                    id = entry.id,
                    state = ResolveState.OK,
                    streamsJson = streamsJson,
                    streamCount = count,
                    maxHeight = maxHeight,
                    audioOnly = audioOnly,
                    childKeys = childKeysJson,
                    resolvedAt = System.currentTimeMillis(),
                    title = res.pageTitle?.takeIf { it.isNotBlank() },
                    posterUrl = res.thumbnailUrl?.takeIf { it.isNotBlank() },
                    durationMs = res.durationMs,
                )
                Log.i(COUNTER_TAG, "resolve.ok host=${entry.host}")
            }

            is RouteResult.EmptyFormatList -> {
                if (!entry.drm) {
                    capturedVideoDao.deleteById(entry.id)
                } else {
                    capturedVideoDao.updateResolution(
                        id = entry.id,
                        state = ResolveState.FAILED,
                        streamsJson = null,
                        streamCount = 0,
                        maxHeight = 0,
                        audioOnly = false,
                        childKeys = null,
                        resolvedAt = null,
                        title = null,
                        posterUrl = null,
                        durationMs = null,
                    )
                }
                Log.i(COUNTER_TAG, "resolve.failed host=${entry.host}")
            }

            else -> {
                capturedVideoDao.updateResolution(
                    id = entry.id,
                    state = ResolveState.FAILED,
                    streamsJson = null,
                    streamCount = 0,
                    maxHeight = 0,
                    audioOnly = false,
                    childKeys = null,
                    resolvedAt = null,
                    title = null,
                    posterUrl = null,
                    durationMs = null,
                )
                Log.i(COUNTER_TAG, "resolve.failed host=${entry.host}")
            }
        }
    }

    // ── Network Observer (§3.3) ───────────────────────────────────────

    fun classifyRequest(
        requestUrl: String,
        method: String,
        headers: Map<String, String>,
        topFrameUrl: String
    ) {
        val uri = try { Uri.parse(requestUrl) } catch (_: Exception) { return }
        val scheme = uri.scheme?.lowercase() ?: return

        // Rule 1: Scheme must be http or https
        if (scheme != "http" && scheme != "https") return

        val host = uri.host?.lowercase() ?: return

        // Rule 2: Ignore hosts from policy (ads, trackers)
        if (detectPolicy.isIgnored(host)) return

        val cleanPageGroup = cleanPageGroup(topFrameUrl)

        // Rule 3: NewPipe stream page -> single PAGE entry, ignore subrequests
        if (isNewPipeStreamPage(cleanPageGroup)) {
            ensureNewPipePageCapture(cleanPageGroup)
            return
        }

        // Rule 4: Host *.googlevideo.com or segment URL -> ignore (rule B3)
        if (host.endsWith(".googlevideo.com") || isSegmentUrl(requestUrl, uri.path ?: "")) {
            return
        }

        // Rule 5: Known child of a manifest already resolved in this browser session or < 300 KB -> ignore
        val requestKey = generateKey(requestUrl)
        if (sessionChildKeys.contains(requestKey) || tinyRejectedKeys.contains(requestKey)) {
            return
        }

        val urlLower = requestUrl.lowercase()
        val pathLower = (uri.path ?: "").lowercase()

        // Rule 6: .m3u8 or .mpd in full URL -> HLS or DASH entry
        if (urlLower.contains(".m3u8")) {
            recordCapture(requestUrl, CaptureKind.HLS, headers, cleanPageGroup, host)
            return
        }
        if (urlLower.contains(".mpd")) {
            recordCapture(requestUrl, CaptureKind.DASH, headers, cleanPageGroup, host)
            return
        }

        // Rule 7: Path ends in video extensions -> verify >= 300 KB (V5 Rule B6) before FILE capture
        if (VIDEO_EXTENSIONS.any { pathLower.endsWith(it) }) {
            probeFileOrAudioThreshold(requestUrl, CaptureKind.FILE, headers, cleanPageGroup, host)
            return
        }

        // Rule 8: Path ends in audio extensions -> verify >= 300 KB (V5 Rule B6) before AUDIO capture
        if (AUDIO_EXTENSIONS.any { pathLower.endsWith(it) }) {
            probeFileOrAudioThreshold(requestUrl, CaptureKind.AUDIO, headers, cleanPageGroup, host)
            return
        }

        // Rule 9: GET with Range: bytes=N- and not non-media extension -> Probe (rule B2)
        if (method.equals("GET", ignoreCase = true) && headers.keys.any { it.equals("range", ignoreCase = true) }) {
            if (!NON_MEDIA_EXTENSIONS.any { pathLower.endsWith(it) }) {
                scheduleProbe(requestUrl, headers, cleanPageGroup, host)
            }
        }
    }

    // ── Page Observer Signals (§3.3) ──────────────────────────────────

    fun onContentTypeDetected(
        url: String,
        contentType: String,
        contentLength: Long,
        topFrameUrl: String
    ) {
        val uri = try { Uri.parse(url) } catch (_: Exception) { return }
        val scheme = uri.scheme?.lowercase() ?: return
        if (scheme != "http" && scheme != "https") return

        val host = uri.host?.lowercase() ?: return
        if (detectPolicy.isIgnored(host)) return

        val cleanPageGroup = cleanPageGroup(topFrameUrl)
        if (isNewPipeStreamPage(cleanPageGroup)) return
        if (host.endsWith(".googlevideo.com") || isSegmentUrl(url, uri.path ?: "")) return
        if (sessionChildKeys.contains(generateKey(url))) return

        // 300 KB minimum size filter for FILE/AUDIO (rule B6)
        val ct = contentType.lowercase()
        val kind = when {
            ct.contains("application/vnd.apple.mpegurl") || ct.contains("application/x-mpegurl") -> CaptureKind.HLS
            ct.contains("application/dash+xml") -> CaptureKind.DASH
            ct.startsWith("video/") -> CaptureKind.FILE
            ct.startsWith("audio/") -> CaptureKind.AUDIO
            else -> return
        }

        if ((kind == CaptureKind.FILE || kind == CaptureKind.AUDIO) && contentLength in 1L..299_999L) {
            tinyRejectedKeys += generateKey(url)
            return
        }

        recordCapture(
            url = url,
            kind = kind,
            headers = emptyMap(),
            pageUrl = cleanPageGroup,
            host = host,
            sizeBytes = if (contentLength > 0) contentLength else null
        )
    }

    fun onMediaPlaying(
        src: String,
        durationMs: Long,
        posterUrl: String,
        mediaTitle: String,
        isAudio: Boolean,
        topFrameUrl: String
    ) {
        val cleanPageGroup = cleanPageGroup(topFrameUrl)
        if (cleanPageGroup.isBlank()) return
        if (isNewPipeStreamPage(cleanPageGroup)) {
            ensureNewPipePageCapture(cleanPageGroup)
            return
        }

        if (src.isNotEmpty() && (src.startsWith("http://") || src.startsWith("https://"))) {
            val uri = try { Uri.parse(src) } catch (_: Exception) { null }
            val host = uri?.host?.lowercase() ?: ""
            val srcKey = generateKey(src)
            if (host.isNotEmpty() &&
                !detectPolicy.isIgnored(host) &&
                !isSegmentUrl(src, uri?.path ?: "") &&
                !sessionChildKeys.contains(srcKey) &&
                !tinyRejectedKeys.contains(srcKey)
            ) {
                val kind = if (isAudio) CaptureKind.AUDIO else CaptureKind.FILE
                scope.launch {
                    val probedSize = runCatching {
                        withTimeout(2500) {
                            val req = Request.Builder().url(src).header("Range", "bytes=0-0").get().build()
                            httpClient.newCall(req).execute().use { resp ->
                                parseProbeSize(resp.header("Content-Range") ?: resp.header("Content-Length"))
                            }
                        }
                    }.getOrNull()
                    if (probedSize != null && probedSize in 1L..299_999L) {
                        tinyRejectedKeys += srcKey
                        return@launch
                    }
                    recordCapture(
                        url = src,
                        kind = kind,
                        headers = emptyMap(),
                        pageUrl = cleanPageGroup,
                        host = host,
                        poster = posterUrl.ifBlank { null },
                        duration = durationMs.takeIf { it > 0 },
                        sizeBytes = probedSize,
                        mediaTitle = mediaTitle.ifBlank { null },
                    )
                }
                return
            }
        }

        // blob: or unknown -> 5-second countdown to fallback PAGE entry (§3.3)
        fallbackJobs[cleanPageGroup]?.cancel()
        fallbackJobs[cleanPageGroup] = scope.launch {
            delay(5000)
            val nonPageCount = capturedVideoDao.countNonPageCaptures(cleanPageGroup)
            if (nonPageCount == 0) {
                val uri = try { Uri.parse(cleanPageGroup) } catch (_: Exception) { null }
                val host = uri?.host ?: "web"
                recordCapture(
                    url = cleanPageGroup,
                    kind = CaptureKind.PAGE,
                    headers = emptyMap(),
                    pageUrl = cleanPageGroup,
                    host = host,
                    poster = posterUrl.ifBlank { null },
                    duration = durationMs.takeIf { it > 0 },
                    mediaTitle = mediaTitle.ifBlank { null },
                )
            }
        }
    }

    fun onDrmRequested(topFrameUrl: String) {
        val cleanPageGroup = cleanPageGroup(topFrameUrl)
        scope.launch {
            runCatching { capturedVideoDao.markDrm(cleanPageGroup) }
        }
    }

    fun onPageMetadata(title: String, posterUrl: String, topFrameUrl: String) {
        val cleanPageGroup = cleanPageGroup(topFrameUrl)
        if (cleanPageGroup.isBlank()) return
        val cleanTitle = title.ifBlank { null }
        val cleanPoster = posterUrl.ifBlank { null }
        pageMetadata[cleanPageGroup] = Pair(cleanTitle, cleanPoster)
        scope.launch {
            runCatching {
                val entries = capturedVideoDao.findByPageUrl(cleanPageGroup)
                entries.forEach { existing ->
                    val needsTitle = existing.title.isNullOrBlank() || existing.title.startsWith("Video from ")
                    val newTitle = if (needsTitle) cleanTitle ?: existing.title else existing.title
                    capturedVideoDao.update(
                        existing.copy(
                            pageTitle = cleanTitle ?: existing.pageTitle,
                            title = newTitle,
                            posterUrl = existing.posterUrl ?: cleanPoster,
                        )
                    )
                }
            }
        }
    }

    /** Records a manually fetched page entry ("Fetch this page" from browser) into the session list (§4.9). */
    fun recordFetchedPageEntry(pageUrl: String, fetchResult: FetchResult) {
        val cleanPageGroup = cleanPageGroup(pageUrl)
        if (cleanPageGroup.isBlank()) return
        val uri = runCatching { Uri.parse(cleanPageGroup) }.getOrNull()
        val host = uri?.host ?: "web"
        val streamsJson = json.encodeToString(fetchResult.copy(headers = RequestHeaders()))
        val maxMix = fetchResult.mixStreams.filter { !it.isSynthesized }.maxOfOrNull { it.effectiveResolutionPx } ?: 0
        val maxVid = fetchResult.videoOnlyStreams.maxOfOrNull { it.effectiveResolutionPx } ?: 0
        val maxH = maxOf(maxMix, maxVid)
        val audioOnly = fetchResult.mixStreams.none { !it.isSynthesized } &&
            fetchResult.videoOnlyStreams.isEmpty() &&
            fetchResult.audioOnlyStreams.isNotEmpty()

        scope.launch {
            runCatching {
                val existing = capturedVideoDao.findByKey(cleanPageGroup)
                val now = System.currentTimeMillis()
                val item = (existing ?: CapturedVideo(
                    key = cleanPageGroup,
                    sessionId = sessionId,
                    pageUrl = cleanPageGroup,
                    host = host,
                    kind = CaptureKind.PAGE,
                    url = cleanPageGroup,
                )).copy(
                    sessionId = sessionId,
                    pageTitle = fetchResult.pageTitle ?: existing?.pageTitle,
                    title = fetchResult.pageTitle ?: existing?.title ?: "Video from $host",
                    posterUrl = fetchResult.thumbnailUrl ?: existing?.posterUrl,
                    durationMs = fetchResult.durationMs ?: existing?.durationMs,
                    resolveState = ResolveState.OK,
                    streamCount = fetchResult.reportedStreamCount,
                    maxHeight = maxH,
                    audioOnly = audioOnly,
                    streamsJson = streamsJson,
                    resolvedAt = now,
                    lastSeen = now,
                )
                if (existing != null) {
                    capturedVideoDao.update(item)
                } else {
                    capturedVideoDao.insertIgnore(item)
                }
            }
        }
    }

    // ── Probe execution (rule B2: GET with Range: bytes=0-0, 5s timeout, body discarded) ─

    private fun scheduleProbe(
        url: String,
        headers: Map<String, String>,
        pageUrl: String,
        host: String
    ) {
        val pageProbes = pageProbeCounts.computeIfAbsent(pageUrl) { AtomicInteger(0) }
        if (pageProbes.get() >= 20) return
        if (activeProbes.get() >= 3) return

        activeProbes.incrementAndGet()
        pageProbes.incrementAndGet()
        Log.i(COUNTER_TAG, "probe.run host=$host")

        scope.launch {
            try {
                withTimeout(5000) {
                    val reqBuilder = Request.Builder().url(url).get()
                    headers.forEach { (k, v) ->
                        if (!k.equals("range", ignoreCase = true)) {
                            reqBuilder.header(k, v)
                        }
                    }
                    reqBuilder.header("Range", "bytes=0-0")

                    httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        val ct = resp.header("Content-Type")?.lowercase() ?: ""
                        val clHeader = resp.header("Content-Range") ?: resp.header("Content-Length")
                        val size = parseProbeSize(clHeader)

                        if (size != null && size in 1L..299_999L) {
                            tinyRejectedKeys += generateKey(url)
                            return@withTimeout
                        }

                        val kind = when {
                            ct.startsWith("video/") -> CaptureKind.FILE
                            ct.startsWith("audio/") -> CaptureKind.AUDIO
                            ct.contains("mpegurl") -> CaptureKind.HLS
                            ct.contains("dash+xml") -> CaptureKind.DASH
                            else -> null
                        }
                        if (kind != null) {
                            recordCapture(url, kind, headers, pageUrl, host, sizeBytes = size)
                        }
                    }
                }
            } catch (e: TimeoutCancellationException) {
                Log.i(COUNTER_TAG, "probe.timeout host=$host")
            } catch (_: Exception) {
            } finally {
                activeProbes.decrementAndGet()
            }
        }
    }

    private fun probeFileOrAudioThreshold(
        url: String,
        knownKind: CaptureKind,
        headers: Map<String, String>,
        pageUrl: String,
        host: String,
    ) {
        val key = generateKey(url)
        if (tinyRejectedKeys.contains(key) || !pendingThresholdKeys.add(key)) return

        scope.launch {
            try {
                val probedSize = runCatching {
                    withTimeout(3000) {
                        val reqBuilder = Request.Builder().url(url).get()
                        headers.forEach { (k, v) ->
                            if (!k.equals("range", ignoreCase = true)) {
                                reqBuilder.header(k, v)
                            }
                        }
                        reqBuilder.header("Range", "bytes=0-0")
                        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                            parseProbeSize(resp.header("Content-Range") ?: resp.header("Content-Length"))
                        }
                    }
                }.getOrNull()

                if (probedSize != null && probedSize in 1L..299_999L) {
                    tinyRejectedKeys += key
                    return@launch
                }
                recordCapture(url, knownKind, headers, pageUrl, host, sizeBytes = probedSize)
            } finally {
                pendingThresholdKeys.remove(key)
            }
        }
    }

    private fun parseProbeSize(headerVal: String?): Long? {
        if (headerVal.isNullOrEmpty()) return null
        return try {
            if (headerVal.contains("/")) {
                headerVal.substringAfterLast("/").trim().toLongOrNull()
            } else {
                headerVal.trim().toLongOrNull()
            }
        } catch (_: Exception) {
            null
        }
    }

    // ── Entry Recording & Dedup ───────────────────────────────────────

    private fun recordCapture(
        url: String,
        kind: CaptureKind,
        headers: Map<String, String>,
        pageUrl: String,
        host: String,
        poster: String? = null,
        duration: Long? = null,
        sizeBytes: Long? = null,
        mediaTitle: String? = null,
    ) {
        val key = if (kind == CaptureKind.PAGE) pageUrl else generateKey(url)
        if (kind != CaptureKind.PAGE && sessionChildKeys.contains(key)) return
        if ((kind == CaptureKind.FILE || kind == CaptureKind.AUDIO) &&
            ((sizeBytes != null && sizeBytes in 1L..299_999L) || tinyRejectedKeys.contains(key))
        ) return

        val meta = pageMetadata[pageUrl]
        val resolvedTitle = meta?.first ?: mediaTitle ?: "Video from $host"
        val resolvedPoster = poster ?: meta?.second

        scope.launch {
            try {
                if (kind != CaptureKind.PAGE) {
                    fallbackJobs[pageUrl]?.cancel()
                    capturedVideoDao.deleteFallbackPages(pageUrl)
                }

                val encHeaders = HeaderEncryption.encrypt(headers)
                val item = CapturedVideo(
                    key = key,
                    sessionId = sessionId,
                    pageUrl = pageUrl,
                    pageTitle = meta?.first,
                    title = resolvedTitle,
                    host = host,
                    kind = kind,
                    url = url,
                    headersEnc = encHeaders,
                    posterUrl = resolvedPoster,
                    durationMs = duration,
                    sizeBytes = sizeBytes,
                    resolveState = ResolveState.PENDING,
                )

                val (rowId, needsResolve) = capturedVideoDao.upsertEntry(item)
                capturedVideoDao.trimPageGroup(pageUrl, 30)
                if (needsResolve) {
                    Log.i(COUNTER_TAG, "entries.created host=$host")
                    enqueueResolution(rowId)
                } else {
                    Log.i(COUNTER_TAG, "entries.deduped host=$host")
                }
            } catch (_: Exception) {}
        }
    }

    private fun ensureNewPipePageCapture(pageUrl: String) {
        val uri = try { Uri.parse(pageUrl) } catch (_: Exception) { null }
        val host = uri?.host ?: "youtube.com"
        val meta = pageMetadata[pageUrl]
        val title = meta?.first ?: "Video from $host"
        val poster = meta?.second

        scope.launch {
            try {
                val item = CapturedVideo(
                    key = pageUrl,
                    sessionId = sessionId,
                    pageUrl = pageUrl,
                    pageTitle = meta?.first,
                    title = title,
                    host = host,
                    kind = CaptureKind.PAGE,
                    url = pageUrl,
                    headersEnc = null, // No headers for NewPipe stream pages (§3.5)
                    posterUrl = poster,
                    resolveState = ResolveState.PENDING,
                )
                val (rowId, needsResolve) = capturedVideoDao.upsertEntry(item)
                if (needsResolve) {
                    Log.i(COUNTER_TAG, "entries.created host=$host")
                    enqueueResolution(rowId)
                } else {
                    Log.i(COUNTER_TAG, "entries.deduped host=$host")
                }
            } catch (_: Exception) {}
        }
    }

    fun destroy() {
        resolveQueue.close()
        fallbackJobs.values.forEach { it.cancel() }
        fallbackJobs.clear()
        scope.cancel()
    }

    // ── Helper Utilities ──────────────────────────────────────────────

    companion object {
        private const val COUNTER_TAG = "VidGrabCounter"

        private val VIDEO_EXTENSIONS = listOf(".mp4", ".m4v", ".webm", ".mkv", ".mov", ".flv", ".3gp")
        private val AUDIO_EXTENSIONS = listOf(".mp3", ".m4a", ".aac", ".ogg", ".opus", ".wav", ".flac")
        private val NON_MEDIA_EXTENSIONS = listOf(
            ".js", ".css", ".html", ".json", ".png", ".jpg", ".jpeg",
            ".gif", ".webp", ".svg", ".ico", ".woff", ".woff2", ".ttf"
        )
        private val SEGMENT_EXTENSIONS = listOf(
            ".ts", ".m4s", ".cmfv", ".cmfa", ".vtt", ".webvtt", ".srt", ".key"
        )
        private val VOLATILE_QUERY_PARAMS = setOf(
            "token", "expires", "expire", "exp", "sig", "signature",
            "hmac", "hdnts", "policy", "key-pair-id", "_", "t", "ts"
        )

        fun cleanPageGroup(url: String): String {
            val idx = url.indexOf('#')
            return if (idx != -1) url.substring(0, idx) else url
        }

        fun isSegmentUrl(url: String, path: String): Boolean {
            val pathLower = path.lowercase()
            if (SEGMENT_EXTENSIONS.any { pathLower.endsWith(it) }) return true
            val urlLower = url.lowercase()
            return urlLower.contains("/seg-") || urlLower.contains("/segment") || urlLower.contains("videoplayback")
        }

        fun isNewPipeStreamPage(url: String): Boolean {
            return try {
                val service = NewPipe.getServiceByUrl(url)
                service.getLinkTypeByUrl(url) == StreamingService.LinkType.STREAM
            } catch (_: Exception) {
                val u = Uri.parse(url)
                val host = u.host?.lowercase() ?: ""
                if (host.contains("youtube.com") || host.contains("youtu.be")) {
                    val path = u.path ?: ""
                    path.contains("/watch") || path.contains("/shorts/") || host == "youtu.be"
                } else false
            }
        }

        /** §3.5 Handoff table: constructs exact router headers for a CapturedVideo entry. */
        fun buildRouterHeaders(entry: CapturedVideo, forceBrowserCookies: Boolean = false): RequestHeaders {
            val isNewPipePage = entry.kind == CaptureKind.PAGE && isNewPipeStreamPage(entry.url)
            if (!forceBrowserCookies && isNewPipePage) {
                return RequestHeaders()
            }
            val decrypted = HeaderEncryption.decrypt(entry.headersEnc)
            if (entry.kind == CaptureKind.PAGE) {
                val cookie = if (forceBrowserCookies || decrypted["Cookie"].isNullOrBlank()) {
                    BrowserCookieHelper.extractWebViewCookies(entry.url, decrypted["Cookie"])
                } else {
                    decrypted["Cookie"]
                }
                return RequestHeaders(
                    referer = decrypted["Referer"] ?: entry.pageUrl,
                    // For YouTube yt-dlp Innertube clients (tv_downgraded/web), keep client default UA unless explicit
                    userAgent = if (isNewPipePage) null else decrypted["User-Agent"],
                    cookie = cookie,
                )
            }
            return RequestHeaders(
                origin = decrypted["Origin"],
                referer = decrypted["Referer"],
                userAgent = decrypted["User-Agent"],
                cookie = decrypted["Cookie"],
                custom = decrypted.filterKeys {
                    it !in setOf("Origin", "Referer", "User-Agent", "Cookie")
                }.map { CustomHeader(it.key, it.value) }
            )
        }

        fun buildRouterHeadersForUrl(url: String, pageUrl: String, forceBrowserCookies: Boolean): RequestHeaders {
            if (!forceBrowserCookies) return RequestHeaders()
            val cookie = BrowserCookieHelper.extractWebViewCookies(url)
            return RequestHeaders(
                referer = pageUrl.ifBlank { url },
                cookie = cookie,
            )
        }

        /**
         * Key calculation (§3.4): origin + path + sorted non-volatile query params.
         */
        fun generateKey(urlString: String): String {
            return try {
                val uri = URI(urlString)
                val base = "${uri.scheme}://${uri.host ?: ""}${if (uri.port != -1) ":${uri.port}" else ""}${uri.path ?: ""}"
                val query = uri.query
                if (query.isNullOrEmpty()) return base

                val pairs = query.split('&')
                    .mapNotNull {
                        val eq = it.indexOf('=')
                        if (eq == -1) null
                        else it.substring(0, eq) to it.substring(eq + 1)
                    }
                    .filter { (k, _) ->
                        val lower = k.lowercase()
                        !VOLATILE_QUERY_PARAMS.contains(lower) && !lower.startsWith("x-amz-")
                    }
                    .sortedBy { it.first }

                if (pairs.isEmpty()) base else "$base?${pairs.joinToString("&") { "${it.first}=${it.second}" }}"
            } catch (_: Exception) {
                urlString
            }
        }
    }
}
