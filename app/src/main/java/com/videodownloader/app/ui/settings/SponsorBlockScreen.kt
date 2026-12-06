package com.videodownloader.app.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.videodownloader.app.data.model.AppSettings
import com.videodownloader.app.data.model.SponsorBlockAction
import com.videodownloader.app.data.model.SponsorBlockCategory
import com.videodownloader.app.data.model.SponsorBlockMode
import com.videodownloader.app.ui.theme.LocalChipPalette
import com.videodownloader.app.util.currentApp
import kotlinx.coroutines.launch

/**
 * Main SponsorBlock settings screen matching V5 Engine Spec §4.11 & Design Spec §15.
 */
@Composable
fun SponsorBlockScreen(
    onOpenMoreOptions: () -> Unit,
    onBack: () -> Unit,
) {
    val app = currentApp()
    val settings by app.settingsRepository.settingsFlow.collectAsState(initial = AppSettings())
    val scope = rememberCoroutineScope()

    val enabled = settings.sponsorBlockEnabled
    val mode = settings.sponsorBlockMode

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
                IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back",
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "SponsorBlock",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Switch card (Surface, 20 dp radius, 64 dp row)
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 64.dp)
                        .clickable {
                            scope.launch { app.settingsRepository.setSponsorBlockEnabled(!enabled) }
                        }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Use SponsorBlock",
                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "Cuts sponsors and other segments out of YouTube downloads.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = enabled,
                        onCheckedChange = { checked ->
                            scope.launch { app.settingsRepository.setSponsorBlockEnabled(checked) }
                        },
                    )
                }
            }

            Text(
                text = "What to do with segments",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )

            // Options card (38% alpha and non-tappable when switch is off)
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .alpha(if (enabled) 1f else 0.38f),
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                Column {
                    SponsorBlockRadioRow(
                        title = "All",
                        subtitle = "Removes all 8 segment types.",
                        selected = mode == SponsorBlockMode.ALL,
                        enabled = enabled,
                        onClick = {
                            scope.launch { app.settingsRepository.setSponsorBlockMode(SponsorBlockMode.ALL) }
                        },
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.6f),
                    )
                    SponsorBlockRadioRow(
                        title = "Sponsor only",
                        subtitle = "Removes paid promotions only.",
                        selected = mode == SponsorBlockMode.SPONSOR,
                        enabled = enabled,
                        onClick = {
                            scope.launch { app.settingsRepository.setSponsorBlockMode(SponsorBlockMode.SPONSOR) }
                        },
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.6f),
                    )
                    SponsorBlockRadioRow(
                        title = "Recommended",
                        subtitle = "Removes everything except Filler tangent/Jokes.",
                        selected = mode == SponsorBlockMode.RECOMMENDED,
                        enabled = enabled,
                        onClick = {
                            scope.launch { app.settingsRepository.setSponsorBlockMode(SponsorBlockMode.RECOMMENDED) }
                        },
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.6f),
                    )
                    SponsorBlockRadioRow(
                        title = "More options",
                        subtitle = "Choose what happens to each type.",
                        selected = mode == SponsorBlockMode.CUSTOM,
                        enabled = enabled,
                        showChevron = true,
                        onClick = {
                            scope.launch {
                                app.settingsRepository.setSponsorBlockMode(SponsorBlockMode.CUSTOM)
                                onOpenMoreOptions()
                            }
                        },
                    )
                }
            }

            // Footer (§15)
            Column(
                modifier = Modifier.padding(horizontal = 4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "Works for YouTube downloads only. Cuts land on the nearest keyframe, so a cut can be a few seconds off.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "Segments by the SponsorBlock community (sponsor.ajay.app), CC BY-NC-SA 4.0.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun SponsorBlockRadioRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    enabled: Boolean,
    showChevron: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 64.dp)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(
            selected = selected,
            onClick = if (enabled) onClick else null,
            enabled = enabled,
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (showChevron) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * SponsorBlock More options screen matching V5 Design Spec §15 & Engine Spec §4.11.
 */
@Composable
fun SponsorBlockMoreOptionsScreen(
    onBack: () -> Unit,
) {
    val app = currentApp()
    val settings by app.settingsRepository.settingsFlow.collectAsState(initial = AppSettings())
    val scope = rememberCoroutineScope()
    val chips = LocalChipPalette.current
    val fontScale = LocalConfiguration.current.fontScale

    val customMap = settings.sponsorBlockCustom
    val everythingOff = remember(customMap) {
        SponsorBlockCategory.entries.all { (customMap[it] ?: SponsorBlockAction.OFF) == SponsorBlockAction.OFF }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "More options",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Text(
                    text = "Remove cuts a segment out. Add as chapter keeps it and marks it in the chapter list.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SponsorBlockCategory.entries.forEach { category ->
                val currentAction = customMap[category] ?: SponsorBlockAction.OFF
                val options = if (category.supportsRemove) {
                    listOf(SponsorBlockAction.OFF, SponsorBlockAction.REMOVE, SponsorBlockAction.CHAPTER)
                } else {
                    listOf(SponsorBlockAction.OFF, SponsorBlockAction.CHAPTER)
                }

                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 72.dp),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                ) {
                    if (fontScale >= 1.9f) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column {
                                Text(
                                    text = category.displayName,
                                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = category.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            CategoryActionDropdown(
                                categoryName = category.displayName,
                                selected = currentAction,
                                options = options,
                                fullWidth = true,
                                onSelected = { action ->
                                    scope.launch {
                                        app.settingsRepository.setSponsorBlockCategoryAction(category, action)
                                    }
                                }
                            )
                        }
                    } else {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = category.displayName,
                                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = category.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            CategoryActionDropdown(
                                categoryName = category.displayName,
                                selected = currentAction,
                                options = options,
                                fullWidth = false,
                                onSelected = { action ->
                                    scope.launch {
                                        app.settingsRepository.setSponsorBlockCategoryAction(category, action)
                                    }
                                }
                            )
                        }
                    }
                }
            }

            if (everythingOff) {
                Text(
                    text = "Nothing is selected. Downloads are not changed.",
                    style = MaterialTheme.typography.bodySmall,
                    color = chips.warningText,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                )
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun CategoryActionDropdown(
    categoryName: String,
    selected: SponsorBlockAction,
    options: List<SponsorBlockAction>,
    fullWidth: Boolean,
    onSelected: (SponsorBlockAction) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }

    Box(
        modifier = if (fullWidth) Modifier.fillMaxWidth() else Modifier.width(140.dp)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
                .clip(RoundedCornerShape(12.dp))
                .semantics { contentDescription = "$categoryName, ${selected.label}" }
                .clickable { expanded = true },
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = selected.label,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = Icons.Rounded.ArrowDropDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            options.forEach { option ->
                val isSelected = option == selected
                DropdownMenuItem(
                    text = { Text(option.label) },
                    leadingIcon = {
                        if (isSelected) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    },
                    onClick = {
                        expanded = false
                        onSelected(option)
                    },
                )
            }
        }
    }
}
