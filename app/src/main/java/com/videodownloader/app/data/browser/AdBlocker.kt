package com.videodownloader.app.data.browser

import android.content.Context
import android.net.Uri
import android.webkit.WebResourceResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.HashSet

/**
 * In-app Browser Ad Blocker (§3.12, Rule B16).
 *
 * - Builds in-memory HashSet / substring rules once on a background thread at app start.
 * - Until initialization finishes, nothing is blocked (<= 0.2 ms CPU per request, no I/O).
 * - Never blocks main frame, page's own domain, googlevideo.com, youtube.com, or ytimg.com.
 */
class AdBlocker private constructor(private val context: Context) {

    @Volatile
    var isReady: Boolean = false
        private set

    private var blockedHosts: Set<String> = emptySet()
    private var pathRules: List<String> = emptyList()

    @Volatile
    var cosmeticScript: String = ""
        private set

    suspend fun initAsync() = withContext(Dispatchers.IO) {
        if (isReady) return@withContext
        val hosts = HashSet<String>(512)
        val rules = ArrayList<String>(64)

        runCatching {
            context.assets.open("adblock/hosts.txt").bufferedReader().useLines { lines ->
                lines.forEach { raw ->
                    val line = raw.trim().lowercase()
                    if (line.isNotEmpty() && !line.startsWith("#")) {
                        hosts.add(line)
                    }
                }
            }
        }

        runCatching {
            context.assets.open("adblock/rules.txt").bufferedReader().useLines { lines ->
                lines.forEach { raw ->
                    val line = raw.trim().lowercase()
                    if (line.isNotEmpty() && !line.startsWith("#")) {
                        rules.add(line)
                    }
                }
            }
        }

        val cssText = runCatching {
            context.assets.open("adblock/cosmetic.css").bufferedReader().use { it.readText() }
        }.getOrDefault("")

        cosmeticScript = if (cssText.isNotBlank()) {
            val escapedCss = JSONObject.quote(cssText)
            """
            (function() {
                try {
                    if (window.__vg_cosmetic_installed) return;
                    window.__vg_cosmetic_installed = true;
                    var css = $escapedCss;
                    function inject() {
                        try {
                            if (document.getElementById('__vg_adblock_style')) return;
                            var style = document.createElement('style');
                            style.id = '__vg_adblock_style';
                            style.type = 'text/css';
                            style.appendChild(document.createTextNode(css));
                            var root = document.head || document.documentElement;
                            if (root) root.appendChild(style);
                        } catch (e) {}
                    }
                    if (document.head || document.documentElement) {
                        inject();
                    }
                    document.addEventListener('DOMContentLoaded', inject, { once: true });
                } catch (e) {}
            })();
            """.trimIndent()
        } else {
            ""
        }

        blockedHosts = hosts
        pathRules = rules
        isReady = true
    }

    /**
     * Checks Rule B16 eligibility + filter list match without I/O or allocation spikes.
     */
    fun shouldBlockRequest(
        requestUrl: String,
        isForMainFrame: Boolean,
        topFrameUrl: String,
        blockAdsEnabled: Boolean,
    ): Boolean {
        if (!isReady || !blockAdsEnabled || isForMainFrame) return false

        val reqUri = runCatching { Uri.parse(requestUrl) }.getOrNull() ?: return false
        val reqHost = reqUri.host?.lowercase()?.trimEnd('.') ?: return false
        if (reqHost.isEmpty()) return false

        // Rule B16: Never touch googlevideo.com, youtube.com, ytimg.com
        if (isAlwaysAllowedHost(reqHost)) return false

        // Rule B16: Third-party check (registrable domain must differ from top frame)
        val topHost = runCatching { Uri.parse(topFrameUrl).host?.lowercase()?.trimEnd('.') }.getOrNull()
        if (!topHost.isNullOrEmpty()) {
            if (reqHost == topHost || registrableDomain(reqHost) == registrableDomain(topHost)) {
                return false
            }
        }

        if (matchesBlockedHost(reqHost)) return true

        val lowerUrl = requestUrl.lowercase()
        // Never block obvious video stream or manifest segments from third-party rules
        if (lowerUrl.contains(".m3u8") || lowerUrl.contains(".mpd") || lowerUrl.contains(".mp4") || lowerUrl.contains(".webm")) {
            return false
        }
        return pathRules.any { lowerUrl.contains(it) }
    }

    /** Used by WebChromeClient.onCreateWindow and newly opened popup tabs (§3.11, §3.12). */
    fun isAdPopupUrl(targetUrl: String, blockAdsEnabled: Boolean): Boolean {
        if (!isReady || !blockAdsEnabled || targetUrl.isBlank()) return false
        val uri = runCatching { Uri.parse(targetUrl) }.getOrNull() ?: return false
        val host = uri.host?.lowercase()?.trimEnd('.') ?: return false
        if (host.isEmpty() || isAlwaysAllowedHost(host)) return false
        if (matchesBlockedHost(host)) return true
        val lower = targetUrl.lowercase()
        return pathRules.any { lower.contains(it) }
    }

    fun empty204Response(): WebResourceResponse {
        return WebResourceResponse(
            "text/plain",
            "utf-8",
            204,
            "No Content",
            emptyMap(),
            ByteArrayInputStream(ByteArray(0))
        )
    }

    private fun matchesBlockedHost(host: String): Boolean {
        val set = blockedHosts
        if (host in set) return true
        var dotIdx = host.indexOf('.')
        while (dotIdx != -1) {
            val parent = host.substring(dotIdx + 1)
            if (parent in set) return true
            dotIdx = host.indexOf('.', dotIdx + 1)
        }
        return false
    }

    private fun isAlwaysAllowedHost(host: String): Boolean {
        return host == "googlevideo.com" || host.endsWith(".googlevideo.com") ||
            host == "youtube.com" || host.endsWith(".youtube.com") ||
            host == "ytimg.com" || host.endsWith(".ytimg.com")
    }

    private fun registrableDomain(host: String): String {
        val parts = host.split('.')
        if (parts.size <= 2) return host
        val last = parts.last()
        val secondLast = parts[parts.size - 2]
        val twoPartPublicSuffix = last.length == 2 && secondLast in MULTI_PART_SUFFIXES
        return if (twoPartPublicSuffix && parts.size >= 3) {
            "${parts[parts.size - 3]}.$secondLast.$last"
        } else {
            "$secondLast.$last"
        }
    }

    companion object {
        private val MULTI_PART_SUFFIXES = setOf("co", "com", "net", "org", "edu", "gov", "ac", "in")

        @Volatile
        private var instance: AdBlocker? = null

        fun get(context: Context): AdBlocker {
            instance?.let { return it }
            synchronized(this) {
                instance?.let { return it }
                return AdBlocker(context.applicationContext).also { instance = it }
            }
        }
    }
}
