package com.videodownloader.app.ui.home

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.core.content.ContextCompat
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.videodownloader.app.R
import com.videodownloader.app.data.engine.RouteResult
import com.videodownloader.app.service.DownloadForegroundService
import com.videodownloader.app.ui.components.AppHeaderIcon
import com.videodownloader.app.ui.components.GradientButton
import com.videodownloader.app.ui.theme.DarkRadialGlow
import com.videodownloader.app.ui.theme.LightRadialGlow
import com.videodownloader.app.ui.theme.LocalChipPalette
import com.videodownloader.app.ui.theme.LocalIsDarkTheme
import com.videodownloader.app.util.SimpleViewModelFactory
import com.videodownloader.app.util.currentApp
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun HomeScreen(
    onFetched: (String) -> Unit,
    onOpenInBrowser: (String) -> Unit = {},
    onOpenUpdates: () -> Unit = {},
    onOpenPlaylistFetchResults: (String) -> Unit = {},
    onNavigateToDownloads: () -> Unit = {},
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
) {
    val app = currentApp()
    val viewModel: HomeViewModel = viewModel(
        factory = SimpleViewModelFactory {
            HomeViewModel(it, it.downloadRouter, it.playlistEngine, it.settingsRepository, it.fetchResultCache)
        }.also { SimpleViewModelFactory.appRef = app }
    )
    val state by viewModel.uiState.collectAsState()
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val clipboard = LocalClipboardManager.current
    val scrollState = rememberScrollState()
    val isDark = LocalIsDarkTheme.current
    val chips = LocalChipPalette.current

    val chevronRotation by animateFloatAsState(
        targetValue = if (state.advancedExpanded) 180f else 0f,
        animationSpec = tween(200),
        label = "chevron"
    )

    LaunchedEffect(state.openPlaylistSessionId) {
        val sessionId = state.openPlaylistSessionId ?: return@LaunchedEffect
        viewModel.consumeOpenPlaylistSession()
        onOpenPlaylistFetchResults(sessionId)
    }

    // Design §3: shake 8 dp twice over 150 ms on invalid URL
    val shakeOffset = remember { Animatable(0f) }
    LaunchedEffect(state.shakeCounter) {
        if (state.shakeCounter > 0) {
            repeat(2) {
                shakeOffset.animateTo(8f, tween(38))
                shakeOffset.animateTo(-8f, tween(38))
            }
            shakeOffset.animateTo(0f, tween(38))
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        // Static radial glow behind top bar (§1: 10% light / 18% dark)
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .offset(y = (-140).dp)
                .size(440.dp)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(if (isDark) DarkRadialGlow else LightRadialGlow, Color.Transparent),
                    )
                )
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .verticalScroll(scrollState)
                .padding(horizontal = 16.dp)
                .padding(top = 12.dp, bottom = 112.dp),
        ) {
            // ── Top Bar (56 dp) ──
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AppHeaderIcon()
                Spacer(Modifier.width(12.dp))
                Text(
                    text = stringResource(id = R.string.app_name),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            Spacer(Modifier.height(16.dp))

            // ── URL Field (64 dp, 20 dp radius, no border until focused or error) ──
            var isFocused by remember { mutableStateOf(false) }
            val borderStroke = when {
                state.invalidUrlError -> BorderStroke(2.dp, MaterialTheme.colorScheme.error)
                isFocused -> BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
                else -> null
            }

            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp)
                    .offset { IntOffset(shakeOffset.value.dp.toPx().roundToInt(), 0) },
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                border = borderStroke,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Link,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp),
                    )
                    Spacer(Modifier.width(12.dp))

                    Box(modifier = Modifier.weight(1f)) {
                        if (state.url.isEmpty()) {
                            Text(
                                text = stringResource(id = R.string.home_url_placeholder),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                            )
                        }
                        BasicTextField(
                            value = state.url,
                            onValueChange = viewModel::onUrlChanged,
                            enabled = !state.isFetching,
                            textStyle = MaterialTheme.typography.bodyLarge.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                autoCorrectEnabled = false,
                                imeAction = ImeAction.Done,
                            ),
                            keyboardActions = KeyboardActions(
                                onDone = {
                                    if (state.url.isNotBlank() && !state.isFetching) {
                                        viewModel.onFetch(onSuccess = onFetched)
                                    }
                                }
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .onFocusChanged { isFocused = it.isFocused },
                        )
                    }

                    if (state.url.isNotEmpty()) {
                        IconButton(
                            onClick = { viewModel.onUrlChanged("") },
                            enabled = !state.isFetching,
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Clear",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    } else {
                        IconButton(
                            onClick = {
                                clipboard.getText()?.text?.let { viewModel.onUrlChanged(it) }
                            },
                            enabled = !state.isFetching,
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ContentPaste,
                                contentDescription = "Paste from clipboard",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                }
            }

            if (state.invalidUrlError) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Enter a valid link",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }

            Spacer(Modifier.height(16.dp))

            // ── Fetch Button ──
            val fetchButtonText = when {
                state.isFetching && state.retryStatus != null ->
                    "Retrying (${state.retryStatus!!.first} of ${state.retryStatus!!.second})..."
                state.isFetching -> "Fetching..."
                else -> stringResource(id = R.string.home_fetch)
            }

            GradientButton(
                text = fetchButtonText,
                icon = Icons.Rounded.Search,
                enabled = !state.isFetching,
                visuallyDisabled = state.url.isBlank(),
                isLoading = state.isFetching,
                onClick = { viewModel.onFetch(onSuccess = onFetched) },
            )

            Spacer(Modifier.height(12.dp))

            // ── Open in Browser Button (§4.1 / Design §3) ──
            OutlinedButton(
                onClick = {
                    val trimmed = state.url.trim()
                    val arg = when {
                        trimmed.isEmpty() -> ""
                        viewModel.isValidUrlInput(trimmed) -> viewModel.normalizeUrlForBrowserOrFetch(trimmed)
                        else -> trimmed // non-URL text searched with chosen engine
                    }
                    onOpenInBrowser(arg)
                },
                enabled = !state.isFetching,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                shape = CircleShape,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = chips.primaryText,
                    disabledContainerColor = MaterialTheme.colorScheme.surface,
                    disabledContentColor = chips.primaryText.copy(alpha = 0.38f),
                )
            ) {
                Icon(
                    imageVector = Icons.Rounded.Public,
                    contentDescription = "Open in Browser",
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Open in Browser",
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 16.sp
                    )
                )
            }

            // ── Inline Error Card (§12) ──
            state.routeError?.let { err ->
                Spacer(Modifier.height(12.dp))
                HomeErrorCard(
                    error = err,
                    onRetry = { viewModel.onFetch(onSuccess = onFetched) },
                    onTryDirect = { viewModel.onFetch(forceDirect = true, onSuccess = onFetched) },
                    onCheckUpdates = onOpenUpdates,
                )
            }

            Spacer(Modifier.height(16.dp))

            // ── Advanced Options Row (48 dp) ──
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { viewModel.onToggleAdvanced() }
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(id = R.string.home_advanced_options),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Icon(
                    imageVector = Icons.Rounded.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .size(22.dp)
                        .rotate(chevronRotation),
                )
            }

            // ── Advanced Options Card ──
            AnimatedVisibility(visible = state.advancedExpanded) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "Advanced options apply to Fetch only. Open in Browser ignores them.",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        AdvancedFormField(
                            label = "Origin",
                            value = state.origin,
                            onValueChange = viewModel::onOriginChanged,
                            placeholder = "https://example.com",
                        )
                        AdvancedFormField(
                            label = "Referer",
                            value = state.referer,
                            onValueChange = viewModel::onRefererChanged,
                            placeholder = "https://example.com/page",
                        )
                        AdvancedFormField(
                            label = "User-Agent",
                            value = state.userAgent,
                            onValueChange = viewModel::onUserAgentChanged,
                            placeholder = "Mozilla/5.0 …",
                        )
                        AdvancedFormField(
                            label = "Cookie",
                            value = state.cookie,
                            onValueChange = viewModel::onCookieChanged,
                            placeholder = "name=value; name2=value2",
                            minLines = 3,
                            maxLines = 6,
                        )
                        Text(
                            text = "A cookie makes the app use yt-dlp.",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Custom Headers",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        state.customHeaders.forEachIndexed { index, row ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(modifier = Modifier.weight(1f)) {
                                    AdvancedFormField(
                                        label = "Key",
                                        value = row.key,
                                        onValueChange = { viewModel.onHeaderRowChanged(index, it, row.value) },
                                        placeholder = "Authorization",
                                    )
                                }
                                Box(modifier = Modifier.weight(1f)) {
                                    AdvancedFormField(
                                        label = "Value",
                                        value = row.value,
                                        onValueChange = { viewModel.onHeaderRowChanged(index, row.key, it) },
                                        placeholder = "Bearer ...",
                                    )
                                }
                                IconButton(
                                    onClick = { viewModel.onRemoveHeaderRow(index) },
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.surfaceVariant),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "Remove header",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }

                        TextButton(
                            onClick = viewModel::onAddHeaderRow,
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.primary),
                        ) {
                            Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(id = R.string.adv_add_header), fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            Text(
                text = "Works with YouTube, Instagram, X, TikTok, Facebook, Reddit, Vimeo and more",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            )
        }
    }
}

@Composable
private fun HomeErrorCard(
    error: RouteResult,
    onRetry: () -> Unit,
    onTryDirect: () -> Unit,
    onCheckUpdates: () -> Unit,
) {
    val chips = LocalChipPalette.current
    val title: String
    val body: String?
    when (error) {
        is RouteResult.UnrecognizedLink -> {
            title = "Couldn't recognize this link"
            body = null
        }
        is RouteResult.EmptyFormatList -> {
            title = "No downloadable streams found"
            body = null
        }
        is RouteResult.PermanentError -> {
            title = "Can't download this video"
            body = error.rawMessage
        }
        is RouteResult.ExtractorError -> {
            title = "Couldn't read this video"
            body = error.rawMessage
        }
        is RouteResult.ExpiredLink -> {
            title = "Couldn't read this video"
            body = error.rawMessage
        }
        is RouteResult.NoInternet -> {
            title = "No internet connection"
            body = "Check your connection and try again."
        }
        is RouteResult.Fetched,
        is RouteResult.PlaylistDetected -> return
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = chips.errorFill,
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Rounded.Warning,
                    contentDescription = null,
                    tint = chips.errorText,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = title,
                    color = chips.errorText,
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold),
                )
            }

            if (!body.isNullOrBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = body,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            when (error) {
                is RouteResult.UnrecognizedLink -> {
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = onTryDirect) {
                        Text("Try anyway as direct download", fontWeight = FontWeight.SemiBold)
                    }
                }
                is RouteResult.ExtractorError, is RouteResult.ExpiredLink -> {
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = onRetry) {
                            Text("Retry", fontWeight = FontWeight.SemiBold)
                        }
                        TextButton(onClick = onCheckUpdates) {
                            Text("Check for updates", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                is RouteResult.NoInternet -> {
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = onRetry) {
                        Text("Retry", fontWeight = FontWeight.SemiBold)
                    }
                }
                else -> Unit
            }
        }
    }
}

@Composable
private fun AdvancedFormField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    minLines: Int = 1,
    maxLines: Int = if (minLines == 1) 1 else 6,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = if (minLines > 1) 76.dp else 48.dp),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Box(modifier = Modifier.fillMaxWidth().padding(top = 2.dp)) {
                if (value.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    singleLine = minLines == 1,
                    minLines = minLines,
                    maxLines = maxLines,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
