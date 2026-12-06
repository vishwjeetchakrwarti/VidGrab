package com.videodownloader.app.data.engine

import android.util.Log
import com.videodownloader.app.data.model.SponsorBlockCategory
import com.videodownloader.app.data.model.SponsorBlockFilterSpec
import com.videodownloader.app.data.model.SponsorBlockStatus
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.io.File
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit

data class SponsorBlockSegment(
    val category: String,
    val actionType: String,
    val startSec: Double,
    val endSec: Double,
    val videoDuration: Double = 0.0,
)

data class KeepInterval(
    val startSec: Double,
    val endSec: Double?,
)

sealed class SponsorBlockFetchResult {
    data class Found(val segments: List<SponsorBlockSegment>) : SponsorBlockFetchResult()
    data object NoneAvailable : SponsorBlockFetchResult()
    data class Error(val message: String) : SponsorBlockFetchResult()
}

/**
 * Queries the public SponsorBlock API directly over HTTPS and trims / chapter-marks downloaded
 * local media via FFmpeg stream-copy (`libffmpeg.so`), bypassing yt-dlp's YouTube SABR 403s
 * while keeping NewPipe's fast multi-socket download and dual progress reporting intact.
 */
class SponsorBlockProcessor(
    private val ffmpegRemuxer: FfmpegRemuxer,
) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    fun fetchSegments(
        videoId: String,
        sbSpec: SponsorBlockFilterSpec,
    ): SponsorBlockFetchResult {
        val categories = (sbSpec.removeIds + sbSpec.markIds).toSet()
        if (categories.isEmpty()) return SponsorBlockFetchResult.NoneAvailable

        val categoriesJson = JSONArray(categories.toList()).toString()
        val actionTypes = if (sbSpec.markIds.isNotEmpty()) {
            listOf("skip", "poi")
        } else {
            listOf("skip")
        }
        val url = HttpUrl.Builder()
            .scheme("https")
            .host("sponsor.ajay.app")
            .addPathSegments("api/skipSegments")
            .addQueryParameter("videoID", videoId)
            .addQueryParameter("categories", categoriesJson)
            .addQueryParameter("actionTypes", JSONArray(actionTypes).toString())
            .build()

        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "VidGrab/1.0")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                when (resp.code) {
                    404 -> SponsorBlockFetchResult.NoneAvailable
                    200 -> {
                        val body = resp.body?.string().orEmpty()
                        val arr = JSONArray(body)
                        val segments = mutableListOf<SponsorBlockSegment>()
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            val category = obj.optString("category", "")
                            val actionType = obj.optString("actionType", "skip")
                            val segArr = obj.optJSONArray("segment") ?: continue
                            if (segArr.length() < 2) continue
                            val start = segArr.optDouble(0, -1.0)
                            val end = segArr.optDouble(1, -1.0)
                            if (start < 0.0 || end < 0.0) continue
                            val duration = obj.optDouble("videoDuration", 0.0)
                            val wantsRemove = actionType != "poi" && category in sbSpec.removeIds
                            val wantsMark = category in sbSpec.markIds
                            if (wantsRemove || wantsMark) {
                                segments += SponsorBlockSegment(
                                    category = category,
                                    actionType = actionType,
                                    startSec = start,
                                    endSec = end,
                                    videoDuration = duration,
                                )
                            }
                        }
                        if (segments.isEmpty()) {
                            SponsorBlockFetchResult.NoneAvailable
                        } else {
                            SponsorBlockFetchResult.Found(segments)
                        }
                    }
                    else -> SponsorBlockFetchResult.Error("HTTP ${resp.code}")
                }
            }
        } catch (e: Exception) {
            SponsorBlockFetchResult.Error(e.message ?: "SponsorBlock request failed")
        }
    }

    suspend fun applyToFile(
        filePath: String,
        segments: List<SponsorBlockSegment>,
        sbSpec: SponsorBlockFilterSpec,
        isAudioOnly: Boolean = false,
    ): SponsorBlockStatus {
        val file = File(filePath)
        if (!file.exists() || file.length() == 0L) return SponsorBlockStatus.FAILED

        val removeSegs = segments.filter { it.category in sbSpec.removeIds && it.actionType != "poi" }
        val markSegs = segments.filter { it.category in sbSpec.markIds }
        if (removeSegs.isEmpty() && markSegs.isEmpty()) return SponsorBlockStatus.NONE

        var appliedAny = false
        val mergedCuts = mergeRemoveIntervals(removeSegs)
        if (mergedCuts.isNotEmpty()) {
            val hintDuration = removeSegs.maxOfOrNull { it.videoDuration }?.takeIf { it > 1.0 }
            val keepIntervals = computeKeepIntervals(removeSegs, hintDuration)
            if (keepIntervals.isNotEmpty()) {
                val trimmed = ffmpegRemuxer.trimIntervals(file, keepIntervals, isAudioOnly = isAudioOnly)
                if (!trimmed) {
                    Log.w(TAG, "FFmpeg SponsorBlock trim failed for ${file.name}")
                    return SponsorBlockStatus.FAILED
                }
                appliedAny = true
            }
        }

        if (markSegs.isNotEmpty()) {
            val meta = buildChapterMetadataContent(
                markSegments = markSegs,
                removedIntervals = if (appliedAny) mergedCuts else emptyList(),
            )
            if (meta != null) {
                val marked = ffmpegRemuxer.applyChapterMetadata(file, meta)
                if (marked) {
                    appliedAny = true
                } else if (!appliedAny) {
                    return SponsorBlockStatus.FAILED
                }
            }
        }

        return if (appliedAny) SponsorBlockStatus.APPLIED else SponsorBlockStatus.NONE
    }

    companion object {
        private const val TAG = "SponsorBlockProcessor"
        private val LOOSE_YT_REGEX = Regex(
            """^https?://([^/?#]+)([^?#]*)(?:\?([^#]*))?""",
            RegexOption.IGNORE_CASE,
        )

        fun extractYouTubeVideoId(url: String): String? {
            val trimmed = url.trim()
            val parsed = runCatching { URI(trimmed) }.getOrNull()
            val match = LOOSE_YT_REGEX.find(trimmed)
            val host = (parsed?.host ?: match?.groupValues?.getOrNull(1)?.substringBefore(':'))
                ?.lowercase() ?: return null
            if (host != "youtube.com" && !host.endsWith(".youtube.com") && host != "youtu.be") {
                return null
            }
            val path = parsed?.path ?: match?.groupValues?.getOrNull(2).orEmpty()
            if (host == "youtu.be") {
                return path.trim('/').substringBefore('/').trim('\\').takeIf { it.isNotBlank() }
            }
            val rawQuery = parsed?.rawQuery ?: match?.groupValues?.getOrNull(3).orEmpty()
            val queryV = rawQuery
                .split('&')
                .firstNotNullOfOrNull { part ->
                    val eq = part.indexOf('=')
                    if (eq > 0 && part.substring(0, eq) == "v") {
                        part.substring(eq + 1).trim('\\').takeIf { it.isNotBlank() }
                    } else {
                        null
                    }
                }
            if (!queryV.isNullOrBlank()) return queryV

            val segs = path.trim('/').split('/')
            if (segs.size >= 2 && segs[0].lowercase() in listOf("shorts", "live", "embed")) {
                return segs[1].trim('\\').takeIf { it.isNotBlank() }
            }
            return null
        }

        internal fun mergeRemoveIntervals(removeSegments: List<SponsorBlockSegment>): List<Pair<Double, Double>> {
            val sorted = removeSegments
                .filter { it.actionType != "poi" }
                .map { maxOf(0.0, it.startSec) to it.endSec }
                .filter { (s, e) -> e - s > 0.15 }
                .sortedBy { it.first }
            if (sorted.isEmpty()) return emptyList()

            val merged = mutableListOf<Pair<Double, Double>>()
            var curStart = sorted.first().first
            var curEnd = sorted.first().second
            for (i in 1 until sorted.size) {
                val (s, e) = sorted[i]
                if (s <= curEnd + 0.25) {
                    curEnd = maxOf(curEnd, e)
                } else {
                    merged += curStart to curEnd
                    curStart = s
                    curEnd = e
                }
            }
            merged += curStart to curEnd
            return merged
        }

        fun computeKeepIntervals(
            removeSegments: List<SponsorBlockSegment>,
            videoDurationHint: Double? = null,
        ): List<KeepInterval> {
            val merged = mergeRemoveIntervals(removeSegments)
            if (merged.isEmpty()) return emptyList()

            val keeps = mutableListOf<KeepInterval>()
            var cursor = 0.0
            for ((rStart, rEnd) in merged) {
                if (rStart - cursor > 0.25) {
                    keeps += KeepInterval(cursor, rStart)
                }
                cursor = maxOf(cursor, rEnd)
            }

            val hint = videoDurationHint?.takeIf { it > 1.0 }
                ?: removeSegments.maxOfOrNull { it.videoDuration }?.takeIf { it > 1.0 }
            if (hint == null || (hint - cursor) > 0.40) {
                keeps += KeepInterval(cursor, null)
            }
            if (keeps.isEmpty()) return emptyList()
            if (keeps.size == 1 && keeps.first().startSec <= 0.15 && keeps.first().endSec == null) {
                return emptyList()
            }
            return keeps
        }

        fun buildChapterMetadataContent(
            markSegments: List<SponsorBlockSegment>,
            removedIntervals: List<Pair<Double, Double>>,
        ): String? {
            if (markSegments.isEmpty()) return null
            fun shiftTimestamp(origSec: Double): Double {
                var removedBefore = 0.0
                for ((rStart, rEnd) in removedIntervals) {
                    if (origSec <= rStart) break
                    removedBefore += (minOf(origSec, rEnd) - rStart).coerceAtLeast(0.0)
                }
                return (origSec - removedBefore).coerceAtLeast(0.0)
            }

            fun escapeMeta(value: String): String = value
                .replace("\\", "\\\\")
                .replace("=", "\\=")
                .replace(";", "\\;")
                .replace("#", "\\#")
                .replace("\n", " ")

            val sb = StringBuilder(";FFMETADATA1\n")
            var count = 0
            markSegments.sortedBy { it.startSec }.forEach { seg ->
                val cStartSec = shiftTimestamp(seg.startSec)
                val rawEndSec = if (seg.actionType == "poi" || seg.endSec <= seg.startSec) {
                    seg.startSec + 1.0
                } else {
                    seg.endSec
                }
                val cEndSec = maxOf(cStartSec + 0.5, shiftTimestamp(rawEndSec))
                val label = SponsorBlockCategory.entries
                    .firstOrNull { it.ytDlpId == seg.category }?.displayName
                    ?: seg.category.replaceFirstChar { it.titlecase(Locale.US) }
                sb.append("[CHAPTER]\n")
                sb.append("TIMEBASE=1/1000\n")
                sb.append("START=").append((cStartSec * 1000.0).toLong()).append('\n')
                sb.append("END=").append((cEndSec * 1000.0).toLong()).append('\n')
                sb.append("title=").append(escapeMeta("SponsorBlock: $label")).append('\n')
                count++
            }
            return if (count > 0) sb.toString() else null
        }
    }
}
