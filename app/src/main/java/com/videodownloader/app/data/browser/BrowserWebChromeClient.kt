package com.videodownloader.app.data.browser

import android.os.Message
import android.util.Log
import android.view.View
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView

/**
 * Custom WebChromeClient implementing:
 * - Fullscreen video overlay (Rule B13)
 * - Permission denial (Rule B9: camera, mic, location, notifications silently denied)
 * - Multi-tab user-gesture onCreateWindow + Ad popup filtering (§3.11, §3.12, Rule B9)
 * - Load progress reporting
 */
class BrowserWebChromeClient(
    private val adBlocker: AdBlocker,
    private val blockAdsProvider: () -> Boolean,
    private val onPopupBlocked: () -> Unit,
    private val onCreateNewTabWindow: (targetUrl: String?, resultMsg: Message?) -> Boolean,
    private val onProgressChanged: (Int) -> Unit,
    private val onTitleReceived: (String) -> Unit,
    private val onShowFullscreen: (View, CustomViewCallback) -> Unit,
    private val onHideFullscreen: () -> Unit
) : WebChromeClient() {

    override fun onProgressChanged(view: WebView?, newProgress: Int) {
        super.onProgressChanged(view, newProgress)
        onProgressChanged(newProgress)
    }

    override fun onReceivedTitle(view: WebView?, title: String?) {
        super.onReceivedTitle(view, title)
        title?.let { onTitleReceived(it) }
    }

    // Rule B13: Fullscreen video support
    override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
        if (view != null && callback != null) {
            onShowFullscreen(view, callback)
        }
    }

    override fun onHideCustomView() {
        onHideFullscreen()
    }

    // Rule B9: Deny camera, mic, location, notifications
    override fun onPermissionRequest(request: PermissionRequest?) {
        try {
            request?.deny()
        } catch (_: Exception) {}
    }

    // Rule B9: Deny file chooser
    override fun onShowFileChooser(
        webView: WebView?,
        filePathCallback: ValueCallback<Array<android.net.Uri>>?,
        fileChooserParams: FileChooserParams?
    ): Boolean {
        filePathCallback?.onReceiveValue(null)
        return true
    }

    // Rule B9 & §3.11 & §3.12: Open new tab on user gesture unless target matches ad list
    override fun onCreateWindow(
        view: WebView?,
        isDialog: Boolean,
        isUserGesture: Boolean,
        resultMsg: Message?
    ): Boolean {
        if (!isUserGesture || view == null) {
            return false
        }
        val targetUrl = runCatching {
            val hrefMsg = view.handler?.obtainMessage()
            if (hrefMsg != null) {
                view.requestFocusNodeHref(hrefMsg)
                hrefMsg.data?.getString("url")
            } else null
        }.getOrNull()

        if (!targetUrl.isNullOrBlank() && adBlocker.isAdPopupUrl(targetUrl, blockAdsProvider())) {
            Log.i("VidGrabCounter", "ads.popup.blocked")
            onPopupBlocked()
            return false
        }

        return onCreateNewTabWindow(targetUrl, resultMsg)
    }
}
