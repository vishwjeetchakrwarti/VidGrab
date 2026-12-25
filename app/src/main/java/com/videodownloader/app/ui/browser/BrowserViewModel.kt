package com.videodownloader.app.ui.browser

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebView
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.videodownloader.app.VideoDownloaderApp
import com.videodownloader.app.data.browser.BrowserSession
import com.videodownloader.app.data.browser.BrowserTabState
import com.videodownloader.app.data.browser.CapturedVideo
import com.videodownloader.app.data.browser.ClosedTabUndoSnapshot
import com.videodownloader.app.data.engine.RouteResult
import com.videodownloader.app.data.model.FetchResult
import com.videodownloader.app.data.model.RequestHeaders
import com.videodownloader.app.data.model.SearchEngine
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

data class BrowserQuickSheetState(
    val isOpen: Boolean = false,
    val reopenVideosFoundOnBack: Boolean = false,
    val targetEntry: CapturedVideo? = null,
    val targetUrl: String? = null,
    val fetchResult: FetchResult? = null,
    val routeError: RouteResult? = null,
    val isLoading: Boolean = false,
    val retryStatus: Pair<Int, Int>? = null,
    val selectedTabName: String? = null,
    val selectedStreamId: String? = null,
)

enum class BrowserErrorType {
    OFFLINE,
    PAGE_ERROR,
    INVALID_CERTIFICATE
}

data class BrowserTabCardUi(
    val tabId: String,
    val url: String,
    val host: String,
    val title: String,
    val isStartPage: Boolean,
    val isActive: Boolean,
    val thumbnail: Bitmap?,
)

@Serializable
private data class SavedTabRecord(
    val tabId: String,
    val url: String = "",
    val title: String = "",
    val openerTabId: String? = null,
    val isDesktopSite: Boolean = false,
)

sealed interface BrowserSnackbarAction {
    data class Plain(val message: String) : BrowserSnackbarAction
    data class UndoTab(val message: String) : BrowserSnackbarAction
    data class UndoAllTabs(val message: String) : BrowserSnackbarAction
}

data class BrowserUiState(
    val activeTabId: String = "",
    val url: String = "",
    val title: String = "",
    val isLoading: Boolean = false,
    val progress: Int = 0,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val isDesktopMode: Boolean = false,
    val blockAdsEnabled: Boolean = true,
    val blockedOnPage: Int = 0,
    val tabCount: Int = 1,
    val tabs: List<BrowserTabCardUi> = emptyList(),
    val isTabSwitcherOpen: Boolean = false,
    val error: BrowserErrorType? = null,
    val errorMessage: String? = null,
    val sessionEntries: List<CapturedVideo> = emptyList(),
    val entryCount: Int = 0,
    val isFullscreen: Boolean = false,
    val isAddressEditing: Boolean = true,
)

class BrowserViewModel(
    application: Application,
    private val savedStateHandle: SavedStateHandle,
) : AndroidViewModel(application) {

    private val app = application as VideoDownloaderApp
    private val dao = app.capturedVideoDao
    private val settingsRepo = app.settingsRepository
    private val mainHandler = Handler(Looper.getMainLooper())
    private val json = Json { ignoreUnknownKeys = true }

    val session = BrowserSession(application, app.adBlocker)

    private val _uiState = MutableStateFlow(BrowserUiState())
    val uiState: StateFlow<BrowserUiState> = _uiState.asStateFlow()

    private val _quickSheet = MutableStateFlow(BrowserQuickSheetState())
    val quickSheet: StateFlow<BrowserQuickSheetState> = _quickSheet.asStateFlow()

    private var initialUrlHandled = false

    private val _snackbarEvent = MutableSharedFlow<BrowserSnackbarAction>(extraBufferCapacity = 8)
    val snackbarEvent: SharedFlow<BrowserSnackbarAction> = _snackbarEvent.asSharedFlow()

    private var pendingUndoTab: ClosedTabUndoSnapshot? = null
    private var pendingUndoAll: Pair<List<ClosedTabUndoSnapshot>, String>? = null

    var fullscreenCustomView: View? = null
        private set
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private var currentEngine: SearchEngine = SearchEngine.GOOGLE
    @Volatile
    private var settingsLoaded: Boolean = false
    private var observeSessionJob: Job? = null

    init {
        viewModelScope.launch {
            settingsRepo.settingsFlow.collect { settings ->
                currentEngine = settings.searchEngine
                settingsLoaded = true
                session.syncBlockAdsPref(settings.browserBlockAds)
                _uiState.update { it.copy(blockAdsEnabled = settings.browserBlockAds) }
            }
        }

        app.onTrimMemoryListener = { _ ->
            mainHandler.post {
                session.trimLiveTabsToActiveOnly()
                syncUiFromSession()
            }
        }

        // §3.4 & §3.11: Session-wide detected video observation across all tabs
        observeSessionJob = viewModelScope.launch {
            dao.observeBySessionId(session.sessionId).collect { entries ->
                _uiState.update {
                    it.copy(
                        sessionEntries = entries,
                        entryCount = entries.size
                    )
                }
            }
        }

        session.callbacks = object : BrowserSession.TabEventCallbacks {
            override fun onActiveTabStateUpdated() {
                mainHandler.post {
                    syncUiFromSession()
                    persistTabsToSavedState()
                }
            }

            override fun onTabsChanged() {
                mainHandler.post {
                    syncUiFromSession()
                    persistTabsToSavedState()
                }
            }

            override fun onAdBlocked(tabId: String) {
                mainHandler.post {
                    if (tabId == session.activeTabId) {
                        _uiState.update {
                            it.copy(blockedOnPage = session.getActiveTab()?.blockedOnPage ?: it.blockedOnPage)
                        }
                    }
                }
            }

            override fun onPopupBlocked() {
                mainHandler.post {
                    _uiState.update {
                        it.copy(blockedOnPage = session.getActiveTab()?.blockedOnPage ?: it.blockedOnPage)
                    }
                }
            }

            override fun onPopupRedirectRejected(tabId: String, openerTabId: String?) {
                mainHandler.post {
                    val opener = openerTabId?.let { id -> session.tabs.firstOrNull { it.tabId == id } }
                    opener?.let { it.blockedOnPage++ }
                    session.closeTab(tabId, createBlankIfLast = true)
                    syncUiFromSession()
                }
            }

            override fun onCreateNewTabWindow(fromTabId: String, targetUrl: String?, resultMsg: Message?): Boolean {
                if (session.tabs.size >= BrowserSession.MAX_TABS) {
                    // §3.11: At 10 tabs, a page asking for a new window loads in the current tab with no message
                    if (!targetUrl.isNullOrBlank()) {
                        session.activeWebView()?.loadUrl(targetUrl)
                        return true
                    }
                    return false
                }
                val newTab = session.addNewTab(
                    initialUrl = targetUrl.orEmpty(),
                    openerTabId = fromTabId,
                    activate = true,
                    pendingPopupFirstNav = true,
                ) ?: return false

                val newWebView = session.ensureWebViewFor(newTab)
                val transport = resultMsg?.obj as? WebView.WebViewTransport
                if (transport != null) {
                    transport.webView = newWebView
                    resultMsg.sendToTarget()
                }
                _uiState.update { it.copy(isAddressEditing = false, isTabSwitcherOpen = false) }
                syncUiFromSession()
                persistTabsToSavedState()
                return true
            }

            override fun onPageStarted(tabId: String, newUrl: String) {
                mainHandler.post {
                    if (tabId == session.activeTabId) {
                        syncUiFromSession(clearErrors = true)
                    } else {
                        syncTabCardsOnly()
                    }
                    persistTabsToSavedState()
                }
            }

            override fun onPageTitle(tabId: String, title: String) {
                mainHandler.post {
                    if (tabId == session.activeTabId) {
                        _uiState.update { it.copy(title = title) }
                    }
                    syncTabCardsOnly()
                    persistTabsToSavedState()
                }
            }

            override fun onLoadingChanged(tabId: String, loading: Boolean) {
                mainHandler.post {
                    if (tabId == session.activeTabId) {
                        val active = session.getActiveTab()
                        _uiState.update {
                            it.copy(
                                isLoading = loading,
                                canGoBack = active?.canGoBack ?: false,
                                canGoForward = active?.canGoForward ?: false,
                            )
                        }
                    }
                }
            }

            override fun onProgressChanged(tabId: String, progress: Int) {
                mainHandler.post {
                    if (tabId == session.activeTabId) {
                        _uiState.update { it.copy(progress = progress) }
                    }
                }
            }

            override fun onSslError() {
                mainHandler.post {
                    _uiState.update { it.copy(error = BrowserErrorType.INVALID_CERTIFICATE) }
                }
            }

            override fun onBlockedScheme() {
                emitSnackbar("Blocked a link that tries to open another app")
            }

            override fun onPageError(tabId: String, errorCode: Int, description: String) {
                mainHandler.post {
                    if (tabId == session.activeTabId) {
                        val isOffline = !isOnline()
                        _uiState.update {
                            it.copy(
                                error = if (isOffline) BrowserErrorType.OFFLINE else BrowserErrorType.PAGE_ERROR,
                                errorMessage = description
                            )
                        }
                    }
                }
            }

            override fun onShowFullscreen(view: View, callback: WebChromeClient.CustomViewCallback) {
                mainHandler.post {
                    fullscreenCustomView = view
                    customViewCallback = callback
                    _uiState.update { it.copy(isFullscreen = true) }
                }
            }

            override fun onHideFullscreen() {
                mainHandler.post {
                    fullscreenCustomView = null
                    customViewCallback?.onCustomViewHidden()
                    customViewCallback = null
                    _uiState.update { it.copy(isFullscreen = false) }
                }
            }

            override fun onNonMediaDownloadBlocked() {
                emitSnackbar("VidGrab only downloads video and audio")
            }
        }

        // Restore tabs after process death if SavedStateHandle has them (§3.11)
        val savedTabsJson = savedStateHandle.get<String>("browser_tabs_json")
        val savedActiveId = savedStateHandle.get<String>("browser_active_tab_id")
        if (!savedTabsJson.isNullOrBlank()) {
            val records = runCatching { json.decodeFromString<List<SavedTabRecord>>(savedTabsJson) }.getOrNull().orEmpty()
            if (records.isNotEmpty()) {
                initialUrlHandled = true
                val skeletonTabs = records.map { r ->
                    BrowserTabState(
                        tabId = r.tabId,
                        url = r.url,
                        title = r.title,
                        openerTabId = r.openerTabId,
                        isDesktopSite = r.isDesktopSite,
                        adBlockGeneration = session.adBlockGeneration,
                    )
                }
                session.restoreSkeletonTabs(skeletonTabs, savedActiveId)
                _uiState.update { it.copy(isAddressEditing = session.getActiveTab()?.url.isNullOrBlank()) }
                syncUiFromSession()
            } else {
                session.ensureInitialTab()
                syncUiFromSession()
            }
        } else {
            session.ensureInitialTab()
            syncUiFromSession()
        }
    }

    fun initWithUrlIfNeeded(initialUrl: String?) {
        if (initialUrlHandled) return
        initialUrlHandled = true
        if (!initialUrl.isNullOrBlank()) {
            _uiState.update { it.copy(isAddressEditing = false) }
            if (isLikelyUrl(initialUrl.trim()) || settingsLoaded) {
                loadInput(initialUrl)
            } else {
                viewModelScope.launch {
                    runCatching { settingsRepo.settingsFlow.first() }.onSuccess {
                        currentEngine = it.searchEngine
                        settingsLoaded = true
                    }
                    loadInput(initialUrl)
                }
            }
        }
    }

    fun setAddressEditing(editing: Boolean) {
        _uiState.update { it.copy(isAddressEditing = editing) }
    }

    fun openTabSwitcher() {
        session.captureThumbnailForActiveTab()
        syncTabCardsOnly()
        _uiState.update { it.copy(isTabSwitcherOpen = true, isAddressEditing = false) }
    }

    fun closeTabSwitcher() {
        _uiState.update { it.copy(isTabSwitcherOpen = false) }
    }

    fun newTab() {
        if (session.tabs.size >= BrowserSession.MAX_TABS) {
            emitSnackbar("Tab limit reached. Close a tab to open another.")
            return
        }
        val created = session.addNewTab(initialUrl = "", openerTabId = null, activate = true) ?: return
        _uiState.update {
            it.copy(
                isTabSwitcherOpen = false,
                isAddressEditing = true,
                error = null,
                errorMessage = null,
            )
        }
        syncUiFromSession()
        persistTabsToSavedState()
    }

    fun selectTab(tabId: String) {
        session.switchToTab(tabId)
        val active = session.getActiveTab()
        _uiState.update {
            it.copy(
                isTabSwitcherOpen = false,
                isAddressEditing = active?.url.isNullOrBlank(),
                error = null,
                errorMessage = null,
            )
        }
        syncUiFromSession()
        persistTabsToSavedState()
    }

    fun closeTabFromSwitcher(tabId: String) {
        val undo = session.closeTab(tabId, createBlankIfLast = true)
        pendingUndoTab = undo
        pendingUndoAll = null
        syncUiFromSession()
        persistTabsToSavedState()
        if (undo != null) {
            viewModelScope.launch {
                _snackbarEvent.emit(BrowserSnackbarAction.UndoTab("Tab closed"))
            }
        }
    }

    fun closeAllTabsFromSwitcher() {
        pendingUndoAll = session.replaceAllTabsWithFreshStartPage()
        pendingUndoTab = null
        _uiState.update { it.copy(isTabSwitcherOpen = false, isAddressEditing = true) }
        syncUiFromSession()
        persistTabsToSavedState()
        viewModelScope.launch {
            _snackbarEvent.emit(BrowserSnackbarAction.UndoAllTabs("All tabs closed"))
        }
    }

    fun undoClosedTab() {
        val snap = pendingUndoTab ?: return
        pendingUndoTab = null
        session.restoreClosedTab(snap)
        val active = session.getActiveTab()
        _uiState.update { it.copy(isAddressEditing = active?.url.isNullOrBlank()) }
        syncUiFromSession()
        persistTabsToSavedState()
    }

    fun undoCloseAllTabs() {
        val (snaps, prevActiveId) = pendingUndoAll ?: return
        pendingUndoAll = null
        session.restoreAllClosedTabs(snaps, prevActiveId)
        val active = session.getActiveTab()
        _uiState.update { it.copy(isAddressEditing = active?.url.isNullOrBlank()) }
        syncUiFromSession()
        persistTabsToSavedState()
    }

    fun toggleBlockAds() {
        val next = !session.blockAdsEnabled
        viewModelScope.launch { settingsRepo.setBrowserBlockAds(next) }
        session.updateBlockAds(next)
        _uiState.update { it.copy(blockAdsEnabled = next) }
        syncUiFromSession()
    }

    fun openQuickSheetForEntry(
        entry: CapturedVideo,
        fromList: Boolean,
        streams: FetchResult?,
        headers: RequestHeaders,
        defaultTabName: String,
    ) {
        _quickSheet.value = BrowserQuickSheetState(
            isOpen = true,
            reopenVideosFoundOnBack = fromList,
            targetEntry = entry,
            targetUrl = entry.url,
            fetchResult = streams?.copy(headers = headers),
            isLoading = streams == null,
            selectedTabName = defaultTabName,
            selectedStreamId = null,
        )
    }

    fun openQuickSheetForPageFetch(pageUrl: String, defaultTabName: String) {
        _quickSheet.value = BrowserQuickSheetState(
            isOpen = true,
            reopenVideosFoundOnBack = false,
            targetEntry = null,
            targetUrl = pageUrl,
            fetchResult = null,
            isLoading = true,
            selectedTabName = defaultTabName,
            selectedStreamId = null,
        )
    }

    fun setQuickLoading(loading: Boolean, retry: Pair<Int, Int>? = null) {
        _quickSheet.update { it.copy(isLoading = loading, retryStatus = retry) }
    }

    fun setQuickRetryStatus(retry: Pair<Int, Int>?) {
        _quickSheet.update { it.copy(retryStatus = retry) }
    }

    fun setQuickResult(result: FetchResult?, error: RouteResult?) {
        _quickSheet.update { it.copy(fetchResult = result, routeError = error, isLoading = false, retryStatus = null) }
    }

    fun setQuickSelection(tabName: String? = null, streamId: String? = null) {
        _quickSheet.update {
            it.copy(
                selectedTabName = tabName ?: it.selectedTabName,
                selectedStreamId = streamId ?: it.selectedStreamId,
            )
        }
    }

    fun closeQuickSheet() {
        _quickSheet.update { it.copy(isOpen = false) }
    }

    fun loadInput(input: String) {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return
        _uiState.update { it.copy(isAddressEditing = false) }

        val urlToLoad = if (isLikelyUrl(trimmed)) {
            if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
                "https://$trimmed"
            } else {
                trimmed
            }
        } else {
            currentEngine.buildSearchUrl(trimmed)
        }

        val active = session.ensureInitialTab()
        active.url = urlToLoad
        persistTabsToSavedState()

        if (!isOnline()) {
            _uiState.update {
                it.copy(
                    url = urlToLoad,
                    error = BrowserErrorType.OFFLINE,
                    errorMessage = null
                )
            }
            return
        }

        _uiState.update { it.copy(error = null, errorMessage = null, url = urlToLoad) }
        session.ensureWebViewFor(active).loadUrl(urlToLoad)
    }

    fun recordManualPageFetch(pageUrl: String, result: FetchResult) {
        session.detector.recordFetchedPageEntry(pageUrl, result)
    }

    /**
     * §3.11 Back order:
     * fullscreen -> sheet/tab switcher -> tab history -> if more tabs remain, close current tab to opener/MRU ->
     * on last tab's first page returns false so BrowserScreen closes.
     */
    fun goBack(): Boolean {
        if (_uiState.value.isFullscreen) {
            exitFullscreen()
            return true
        }
        if (_uiState.value.isTabSwitcherOpen) {
            closeTabSwitcher()
            return true
        }
        val active = session.getActiveTab()
        val wv = active?.webView
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
            return true
        }
        if (session.tabs.size > 1 && active != null) {
            session.closeTab(active.tabId, createBlankIfLast = false)
            _uiState.update { it.copy(isAddressEditing = session.getActiveTab()?.url.isNullOrBlank()) }
            syncUiFromSession()
            persistTabsToSavedState()
            return true
        }
        return false
    }

    fun goForward() {
        val wv = session.activeWebView() ?: return
        if (wv.canGoForward()) {
            wv.goForward()
        }
    }

    fun reload() {
        val active = session.getActiveTab() ?: return
        if (!isOnline()) {
            _uiState.update { it.copy(error = BrowserErrorType.OFFLINE) }
            return
        }
        _uiState.update { it.copy(error = null, errorMessage = null) }
        active.blockedOnPage = 0
        syncUiFromSession()
        active.webView?.reload()
    }

    fun toggleDesktopMode() {
        val newMode = session.toggleActiveDesktopMode()
        _uiState.update { it.copy(isDesktopMode = newMode) }
        persistTabsToSavedState()
    }

    fun exitFullscreen() {
        customViewCallback?.onCustomViewHidden()
        fullscreenCustomView = null
        customViewCallback = null
        _uiState.update { it.copy(isFullscreen = false) }
    }

    fun emitSnackbar(message: String) {
        viewModelScope.launch {
            _snackbarEvent.emit(BrowserSnackbarAction.Plain(message))
        }
    }

    private fun syncUiFromSession(clearErrors: Boolean = false) {
        val active = session.getActiveTab()
        val cardList = buildTabCardList()
        _uiState.update { state ->
            state.copy(
                activeTabId = active?.tabId.orEmpty(),
                url = active?.url.orEmpty(),
                title = active?.title.orEmpty(),
                canGoBack = active?.canGoBack ?: false,
                canGoForward = active?.canGoForward ?: false,
                isDesktopMode = active?.isDesktopSite ?: false,
                blockAdsEnabled = session.blockAdsEnabled,
                blockedOnPage = active?.blockedOnPage ?: 0,
                tabCount = session.tabs.size.coerceAtLeast(1),
                tabs = cardList,
                error = if (clearErrors) null else state.error,
                errorMessage = if (clearErrors) null else state.errorMessage,
            )
        }
    }

    private fun syncTabCardsOnly() {
        val cardList = buildTabCardList()
        _uiState.update { it.copy(tabCount = session.tabs.size.coerceAtLeast(1), tabs = cardList) }
    }

    private fun buildTabCardList(): List<BrowserTabCardUi> {
        return session.tabs.map { tab ->
            val isStart = tab.url.isBlank()
            val host = runCatching { Uri.parse(tab.url).host.orEmpty() }.getOrDefault("")
            val displayTitle = when {
                isStart -> "New tab"
                tab.title.isNotBlank() -> tab.title
                host.isNotBlank() -> host
                else -> tab.url
            }
            BrowserTabCardUi(
                tabId = tab.tabId,
                url = tab.url,
                host = host,
                title = displayTitle,
                isStartPage = isStart,
                isActive = tab.tabId == session.activeTabId,
                thumbnail = tab.thumbnail,
            )
        }
    }

    fun persistTabsToSavedState() {
        val records = session.tabs.map { t ->
            SavedTabRecord(
                tabId = t.tabId,
                url = t.url,
                title = t.title,
                openerTabId = t.openerTabId,
                isDesktopSite = t.isDesktopSite,
            )
        }
        savedStateHandle["browser_tabs_json"] = json.encodeToString(records)
        savedStateHandle["browser_active_tab_id"] = session.activeTabId
    }

    override fun onCleared() {
        super.onCleared()
        if (app.onTrimMemoryListener != null) {
            app.onTrimMemoryListener = null
        }
        observeSessionJob?.cancel()
        session.destroy()
    }

    private fun isOnline(): Boolean {
        return runCatching {
            val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }.getOrDefault(true)
    }

    private fun isLikelyUrl(input: String): Boolean {
        if (input.contains(" ")) return false
        val uri = try { Uri.parse(input) } catch (_: Exception) { return false }
        val scheme = uri.scheme?.lowercase()
        if (scheme == "http" || scheme == "https") return true
        return input.contains(".") && !input.endsWith(".")
    }
}
