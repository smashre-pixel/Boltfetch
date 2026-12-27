package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddLink
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.R
import com.example.data.ChunkEntity
import com.example.data.DownloadEntity
import com.example.data.DownloadStatus
import com.example.data.EngineSettings
import com.example.data.NetworkStatus
import com.example.data.SourceKind
import com.example.ui.QueueFilter
import com.example.ui.components.ChunkAllocationBar
import com.example.ui.components.DualNetworkHeaderBar
import com.example.ui.components.MediaKindBadge
import com.example.ui.components.MetaChip
import com.example.ui.theme.LocalBoltColors
import com.example.ui.theme.MonoMetricSmall
import com.example.util.Formatters

@Composable
fun QueueScreen(
    downloads: List<DownloadEntity>,
    chunksByDownload: Map<Long, List<ChunkEntity>>,
    filter: QueueFilter,
    networkStatus: NetworkStatus,
    settings: EngineSettings,
    clipboardCandidate: String?,
    onFilterChange: (QueueFilter) -> Unit,
    onToggleDualBoost: (Boolean) -> Unit,
    onOpenSettings: () -> Unit,
    onAddLinkClick: (String?) -> Unit,
    onDismissClipboard: () -> Unit,
    onOpenInspector: (Long) -> Unit,
    onPause: (Long) -> Unit,
    onResume: (Long) -> Unit,
    onDelete: (Long) -> Unit,
    onOpenFile: (DownloadEntity) -> Unit,
    onPauseAll: () -> Unit,
    onResumeAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bolt = LocalBoltColors.current
    val filtered = remember(downloads, filter) {
        when (filter) {
            QueueFilter.ALL -> downloads
            QueueFilter.ACTIVE -> downloads.filter { it.isActive }
            QueueFilter.PAUSED -> downloads.filter { it.status == DownloadStatus.PAUSED || it.status == DownloadStatus.FAILED }
            QueueFilter.DONE -> downloads.filter { it.status == DownloadStatus.COMPLETED }
        }
    }
    val hasActive = downloads.any { it.isActive }
    val hasPaused = downloads.any { it.status == DownloadStatus.PAUSED || it.status == DownloadStatus.FAILED }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 104.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            DualNetworkHeaderBar(
                networkStatus = networkStatus,
                dualEnabled = settings.dualNetworkEnabled,
                wifiOnly = settings.wifiOnlyMode,
                onToggleDual = onToggleDualBoost,
                onTapSettings = onOpenSettings,
            )
        }

        item {
            AnimatedVisibility(visible = clipboardCandidate != null) {
                clipboardCandidate?.let { url ->
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = bolt.wifiContainer.copy(alpha = 0.6f),
                        border = BorderStroke(1.dp, bolt.wifi.copy(alpha = 0.4f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Rounded.ContentPaste, contentDescription = null, tint = bolt.wifi, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Link detected in clipboard", style = MaterialTheme.typography.labelLarge, color = bolt.wifi)
                                Text(
                                    text = url,
                                    style = MonoMetricSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            TextButton(
                                onClick = {
                                    onAddLinkClick(url)
                                    onDismissClipboard()
                                },
                                modifier = Modifier.testTag("clipboard_fetch_button"),
                            ) {
                                Text("Fetch", color = bolt.wifi)
                            }
                            IconButton(onClick = onDismissClipboard) {
                                Icon(Icons.Rounded.Close, contentDescription = "Dismiss", modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }

        item {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    QueueFilter.entries.forEach { f ->
                        val count = when (f) {
                            QueueFilter.ALL -> downloads.size
                            QueueFilter.ACTIVE -> downloads.count { it.isActive }
                            QueueFilter.PAUSED -> downloads.count { it.status == DownloadStatus.PAUSED || it.status == DownloadStatus.FAILED }
                            QueueFilter.DONE -> downloads.count { it.status == DownloadStatus.COMPLETED }
                        }
                        FilterChip(
                            selected = filter == f,
                            onClick = { onFilterChange(f) },
                            label = { Text("${f.label} ($count)") },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = bolt.wifiContainer,
                                selectedLabelColor = bolt.wifi,
                            ),
                        )
                    }
                }
                if (hasActive || hasPaused) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        if (hasActive) {
                            TextButton(onClick = onPauseAll) {
                                Text("Pause all")
                            }
                        } else if (hasPaused) {
                            TextButton(onClick = onResumeAll) {
                                Text("Resume all")
                            }
                        }
                    }
                }
            }
        }

        if (filtered.isEmpty()) {
            item {
                EmptyQueueState(onAddLink = { onAddLinkClick(null) })
            }
        } else {
            items(filtered, key = { it.id }) { item ->
                DownloadQueueCard(
                    entity = item,
                    chunks = chunksByDownload[item.id].orEmpty(),
                    onClick = { onOpenInspector(item.id) },
                    onPause = { onPause(item.id) },
                    onResume = { onResume(item.id) },
                    onDelete = { onDelete(item.id) },
                    onOpenFile = { onOpenFile(item) },
                )
            }
        }
    }
}

@Composable
private fun EmptyQueueState(onAddLink: () -> Unit) {
    val previewPainter = if (LocalInspectionMode.current) {
        painterResource(R.drawable.img_empty_queue)
    } else {
        null
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 24.dp, horizontal = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        AsyncImage(
            model = R.drawable.img_empty_queue,
            contentDescription = "Dual-network chunked downloads illustration",
            placeholder = previewPainter,
            error = previewPainter,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxWidth(0.88f)
                .aspectRatio(4f / 3f)
                .clip(RoundedCornerShape(22.dp)),
        )
        Spacer(Modifier.height(20.dp))
        Text(
            text = stringResource(R.string.empty_queue_title),
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.empty_queue_subtitle),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(20.dp))
        Button(
            onClick = onAddLink,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .height(50.dp)
                .testTag("empty_add_link_button"),
        ) {
            Icon(Icons.Rounded.AddLink, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text("Paste & Inspect Link")
        }
    }
}

@Composable
private fun DownloadQueueCard(
    entity: DownloadEntity,
    chunks: List<ChunkEntity>,
    onClick: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onDelete: () -> Unit,
    onOpenFile: () -> Unit,
) {
    val bolt = LocalBoltColors.current
    val pct = (entity.progress * 100).toInt().coerceIn(0, 100)
    val isDownloading = entity.status == DownloadStatus.DOWNLOADING ||
        entity.status == DownloadStatus.PROBING ||
        entity.status == DownloadStatus.ASSEMBLING ||
        entity.status == DownloadStatus.CONVERTING

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .testTag("download_card_${entity.id}"),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            1.dp,
            if (isDownloading) bolt.wifi.copy(alpha = 0.35f) else bolt.border,
        ),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MediaKindBadge(mediaKind = entity.mediaKind)
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = entity.fileName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(4.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        when (entity.sourceKind) {
                            SourceKind.TORRENT -> MetaChip("TORRENT", accent = bolt.cellular, container = bolt.cellularContainer)
                            SourceKind.YTDLP -> MetaChip("YT-DLP", accent = bolt.success, container = bolt.successContainer)
                            else -> MetaChip(entity.resolutionLabel, accent = bolt.wifi, container = bolt.wifiContainer)
                        }
                        if (entity.sourceKind == SourceKind.YTDLP && entity.resolutionLabel.isNotBlank()) {
                            MetaChip(entity.resolutionLabel, accent = bolt.wifi, container = bolt.wifiContainer)
                        }
                        MetaChip(
                            text = if (isDownloading && chunks.isNotEmpty()) {
                                "${chunks.count { it.status == DownloadStatus.COMPLETED }}/${chunks.size}C"
                            } else "${entity.chunkCount}C",
                        )
                        val hasWifiTraffic = entity.wifiBytesDownloaded > 0L || (isDownloading && entity.wifiSpeedBytesPerSec > 0L)
                        val hasCellTraffic = entity.cellularBytesDownloaded > 0L || (isDownloading && entity.cellularSpeedBytesPerSec > 0L)
                        if (hasWifiTraffic && hasCellTraffic) {
                            MetaChip("WIFI+CELL", accent = bolt.cellular, container = bolt.cellularContainer)
                        } else if (hasCellTraffic) {
                            MetaChip("CELL", accent = bolt.cellular, container = bolt.cellularContainer)
                        }
                    }
                }
                when (entity.status) {
                    DownloadStatus.DOWNLOADING, DownloadStatus.PROBING, DownloadStatus.QUEUED -> {
                        IconButton(onClick = onPause, modifier = Modifier.testTag("pause_btn_${entity.id}")) {
                            Icon(Icons.Rounded.Pause, contentDescription = stringResource(R.string.cd_pause), tint = bolt.wifi)
                        }
                    }
                    DownloadStatus.PAUSED -> {
                        IconButton(onClick = onResume, modifier = Modifier.testTag("resume_btn_${entity.id}")) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = stringResource(R.string.cd_resume), tint = bolt.success)
                        }
                    }
                    DownloadStatus.FAILED -> {
                        IconButton(onClick = onResume, modifier = Modifier.testTag("retry_btn_${entity.id}")) {
                            Icon(Icons.Rounded.Refresh, contentDescription = "Retry", tint = bolt.cellular)
                        }
                    }
                    DownloadStatus.COMPLETED -> {
                        IconButton(onClick = onOpenFile, modifier = Modifier.testTag("open_btn_${entity.id}")) {
                            Icon(Icons.Rounded.OpenInNew, contentDescription = stringResource(R.string.cd_open_file), tint = bolt.success)
                        }
                    }
                    else -> {
                        IconButton(onClick = onDelete) {
                            Icon(Icons.Rounded.DeleteOutline, contentDescription = stringResource(R.string.cd_delete))
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            ChunkAllocationBar(
                chunks = chunks,
                overallProgress = entity.progress,
                isActive = isDownloading,
                heightDp = 9f,
            )
            Spacer(Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val leftStatus = when (entity.status) {
                    DownloadStatus.PROBING -> "Probing server..."
                    DownloadStatus.ASSEMBLING -> "Assembling stream..."
                    DownloadStatus.CONVERTING -> "Merging A/V..."
                    DownloadStatus.PAUSED -> "Paused • $pct%"
                    DownloadStatus.FAILED -> entity.errorMessage ?: "Failed"
                    DownloadStatus.COMPLETED -> "Saved • ${Formatters.formatBytes(entity.totalBytes.takeIf { it > 0 } ?: entity.downloadedBytes)}"
                    else -> buildString {
                        append(Formatters.formatBytes(entity.downloadedBytes))
                        if (entity.totalBytes > 0L) append(" / ${Formatters.formatBytes(entity.totalBytes)}")
                        else if (entity.totalSegments > 0) {
                            if (entity.sourceKind == SourceKind.HLS_STREAM) append(" (${entity.completedSegments}/${entity.totalSegments} segs)")
                            else append(" (${entity.completedSegments}%)")
                        }
                        if (chunks.size > 1) append(" • ${chunks.size} chunks")
                        if (isDownloading && entity.wifiSpeedBytesPerSec > 0L && entity.cellularSpeedBytesPerSec > 0L) {
                            append(" • W:${Formatters.formatSpeed(entity.wifiSpeedBytesPerSec)} C:${Formatters.formatSpeed(entity.cellularSpeedBytesPerSec)}")
                        }
                    }
                }
                Text(
                    text = leftStatus,
                    style = MonoMetricSmall,
                    color = if (entity.status == DownloadStatus.FAILED) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (entity.status == DownloadStatus.FAILED) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = when {
                        isDownloading && entity.speedBytesPerSec > 0L ->
                            "${Formatters.formatSpeed(entity.speedBytesPerSec)} • ${Formatters.formatEta(entity.etaSeconds)}"
                        entity.status == DownloadStatus.COMPLETED -> "100%"
                        else -> "$pct%"
                    },
                    style = MonoMetricSmall,
                    color = when {
                        isDownloading -> bolt.wifi
                        entity.status == DownloadStatus.COMPLETED -> bolt.success
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
    }
}
