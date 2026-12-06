package com.videodownloader.app.data.browser

import android.net.Uri
import androidx.room.*
import kotlinx.coroutines.flow.Flow

/**
 * Kind of captured media — determines routing and dedup key (§3.3).
 */
enum class CaptureKind {
    HLS, DASH, FILE, AUDIO, PAGE
}

/**
 * Background stream-resolution status (§3.5).
 */
enum class ResolveState {
    PENDING, OK, FAILED
}

/**
 * Room entity for the `detected_videos` table (§3.4).
 *
 * Each row is one unique video entry identified by [key].
 * Headers are stored encrypted at rest (§3.8) via [HeaderEncryption].
 */
@Entity(
    tableName = "detected_videos",
    indices = [
        Index(value = ["key"], unique = true),
        Index(value = ["sessionId"]),
        Index(value = ["pageUrl"]),
        Index(value = ["firstSeen"]),
    ]
)
data class CapturedVideo(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    /** Dedup key: stripped URL for media, page URL for PAGE (§3.4). */
    val key: String,

    /** Browser session ID that created or last saw this entry (§3.4). */
    val sessionId: String? = null,

    /** Top-frame page URL (without fragment) where this was detected. */
    val pageUrl: String,

    /** Page document title when known. */
    val pageTitle: String? = null,

    /** Human-readable video title: og:title > document.title > media title > "Video from {host}". */
    val title: String? = null,

    /** Host extracted from the media or page URL. */
    val host: String,

    /** Entry type. */
    val kind: CaptureKind,

    /** The actual media/manifest/page URL. */
    val url: String,

    /**
     * AES-256-GCM encrypted JSON of request headers (Cookie, Authorization, etc.).
     * Encrypted with AndroidKeyStore alias `vidgrab_headers` (§3.8).
     */
    val headersEnc: String? = null,

    /** Poster/thumbnail URL from og:image or <video poster>. */
    val posterUrl: String? = null,

    /** Duration in milliseconds from <video>.duration, or null. */
    val durationMs: Long? = null,

    /** Content-Length or Content-Range total, or null. */
    val sizeBytes: Long? = null,

    /** True when navigator.requestMediaKeySystemAccess was detected. */
    val drm: Boolean = false,

    /** Background stream resolution state (§3.5). */
    val resolveState: ResolveState = ResolveState.PENDING,

    /** Reported stream count: Mix + Video + Audio + Subtitles (virtual pairs not counted). */
    val streamCount: Int = 0,

    /** Highest video height among Mix and Video streams, 0 if none. */
    val maxHeight: Int = 0,

    /** True when resolved entry has audio-only streams and no Mix/Video stream. */
    val audioOnly: Boolean = false,

    /** Serialized FetchResult without headers, deleted with the entry (§3.4). */
    val streamsJson: String? = null,

    /** Serialized JSON array of variant/rendition URL dedup keys for master manifests (§3.5). */
    val childKeys: String? = null,

    /** Epoch millis when streams were last resolved. */
    val resolvedAt: Long? = null,

    /** Whether the user has viewed this entry in the Detected tab. */
    val seen: Boolean = false,

    /** Epoch millis when first detected. */
    val firstSeen: Long = System.currentTimeMillis(),

    /** Epoch millis of the last dedup hit or header refresh. */
    val lastSeen: Long = System.currentTimeMillis(),
) {
    val displayTitle: String
        get() = title?.takeIf { it.isNotBlank() }
            ?: pageTitle?.takeIf { it.isNotBlank() }
            ?: "Video from $host"

    fun isStreamsFresh(nowMs: Long = System.currentTimeMillis()): Boolean =
        resolveState == ResolveState.OK &&
            !streamsJson.isNullOrBlank() &&
            resolvedAt != null &&
            (nowMs - resolvedAt) < STREAM_FRESHNESS_MS

    fun streamCountLabel(): String =
        if (streamCount == 1) "1 stream" else "$streamCount streams"

    fun resolutionLabel(): String = when {
        maxHeight >= 4320 -> "8K"
        maxHeight >= 2160 -> "4K"
        maxHeight > 0 -> "${maxHeight}p"
        else -> ""
    }

    /** Row summary line per §3.5: `{n} streams · up to {res}` / `audio only` / `Reading streams...` / `Tap to load streams`. */
    fun streamSummary(): String = when (resolveState) {
        ResolveState.PENDING -> "Reading streams..."
        ResolveState.FAILED -> "Tap to load streams"
        ResolveState.OK -> {
            val base = streamCountLabel()
            when {
                audioOnly -> "$base · audio only"
                maxHeight > 0 -> "$base · up to ${resolutionLabel()}"
                else -> base
            }
        }
    }

    /** Kind chip text per §4.5: HLS, DASH, file extension (MP4/WEBM/M4A/MP3...), or Page. */
    fun kindChipText(): String = when (kind) {
        CaptureKind.HLS -> "HLS"
        CaptureKind.DASH -> "DASH"
        CaptureKind.PAGE -> "Page"
        CaptureKind.FILE, CaptureKind.AUDIO -> {
            val path = runCatching { Uri.parse(url).path }.getOrNull().orEmpty()
            val ext = path.substringAfterLast('.', "").uppercase()
            if (ext.length in 2..5 && ext.all { it.isLetterOrDigit() }) ext
            else if (kind == CaptureKind.AUDIO) "AUDIO" else "MP4"
        }
    }

    companion object {
        const val STREAM_FRESHNESS_MS = 10 * 60 * 1000L // 10 minutes (§3.5)
    }
}

class CaptureKindConverter {
    @TypeConverter
    fun fromKind(kind: CaptureKind): String = kind.name

    @TypeConverter
    fun toKind(value: String): CaptureKind = CaptureKind.valueOf(value)

    @TypeConverter
    fun fromResolveState(state: ResolveState): String = state.name

    @TypeConverter
    fun toResolveState(value: String): ResolveState =
        runCatching { ResolveState.valueOf(value) }.getOrDefault(ResolveState.PENDING)
}

@Dao
interface CapturedVideoDao {

    // ── Observe ──────────────────────────────────────────────────────

    /** All entries, newest first (Detected tab). */
    @Query("SELECT * FROM detected_videos ORDER BY lastSeen DESC")
    fun observeAll(): Flow<List<CapturedVideo>>

    /** Entries belonging to the current browser session, newest first, capped at 30 (§3.4). */
    @Query("SELECT * FROM detected_videos WHERE sessionId = :sessionId ORDER BY lastSeen DESC LIMIT 30")
    fun observeBySessionId(sessionId: String): Flow<List<CapturedVideo>>

    /** Entries whose page group matches [pageUrl]. */
    @Query("SELECT * FROM detected_videos WHERE pageUrl = :pageUrl ORDER BY lastSeen DESC")
    fun observeByPageUrl(pageUrl: String): Flow<List<CapturedVideo>>

    /** Count of unseen entries (Detected tab badge). */
    @Query("SELECT COUNT(*) FROM detected_videos WHERE seen = 0")
    fun observeUnseenCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM detected_videos WHERE sessionId = :sessionId")
    suspend fun countBySessionId(sessionId: String): Int

    @Query("SELECT COUNT(*) FROM detected_videos WHERE pageUrl = :pageUrl")
    suspend fun countByPageUrl(pageUrl: String): Int

    @Query("SELECT COUNT(*) FROM detected_videos")
    suspend fun countAll(): Int

    // ── Insert / Update ──────────────────────────────────────────────

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(video: CapturedVideo): Long

    @Update
    suspend fun update(video: CapturedVideo)

    @Query("SELECT * FROM detected_videos WHERE id = :id LIMIT 1")
    suspend fun findById(id: Long): CapturedVideo?

    @Query("SELECT * FROM detected_videos WHERE `key` = :key LIMIT 1")
    suspend fun findByKey(key: String): CapturedVideo?

    @Query("SELECT * FROM detected_videos WHERE pageUrl = :pageUrl")
    suspend fun findByPageUrl(pageUrl: String): List<CapturedVideo>

    /**
     * Upsert (§3.4): if key exists, refresh headersEnc, sessionId, lastSeen, move to top,
     * and keep streamsJson if still fresh (< 10 min). Returns Pair(rowId, needsResolution).
     */
    @Transaction
    suspend fun upsertEntry(video: CapturedVideo): Pair<Long, Boolean> {
        val now = System.currentTimeMillis()
        val existing = findByKey(video.key)
        return if (existing != null) {
            val fresh = existing.isStreamsFresh(now)
            val updatedTitle = video.title?.takeIf { !it.startsWith("Video from ") }
                ?: existing.title?.takeIf { !it.startsWith("Video from ") }
                ?: video.title
                ?: existing.title
            val updatedPageTitle = video.pageTitle ?: existing.pageTitle
            update(
                existing.copy(
                    sessionId = video.sessionId ?: existing.sessionId,
                    headersEnc = video.headersEnc ?: existing.headersEnc,
                    lastSeen = now,
                    pageTitle = updatedPageTitle,
                    title = updatedTitle,
                    posterUrl = video.posterUrl ?: existing.posterUrl,
                    durationMs = video.durationMs ?: existing.durationMs,
                    sizeBytes = video.sizeBytes ?: existing.sizeBytes,
                    drm = video.drm || existing.drm,
                    resolveState = if (fresh) existing.resolveState else ResolveState.PENDING,
                    streamsJson = if (fresh) existing.streamsJson else null,
                    streamCount = if (fresh) existing.streamCount else 0,
                    maxHeight = if (fresh) existing.maxHeight else 0,
                    audioOnly = if (fresh) existing.audioOnly else false,
                    resolvedAt = if (fresh) existing.resolvedAt else null,
                )
            )
            existing.id to !fresh
        } else {
            val insertedId = insertIgnore(video)
            if (insertedId != -1L) {
                insertedId to true
            } else {
                val race = findByKey(video.key)
                if (race != null) {
                    val fresh = race.isStreamsFresh(now)
                    update(
                        race.copy(
                            sessionId = video.sessionId ?: race.sessionId,
                            headersEnc = video.headersEnc ?: race.headersEnc,
                            lastSeen = now
                        )
                    )
                    race.id to !fresh
                } else {
                    -1L to false
                }
            }
        }
    }

    /** Convenience upsert when restoring a removed entry on Undo. */
    @Transaction
    suspend fun upsertCapture(video: CapturedVideo): Long = upsertEntry(video).first

    @Query("""
        UPDATE detected_videos
        SET resolveState = :state,
            streamsJson = :streamsJson,
            streamCount = :streamCount,
            maxHeight = :maxHeight,
            audioOnly = :audioOnly,
            childKeys = :childKeys,
            resolvedAt = :resolvedAt,
            title = COALESCE(:title, title),
            posterUrl = COALESCE(:posterUrl, posterUrl),
            durationMs = COALESCE(:durationMs, durationMs)
        WHERE id = :id
    """)
    suspend fun updateResolution(
        id: Long,
        state: ResolveState,
        streamsJson: String?,
        streamCount: Int,
        maxHeight: Int,
        audioOnly: Boolean,
        childKeys: String?,
        resolvedAt: Long?,
        title: String?,
        posterUrl: String?,
        durationMs: Long?,
    )

    // ── Delete / Cleanup ─────────────────────────────────────────────

    @Query("DELETE FROM detected_videos WHERE id = :id")
    suspend fun deleteById(id: Long)

    /** Delete child variant entries belonging to the same session (§3.5 Master manifest). */
    @Query("DELETE FROM detected_videos WHERE sessionId = :sessionId AND `key` IN (:keys)")
    suspend fun deleteByKeysInSession(sessionId: String, keys: Collection<String>)

    /** Remove entries older than 7 days (§3.4). */
    @Query("DELETE FROM detected_videos WHERE firstSeen < :cutoff")
    suspend fun deleteOlderThan(cutoff: Long)

    /** Remove the oldest entries for a page group beyond the limit of 30 (§3.4). */
    @Query("""
        DELETE FROM detected_videos WHERE id IN (
            SELECT id FROM detected_videos
            WHERE pageUrl = :pageUrl
            ORDER BY lastSeen DESC
            LIMIT -1 OFFSET :limit
        )
    """)
    suspend fun trimPageGroup(pageUrl: String, limit: Int = 30)

    /** Remove the oldest entries beyond the global limit of 200 (§3.4). */
    @Query("""
        DELETE FROM detected_videos WHERE id IN (
            SELECT id FROM detected_videos
            ORDER BY lastSeen DESC
            LIMIT -1 OFFSET :limit
        )
    """)
    suspend fun trimGlobal(limit: Int = 200)

    /** Mark all entries as seen (when the Detected tab is opened). */
    @Query("UPDATE detected_videos SET seen = 1 WHERE seen = 0")
    suspend fun markAllSeen()

    /** Mark entries for a page group as DRM-protected (§3.3). */
    @Query("UPDATE detected_videos SET drm = 1 WHERE pageUrl = :pageUrl")
    suspend fun markDrm(pageUrl: String)

    /** Delete fallback PAGE entries for a page group (§3.3: a later real entry replaces it). */
    @Query("DELETE FROM detected_videos WHERE pageUrl = :pageUrl AND kind = 'PAGE' AND `key` = pageUrl")
    suspend fun deleteFallbackPages(pageUrl: String)

    /** Check if a page group has any HLS/DASH/FILE/AUDIO entry. */
    @Query("SELECT COUNT(*) FROM detected_videos WHERE pageUrl = :pageUrl AND kind != 'PAGE'")
    suspend fun countNonPageCaptures(pageUrl: String): Int
}
