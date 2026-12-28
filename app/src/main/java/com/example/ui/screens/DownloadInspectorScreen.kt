package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.ChunkEntity
import com.example.data.DownloadEntity
import com.example.data.DownloadStatus
import com.example.data.MediaKind
import com.example.data.NetworkLane
import com.example.data.SourceKind
import com.example.data.SpeedSample
import com.example.engine.TorrentLiveStats
import com.example.ui.components.ChunkAllocationBar
import com.example.ui.components.DualSpeedGraph
import com.example.ui.components.MetaChip
import com.example.ui.components.MetricStatBlock
import com.example.ui.theme.LocalBoltColors
import com.example.ui.theme.MonoMetricSmall
import com.example.util.Formatters
import kotlin.math.roundToInt

@Composable
fun DownloadInspectorScreen(
    entity: DownloadEntity,
    chunks: List<ChunkEntity>,
    speedHistory: List<SpeedSample>,
    isExtracting: Boolean,
    torrentLiveStats: TorrentLiveStats? = null,
    onBack: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onDelete: (Boolean) -> Unit,
    onOpenFile: () -> Unit,
    onShareFile: () -> Unit,
    onExtractAudio: (String) -> Unit,
    onChangeChunkCount: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)
    val bolt = LocalBoltColors.current
    val pct = (entity.progress * 100).toInt().coerceIn(0, 100)
    val totalSplit = (entity.wifiBytesDownloaded + entity.cellularBytesDownloaded).coerceAtLeast(1L)
    val wifiShare = entity.wifiBytesDownloaded.toFloat() / totalSplit.toFloat()

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 36.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.cd_back))
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = entity.fileName,
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${entity.status.name} • ${entity.resolutionLabel} • ${entity.chunkCount} chunks",
                        style = MonoMetricSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = { onDelete(entity.status == DownloadStatus.COMPLETED) }) {
                    Icon(Icons.Rounded.DeleteOutline, contentDescription = stringResource(R.string.cd_delete), tint = MaterialTheme.colorScheme.error)
                }
            }
        }

        // Primary Telemetry Card
        item {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, bolt.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        MetricStatBlock("Speed", Formatters.formatSpeed(entity.speedBytesPerSec), valueColor = bolt.wifi)
                        MetricStatBlock("Progress", "$pct%", valueColor = if (entity.status == DownloadStatus.COMPLETED) bolt.success else MaterialTheme.colorScheme.onSurface)
                        MetricStatBlock("ETA", Formatters.formatEta(entity.etaSeconds))
                    }

                    ChunkAllocationBar(
                        chunks = chunks,
                        overallProgress = entity.progress,
                        isActive = entity.isActive,
                        heightDp = 14f,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "${Formatters.formatBytes(entity.downloadedBytes)} downloaded",
                            style = MonoMetricSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = if (entity.totalBytes > 0L) Formatters.formatBytes(entity.totalBytes)
                            else if (entity.totalSegments > 0) "${entity.completedSegments}/${entity.totalSegments} segments"
                            else "Streaming",
                            style = MonoMetricSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    if (entity.sourceKind == SourceKind.TORRENT && torrentLiveStats != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            MetaChip(
                                text = "UL ${Formatters.formatSpeed(torrentLiveStats.uploadSpeedBps)}",
                                accent = bolt.cellular,
                                container = bolt.cellularContainer,
                            )
                            MetaChip(
                                text = "${torrentLiveStats.peerCount} Peers",
                                accent = bolt.wifi,
                                container = bolt.wifiContainer,
                            )
                        }
                    }

                    // Action Buttons
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        when (entity.status) {
                            DownloadStatus.COMPLETED -> {
                                Button(
                                    onClick = onOpenFile,
                                    modifier = Modifier.weight(1f).height(48.dp),
                                    shape = RoundedCornerShape(12.dp),
                                ) {
                                    Icon(Icons.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Open")
                                }
                                OutlinedButton(
                                    onClick = onShareFile,
                                    modifier = Modifier.weight(1f).height(48.dp),
                                    shape = RoundedCornerShape(12.dp),
                                ) {
                                    Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Share")
                                }
                            }
                            DownloadStatus.DOWNLOADING, DownloadStatus.PROBING, DownloadStatus.QUEUED -> {
                                Button(
                                    onClick = onPause,
                                    modifier = Modifier.fillMaxWidth().height(48.dp),
                                    shape = RoundedCornerShape(12.dp),
                                ) {
                                    Icon(Icons.Rounded.Pause, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Pause Download")
                                }
                            }
                            else -> {
                                Button(
                                    onClick = onResume,
                                    modifier = Modifier.fillMaxWidth().height(48.dp),
                                    shape = RoundedCornerShape(12.dp),
                                ) {
                                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (entity.status == DownloadStatus.FAILED) "Retry Download" else "Resume Download")
                                }
                            }
                        }
                    }
                }
            }
        }

        // On-Device Audio Extraction (Completed Video)
        if (entity.status == DownloadStatus.COMPLETED && entity.mediaKind == MediaKind.VIDEO) {
            item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, bolt.cellular.copy(alpha = 0.35f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.AudioFile, contentDescription = null, tint = bolt.cellular)
                            Spacer(Modifier.width(8.dp))
                            Text("Extract Audio On-Device", style = MaterialTheme.typography.titleMedium)
                        }
                        Text(
                            text = "Losslessly extract audio tracks using Android MediaExtractor/MediaMuxer without loading the full video into RAM.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(
                                onClick = { onExtractAudio("m4a") },
                                enabled = !isExtracting,
                                modifier = Modifier.weight(1f).height(48.dp),
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                if (isExtracting) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                } else {
                                    Text("Export M4A")
                                }
                            }
                            OutlinedButton(
                                onClick = { onExtractAudio("wav") },
                                enabled = !isExtracting,
                                modifier = Modifier.weight(1f).height(48.dp),
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Text("Export WAV")
                            }
                        }
                    }
                }
            }
        }

        // Live Dual-Network Speed Graph
        item {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, bolt.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Live Dual-Network Graph", style = MaterialTheme.typography.titleMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            MetaChip("Wi-Fi", accent = bolt.wifi, container = bolt.wifiContainer)
                            MetaChip("Cell", accent = bolt.cellular, container = bolt.cellularContainer)
                        }
                    }
                    DualSpeedGraph(samples = speedHistory)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "Wi-Fi: ${Formatters.formatBytes(entity.wifiBytesDownloaded)} (${(wifiShare * 100).toInt()}%)",
                            style = MonoMetricSmall,
                            color = bolt.wifi,
                        )
                        Text(
                            text = "Cell: ${Formatters.formatBytes(entity.cellularBytesDownloaded)} (${((1f - wifiShare) * 100).toInt()}%)",
                            style = MonoMetricSmall,
                            color = bolt.cellular,
                        )
                    }
                }
            }
        }

        // Adjust chunk count while paused
        if (entity.status == DownloadStatus.PAUSED && entity.downloadedBytes == 0L) {
            item {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, bolt.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("Parallel Chunks", style = MaterialTheme.typography.titleSmall)
                            Text("${entity.chunkCount}", style = MonoMetricSmall, color = bolt.wifi)
                        }
                        Slider(
                            value = entity.chunkCount.toFloat(),
                            onValueChange = { onChangeChunkCount(it.roundToInt()) },
                            valueRange = 1f..32f,
                            colors = SliderDefaults.colors(thumbColor = bolt.wifi, activeTrackColor = bolt.wifi),
                        )
                    }
                }
            }
        }

        // Chunk Grid Header
        item {
            Text(
                text = "Chunk Map (${chunks.size} segments)",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(top = 4.dp),
            )
        }

        items(chunks, key = { it.id }) { chunk ->
            val laneColor = when (chunk.lastNetworkLane) {
                NetworkLane.CELLULAR -> bolt.cellular
                NetworkLane.WIFI -> bolt.wifi
                else -> if (chunk.status == DownloadStatus.COMPLETED) bolt.success else MaterialTheme.colorScheme.onSurfaceVariant
            }
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, bolt.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(laneColor),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Chunk #${chunk.chunkIndex + 1}",
                                style = MaterialTheme.typography.titleSmall,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = when (chunk.lastNetworkLane) {
                                    NetworkLane.WIFI -> "WI-FI"
                                    NetworkLane.CELLULAR -> "CELL"
                                    else -> chunk.status.name
                                },
                                style = MonoMetricSmall,
                                color = laneColor,
                            )
                        }
                        Text(
                            text = if (chunk.speedBytesPerSec > 0L) Formatters.formatSpeed(chunk.speedBytesPerSec)
                            else "${(chunk.progress * 100).toInt()}%",
                            style = MonoMetricSmall,
                            color = laneColor,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { chunk.progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(RoundedCornerShape(3.dp)),
                        color = laneColor,
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = if (chunk.totalLength == 100L && (entity.sourceKind == com.example.data.SourceKind.TORRENT || entity.sourceKind == com.example.data.SourceKind.YTDLP)) {
                            "${(chunk.progress * 100).toInt()}% • concurrent connection"
                        } else {
                            "${Formatters.formatBytes(chunk.downloadedBytes)} / ${if (chunk.totalLength > 0) Formatters.formatBytes(chunk.totalLength) else "Stream"}"
                        },
                        style = MonoMetricSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
