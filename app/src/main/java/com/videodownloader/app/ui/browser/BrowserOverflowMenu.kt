package com.videodownloader.app.ui.browser

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Browser overflow menu matching V5 Design Spec §4:
 * - Top icon row: Forward, Reload
 * - New tab
 * - Fetch this page
 * - Desktop site (Switch, per tab)
 * - Block ads (Switch, all tabs, 56 dp row with per-page counter caption when on)
 * - Copy link, Share link, Open in other browser
 * Max height 80% of page area, scrollable when shorter.
 */
@Composable
fun BrowserOverflowMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    canGoForward: Boolean,
    isDesktopMode: Boolean,
    blockAdsEnabled: Boolean,
    blockedOnPage: Int,
    onForward: () -> Unit,
    onReload: () -> Unit,
    onNewTab: () -> Unit,
    onFetchThisPage: () -> Unit,
    onToggleDesktop: () -> Unit,
    onToggleBlockAds: () -> Unit,
    onCopyLink: () -> Unit,
    onShareLink: () -> Unit,
    onOpenInExternalBrowser: () -> Unit
) {
    val maxMenuHeight = (LocalConfiguration.current.screenHeightDp * 0.8f).dp

    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = Modifier
            .width(248.dp)
            .heightIn(max = maxMenuHeight)
    ) {
        // Icon row: Forward & Reload (two 44 dp half-width buttons)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = {
                        onForward()
                        onDismissRequest()
                    },
                    enabled = canGoForward,
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp)
                        .alpha(if (canGoForward) 1f else 0.38f)
                ) {
                    Icon(
                        imageVector = Icons.Filled.ArrowForward,
                        contentDescription = "Forward"
                    )
                }
                IconButton(
                    onClick = {
                        onReload()
                        onDismissRequest()
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = "Reload"
                    )
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

            // New tab
            MenuRow(
                icon = Icons.Rounded.Add,
                label = "New tab",
                onClick = {
                    onNewTab()
                    onDismissRequest()
                }
            )

            // Fetch this page
            MenuRow(
                icon = Icons.Filled.Search,
                label = "Fetch this page",
                onClick = {
                    onFetchThisPage()
                    onDismissRequest()
                }
            )

            // Desktop site (per tab)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .clickable {
                        onToggleDesktop()
                        onDismissRequest()
                    }
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Filled.DesktopWindows,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = "Desktop site",
                        style = MaterialTheme.typography.labelLarge
                    )
                }
                Switch(
                    checked = isDesktopMode,
                    onCheckedChange = {
                        onToggleDesktop()
                        onDismissRequest()
                    },
                    modifier = Modifier.scale(0.8f)
                )
            }

            // Block ads (all tabs, 56 dp row with caption when on)
            val blockedCaption = when {
                !blockAdsEnabled -> null
                blockedOnPage <= 0 -> "Nothing blocked yet"
                blockedOnPage == 1 -> "1 blocked on this page"
                else -> "$blockedOnPage blocked on this page"
            }
            val blockA11y = buildString {
                append("Block ads, ")
                append(if (blockAdsEnabled) "on" else "off")
                if (blockedCaption != null) append(", $blockedCaption")
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .semantics(mergeDescendants = true) {
                        contentDescription = blockA11y
                    }
                    .clickable {
                        onToggleBlockAds()
                        onDismissRequest()
                    }
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Shield,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(
                            text = "Block ads",
                            style = MaterialTheme.typography.labelLarge
                        )
                        if (blockedCaption != null) {
                            Text(
                                text = blockedCaption,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = blockAdsEnabled,
                    onCheckedChange = {
                        onToggleBlockAds()
                        onDismissRequest()
                    },
                    modifier = Modifier.scale(0.8f)
                )
            }

            // Copy link
            MenuRow(
                icon = Icons.Filled.ContentCopy,
                label = "Copy link",
                onClick = {
                    onCopyLink()
                    onDismissRequest()
                }
            )

            // Share link
            MenuRow(
                icon = Icons.Filled.Share,
                label = "Share link",
                onClick = {
                    onShareLink()
                    onDismissRequest()
                }
            )

        // Open in other browser
        MenuRow(
            icon = Icons.Filled.OpenInNew,
            label = "Open in other browser",
            onClick = {
                onOpenInExternalBrowser()
                onDismissRequest()
            }
        )
    }
}

@Composable
private fun MenuRow(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge
        )
    }
}
