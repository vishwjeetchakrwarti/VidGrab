package com.videodownloader.app.data.analytics

import android.content.Context
import android.net.Uri
import android.os.Bundle
import com.google.firebase.analytics.FirebaseAnalytics

/**
 * Lightweight, privacy-safe wrapper around Firebase Analytics.
 * Never logs full URLs (which may contain private tokens/query strings), emails, or messages.
 */
object AnalyticsTracker {

    @Volatile
    private var analytics: FirebaseAnalytics? = null

    fun init(context: Context) {
        if (analytics != null) return
        synchronized(this) {
            if (analytics == null) {
                analytics = runCatching {
                    FirebaseAnalytics.getInstance(context.applicationContext)
                }.getOrNull()
            }
        }
    }

    fun logScreenView(screenName: String) {
        val fa = analytics ?: return
        runCatching {
            val bundle = Bundle().apply {
                putString(FirebaseAnalytics.Param.SCREEN_NAME, screenName)
                putString(FirebaseAnalytics.Param.SCREEN_CLASS, screenName)
            }
            fa.logEvent(FirebaseAnalytics.Event.SCREEN_VIEW, bundle)
        }
    }

    fun logFetchAttempt(origin: String, url: String) {
        val fa = analytics ?: return
        runCatching {
            val bundle = Bundle().apply {
                putString("origin", origin)
                putString("host", safeHost(url))
            }
            fa.logEvent("fetch_attempt", bundle)
        }
    }

    fun logFetchResult(origin: String, url: String, outcome: String, streamCount: Int = 0) {
        val fa = analytics ?: return
        runCatching {
            val bundle = Bundle().apply {
                putString("origin", origin)
                putString("host", safeHost(url))
                putString("outcome", outcome)
                if (streamCount > 0) putLong("stream_count", streamCount.toLong())
            }
            fa.logEvent("fetch_result", bundle)
        }
    }

    fun logDownloadStarted(
        origin: String,
        mode: String,
        container: String,
        multiAudioCount: Int,
        url: String,
    ) {
        val fa = analytics ?: return
        runCatching {
            val bundle = Bundle().apply {
                putString("origin", origin)
                putString("mode", mode)
                putString("container", container.lowercase())
                putLong("audio_track_count", multiAudioCount.toLong())
                putString("host", safeHost(url))
            }
            fa.logEvent("download_started", bundle)
        }
    }

    fun logContactSubmitted(hasAttachments: Boolean, attachmentCount: Int, success: Boolean) {
        val fa = analytics ?: return
        runCatching {
            val bundle = Bundle().apply {
                putLong("has_attachments", if (hasAttachments) 1L else 0L)
                putLong("attachment_count", attachmentCount.toLong())
                putLong("success", if (success) 1L else 0L)
            }
            fa.logEvent("contact_submitted", bundle)
        }
    }

    fun logMultiAudioToggled(enabled: Boolean) {
        val fa = analytics ?: return
        runCatching {
            val bundle = Bundle().apply {
                putLong("enabled", if (enabled) 1L else 0L)
            }
            fa.logEvent("multi_audio_toggled", bundle)
        }
    }

    fun logSponsorBlockToggled(enabled: Boolean, mode: String) {
        val fa = analytics ?: return
        runCatching {
            val bundle = Bundle().apply {
                putLong("enabled", if (enabled) 1L else 0L)
                putString("mode", mode)
            }
            fa.logEvent("sponsorblock_toggled", bundle)
        }
    }

    private fun safeHost(url: String): String {
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull().orEmpty()
        return host.removePrefix("www.").take(64).ifBlank { "unknown" }
    }
}
