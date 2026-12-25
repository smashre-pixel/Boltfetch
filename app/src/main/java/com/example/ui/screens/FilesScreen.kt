package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.DownloadEntity
import com.example.data.DownloadStatus
import com.example.data.MediaKind
import com.example.ui.components.MediaKindBadge
import com.example.ui.components.MetaChip
import com.example.ui.theme.LocalBoltColors
import com.example.ui.theme.MonoMetricSmall
import com.example.util.Formatters

private enum class FileCategory(val label: String) {
    ALL("All"),
    VIDEO("Video"),
    AUDIO("Audio"),
    OTHER("Files"),
}

@Composable
fun FilesScreen(
    downloads: List<DownloadEntity>,
    extractingId: Long?,
    onOpenFile: (DownloadEntity) -> Unit,
    onShareFile: (DownloadEntity) -> Unit,
    onExtractAudio: (DownloadEntity, String) -> Unit,
    onDeleteFile: (DownloadEntity) -> Unit,
    modifier: Modifier = Modifier,
) {
    val bolt = LocalBoltColors.current
    var category by remember { mutableStateOf(FileCategory.ALL) }
    val completed = remember(downloads, category) {
        downloads.filter { it.status == DownloadStatus.COMPLETED }.filter {
            when (category) {
                FileCategory.ALL -> true
                FileCategory.VIDEO -> it.mediaKind == MediaKind.VIDEO
                FileCategory.AUDIO -> it.mediaKind == MediaKind.AUDIO
                FileCategory.OTHER -> it.mediaKind != MediaKind.VIDEO && it.mediaKind != MediaKind.AUDIO
            }
        }
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 104.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Saved Library", style = MaterialTheme.typography.headlineMedium)
                Text(
                    text = "Downloads/BoltFetch • Zero-permission MediaStore storage",
                    style = MonoMetricSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FileCategory.entries.forEach { cat ->
                    FilterChip(
                        selected = category == cat,
                        onClick = { category = cat },
                        label = { Text(cat.label) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = bolt.wifiContainer,
                            selectedLabelColor = bolt.wifi,
                        ),
                    )
                }
            }
        }

        if (completed.isEmpty()) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 48.dp, horizontal = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.FolderOpen,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                        modifier = Modifier.size(64.dp),
                    )
                    Spacer(Modifier.height(14.dp))
                    Text(stringResource(R.string.empty_files_title), style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        stringResource(R.string.empty_files_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        } else {
            items(completed, key = { it.id }) { entity ->
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, bolt.border),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onOpenFile(entity) },
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            MediaKindBadge(entity.mediaKind)
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = entity.fileName,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(Modifier.height(4.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    MetaChip(Formatters.formatBytes(entity.totalBytes.takeIf { it > 0 } ?: entity.downloadedBytes))
                                    MetaChip(entity.resolutionLabel, accent = bolt.success, container = bolt.successContainer)
                                }
                            }
                            IconButton(onClick = { onOpenFile(entity) }) {
                                Icon(Icons.Rounded.OpenInNew, contentDescription = stringResource(R.string.cd_open_file), tint = bolt.wifi)
                            }
                            IconButton(onClick = { onShareFile(entity) }) {
                                Icon(Icons.Rounded.Share, contentDescription = stringResource(R.string.cd_share_file))
                            }
                            IconButton(onClick = { onDeleteFile(entity) }) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = stringResource(R.string.cd_delete), tint = MaterialTheme.colorScheme.error)
                            }
                        }

                        if (entity.mediaKind == MediaKind.VIDEO) {
                            Spacer(Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { onExtractAudio(entity, "m4a") },
                                    enabled = extractingId == null,
                                    modifier = Modifier.weight(1f).height(48.dp),
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    if (extractingId == entity.id) {
                                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                    } else {
                                        Icon(Icons.Rounded.AudioFile, contentDescription = null, modifier = Modifier.size(16.dp), tint = bolt.cellular)
                                        Spacer(Modifier.width(6.dp))
                                        Text("Extract M4A")
                                    }
                                }
                                OutlinedButton(
                                    onClick = { onExtractAudio(entity, "wav") },
                                    enabled = extractingId == null,
                                    modifier = Modifier.weight(1f).height(48.dp),
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    Text("Extract WAV")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
