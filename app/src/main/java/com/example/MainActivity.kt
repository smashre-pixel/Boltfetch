package com.example

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.rounded.AddLink
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.AppTab
import com.example.ui.MainViewModel
import com.example.ui.components.MetaChip
import com.example.ui.screens.BrowserSnifferScreen
import com.example.ui.screens.DownloadInspectorScreen
import com.example.ui.screens.FilesScreen
import com.example.ui.screens.QueueScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.SmartLinkSheet
import com.example.ui.theme.BoltFetchTheme
import com.example.ui.theme.LocalBoltColors
import com.example.util.Formatters

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleShareIntent(intent)

        setContent {
            val settings by viewModel.settings.collectAsStateWithLifecycle()
            BoltFetchTheme(themeMode = settings.themeMode) {
                BoltFetchRootScreen(viewModel = viewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        (application as? BoltFetchApp)?.networkManager?.rebindNetworks()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            checkClipboard()
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW && intent.data?.scheme.equals("magnet", ignoreCase = true)) {
            val magnetUri = intent.data?.toString()
            if (!magnetUri.isNullOrBlank()) {
                viewModel.openAddLinkSheet(prefillUrl = magnetUri, autoInspect = true)
            }
            return
        }
        if (intent?.action == Intent.ACTION_SEND && intent.type?.startsWith("text/") == true) {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            val url = Formatters.extractFirstUrl(sharedText)
            if (!url.isNullOrBlank()) {
                viewModel.openAddLinkSheet(prefillUrl = url, autoInspect = true)
            }
        }
    }

    private fun checkClipboard() {
        runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clip = cm?.primaryClip
            if (clip != null && clip.itemCount > 0) {
                val text = clip.getItemAt(0).coerceToText(this)?.toString()
                viewModel.onClipboardDetected(text)
            }
        }
    }
}

private data class NavItemSpec(
    val tab: AppTab,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val tag: String,
)

private val NAV_ITEMS = listOf(
    NavItemSpec(AppTab.QUEUE, R.string.tab_queue, Icons.Rounded.Download, Icons.Outlined.Download, "nav_queue"),
    NavItemSpec(AppTab.BROWSER, R.string.tab_browser, Icons.Rounded.Language, Icons.Outlined.Language, "nav_browser"),
    NavItemSpec(AppTab.FILES, R.string.tab_files, Icons.Rounded.Folder, Icons.Outlined.Folder, "nav_files"),
    NavItemSpec(AppTab.SETTINGS, R.string.tab_settings, Icons.Rounded.Tune, Icons.Outlined.Tune, "nav_settings"),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BoltFetchRootScreen(viewModel: MainViewModel) {
    val context = LocalContext.current
    val bolt = LocalBoltColors.current

    val downloads by viewModel.downloads.collectAsStateWithLifecycle()
    val chunksByDownload by viewModel.chunksByDownload.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val networkStatus by viewModel.networkStatus.collectAsStateWithLifecycle()
    val speedHistories by viewModel.speedHistories.collectAsStateWithLifecycle()
    val torrentLiveStats by viewModel.torrentLiveStats.collectAsStateWithLifecycle()
    val selectedTab by viewModel.selectedTab.collectAsStateWithLifecycle()
    val queueFilter by viewModel.queueFilter.collectAsStateWithLifecycle()
    val inspectedId by viewModel.inspectedDownloadId.collectAsStateWithLifecycle()
    val showLinkSheet by viewModel.showLinkSheet.collectAsStateWithLifecycle()
    val linkInput by viewModel.linkInput.collectAsStateWithLifecycle()
    val inspectState by viewModel.inspectState.collectAsStateWithLifecycle()
    val clipboardCandidate by viewModel.clipboardCandidate.collectAsStateWithLifecycle()
    val browserTargetUrl by viewModel.browserTargetUrl.collectAsStateWithLifecycle()
    val sniffedMedia by viewModel.sniffedMedia.collectAsStateWithLifecycle()
    val extractingId by viewModel.extractingId.collectAsStateWithLifecycle()
    val ytdlpVersion by viewModel.ytdlpVersion.collectAsStateWithLifecycle()
    val isUpdatingYtdlp by viewModel.isUpdatingYtdlp.collectAsStateWithLifecycle()

    val snackbarHostState = remember { SnackbarHostState() }

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* Gracefully continue regardless of grant */ }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    LaunchedEffect(Unit) {
        viewModel.messages.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    val activeCount = downloads.count { it.isActive }
    val inspectedEntity = inspectedId?.let { id -> downloads.firstOrNull { it.id == id } }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            contentWindowInsets = WindowInsets.safeDrawing,
            containerColor = MaterialTheme.colorScheme.background,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                if (inspectedEntity == null) {
                    TopAppBar(
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.background,
                            titleContentColor = MaterialTheme.colorScheme.onBackground,
                        ),
                        title = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(30.dp)
                                        .clip(RoundedCornerShape(9.dp))
                                        .background(
                                            Brush.linearGradient(
                                                listOf(bolt.wifi, bolt.cellular),
                                            ),
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Bolt,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.background,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    text = stringResource(R.string.app_name),
                                    style = MaterialTheme.typography.headlineSmall,
                                )
                            }
                        },
                        actions = {
                            if (activeCount > 0) {
                                MetaChip(
                                    text = "$activeCount ACTIVE",
                                    accent = bolt.wifi,
                                    container = bolt.wifiContainer,
                                    modifier = Modifier.padding(end = 12.dp),
                                )
                            } else if (networkStatus.dualReady && settings.dualNetworkEnabled) {
                                MetaChip(
                                    text = "DUAL READY",
                                    accent = bolt.success,
                                    container = bolt.successContainer,
                                    modifier = Modifier.padding(end = 12.dp),
                                )
                            }
                        },
                    )
                }
            },
            floatingActionButton = {
                if (inspectedEntity == null && (selectedTab == AppTab.QUEUE || selectedTab == AppTab.FILES)) {
                    ExtendedFloatingActionButton(
                        onClick = { viewModel.openAddLinkSheet() },
                        icon = { Icon(Icons.Rounded.AddLink, contentDescription = null) },
                        text = { Text(stringResource(R.string.add_link), style = MaterialTheme.typography.labelLarge) },
                        containerColor = bolt.wifi,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.testTag("add_link_fab"),
                    )
                }
            },
            bottomBar = {
                if (!useRail && inspectedEntity == null) {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface,
                    ) {
                        NAV_ITEMS.forEach { item ->
                            val selected = selectedTab == item.tab
                            NavigationBarItem(
                                selected = selected,
                                onClick = { viewModel.selectTab(item.tab) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                        contentDescription = stringResource(item.labelRes),
                                    )
                                },
                                label = { Text(stringResource(item.labelRes)) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = bolt.wifi,
                                    selectedTextColor = bolt.wifi,
                                    indicatorColor = bolt.wifiContainer,
                                ),
                                modifier = Modifier.testTag(item.tag),
                            )
                        }
                    }
                }
            },
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                if (useRail && inspectedEntity == null) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.fillMaxHeight(),
                    ) {
                        NAV_ITEMS.forEach { item ->
                            val selected = selectedTab == item.tab
                            NavigationRailItem(
                                selected = selected,
                                onClick = { viewModel.selectTab(item.tab) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                        contentDescription = stringResource(item.labelRes),
                                    )
                                },
                                label = { Text(stringResource(item.labelRes)) },
                                modifier = Modifier.testTag(item.tag),
                            )
                        }
                    }
                }

                Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    if (inspectedEntity != null) {
                        DownloadInspectorScreen(
                            entity = inspectedEntity,
                            chunks = chunksByDownload[inspectedEntity.id].orEmpty(),
                            speedHistory = speedHistories[inspectedEntity.id].orEmpty(),
                            isExtracting = extractingId == inspectedEntity.id,
                            torrentLiveStats = torrentLiveStats[inspectedEntity.id],
                            onBack = viewModel::closeInspector,
                            onPause = { viewModel.pauseDownload(inspectedEntity.id) },
                            onResume = { viewModel.resumeDownload(inspectedEntity.id) },
                            onDelete = { deleteFile -> viewModel.deleteDownload(inspectedEntity.id, deleteFile) },
                            onOpenFile = { viewModel.openFile(inspectedEntity) },
                            onShareFile = { viewModel.shareFile(inspectedEntity) },
                            onExtractAudio = { ext -> viewModel.extractAudio(inspectedEntity, ext) },
                            onChangeChunkCount = { c -> viewModel.updateTaskChunkCount(inspectedEntity.id, c) },
                        )
                    } else {
                        Crossfade(targetState = selectedTab, label = "tab_crossfade") { tab ->
                            when (tab) {
                                AppTab.QUEUE -> QueueScreen(
                                    downloads = downloads,
                                    chunksByDownload = chunksByDownload,
                                    filter = queueFilter,
                                    networkStatus = networkStatus,
                                    settings = settings,
                                    clipboardCandidate = clipboardCandidate,
                                    onFilterChange = viewModel::setQueueFilter,
                                    onToggleDualBoost = viewModel::setDualNetworkEnabled,
                                    onOpenSettings = { viewModel.selectTab(AppTab.SETTINGS) },
                                    onAddLinkClick = { url -> viewModel.openAddLinkSheet(url, autoInspect = !url.isNullOrBlank()) },
                                    onDismissClipboard = viewModel::dismissClipboardCandidate,
                                    onOpenInspector = viewModel::openInspector,
                                    onPause = viewModel::pauseDownload,
                                    onResume = viewModel::resumeDownload,
                                    onDelete = { id -> viewModel.deleteDownload(id, deleteFile = false) },
                                    onOpenFile = viewModel::openFile,
                                    onPauseAll = viewModel::pauseAll,
                                    onResumeAll = viewModel::resumeAll,
                                )
                                AppTab.BROWSER -> BrowserSnifferScreen(
                                    pendingTargetUrl = browserTargetUrl,
                                    sniffedMedia = sniffedMedia,
                                    onConsumeTargetUrl = viewModel::consumeBrowserTargetUrl,
                                    onMediaDetected = viewModel::registerSniffedMedia,
                                    onClearSniffed = viewModel::clearSniffedMedia,
                                    onInspectMedia = { url -> viewModel.openAddLinkSheet(url, autoInspect = true) },
                                )
                                AppTab.FILES -> FilesScreen(
                                    downloads = downloads,
                                    extractingId = extractingId,
                                    onOpenFile = viewModel::openFile,
                                    onShareFile = viewModel::shareFile,
                                    onExtractAudio = viewModel::extractAudio,
                                    onDeleteFile = { entity -> viewModel.deleteDownload(entity.id, deleteFile = true) },
                                )
                                AppTab.SETTINGS -> {
                                    val totalWifi = remember(downloads) { downloads.sumOf { it.wifiBytesDownloaded } }
                                    val totalCell = remember(downloads) { downloads.sumOf { it.cellularBytesDownloaded } }
                                    SettingsScreen(
                                        settings = settings,
                                        networkStatus = networkStatus,
                                        ytdlpVersion = ytdlpVersion,
                                        isUpdatingYtdlp = isUpdatingYtdlp,
                                        onUpdateYtdlp = viewModel::updateYtdlpEngine,
                                        onSetDualNetwork = viewModel::setDualNetworkEnabled,
                                        onSetWifiOnly = viewModel::setWifiOnlyMode,
                                        onSetDefaultChunks = viewModel::setDefaultChunkCount,
                                        onSetMaxConcurrent = viewModel::setMaxConcurrentDownloads,
                                        onSetClipboardMonitor = viewModel::setClipboardMonitor,
                                        onSetCellularWarnMb = viewModel::setCellularWarnMb,
                                        onSetThemeMode = viewModel::setThemeMode,
                                        totalWifiBytes = totalWifi,
                                        totalCellularBytes = totalCell,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showLinkSheet) {
        SmartLinkSheet(
            linkInput = linkInput,
            inspectState = inspectState,
            settings = settings,
            networkStatus = networkStatus,
            onInputChange = viewModel::updateLinkInput,
            onInspect = viewModel::inspectLink,
            onDismiss = viewModel::dismissAddLinkSheet,
            onOpenInSniffer = viewModel::openUrlInSniffer,
            onStartDownload = viewModel::startFromInspected,
            onQuickDownload = { url -> viewModel.startQuickDownload(url) },
        )
    }
}
