package com.videodownloader.app.data.browser

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.WebViewFeature
import java.util.UUID

data class BrowserTabState(
    val tabId: String = UUID.randomUUID().toString(),
    var url: String = "",
    var title: String = "",
    var openerTabId: String? = null,
    var isDesktopSite: Boolean = false,
    var adBlockGeneration: Long = 0L,
    var thumbnail: Bitmap? = null,
    var webView: WebView? = null,
    var savedState: Bundle? = null,
    var canGoBack: Boolean = false,
    var canGoForward: Boolean = false,
    var blockedOnPage: Int = 0,
    var currentPageGroup: String = "",
    var lastUsedAt: Long = System.currentTimeMillis(),
    var pendingPopupFirstNav: Boolean = false,
)

data class ClosedTabUndoSnapshot(
    val tabId: String,
    val url: String,
    val title: String,
    val openerTabId: String?,
    val isDesktopSite: Boolean,
    val adBlockGeneration: Long,
    val thumbnail: Bitmap?,
    val savedState: Bundle?,
    val originalIndex: Int,
)

/**
 * Holds all open browser tabs (1..10, max 3 live WebViews) and shared [sessionId] / [MediaDetector]
 * across the browser session (§3.2, §3.4, §3.11, §3.12, Rule B11, B12, B16, B17).
 */
class BrowserSession(
    context: Context,
    val adBlocker: AdBlocker = AdBlocker.get(context),
    initialBlockAds: Boolean = true,
) {
    val sessionId: String = UUID.randomUUID().toString()
    val contextWrapper = MutableContextWrapper(context)
    val detector = MediaDetector(context, sessionId)
    val pageHook = PageObserverHook(context, detector, adBlocker)

    val tabs = mutableListOf<BrowserTabState>()

    @Volatile
    var activeTabId: String = ""
        private set

    @Volatile
    var blockAdsEnabled: Boolean = initialBlockAds
        private set

    @Volatile
    var adBlockGeneration: Long = 0L
        private set

    private var defaultMobileUserAgent: String = ""
    private var desktopUserAgent: String = ""
    private var defaultUasInitialized = false

    interface TabEventCallbacks {
        fun onActiveTabStateUpdated()
        fun onTabsChanged()
        fun onAdBlocked(tabId: String)
        fun onPopupBlocked()
        fun onPopupRedirectRejected(tabId: String, openerTabId: String?)
        fun onCreateNewTabWindow(fromTabId: String, targetUrl: String?, resultMsg: Message?): Boolean
        fun onPageStarted(tabId: String, newUrl: String)
        fun onPageTitle(tabId: String, title: String)
        fun onLoadingChanged(tabId: String, loading: Boolean)
        fun onProgressChanged(tabId: String, progress: Int)
        fun onSslError()
        fun onBlockedScheme()
        fun onPageError(tabId: String, errorCode: Int, description: String)
        fun onShowFullscreen(view: android.view.View, callback: android.webkit.WebChromeClient.CustomViewCallback)
        fun onHideFullscreen()
        fun onNonMediaDownloadBlocked()
    }

    var callbacks: TabEventCallbacks? = null

    init {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE)) {
            runCatching {
                ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(
                    object : ServiceWorkerClientCompat() {
                        override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
                            val reqUrl = request.url?.toString() ?: return null
                            val active = getActiveTab()
                            val topUrl = active?.url ?: ""
                            if (adBlocker.shouldBlockRequest(
                                    requestUrl = reqUrl,
                                    isForMainFrame = false,
                                    topFrameUrl = topUrl,
                                    blockAdsEnabled = blockAdsEnabled,
                                )
                            ) {
                                Log.i("VidGrabCounter", "ads.blocked")
                                active?.let {
                                    it.blockedOnPage++
                                    callbacks?.onAdBlocked(it.tabId)
                                }
                                return adBlocker.empty204Response()
                            }
                            val headers = BrowserWebViewClient.augmentHeaders(
                                request = request,
                                requestUrl = reqUrl,
                                topUrl = topUrl,
                                userAgent = active?.let { userAgentFor(it) } ?: defaultMobileUserAgent,
                            )
                            detector.classifyRequest(
                                requestUrl = reqUrl,
                                method = request.method ?: "GET",
                                headers = headers,
                                topFrameUrl = topUrl,
                            )
                            return null
                        }
                    }
                )
            }
        }
    }

    fun getActiveTab(): BrowserTabState? = tabs.firstOrNull { it.tabId == activeTabId } ?: tabs.firstOrNull()

    fun activeWebView(): WebView? = getActiveTab()?.webView

    fun ensureInitialTab(): BrowserTabState {
        if (tabs.isEmpty()) {
            val first = BrowserTabState(adBlockGeneration = adBlockGeneration)
            tabs += first
            activeTabId = first.tabId
        } else if (tabs.none { it.tabId == activeTabId }) {
            activeTabId = tabs.first().tabId
        }
        val active = getActiveTab()!!
        ensureWebViewFor(active)
        return active
    }

    fun restoreSkeletonTabs(
        restoredTabs: List<BrowserTabState>,
        targetActiveId: String?,
    ) {
        tabs.forEach { destroyTabWebView(it) }
        tabs.clear()
        tabs.addAll(restoredTabs.take(MAX_TABS))
        if (tabs.isEmpty()) {
            tabs += BrowserTabState(adBlockGeneration = adBlockGeneration)
        }
        activeTabId = tabs.firstOrNull { it.tabId == targetActiveId }?.tabId ?: tabs.last().tabId
        val active = getActiveTab()!!
        ensureWebViewFor(active)
        if (active.url.isNotBlank()) {
            active.webView?.loadUrl(active.url)
        }
    }

    fun addNewTab(
        initialUrl: String = "",
        openerTabId: String? = null,
        activate: Boolean = true,
        pendingPopupFirstNav: Boolean = false,
    ): BrowserTabState? {
        if (tabs.size >= MAX_TABS) return null
        if (activate) {
            leaveTab(getActiveTab())
        }
        val newTab = BrowserTabState(
            url = initialUrl,
            openerTabId = openerTabId,
            adBlockGeneration = adBlockGeneration,
            pendingPopupFirstNav = pendingPopupFirstNav,
            lastUsedAt = System.currentTimeMillis(),
        )
        tabs += newTab
        if (activate) {
            activeTabId = newTab.tabId
            ensureWebViewFor(newTab)
            if (initialUrl.isNotBlank()) {
                newTab.webView?.loadUrl(initialUrl)
            }
        }
        callbacks?.onTabsChanged()
        return newTab
    }

    fun switchToTab(tabId: String): BrowserTabState? {
        val target = tabs.firstOrNull { it.tabId == tabId } ?: return null
        val current = getActiveTab()
        if (current != null && current.tabId != tabId) {
            leaveTab(current)
        }
        activeTabId = target.tabId
        target.lastUsedAt = System.currentTimeMillis()
        ensureWebViewFor(target)
        val wv = target.webView
        runCatching {
            wv?.onResume()
            wv?.resumeTimers()
        }
        if (target.adBlockGeneration != adBlockGeneration) {
            target.adBlockGeneration = adBlockGeneration
            if (wv != null) {
                pageHook.updateCosmeticScript(wv, blockAdsEnabled)
                if (target.url.isNotBlank()) {
                    target.blockedOnPage = 0
                    wv.reload()
                }
            }
        }
        callbacks?.onTabsChanged()
        callbacks?.onActiveTabStateUpdated()
        return target
    }

    fun snapshotForUndo(tab: BrowserTabState): ClosedTabUndoSnapshot {
        val bundle = Bundle()
        tab.webView?.let { wv ->
            runCatching { wv.saveState(bundle) }
        } ?: tab.savedState?.let { existing ->
            bundle.putAll(existing)
        }
        val idx = tabs.indexOfFirst { it.tabId == tab.tabId }.coerceAtLeast(0)
        return ClosedTabUndoSnapshot(
            tabId = tab.tabId,
            url = tab.url,
            title = tab.title,
            openerTabId = tab.openerTabId,
            isDesktopSite = tab.isDesktopSite,
            adBlockGeneration = tab.adBlockGeneration,
            thumbnail = tab.thumbnail,
            savedState = if (bundle.isEmpty) tab.savedState else bundle,
            originalIndex = idx,
        )
    }

    fun captureAllSnapshots(): Pair<List<ClosedTabUndoSnapshot>, String> {
        val list = tabs.map { snapshotForUndo(it) }
        return list to activeTabId
    }

    fun closeTab(tabId: String, createBlankIfLast: Boolean): ClosedTabUndoSnapshot? {
        val idx = tabs.indexOfFirst { it.tabId == tabId }
        if (idx == -1) return null
        val target = tabs[idx]
        val wasActive = target.tabId == activeTabId
        val undo = snapshotForUndo(target)
        destroyTabWebView(target)
        target.thumbnail = null
        tabs.removeAt(idx)

        if (tabs.isEmpty()) {
            if (createBlankIfLast) {
                val blank = BrowserTabState(adBlockGeneration = adBlockGeneration)
                tabs += blank
                activeTabId = blank.tabId
                ensureWebViewFor(blank)
            } else {
                activeTabId = ""
            }
        } else if (wasActive) {
            val opener = target.openerTabId?.let { oid -> tabs.firstOrNull { it.tabId == oid } }
            val next = opener ?: tabs.maxByOrNull { it.lastUsedAt } ?: tabs.last()
            activeTabId = next.tabId
            next.lastUsedAt = System.currentTimeMillis()
            ensureWebViewFor(next)
            runCatching {
                next.webView?.onResume()
                next.webView?.resumeTimers()
            }
            if (next.adBlockGeneration != adBlockGeneration) {
                next.adBlockGeneration = adBlockGeneration
                next.webView?.let { wv ->
                    pageHook.updateCosmeticScript(wv, blockAdsEnabled)
                    if (next.url.isNotBlank()) {
                        next.blockedOnPage = 0
                        wv.reload()
                    }
                }
            }
        }
        callbacks?.onTabsChanged()
        callbacks?.onActiveTabStateUpdated()
        return undo
    }

    fun replaceAllTabsWithFreshStartPage(): Pair<List<ClosedTabUndoSnapshot>, String> {
        val snapshots = captureAllSnapshots()
        tabs.forEach {
            destroyTabWebView(it)
            it.thumbnail = null
        }
        tabs.clear()
        val blank = BrowserTabState(adBlockGeneration = adBlockGeneration)
        tabs += blank
        activeTabId = blank.tabId
        ensureWebViewFor(blank)
        callbacks?.onTabsChanged()
        callbacks?.onActiveTabStateUpdated()
        return snapshots
    }

    fun restoreClosedTab(snapshot: ClosedTabUndoSnapshot) {
        if (tabs.size >= MAX_TABS) return
        // If closing the last tab replaced tabs with a single unmodified blank start tab, drop that placeholder
        if (tabs.size == 1 && tabs.first().url.isBlank() && tabs.first().title.isBlank()) {
            val only = tabs.removeAt(0)
            destroyTabWebView(only)
        }
        val restored = BrowserTabState(
            tabId = snapshot.tabId,
            url = snapshot.url,
            title = snapshot.title,
            openerTabId = snapshot.openerTabId,
            isDesktopSite = snapshot.isDesktopSite,
            adBlockGeneration = snapshot.adBlockGeneration,
            thumbnail = snapshot.thumbnail,
            savedState = snapshot.savedState,
            lastUsedAt = System.currentTimeMillis(),
        )
        val insertAt = snapshot.originalIndex.coerceIn(0, tabs.size)
        tabs.add(insertAt, restored)
        switchToTab(restored.tabId)
    }

    fun restoreAllClosedTabs(snapshots: List<ClosedTabUndoSnapshot>, prevActiveId: String) {
        tabs.forEach {
            destroyTabWebView(it)
            it.thumbnail = null
        }
        tabs.clear()
        snapshots.take(MAX_TABS).forEach { s ->
            tabs += BrowserTabState(
                tabId = s.tabId,
                url = s.url,
                title = s.title,
                openerTabId = s.openerTabId,
                isDesktopSite = s.isDesktopSite,
                adBlockGeneration = s.adBlockGeneration,
                thumbnail = s.thumbnail,
                savedState = s.savedState,
                lastUsedAt = System.currentTimeMillis(),
            )
        }
        if (tabs.isEmpty()) {
            tabs += BrowserTabState(adBlockGeneration = adBlockGeneration)
        }
        val targetId = tabs.firstOrNull { it.tabId == prevActiveId }?.tabId ?: tabs.last().tabId
        switchToTab(targetId)
    }

    fun captureThumbnailForActiveTab() {
        val active = getActiveTab() ?: return
        if (active.url.isBlank()) {
            active.thumbnail = null
            return
        }
        val wv = active.webView ?: return
        active.thumbnail = captureWebViewThumbnail(wv)
    }

    fun updateBlockAds(enabled: Boolean) {
        if (blockAdsEnabled == enabled) return
        blockAdsEnabled = enabled
        adBlockGeneration++
        val active = getActiveTab() ?: return
        active.adBlockGeneration = adBlockGeneration
        val wv = active.webView ?: return
        pageHook.updateCosmeticScript(wv, blockAdsEnabled)
        if (active.url.isNotBlank()) {
            active.blockedOnPage = 0
            wv.reload()
        }
        callbacks?.onActiveTabStateUpdated()
    }

    fun syncBlockAdsPref(enabled: Boolean) {
        blockAdsEnabled = enabled
    }

    fun toggleActiveDesktopMode(): Boolean {
        val tab = getActiveTab() ?: return false
        tab.isDesktopSite = !tab.isDesktopSite
        val wv = tab.webView
        if (wv != null) {
            applyUserAgentSettings(wv, tab.isDesktopSite)
            if (tab.url.isNotBlank()) {
                wv.reload()
            }
        }
        callbacks?.onTabsChanged()
        return tab.isDesktopSite
    }

    fun userAgentFor(tab: BrowserTabState): String =
        if (tab.isDesktopSite) desktopUserAgent else defaultMobileUserAgent

    fun updateContext(newContext: Context) {
        contextWrapper.baseContext = newContext
    }

    fun onPauseActive() {
        val active = getActiveTab() ?: return
        leaveTab(active)
    }

    fun onResumeActive() {
        val active = ensureInitialTab()
        runCatching {
            active.webView?.onResume()
            active.webView?.resumeTimers()
        }
    }

    /** §3.11 & §7: Trim all live WebViews except active tab on TRIM_MEMORY_RUNNING_LOW. */
    fun trimLiveTabsToActiveOnly() {
        tabs.forEach { tab ->
            if (tab.tabId != activeTabId && tab.webView != null) {
                evictWebView(tab)
            }
        }
        callbacks?.onTabsChanged()
    }

    fun ensureWebViewFor(tab: BrowserTabState): WebView {
        tab.webView?.let { existing ->
            enforceMaxLiveWebViews(keepingTabId = tab.tabId)
            return existing
        }

        enforceMaxLiveWebViews(keepingTabId = tab.tabId)
        val wv = createConfiguredWebView(tab)
        tab.webView = wv
        val bundle = tab.savedState
        if (bundle != null && !bundle.isEmpty) {
            val restoredList = runCatching { wv.restoreState(bundle) }.getOrNull()
            if (restoredList == null && tab.url.isNotBlank()) {
                wv.loadUrl(tab.url)
            }
        }
        return wv
    }

    private fun enforceMaxLiveWebViews(keepingTabId: String) {
        val othersLive = tabs.filter { it.tabId != keepingTabId && it.webView != null }
        val maxOthers = MAX_LIVE_WEBVIEWS - 1
        if (othersLive.size > maxOthers) {
            othersLive.sortedBy { it.lastUsedAt }
                .take(othersLive.size - maxOthers)
                .forEach { evictWebView(it) }
        }
    }

    private fun evictWebView(tab: BrowserTabState) {
        val wv = tab.webView ?: return
        val bundle = Bundle()
        runCatching { wv.saveState(bundle) }
        if (!bundle.isEmpty) {
            tab.savedState = bundle
        }
        destroyTabWebView(tab)
    }

    private fun leaveTab(tab: BrowserTabState?) {
        val t = tab ?: return
        val wv = t.webView ?: return
        if (t.url.isNotBlank()) {
            t.thumbnail = captureWebViewThumbnail(wv)
        }
        runCatching {
            wv.evaluateJavascript("document.querySelectorAll('video,audio').forEach(function(m){try{m.pause();}catch(e){}});", null)
        }
        runCatching { wv.onPause() }
    }

    private fun captureWebViewThumbnail(wv: WebView): Bitmap? {
        if (wv.width <= 0 || wv.height <= 0) return null
        return runCatching {
            val targetW = 360
            val targetH = 270
            val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val scale = targetW.toFloat() / wv.width.toFloat()
            canvas.scale(scale, scale)
            wv.draw(canvas)
            bmp
        }.getOrNull()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createConfiguredWebView(tab: BrowserTabState): WebView {
        val wv = WebView(contextWrapper)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE

            // Rule B9: File access disabled
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            setSupportMultipleWindows(true)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                safeBrowsingEnabled = true
            }

            if (!defaultUasInitialized) {
                val rawUa = userAgentString
                defaultMobileUserAgent = rawUa.replace("; wv", "")
                    .replace(Regex("Version/[0-9.]+ "), "")
                desktopUserAgent = defaultMobileUserAgent
                    .replace("Android", "X11; Linux x86_64")
                    .replace("Mobile ", "")
                defaultUasInitialized = true
            }
        }
        applyUserAgentSettings(wv, tab.isDesktopSite)

        runCatching {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(wv, true)
        }

        pageHook.attach(wv, blockAdsEnabled) { tab.url }

        wv.webViewClient = BrowserWebViewClient(
            detector = detector,
            adBlocker = adBlocker,
            blockAdsProvider = { blockAdsEnabled },
            userAgentProvider = { userAgentFor(tab) },
            onAdBlocked = {
                tab.blockedOnPage++
                callbacks?.onAdBlocked(tab.tabId)
            },
            isPopupPendingFirstNav = { tab.pendingPopupFirstNav },
            onPopupFirstNavCleared = { tab.pendingPopupFirstNav = false },
            onPopupAdNavRejected = {
                callbacks?.onPopupRedirectRejected(tab.tabId, tab.openerTabId)
            },
            onPageUrlChanged = { newUrl ->
                val newGroup = MediaDetector.cleanPageGroup(newUrl)
                if (newGroup.isNotEmpty() && newGroup != tab.currentPageGroup) {
                    tab.currentPageGroup = newGroup
                    tab.blockedOnPage = 0
                }
                tab.url = newUrl
                tab.canGoBack = wv.canGoBack()
                tab.canGoForward = wv.canGoForward()
                callbacks?.onPageStarted(tab.tabId, newUrl)
            },
            onPageTitleChanged = { title ->
                if (title.isNotBlank()) tab.title = title
                callbacks?.onPageTitle(tab.tabId, title)
            },
            onLoadingStateChanged = { loading ->
                tab.canGoBack = wv.canGoBack()
                tab.canGoForward = wv.canGoForward()
                callbacks?.onLoadingChanged(tab.tabId, loading)
            },
            onSslErrorEncountered = { callbacks?.onSslError() },
            onBlockedSchemeEncountered = { callbacks?.onBlockedScheme() },
            onPageErrorEncountered = { code, desc ->
                callbacks?.onPageError(tab.tabId, code, desc)
            }
        )

        wv.webChromeClient = BrowserWebChromeClient(
            adBlocker = adBlocker,
            blockAdsProvider = { blockAdsEnabled },
            onPopupBlocked = {
                tab.blockedOnPage++
                callbacks?.onPopupBlocked()
            },
            onCreateNewTabWindow = { targetUrl, resultMsg ->
                callbacks?.onCreateNewTabWindow(tab.tabId, targetUrl, resultMsg) ?: false
            },
            onProgressChanged = { p -> callbacks?.onProgressChanged(tab.tabId, p) },
            onTitleReceived = { title ->
                if (title.isNotBlank()) tab.title = title
                callbacks?.onPageTitle(tab.tabId, title)
            },
            onShowFullscreen = { view, cb -> callbacks?.onShowFullscreen(view, cb) },
            onHideFullscreen = { callbacks?.onHideFullscreen() },
        )

        // Rule B14: WebView never writes files itself
        wv.setDownloadListener { url, _, _, mimetype, contentLength ->
            val mt = mimetype?.lowercase() ?: ""
            if (mt.startsWith("video/") || mt.startsWith("audio/") ||
                mt.contains("mpegurl") || mt.contains("dash+xml")
            ) {
                detector.onContentTypeDetected(
                    url = url,
                    contentType = mt,
                    contentLength = contentLength,
                    topFrameUrl = tab.url
                )
            } else {
                Log.i("VidGrabCounter", "download.blocked")
                callbacks?.onNonMediaDownloadBlocked()
            }
        }
        return wv
    }

    private fun applyUserAgentSettings(wv: WebView, desktop: Boolean) {
        wv.settings.apply {
            if (desktop) {
                userAgentString = desktopUserAgent
                useWideViewPort = true
                loadWithOverviewMode = true
            } else {
                userAgentString = defaultMobileUserAgent
                useWideViewPort = false
                loadWithOverviewMode = false
            }
        }
    }

    private fun destroyTabWebView(tab: BrowserTabState) {
        val wv = tab.webView ?: return
        tab.webView = null
        runCatching {
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.stopLoading()
            wv.clearHistory()
            wv.removeAllViews()
            wv.destroy()
        }
    }

    fun destroy() {
        // Rule B11 & B15: Stop all probes, resolutions, listeners, and destroy all WebViews
        detector.destroy()
        if (WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE)) {
            runCatching {
                ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(null)
            }
        }
        tabs.forEach {
            destroyTabWebView(it)
            it.thumbnail = null
        }
        tabs.clear()
    }

    companion object {
        const val MAX_TABS = 10
        const val MAX_LIVE_WEBVIEWS = 3
    }
}
