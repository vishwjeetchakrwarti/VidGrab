package com.videodownloader.app.ui.settings

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.webkit.WebViewCompat
import com.videodownloader.app.VideoDownloaderApp
import com.videodownloader.app.data.analytics.AnalyticsTracker
import com.videodownloader.app.data.engine.YtDlpEngine
import com.videodownloader.app.data.model.AppSettings
import com.videodownloader.app.data.model.SearchEngine
import com.videodownloader.app.data.storage.StoragePublisher
import com.videodownloader.app.data.update.EngineBootstrap
import com.videodownloader.app.data.update.UpdatesUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

data class AboutVersions(
    val appVersion: String = "1.0.1",
    val appArchitecture: String = "",
    val ytDlpVersion: String = "-",
    val newPipeVersion: String = "-",
    val nm3u8Version: String = "-",
    val ffmpegVersion: String = "-",
    val webViewVersion: String = "-",
)

class SettingsViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as VideoDownloaderApp
    private val settingsRepo = app.settingsRepository

    val settings: StateFlow<AppSettings> = settingsRepo.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppSettings())

    val updatesState: StateFlow<UpdatesUiState> = app.updateManager.state

    private val _aboutVersions = MutableStateFlow(AboutVersions())
    val aboutVersions: StateFlow<AboutVersions> = _aboutVersions.asStateFlow()

    private val _snackbars = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val snackbars: SharedFlow<String> = _snackbars.asSharedFlow()

    init {
        loadAboutVersions()
    }

    private fun loadAboutVersions() {
        viewModelScope.launch(Dispatchers.IO) {
            val bundled = EngineBootstrap.readBundledVersions(app)
            val appVer = runCatching {
                app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "1.0.1"
            }.getOrDefault("1.0.1")
            val ytDlpVer = YtDlpEngine.resolveInstalledVersion(app)
            val archInfo = com.videodownloader.app.data.update.AppArchitectureHelper.inspectInstalledArchitecture(app)
            val newPipeVer = EngineBootstrap.getInstalledVersion(app, "newpipe")
            val nm3u8Ver = if (!archInfo.supportsNativeNm3u8) {
                "Built-in Kotlin (no native ${archInfo.runtimeAbiLabel})"
            } else {
                EngineBootstrap.getInstalledVersion(app, "nm3u8dl_re")
            }
            val webViewVer = runCatching {
                WebViewCompat.getCurrentWebViewPackage(app)?.versionName
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: "System"

            _aboutVersions.value = AboutVersions(
                appVersion = appVer,
                appArchitecture = archInfo.variantDescription,
                ytDlpVersion = ytDlpVer,
                newPipeVersion = newPipeVer,
                nm3u8Version = nm3u8Ver,
                ffmpegVersion = bundled.ffmpeg,
                webViewVersion = webViewVer,
            )
        }
    }

    fun setDarkTheme(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setDarkTheme(enabled) }
    }

    fun setMultiAudioTrack(enabled: Boolean) {
        AnalyticsTracker.logMultiAudioToggled(enabled)
        viewModelScope.launch { settingsRepo.setMultiAudioTrack(enabled) }
    }

    fun setThreadCount(count: Int) {
        viewModelScope.launch { settingsRepo.setThreadCount(count) }
    }

    fun setParallelDownloads(count: Int) {
        viewModelScope.launch { settingsRepo.setParallelDownloads(count) }
    }

    fun setSearchEngine(engine: SearchEngine) {
        viewModelScope.launch { settingsRepo.setSearchEngine(engine) }
    }

    fun setStorageFolder(treeUri: Uri?) {
        viewModelScope.launch {
            if (treeUri == null) {
                settingsRepo.setStorageLocationUri(null)
                return@launch
            }
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching { app.contentResolver.takePersistableUriPermission(treeUri, flags) }
            settingsRepo.setStorageLocationUri(treeUri.toString())
        }
    }

    fun folderDisplayName(uriString: String?): String =
        StoragePublisher.getFolderDisplayName(app, uriString)

    fun clearBrowsingData() {
        viewModelScope.launch {
            settingsRepo.clearBrowsingData()
            _snackbars.tryEmit("Browsing data cleared")
        }
    }

    fun buildSupportBody(message: String): String {
        val ver = _aboutVersions.value.appVersion
        return buildString {
            appendLine(message.trim())
            appendLine()
            appendLine("---")
            appendLine("App version: $ver")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            append("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
        }
    }
}
