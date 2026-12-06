package com.videodownloader.app.ui.playlist

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil.compose.AsyncImage
import com.videodownloader.app.VideoDownloaderApp
import com.videodownloader.app.data.engine.PlaylistEngine
import com.videodownloader.app.data.engine.PlaylistStreamCache
import com.videodownloader.app.data.engine.RouteResult
import com.videodownloader.app.data.model.*
import com.videodownloader.app.ui.components.GradientButton
import com.videodownloader.app.ui.playlist.PlaylistQueueHelper.EntryDisplayTier
import com.videodownloader.app.ui.theme.LocalIsDarkTheme
import com.videodownloader.app.ui.theme.ThumbnailGradient
import kotlinx.coroutines.launch

@Composable
fun VideoWiseQualityScreen(
    sessionId: String,
    onOpenSingleFetchResults: (FetchHandoff) -> Unit,
    onStartDownload: (queuedCount: Int) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val app = context.applicationContext as VideoDownloaderApp
    val session = app.playlistSessions[sessionId]
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val isDark = LocalIsDarkTheme.current

    if (session == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Button(onClick = onBack, shape = RoundedCornerShape(14.dp)) {
                Text("Go back")
            }
        }
        return
    }

    var rangeText by remember(sessionId) { mutableStateOf(session.videoRangeText) }
    var revisionTick by remember(sessionId) { mutableIntStateOf(0) }
    var resolvingEntryId by remember { mutableStateOf<String?>(null) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, sessionId) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                revisionTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val entries = session.info.entries
    val commonChoice = session.selectedCommonQuality
    val summary = remember(sessionId, revisionTick, commonChoice, entries.size) {
        PlaylistQueueHelper.evaluatePlaylistSummary(session, commonChoice)
    }

    val greenTint = if (isDark) Color(0xFF22C55E) else Color(0xFF159A5B)
    val greenCardFill = if (isDark) Color(0xFF113022) else Color(0xFFECF9F1)
    val greenCardBorder = if (isDark) Color(0xFF22C55E) else Color(0xFF34A853)
    val greenSubText = if (isDark) Color(0xFF4ADE80) else Color(0xFF15803D)

    val blueTint = if (isDark) Color(0xFF60A5FA) else Color(0xFF2563EB)
    val blueCardFill = if (isDark) Color(0xFF13264A) else Color(0xFFEFF6FF)
    val blueCardBorder = if (isDark) Color(0xFF60A5FA) else Color(0xFF3B82F6)
    val blueSubText = if (isDark) Color(0xFF93C5FD) else Color(0xFF1D4ED8)

    val redTint = if (isDark) Color(0xFFF87171) else Color(0xFFDC2626)
    val redCardFill = if (isDark) Color(0xFF361519) else Color(0xFFFEF2F2)
    val redCardBorder = if (isDark) Color(0xFFF87171) else Color(0xFFEF4444)
    val redSubText = if (isDark) Color(0xFFFCA5A5) else Color(0xFFDC2626)

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Top bar ("<- Choose Video")
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        onClick = onBack,
                        modifier = Modifier.size(40.dp),
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = "Back",
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = "Choose Video",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                }

                // Range box ("3. Choose Video.png" & "4. Range applied.png")
                OutlinedTextField(
                    value = rangeText,
                    onValueChange = { next ->
                        rangeText = next
                        session.videoRangeText = next
                        if (next.isBlank()) {
                            session.excludedEntryIds.clear()
                        } else {
                            val selectedIndices = PlaylistEngine.parseVideoRange(next, entries.size)
                            if (selectedIndices != null) {
                                session.excludedEntryIds.clear()
                                entries.forEachIndexed { idx, entry ->
                                    if (idx !in selectedIndices) {
                                        session.excludedEntryIds.add(entry.id)
                                    }
                                }
                            }
                        }
                        revisionTick++
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    label = { Text("Video range") },
                    placeholder = { Text("e.g. 1-5,9,15-23") },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = MaterialTheme.colorScheme.surface,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                        unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                    ),
                )

                Spacer(Modifier.height(10.dp))

                // Selected count & 3-color legend
                Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                    Text(
                        text = "${summary.selectedCount} of ${entries.size} selected",
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        LegendItem(color = greenTint, label = "Selected")
                        LegendItem(color = blueTint, label = "Lower quality")
                        LegendItem(color = redTint, label = "Skipped")
                    }
                }

                Spacer(Modifier.height(10.dp))

                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = 4.dp,
                        bottom = 96.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    itemsIndexed(entries, key = { _, e -> e.id }) { idx, entry ->
                        val status = remember(revisionTick, idx, commonChoice) {
                            PlaylistQueueHelper.evaluateEntryQuality(session, entry, commonChoice)
                        }
                        val cardFill = when (status.tier) {
                            EntryDisplayTier.SELECTED -> greenCardFill
                            EntryDisplayTier.LOWER_QUALITY -> blueCardFill
                            EntryDisplayTier.SKIPPED -> redCardFill
                        }
                        val cardBorder = when (status.tier) {
                            EntryDisplayTier.SELECTED -> greenCardBorder
                            EntryDisplayTier.LOWER_QUALITY -> blueCardBorder
                            EntryDisplayTier.SKIPPED -> redCardBorder
                        }
                        val subColor = when (status.tier) {
                            EntryDisplayTier.SELECTED -> greenSubText
                            EntryDisplayTier.LOWER_QUALITY -> blueSubText
                            EntryDisplayTier.SKIPPED -> redSubText
                        }
                        val isTicked = status.tier != EntryDisplayTier.SKIPPED
                        val checkboxColor = when (status.tier) {
                            EntryDisplayTier.SELECTED -> greenTint
                            EntryDisplayTier.LOWER_QUALITY -> blueTint
                            EntryDisplayTier.SKIPPED -> redTint
                        }
                        val isBusy = resolvingEntryId == entry.id

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // Left tick checkbox
                            Box(
                                modifier = Modifier
                                    .size(26.dp)
                                    .clip(RoundedCornerShape(7.dp))
                                    .then(
                                        if (isTicked) {
                                            Modifier.background(checkboxColor)
                                        } else {
                                            Modifier
                                                .background(MaterialTheme.colorScheme.surface)
                                                .border(1.5.dp, redTint, RoundedCornerShape(7.dp))
                                        }
                                    )
                                    .clickable {
                                        if (entry.id in session.excludedEntryIds) {
                                            session.excludedEntryIds.remove(entry.id)
                                        } else {
                                            session.excludedEntryIds.add(entry.id)
                                        }
                                        val compact = PlaylistQueueHelper.formatEntryRange(entries, session.excludedEntryIds)
                                        session.videoRangeText = compact
                                        rangeText = compact
                                        revisionTick++
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                if (isTicked) {
                                    Icon(
                                        imageVector = Icons.Rounded.Check,
                                        contentDescription = if (isTicked) "Included" else "Excluded",
                                        tint = Color.White,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }

                            Spacer(Modifier.width(12.dp))

                            // Right colored entry card ("1. Episode 01", "720p · 1080p not available", "Skipped")
                            Surface(
                                onClick = {
                                    if (resolvingEntryId != null) return@Surface
                                    scope.launch {
                                        val analysis = session.analyses[entry.id]
                                        val result = analysis?.fetchResult
                                            ?: PlaylistStreamCache.get(entry.url)
                                            ?: run {
                                                resolvingEntryId = entry.id
                                                when (val r = app.playlistEngine.extractEntryStreams(entry.url, session.headers)) {
                                                    is RouteResult.Fetched -> {
                                                        PlaylistStreamCache.put(entry.url, r.result)
                                                        session.analyses[entry.id] = PlaylistVideoAnalysis(
                                                            entry = entry,
                                                            state = PlaylistVideoState.READY,
                                                            fetchResult = r.result,
                                                        )
                                                        resolvingEntryId = null
                                                        r.result
                                                    }
                                                    else -> {
                                                        resolvingEntryId = null
                                                        app.emitSnackbar("Couldn\u2019t load streams for this video")
                                                        return@launch
                                                    }
                                                }
                                            }

                                        val overrideSel = session.perVideoOverrides[entry.id]
                                        val resolved = if (commonChoice != null) {
                                            PlaylistEngine.resolveEffectiveSelection(commonChoice, result)
                                        } else {
                                            null
                                        }
                                        val effectiveSel = overrideSel?.takeIf { it.isValid } ?: resolved?.selection
                                        val preselectedId = effectiveSel?.mix?.id
                                            ?: effectiveSel?.video?.id
                                            ?: effectiveSel?.audio?.firstOrNull()?.id
                                        val initialTab = when {
                                            effectiveSel != null && effectiveSel.mix == null && effectiveSel.video == null && effectiveSel.audio.isNotEmpty() -> "AUDIO"
                                            commonChoice?.kind == PlaylistQualityKind.AUDIO && overrideSel == null -> "AUDIO"
                                            else -> "VIDEO"
                                        }
                                        val notice = if (
                                            overrideSel == null &&
                                            resolved?.usedLowerFallback == true &&
                                            commonChoice != null &&
                                            resolved.matchedLabel.isNotBlank()
                                        ) {
                                            "${commonChoice.displayLabel} not available. ${resolved.matchedLabel} selected automatically."
                                        } else {
                                            null
                                        }

                                        val resultWithMeta = result.copy(
                                            pageTitle = result.pageTitle?.ifBlank { null } ?: entry.title,
                                            thumbnailUrl = result.thumbnailUrl ?: entry.thumbnailUrl ?: session.info.firstThumbnailUrl,
                                        )
                                        onOpenSingleFetchResults(
                                            FetchHandoff(
                                                result = resultWithMeta,
                                                initialTab = initialTab,
                                                preselectedStreamId = preselectedId,
                                                playlistSessionId = session.id,
                                                playlistEntryId = entry.id,
                                                playlistTitle = session.info.title,
                                                playlistVideoIndex = idx + 1,
                                                playlistTotalCount = entries.size,
                                                playlistFallbackNotice = notice,
                                            )
                                        )
                                    }
                                },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(18.dp),
                                color = cardFill,
                                border = BorderStroke(1.dp, cardBorder),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    // Thumbnail badge
                                    Box(
                                        modifier = Modifier
                                            .size(width = 72.dp, height = 44.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(ThumbnailGradient),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        val thumb = entry.thumbnailUrl ?: session.info.firstThumbnailUrl
                                        if (!thumb.isNullOrBlank()) {
                                            AsyncImage(
                                                model = thumb,
                                                contentDescription = null,
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier.fillMaxSize(),
                                            )
                                        }
                                        Box(
                                            modifier = Modifier
                                                .size(20.dp)
                                                .clip(CircleShape)
                                                .background(Color.White.copy(alpha = 0.88f)),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.PlayArrow,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(12.dp),
                                            )
                                        }
                                    }

                                    Spacer(Modifier.width(12.dp))

                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "${idx + 1}. ${entry.title}",
                                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            text = status.subtitle,
                                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                                            color = subColor,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }

                                    Spacer(Modifier.width(6.dp))

                                    if (isBusy) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(18.dp),
                                            strokeWidth = 2.dp,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    } else {
                                        Icon(
                                            imageVector = Icons.Rounded.ChevronRight,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Sticky bottom Save bar ("3. Choose Video.png" & "4. Range applied.png")
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .shadow(elevation = 12.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    GradientButton(
                        text = "Save",
                        height = 54.dp,
                        onClick = {
                            runCatching { view.performHapticFeedback(HapticFeedbackConstants.CONFIRM) }
                            onBack()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun LegendItem(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(color),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
