package com.videodownloader.app.util

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import com.videodownloader.app.VideoDownloaderApp

/** Minimal manual-DI factory — swap for Hilt if the project grows past this. */
class SimpleViewModelFactory(private val creator: (VideoDownloaderApp) -> ViewModel) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        val app = appRef ?: error("appRef not set")
        return creator(app) as T
    }
    companion object { var appRef: VideoDownloaderApp? = null }
}

@Composable
fun currentApp(): VideoDownloaderApp {
    val context = LocalContext.current
    return context.applicationContext as VideoDownloaderApp
}
