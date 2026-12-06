package com.videodownloader.app.data.browser

import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.util.Log
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * Custom WebViewClient implementing:
 * - Ad Blocker interception before Network Observer (§3.12, Rule B1, Rule B16)
 * - Network observer via shouldInterceptRequest (Rule B1: classify and return null)
 * - Page group tracking on onPageStarted and doUpdateVisitedHistory (§3.4)
 * - Safe navigation (Rule B9: never call proceed() on SSL errors, block intent/market/tel/mailto/file/content)
 */
class BrowserWebViewClient(
    private val detector: MediaDetector,
    private val adBlocker: AdBlocker,
    private val blockAdsProvider: () -> Boolean,
    private val userAgentProvider: () -> String = { "" },
    private val onAdBlocked: () -> Unit = {},
    private val isPopupPendingFirstNav: () -> Boolean = { false },
    private val onPopupFirstNavCleared: () -> Unit = {},
    private val onPopupAdNavRejected: () -> Unit = {},
    private val onPageUrlChanged: (String) -> Unit,
    private val onPageTitleChanged: (String) -> Unit,
    private val onLoadingStateChanged: (Boolean) -> Unit,
    private val onSslErrorEncountered: () -> Unit,
    private val onBlockedSchemeEncountered: () -> Unit,
    private val onPageErrorEncountered: (errorCode: Int, description: String) -> Unit
) : WebViewClient() {

    @Volatile
    private var currentUrl: String = ""

    override fun shouldInterceptRequest(
        view: WebView,
        request: WebResourceRequest
    ): WebResourceResponse? {
        val requestUrl = request.url?.toString() ?: return null
        val topUrl = currentUrl

        // §3.12 / Rule B16: Ad blocker checks eligibility before detector; blocked requests never reach detector
        if (adBlocker.shouldBlockRequest(
                requestUrl = requestUrl,
                isForMainFrame = request.isForMainFrame,
                topFrameUrl = topUrl,
                blockAdsEnabled = blockAdsProvider(),
            )
        ) {
            Log.i("VidGrabCounter", "ads.blocked")
            onAdBlocked()
            return adBlocker.empty204Response()
        }

        val method = request.method ?: "GET"
        val headers = augmentHeaders(
            request = request,
            requestUrl = requestUrl,
            topUrl = topUrl,
            userAgent = userAgentProvider(),
        )

        // Rule B1: classify and return null immediately. No blocking, no I/O on this thread.
        detector.classifyRequest(
            requestUrl = requestUrl,
            method = method,
            headers = headers,
            topFrameUrl = topUrl
        )

        return null
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val url = request.url?.toString().orEmpty()
        val scheme = request.url?.scheme?.lowercase() ?: return true

        // Rule B9: Block intent:, market:, tel:, mailto:, file:, content:
        if (scheme != "http" && scheme != "https") {
            Log.i("VidGrabCounter", "nav.blocked.scheme")
            onBlockedSchemeEncountered()
            return true
        }

        if (isPopupPendingFirstNav() && request.isForMainFrame) {
            if (adBlocker.isAdPopupUrl(url, blockAdsProvider())) {
                Log.i("VidGrabCounter", "ads.popup.blocked")
                onPopupAdNavRejected()
                return true
            }
            onPopupFirstNavCleared()
        }

        return false
    }

    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
        super.onPageStarted(view, url, favicon)
        val validUrl = url ?: ""
        if (isPopupPendingFirstNav() && validUrl.isNotBlank()) {
            if (adBlocker.isAdPopupUrl(validUrl, blockAdsProvider())) {
                Log.i("VidGrabCounter", "ads.popup.blocked")
                view.stopLoading()
                onPopupAdNavRejected()
                return
            }
            onPopupFirstNavCleared()
        }
        currentUrl = validUrl
        onPageUrlChanged(validUrl)
        onLoadingStateChanged(true)
    }

    override fun onPageFinished(view: WebView, url: String?) {
        super.onPageFinished(view, url)
        val validUrl = url ?: ""
        currentUrl = validUrl
        onPageUrlChanged(validUrl)
        view.title?.let { onPageTitleChanged(it) }
        onLoadingStateChanged(false)
    }

    override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
        super.doUpdateVisitedHistory(view, url, isReload)
        val validUrl = url ?: ""
        if (validUrl.isNotEmpty() && validUrl != currentUrl) {
            currentUrl = validUrl
            onPageUrlChanged(validUrl)
        }
    }

    override fun onReceivedSslError(
        view: WebView,
        handler: SslErrorHandler,
        error: SslError
    ) {
        // Rule B9: Never call SslErrorHandler.proceed()
        Log.i("VidGrabCounter", "nav.blocked.ssl")
        handler.cancel()
        onSslErrorEncountered()
    }

    override fun onReceivedError(
        view: WebView,
        request: WebResourceRequest,
        error: WebResourceError
    ) {
        super.onReceivedError(view, request, error)
        if (request.isForMainFrame) {
            onPageErrorEncountered(
                error.errorCode,
                error.description?.toString() ?: "Failed to load page"
            )
        }
    }

    companion object {
        /** §3.5: Augments WebResourceRequest headers with Cookie, User-Agent, Referer, and cross-origin Origin. */
        fun augmentHeaders(
            request: WebResourceRequest,
            requestUrl: String,
            topUrl: String,
            userAgent: String,
        ): Map<String, String> {
            val headers = mutableMapOf<String, String>()
            request.requestHeaders?.forEach { (k, v) -> headers[k] = v }

            runCatching {
                val cookie = CookieManager.getInstance().getCookie(requestUrl)
                if (!cookie.isNullOrEmpty()) {
                    headers["Cookie"] = cookie
                }
            }

            if (!headers.containsKey("User-Agent") && userAgent.isNotEmpty()) {
                headers["User-Agent"] = userAgent
            }

            if (topUrl.isNotEmpty()) {
                if (!headers.containsKey("Referer")) {
                    headers["Referer"] = topUrl
                }
                if (!headers.containsKey("Origin")) {
                    runCatching {
                        val reqUri = Uri.parse(requestUrl)
                        val topUri = Uri.parse(topUrl)
                        val reqOrigin = "${reqUri.scheme}://${reqUri.authority}"
                        val topOrigin = "${topUri.scheme}://${topUri.authority}"
                        if (!topUri.authority.isNullOrBlank() && reqOrigin != topOrigin) {
                            headers["Origin"] = topOrigin
                        }
                    }
                }
            }
            return headers
        }
    }
}
