package com.videodownloader.app.data.engine

import android.content.Context
import android.util.Log
import com.videodownloader.app.data.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.playlist.PlaylistInfo as NpPlaylistInfo
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.ContentAvailability
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.VideoStream
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure-Java video extraction engine using NewPipe Extractor.
 * Works on any CPU architecture (x86_64, arm64, etc.) because it has no native code.
 *
 * Used as a fallback when yt-dlp can't run (e.g. x86_64 emulators that can't
 * execute the ARM64 Python interpreter bundled by youtubedl-android).
 *
 * Supports: YouTube, SoundCloud, PeerTube, Bandcamp, media.ccc.de
 */
class NewPipeEngine(private val appContext: Context) {

    companion object {
        private const val TAG = "NewPipeEngine"

        @Volatile
        private var initialized = false

        private val httpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectionPool(okhttp3.ConnectionPool(32, 5, TimeUnit.MINUTES))
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }

        private const val PROGRESS_EMIT_INTERVAL_MS = 120L
        private const val IO_BUFFER_BYTES = 131072 // 128 KB

        // Dedicated HTTP/1.1 client for multi-slice downloads so worker coroutines open distinct TCP connections
        // instead of sharing one throttled HTTP/2 multiplexed socket.
        private val sliceHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
                .connectionPool(okhttp3.ConnectionPool(48, 5, TimeUnit.MINUTES))
                .dispatcher(okhttp3.Dispatcher().apply {
                    maxRequests = 64
                    maxRequestsPerHost = 64
                })
                .connectTimeout(25, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .retryOnConnectionFailure(true)
                .build()
        }

        fun ensureInitialized() {
            if (!initialized) {
                synchronized(this) {
                    if (!initialized) {
                        NewPipe.init(NewPipeDownloader.INSTANCE, Localization("en", "US"))
                        initialized = true
                        Log.i(TAG, "NewPipe Extractor initialized")
                    }
                }
            }
        }

        fun isSupported(url: String): Boolean = runCatching {
            ensureInitialized()
            NewPipe.getServiceByUrl(url) != null
        }.getOrDefault(false)

        internal fun computeWorkerCount(isGooglevideo: Boolean, threadCount: Int): Int =
            if (isGooglevideo) threadCount.coerceIn(1, 12) else threadCount.coerceIn(1, 32)

        internal fun computeSliceSizeBytes(isGooglevideo: Boolean, totalBytes: Long): Long = when {
            isGooglevideo && totalBytes > 32L * 1024L * 1024L -> 4L * 1024L * 1024L
            isGooglevideo -> 2L * 1024L * 1024L
            totalBytes > 32L * 1024L * 1024L -> 2L * 1024L * 1024L
            else -> 1024L * 1024L
        }
    }

    data class FastPlaylistMetadata(
        val playlistId: String,
        val title: String,
        val sourceLabel: String,
        val entries: List<PlaylistEntry>,
        val unavailableCount: Int,
        val truncated: Boolean,
        val firstThumbnailUrl: String?,
    )

    suspend fun extractPlaylistMetadata(url: String, maxEntries: Int): FastPlaylistMetadata = withContext(Dispatchers.IO) {
        ensureInitialized()
        val service = NewPipe.getServiceByUrl(url)
            ?: throw IllegalArgumentException("URL not supported by NewPipe")
        val info = NpPlaylistInfo.getInfo(service, url)
        val rawItems = mutableListOf<StreamInfoItem>()
        rawItems += info.relatedItems.orEmpty()
        var nextPage = info.nextPage
        while (nextPage != null && rawItems.size <= maxEntries) {
            val page = NpPlaylistInfo.getMoreItems(service, url, nextPage)
            val pageItems = page.items.orEmpty()
            if (pageItems.isEmpty()) break
            rawItems += pageItems
            nextPage = page.nextPage
        }

        val truncated = rawItems.size > maxEntries
        val limit = minOf(rawItems.size, maxEntries)
        val playable = mutableListOf<PlaylistEntry>()
        var unavailableCount = 0

        for (i in 0 until limit) {
            val item = rawItems[i]
            val title = item.name?.trim().orEmpty()
            val itemUrl = item.url?.trim().orEmpty()
            val avail = runCatching { item.contentAvailability }.getOrNull()
            val isUnavailableTitle = title.equals("[Private video]", ignoreCase = true) ||
                title.equals("[Deleted video]", ignoreCase = true) ||
                title.equals("[Unavailable video]", ignoreCase = true)
            val isUnavailableAvail = avail == ContentAvailability.MEMBERSHIP ||
                avail == ContentAvailability.PAID ||
                avail == ContentAvailability.UPCOMING

            if (itemUrl.isBlank() || isUnavailableTitle || isUnavailableAvail) {
                unavailableCount++
                continue
            }

            val vidId = Regex("[?&]v=([^&#]+)").find(itemUrl)?.groupValues?.get(1)
                ?: itemUrl.substringBefore('?').substringAfterLast('/').takeIf { it.isNotBlank() }
                ?: "item_$i"
            val thumb = item.thumbnails?.lastOrNull()?.url?.ifBlank { null }
            val durMs = if (item.duration > 0L) item.duration * 1000L else null

            playable += PlaylistEntry(
                id = vidId,
                title = title.ifBlank { "Video ${playable.size + 1}" },
                url = itemUrl,
                thumbnailUrl = thumb,
                durationMs = durMs,
                playlistIndex = playable.size,
            )
        }

        val host = runCatching { android.net.Uri.parse(url).host.orEmpty() }.getOrDefault("")
        val sourceName = when {
            host.contains("youtube.com") || host.contains("youtu.be") -> "YouTube"
            host.contains("soundcloud.com") -> "SoundCloud"
            host.contains("vimeo.com") -> "Vimeo"
            else -> service.serviceInfo?.name?.ifBlank { null } ?: host.removePrefix("www.").ifBlank { "Web" }
        }
        val firstThumb = info.thumbnails?.lastOrNull()?.url?.ifBlank { null }
            ?: playable.firstNotNullOfOrNull { it.thumbnailUrl }

        FastPlaylistMetadata(
            playlistId = info.id?.ifBlank { null } ?: UUID.randomUUID().toString(),
            title = info.name?.ifBlank { null } ?: "Playlist",
            sourceLabel = sourceName,
            entries = playable,
            unavailableCount = unavailableCount,
            truncated = truncated,
            firstThumbnailUrl = firstThumb,
        )
    }

    suspend fun extract(url: String, headers: RequestHeaders): RouteResult = withContext(Dispatchers.IO) {
        try {
            ensureInitialized()

            Log.i(TAG, "Extracting: $url")
            val streamInfo = StreamInfo.getInfo(url)
            Log.i(TAG, "Got StreamInfo: title=${streamInfo.name}, " +
                    "videoStreams=${streamInfo.videoStreams?.size ?: 0}, " +
                    "videoOnlyStreams=${streamInfo.videoOnlyStreams?.size ?: 0}, " +
                    "audioStreams=${streamInfo.audioStreams?.size ?: 0}")

            val mix = mutableListOf<StreamFormat>()
            val videoOnly = mutableListOf<StreamFormat>()
            val audioOnly = mutableListOf<StreamFormat>()

            val durationSec = streamInfo.duration

            // Muxed video+audio streams
            streamInfo.videoStreams?.forEach { vs ->
                val sf = videoStreamToFormat(vs, StreamKind.MIX, durationSec)
                if (sf != null) mix.add(sf)
            }

            // Video-only streams (DASH/adaptive)
            streamInfo.videoOnlyStreams?.forEach { vs ->
                val sf = videoStreamToFormat(vs, StreamKind.VIDEO_ONLY, durationSec)
                if (sf != null) videoOnly.add(sf)
            }

            // Audio-only streams (ignore any mhtml or non-audio formats); enforce unique IDs across multi-audio tracks
            val usedAudioIds = mutableSetOf<String>()
            streamInfo.audioStreams?.forEach { aus ->
                if (aus.format?.name?.contains("mhtml", ignoreCase = true) == true) return@forEach
                val sf = audioStreamToFormat(aus, durationSec, usedAudioIds)
                if (sf != null) audioOnly.add(sf)
            }

            if (mix.isEmpty() && videoOnly.isEmpty() && audioOnly.isEmpty()) {
                return@withContext RouteResult.EmptyFormatList
            }

            // Get thumbnail URL
            val thumbnailUrl = streamInfo.thumbnails?.firstOrNull()?.url

            val subtitles = streamInfo.subtitles?.mapNotNull { sub ->
                val subUrl = sub.url ?: return@mapNotNull null
                val langCode = sub.languageTag ?: sub.locale?.language ?: "en"
                val langLabel = sub.displayLanguageName ?: sub.name ?: langCode
                SubtitleTrack(
                    languageCode = langCode,
                    languageLabel = langLabel,
                    isAutoGenerated = sub.isAutoGenerated,
                    url = subUrl,
                )
            }.orEmpty()

            val sortedAudioOnly = sortAudioStreamsByPreference(audioOnly)

            RouteResult.Fetched(
                FetchResult(
                    sourceUrl = url,
                    pageTitle = streamInfo.name,
                    thumbnailUrl = thumbnailUrl,
                    mixStreams = mix.sortedByDescending { it.effectiveResolutionPx },
                    videoOnlyStreams = videoOnly.sortedByDescending { it.effectiveResolutionPx },
                    audioOnlyStreams = sortedAudioOnly,
                    subtitles = subtitles,
                    headers = headers,
                    durationMs = if (durationSec > 0) durationSec * 1000L else null,
                    rawStreamCount = mix.size + videoOnly.size + audioOnly.size + subtitles.size,
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Extraction failed: ${e.message}", e)
            DownloadRouter.classifyErrorMessage(e.message ?: e.toString())
        }
    }

    /**
     * Downloads a stream URL directly via HTTP using OkHttp with multi-threaded parallel chunking
     * according to the user's thread setting (default 4, range 1-32) when Range: bytes is supported.
     * Full pause/resume is supported by persisting individual chunk temp files.
     */
    suspend fun download(
        downloadId: String,
        stream: StreamFormat,
        headers: RequestHeaders,
        outputDir: String,
        threadCount: Int = 4,
        onProgress: (percent: Int, speedBps: Long, etaSec: Long?) -> Unit,
    ): EngineDownloadResult = withContext(Dispatchers.IO) {
        try {
            val downloadUrl = stream.directUrl.trim()
            if (!downloadUrl.startsWith("http://", ignoreCase = true) &&
                !downloadUrl.startsWith("https://", ignoreCase = true)
            ) {
                return@withContext EngineDownloadResult.Failure("Invalid direct URL for this stream")
            }

            val outDir = File(outputDir)
            outDir.mkdirs()

            val ext = stream.container.ifBlank { "mp4" }
            val partType = stream.kind.name.lowercase()
            val safeId = stream.id.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val finalFile = File(outDir, "dl_${downloadId}_${partType}_${safeId}.$ext")

            val isGooglevideo = downloadUrl.contains("googlevideo.com", ignoreCase = true)
            val fallbackDesktopUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
            val userAgent = if (isGooglevideo) {
                when {
                    YoutubeParsingHelper.isVisionOsStreamingUrl(downloadUrl) ||
                        Regex("""[?&]c=VISIONOS(?:&|$)""").containsMatchIn(downloadUrl) ->
                        YoutubeParsingHelper.getVisionOsUserAgent(Localization("en", "US"))
                    Regex("""[?&]c=IOS(?:&|$)""").containsMatchIn(downloadUrl) ->
                        "com.google.ios.youtube/19.29.1 (iPhone16,2; U; CPU iOS 17_5_1 like Mac OS X;)"
                    Regex("""[?&]c=ANDROID(?:&|$)""").containsMatchIn(downloadUrl) ->
                        "com.google.android.youtube/19.29.37 (Linux; U; Android 14; en_US) gzip"
                    else ->
                        headers.userAgent?.ifBlank { null } ?: fallbackDesktopUa
                }
            } else {
                headers.userAgent?.ifBlank { null } ?: fallbackDesktopUa
            }

            val partFile = File(outDir, "dl_${downloadId}_${partType}_${safeId}.part")
            val journalFile = File(outDir, "dl_${downloadId}_${partType}_${safeId}.journal")

            // Step 1: Probe total length and check Range support using a 0-0 range request
            var totalContentLength = stream.estimatedSizeBytes ?: -1L
            var supportsRange = false
            var terminalHttpCode: Int? = null

            try {
                val probeReq = okhttp3.Request.Builder()
                    .url(downloadUrl)
                    .header("User-Agent", userAgent)
                    .header("Range", "bytes=0-0")
                    .apply {
                        if (!downloadUrl.contains("googlevideo.com")) {
                            headers.referer?.let { header("Referer", it) }
                            headers.cookie?.let { header("Cookie", it) }
                            headers.origin?.let { header("Origin", it) }
                            headers.custom.forEach { header(it.key, it.value) }
                        }
                    }
                    .build()

                httpClient.newCall(probeReq).execute().use { probeResp ->
                    when {
                        probeResp.code == 403 || probeResp.code == 410 -> {
                            terminalHttpCode = probeResp.code
                        }
                        probeResp.code == 206 -> {
                            supportsRange = true
                            val cr = probeResp.header("Content-Range")
                            val lengthFromCr = cr?.substringAfterLast('/')?.trim()?.toLongOrNull()
                            if (lengthFromCr != null && lengthFromCr > 0) {
                                totalContentLength = lengthFromCr
                            }
                        }
                        probeResp.isSuccessful -> {
                            supportsRange = probeResp.header("Accept-Ranges").equals("bytes", ignoreCase = true)
                            val cl = probeResp.body?.contentLength() ?: -1L
                            if (cl > 0) totalContentLength = cl
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Range probe failed: ${e.message}")
            }

            if (terminalHttpCode != null) {
                return@withContext EngineDownloadResult.Failure("HTTP $terminalHttpCode: Forbidden")
            }

            // Already completed?
            if (finalFile.exists() && finalFile.length() > 0 && (totalContentLength <= 0 || finalFile.length() >= totalContentLength)) {
                onProgress(100, 0L, 0L)
                return@withContext EngineDownloadResult.Success(finalFile.absolutePath)
            }

            // Prevent HTTP 416 / corrupt zero gaps when resuming across non-Range or size-changed fallback
            if ((!supportsRange || totalContentLength <= 256 * 1024L) && journalFile.exists()) {
                runCatching { journalFile.delete() }
                runCatching { partFile.delete() }
            }
            if (supportsRange && totalContentLength > 0 && partFile.exists() && !journalFile.exists() && partFile.length() >= totalContentLength) {
                runCatching { partFile.delete() }
            }

            val rawWorkers = computeWorkerCount(isGooglevideo, threadCount)
            val sliceSize = computeSliceSizeBytes(isGooglevideo, totalContentLength)

            var trySequentialFallback = false
            var sliceFatalError: String? = null

            if (supportsRange && totalContentLength > 256 * 1024L && rawWorkers > 1) {
                val workerCount = rawWorkers
                val totalSlices = ((totalContentLength + sliceSize - 1) / sliceSize).toInt()
                val completedSlices = ConcurrentHashMap.newKeySet<Int>()

                if (partFile.exists() && journalFile.exists()) {
                    runCatching {
                        journalFile.readLines().mapNotNull { it.trim().toIntOrNull() }.forEach {
                            if (it in 0 until totalSlices) completedSlices.add(it)
                        }
                    }
                }

                if (completedSlices.size >= totalSlices && partFile.exists() && partFile.length() >= totalContentLength) {
                    journalFile.delete()
                    partFile.renameTo(finalFile)
                    onProgress(100, 0L, 0L)
                    return@withContext EngineDownloadResult.Success(finalFile.absolutePath)
                }

                val raf = RandomAccessFile(partFile, "rw")
                if (raf.length() < totalContentLength) {
                    raf.setLength(totalContentLength)
                }
                val fileChannel = raf.channel

                var initialDownloaded = 0L
                for (s in completedSlices) {
                    val sStart = s * sliceSize
                    val sEnd = minOf((s + 1) * sliceSize - 1, totalContentLength - 1)
                    if (sStart <= sEnd) {
                        initialDownloaded += (sEnd - sStart + 1)
                    }
                }

                val totalDownloaded = AtomicLong(initialDownloaded)
                val lastEmitMs = AtomicLong(0L)
                val startTime = System.currentTimeMillis()
                val fatalHttpError = java.util.concurrent.atomic.AtomicReference<String?>(null)
                val lastSliceReason = java.util.concurrent.atomic.AtomicReference<String?>(null)

                val sliceChannel = Channel<Int>(Channel.UNLIMITED)
                for (s in 0 until totalSlices) {
                    if (s !in completedSlices) {
                        sliceChannel.trySend(s)
                    }
                }
                sliceChannel.close()

                val journalWriter = BufferedWriter(FileWriter(journalFile, true))
                try {
                    coroutineScope {
                        val workers = (0 until workerCount).map {
                            async(Dispatchers.IO) {
                                val buffer = ByteArray(IO_BUFFER_BYTES)
                                for (sliceIdx in sliceChannel) {
                                    if (fatalHttpError.get() != null) break
                                    val sliceStart = sliceIdx * sliceSize
                                    val sliceEnd = minOf((sliceIdx + 1) * sliceSize - 1, totalContentLength - 1)
                                    if (sliceStart > sliceEnd) continue
                                    val expectedBytes = sliceEnd - sliceStart + 1

                                    var success = false
                                    var attempts = 0
                                    while (attempts < 4 && !success && fatalHttpError.get() == null) {
                                        attempts++
                                        var bytesAddedThisAttempt = 0L
                                        try {
                                            val reqBuilder = okhttp3.Request.Builder()
                                                .url(downloadUrl)
                                                .header("User-Agent", userAgent)
                                                .header("Range", "bytes=$sliceStart-$sliceEnd")
                                                .header("Connection", "keep-alive")

                                            if (!isGooglevideo) {
                                                headers.referer?.let { reqBuilder.header("Referer", it) }
                                                headers.cookie?.let { reqBuilder.header("Cookie", it) }
                                                headers.origin?.let { reqBuilder.header("Origin", it) }
                                                headers.custom.forEach { reqBuilder.header(it.key, it.value) }
                                            }

                                            sliceHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                                                if (resp.code == 403 || resp.code == 410 || resp.code == 401) {
                                                    val msg = "HTTP ${resp.code}: Forbidden"
                                                    fatalHttpError.compareAndSet(null, msg)
                                                    return@use
                                                }
                                                if (resp.code != 206 && !resp.isSuccessful) {
                                                    lastSliceReason.set("HTTP ${resp.code} on slice $sliceIdx")
                                                    return@use
                                                }
                                                val body = resp.body ?: run {
                                                    lastSliceReason.set("Empty body on slice $sliceIdx")
                                                    return@use
                                                }
                                                val streamIn = body.byteStream()
                                                var slicePos = sliceStart
                                                var read: Int

                                                while (streamIn.read(buffer).also { read = it } != -1) {
                                                    val byteBuffer = ByteBuffer.wrap(buffer, 0, read)
                                                    while (byteBuffer.hasRemaining()) {
                                                        val written = fileChannel.write(byteBuffer, slicePos)
                                                        slicePos += written
                                                    }
                                                    bytesAddedThisAttempt += read.toLong()
                                                    val currentTotal = totalDownloaded.addAndGet(read.toLong())
                                                    val now = System.currentTimeMillis()
                                                    val prevEmit = lastEmitMs.get()
                                                    val done = totalContentLength > 0 && currentTotal >= totalContentLength
                                                    if (done || (now - prevEmit >= PROGRESS_EMIT_INTERVAL_MS && lastEmitMs.compareAndSet(prevEmit, now))) {
                                                        val elapsed = now - startTime
                                                        val bytesSinceStart = (currentTotal - initialDownloaded).coerceAtLeast(0L)
                                                        val speedBps = if (elapsed > 0 && bytesSinceStart > 0) bytesSinceStart * 1000 / elapsed else 0L
                                                        val percent = if (totalContentLength > 0) (currentTotal * 100 / totalContentLength).toInt() else -1
                                                        val etaSec = if (speedBps > 0 && totalContentLength > 0 && totalContentLength > currentTotal) {
                                                            (totalContentLength - currentTotal) / speedBps
                                                        } else null
                                                        onProgress(percent.coerceIn(0, 100), speedBps, etaSec)
                                                    }
                                                }

                                                if (slicePos - sliceStart == expectedBytes) {
                                                    success = true
                                                    completedSlices.add(sliceIdx)
                                                    synchronized(journalWriter) {
                                                        journalWriter.write("$sliceIdx\n")
                                                        journalWriter.flush()
                                                    }
                                                } else {
                                                    lastSliceReason.set("Short slice $sliceIdx (${slicePos - sliceStart}/$expectedBytes)")
                                                }
                                            }
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            lastSliceReason.set(e.message ?: e.javaClass.simpleName)
                                            Log.w(TAG, "Slice $sliceIdx attempt $attempts error: ${e.message}")
                                        }
                                        if (!success) {
                                            if (bytesAddedThisAttempt > 0L) {
                                                totalDownloaded.addAndGet(-bytesAddedThisAttempt)
                                            }
                                            if (fatalHttpError.get() == null && attempts < 4) {
                                                kotlinx.coroutines.delay(350L * attempts)
                                            }
                                        }
                                    }
                                    val fatal = fatalHttpError.get()
                                    if (fatal != null) {
                                        throw Exception(fatal)
                                    }
                                    if (!success) {
                                        val why = lastSliceReason.get()?.let { ": $it" }.orEmpty()
                                        throw Exception("Failed to download slice $sliceIdx after $attempts attempts$why")
                                    }
                                }
                            }
                        }
                        workers.awaitAll()
                    }

                    runCatching { journalWriter.close() }
                    fileChannel.close()
                    raf.close()
                    journalFile.delete()

                    if (partFile.exists() && partFile.length() > 0) {
                        partFile.renameTo(finalFile)
                    }

                    Log.i(TAG, "Burst slice download complete ($workerCount workers): ${finalFile.absolutePath} ($totalContentLength bytes)")
                    return@withContext EngineDownloadResult.Success(finalFile.absolutePath)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val errMsg = fatalHttpError.get() ?: e.message ?: e.toString()
                    Log.w(TAG, "Multi-slice transfer ended with '$errMsg'")
                    val lower = errMsg.lowercase()
                    if (lower.contains("410") || lower.contains("401")) {
                        sliceFatalError = errMsg
                    } else {
                        // Fall back cleanly once to single-stream HTTP/2 sequential transfer (also handles edge 403s on burst HTTP/1.1 slices)
                        sliceFatalError = errMsg
                        trySequentialFallback = true
                        runCatching { journalWriter.close() }
                        runCatching { journalFile.delete() }
                        runCatching { partFile.delete() }
                    }
                } finally {
                    runCatching { journalWriter.close() }
                    runCatching { fileChannel.close() }
                    runCatching { raf.close() }
                }
            } else {
                trySequentialFallback = true
            }

            if (sliceFatalError != null && !trySequentialFallback) {
                return@withContext EngineDownloadResult.Failure(sliceFatalError!!)
            }

            run {
                // Single thread / sequential streaming with HTTP Range resume fallback
                val existingBytes = if (partFile.exists() && supportsRange) partFile.length() else 0L

                val reqBuilder = okhttp3.Request.Builder()
                    .url(downloadUrl)
                    .header("User-Agent", userAgent)

                if (supportsRange && existingBytes > 0) {
                    reqBuilder.header("Range", "bytes=$existingBytes-")
                }

                if (!downloadUrl.contains("googlevideo.com")) {
                    headers.referer?.let { reqBuilder.header("Referer", it) }
                    headers.cookie?.let { reqBuilder.header("Cookie", it) }
                    headers.origin?.let { reqBuilder.header("Origin", it) }
                    headers.custom.forEach { reqBuilder.header(it.key, it.value) }
                }

                val response = httpClient.newCall(reqBuilder.build()).execute()
                if (!response.isSuccessful) {
                    return@withContext EngineDownloadResult.Failure("HTTP ${response.code}: ${response.message}")
                }

                val body = response.body ?: return@withContext EngineDownloadResult.Failure("Empty response body")
                val isAppend = (response.code == 206)
                val totalExpected = if (totalContentLength > 0) totalContentLength else body.contentLength()
                var totalRead = if (isAppend) existingBytes else 0L
                val startTime = System.currentTimeMillis()
                var lastSeqEmitMs = 0L
                val buffer = ByteArray(IO_BUFFER_BYTES)

                body.byteStream().use { inputStream ->
                    java.io.FileOutputStream(partFile, isAppend).use { out ->
                        var bytesRead: Int
                        while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                            out.write(buffer, 0, bytesRead)
                            totalRead += bytesRead

                            val now = System.currentTimeMillis()
                            val done = totalExpected > 0 && totalRead >= totalExpected
                            if (done || now - lastSeqEmitMs >= PROGRESS_EMIT_INTERVAL_MS) {
                                lastSeqEmitMs = now
                                val elapsed = now - startTime
                                val bytesSinceStart = totalRead - existingBytes
                                val speedBps = if (elapsed > 0 && bytesSinceStart > 0) bytesSinceStart * 1000 / elapsed else 0L
                                val percent = if (totalExpected > 0) (totalRead * 100 / totalExpected).toInt() else -1
                                val etaSec = if (speedBps > 0 && totalExpected > 0 && totalExpected > totalRead) {
                                    (totalExpected - totalRead) / speedBps
                                } else null

                                onProgress(percent.coerceIn(0, 100), speedBps, etaSec)
                            }
                        }
                    }
                }

                if (partFile.exists() && partFile.length() > 0) {
                    partFile.renameTo(finalFile)
                }

                Log.i(TAG, "Sequential download complete: ${finalFile.absolutePath} ($totalRead bytes)")
                EngineDownloadResult.Success(finalFile.absolutePath)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Download failed: ${e.message}", e)
            EngineDownloadResult.Failure(e.message ?: e.toString())
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    private fun videoStreamToFormat(vs: VideoStream, kind: StreamKind, durationSec: Long = 0): StreamFormat? {
        val url = vs.content ?: return null
        if (url.isBlank()) return null

        val formatName = vs.format?.name ?: "mp4"
        if (formatName.contains("mhtml", ignoreCase = true)) return null

        val container = when (formatName.lowercase()) {
            "mpeg-4", "mp4" -> "mp4"
            "webm" -> "webm"
            "3gp" -> "3gp"
            else -> formatName.lowercase()
        }

        val height = when {
            vs.height > 0 -> vs.height
            vs.formatId == 18 -> 360
            vs.formatId == 22 -> 720
            else -> Regex("(\\d{3,4})p").find(vs.resolution.orEmpty())?.groupValues?.get(1)?.toIntOrNull() ?: 0
        }

        val quality = if (height > 0) "${height}p" else vs.resolution ?: "video"
        val bitrate = runCatching { vs.bitrate }.getOrNull() ?: 0
        val size = estimateSize(url, durationSec, bitrate)

        val realItag = runCatching { vs.itagItem?.id }.getOrNull()?.takeIf { it > 0 } ?: vs.formatId
        val codecName = vs.codec?.ifBlank { null } ?: if (container == "mp4") "avc1" else "vp9"

        return StreamFormat(
            id = "np_${kind.name.lowercase()}_${height}p_${realItag}",
            kind = kind,
            qualityLabel = quality,
            codec = codecName,
            container = container,
            estimatedSizeBytes = size,
            effectiveResolutionPx = height,
            bitrateBps = bitrate.toLong(),
            directUrl = url,
            isAdaptiveManifest = false,
        )
    }

    private fun audioStreamToFormat(
        aus: AudioStream,
        durationSec: Long = 0,
        usedIds: MutableSet<String> = mutableSetOf(),
    ): StreamFormat? {
        val url = aus.content ?: return null
        if (url.isBlank()) return null

        val formatName = aus.format?.name ?: "m4a"
        if (formatName.contains("mhtml", ignoreCase = true)) return null

        val container = when (formatName.lowercase()) {
            "m4a", "aac" -> "m4a"
            "webm", "webm opus" -> "webm"
            "mp3" -> "mp3"
            "opus" -> "opus"
            else -> formatName.lowercase()
        }

        val rawBitrate = when {
            aus.averageBitrate > 0 -> aus.averageBitrate
            aus.bitrate > 0 -> aus.bitrate
            else -> 128
        }
        val bitrateBps = rawBitrate * 1000 // kbps to bps
        val size = estimateSize(url, durationSec, bitrateBps)

        val codecName = when {
            !aus.codec.isNullOrBlank() -> aus.codec
            container == "m4a" -> "mp4a.40.2"
            container == "webm" || container == "opus" -> "opus"
            else -> "unknown"
        }

        val locale = aus.audioLocale
        val langTag = locale?.toLanguageTag()?.takeIf { it != "und" }
        val rawLangName = locale?.getDisplayLanguage(java.util.Locale.ENGLISH)?.takeIf { it.isNotBlank() }
            ?: runCatching { aus.audioTrackName }.getOrNull()?.takeIf { it.isNotBlank() }
        val trackTypeName = runCatching { aus.audioTrackType?.name }.getOrNull()
        val isDefault = trackTypeName == null || trackTypeName == "ORIGINAL"
        val typeSuffix = when (trackTypeName) {
            "ORIGINAL" -> "Original"
            "DUBBED" -> "Dubbed"
            "DESCRIPTIVE" -> "Descriptive"
            "SECONDARY" -> "Secondary"
            else -> null
        }
        val langLabel = when {
            rawLangName != null && typeSuffix != null && !rawLangName.contains(typeSuffix, ignoreCase = true) ->
                "$rawLangName ($typeSuffix)"
            else -> rawLangName ?: typeSuffix
        }

        val langSlug = langTag?.lowercase()?.replace(Regex("[^a-z0-9]+"), "_")?.trim('_').orEmpty()
        val trackSlug = runCatching { aus.audioTrackId }.getOrNull()
            ?.lowercase()?.replace(Regex("[^a-z0-9]+"), "_")?.trim('_')?.take(24).orEmpty()
        val realItag = runCatching { aus.itagItem?.id }.getOrNull()?.takeIf { it > 0 } ?: aus.formatId
        val baseId = buildList {
            add("np_audio")
            add("${rawBitrate}kbps")
            add(container)
            add(realItag.toString())
            if (trackSlug.isNotBlank()) add(trackSlug)
            else if (langSlug.isNotBlank()) add(langSlug)
            if (typeSuffix != null) add(typeSuffix.lowercase())
        }.joinToString("_")
        var uniqueId = baseId
        var seq = 1
        while (!usedIds.add(uniqueId)) {
            uniqueId = "${baseId}_${seq++}"
        }

        return StreamFormat(
            id = uniqueId,
            kind = StreamKind.AUDIO_ONLY,
            qualityLabel = "$rawBitrate kbps",
            codec = codecName,
            container = container,
            estimatedSizeBytes = size,
            languageTag = langTag,
            languageLabel = langLabel,
            isDefaultLanguage = isDefault,
            bitrateBps = bitrateBps.toLong(),
            directUrl = url,
            isAdaptiveManifest = false,
        )
    }

    private fun estimateSize(url: String, durationSec: Long, bitrateBps: Int): Long? {
        val clenMatch = Regex("[?&]clen=([0-9]+)").find(url)
        val clen = clenMatch?.groupValues?.get(1)?.toLongOrNull()
        if (clen != null && clen > 0) return clen

        if (durationSec > 0 && bitrateBps > 0) {
            return (bitrateBps.toLong() * durationSec) / 8L
        }
        return null
    }
}
