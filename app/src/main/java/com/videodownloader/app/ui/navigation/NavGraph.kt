package com.videodownloader.app.ui.navigation

import java.net.URLEncoder

sealed class Screen(val route: String) {
    object Home : Screen("home")
    object FetchResults : Screen("fetch_results/{fetchId}") {
        fun createRoute(fetchId: String) = "fetch_results/$fetchId"
    }
    object DownloadManager : Screen("download_manager")
    object Detected : Screen("detected")
    object Settings : Screen("settings")
    object Updates : Screen("updates")
    object ContactUs : Screen("contact_us")
    object SponsorBlock : Screen("sponsorblock")
    object SponsorBlockMoreOptions : Screen("sponsorblock_more")
    object PlaylistFetchResults : Screen("playlist_fetch_results/{sessionId}") {
        fun createRoute(sessionId: String) = "playlist_fetch_results/$sessionId"
    }
    object VideoWiseQuality : Screen("video_wise_quality/{sessionId}") {
        fun createRoute(sessionId: String) = "video_wise_quality/$sessionId"
    }
    object Browser : Screen("browser?url={url}") {
        fun createRoute(url: String = ""): String {
            val encoded = try { URLEncoder.encode(url, "UTF-8") } catch (_: Exception) { url }
            return "browser?url=$encoded"
        }
    }
}
