package com.videodownloader.app.ui.settings

import android.content.Intent
import android.net.Uri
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
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.material.icons.rounded.DynamicFeed
import com.videodownloader.app.data.model.MAX_PARALLEL_DOWNLOADS
import com.videodownloader.app.data.model.MAX_THREAD_COUNT
import com.videodownloader.app.data.model.MIN_PARALLEL_DOWNLOADS
import com.videodownloader.app.data.model.MIN_THREAD_COUNT
import com.videodownloader.app.data.model.SearchEngine
import com.videodownloader.app.data.model.SponsorBlockMode
import com.videodownloader.app.ui.components.GradientButton
import com.videodownloader.app.ui.components.PillChip
import com.videodownloader.app.ui.theme.LocalChipPalette
import com.videodownloader.app.ui.theme.tabular
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onOpenUpdates: () -> Unit,
    onOpenSponsorBlock: () -> Unit = {},
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
    viewModel: SettingsViewModel = viewModel(),
) {
    val context = LocalContext.current
    val settings by viewModel.settings.collectAsState()
    val updates by viewModel.updatesState.collectAsState()
    val about by viewModel.aboutVersions.collectAsState()
    val chips = LocalChipPalette.current

    var showSearchDialog by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var showContactSheet by remember { mutableStateOf(false) }
    var showAboutScreen by remember { mutableStateOf(false) }
    var showLicensesDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        viewModel.snackbars.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    val folderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            viewModel.setStorageFolder(uri)
        }
    }

    if (showAboutScreen) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { showAboutScreen = false }, modifier = Modifier.size(48.dp)) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "About",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                SettingsCard {
                    VersionRow("VidGrab", about.appVersion)
                    SettingsDivider()
                    VersionRow("yt-dlp", about.ytDlpVersion)
                    SettingsDivider()
                    VersionRow("NewPipe Extractor", about.newPipeVersion)
                    SettingsDivider()
                    VersionRow("N_m3u8DL-RE", about.nm3u8Version)
                    SettingsDivider()
                    VersionRow("FFmpeg build", about.ffmpegVersion)
                    SettingsDivider()
                    VersionRow("WebView", about.webViewVersion)
                    SettingsDivider()
                    NavigationRow(
                        icon = Icons.Rounded.Description,
                        title = "Open-source licenses",
                        subtitle = null,
                        onClick = { showLicensesDialog = true },
                    )
                }
                Spacer(Modifier.height(104.dp))
            }
        }
    } else {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Settings",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )

            // 1. Browser (Search engine, Clear browsing data) — Design §9
            SectionLabel("Browser")
            SettingsCard {
                NavigationRow(
                    icon = Icons.Rounded.Search,
                    title = "Search engine",
                    subtitle = settings.searchEngine.displayName,
                    onClick = { showSearchDialog = true },
                )
                SettingsDivider()
                NavigationRow(
                    icon = Icons.Rounded.DeleteSweep,
                    title = "Clear browsing data",
                    subtitle = "Cookies, cache and site data",
                    onClick = { showClearConfirm = true },
                )
            }

            // 2. Preferences (Multiple Audio Tracks, SponsorBlock, Theme Light/Dark, Number of Threads)
            SectionLabel("Preferences")
            SettingsCard {
                // Multiple Audio Tracks
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { viewModel.setMultiAudioTrack(!settings.multiAudioTrackEnabled) }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.GraphicEq,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Multiple Audio Tracks",
                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "Allow more than one audio track in Fetch Results and Mix",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(
                        checked = settings.multiAudioTrackEnabled,
                        onCheckedChange = { viewModel.setMultiAudioTrack(it) },
                    )
                }

                SettingsDivider()

                // SponsorBlock (§4.11, Design §15)
                val sbSummary = if (!settings.sponsorBlockEnabled) {
                    "Off"
                } else {
                    settings.sponsorBlockMode.settingsSummary
                }
                NavigationRow(
                    icon = Icons.Rounded.ContentCut,
                    title = "SponsorBlock",
                    subtitle = sbSummary,
                    onClick = onOpenSponsorBlock,
                )

                SettingsDivider()

                // Theme (Segmented: Light / Dark) — Design §9
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Contrast,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = "Theme",
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceVariant,
                    ) {
                        Row(modifier = Modifier.padding(3.dp)) {
                            ThemeSegmentOption(
                                label = "Light",
                                selected = !settings.darkThemeEnabled,
                                onClick = { viewModel.setDarkTheme(false) },
                            )
                            ThemeSegmentOption(
                                label = "Dark",
                                selected = settings.darkThemeEnabled,
                                onClick = { viewModel.setDarkTheme(true) },
                            )
                        }
                    }
                }

                SettingsDivider()

                // Parallel Downloads slider (1–8, default 2)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                ) {
                    var parallelPos by remember(settings.parallelDownloads) {
                        mutableFloatStateOf(settings.parallelDownloads.toFloat())
                    }
                    val previewParallel = parallelPos.roundToInt()
                        .coerceIn(MIN_PARALLEL_DOWNLOADS, MAX_PARALLEL_DOWNLOADS)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DynamicFeed,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = "Parallel Downloads",
                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        PillChip(
                            text = previewParallel.toString(),
                            backgroundColor = chips.primaryFill,
                            contentColor = chips.primaryText,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Slider(
                        value = parallelPos,
                        onValueChange = { parallelPos = it },
                        onValueChangeFinished = {
                            viewModel.setParallelDownloads(previewParallel)
                        },
                        valueRange = MIN_PARALLEL_DOWNLOADS.toFloat()..MAX_PARALLEL_DOWNLOADS.toFloat(),
                        steps = MAX_PARALLEL_DOWNLOADS - MIN_PARALLEL_DOWNLOADS - 1,
                    )
                    Text(
                        text = "Maximum queued downloads running at the same time (1–8). Default: 2.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                SettingsDivider()

                // Number of Threads slider
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Speed,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = "Number of Threads",
                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        PillChip(
                            text = settings.threadCount.toString(),
                            backgroundColor = chips.primaryFill,
                            contentColor = chips.primaryText,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    var sliderPos by remember(settings.threadCount) {
                        mutableFloatStateOf(settings.threadCount.toFloat())
                    }
                    Slider(
                        value = sliderPos,
                        onValueChange = { sliderPos = it },
                        onValueChangeFinished = {
                            viewModel.setThreadCount(sliderPos.roundToInt().coerceIn(MIN_THREAD_COUNT, MAX_THREAD_COUNT))
                        },
                        valueRange = MIN_THREAD_COUNT.toFloat()..MAX_THREAD_COUNT.toFloat(),
                        steps = MAX_THREAD_COUNT - MIN_THREAD_COUNT - 1,
                    )
                    Text(
                        text = "Higher values may speed up downloads but use more bandwidth and CPU. Recommended: 4.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // 3. Storage and support (Storage Location, Updates, Contact Us, About)
            SectionLabel("Storage and support")
            SettingsCard {
                val folderLabel = remember(settings.storageLocationUri) {
                    viewModel.folderDisplayName(settings.storageLocationUri)
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { folderPicker.launch(null) }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Folder,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Storage Location",
                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = folderLabel,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (!settings.storageLocationUri.isNullOrBlank()) {
                        TextButton(
                            onClick = { viewModel.setStorageFolder(null) },
                            contentPadding = PaddingValues(horizontal = 8.dp),
                        ) { Text("Reset") }
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                SettingsDivider()

                val hasStaged = updates.stagedCount > 0
                val availCount = updates.availableCount
                val updateSubtitle = when {
                    hasStaged -> "Restart to apply updates"
                    availCount > 0 -> if (availCount == 1) "1 update available" else "$availCount updates available"
                    else -> "Check for engine and app updates"
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenUpdates)
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SystemUpdate,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Updates",
                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = updateSubtitle,
                            style = MaterialTheme.typography.bodyMedium.tabular(),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    when {
                        hasStaged -> PillChip(
                            text = "Restart",
                            backgroundColor = chips.warningFill,
                            contentColor = chips.warningText,
                        )
                        availCount > 0 -> PillChip(
                            text = availCount.toString(),
                            backgroundColor = chips.primaryFill,
                            contentColor = chips.primaryText,
                        )
                        else -> Icon(
                            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                SettingsDivider()

                NavigationRow(
                    icon = Icons.Rounded.MailOutline,
                    title = "Contact Us",
                    subtitle = "Send feedback or report an issue",
                    onClick = { showContactSheet = true },
                )

                SettingsDivider()

                NavigationRow(
                    icon = Icons.Rounded.Info,
                    title = "About",
                    subtitle = "v${about.appVersion} & open-source licenses",
                    onClick = { showAboutScreen = true },
                )
            }

            // Bottom padding so FloatingBottomBar never occludes bottom rows (Design §2 & §9)
            Spacer(Modifier.height(104.dp))
        }
    }

    if (showSearchDialog) {
        AlertDialog(
            onDismissRequest = { showSearchDialog = false },
            title = { Text("Default Search Engine", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column {
                    SearchEngine.entries.forEach { engine ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    viewModel.setSearchEngine(engine)
                                    showSearchDialog = false
                                }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = settings.searchEngine == engine,
                                onClick = {
                                    viewModel.setSearchEngine(engine)
                                    showSearchDialog = false
                                }
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(engine.displayName, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSearchDialog = false }) { Text("Cancel") }
            },
        )
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("Clear browsing data?", style = MaterialTheme.typography.titleMedium) },
            text = {
                Text(
                    "Cookies, cache, and site storage for the internal browser will be removed.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirm = false
                        viewModel.clearBrowsingData()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("Clear") }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text("Cancel") }
            },
        )
    }

    if (showContactSheet) {
        var message by remember { mutableStateOf("") }
        ModalBottomSheet(onDismissRequest = { showContactSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .navigationBarsPadding(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Contact Us",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                OutlinedTextField(
                    value = message,
                    onValueChange = { message = it },
                    placeholder = { Text("Describe your issue or feedback...") },
                    minLines = 6,
                    maxLines = 10,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                )
                Text(
                    text = "App version, Android version and device model are added automatically.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                GradientButton(
                    text = "Send",
                    enabled = message.isNotBlank(),
                    onClick = {
                        val fullBody = viewModel.buildSupportBody(message)
                        showContactSheet = false
                        val mailIntent = Intent(Intent.ACTION_SENDTO).apply {
                            data = Uri.parse("mailto:support@vidgrab.app")
                            putExtra(Intent.EXTRA_SUBJECT, "VidGrab Feedback (v${about.appVersion})")
                            putExtra(Intent.EXTRA_TEXT, fullBody)
                        }
                        runCatching { context.startActivity(mailIntent) }
                    },
                    height = 50.dp,
                )
                Spacer(Modifier.height(14.dp))
            }
        }
    }

    if (showLicensesDialog) {
        AlertDialog(
            onDismissRequest = { showLicensesDialog = false },
            title = { Text("Open-source licenses", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    LicenseEntry("yt-dlp & youtubedl-android", "The Unlicense / GPL-3.0")
                    LicenseEntry("NewPipe Extractor", "GNU General Public License v3.0")
                    LicenseEntry("N_m3u8DL-RE", "MIT License")
                    LicenseEntry("FFmpeg", "GNU LGPL v2.1+ / GPL")
                    LicenseEntry("EasyList & EasyPrivacy", "Ad filter lists (GPLv3+ / CC BY-SA)")
                    LicenseEntry("SponsorBlock (sponsor.ajay.app)", "CC BY-NC-SA 4.0")
                    LicenseEntry("AndroidX, Jetpack Compose & Material 3", "Apache License 2.0")
                    LicenseEntry("OkHttp & Coil", "Apache License 2.0")
                }
            },
            confirmButton = {
                TextButton(onClick = { showLicensesDialog = false }) { Text("Close") }
            },
        )
    }
}

@Composable
private fun SectionLabel(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.padding(horizontal = 4.dp),
    )
}

@Composable
private fun SettingsCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(content = content)
    }
}

@Composable
private fun SettingsDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 16.dp),
        thickness = 1.dp,
        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.6f),
    )
}

@Composable
private fun NavigationRow(
    icon: ImageVector,
    title: String,
    subtitle: String?,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun VersionRow(label: String, version: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = version,
            style = MaterialTheme.typography.bodyMedium.tabular(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ThemeSegmentOption(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .clip(CircleShape)
            .clickable(onClick = onClick),
        shape = CircleShape,
        color = if (selected) MaterialTheme.colorScheme.surface else Color.Transparent,
        tonalElevation = if (selected) 2.dp else 0.dp,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
            ),
            color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun LicenseEntry(name: String, license: String) {
    Column {
        Text(name, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold))
        Text(license, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
