package com.videodownloader.app.ui.components

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.videodownloader.app.VideoDownloaderApp
import com.videodownloader.app.data.analytics.AnalyticsTracker
import com.videodownloader.app.data.model.DownloadItem
import com.videodownloader.app.data.storage.StoragePublisher
import com.videodownloader.app.service.DownloadForegroundService
import kotlinx.coroutines.launch

/**
 * Coordinates §2.4 & Design §11 pre-download checks across every Download tap:
 * 1. 2× free space check -> snackbar "Not enough storage space. Need {size} free."
 * 2. Android 8–9 WRITE_EXTERNAL_STORAGE permission (when saving to default Downloads) ->
 *    if refused, do not start and show snackbar "Storage permission is needed to save files." with Allow action.
 * 3. Android 13+ first-Download notification prompt -> "Stay updated" bottom sheet.
 * 4. Enqueue item, start foreground service, fire confirm haptic.
 */
@Composable
fun rememberDownloadStarter(
    snackbarHostState: SnackbarHostState,
    onEnqueued: (DownloadItem) -> Unit = {},
): (DownloadItem) -> Unit {
    val batchStarter = rememberBatchDownloadStarter(
        snackbarHostState = snackbarHostState,
        onEnqueued = { items -> items.firstOrNull()?.let(onEnqueued) },
    )
    return remember(batchStarter) {
        { item: DownloadItem -> batchStarter(listOf(item)) }
    }
}

@Composable
fun rememberBatchDownloadStarter(
    snackbarHostState: SnackbarHostState,
    onEnqueued: (List<DownloadItem>) -> Unit = {},
): (List<DownloadItem>) -> Unit {
    val context = LocalContext.current
    val app = context.applicationContext as VideoDownloaderApp
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val settings by app.settingsRepository.settingsFlow.collectAsState(
        initial = com.videodownloader.app.data.model.AppSettings()
    )

    var pendingItems by remember { mutableStateOf<List<DownloadItem>?>(null) }
    var showStayUpdatedSheet by remember { mutableStateOf(false) }

    fun proceedWithEnqueue(items: List<DownloadItem>) {
        if (items.isEmpty()) return
        scope.launch {
            items.forEach { item ->
                app.downloadRepository.upsert(item)
                val mode = when {
                    item.selection.mix != null -> "mix"
                    item.selection.video != null && item.selection.audio.isNotEmpty() -> "video_audio"
                    item.selection.video != null -> "video_only"
                    else -> "audio_only"
                }
                AnalyticsTracker.logDownloadStarted(
                    origin = if (items.size > 1) "playlist" else if (!item.playlistTitle.isNullOrBlank()) "playlist" else "single",
                    mode = mode,
                    container = item.outputContainer,
                    multiAudioCount = item.selection.audio.size,
                    url = item.sourceUrl,
                )
            }
            val svcIntent = Intent(context, DownloadForegroundService::class.java).apply {
                action = DownloadForegroundService.ACTION_START_QUEUE
            }
            runCatching { ContextCompat.startForegroundService(context, svcIntent) }
            runCatching {
                val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    HapticFeedbackConstants.CONFIRM
                } else {
                    HapticFeedbackConstants.LONG_PRESS
                }
                view.performHapticFeedback(flag)
            }
            onEnqueued(items)
        }
    }

    fun checkNotificationAndEnqueue(items: List<DownloadItem>) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !settings.notificationPrompted) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                pendingItems = items
                showStayUpdatedSheet = true
                return
            }
        }
        proceedWithEnqueue(items)
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        val items = pendingItems
        pendingItems = null
        if (!items.isNullOrEmpty()) {
            proceedWithEnqueue(items)
        }
    }

    var retryStorageItems by remember { mutableStateOf<List<DownloadItem>?>(null) }
    val storagePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val items = retryStorageItems
        retryStorageItems = null
        if (granted && !items.isNullOrEmpty()) {
            checkNotificationAndEnqueue(items)
        } else if (!items.isNullOrEmpty()) {
            scope.launch {
                val res = snackbarHostState.showSnackbar(
                    message = "Storage permission is needed to save files.",
                    actionLabel = "Allow",
                    duration = SnackbarDuration.Long,
                )
                if (res == SnackbarResult.ActionPerformed) {
                    retryStorageItems = items
                }
            }
        }
    }

    if (showStayUpdatedSheet) {
        StayUpdatedSheet(
            onAllow = {
                showStayUpdatedSheet = false
                scope.launch { app.settingsRepository.setNotificationPrompted(true) }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    pendingItems?.let { proceedWithEnqueue(it) }
                    pendingItems = null
                }
            },
            onNotNow = {
                showStayUpdatedSheet = false
                scope.launch { app.settingsRepository.setNotificationPrompted(true) }
                pendingItems?.let { proceedWithEnqueue(it) }
                pendingItems = null
            }
        )
    }

    return remember(settings.storageLocationUri, settings.notificationPrompted) {
        { items: List<DownloadItem> ->
            if (items.isEmpty()) {
                scope.launch { snackbarHostState.showSnackbar("No downloadable videos selected") }
            } else {
                val estSize = items.sumOf { item ->
                    item.selection.mix?.estimatedSizeBytes
                        ?: ((item.selection.video?.estimatedSizeBytes ?: 0L) +
                            item.selection.audio.sumOf { it.estimatedSizeBytes ?: 0L })
                }.takeIf { it > 0L }

                // 1. Free space check (2x estimated size, §2.4 / §12)
                if (!StoragePublisher.hasEnoughSpace(context, estSize)) {
                    val needed = StoragePublisher.formatRequiredSpace(estSize!!)
                    scope.launch {
                        snackbarHostState.showSnackbar("Not enough storage space. Need $needed free.")
                    }
                } else if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P && settings.storageLocationUri.isNullOrBlank()) {
                    // 2. Android 8-9 WRITE_EXTERNAL_STORAGE required for public Downloads (§2.4, §6, §11)
                    val granted = ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                    ) == PackageManager.PERMISSION_GRANTED
                    if (!granted) {
                        retryStorageItems = items
                        storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    } else {
                        checkNotificationAndEnqueue(items)
                    }
                } else {
                    checkNotificationAndEnqueue(items)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StayUpdatedSheet(
    onAllow: () -> Unit,
    onNotNow: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onNotNow,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        scrimColor = Color.Black.copy(alpha = 0.4f),
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(vertical = 12.dp)
                    .size(width = 36.dp, height = 4.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.outline)
            )
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 12.dp)
                .navigationBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.NotificationsActive,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(28.dp)
                )
            }

            Spacer(Modifier.height(16.dp))

            Text(
                text = "Stay updated",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )

            Spacer(Modifier.height(8.dp))

            Text(
                text = "Allow notifications to see download progress and finished files.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )

            Spacer(Modifier.height(24.dp))

            GradientButton(
                text = "Allow",
                height = 52.dp,
                onClick = onAllow
            )

            Spacer(Modifier.height(10.dp))

            TextButton(
                onClick = onNotNow,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
            ) {
                Text(
                    text = "Not now",
                    style = MaterialTheme.typography.labelLarge
                )
            }

            Spacer(Modifier.height(8.dp))
        }
    }
}
