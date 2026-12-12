package com.videodownloader.app.data.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.StatFs
import android.provider.Settings
import com.videodownloader.app.data.notification.DownloadNotificationManager
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

enum class ComponentId(
    val id: String,
    val displayName: String,
    val subtitle: String,
    val githubRepo: String,
    val isApp: Boolean = false,
) {
    YT_DLP("yt_dlp", "yt-dlp", "Video extractors", "yt-dlp/yt-dlp"),
    NEWPIPE("newpipe", "NewPipe Extractor", "Fallback extractors", "TeamNewPipe/NewPipeExtractor"),
    NM3U8DL_RE("nm3u8dl_re", "N_m3u8DL-RE", "Streaming engine", "nilaoda/N_m3u8DL-RE"),
    VIDGRAB("vidgrab", "VidGrab", "App updates", "vishwjeetchakrwarti/VidGrab", isApp = true),
}

enum class SummaryKind {
    NOT_CHECKED,
    CHECKING,
    ALL_UP_TO_DATE,
    UPDATES_AVAILABLE,
    RESTART_NEEDED,
    OFFLINE,
    CHECK_FAILED,
}

enum class RowStage {
    INSTALLED,
    CHECKING,
    UP_TO_DATE,
    UPDATE_AVAILABLE,
    DOWNLOADING,
    PAUSED,
    VERIFYING,
    BUNDLED_ONLY,
    BUILTIN_ONLY,
    STAGED,
    READY_TO_INSTALL,
    INSTALLING,
    FAILED,
}

data class ReleaseCandidate(
    val versionTag: String,
    val versionName: String,
    val releaseNotes: String,
    val publishedAt: String?,
    val downloadUrl: String?,
    val fileName: String?,
    val sizeBytes: Long?,
    val sha256Hex: String?,
    val versionCode: Long? = null,
)

data class ComponentUiState(
    val component: ComponentId,
    val installedVersion: String,
    val stage: RowStage = RowStage.INSTALLED,
    val candidate: ReleaseCandidate? = null,
    val progressPercent: Int = 0,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long? = null,
    val stagedVersion: String? = null,
    val errorMessage: String? = null,
    val missingArchAsset: Boolean = false,
)

data class UpdatesUiState(
    val summaryKind: SummaryKind = SummaryKind.NOT_CHECKED,
    val lastCheckedAtMillis: Long = 0L,
    val rateLimitResetEpochSec: Long? = null,
    val availableCount: Int = 0,
    val stagedCount: Int = 0,
    val architectureInfo: InstalledArchitectureInfo? = null,
    val components: List<ComponentUiState> = emptyList(),
)

sealed class UpdateEvent {
    data class ShowSnackbar(val message: String) : UpdateEvent()
    data class RequestUnknownSourcesPermission(val packageUri: Uri) : UpdateEvent()
}

/**
 * §8 Engine & App Updater manager:
 * - Parallel GitHub Release checks with 10s timeout + ETag / 12h freshness / Rate limit cache
 * - Resumable Range downloads into cacheDir/updates/<component>/<version>/
 * - Mandatory SHA-256 verification, N_m3u8DL-RE exec probe, atomic staging via EngineBootstrap
 * - APK PackageInstaller flow with signing certificate & versionCode verification
 */
class UpdateManager(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = context.getSharedPreferences(PREFS_CACHE, Context.MODE_PRIVATE)
    private val notifications = DownloadNotificationManager(context)
    private val downloadJobs = ConcurrentHashMap<ComponentId, Job>()

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val downloadClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val _state = MutableStateFlow(buildInitialState())
    val state: StateFlow<UpdatesUiState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<UpdateEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<UpdateEvent> = _events.asSharedFlow()

    init {
        scope.launch {
            InstallEventBus.outcomes.collect { outcome ->
                handleInstallOutcome(outcome)
            }
        }
    }

    private val archInfo: InstalledArchitectureInfo
        get() = AppArchitectureHelper.inspectInstalledArchitecture(context)

    private fun buildInitialState(): UpdatesUiState {
        val arch = archInfo
        val lastChecked = prefs.getLong(KEY_LAST_CHECKED_AT, 0L)
        val hasStaged = EngineBootstrap.hasStagedUpdates(context)
        val bundled = EngineBootstrap.readBundledVersions(context)
        val installedAppVer = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0.0"
        }.getOrDefault("1.0.0")

        val rows = ComponentId.entries.map { comp ->
            val installed = when (comp) {
                ComponentId.YT_DLP -> runCatching { YoutubeDL.getInstance().version(context) }.getOrNull()
                    ?.takeIf { it.isNotBlank() } ?: bundled.ytdlpLibrary
                ComponentId.NEWPIPE -> EngineBootstrap.getInstalledVersion(context, "newpipe")
                ComponentId.NM3U8DL_RE -> EngineBootstrap.getInstalledVersion(context, "nm3u8dl_re")
                ComponentId.VIDGRAB -> installedAppVer
            }
            val cachedCandidate = loadCachedCandidate(comp)
            val stagedVer = getStagedVersionFor(comp)
            val readyApk = if (comp == ComponentId.VIDGRAB && cachedCandidate != null) {
                findReadyApk(cachedCandidate.versionName)?.let { cachedCandidate }
            } else null

            val isBuiltinOnly = comp == ComponentId.NM3U8DL_RE && !arch.supportsNativeNm3u8
            val hasAssetForComp = comp == ComponentId.YT_DLP || !cachedCandidate?.downloadUrl.isNullOrBlank()
            val stage = when {
                isBuiltinOnly -> RowStage.BUILTIN_ONLY
                stagedVer != null -> RowStage.STAGED
                readyApk != null -> RowStage.READY_TO_INSTALL
                prefs.getBoolean("bundled_only_${comp.id}", false) -> RowStage.BUNDLED_ONLY
                cachedCandidate != null && hasAssetForComp && isNewer(comp, installed, cachedCandidate) -> RowStage.UPDATE_AVAILABLE
                lastChecked > 0L -> RowStage.UP_TO_DATE
                else -> RowStage.INSTALLED
            }
            ComponentUiState(
                component = comp,
                installedVersion = installed,
                stage = stage,
                candidate = cachedCandidate,
                stagedVersion = stagedVer,
                missingArchAsset = comp == ComponentId.VIDGRAB &&
                    cachedCandidate != null &&
                    cachedCandidate.downloadUrl.isNullOrBlank() &&
                    isNewer(comp, installed, cachedCandidate),
            )
        }
        return recomputeSummary(
            UpdatesUiState(
                lastCheckedAtMillis = lastChecked,
                architectureInfo = arch,
                components = rows,
            ),
            forceHasStaged = hasStaged,
        )
    }

    fun checkIfStale() {
        val last = _state.value.lastCheckedAtMillis
        val now = System.currentTimeMillis()
        if (last == 0L || (now - last) > TWELVE_HOURS_MS) {
            checkNow()
        }
    }

    fun checkNow() {
        if (_state.value.summaryKind == SummaryKind.CHECKING) return
        val resetEpoch = prefs.getLong(KEY_RATE_LIMIT_RESET, 0L)
        if (resetEpoch > (System.currentTimeMillis() / 1000L)) {
            _state.update {
                recomputeSummary(it).copy(
                    summaryKind = SummaryKind.CHECK_FAILED,
                    rateLimitResetEpochSec = resetEpoch,
                )
            }
            return
        }

        val arch = archInfo
        _state.update { cur ->
            cur.copy(
                summaryKind = SummaryKind.CHECKING,
                architectureInfo = arch,
                components = cur.components.map { row ->
                    if (row.stage == RowStage.DOWNLOADING ||
                        row.stage == RowStage.VERIFYING ||
                        row.stage == RowStage.INSTALLING ||
                        row.stage == RowStage.STAGED ||
                        row.stage == RowStage.READY_TO_INSTALL ||
                        row.stage == RowStage.BUILTIN_ONLY
                    ) {
                        row
                    } else {
                        row.copy(stage = RowStage.CHECKING, errorMessage = null, missingArchAsset = false)
                    }
                }
            )
        }

        scope.launch {
            val results = coroutineScope {
                ComponentId.entries.map { comp ->
                    async {
                        if (comp == ComponentId.NM3U8DL_RE && !arch.supportsNativeNm3u8) {
                            comp to CheckResult.NotPublished
                        } else {
                            comp to fetchLatestRelease(comp)
                        }
                    }
                }.awaitAll()
            }

            val networkResults = results.filterNot { (comp, _) ->
                comp == ComponentId.NM3U8DL_RE && !arch.supportsNativeNm3u8
            }
            val allOffline = networkResults.isNotEmpty() && networkResults.all { it.second is CheckResult.Offline }
            val anyRateLimit = networkResults.firstNotNullOfOrNull { (it.second as? CheckResult.RateLimited)?.resetEpochSec }
            val now = System.currentTimeMillis()
            if (!allOffline && anyRateLimit == null) {
                prefs.edit().putLong(KEY_LAST_CHECKED_AT, now).apply()
            }
            if (anyRateLimit != null) {
                prefs.edit().putLong(KEY_RATE_LIMIT_RESET, anyRateLimit).apply()
            }

            _state.update { cur ->
                val updatedRows = cur.components.map { row ->
                    if (row.stage == RowStage.DOWNLOADING ||
                        row.stage == RowStage.VERIFYING ||
                        row.stage == RowStage.INSTALLING ||
                        row.stage == RowStage.STAGED ||
                        row.stage == RowStage.READY_TO_INSTALL ||
                        row.stage == RowStage.BUILTIN_ONLY
                    ) {
                        return@map row
                    }
                    when (val res = results.firstOrNull { it.first == row.component }?.second) {
                        is CheckResult.Success -> {
                            val cand = res.candidate
                            val newerVersion = cand != null && isNewer(row.component, row.installedVersion, cand)
                            val hasDownload = row.component == ComponentId.YT_DLP || !cand?.downloadUrl.isNullOrBlank()
                            val newer = newerVersion && hasDownload
                            val readyApk = if (row.component == ComponentId.VIDGRAB && cand != null && hasDownload) {
                                findReadyApk(cand.versionName) != null
                            } else false
                            row.copy(
                                stage = when {
                                    prefs.getBoolean("bundled_only_${row.component.id}", false) && !newer -> RowStage.BUNDLED_ONLY
                                    readyApk -> RowStage.READY_TO_INSTALL
                                    newer -> RowStage.UPDATE_AVAILABLE
                                    else -> RowStage.UP_TO_DATE
                                },
                                candidate = cand,
                                errorMessage = null,
                                missingArchAsset = row.component == ComponentId.VIDGRAB && newerVersion && !hasDownload,
                            )
                        }
                        is CheckResult.NotPublished -> row.copy(
                            stage = RowStage.UP_TO_DATE,
                            errorMessage = null,
                            missingArchAsset = false,
                        )
                        is CheckResult.Offline -> row.copy(
                            stage = if (row.candidate != null && (row.component == ComponentId.YT_DLP || !row.candidate.downloadUrl.isNullOrBlank()) && isNewer(row.component, row.installedVersion, row.candidate)) {
                                RowStage.UPDATE_AVAILABLE
                            } else if (cur.lastCheckedAtMillis > 0L) RowStage.UP_TO_DATE else RowStage.INSTALLED,
                        )
                        is CheckResult.RateLimited,
                        is CheckResult.Error,
                        null -> row.copy(
                            stage = if (row.candidate != null && (row.component == ComponentId.YT_DLP || !row.candidate.downloadUrl.isNullOrBlank()) && isNewer(row.component, row.installedVersion, row.candidate)) {
                                RowStage.UPDATE_AVAILABLE
                            } else if (cur.lastCheckedAtMillis > 0L) RowStage.UP_TO_DATE else RowStage.INSTALLED,
                        )
                    }
                }

                val base = recomputeSummary(
                    cur.copy(
                        lastCheckedAtMillis = if (!allOffline && anyRateLimit == null) now else cur.lastCheckedAtMillis,
                        rateLimitResetEpochSec = anyRateLimit,
                        architectureInfo = arch,
                        components = updatedRows,
                    )
                )
                when {
                    allOffline -> base.copy(summaryKind = SummaryKind.OFFLINE)
                    anyRateLimit != null -> base.copy(summaryKind = SummaryKind.CHECK_FAILED)
                    networkResults.isNotEmpty() && networkResults.all { it.second is CheckResult.Error || it.second is CheckResult.Offline } ->
                        base.copy(summaryKind = SummaryKind.CHECK_FAILED)
                    else -> base
                }
            }
        }
    }

    fun updateAll() {
        val toUpdate = _state.value.components.filter {
            it.stage == RowStage.UPDATE_AVAILABLE || it.stage == RowStage.PAUSED || it.stage == RowStage.FAILED
        }
        toUpdate.forEach { updateComponent(it.component) }
    }

    fun updateComponent(id: ComponentId) {
        if (downloadJobs.containsKey(id)) return
        val arch = archInfo
        if (id == ComponentId.NM3U8DL_RE && !arch.supportsNativeNm3u8) {
            updateRow(id) { it.copy(stage = RowStage.BUILTIN_ONLY, errorMessage = null) }
            _events.tryEmit(
                UpdateEvent.ShowSnackbar("Built-in Kotlin HLS/DASH engine is active for ${arch.variant.shortLabel}")
            )
            return
        }
        val row = _state.value.components.firstOrNull { it.component == id } ?: return
        val cand = row.candidate
        if (id != ComponentId.YT_DLP && cand?.downloadUrl == null) {
            updateRow(id) { it.copy(stage = RowStage.FAILED, errorMessage = "Release asset unavailable") }
            return
        }

        // 2x storage check (§8.2)
        val requiredBytes = (cand?.sizeBytes ?: 25L * 1024L * 1024L) * 2L
        val available = runCatching { StatFs(context.filesDir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
        if (available < requiredBytes) {
            val needText = formatSize(requiredBytes)
            _events.tryEmit(UpdateEvent.ShowSnackbar("Not enough storage space. Need $needText free."))
            return
        }

        val job = scope.launch {
            try {
                when (id) {
                    ComponentId.YT_DLP -> runYtDlpUpdate(row, cand)
                    ComponentId.NEWPIPE -> runNewPipeUpdate(row, cand!!)
                    ComponentId.NM3U8DL_RE -> runNm3u8Update(row, cand!!)
                    ComponentId.VIDGRAB -> runApkDownloadAndVerify(row, cand!!)
                }
            } catch (_: CancellationException) {
                // Keep partial cache for Resume (§8.2) unless explicit cancel removed it
            } catch (e: Exception) {
                updateRow(id) {
                    it.copy(
                        stage = RowStage.FAILED,
                        errorMessage = e.message?.takeIf { m -> m.isNotBlank() } ?: "Couldn't download",
                    )
                }
            } finally {
                downloadJobs.remove(id)
                _state.update { recomputeSummary(it) }
            }
        }
        downloadJobs[id] = job
    }

    fun cancelDownload(id: ComponentId) {
        downloadJobs.remove(id)?.cancel()
        val ver = _state.value.components.firstOrNull { it.component == id }?.candidate?.versionName
        if (ver != null) {
            runCatching { File(context.cacheDir, "updates/${id.id}/$ver").deleteRecursively() }
        }
        updateRow(id) { row ->
            val canUpdate = row.candidate != null && isNewer(id, row.installedVersion, row.candidate)
            row.copy(
                stage = if (canUpdate) RowStage.UPDATE_AVAILABLE else RowStage.UP_TO_DATE,
                progressPercent = 0,
                downloadedBytes = 0L,
                errorMessage = null,
            )
        }
        _events.tryEmit(UpdateEvent.ShowSnackbar("Update cancelled"))
    }

    private suspend fun runYtDlpUpdate(row: ComponentUiState, cand: ReleaseCandidate?) {
        updateRow(ComponentId.YT_DLP) {
            it.copy(stage = RowStage.DOWNLOADING, progressPercent = 15, downloadedBytes = 0L, errorMessage = null)
        }
        val status = YoutubeDL.getInstance().updateYoutubeDL(context, YoutubeDL.UpdateChannel._STABLE)
        val newVer = runCatching { YoutubeDL.getInstance().version(context) }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: cand?.versionName
            ?: "latest"

        if (status == YoutubeDL.UpdateStatus.DONE || status == YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE) {
            if (status == YoutubeDL.UpdateStatus.DONE) {
                EngineBootstrap.markYtDlpStaged(context, newVer, row.installedVersion)
                updateRow(ComponentId.YT_DLP) {
                    it.copy(stage = RowStage.STAGED, stagedVersion = newVer, progressPercent = 100)
                }
                notifications.notifyEnginesReady(EngineBootstrap.countStagedUpdates(context).coerceAtLeast(1))
            } else {
                updateRow(ComponentId.YT_DLP) {
                    it.copy(stage = RowStage.UP_TO_DATE, installedVersion = newVer, progressPercent = 100)
                }
            }
        } else {
            throw IOException("Couldn't update yt-dlp")
        }
    }

    private suspend fun runNewPipeUpdate(row: ComponentUiState, cand: ReleaseCandidate) {
        val url = cand.downloadUrl ?: throw IOException("No asset URL")
        val fileName = cand.fileName ?: "newpipe-${cand.versionName}.jar"
        val downloaded = downloadResumable(ComponentId.NEWPIPE, cand.versionName, url, fileName, cand.sizeBytes)

        updateRow(ComponentId.NEWPIPE) { it.copy(stage = RowStage.VERIFYING) }
        val expectedSha = cand.sha256Hex ?: throw IOException("Missing checksum for verification")
        if (!EngineBootstrap.verifySha256(downloaded, expectedSha)) {
            downloaded.delete()
            throw IOException("Verification failed")
        }

        val stageDir = File(context.filesDir, "updates/staging/newpipe/${cand.versionName}").apply { mkdirs() }
        val stagedJar = File(stageDir, fileName)
        downloaded.copyTo(stagedJar, overwrite = true)
        File(stageDir, "staged.json").writeText(
            JSONObject().apply {
                put("version", cand.versionName)
                put("sha256", expectedSha)
                put("payloadFile", fileName)
            }.toString()
        )
        updateRow(ComponentId.NEWPIPE) {
            it.copy(stage = RowStage.STAGED, stagedVersion = cand.versionName)
        }
        notifications.notifyEnginesReady(EngineBootstrap.countStagedUpdates(context).coerceAtLeast(1))
    }

    private suspend fun runNm3u8Update(row: ComponentUiState, cand: ReleaseCandidate) {
        val url = cand.downloadUrl ?: throw IOException("No asset URL")
        val archiveName = cand.fileName ?: "N_m3u8DL-RE.tar.gz"
        val archiveFile = downloadResumable(ComponentId.NM3U8DL_RE, cand.versionName, url, archiveName, cand.sizeBytes)

        updateRow(ComponentId.NM3U8DL_RE) { it.copy(stage = RowStage.VERIFYING) }
        val expectedSha = cand.sha256Hex ?: throw IOException("Missing checksum for verification")
        if (!EngineBootstrap.verifySha256(archiveFile, expectedSha)) {
            archiveFile.delete()
            throw IOException("Verification failed")
        }

        // Extract executable binary
        val extractDir = File(archiveFile.parentFile, "extracted").apply { mkdirs() }
        val extractedBin = extractNm3u8Binary(archiveFile, extractDir)
            ?: throw IOException("Binary not found in archive")

        // Run §8.1 exec probe BEFORE staging
        val probeMode = EngineBootstrap.probeNm3u8Binary(context, extractedBin)
        if (probeMode == null) {
            prefs.edit().putBoolean("bundled_only_${ComponentId.NM3U8DL_RE.id}", true).apply()
            extractDir.deleteRecursively()
            updateRow(ComponentId.NM3U8DL_RE) {
                it.copy(stage = RowStage.BUNDLED_ONLY, errorMessage = "This device restricts downloaded binaries")
            }
            return
        }

        val payloadSha = EngineBootstrap.sha256Hex(extractedBin)
        val stageDir = File(context.filesDir, "updates/staging/nm3u8dlre/${cand.versionName}").apply { mkdirs() }
        val stagedBin = File(stageDir, "N_m3u8DL-RE")
        extractedBin.copyTo(stagedBin, overwrite = true)
        File(stageDir, "staged.json").writeText(
            JSONObject().apply {
                put("version", cand.versionName)
                put("sha256", payloadSha)
                put("payloadFile", "N_m3u8DL-RE")
                put("probe", probeMode)
            }.toString()
        )
        prefs.edit().remove("bundled_only_${ComponentId.NM3U8DL_RE.id}").apply()
        updateRow(ComponentId.NM3U8DL_RE) {
            it.copy(stage = RowStage.STAGED, stagedVersion = cand.versionName)
        }
        notifications.notifyEnginesReady(EngineBootstrap.countStagedUpdates(context).coerceAtLeast(1))
    }

    private suspend fun runApkDownloadAndVerify(row: ComponentUiState, cand: ReleaseCandidate) {
        val url = cand.downloadUrl ?: throw IOException("No APK URL")
        val fileName = cand.fileName ?: "VidGrab-${cand.versionName}.apk"
        val apkFile = downloadResumable(ComponentId.VIDGRAB, cand.versionName, url, fileName, cand.sizeBytes)

        updateRow(ComponentId.VIDGRAB) { it.copy(stage = RowStage.VERIFYING) }
        val expectedSha = cand.sha256Hex ?: throw IOException("Missing checksum for verification")
        if (!EngineBootstrap.verifySha256(apkFile, expectedSha)) {
            apkFile.delete()
            throw IOException("Verification failed")
        }

        if (!verifyApkMetadataAndSignature(apkFile)) {
            apkFile.delete()
            throw IOException("Package signature or version check failed")
        }

        updateRow(ComponentId.VIDGRAB) {
            it.copy(stage = RowStage.READY_TO_INSTALL, progressPercent = 100)
        }
        notifications.notifyAppUpdateReady(cand.versionName)
    }

    fun installAppUpdate() {
        val row = _state.value.components.firstOrNull { it.component == ComponentId.VIDGRAB } ?: return
        val cand = row.candidate ?: return
        val apkFile = findReadyApk(cand.versionName)
        if (apkFile == null) {
            updateRow(ComponentId.VIDGRAB) {
                it.copy(stage = RowStage.UPDATE_AVAILABLE, errorMessage = "APK missing; download again")
            }
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            _events.tryEmit(
                UpdateEvent.RequestUnknownSourcesPermission(Uri.parse("package:${context.packageName}"))
            )
            return
        }

        updateRow(ComponentId.VIDGRAB) { it.copy(stage = RowStage.INSTALLING, errorMessage = null) }
        scope.launch {
            runCatching {
                commitPackageInstallerSession(apkFile)
            }.onFailure { err ->
                updateRow(ComponentId.VIDGRAB) {
                    it.copy(stage = RowStage.FAILED, errorMessage = err.message ?: "Couldn't install update")
                }
            }
        }
    }

    fun onUnknownSourcesPermissionReturned() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()) {
            installAppUpdate()
        } else {
            updateRow(ComponentId.VIDGRAB) {
                it.copy(stage = RowStage.READY_TO_INSTALL, errorMessage = "Permission required to install")
            }
        }
    }

    private fun commitPackageInstallerSession(apkFile: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)
        session.openWrite("vidgrab_update", 0, apkFile.length()).use { out ->
            apkFile.inputStream().use { input ->
                val buf = ByteArray(65536)
                var read: Int
                while (input.read(buf).also { read = it } != -1) {
                    out.write(buf, 0, read)
                }
                session.fsync(out)
            }
        }
        val intent = Intent(context, InstallResultReceiver::class.java).apply {
            setPackage(context.packageName)
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pending = PendingIntent.getBroadcast(context, sessionId, intent, flags)
        session.commit(pending.intentSender)
    }

    private fun handleInstallOutcome(outcome: InstallOutcome) {
        when (outcome) {
            is InstallOutcome.Success -> {
                updateRow(ComponentId.VIDGRAB) { it.copy(stage = RowStage.UP_TO_DATE, errorMessage = null) }
            }
            is InstallOutcome.Cancelled -> {
                updateRow(ComponentId.VIDGRAB) {
                    it.copy(stage = RowStage.READY_TO_INSTALL, errorMessage = "Install cancelled")
                }
            }
            is InstallOutcome.SignatureOrVersionConflict -> {
                val cand = _state.value.components.firstOrNull { it.component == ComponentId.VIDGRAB }?.candidate
                cand?.versionName?.let { File(context.cacheDir, "updates/vidgrab/$it").deleteRecursively() }
                updateRow(ComponentId.VIDGRAB) {
                    it.copy(
                        stage = RowStage.FAILED,
                        errorMessage = "Installed version is incompatible; download a matching release.",
                    )
                }
            }
            is InstallOutcome.StorageFull -> {
                updateRow(ComponentId.VIDGRAB) {
                    it.copy(stage = RowStage.FAILED, errorMessage = "Not enough storage space to install.")
                }
            }
            is InstallOutcome.Failed -> {
                updateRow(ComponentId.VIDGRAB) {
                    it.copy(stage = RowStage.FAILED, errorMessage = outcome.message)
                }
            }
        }
        _state.update { recomputeSummary(it) }
    }

    private suspend fun downloadResumable(
        id: ComponentId,
        version: String,
        url: String,
        fileName: String,
        expectedSize: Long?,
    ): File {
        val dir = File(context.cacheDir, "updates/${id.id}/$version").apply { mkdirs() }
        val finalFile = File(dir, fileName)
        val partFile = File(dir, "$fileName.part")
        if (finalFile.exists() && expectedSize != null && finalFile.length() == expectedSize) {
            return finalFile
        }

        val existingBytes = if (partFile.exists()) partFile.length() else 0L
        val reqBuilder = Request.Builder().url(url).header("User-Agent", USER_AGENT)
        if (existingBytes > 0L) {
            reqBuilder.header("Range", "bytes=$existingBytes-")
        }

        downloadClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 416) {
                throw IOException("HTTP ${resp.code}")
            }
            val body = resp.body ?: throw IOException("Empty response body")
            val append = resp.code == 206 && existingBytes > 0L
            val contentLen = body.contentLength().takeIf { it > 0L }
            val total = when {
                append && contentLen != null -> existingBytes + contentLen
                contentLen != null -> contentLen
                else -> expectedSize
            }
            var copied = if (append) existingBytes else 0L

            FileOutputStream(partFile, append).use { out ->
                body.byteStream().use { input ->
                    val buf = ByteArray(65536)
                    var read: Int
                    var lastEmit = 0L
                    while (input.read(buf).also { read = it } != -1) {
                        currentCoroutineContext().ensureActive()
                        out.write(buf, 0, read)
                        copied += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmit > 120L) {
                            lastEmit = now
                            val pct = if (total != null && total > 0L) ((copied * 100L) / total).toInt().coerceIn(0, 100) else 0
                            updateRow(id) {
                                it.copy(
                                    stage = RowStage.DOWNLOADING,
                                    progressPercent = pct,
                                    downloadedBytes = copied,
                                    totalBytes = total,
                                )
                            }
                        }
                    }
                    out.flush()
                }
            }
        }

        if (finalFile.exists()) finalFile.delete()
        if (!partFile.renameTo(finalFile)) {
            partFile.copyTo(finalFile, overwrite = true)
            partFile.delete()
        }
        return finalFile
    }

    private fun verifyApkMetadataAndSignature(apkFile: File): Boolean {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        val archiveInfo = pm.getPackageArchiveInfo(apkFile.absolutePath, flags) ?: return false
        if (archiveInfo.packageName != context.packageName) return false

        val installedInfo = runCatching { pm.getPackageInfo(context.packageName, flags) }.getOrNull() ?: return false
        val newCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) archiveInfo.longVersionCode else @Suppress("DEPRECATION") archiveInfo.versionCode.toLong()
        val curCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) installedInfo.longVersionCode else @Suppress("DEPRECATION") installedInfo.versionCode.toLong()
        if (newCode <= curCode) return false

        val apkAbis = AppArchitectureHelper.readPackagedAbisFromApk(apkFile)
        if (!AppArchitectureHelper.isApkAbisCompatible(apkAbis, Build.SUPPORTED_ABIS.toList())) {
            return false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val newSigs = archiveInfo.signingInfo?.apkContentsSigners?.map { sha256Bytes(it.toByteArray()) }?.toSet().orEmpty()
            val curSigs = installedInfo.signingInfo?.apkContentsSigners?.map { sha256Bytes(it.toByteArray()) }?.toSet().orEmpty()
            return newSigs.isNotEmpty() && newSigs.intersect(curSigs).isNotEmpty()
        } else {
            @Suppress("DEPRECATION")
            val newSigs = archiveInfo.signatures?.map { sha256Bytes(it.toByteArray()) }?.toSet().orEmpty()
            @Suppress("DEPRECATION")
            val curSigs = installedInfo.signatures?.map { sha256Bytes(it.toByteArray()) }?.toSet().orEmpty()
            return newSigs.isNotEmpty() && newSigs.intersect(curSigs).isNotEmpty()
        }
    }

    private sealed class CheckResult {
        data class Success(val candidate: ReleaseCandidate?) : CheckResult()
        object NotPublished : CheckResult()
        object Offline : CheckResult()
        data class RateLimited(val resetEpochSec: Long) : CheckResult()
        object Error : CheckResult()
    }

    private fun fetchLatestRelease(comp: ComponentId): CheckResult {
        val url = "https://api.github.com/repos/${comp.githubRepo}/releases/latest"
        val etagKey = "etag_${comp.id}"
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", USER_AGENT)
        prefs.getString(etagKey, null)?.let { reqBuilder.header("If-None-Match", it) }

        return try {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 304) {
                    return CheckResult.Success(loadCachedCandidate(comp))
                }
                if (resp.code == 404) {
                    return CheckResult.NotPublished
                }
                if (resp.code == 403 || resp.code == 429) {
                    val remaining = resp.header("X-RateLimit-Remaining")?.toIntOrNull()
                    if (resp.code == 429 || remaining == 0) {
                        val reset = resp.header("X-RateLimit-Reset")?.toLongOrNull()
                            ?: (System.currentTimeMillis() / 1000L + 600L)
                        return CheckResult.RateLimited(reset)
                    }
                    return CheckResult.Error
                }
                if (!resp.isSuccessful) {
                    return CheckResult.Error
                }

                val rawJson = resp.body?.string().orEmpty()
                resp.header("ETag")?.let { prefs.edit().putString(etagKey, it).apply() }

                val obj = JSONObject(rawJson)
                val tagName = obj.optString("tag_name")
                val titleName = obj.optString("name").ifBlank { tagName }
                val body = obj.optString("body")
                val publishedAt = obj.optString("published_at").ifBlank { null }
                val assets = obj.optJSONArray("assets")

                val chosenAsset = selectAssetForComponent(comp, assets)
                val fileName = chosenAsset?.optString("name")?.ifBlank { null }
                val dlUrl = chosenAsset?.optString("browser_download_url")?.ifBlank { null }
                val size = chosenAsset?.optLong("size", -1L)?.takeIf { it > 0L }

                var sha256 = chosenAsset?.optString("digest")?.removePrefix("sha256:")?.trim()?.takeIf { it.length == 64 }
                if (sha256 == null && fileName != null && assets != null) {
                    sha256 = fetchSha256FromChecksumAsset(assets, fileName)
                }

                val cleanVer = normalizeDisplayVersion(comp, tagName.ifBlank { titleName })
                val cand = ReleaseCandidate(
                    versionTag = tagName,
                    versionName = cleanVer,
                    releaseNotes = body,
                    publishedAt = publishedAt,
                    downloadUrl = dlUrl,
                    fileName = fileName,
                    sizeBytes = size,
                    sha256Hex = sha256,
                )
                saveCachedCandidate(comp, cand)
                CheckResult.Success(cand)
            }
        } catch (_: UnknownHostException) {
            CheckResult.Offline
        } catch (_: IOException) {
            CheckResult.Offline
        } catch (_: Exception) {
            CheckResult.Error
        }
    }

    private fun selectAssetForComponent(comp: ComponentId, assets: org.json.JSONArray?): JSONObject? {
        if (assets == null || assets.length() == 0) return null
        val list = (0 until assets.length()).map { assets.getJSONObject(it) }
        return when (comp) {
            ComponentId.NM3U8DL_RE -> list.firstOrNull {
                val n = it.optString("name").lowercase()
                (n.contains("linux-arm64") || n.contains("bionic-arm64") || n.contains("android-arm64")) &&
                    (n.endsWith(".tar.gz") || n.endsWith(".zip"))
            }
            ComponentId.NEWPIPE -> list.firstOrNull {
                val n = it.optString("name").lowercase()
                n.endsWith(".jar") && !n.contains("javadoc") && !n.contains("sources")
            }
            ComponentId.VIDGRAB -> AppArchitectureHelper.selectApkAssetForVariant(archInfo, list)
            ComponentId.YT_DLP -> list.firstOrNull {
                val n = it.optString("name")
                n == "yt-dlp" || n.endsWith(".tar.gz")
            }
        }
    }

    private fun fetchSha256FromChecksumAsset(assets: org.json.JSONArray, targetFileName: String): String? {
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            val n = a.optString("name").lowercase()
            if (n.contains("sha256") || n.contains("checksum") || n == "sha2-256sums") {
                val url = a.optString("browser_download_url")
                if (url.isBlank()) continue
                val text = runCatching {
                    client.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute()
                        .use { if (it.isSuccessful) it.body?.string() else null }
                }.getOrNull() ?: continue
                text.lineSequence().forEach { line ->
                    if (line.contains(targetFileName) || n.startsWith(targetFileName.lowercase())) {
                        val hex = Regex("\\b[a-fA-F0-9]{64}\\b").find(line)?.value
                        if (hex != null) return hex.lowercase()
                    }
                }
            }
        }
        return null
    }

    private fun extractNm3u8Binary(archiveFile: File, destDir: File): File? {
        val lower = archiveFile.name.lowercase()
        if (lower.endsWith(".zip")) {
            ZipInputStream(BufferedInputStream(FileInputStream(archiveFile))).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory && entry.name.substringAfterLast('/').startsWith("N_m3u8DL-RE")) {
                        val out = File(destDir, "N_m3u8DL-RE")
                        out.outputStream().use { zis.copyTo(it) }
                        return out
                    }
                    entry = zis.nextEntry
                }
            }
        } else if (lower.endsWith(".tar.gz") || lower.endsWith(".tgz")) {
            // Minimal POSIX tar reader inside GZIP
            GZIPInputStream(BufferedInputStream(FileInputStream(archiveFile))).use { gis ->
                val header = ByteArray(512)
                while (readFully(gis, header)) {
                    if (header.all { it == 0.toByte() }) break
                    val name = String(header, 0, 100).trim('\u0000', ' ')
                    val sizeStr = String(header, 124, 12).trim('\u0000', ' ')
                    val size = sizeStr.toLongOrNull(8) ?: 0L
                    val typeFlag = header[156].toInt().toChar()
                    if (typeFlag == '0' || typeFlag == '\u0000') {
                        if (name.substringAfterLast('/').startsWith("N_m3u8DL-RE")) {
                            val out = File(destDir, "N_m3u8DL-RE")
                            out.outputStream().use { copyExact(gis, it, size) }
                            return out
                        } else {
                            skipExact(gis, size)
                        }
                    } else {
                        skipExact(gis, size)
                    }
                    val remainder = (512 - (size % 512)) % 512
                    if (remainder > 0) skipExact(gis, remainder)
                }
            }
        }
        return null
    }

    private fun readFully(input: java.io.InputStream, buf: ByteArray): Boolean {
        var offset = 0
        while (offset < buf.size) {
            val n = input.read(buf, offset, buf.size - offset)
            if (n < 0) return false
            offset += n
        }
        return true
    }

    private fun copyExact(input: java.io.InputStream, out: java.io.OutputStream, total: Long) {
        val buf = ByteArray(16384)
        var rem = total
        while (rem > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
            if (n < 0) break
            out.write(buf, 0, n)
            rem -= n
        }
    }

    private fun skipExact(input: java.io.InputStream, total: Long) {
        val buf = ByteArray(8192)
        var rem = total
        while (rem > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
            if (n < 0) break
            rem -= n
        }
    }

    private fun normalizeDisplayVersion(comp: ComponentId, raw: String): String {
        val cleaned = raw.trim()
        return when (comp) {
            ComponentId.YT_DLP -> cleaned.removePrefix("v")
            else -> cleaned
        }
    }

    private fun isNewer(comp: ComponentId, installed: String, cand: ReleaseCandidate): Boolean {
        return when (comp) {
            ComponentId.YT_DLP -> compareDotNumbers(cand.versionName, installed) > 0
            ComponentId.NEWPIPE, ComponentId.NM3U8DL_RE, ComponentId.VIDGRAB ->
                compareSemVer(cand.versionName, installed) > 0
        }
    }

    private fun compareDotNumbers(a: String, b: String): Int {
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

    private fun compareSemVer(a: String, b: String): Int {
        val (aCore, aPre) = splitPre(a)
        val (bCore, bPre) = splitPre(b)
        val cmp = compareDotNumbers(aCore, bCore)
        if (cmp != 0) return cmp
        if (aPre == null && bPre != null) return 1
        if (aPre != null && bPre == null) return -1
        return 0
    }

    private fun splitPre(v: String): Pair<String, String?> {
        val clean = v.removePrefix("v")
        val idx = clean.indexOf('-')
        return if (idx > 0) clean.substring(0, idx) to clean.substring(idx + 1) else clean to null
    }

    private fun findReadyApk(version: String): File? {
        val dir = File(context.cacheDir, "updates/${ComponentId.VIDGRAB.id}/$version")
        return dir.listFiles()?.firstOrNull { it.isFile && it.name.endsWith(".apk") && it.length() > 0L }
    }

    private fun getStagedVersionFor(comp: ComponentId): String? {
        if (comp == ComponentId.YT_DLP) {
            val p = context.getSharedPreferences("vidgrab_updates_bootstrap", Context.MODE_PRIVATE)
            return p.getString("ytdlp_pending_ver", null)
        }
        val key = when (comp) {
            ComponentId.NEWPIPE -> "newpipe"
            ComponentId.NM3U8DL_RE -> "nm3u8dlre"
            else -> return null
        }
        val root = File(context.filesDir, "updates/staging/$key")
        if (!root.exists()) return null
        return root.listFiles()?.firstOrNull { File(it, "staged.json").exists() }?.name
    }

    private fun saveCachedCandidate(comp: ComponentId, cand: ReleaseCandidate) {
        val json = JSONObject().apply {
            put("versionTag", cand.versionTag)
            put("versionName", cand.versionName)
            put("releaseNotes", cand.releaseNotes)
            put("publishedAt", cand.publishedAt ?: "")
            put("downloadUrl", cand.downloadUrl ?: "")
            put("fileName", cand.fileName ?: "")
            put("sizeBytes", cand.sizeBytes ?: -1L)
            put("sha256Hex", cand.sha256Hex ?: "")
        }.toString()
        prefs.edit().putString("cand_${comp.id}", json).apply()
    }

    private fun loadCachedCandidate(comp: ComponentId): ReleaseCandidate? {
        val raw = prefs.getString("cand_${comp.id}", null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            ReleaseCandidate(
                versionTag = o.optString("versionTag"),
                versionName = o.optString("versionName"),
                releaseNotes = o.optString("releaseNotes"),
                publishedAt = o.optString("publishedAt").ifBlank { null },
                downloadUrl = o.optString("downloadUrl").ifBlank { null },
                fileName = o.optString("fileName").ifBlank { null },
                sizeBytes = o.optLong("sizeBytes", -1L).takeIf { it > 0L },
                sha256Hex = o.optString("sha256Hex").ifBlank { null },
            )
        }.getOrNull()
    }

    private fun updateRow(id: ComponentId, transform: (ComponentUiState) -> ComponentUiState) {
        _state.update { cur ->
            val nextRows = cur.components.map { if (it.component == id) transform(it) else it }
            recomputeSummary(cur.copy(components = nextRows))
        }
    }

    private fun recomputeSummary(cur: UpdatesUiState, forceHasStaged: Boolean? = null): UpdatesUiState {
        val stagedCount = cur.components.count { it.stage == RowStage.STAGED }
        val hasStaged = forceHasStaged ?: (stagedCount > 0 || EngineBootstrap.hasStagedUpdates(context))
        val availableCount = cur.components.count {
            it.stage == RowStage.UPDATE_AVAILABLE || it.stage == RowStage.READY_TO_INSTALL
        }
        val kind = when {
            cur.components.any { it.stage == RowStage.CHECKING } -> SummaryKind.CHECKING
            hasStaged -> SummaryKind.RESTART_NEEDED
            availableCount > 0 -> SummaryKind.UPDATES_AVAILABLE
            cur.lastCheckedAtMillis > 0L -> SummaryKind.ALL_UP_TO_DATE
            else -> SummaryKind.NOT_CHECKED
        }
        return cur.copy(
            summaryKind = kind,
            availableCount = availableCount,
            stagedCount = maxOf(stagedCount, EngineBootstrap.countStagedUpdates(context)),
        )
    }

    private fun sha256Bytes(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L * 1024L -> "%.2f GB".format(java.util.Locale.US, bytes / (1024.0 * 1024.0 * 1024.0))
        bytes >= 1024L * 1024L -> "%.1f MB".format(java.util.Locale.US, bytes / (1024.0 * 1024.0))
        else -> "%.0f KB".format(java.util.Locale.US, bytes / 1024.0)
    }

    companion object {
        private const val PREFS_CACHE = "vidgrab_updates_cache"
        private const val KEY_LAST_CHECKED_AT = "last_checked_at"
        private const val KEY_RATE_LIMIT_RESET = "rate_limit_reset"
        private const val TWELVE_HOURS_MS = 12L * 3600L * 1000L
        private const val USER_AGENT = "VidGrab-Android/1.0"
        const val VIDGRAB_GITHUB_REPO = "vishwjeetchakrwarti/VidGrab"
        const val VIDGRAB_GITHUB_URL = "https://github.com/vishwjeetchakrwarti/VidGrab"
        const val VIDGRAB_RELEASES_URL = "https://github.com/vishwjeetchakrwarti/VidGrab/releases"
    }
}
