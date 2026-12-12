package com.videodownloader.app.ui.settings

import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshContainer
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.videodownloader.app.data.update.*
import com.videodownloader.app.ui.components.GradientButton
import com.videodownloader.app.ui.components.PillChip
import com.videodownloader.app.ui.theme.LocalActionGradient
import com.videodownloader.app.ui.theme.LocalChipPalette
import com.videodownloader.app.ui.theme.tabular
import java.text.SimpleDateFormat
import java.util.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpdatesScreen(
    onBack: () -> Unit,
    onOpenGitHub: (String) -> Unit = {},
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
    viewModel: UpdatesViewModel = viewModel(),
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE ||
        configuration.screenWidthDp >= 600

    val state by viewModel.state.collectAsState()
    val activeDownloads by viewModel.activeDownloadsCount.collectAsState()

    var notesTarget by remember { mutableStateOf<ComponentUiState?>(null) }
    var showRestartConfirm by remember { mutableStateOf(false) }
    var showInstallConfirm by remember { mutableStateOf(false) }
    var showAllowInstallDialog by remember { mutableStateOf<Uri?>(null) }

    val unknownSourcesLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        viewModel.onUnknownSourcesReturned()
    }

    LaunchedEffect(Unit) {
        viewModel.onEnterScreen()
        viewModel.events.collect { event ->
            when (event) {
                is UpdateEvent.ShowSnackbar -> snackbarHostState.showSnackbar(event.message)
                is UpdateEvent.RequestUnknownSourcesPermission -> {
                    showAllowInstallDialog = event.packageUri
                }
            }
        }
    }

    fun triggerRestart() {
        if (activeDownloads > 0) {
            showRestartConfirm = true
        } else {
            viewModel.restartAppNow()
        }
    }

    fun triggerAppInstall() {
        if (activeDownloads > 0) {
            showInstallConfirm = true
        } else {
            viewModel.installAppUpdate()
        }
    }

    val engineRows = state.components.filter { !it.component.isApp }
    val appRows = state.components.filter { it.component.isApp }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back",
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "Updates",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        },
        bottomBar = {
            if (state.summaryKind == SummaryKind.RESTART_NEEDED) {
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                    ) {
                        GradientButton(
                            text = "Restart app",
                            icon = Icons.Rounded.RestartAlt,
                            onClick = ::triggerRestart,
                            height = 50.dp,
                        )
                    }
                }
            }
        }
    ) { padding ->
        val pullState = rememberPullToRefreshState()
        if (pullState.isRefreshing) {
            LaunchedEffect(true) {
                viewModel.checkNow()
            }
        }
        LaunchedEffect(state.summaryKind) {
            if (state.summaryKind != SummaryKind.CHECKING && pullState.isRefreshing) {
                pullState.endRefresh()
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .nestedScroll(pullState.nestedScrollConnection),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                SummaryCard(
                    state = state,
                    onCheck = { viewModel.checkNow() },
                    onUpdateAll = { viewModel.updateAll() },
                    onRestart = ::triggerRestart,
                )

                if (isLandscape) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SectionHeader("Engines")
                            ComponentsCard(
                                rows = engineRows,
                                archInfo = state.architectureInfo,
                                onUpdate = { viewModel.updateComponent(it) },
                                onCancel = { viewModel.cancelDownload(it) },
                                onInstallApp = ::triggerAppInstall,
                                onOpenNotes = { notesTarget = it },
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SectionHeader("App")
                            ComponentsCard(
                                rows = appRows,
                                archInfo = state.architectureInfo,
                                onUpdate = { viewModel.updateComponent(it) },
                                onCancel = { viewModel.cancelDownload(it) },
                                onInstallApp = ::triggerAppInstall,
                                onOpenNotes = { notesTarget = it },
                            )
                            ArchitectureInfoCard(
                                archInfo = state.architectureInfo,
                                onOpenGitHub = { onOpenGitHub(UpdateManager.VIDGRAB_RELEASES_URL) },
                            )
                        }
                    }
                } else {
                    SectionHeader("Engines")
                    ComponentsCard(
                        rows = engineRows,
                        archInfo = state.architectureInfo,
                        onUpdate = { viewModel.updateComponent(it) },
                        onCancel = { viewModel.cancelDownload(it) },
                        onInstallApp = ::triggerAppInstall,
                        onOpenNotes = { notesTarget = it },
                    )

                    SectionHeader("App")
                    ComponentsCard(
                        rows = appRows,
                        archInfo = state.architectureInfo,
                        onUpdate = { viewModel.updateComponent(it) },
                        onCancel = { viewModel.cancelDownload(it) },
                        onInstallApp = ::triggerAppInstall,
                        onOpenNotes = { notesTarget = it },
                    )
                    ArchitectureInfoCard(
                        archInfo = state.architectureInfo,
                        onOpenGitHub = { onOpenGitHub(UpdateManager.VIDGRAB_RELEASES_URL) },
                    )
                }

                // Footer note (Design §10)
                Text(
                    text = "Engine and app releases are verified with SHA-256 before staging or installation.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                )

                Spacer(Modifier.height(16.dp))
            }

            if (pullState.isRefreshing || pullState.progress > 0f) {
                PullToRefreshContainer(
                    state = pullState,
                    modifier = Modifier.align(Alignment.TopCenter),
                )
            }
        }
    }

    notesTarget?.let { target ->
        ReleaseNotesSheet(
            row = target,
            onDismiss = { notesTarget = null },
            onAction = {
                notesTarget = null
                when (target.stage) {
                    RowStage.READY_TO_INSTALL -> triggerAppInstall()
                    RowStage.UPDATE_AVAILABLE, RowStage.FAILED -> viewModel.updateComponent(target.component)
                    else -> {}
                }
            },
        )
    }

    if (showRestartConfirm) {
        AlertDialog(
            onDismissRequest = { showRestartConfirm = false },
            title = { Text("Restart now?", style = MaterialTheme.typography.titleMedium) },
            text = {
                Text(
                    "Active downloads will pause and resume when VidGrab reopens.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRestartConfirm = false
                        viewModel.restartAppNow()
                    }
                ) { Text("Restart") }
            },
            dismissButton = {
                TextButton(onClick = { showRestartConfirm = false }) { Text("Cancel") }
            },
        )
    }

    if (showInstallConfirm) {
        AlertDialog(
            onDismissRequest = { showInstallConfirm = false },
            title = { Text("Install update?", style = MaterialTheme.typography.titleMedium) },
            text = {
                Text(
                    "VidGrab will close to finish installing. Active downloads will pause and resume after reopening.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showInstallConfirm = false
                        viewModel.installAppUpdate()
                    }
                ) { Text("Install") }
            },
            dismissButton = {
                TextButton(onClick = { showInstallConfirm = false }) { Text("Cancel") }
            },
        )
    }

    showAllowInstallDialog?.let { pkgUri ->
        AlertDialog(
            onDismissRequest = { showAllowInstallDialog = null },
            title = { Text("Allow installing updates", style = MaterialTheme.typography.titleMedium) },
            text = {
                Text(
                    "Allow VidGrab to install app updates in Android settings.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showAllowInstallDialog = null
                        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, pkgUri)
                        unknownSourcesLauncher.launch(intent)
                    }
                ) { Text("Open settings") }
            },
            dismissButton = {
                TextButton(onClick = { showAllowInstallDialog = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.padding(horizontal = 4.dp),
    )
}

@Composable
private fun SummaryCard(
    state: UpdatesUiState,
    onCheck: () -> Unit,
    onUpdateAll: () -> Unit,
    onRestart: () -> Unit,
) {
    val chips = LocalChipPalette.current

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when (state.summaryKind) {
                SummaryKind.CHECKING -> {
                    Box(modifier = Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(modifier = Modifier.size(26.dp), strokeWidth = 2.5.dp)
                    }
                }
                SummaryKind.ALL_UP_TO_DATE -> {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(chips.successFill),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = chips.successText)
                    }
                }
                SummaryKind.UPDATES_AVAILABLE -> {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(chips.primaryFill),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.SystemUpdateAlt, contentDescription = null, tint = chips.primaryText)
                    }
                }
                SummaryKind.RESTART_NEEDED -> {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(chips.warningFill),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.RestartAlt, contentDescription = null, tint = chips.warningText)
                    }
                }
                SummaryKind.OFFLINE -> {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(chips.errorFill),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.WifiOff, contentDescription = null, tint = chips.errorText)
                    }
                }
                SummaryKind.CHECK_FAILED -> {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(chips.warningFill),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = chips.warningText)
                    }
                }
                SummaryKind.NOT_CHECKED -> {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surfaceVariant),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.CloudSync, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            Spacer(Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                val headline = when (state.summaryKind) {
                    SummaryKind.NOT_CHECKED -> "Check for updates"
                    SummaryKind.CHECKING -> "Checking for updates..."
                    SummaryKind.ALL_UP_TO_DATE -> "Everything is up to date"
                    SummaryKind.UPDATES_AVAILABLE -> if (state.availableCount == 1) "1 update available" else "${state.availableCount} updates available"
                    SummaryKind.RESTART_NEEDED -> "Restart to finish updating"
                    SummaryKind.OFFLINE -> "No internet connection"
                    SummaryKind.CHECK_FAILED -> "Couldn't check right now"
                }
                val subline = when (state.summaryKind) {
                    SummaryKind.NOT_CHECKED -> "Check engines and app releases"
                    SummaryKind.CHECKING -> "Contacting release servers"
                    SummaryKind.ALL_UP_TO_DATE,
                    SummaryKind.UPDATES_AVAILABLE -> if (state.lastCheckedAtMillis > 0L) {
                        "Last checked ${formatCheckedTime(state.lastCheckedAtMillis)}"
                    } else ""
                    SummaryKind.RESTART_NEEDED -> "${state.stagedCount} ready to apply on restart"
                    SummaryKind.OFFLINE -> "Check your connection and try again"
                    SummaryKind.CHECK_FAILED -> if (state.rateLimitResetEpochSec != null) {
                        val mins = ((state.rateLimitResetEpochSec - (System.currentTimeMillis() / 1000L)) / 60L).coerceAtLeast(1)
                        "GitHub rate limit · try in $mins min"
                    } else "Try again shortly"
                }
                Text(
                    text = headline,
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                if (subline.isNotBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = subline,
                        style = MaterialTheme.typography.bodyMedium.tabular(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.width(8.dp))

            when (state.summaryKind) {
                SummaryKind.NOT_CHECKED -> {
                    Button(
                        onClick = onCheck,
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    ) { Text("Check") }
                }
                SummaryKind.ALL_UP_TO_DATE -> {
                    OutlinedButton(
                        onClick = onCheck,
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    ) { Text("Check") }
                }
                SummaryKind.UPDATES_AVAILABLE -> {
                    Button(
                        onClick = onUpdateAll,
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    ) { Text(if (state.availableCount > 1) "Update all" else "Update") }
                }
                SummaryKind.RESTART_NEEDED -> {
                    OutlinedButton(
                        onClick = onRestart,
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    ) { Text("Restart") }
                }
                SummaryKind.OFFLINE,
                SummaryKind.CHECK_FAILED -> {
                    OutlinedButton(
                        onClick = onCheck,
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    ) { Text("Retry") }
                }
                SummaryKind.CHECKING -> {}
            }
        }
    }
}

@Composable
private fun ComponentsCard(
    rows: List<ComponentUiState>,
    archInfo: InstalledArchitectureInfo?,
    onUpdate: (ComponentId) -> Unit,
    onCancel: (ComponentId) -> Unit,
    onInstallApp: () -> Unit,
    onOpenNotes: (ComponentUiState) -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column {
            rows.forEachIndexed { index, row ->
                ComponentRow(
                    row = row,
                    archInfo = archInfo,
                    onUpdate = { onUpdate(row.component) },
                    onCancel = { onCancel(row.component) },
                    onInstallApp = onInstallApp,
                    onOpenNotes = {
                        if (!row.candidate?.releaseNotes.isNullOrBlank()) {
                            onOpenNotes(row)
                        }
                    },
                )
                if (index < rows.lastIndex) {
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        thickness = 1.dp,
                        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.6f),
                    )
                }
            }
        }
    }
}

@Composable
private fun ArchitectureInfoCard(
    archInfo: InstalledArchitectureInfo?,
    onOpenGitHub: () -> Unit,
) {
    val variantText = archInfo?.variantDescription ?: "Detecting..."
    val deviceAbisText = archInfo?.deviceAbisLabel ?: "-"
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Build architecture: $variantText",
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "Device supported ABIs: $deviceAbisText",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onOpenGitHub)
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "GitHub releases: ${UpdateManager.VIDGRAB_GITHUB_REPO}",
                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ComponentRow(
    row: ComponentUiState,
    archInfo: InstalledArchitectureInfo?,
    onUpdate: () -> Unit,
    onCancel: () -> Unit,
    onInstallApp: () -> Unit,
    onOpenNotes: () -> Unit,
) {
    val chips = LocalChipPalette.current
    val hasNotes = !row.candidate?.releaseNotes.isNullOrBlank()
    val archShort = archInfo?.variant?.shortLabel ?: "device ABI"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = hasNotes, onClick = onOpenNotes)
            .padding(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = row.component.displayName,
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(2.dp))
                val statusLine = when (row.stage) {
                    RowStage.INSTALLED -> if (row.component.isApp) {
                        "Installed ${row.installedVersion} · $archShort"
                    } else {
                        "Installed ${row.installedVersion}"
                    }
                    RowStage.CHECKING -> "Checking..."
                    RowStage.UP_TO_DATE -> when {
                        row.component.isApp && row.missingArchAsset ->
                            "Installed ${row.installedVersion} · no $archShort APK in ${row.candidate?.versionName ?: "latest"}"
                        row.component.isApp -> "Latest ${row.installedVersion} · $archShort"
                        else -> "Latest ${row.installedVersion}"
                    }
                    RowStage.UPDATE_AVAILABLE -> if (row.component.isApp) {
                        "${row.installedVersion} → ${row.candidate?.versionName ?: ""} ($archShort)"
                    } else {
                        "${row.installedVersion} → ${row.candidate?.versionName ?: ""}"
                    }
                    RowStage.DOWNLOADING -> {
                        val dl = formatBytes(row.downloadedBytes)
                        val tot = row.totalBytes?.let { " / ${formatBytes(it)}" }.orEmpty()
                        "$dl$tot · ${row.progressPercent}%"
                    }
                    RowStage.PAUSED -> "Paused · ${row.progressPercent}%"
                    RowStage.VERIFYING -> if (row.component.isApp) "Verifying package..." else "Verifying..."
                    RowStage.BUNDLED_ONLY -> "This device restricts downloaded binaries"
                    RowStage.BUILTIN_ONLY -> "Kotlin HLS/DASH engine (${archInfo?.runtimeAbiLabel ?: archShort})"
                    RowStage.STAGED -> "${row.stagedVersion ?: ""} ready to apply"
                    RowStage.READY_TO_INSTALL -> "VidGrab ${row.candidate?.versionName ?: ""} ready ($archShort)"
                    RowStage.INSTALLING -> "Installing..."
                    RowStage.FAILED -> row.errorMessage ?: "Couldn't download"
                }
                Text(
                    text = statusLine,
                    style = MaterialTheme.typography.bodyMedium.tabular(),
                    color = if (row.stage == RowStage.FAILED) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(Modifier.width(12.dp))

            when (row.stage) {
                RowStage.CHECKING, RowStage.INSTALLING -> {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                }
                RowStage.UP_TO_DATE -> {
                    PillChip(
                        text = "Up to date",
                        backgroundColor = chips.successFill,
                        contentColor = chips.successText,
                    )
                }
                RowStage.BUNDLED_ONLY -> {
                    PillChip(
                        text = "Bundled only",
                        backgroundColor = chips.warningFill,
                        contentColor = chips.warningText,
                    )
                }
                RowStage.BUILTIN_ONLY -> {
                    PillChip(
                        text = "Built-in",
                        backgroundColor = chips.neutralFill,
                        contentColor = chips.neutralText,
                    )
                }
                RowStage.STAGED -> {
                    PillChip(
                        text = "Restart needed",
                        backgroundColor = chips.warningFill,
                        contentColor = chips.warningText,
                    )
                }
                RowStage.UPDATE_AVAILABLE -> {
                    FilledTonalButton(
                        onClick = onUpdate,
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    ) { Text("Update") }
                }
                RowStage.PAUSED -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        FilledTonalButton(
                            onClick = onUpdate,
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) { Text("Resume") }
                        IconButton(onClick = onCancel, modifier = Modifier.size(48.dp)) {
                            Icon(Icons.Rounded.Close, contentDescription = "Cancel update")
                        }
                    }
                }
                RowStage.DOWNLOADING -> {
                    IconButton(onClick = onCancel, modifier = Modifier.size(48.dp)) {
                        Icon(Icons.Rounded.Close, contentDescription = "Cancel update")
                    }
                }
                RowStage.READY_TO_INSTALL -> {
                    Button(
                        onClick = onInstallApp,
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    ) { Text("Install") }
                }
                RowStage.FAILED -> {
                    OutlinedButton(
                        onClick = {
                            if (row.component.isApp && row.errorMessage == "Install cancelled") onInstallApp()
                            else onUpdate()
                        },
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    ) { Text("Retry") }
                }
                RowStage.INSTALLED, RowStage.VERIFYING -> {}
            }
        }

        if (row.stage == RowStage.DOWNLOADING || row.stage == RowStage.VERIFYING) {
            Spacer(Modifier.height(10.dp))
            if (row.stage == RowStage.VERIFYING) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp)),
                )
            } else {
                val fraction = (row.progressPercent / 100f).coerceIn(0f, 1f)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(fraction)
                            .fillMaxHeight()
                            .background(LocalActionGradient.current),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReleaseNotesSheet(
    row: ComponentUiState,
    onDismiss: () -> Unit,
    onAction: () -> Unit,
) {
    val maxHeight = (LocalConfiguration.current.screenHeightDp * 0.6f).dp
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = maxHeight)
                .padding(horizontal = 20.dp)
                .navigationBarsPadding(),
        ) {
            Text(
                text = "${row.component.displayName} ${row.candidate?.versionName.orEmpty()}",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(10.dp))
            Box(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = row.candidate?.releaseNotes?.ifBlank { "No changelog provided." } ?: "No changelog provided.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(14.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(14.dp),
                ) { Text("Close") }
                if (row.stage == RowStage.UPDATE_AVAILABLE || row.stage == RowStage.READY_TO_INSTALL) {
                    Button(
                        onClick = onAction,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp),
                    ) { Text(if (row.stage == RowStage.READY_TO_INSTALL) "Install" else "Update") }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

private fun formatCheckedTime(millis: Long): String {
    val now = Calendar.getInstance()
    val then = Calendar.getInstance().apply { timeInMillis = millis }
    val timeFormat = SimpleDateFormat("h:mm a", Locale.US)
    val sameDay = now.get(Calendar.YEAR) == then.get(Calendar.YEAR) &&
        now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
    if (sameDay) return "today, ${timeFormat.format(Date(millis))}"

    now.add(Calendar.DAY_OF_YEAR, -1)
    val yesterday = now.get(Calendar.YEAR) == then.get(Calendar.YEAR) &&
        now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
    if (yesterday) return "yesterday, ${timeFormat.format(Date(millis))}"

    val dateFormat = SimpleDateFormat("MMM d, h:mm a", Locale.US)
    return dateFormat.format(Date(millis))
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> "%.1f MB".format(Locale.US, bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> "%.0f KB".format(Locale.US, bytes / 1024.0)
    else -> "$bytes B"
}
