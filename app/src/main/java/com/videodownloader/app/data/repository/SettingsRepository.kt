package com.videodownloader.app.data.repository

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebStorage
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import com.videodownloader.app.data.model.AppSettings
import com.videodownloader.app.data.model.DEFAULT_PARALLEL_DOWNLOADS
import com.videodownloader.app.data.model.DEFAULT_THREAD_COUNT
import com.videodownloader.app.data.model.MAX_PARALLEL_DOWNLOADS
import com.videodownloader.app.data.model.MIN_PARALLEL_DOWNLOADS
import com.videodownloader.app.data.model.SearchEngine
import com.videodownloader.app.data.model.SponsorBlockAction
import com.videodownloader.app.data.model.SponsorBlockCategory
import com.videodownloader.app.data.model.SponsorBlockMode
import com.videodownloader.app.data.model.defaultSponsorBlockCustom
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONObject

private val Context.dataStore by preferencesDataStore(name = "settings")

/** Backs the entire §4.7 Settings screen and persistent UI prefs. */
class SettingsRepository(private val context: Context) {

    private object Keys {
        val DARK_THEME = booleanPreferencesKey("dark_theme_enabled")
        val MULTI_AUDIO = booleanPreferencesKey("multi_audio_track_enabled")
        val THREAD_COUNT = intPreferencesKey("thread_count")
        val PARALLEL_DOWNLOADS = intPreferencesKey("parallel_downloads")
        val STORAGE_URI = stringPreferencesKey("storage_location_uri")
        val SEARCH_ENGINE = stringPreferencesKey("search_engine")
        val LAST_QUICK_TAB = stringPreferencesKey("last_quick_tab")
        val NOTIFICATION_PROMPTED = booleanPreferencesKey("notification_prompted")
        val BROWSER_BLOCK_ADS = booleanPreferencesKey("browser_block_ads")
        val SPONSORBLOCK_ENABLED = booleanPreferencesKey("sponsorblock_enabled")
        val SPONSORBLOCK_MODE = stringPreferencesKey("sponsorblock_mode")
        val SPONSORBLOCK_CUSTOM = stringPreferencesKey("sponsorblock_custom")
    }

    val settingsFlow: Flow<AppSettings> = context.dataStore.data.map { prefs ->
        val engineStr = prefs[Keys.SEARCH_ENGINE]
        val engine = if (engineStr != null) {
            try { SearchEngine.valueOf(engineStr) } catch (_: Exception) { SearchEngine.GOOGLE }
        } else {
            SearchEngine.GOOGLE
        }
        val sbMode = prefs[Keys.SPONSORBLOCK_MODE]?.let { raw ->
            runCatching { SponsorBlockMode.valueOf(raw) }.getOrNull()
        } ?: SponsorBlockMode.RECOMMENDED
        val sbCustom = parseSponsorBlockCustom(prefs[Keys.SPONSORBLOCK_CUSTOM])
        val versionName = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0.0"
        }.getOrDefault("1.0.0")

        AppSettings(
            darkThemeEnabled = prefs[Keys.DARK_THEME] ?: false,
            multiAudioTrackEnabled = prefs[Keys.MULTI_AUDIO] ?: false,
            threadCount = prefs[Keys.THREAD_COUNT] ?: DEFAULT_THREAD_COUNT,
            parallelDownloads = (prefs[Keys.PARALLEL_DOWNLOADS] ?: DEFAULT_PARALLEL_DOWNLOADS)
                .coerceIn(MIN_PARALLEL_DOWNLOADS, MAX_PARALLEL_DOWNLOADS),
            storageLocationUri = prefs[Keys.STORAGE_URI],
            appVersionName = versionName,
            searchEngine = engine,
            lastQuickTab = prefs[Keys.LAST_QUICK_TAB] ?: "VIDEO",
            notificationPrompted = prefs[Keys.NOTIFICATION_PROMPTED] ?: false,
            browserBlockAds = prefs[Keys.BROWSER_BLOCK_ADS] ?: true,
            sponsorBlockEnabled = prefs[Keys.SPONSORBLOCK_ENABLED] ?: false,
            sponsorBlockMode = sbMode,
            sponsorBlockCustom = sbCustom,
        )
    }

    private fun parseSponsorBlockCustom(rawJson: String?): Map<SponsorBlockCategory, SponsorBlockAction> {
        val base = defaultSponsorBlockCustom().toMutableMap()
        if (rawJson.isNullOrBlank()) return base
        return runCatching {
            val obj = JSONObject(rawJson)
            SponsorBlockCategory.entries.forEach { cat ->
                val rawAction = obj.optString(cat.ytDlpId, "")
                if (rawAction.isNotEmpty()) {
                    val action = SponsorBlockAction.valueOf(rawAction)
                    base[cat] = if (!cat.supportsRemove && action == SponsorBlockAction.REMOVE) {
                        SponsorBlockAction.OFF
                    } else {
                        action
                    }
                }
            }
            base
        }.getOrDefault(base)
    }

    suspend fun setDarkTheme(enabled: Boolean) {
        context.dataStore.edit { it[Keys.DARK_THEME] = enabled }
    }

    suspend fun setMultiAudioTrack(enabled: Boolean) {
        context.dataStore.edit { it[Keys.MULTI_AUDIO] = enabled }
    }

    suspend fun setThreadCount(count: Int) {
        context.dataStore.edit { it[Keys.THREAD_COUNT] = count.coerceIn(1, 32) }
    }

    suspend fun setParallelDownloads(count: Int) {
        context.dataStore.edit {
            it[Keys.PARALLEL_DOWNLOADS] = count.coerceIn(MIN_PARALLEL_DOWNLOADS, MAX_PARALLEL_DOWNLOADS)
        }
    }

    suspend fun setStorageLocationUri(uri: String?) {
        context.dataStore.edit {
            if (uri.isNullOrBlank()) it.remove(Keys.STORAGE_URI) else it[Keys.STORAGE_URI] = uri
        }
    }

    suspend fun setSearchEngine(engine: SearchEngine) {
        context.dataStore.edit { it[Keys.SEARCH_ENGINE] = engine.name }
    }

    suspend fun setLastQuickTab(tab: String) {
        context.dataStore.edit { it[Keys.LAST_QUICK_TAB] = tab }
    }

    suspend fun setNotificationPrompted(prompted: Boolean) {
        context.dataStore.edit { it[Keys.NOTIFICATION_PROMPTED] = prompted }
    }

    suspend fun setBrowserBlockAds(enabled: Boolean) {
        context.dataStore.edit { it[Keys.BROWSER_BLOCK_ADS] = enabled }
    }

    suspend fun setSponsorBlockEnabled(enabled: Boolean) {
        context.dataStore.edit { it[Keys.SPONSORBLOCK_ENABLED] = enabled }
    }

    suspend fun setSponsorBlockMode(mode: SponsorBlockMode) {
        context.dataStore.edit { it[Keys.SPONSORBLOCK_MODE] = mode.name }
    }

    suspend fun setSponsorBlockCategoryAction(category: SponsorBlockCategory, action: SponsorBlockAction) {
        val safeAction = if (!category.supportsRemove && action == SponsorBlockAction.REMOVE) {
            SponsorBlockAction.OFF
        } else {
            action
        }
        context.dataStore.edit { prefs ->
            val current = parseSponsorBlockCustom(prefs[Keys.SPONSORBLOCK_CUSTOM]).toMutableMap()
            current[category] = safeAction
            val obj = JSONObject()
            current.forEach { (k, v) -> obj.put(k.ytDlpId, v.name) }
            prefs[Keys.SPONSORBLOCK_CUSTOM] = obj.toString()
            prefs[Keys.SPONSORBLOCK_MODE] = SponsorBlockMode.CUSTOM.name
        }
    }

    /** Clears browser cookies, web storage, and cache (§4.7 Clear browsing data). */
    fun clearBrowsingData() {
        try {
            val cookieManager = CookieManager.getInstance()
            cookieManager.removeAllCookies(null)
            cookieManager.flush()
        } catch (_: Exception) {}

        try {
            WebStorage.getInstance().deleteAllData()
        } catch (_: Exception) {}

        try {
            val webViewCache = context.cacheDir.resolve("WebView")
            if (webViewCache.exists()) {
                webViewCache.deleteRecursively()
            }
        } catch (_: Exception) {}
    }
}
