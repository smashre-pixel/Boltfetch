package com.example.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CellTower
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.BondingState
import com.example.data.ChunkEntity
import com.example.data.DownloadStatus
import com.example.data.MediaKind
import com.example.data.NetworkLane
import com.example.data.NetworkStatus
import com.example.data.SpeedSample
import com.example.ui.theme.LocalBoltColors
import com.example.ui.theme.MonoMetricMedium
import com.example.ui.theme.MonoMetricSmall
import com.example.util.Formatters

/**
 * Signature IDM-style multi-segment chunk allocation progress bar.
 * Colors each segment according to the real network lane that downloaded it:
 *   Cyan   = Wi-Fi
 *   Amber  = Mobile Data (Cellular)
 *   Green  = Completed
 */
@Composable
fun ChunkAllocationBar(
    chunks: List<ChunkEntity>,
    overallProgress: Float,
    isActive: Boolean,
    modifier: Modifier = Modifier,
    heightDp: Float = 10f,
) {
    val bolt = LocalBoltColors.current
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
    val pulseTransition = rememberInfiniteTransition(label = "chunk_pulse")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = 0.65f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(750, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulse_alpha",
    )

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(heightDp.dp)
            .clip(RoundedCornerShape((heightDp / 2f).dp)),
    ) {
        val w = size.width
        val h = size.height
        val cr = CornerRadius(h / 2f, h / 2f)

        if (chunks.isEmpty()) {
            drawRoundRect(color = trackColor, size = Size(w, h), cornerRadius = cr)
            val fillW = (w * overallProgress.coerceIn(0f, 1f))
            if (fillW > 0f) {
                val fillColor = if (overallProgress >= 0.999f) bolt.success else bolt.wifi
                drawRoundRect(color = fillColor, size = Size(fillW, h), cornerRadius = cr)
            }
            return@Canvas
        }

        val count = chunks.size
        val gap = if (count > 16) 2f else 3f
        val segWidth = ((w - gap * (count - 1)) / count).coerceAtLeast(2f)

        chunks.forEachIndexed { index, chunk ->
            val x = index * (segWidth + gap)
            drawRoundRect(
                color = trackColor,
                topLeft = Offset(x, 0f),
                size = Size(segWidth, h),
                cornerRadius = CornerRadius(3f, 3f),
            )
            val prog = chunk.progress.coerceIn(0f, 1f)
            if (prog > 0f) {
                val baseColor = when {
                    chunk.status == DownloadStatus.COMPLETED && chunk.lastNetworkLane == NetworkLane.CELLULAR ->
                        bolt.cellular
                    chunk.status == DownloadStatus.COMPLETED -> bolt.success
                    chunk.lastNetworkLane == NetworkLane.CELLULAR -> bolt.cellular
                    else -> bolt.wifi
                }
                val alpha = if (isActive && chunk.status == DownloadStatus.DOWNLOADING) pulseAlpha else 1f
                drawRoundRect(
                    color = baseColor.copy(alpha = alpha),
                    topLeft = Offset(x, 0f),
                    size = Size(segWidth * prog, h),
                    cornerRadius = CornerRadius(3f, 3f),
                )
            }
        }
    }
}

@Composable
fun DualSpeedGraph(
    samples: List<SpeedSample>,
    modifier: Modifier = Modifier,
) {
    val bolt = LocalBoltColors.current
    val gridColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
    val totalLineColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f)

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(140.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLowest),
    ) {
        val w = size.width
        val h = size.height
        val padY = 14f

        // Subtle horizontal telemetry grid lines
        for (i in 1..3) {
            val y = h * i / 4f
            drawLine(
                color = gridColor,
                start = Offset(0f, y),
                end = Offset(w, y),
                strokeWidth = 1f,
            )
        }

        if (samples.size < 2) return@Canvas

        val maxVal = samples.maxOf { maxOf(it.totalBps, it.wifiBps, it.cellularBps) }
            .coerceAtLeast(100_000L)
            .toFloat()

        fun buildLinePath(selector: (SpeedSample) -> Long): Path {
            val path = Path()
            samples.forEachIndexed { idx, s ->
                val x = (idx.toFloat() / (samples.size - 1).coerceAtLeast(1)) * w
                val ratio = (selector(s).toFloat() / maxVal).coerceIn(0f, 1f)
                val y = h - padY - ratio * (h - padY * 2f)
                if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            return path
        }

        fun buildFillPath(line: Path): Path {
            return Path().apply {
                addPath(line)
                lineTo(w, h)
                lineTo(0f, h)
                close()
            }
        }

        val totalPath = buildLinePath { it.totalBps }
        val wifiPath = buildLinePath { it.wifiBps }
        val cellPath = buildLinePath { it.cellularBps }

        drawPath(
            path = buildFillPath(totalPath),
            brush = Brush.verticalGradient(
                listOf(bolt.wifi.copy(alpha = 0.24f), Color.Transparent),
            ),
        )
        drawPath(path = wifiPath, color = bolt.wifi, style = Stroke(width = 3.2f, cap = StrokeCap.Round))
        drawPath(path = cellPath, color = bolt.cellular, style = Stroke(width = 3.2f, cap = StrokeCap.Round))
        drawPath(
            path = totalPath,
            color = totalLineColor,
            style = Stroke(width = 2.2f, cap = StrokeCap.Round),
        )
    }
}

@Composable
fun DualNetworkHeaderBar(
    networkStatus: NetworkStatus,
    dualEnabled: Boolean,
    wifiOnly: Boolean,
    onToggleDual: (Boolean) -> Unit,
    onTapSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bolt = LocalBoltColors.current
    Surface(
        onClick = onTapSettings,
        modifier = modifier
            .fillMaxWidth()
            .testTag("dual_network_header"),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            1.dp,
            if (dualEnabled && networkStatus.dualReady) bolt.wifi.copy(alpha = 0.45f) else bolt.border,
        ),
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(
                                Brush.linearGradient(
                                    listOf(bolt.wifi.copy(alpha = 0.22f), bolt.cellular.copy(alpha = 0.22f)),
                                ),
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Bolt,
                            contentDescription = "Dual-network accelerator",
                            tint = if (dualEnabled) bolt.wifi else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(
                            text = when {
                                wifiOnly -> "Wi-Fi Only Mode"
                                dualEnabled && networkStatus.bondingState == BondingState.BONDING_ACTIVE -> "Bonding Active • Wi-Fi + Cell"
                                dualEnabled && networkStatus.bondingState == BondingState.DUAL_READY -> "Dual Ready • Both Online"
                                dualEnabled && networkStatus.wifiConnected && !networkStatus.cellularConnected ->
                                    if (!networkStatus.cellularToggleEnabled) "Turn on Mobile Data" else "Connecting Mobile Data…"
                                dualEnabled && !networkStatus.wifiConnected && networkStatus.cellularConnected -> "Mobile Data Only"
                                dualEnabled && !networkStatus.wifiConnected && !networkStatus.cellularConnected -> "Offline"
                                dualEnabled -> "Bonding Unavailable"
                                else -> "Single Network"
                            },
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = when {
                                networkStatus.combinedSpeedBps > 0L -> Formatters.formatSpeed(networkStatus.combinedSpeedBps)
                                dualEnabled && networkStatus.dualHint.isNotBlank() && !networkStatus.dualReady -> networkStatus.dualHint
                                else -> Formatters.formatSpeed(0L)
                            },
                            style = MonoMetricSmall,
                            color = when {
                                networkStatus.combinedSpeedBps > 0L -> bolt.success
                                dualEnabled && !networkStatus.dualReady && !networkStatus.cellularToggleEnabled -> bolt.cellular
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "DUAL",
                        style = MonoMetricSmall,
                        color = if (dualEnabled) bolt.wifi else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(6.dp))
                    Switch(
                        checked = dualEnabled,
                        onCheckedChange = onToggleDual,
                        modifier = Modifier.testTag("dual_boost_toggle"),
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                            checkedTrackColor = bolt.wifi,
                        ),
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NetworkLanePill(
                    icon = Icons.Rounded.Wifi,
                    label = networkStatus.wifiName,
                    speedText = Formatters.formatSpeed(networkStatus.wifiSpeedBps),
                    inactiveText = "Offline",
                    connected = networkStatus.wifiConnected,
                    accentColor = bolt.wifi,
                    containerColor = bolt.wifiContainer,
                    modifier = Modifier.weight(1f),
                )
                NetworkLanePill(
                    icon = Icons.Rounded.CellTower,
                    label = networkStatus.cellularLabel,
                    speedText = Formatters.formatSpeed(networkStatus.cellularSpeedBps),
                    inactiveText = when {
                        wifiOnly -> "Paused"
                        !networkStatus.cellularToggleEnabled -> "Data Off"
                        dualEnabled -> "Waking…"
                        else -> "Inactive"
                    },
                    connected = networkStatus.cellularConnected && !wifiOnly,
                    accentColor = bolt.cellular,
                    containerColor = bolt.cellularContainer,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun NetworkLanePill(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    speedText: String,
    inactiveText: String = "Inactive",
    connected: Boolean,
    accentColor: Color,
    containerColor: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = if (connected) containerColor.copy(alpha = 0.55f) else MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(
            1.dp,
            if (connected) accentColor.copy(alpha = 0.3f) else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f),
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(if (connected) accentColor else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)),
            )
            Spacer(Modifier.width(6.dp))
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (connected) accentColor else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(15.dp),
            )
            Spacer(Modifier.width(6.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (connected) speedText else inactiveText,
                    style = MonoMetricSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = if (connected) accentColor else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
fun MediaKindBadge(
    mediaKind: MediaKind,
    modifier: Modifier = Modifier,
) {
    val bolt = LocalBoltColors.current
    val (icon, tint, bg) = when (mediaKind) {
        MediaKind.VIDEO -> Triple(Icons.Rounded.Movie, bolt.wifi, bolt.wifiContainer)
        MediaKind.AUDIO -> Triple(Icons.Rounded.AudioFile, bolt.cellular, bolt.cellularContainer)
        MediaKind.IMAGE -> Triple(Icons.Rounded.Image, bolt.success, bolt.successContainer)
        MediaKind.DOCUMENT -> Triple(Icons.Rounded.Description, MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.primaryContainer)
        MediaKind.ARCHIVE -> Triple(Icons.Rounded.Archive, bolt.cellular, bolt.cellularContainer)
        MediaKind.OTHER -> Triple(Icons.Rounded.InsertDriveFile, MaterialTheme.colorScheme.onSurfaceVariant, MaterialTheme.colorScheme.surfaceContainerHigh)
    }
    Box(
        modifier = modifier
            .size(44.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(bg),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = mediaKind.name,
            tint = tint,
            modifier = Modifier.size(22.dp),
        )
    }
}

@Composable
fun MetaChip(
    text: String,
    accent: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    container: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(8.dp),
        color = container,
    ) {
        Text(
            text = text,
            style = MonoMetricSmall,
            color = accent,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
        )
    }
}

@Composable
fun MetricStatBlock(
    label: String,
    value: String,
    valueColor: Color = MaterialTheme.colorScheme.onSurface,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        Text(
            text = label.uppercase(),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = value,
            style = MonoMetricMedium,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
