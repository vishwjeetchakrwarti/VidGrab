package com.videodownloader.app.data.local

import androidx.room.*
import com.videodownloader.app.data.browser.CaptureKindConverter
import com.videodownloader.app.data.browser.CapturedVideo
import com.videodownloader.app.data.browser.CapturedVideoDao
import com.videodownloader.app.data.model.DownloadStatus
import com.videodownloader.app.data.model.SponsorBlockStatus
import kotlinx.coroutines.flow.Flow

/**
 * Persisted download queue & history item (§2.4, §4.6, §7).
 * Stores destination `content://` URI in [outputUri] — never raw paths.
 */
@Entity(tableName = "download_items")
data class DownloadItemEntity(
    @PrimaryKey val id: String,
    val title: String,
    val thumbnailUrl: String?,
    val sourceUrl: String,
    val selectionJson: String,
    val headersJson: String,
    val status: DownloadStatus,
    val progressPercent: Int,
    val speedBytesPerSec: Long,
    val etaSeconds: Long?,
    val finalSizeBytes: Long?,
    val outputUri: String?,
    val displayName: String?,
    val mimeType: String?,
    val outputContainer: String,
    val durationMs: Long?,
    val retryCount: Int,
    val errorMessage: String?,
    val createdAtMillis: Long,
    val playlistId: String? = null,
    val playlistTitle: String? = null,
    val isSkipped: Boolean = false,
    val skipReason: String? = null,
    val sponsorBlockStatus: SponsorBlockStatus = SponsorBlockStatus.NONE,
    val streamProgressJson: String = "[]",
)

class Converters {
    @TypeConverter
    fun statusToString(status: DownloadStatus): String = status.name

    @TypeConverter
    fun stringToStatus(value: String): DownloadStatus =
        runCatching { DownloadStatus.valueOf(value) }.getOrDefault(DownloadStatus.PAUSED)

    @TypeConverter
    fun sbStatusToString(status: SponsorBlockStatus): String = status.name

    @TypeConverter
    fun stringToSbStatus(value: String): SponsorBlockStatus =
        runCatching { SponsorBlockStatus.valueOf(value) }.getOrDefault(SponsorBlockStatus.NONE)
}

@Dao
interface DownloadDao {
    @Query("SELECT * FROM download_items ORDER BY createdAtMillis DESC")
    fun observeAll(): Flow<List<DownloadItemEntity>>

    @Query("SELECT * FROM download_items WHERE id = :id LIMIT 1")
    suspend fun findById(id: String): DownloadItemEntity?

    @Query("SELECT id FROM download_items")
    suspend fun getAllIds(): List<String>

    @Query("SELECT * FROM download_items WHERE status = :status ORDER BY createdAtMillis DESC")
    fun observeByStatus(status: DownloadStatus): Flow<List<DownloadItemEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: DownloadItemEntity)

    @Query("UPDATE download_items SET progressPercent = :progress, speedBytesPerSec = :speed, etaSeconds = :eta, streamProgressJson = :streamProgressJson WHERE id = :id AND (status = 'ACTIVE' OR status = 'SAVING')")
    suspend fun updateProgress(id: String, progress: Int, speed: Long, eta: Long?, streamProgressJson: String)

    @Query("UPDATE download_items SET progressPercent = :progress, speedBytesPerSec = 0, etaSeconds = null WHERE id = :id AND status = 'SAVING'")
    suspend fun updateSaveProgress(id: String, progress: Int)

    @Query("DELETE FROM download_items WHERE id = :id")
    suspend fun delete(id: String)

    @Query("UPDATE download_items SET status = :status WHERE id = :id")
    suspend fun updateStatus(id: String, status: DownloadStatus)

    /** On app relaunch, any item killed while SAVING becomes Paused · 100% (§2.4). */
    @Query("UPDATE download_items SET status = 'PAUSED', progressPercent = 100, speedBytesPerSec = 0, etaSeconds = null WHERE status = 'SAVING'")
    suspend fun markStaleSavingAsPaused()

    /** On app relaunch, any item still marked ACTIVE or MERGING was killed mid-flight -> mark Paused (§7). */
    @Query("UPDATE download_items SET status = 'PAUSED', speedBytesPerSec = 0, etaSeconds = null WHERE status IN ('ACTIVE', 'MERGING')")
    suspend fun markStaleActiveAsPaused()

    @Query("SELECT * FROM download_items WHERE playlistId = :playlistId ORDER BY createdAtMillis ASC")
    suspend fun findByPlaylistId(playlistId: String): List<DownloadItemEntity>

    @Query("UPDATE download_items SET selectionJson = :selectionJson WHERE id = :id")
    suspend fun updateSelectionJson(id: String, selectionJson: String)

    @Query("UPDATE download_items SET sponsorBlockStatus = :status WHERE id = :id")
    suspend fun updateSponsorBlockStatus(id: String, status: SponsorBlockStatus)
}

@Database(
    entities = [DownloadItemEntity::class, CapturedVideo::class],
    version = 5,
    exportSchema = false
)
@TypeConverters(Converters::class, CaptureKindConverter::class)
abstract class DownloadDatabase : RoomDatabase() {
    abstract fun downloadDao(): DownloadDao
    abstract fun capturedVideoDao(): CapturedVideoDao
}
