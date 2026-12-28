package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.HighQuality
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.R
import com.example.data.EngineSettings
import com.example.data.InspectedLink
import com.example.data.MediaKind
import com.example.data.MediaVariant
import com.example.data.NetworkStatus
import com.example.data.OutputFormat
import com.example.data.SourceKind
import com.example.ui.LinkInspectUiState
import com.example.ui.components.MetaChip
import com.example.ui.theme.LocalBoltColors
import com.example.ui.theme.MonoMetricMedium
import com.example.ui.theme.MonoMetricSmall
import com.example.util.Formatters
import kotlin.math.roundToInt

private enum class ModeTab(val label: String) {
    VIDEO("Video"),
    AUDIO("Audio"),
    FILE("File"),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmartLinkSheet(
    linkInput: String,
    inspectState: LinkInspectUiState,
    settings: EngineSettings,
    networkStatus: NetworkStatus,
    onInputChange: (String) -> Unit,
    onInspect: (String) -> Unit,
    onDismiss: () -> Unit,
    onOpenInSniffer: (String) -> Unit,
    onStartDownload: (
        info: InspectedLink,
        variant: MediaVariant?,
        format: OutputFormat,
        customName: String,
        chunkCount: Int,
        dualNetwork: Boolean,
    ) -> Unit,
    onQuickDownload: (String) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val bolt = LocalBoltColors.current
    val clipboard = LocalClipboardManager.current

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column {
                    Text(
                        text = "Add Link",
                        style = MaterialTheme.typography.headlineSmall,
                    )
                    Text(
                        text = "Direct URL, HLS, social media, or magnet/torrent",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(
                    onClick = {
                        clipboard.getText()?.text?.let { txt ->
                            val found = Formatters.extractFirstUrl(txt) ?: txt.trim()
                            onInputChange(found)
                            onInspect(found)
                        }
                    },
                    modifier = Modifier.testTag("paste_clipboard_button"),
                ) {
                    Icon(Icons.Rounded.ContentPaste, contentDescription = stringResource(R.string.paste_link), tint = bolt.wifi)
                }
            }

            OutlinedTextField(
                value = linkInput,
                onValueChange = onInputChange,
                placeholder = { Text("https://... or magnet:?xt=urn:btih:...") },
                leadingIcon = { Icon(Icons.Rounded.Link, contentDescription = null, tint = bolt.wifi) },
                trailingIcon = {
                    if (linkInput.isNotEmpty()) {
                        IconButton(onClick = { onInputChange("") }) {
                            Icon(Icons.Rounded.Clear, contentDescription = stringResource(R.string.cd_clear))
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("url_input_field"),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = { onInspect(linkInput) },
                    enabled = linkInput.isNotBlank() && inspectState !is LinkInspectUiState.Loading,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("inspect_link_button"),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Inspect Link")
                }

                OutlinedButton(
                    onClick = {
                        val url = Formatters.extractFirstUrl(linkInput) ?: "https://www.google.com"
                        onOpenInSniffer(url)
                    },
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("open_in_sniffer_button"),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Icon(Icons.Rounded.Language, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Sniff")
                }
            }

            when (inspectState) {
                is LinkInspectUiState.Idle -> {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, bolt.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text("Supported Sources", style = MaterialTheme.typography.titleSmall)
                            Text(
                                text = "Direct files (MP4, MKV, WebM, MP3, M4A, ZIP, PDF), BitTorrent (magnet:? & .torrent via aria2c), adaptive HLS (.m3u8), and social media links via yt-dlp + built-in Sniffer.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (linkInput.isNotBlank() && Formatters.extractFirstUrl(linkInput) != null) {
                                Spacer(Modifier.height(4.dp))
                                OutlinedButton(
                                    onClick = { onQuickDownload(linkInput) },
                                    modifier = Modifier.fillMaxWidth().height(48.dp),
                                    shape = RoundedCornerShape(12.dp),
                                ) {
                                    Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Quick Download (${settings.defaultChunkCount} chunks)")
                                }
                            }
                        }
                    }
                }

                is LinkInspectUiState.Loading -> {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(18.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.5.dp)
                            Spacer(Modifier.width(12.dp))
                            Column {
                                Text("Probing link & streams...", style = MaterialTheme.typography.titleSmall)
                                Text(
                                    text = "Checking byte ranges, resolutions & formats",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                is LinkInspectUiState.Error -> {
                    val isSocial = Formatters.isSocialHost(inspectState.url) && !Formatters.isMediaStreamUrl(inspectState.url)
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = bolt.errorSoft,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = inspectState.message,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (!Formatters.isMagnetUrl(inspectState.url)) {
                                    Button(
                                        onClick = { onOpenInSniffer(inspectState.url) },
                                        modifier = Modifier.weight(1f).height(48.dp),
                                    ) {
                                        Icon(Icons.Rounded.Language, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Open in Sniffer")
                                    }
                                }
                                if (!isSocial) {
                                    OutlinedButton(
                                        onClick = { onQuickDownload(inspectState.url) },
                                        modifier = Modifier.height(48.dp),
                                    ) {
                                        Text(if (Formatters.isTorrentUrl(inspectState.url)) "Start Torrent" else "Force")
                                    }
                                }
                            }
                        }
                    }
                }

                is LinkInspectUiState.Ready -> {
                    InspectedConfigurationSection(
                        info = inspectState.info,
                        settings = settings,
                        networkStatus = networkStatus,
                        onOpenInSniffer = { onOpenInSniffer(inspectState.info.originalUrl) },
                        onStart = onStartDownload,
                    )
                }
            }
        }
    }
}

@Composable
private fun InspectedConfigurationSection(
    info: InspectedLink,
    settings: EngineSettings,
    networkStatus: NetworkStatus,
    onOpenInSniffer: () -> Unit,
    onStart: (InspectedLink, MediaVariant?, OutputFormat, String, Int, Boolean) -> Unit,
) {
    val bolt = LocalBoltColors.current
    var mode by remember(info) {
        mutableStateOf(
            when (info.mediaKind) {
                MediaKind.VIDEO -> ModeTab.VIDEO
                MediaKind.AUDIO -> ModeTab.AUDIO
                else -> ModeTab.FILE
            }
        )
    }
    var selectedVariant by remember(info) { mutableStateOf(info.variants.firstOrNull()) }
    var selectedFormat by remember(info, mode) {
        mutableStateOf(
            when (mode) {
                ModeTab.VIDEO -> if (info.sourceKind == SourceKind.HLS_STREAM) OutputFormat.MP4 else OutputFormat.ORIGINAL
                ModeTab.AUDIO -> if (info.mediaKind == MediaKind.VIDEO) OutputFormat.M4A else OutputFormat.ORIGINAL
                ModeTab.FILE -> OutputFormat.ORIGINAL
            }
        )
    }
    var customName by remember(info) { mutableStateOf(info.fileName) }
    var chunkSlider by remember(info.originalUrl) { mutableFloatStateOf(settings.defaultChunkCount.toFloat()) }
    var dualBoost by remember(info.originalUrl) { mutableStateOf(settings.dualNetworkEnabled) }

    LaunchedEffect(mode) {
        selectedVariant = when (mode) {
            ModeTab.AUDIO -> info.variants.firstOrNull { it.isAudioOnly } ?: info.variants.firstOrNull()
            else -> info.variants.firstOrNull { !it.isAudioOnly } ?: info.variants.firstOrNull()
        }
    }

    // Inspected Summary Card
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, bolt.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!info.thumbnailUrl.isNullOrBlank()) {
                AsyncImage(
                    model = info.thumbnailUrl,
                    contentDescription = info.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp)
                        .clip(RoundedCornerShape(12.dp)),
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MetaChip(info.hostLabel.ifBlank { "Link" }, accent = bolt.wifi, container = bolt.wifiContainer)
                MetaChip(
                    when (info.sourceKind) {
                        SourceKind.TORRENT -> "BITTORRENT / ARIA2C"
                        SourceKind.YTDLP -> "YT-DLP + FFMPEG"
                        SourceKind.HLS_STREAM -> "HLS STREAM"
                        SourceKind.SOCIAL_PAGE -> "PAGE"
                        SourceKind.DIRECT -> if (info.supportsRanges) "RESUMABLE" else "SINGLE STREAM"
                    },
                    accent = when {
                        info.sourceKind == SourceKind.TORRENT -> bolt.cellular
                        info.supportsRanges || info.sourceKind == SourceKind.YTDLP -> bolt.success
                        else -> bolt.cellular
                    },
                    container = when {
                        info.sourceKind == SourceKind.TORRENT -> bolt.cellularContainer
                        info.supportsRanges || info.sourceKind == SourceKind.YTDLP -> bolt.successContainer
                        else -> bolt.cellularContainer
                    },
                )
                if (info.totalBytes > 0L) {
                    MetaChip(Formatters.formatBytes(info.totalBytes))
                }
            }
            Text(
                text = info.title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!info.notice.isNullOrBlank()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .padding(10.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Icon(
                        Icons.Rounded.Info,
                        contentDescription = null,
                        tint = bolt.cellular,
                        modifier = Modifier.size(16.dp).padding(top = 2.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = info.notice,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    // If social page had no direct stream extracted, promote the built-in Sniffer Browser
    if (info.sourceKind == SourceKind.SOCIAL_PAGE && info.variants.isEmpty()) {
        Button(
            onClick = onOpenInSniffer,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .testTag("launch_sniffer_cta"),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = bolt.cellular),
        ) {
            Icon(Icons.Rounded.Language, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("Open in Sniffer to Capture Stream")
        }
        return
    }

    val isTorrent = info.sourceKind == SourceKind.TORRENT
    if (!isTorrent) {
        // Mode Selection: Video / Audio / File
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ModeTab.entries.forEach { tab ->
                FilterChip(
                    selected = mode == tab,
                    onClick = { mode = tab },
                    label = { Text(tab.label) },
                    leadingIcon = {
                        Icon(
                            when (tab) {
                                ModeTab.VIDEO -> Icons.Rounded.Movie
                                ModeTab.AUDIO -> Icons.Rounded.AudioFile
                                ModeTab.FILE -> Icons.Rounded.Download
                            },
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = bolt.wifiContainer,
                        selectedLabelColor = bolt.wifi,
                        selectedLeadingIconColor = bolt.wifi,
                    ),
                    modifier = Modifier.weight(1f).height(48.dp),
                )
            }
        }

        // Resolution / Variant Picker
        if (info.variants.isNotEmpty() && mode != ModeTab.FILE) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.HighQuality, contentDescription = null, tint = bolt.wifi, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Resolution / Quality", style = MaterialTheme.typography.titleSmall)
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    info.variants.forEach { variant ->
                        val active = selectedVariant?.id == variant.id
                        FilterChip(
                            selected = active,
                            onClick = { selectedVariant = variant },
                            label = {
                                Column(modifier = Modifier.padding(vertical = 2.dp)) {
                                    Text(variant.label, style = MaterialTheme.typography.labelLarge)
                                    val sub = when {
                                        variant.bandwidthBps > 0L -> Formatters.formatBitrate(variant.bandwidthBps)
                                        variant.estimatedSizeBytes > 0L -> Formatters.formatBytes(variant.estimatedSizeBytes)
                                        variant.isAudioOnly -> "Audio stream"
                                        else -> "Direct"
                                    }
                                    Text(sub, style = MonoMetricSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = bolt.wifiContainer,
                                selectedLabelColor = bolt.wifi,
                            ),
                        )
                    }
                }
            }
        }

        // Format Picker
        val formatOptions = when (mode) {
            ModeTab.VIDEO -> listOf(OutputFormat.ORIGINAL, OutputFormat.MP4, OutputFormat.MKV, OutputFormat.WEBM)
            ModeTab.AUDIO -> listOf(OutputFormat.M4A, OutputFormat.AAC, OutputFormat.WAV, OutputFormat.MP3, OutputFormat.FLAC, OutputFormat.OGG)
            ModeTab.FILE -> listOf(OutputFormat.ORIGINAL)
        }
        if (formatOptions.size > 1) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Output Format", style = MaterialTheme.typography.titleSmall)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    formatOptions.forEach { fmt ->
                        val isExtracted = info.sourceKind != SourceKind.YTDLP &&
                            fmt in setOf(OutputFormat.M4A, OutputFormat.AAC, OutputFormat.WAV) &&
                            info.mediaKind == MediaKind.VIDEO
                        val isFfmpeg = (info.sourceKind == SourceKind.YTDLP && mode == ModeTab.AUDIO) ||
                            (fmt in setOf(OutputFormat.MP3, OutputFormat.FLAC, OutputFormat.OGG) && mode == ModeTab.AUDIO)
                        FilterChip(
                            selected = selectedFormat == fmt,
                            onClick = { selectedFormat = fmt },
                            label = {
                                Column(modifier = Modifier.padding(vertical = 2.dp)) {
                                    Text(fmt.label, style = MaterialTheme.typography.labelLarge)
                                    if (isFfmpeg) {
                                        Text("FFmpeg", style = MonoMetricSmall, color = bolt.success)
                                    } else if (isExtracted) {
                                        Text("Extract", style = MonoMetricSmall, color = bolt.cellular)
                                    }
                                }
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = if (mode == ModeTab.AUDIO) bolt.cellularContainer else bolt.wifiContainer,
                                selectedLabelColor = if (mode == ModeTab.AUDIO) bolt.cellular else bolt.wifi,
                            ),
                        )
                    }
                }
            }
        }
    }

    // Filename field
    OutlinedTextField(
        value = customName,
        onValueChange = { customName = it },
        label = { Text("Save as filename") },
        singleLine = true,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    )

    // Parallel Chunks & Dual Boost
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, bolt.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Parallel Chunks", style = MaterialTheme.typography.titleSmall)
                Text(
                    text = "${chunkSlider.roundToInt()} connections",
                    style = MonoMetricMedium,
                    color = bolt.wifi,
                )
            }
            Slider(
                value = chunkSlider,
                onValueChange = { chunkSlider = it },
                valueRange = 1f..32f,
                steps = 30,
                colors = SliderDefaults.colors(
                    thumbColor = bolt.wifi,
                    activeTrackColor = bolt.wifi,
                ),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Bolt, contentDescription = null, tint = bolt.cellular, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Column {
                        Text("Wi-Fi + Mobile Data", style = MaterialTheme.typography.titleSmall)
                        Text(
                            text = if (networkStatus.dualReady) "Both links live and bonded"
                            else "Will bond automatically when both are active",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Switch(
                    checked = dualBoost,
                    onCheckedChange = { dualBoost = it },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                        checkedTrackColor = bolt.wifi,
                    ),
                )
            }
        }
    }

    Button(
        onClick = {
            onStart(
                info,
                selectedVariant,
                selectedFormat,
                customName,
                chunkSlider.roundToInt(),
                dualBoost,
            )
        },
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp)
            .testTag("start_download_button"),
        shape = RoundedCornerShape(16.dp),
    ) {
        Icon(Icons.Rounded.CheckCircle, contentDescription = null, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            text = if (isTorrent) "Start Torrent Download"
            else "Start Download • ${chunkSlider.roundToInt()} Chunks",
            style = MaterialTheme.typography.labelLarge,
        )
    }
}
