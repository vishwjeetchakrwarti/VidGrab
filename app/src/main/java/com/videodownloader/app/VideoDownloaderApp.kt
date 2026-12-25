package com.videodownloader.app

import android.app.Application
import android.content.ComponentCallbacks2
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.videodownloader.app.data.analytics.AnalyticsTracker
import com.videodownloader.app.data.browser.AdBlocker
import com.videodownloader.app.data.browser.CapturedVideoDao
import com.videodownloader.app.data.engine.DownloadRouter
import com.videodownloader.app.data.engine.FfmpegRemuxer
import com.videodownloader.app.data.engine.N3u8DlEngine
import com.videodownloader.app.data.engine.NewPipeEngine
import com.videodownloader.app.data.engine.PlaylistEngine
import com.videodownloader.app.data.engine.PlaylistSessionState
import com.videodownloader.app.data.engine.YtDlpEngine
import com.videodownloader.app.data.local.DownloadDatabase
import com.videodownloader.app.data.model.FetchHandoff
import com.videodownloader.app.data.notification.registerNotificationChannels
import com.videodownloader.app.data.repository.ContactUsRepository
import com.videodownloader.app.data.repository.DownloadRepository
import com.videodownloader.app.data.repository.SettingsRepository
import com.videodownloader.app.data.storage.StoragePublisher
import com.videodownloader.app.data.update.EngineBootstrap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import java.io.File

class VideoDownloaderApp : Application() {

    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var database: DownloadDatabase
        private set
    lateinit var downloadRepository: DownloadRepository
        private set
    lateinit var settingsRepository: SettingsRepository
        private set
    lateinit var contactUsRepository: ContactUsRepository
        private set
    lateinit var downloadRouter: DownloadRouter
        private set
    lateinit var playlistEngine: PlaylistEngine
        private set
    lateinit var ytDlpEngine: YtDlpEngine
        private set
    lateinit var updateManager: com.videodownloader.app.data.update.UpdateManager
        private set
    lateinit var adBlocker: AdBlocker
        private set
    val capturedVideoDao: CapturedVideoDao
        get() = database.capturedVideoDao()

    @Volatile
    var onTrimMemoryListener: ((Int) -> Unit)? = null

    /** In-memory hand-off from Home or Quick Download -> Fetch Results screen (§4.3, Design §7). */
    val fetchResultCache = mutableMapOf<String, FetchHandoff>()
    val playlistSessions = mutableMapOf<String, PlaylistSessionState>()

    private val _globalSnackbars = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val globalSnackbars = _globalSnackbars.asSharedFlow()

    fun emitSnackbar(message: String) {
        _globalSnackbars.tryEmit(message)
    }

    override fun onCreate() {
        super.onCreate()

        // §8.4 EngineBootstrap runs BEFORE any engine initializes
        EngineBootstrap.applyStagedOnBoot(this)

        AnalyticsTracker.init(this)

        registerNotificationChannels(this)

        database = Room.databaseBuilder(this, DownloadDatabase::class.java, "downloads.db")
            .addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
            .fallbackToDestructiveMigration()
            .build()
        downloadRepository = DownloadRepository(database.downloadDao())
        settingsRepository = SettingsRepository(this)
        contactUsRepository = ContactUsRepository(this)
        ytDlpEngine = YtDlpEngine(this)
        updateManager = com.videodownloader.app.data.update.UpdateManager(this, ytDlpEngine)
        adBlocker = AdBlocker.get(this)

        applicationScope.launch(Dispatchers.IO) {
            adBlocker.initAsync()
        }

        val n3u8Engine = N3u8DlEngine(this)
        val newPipeEngine = NewPipeEngine(this)
        playlistEngine = PlaylistEngine(this, ytDlpEngine, n3u8Engine, newPipeEngine)
        downloadRouter = DownloadRouter(this, ytDlpEngine, n3u8Engine, FfmpegRemuxer(this), newPipeEngine)

        applicationScope.launch(Dispatchers.IO) {
            val isServiceRunning = com.videodownloader.app.service.DownloadForegroundService.isRunning
            if (!isServiceRunning) {
                downloadRepository.onAppStart()
            }

            // §2.4 step 5: Clean orphaned staging dirs & orphaned IS_PENDING=1 MediaStore entries
            val knownIds = downloadRepository.getAllIds()
            val activeIds = if (isServiceRunning) knownIds else emptySet()
            StoragePublisher.cleanupOrphansOnStartup(this@VideoDownloaderApp, knownIds, activeIds)

            // §3.4: 7-day detected entries cleanup & 200 entry global limit
            val sevenDaysAgo = System.currentTimeMillis() - (7L * 24 * 60 * 60 * 1000)
            capturedVideoDao.deleteOlderThan(sevenDaysAgo)
            capturedVideoDao.trimGlobal(200)

            // §8.5: Clean old update APKs > 7 days from cacheDir
            runCatching {
                val updatesCache = File(cacheDir, "updates")
                if (updatesCache.exists()) {
                    updatesCache.walkBottomUp().forEach { f ->
                        if (f.isFile && f.name.endsWith(".apk") && f.lastModified() < sevenDaysAgo) {
                            f.delete()
                        }
                    }
                }
            }
        }

        // Pre-initialize NewPipe Extractor in background so first extraction is fast.
        // Note: §8.2 / §10 explicitly forbid automatic background update downloads on startup.
        applicationScope.launch(Dispatchers.IO) {
            runCatching { NewPipeEngine.ensureInitialized() }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            onTrimMemoryListener?.invoke(level)
        }
    }

    companion object {
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE download_items ADD COLUMN outputUri TEXT")
                db.execSQL("ALTER TABLE download_items ADD COLUMN displayName TEXT")
                db.execSQL("ALTER TABLE download_items ADD COLUMN mimeType TEXT")
                db.execSQL("ALTER TABLE download_items ADD COLUMN durationMs INTEGER")

                db.execSQL("ALTER TABLE detected_videos ADD COLUMN sessionId TEXT")
                db.execSQL("ALTER TABLE detected_videos ADD COLUMN title TEXT")
                db.execSQL("ALTER TABLE detected_videos ADD COLUMN resolveState TEXT NOT NULL DEFAULT 'PENDING'")
                db.execSQL("ALTER TABLE detected_videos ADD COLUMN streamCount INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE detected_videos ADD COLUMN maxHeight INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE detected_videos ADD COLUMN audioOnly INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE detected_videos ADD COLUMN streamsJson TEXT")
                db.execSQL("ALTER TABLE detected_videos ADD COLUMN childKeys TEXT")
                db.execSQL("ALTER TABLE detected_videos ADD COLUMN resolvedAt INTEGER")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_detected_videos_sessionId ON detected_videos(sessionId)")
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE download_items ADD COLUMN playlistId TEXT")
                db.execSQL("ALTER TABLE download_items ADD COLUMN playlistTitle TEXT")
                db.execSQL("ALTER TABLE download_items ADD COLUMN isSkipped INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE download_items ADD COLUMN skipReason TEXT")
                db.execSQL("ALTER TABLE download_items ADD COLUMN sponsorBlockStatus TEXT NOT NULL DEFAULT 'NONE'")
            }
        }

        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE download_items ADD COLUMN streamProgressJson TEXT NOT NULL DEFAULT '[]'")
            }
        }
    }
}
