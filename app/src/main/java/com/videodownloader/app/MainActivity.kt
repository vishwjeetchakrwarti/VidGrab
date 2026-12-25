package com.videodownloader.app

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.videodownloader.app.data.analytics.AnalyticsTracker
import com.videodownloader.app.data.model.AppSettings
import com.videodownloader.app.data.model.DownloadStatus
import com.videodownloader.app.data.update.EngineBootstrap
import com.videodownloader.app.ui.browser.BrowserScreen
import com.videodownloader.app.ui.components.BottomNavItem
import com.videodownloader.app.ui.components.FloatingBottomBar
import com.videodownloader.app.ui.detected.DetectedVideosScreen
import com.videodownloader.app.ui.downloadmanager.DownloadManagerScreen
import com.videodownloader.app.ui.fetchresults.FetchResultsScreen
import com.videodownloader.app.ui.home.HomeScreen
import com.videodownloader.app.ui.navigation.Screen
import com.videodownloader.app.ui.playlist.PlaylistFetchResultsScreen
import com.videodownloader.app.ui.playlist.VideoWiseQualityScreen
import com.videodownloader.app.ui.settings.SettingsScreen
import com.videodownloader.app.ui.settings.SponsorBlockMoreOptionsScreen
import com.videodownloader.app.ui.settings.SponsorBlockScreen
import com.videodownloader.app.ui.settings.UpdatesScreen
import com.videodownloader.app.ui.theme.VideoDownloaderTheme
import com.videodownloader.app.util.SimpleViewModelFactory
import com.videodownloader.app.util.currentApp
import java.net.URLDecoder
import java.util.UUID

class MainActivity : ComponentActivity() {

    private val incomingIntent = mutableStateOf<Intent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SimpleViewModelFactory.appRef = application as VideoDownloaderApp
        incomingIntent.value = intent
        enableEdgeToEdge()

        // §6 & Design §11: Never request POST_NOTIFICATIONS on launch (requested on first Download).
        setContent {
            val app = currentApp()
            val settings by app.settingsRepository.settingsFlow.collectAsState(initial = AppSettings())

            DisposableEffect(settings.darkThemeEnabled) {
                enableEdgeToEdge(
                    statusBarStyle = if (settings.darkThemeEnabled) {
                        SystemBarStyle.dark(Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                    },
                    navigationBarStyle = if (settings.darkThemeEnabled) {
                        SystemBarStyle.dark(Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                    },
                )
                onDispose {}
            }

            VideoDownloaderTheme(darkTheme = settings.darkThemeEnabled) {
                AppScaffold(
                    incomingIntent = incomingIntent.value,
                    onConsumeIntent = { incomingIntent.value = null },
                    onShareFlowDownloadComplete = {
                        setResult(Activity.RESULT_OK)
                        finish()
                    },
                    onFinishActivity = { finish() },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        incomingIntent.value = intent
    }
}

@Composable
private fun AppScaffold(
    incomingIntent: Intent?,
    onConsumeIntent: () -> Unit,
    onShareFlowDownloadComplete: () -> Unit,
    onFinishActivity: () -> Unit,
) {
    val app = currentApp()
    val context = androidx.compose.ui.platform.LocalContext.current
    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(currentRoute) {
        if (!currentRoute.isNullOrBlank()) {
            AnalyticsTracker.logScreenView(currentRoute.substringBefore('?').substringBefore('/'))
        }
    }

    val downloads by app.downloadRepository.allItems.collectAsState(initial = emptyList())
    val activeCount = remember(downloads) {
        downloads.count {
            it.status == DownloadStatus.ACTIVE ||
                it.status == DownloadStatus.QUEUED ||
                it.status == DownloadStatus.MERGING ||
                it.status == DownloadStatus.SAVING
        }
    }
    val detectedUnseenCount by app.capturedVideoDao.observeUnseenCount().collectAsState(initial = 0)

    // Launch engine update banner (§8.4 / Design §10) & global snackbars
    LaunchedEffect(Unit) {
        EngineBootstrap.consumeLaunchBannerMessage(app)?.let { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }
    LaunchedEffect(Unit) {
        app.globalSnackbars.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    var launchedFromShare by remember { mutableStateOf(false) }
    var launchedFromShareErrorBrowser by remember { mutableStateOf(false) }

    // Handle intent deep-links (Downloads notification, Updates notification, Share More Options, Share Error Browser)
    LaunchedEffect(incomingIntent) {
        val intent = incomingIntent ?: return@LaunchedEffect
        val fetchId = intent.getStringExtra("fetch_id")
        val playlistSessionId = intent.getStringExtra("playlist_session_id")
        val fromShare = intent.getBooleanExtra("from_share", false)
        val browserUrl = intent.getStringExtra("browser_url")
        val fromShareError = intent.getBooleanExtra("from_share_error", false)
        val openDownloads = intent.getBooleanExtra("open_downloads", false)
        val openUpdates = intent.getBooleanExtra("open_updates", false)

        when {
            !playlistSessionId.isNullOrBlank() && app.playlistSessions.containsKey(playlistSessionId) -> {
                launchedFromShare = fromShare
                navController.navigate(Screen.PlaylistFetchResults.createRoute(playlistSessionId)) {
                    launchSingleTop = true
                }
            }
            !fetchId.isNullOrBlank() && app.fetchResultCache.containsKey(fetchId) -> {
                launchedFromShare = fromShare
                navController.navigate(Screen.FetchResults.createRoute(fetchId)) {
                    launchSingleTop = true
                }
            }
            !browserUrl.isNullOrBlank() -> {
                launchedFromShareErrorBrowser = fromShareError
                navController.navigate(Screen.Browser.createRoute(browserUrl)) {
                    launchSingleTop = true
                }
            }
            openUpdates -> {
                navController.navigate(Screen.Updates.route) {
                    launchSingleTop = true
                }
            }
            openDownloads -> {
                navController.navigate(Screen.DownloadManager.route) {
                    popUpTo(Screen.Home.route) { saveState = true }
                    launchSingleTop = true
                }
            }
        }
        onConsumeIntent()
    }

    val topLevelRoutes = remember {
        setOf(
            Screen.Home.route,
            Screen.Detected.route,
            Screen.DownloadManager.route,
            Screen.Settings.route,
        )
    }
    val showBottomBar = currentRoute in topLevelRoutes

    val navItems = listOf(
        BottomNavItem(
            route = Screen.Home.route,
            label = "Home",
            icon = Icons.Outlined.Home,
            selectedIcon = Icons.Filled.Home,
        ),
        BottomNavItem(
            route = Screen.Detected.route,
            label = "Detected",
            icon = Icons.Outlined.VideoLibrary,
            selectedIcon = Icons.Filled.VideoLibrary,
            badgeCount = detectedUnseenCount,
        ),
        BottomNavItem(
            route = Screen.DownloadManager.route,
            label = "Downloads",
            icon = Icons.Outlined.CloudDownload,
            selectedIcon = Icons.Filled.CloudDownload,
            badgeCount = activeCount,
        ),
        BottomNavItem(
            route = Screen.Settings.route,
            label = "Settings",
            icon = Icons.Outlined.Settings,
            selectedIcon = Icons.Filled.Settings,
        ),
    )

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.padding(bottom = if (showBottomBar) 88.dp else 16.dp),
            )
        },
        bottomBar = {
            if (showBottomBar) {
                FloatingBottomBar(
                    items = navItems,
                    currentRoute = currentRoute,
                    onNavigate = { route ->
                        navController.navigate(route) {
                            popUpTo(Screen.Home.route) { saveState = true }
                            launchSingleTop = true
                            restoreState = true
                        }
                    },
                )
            }
        }
    ) { _ ->
        NavHost(
            navController = navController,
            startDestination = Screen.Home.route,
            modifier = Modifier.fillMaxSize(),
        ) {
            composable(Screen.Home.route) {
                HomeScreen(
                    onFetched = { fetchId ->
                        launchedFromShare = false
                        navController.navigate(Screen.FetchResults.createRoute(fetchId))
                    },
                    onOpenInBrowser = { url ->
                        launchedFromShareErrorBrowser = false
                        navController.navigate(Screen.Browser.createRoute(url))
                    },
                    onOpenUpdates = {
                        navController.navigate(Screen.Updates.route)
                    },
                    onOpenPlaylistFetchResults = { sessionId ->
                        launchedFromShare = false
                        navController.navigate(Screen.PlaylistFetchResults.createRoute(sessionId))
                    },
                    onNavigateToDownloads = {
                        navController.navigate(Screen.DownloadManager.route) {
                            popUpTo(Screen.Home.route) { saveState = true }
                            launchSingleTop = true
                        }
                    },
                    snackbarHostState = snackbarHostState,
                )
            }

            composable(Screen.Detected.route) {
                DetectedVideosScreen(
                    onOpenInBrowser = { url ->
                        launchedFromShareErrorBrowser = false
                        navController.navigate(Screen.Browser.createRoute(url))
                    },
                    onNavigateToFetchResults = { handoff ->
                        launchedFromShare = false
                        val fetchId = UUID.randomUUID().toString()
                        app.fetchResultCache[fetchId] = handoff
                        navController.navigate(Screen.FetchResults.createRoute(fetchId))
                    },
                    onNavigateToUpdates = {
                        navController.navigate(Screen.Updates.route)
                    },
                )
            }

            composable(
                route = Screen.FetchResults.route,
                arguments = listOf(navArgument("fetchId") { type = NavType.StringType }),
            ) { backStack ->
                val fetchId = backStack.arguments?.getString("fetchId").orEmpty()
                val isPlaylistEdit = !app.fetchResultCache[fetchId]?.playlistSessionId.isNullOrBlank()
                FetchResultsScreen(
                    fetchId = fetchId,
                    onDownloadStarted = {
                        if (launchedFromShare && !isPlaylistEdit) {
                            launchedFromShare = false
                            onShareFlowDownloadComplete()
                        } else {
                            navController.popBackStack()
                        }
                    },
                    onBack = {
                        if (launchedFromShare && !isPlaylistEdit) {
                            launchedFromShare = false
                            onFinishActivity()
                        } else {
                            navController.popBackStack()
                        }
                    },
                )
            }

            composable(Screen.DownloadManager.route) {
                DownloadManagerScreen(
                    onOpenHome = {
                        navController.navigate(Screen.Home.route) {
                            popUpTo(Screen.Home.route) { inclusive = true }
                            launchSingleTop = true
                        }
                    },
                    onOpenChooseQuality = { fetchId ->
                        launchedFromShare = false
                        navController.navigate(Screen.FetchResults.createRoute(fetchId))
                    },
                    snackbarHostState = snackbarHostState,
                )
            }

            composable(Screen.Settings.route) {
                SettingsScreen(
                    onOpenUpdates = { navController.navigate(Screen.Updates.route) },
                    onOpenSponsorBlock = { navController.navigate(Screen.SponsorBlock.route) },
                    onOpenContactUs = { navController.navigate(Screen.ContactUs.route) },
                    onOpenUrl = { url -> navController.navigate(Screen.Browser.createRoute(url)) },
                    snackbarHostState = snackbarHostState,
                )
            }

            composable(Screen.ContactUs.route) {
                com.videodownloader.app.ui.settings.ContactUsScreen(
                    onBack = { navController.popBackStack() },
                )
            }

            composable(Screen.SponsorBlock.route) {
                SponsorBlockScreen(
                    onOpenMoreOptions = { navController.navigate(Screen.SponsorBlockMoreOptions.route) },
                    onBack = { navController.popBackStack() },
                )
            }

            composable(Screen.SponsorBlockMoreOptions.route) {
                SponsorBlockMoreOptionsScreen(
                    onBack = { navController.popBackStack() },
                )
            }

            composable(
                route = Screen.PlaylistFetchResults.route,
                arguments = listOf(navArgument("sessionId") { type = NavType.StringType }),
            ) { backStack ->
                val sessionId = backStack.arguments?.getString("sessionId").orEmpty()
                PlaylistFetchResultsScreen(
                    sessionId = sessionId,
                    onOpenVideoWise = {
                        navController.navigate(Screen.VideoWiseQuality.createRoute(sessionId))
                    },
                    onDownloadQueued = { queuedCount ->
                        launchedFromShare = false
                        app.emitSnackbar("$queuedCount videos added to downloads")
                        navController.navigate(Screen.DownloadManager.route) {
                            popUpTo(Screen.Home.route) { saveState = true }
                            launchSingleTop = true
                        }
                    },
                    onBack = {
                        launchedFromShare = false
                        if (!navController.popBackStack()) {
                            navController.navigate(Screen.Home.route) {
                                popUpTo(0) { inclusive = true }
                            }
                        }
                    },
                    snackbarHostState = snackbarHostState,
                )
            }

            composable(
                route = Screen.VideoWiseQuality.route,
                arguments = listOf(navArgument("sessionId") { type = NavType.StringType }),
            ) { backStack ->
                val sessionId = backStack.arguments?.getString("sessionId").orEmpty()
                VideoWiseQualityScreen(
                    sessionId = sessionId,
                    onOpenSingleFetchResults = { handoff ->
                        val fetchId = UUID.randomUUID().toString()
                        app.fetchResultCache[fetchId] = handoff
                        navController.navigate(Screen.FetchResults.createRoute(fetchId))
                    },
                    onStartDownload = { queuedCount ->
                        launchedFromShare = false
                        app.emitSnackbar("$queuedCount videos added to downloads")
                        navController.navigate(Screen.DownloadManager.route) {
                            popUpTo(Screen.Home.route) { saveState = true }
                            launchSingleTop = true
                        }
                    },
                    onBack = { navController.popBackStack() },
                )
            }

            composable(Screen.Updates.route) {
                UpdatesScreen(
                    onBack = { navController.popBackStack() },
                    onOpenGitHub = { url -> navController.navigate(Screen.Browser.createRoute(url)) },
                    snackbarHostState = snackbarHostState,
                )
            }

            composable(
                route = Screen.Browser.route,
                arguments = listOf(
                    navArgument("url") {
                        type = NavType.StringType
                        defaultValue = ""
                    }
                ),
            ) { backStack ->
                val rawUrl = backStack.arguments?.getString("url").orEmpty()
                val decodedUrl = remember(rawUrl) {
                    runCatching { URLDecoder.decode(rawUrl, "UTF-8") }.getOrDefault(rawUrl)
                        .takeIf { it.isNotBlank() }
                }
                BrowserScreen(
                    initialUrl = decodedUrl,
                    onClose = {
                        if (launchedFromShareErrorBrowser) {
                            launchedFromShareErrorBrowser = false
                            onFinishActivity()
                        } else {
                            navController.popBackStack()
                        }
                    },
                    onNavigateToDownloads = {
                        navController.navigate(Screen.DownloadManager.route) {
                            popUpTo(Screen.Home.route) { saveState = true }
                            launchSingleTop = true
                        }
                    },
                    onNavigateToUpdates = {
                        navController.navigate(Screen.Updates.route)
                    },
                    onNavigateToFetchResults = { handoff ->
                        launchedFromShare = false
                        val fetchId = UUID.randomUUID().toString()
                        app.fetchResultCache[fetchId] = handoff
                        navController.navigate(Screen.FetchResults.createRoute(fetchId))
                    },
                    onNavigateToPlaylistFetchResults = { sessionId ->
                        launchedFromShare = false
                        navController.navigate(Screen.PlaylistFetchResults.createRoute(sessionId))
                    },
                )
            }
        }
    }
}
