package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CellTower
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.R
import com.example.data.EngineSettings
import com.example.data.NetworkStatus
import com.example.ui.components.MetaChip
import com.example.ui.theme.LocalBoltColors
import com.example.ui.theme.MonoMetricMedium
import com.example.ui.theme.MonoMetricSmall
import com.example.ui.theme.ThemeMode
import com.example.util.Formatters
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    settings: EngineSettings,
    networkStatus: NetworkStatus,
    ytdlpVersion: String,
    isUpdatingYtdlp: Boolean,
    onUpdateYtdlp: () -> Unit,
    onSetDualNetwork: (Boolean) -> Unit,
    onSetWifiOnly: (Boolean) -> Unit,
    onSetDefaultChunks: (Int) -> Unit,
    onSetMaxConcurrent: (Int) -> Unit,
    onSetClipboardMonitor: (Boolean) -> Unit,
    onSetCellularWarnMb: (Int) -> Unit,
    onSetThemeMode: (ThemeMode) -> Unit,
    totalWifiBytes: Long = 0L,
    totalCellularBytes: Long = 0L,
    modifier: Modifier = Modifier,
) {
    val bolt = LocalBoltColors.current
    val previewPainter = if (LocalInspectionMode.current) {
        painterResource(R.drawable.img_dual_network_art)
    } else null

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 104.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(22.dp)),
            ) {
                AsyncImage(
                    model = R.drawable.img_dual_network_art,
                    contentDescription = "Dual-network Wi-Fi and cellular bonding visual",
                    placeholder = previewPainter,
                    error = previewPainter,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, Color(0xCC090C11)),
                            ),
                        ),
                )
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(16.dp),
                ) {
                    MetaChip(
                        if (networkStatus.dualReady) "DUAL INTERFACES ONLINE" else "ADAPTIVE BONDING",
                        accent = bolt.wifi,
                        container = Color(0xAA0C2D38),
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Dual-Network Engine",
                        style = MaterialTheme.typography.headlineMedium,
                        color = Color.White,
                    )
                    Text(
                        text = "Bond Wi-Fi + Mobile Data sockets for parallel chunk pulls",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFCBD5E1),
                    )
                }
            }
        }

        // Interface Diagnostics
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, if (networkStatus.wifiConnected) bolt.wifi.copy(alpha = 0.4f) else bolt.border),
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Icon(Icons.Rounded.Wifi, contentDescription = "Wi-Fi", tint = if (networkStatus.wifiConnected) bolt.wifi else MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(6.dp))
                        Text(networkStatus.wifiName, style = MaterialTheme.typography.titleSmall)
                        Text(
                            if (networkStatus.wifiConnected) "Bound socket ready" else "Disconnected",
                            style = MonoMetricSmall,
                            color = if (networkStatus.wifiConnected) bolt.success else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Surface(
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, if (networkStatus.cellularConnected) bolt.cellular.copy(alpha = 0.4f) else bolt.border),
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Icon(Icons.Rounded.CellTower, contentDescription = "Cellular", tint = if (networkStatus.cellularConnected) bolt.cellular else MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(6.dp))
                        Text(networkStatus.cellularLabel, style = MaterialTheme.typography.titleSmall)
                        Text(
                            if (networkStatus.cellularConnected) "Bound socket ready" else "Unavailable",
                            style = MonoMetricSmall,
                            color = if (networkStatus.cellularConnected) bolt.cellular else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        // Real Measured Network Usage Statistics
        item {
            val totalUsed = totalWifiBytes + totalCellularBytes
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, bolt.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Measured Data Usage", style = MaterialTheme.typography.titleSmall)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column {
                            Text("Wi-Fi", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(Formatters.formatBytes(totalWifiBytes), style = MonoMetricMedium, color = bolt.wifi)
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("Mobile Data", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(Formatters.formatBytes(totalCellularBytes), style = MonoMetricMedium, color = bolt.cellular)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text("Total", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(Formatters.formatBytes(totalUsed), style = MonoMetricMedium, color = bolt.success)
                        }
                    }
                }
            }
        }

        // Dual Network Bonding Controls
        item {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, bolt.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    SettingSwitchRow(
                        title = "Wi-Fi + Mobile Data Bonding",
                        subtitle = "Splits parallel chunks across both active radios simultaneously using separate sockets.",
                        checked = settings.dualNetworkEnabled,
                        onCheckedChange = onSetDualNetwork,
                        testTag = "settings_dual_toggle",
                    )
                    SettingSwitchRow(
                        title = "Wi-Fi Only Guard",
                        subtitle = "Pause downloads automatically when Wi-Fi disconnects to save cellular data.",
                        checked = settings.wifiOnlyMode,
                        onCheckedChange = onSetWifiOnly,
                        testTag = "settings_wifi_only_toggle",
                    )
                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("Cellular Warning Threshold", style = MaterialTheme.typography.titleSmall)
                            Text("${settings.cellularWarnMb} MB", style = MonoMetricMedium, color = bolt.cellular)
                        }
                        Slider(
                            value = settings.cellularWarnMb.toFloat(),
                            onValueChange = { onSetCellularWarnMb((it / 50f).roundToInt() * 50) },
                            valueRange = 100f..5000f,
                            colors = SliderDefaults.colors(thumbColor = bolt.cellular, activeTrackColor = bolt.cellular),
                        )
                    }
                }
            }
        }

        // Parallel Chunking Controls
        item {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, bolt.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Bolt, contentDescription = null, tint = bolt.wifi, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Chunk Accelerator", style = MaterialTheme.typography.titleMedium)
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Default Parallel Chunks", style = MaterialTheme.typography.titleSmall)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            listOf(1, 2, 4, 8, 16, 32).forEach { count ->
                                FilterChip(
                                    selected = settings.defaultChunkCount == count,
                                    onClick = { onSetDefaultChunks(count) },
                                    label = { Text("$count") },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = bolt.wifiContainer,
                                        selectedLabelColor = bolt.wifi,
                                    ),
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }

                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("Max Simultaneous Tasks", style = MaterialTheme.typography.titleSmall)
                            Text("${settings.maxConcurrentDownloads}", style = MonoMetricMedium, color = bolt.wifi)
                        }
                        Slider(
                            value = settings.maxConcurrentDownloads.toFloat(),
                            onValueChange = { onSetMaxConcurrent(it.roundToInt()) },
                            valueRange = 1f..5f,
                            steps = 3,
                            colors = SliderDefaults.colors(thumbColor = bolt.wifi, activeTrackColor = bolt.wifi),
                        )
                    }

                    SettingSwitchRow(
                        title = "Clipboard Link Monitor",
                        subtitle = "Show a quick-fetch banner when you copy a URL from another app.",
                        checked = settings.clipboardMonitor,
                        onCheckedChange = onSetClipboardMonitor,
                        testTag = "settings_clipboard_toggle",
                    )
                }
            }
        }

        // Social Media Extractor Engine (yt-dlp + FFmpeg)
        item {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, bolt.success.copy(alpha = 0.35f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Social Extractor (yt-dlp)", style = MaterialTheme.typography.titleMedium)
                            Text(
                                text = "Powers YouTube, Instagram, Facebook, TikTok, X & 1,000+ sites with FFmpeg merging and format conversion.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        MetaChip(ytdlpVersion, accent = bolt.success, container = bolt.successContainer)
                    }
                    Button(
                        onClick = onUpdateYtdlp,
                        enabled = !isUpdatingYtdlp,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().height(48.dp).testTag("update_ytdlp_button"),
                    ) {
                        if (isUpdatingYtdlp) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                            Spacer(Modifier.width(8.dp))
                            Text("Updating yt-dlp...")
                        } else {
                            Icon(Icons.Rounded.SystemUpdateAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Update yt-dlp Engine")
                        }
                    }
                }
            }
        }

        // Theme Mode
        item {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, bolt.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Appearance", style = MaterialTheme.typography.titleMedium)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ThemeMode.entries.forEach { mode ->
                            FilterChip(
                                selected = settings.themeMode == mode,
                                onClick = { onSetThemeMode(mode) },
                                label = { Text(mode.name.lowercase().replaceFirstChar { it.uppercase() }) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = bolt.wifiContainer,
                                    selectedLabelColor = bolt.wifi,
                                ),
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }

        // Honest capabilities & storage note
        item {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Engine Notes", style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = "• Social platforms (YouTube, Instagram, Facebook, TikTok, X, Reddit, etc.) are extracted via bundled yt-dlp + FFmpeg (plus direct YouTube InnerTube & Instagram fallback for public posts/reels/images/carousels).\n• Public Google Drive & Dropbox share links normalize automatically to direct downloads.\n• On-device bonding uses real bound Wi-Fi & Cellular sockets (Byte-Range segmentation, HLS striping, and BEP-3 Cellular torrent peer bridging) with zero root/VPN. Packet-level single-TCP bonding requires an external MPTCP/MPQUIC/VPN bonding server.\n• Tap 'Update yt-dlp Engine' whenever a platform updates its player.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String,
) {
    val bolt = LocalBoltColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag),
            colors = SwitchDefaults.colors(
                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                checkedTrackColor = bolt.wifi,
            ),
        )
    }
}
