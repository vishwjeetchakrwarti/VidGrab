package com.videodownloader.app.data.browser

import android.webkit.CookieManager
import java.net.URI

/**
 * Extracts live WebView cookies cleanly across relevant subdomains (especially YouTube's
 * `.youtube.com` auth cookies like `SAPISID` / `__Secure-3PAPISID` / `LOGIN_INFO`) and formats
 * them either as an HTTP `Cookie:` header or as a Netscape `cookies.txt` file for `yt-dlp`.
 */
object BrowserCookieHelper {

    private val YOUTUBE_PROBE_URLS = listOf(
        "https://www.youtube.com/",
        "https://m.youtube.com/",
        "https://youtube.com/",
        "https://music.youtube.com/",
        "https://studio.youtube.com/",
        "https://youtu.be/",
    )

    private val YOUTUBE_AUTH_COOKIE_NAMES = setOf(
        "SAPISID",
        "__Secure-1PAPISID",
        "__Secure-3PAPISID",
        "LOGIN_INFO",
        "SID",
        "__Secure-1PSID",
        "__Secure-3PSID",
    )

    private val CONTROL_CHARS_REGEX = Regex("[\\u0000-\\u001F\\u007F]")

    fun isYouTubeHost(host: String?): Boolean {
        val h = host?.trim()?.lowercase().orEmpty()
        return h == "youtube.com" || h.endsWith(".youtube.com") || h == "youtu.be"
    }

    fun isYouTubeUrl(url: String?): Boolean {
        val raw = url?.trim().orEmpty()
        if (raw.isBlank()) return false
        val host = extractHost(raw)
        return isYouTubeHost(host)
    }

    fun extractHost(url: String): String? {
        val trimmed = url.trim()
        val parsed = runCatching { URI(trimmed).host }.getOrNull()
        if (!parsed.isNullOrBlank()) return parsed.lowercase()
        val m = Regex("""^https?://([^/?#:]+)""", RegexOption.IGNORE_CASE).find(trimmed)
        return m?.groupValues?.getOrNull(1)?.lowercase()?.takeIf { it.isNotBlank() }
    }

    fun parseCookiePairs(rawCookieHeader: String?): Map<String, String> {
        if (rawCookieHeader.isNullOrBlank()) return emptyMap()
        val clean = CONTROL_CHARS_REGEX.replace(rawCookieHeader, "")
        val result = linkedMapOf<String, String>()
        clean.split(';').forEach { part ->
            val trimmed = part.trim()
            if (trimmed.isEmpty()) return@forEach
            val eqIdx = trimmed.indexOf('=')
            if (eqIdx <= 0) return@forEach
            val name = trimmed.substring(0, eqIdx).trim()
            val value = trimmed.substring(eqIdx + 1).trim()
            if (name.isEmpty() || CONTROL_CHARS_REGEX.containsMatchIn(name)) return@forEach
            if (!result.containsKey(name) || (result[name].isNullOrEmpty() && value.isNotEmpty())) {
                result[name] = value
            }
        }
        return result
    }

    fun mergeCookieHeaders(vararg rawHeaders: String?): String? {
        val merged = linkedMapOf<String, String>()
        rawHeaders.forEach { raw ->
            parseCookiePairs(raw).forEach { (k, v) ->
                if (!merged.containsKey(k) || (merged[k].isNullOrEmpty() && v.isNotEmpty())) {
                    merged[k] = v
                }
            }
        }
        if (merged.isEmpty()) return null
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    fun hasYouTubeAuthCookies(rawCookieHeader: String?): Boolean {
        val pairs = parseCookiePairs(rawCookieHeader)
        return YOUTUBE_AUTH_COOKIE_NAMES.any { key -> !pairs[key].isNullOrBlank() }
    }

    /**
     * Reads WebView cookies from `CookieManager` for [url] (and YouTube origin variants when on
     * YouTube), returning a semicolon-joined `Cookie` header or null if unavailable.
     */
    fun extractWebViewCookies(url: String, fallbackCookieHeader: String? = null): String? {
        val cleanUrl = url.trim()
        val host = extractHost(cleanUrl)
        val probeUrls = buildList {
            if (cleanUrl.startsWith("http://", true) || cleanUrl.startsWith("https://", true)) {
                add(cleanUrl)
            }
            if (!host.isNullOrBlank()) {
                val scheme = if (cleanUrl.startsWith("http://", true)) "http" else "https"
                add("$scheme://$host/")
            }
            if (isYouTubeHost(host)) {
                addAll(YOUTUBE_PROBE_URLS)
            }
        }.distinct()

        val rawList = mutableListOf<String?>()
        runCatching {
            val cm = CookieManager.getInstance()
            runCatching { cm.flush() }
            probeUrls.forEach { target ->
                runCatching { cm.getCookie(target) }.getOrNull()?.takeIf { it.isNotBlank() }?.let {
                    rawList += it
                }
            }
        }
        if (!fallbackCookieHeader.isNullOrBlank()) {
            rawList += fallbackCookieHeader
        }
        return mergeCookieHeaders(*rawList.toTypedArray())
    }

    /**
     * Returns true when WebView currently holds relevant session cookies for [url].
     * For YouTube URLs, strictly checks authenticated session cookies (ignoring anonymous SOCS/PREF/VISITOR cookies).
     */
    fun hasAuthCookiesForUrl(url: String): Boolean {
        val cookies = extractWebViewCookies(url) ?: return false
        return if (isYouTubeUrl(url)) {
            hasYouTubeAuthCookies(cookies)
        } else {
            cookies.isNotBlank()
        }
    }

    /**
     * Serializes a `Cookie` header string into Netscape `cookies.txt` format so `yt-dlp`'s
     * `YoutubeDLCookieJar` populates `self._youtube_cookies` and generates `SAPISIDHASH` headers.
     */
    fun buildNetscapeCookieContent(
        targetUrl: String,
        cookieHeader: String,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
    ): String? {
        val pairs = parseCookiePairs(cookieHeader)
        if (pairs.isEmpty()) return null
        val host = extractHost(targetUrl) ?: return null
        val isHttps = !targetUrl.trim().startsWith("http://", ignoreCase = true)
        val expiry = (nowEpochSec + 365L * 24L * 3600L).toString()

        val domainEntries = if (isYouTubeHost(host)) {
            listOf(".youtube.com" to true)
        } else {
            val normalized = host.removePrefix(".")
            val dotDomain = if (normalized.startsWith("www.") && normalized.count { it == '.' } >= 2) {
                "." + normalized.removePrefix("www.")
            } else {
                normalized
            }
            if (dotDomain.startsWith(".")) {
                listOf(dotDomain to true)
            } else {
                listOf(normalized to false)
            }
        }

        val sb = StringBuilder()
        sb.append("# Netscape HTTP Cookie File\n")
        sb.append("# Generated by VidGrab\n\n")
        domainEntries.forEach { (domain, includeSubdomains) ->
            val subFlag = if (includeSubdomains) "TRUE" else "FALSE"
            val secureFlag = if (isHttps || domain == ".youtube.com") "TRUE" else "FALSE"
            pairs.forEach { (name, value) ->
                if (!name.contains('\t') && !value.contains('\t') && !name.contains('\n') && !value.contains('\n')) {
                    sb.append(domain).append('\t')
                        .append(subFlag).append('\t')
                        .append('/').append('\t')
                        .append(secureFlag).append('\t')
                        .append(expiry).append('\t')
                        .append(name).append('\t')
                        .append(value).append('\n')
                }
            }
        }
        return sb.toString()
    }
}
