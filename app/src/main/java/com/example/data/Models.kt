package com.example.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

enum class DownloadStatus {
    QUEUED,
    PROBING,
    DOWNLOADING,
    ASSEMBLING,
    CONVERTING,
    PAUSED,
    COMPLETED,
    FAILED,
    CANCELLED,
}

enum class NetworkLane {
    WIFI,
    CELLULAR,
    DEFAULT,
    NONE,
}

enum class BondingState {
    BONDING_ACTIVE,
    DUAL_READY,
    WIFI_ONLY,
    CELLULAR_ONLY,
    UNAVAILABLE,
    OFFLINE,
}

enum class MediaKind {
    VIDEO,
    AUDIO,
    IMAGE,
    DOCUMENT,
    ARCHIVE,
    OTHER,
}

enum class SourceKind {
    DIRECT,
    HLS_STREAM,
    SOCIAL_PAGE,
    YTDLP,
    TORRENT,
}

enum class OutputFormat(
    val label: String,
    val extension: String,
    val mimeType: String,
    val mediaKind: MediaKind,
    val note: String,
) {
    ORIGINAL("Original", "", "application/octet-stream", MediaKind.OTHER, "Direct stream"),
    MP4("MP4", "mp4", "video/mp4", MediaKind.VIDEO, "Video container"),
    MKV("MKV", "mkv", "video/x-matroska", MediaKind.VIDEO, "Container wrap"),
    WEBM("WebM", "webm", "video/webm", MediaKind.VIDEO, "Web video"),
    M4A("M4A", "m4a", "audio/mp4", MediaKind.AUDIO, "Extracted AAC audio"),
    AAC("AAC", "aac", "audio/aac", MediaKind.AUDIO, "Raw audio stream"),
    WAV("WAV", "wav", "audio/wav", MediaKind.AUDIO, "Lossless PCM decode"),
    MP3("MP3", "mp3", "audio/mpeg", MediaKind.AUDIO, "Direct MP3 stream"),
    FLAC("FLAC", "flac", "audio/flac", MediaKind.AUDIO, "Lossless audio"),
    OGG("OGG", "ogg", "audio/ogg", MediaKind.AUDIO, "Vorbis/Opus audio"),
}

@Entity(tableName = "downloads")
data class DownloadEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val url: String,
    val refererUrl: String? = null,
    val fileName: String,
    val mimeType: String = "application/octet-stream",
    val mediaKind: MediaKind = MediaKind.OTHER,
    val sourceKind: SourceKind = SourceKind.DIRECT,
    val resolutionLabel: String = "Source",
    val targetFormat: String = "ORIGINAL",
    val formatSelector: String = "",
    val extractAudioAfter: Boolean = false,
    val extractFormat: String = "",
    val totalBytes: Long = -1L,
    val downloadedBytes: Long = 0L,
    val chunkCount: Int = 32,
    val supportsRanges: Boolean = true,
    val dualNetworkEnabled: Boolean = true,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val speedBytesPerSec: Long = 0L,
    val wifiSpeedBytesPerSec: Long = 0L,
    val cellularSpeedBytesPerSec: Long = 0L,
    val wifiBytesDownloaded: Long = 0L,
    val cellularBytesDownloaded: Long = 0L,
    val totalSegments: Int = 0,
    val completedSegments: Int = 0,
    val localTempPath: String = "",
    val savedUri: String? = null,
    val savedDisplayPath: String? = null,
    val thumbnailUrl: String? = null,
    val errorMessage: String? = null,
    val eTag: String? = null,
    val lastModified: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val completedAt: Long? = null,
) {
    val progress: Float
        get() = when {
            status == DownloadStatus.COMPLETED -> 1f
            totalSegments > 0 -> (completedSegments.toFloat() / totalSegments.toFloat()).coerceIn(0f, 1f)
            totalBytes > 0L -> (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }

    val etaSeconds: Long?
        get() {
            if (status != DownloadStatus.DOWNLOADING || speedBytesPerSec <= 0L) return null
            if (totalBytes > 0L) {
                val remaining = (totalBytes - downloadedBytes).coerceAtLeast(0L)
                return remaining / speedBytesPerSec
            }
            return null
        }

    val isActive: Boolean
        get() = status == DownloadStatus.DOWNLOADING ||
            status == DownloadStatus.PROBING ||
            status == DownloadStatus.ASSEMBLING ||
            status == DownloadStatus.CONVERTING ||
            status == DownloadStatus.QUEUED
}

@Entity(
    tableName = "chunks",
    foreignKeys = [
        ForeignKey(
            entity = DownloadEntity::class,
            parentColumns = ["id"],
            childColumns = ["downloadId"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    indices = [Index("downloadId")],
)
data class ChunkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val downloadId: Long,
    val chunkIndex: Int,
    val startByte: Long,
    val endByte: Long,
    val downloadedBytes: Long = 0L,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val lastNetworkLane: NetworkLane = NetworkLane.NONE,
    val segmentUrl: String? = null,
    val speedBytesPerSec: Long = 0L,
) {
    val totalLength: Long
        get() = if (endByte >= startByte && endByte > 0L) (endByte - startByte + 1L) else -1L

    val progress: Float
        get() = when {
            status == DownloadStatus.COMPLETED -> 1f
            totalLength > 0L -> (downloadedBytes.toFloat() / totalLength.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }
}

data class MediaVariant(
    val id: String,
    val url: String,
    val label: String,
    val width: Int = 0,
    val height: Int = 0,
    val bandwidthBps: Long = 0L,
    val codecs: String = "",
    val mimeType: String = "video/mp4",
    val isAudioOnly: Boolean = false,
    val sourceKind: SourceKind = SourceKind.DIRECT,
    val estimatedSizeBytes: Long = -1L,
    val isDirectStream: Boolean = true,
    val formatSelector: String = "",
) {
    val resolutionRank: Int get() = height
}

data class InspectedLink(
    val originalUrl: String,
    val resolvedUrl: String,
    val title: String,
    val fileName: String,
    val mimeType: String,
    val mediaKind: MediaKind,
    val sourceKind: SourceKind,
    val totalBytes: Long,
    val supportsRanges: Boolean,
    val thumbnailUrl: String? = null,
    val hostLabel: String = "",
    val variants: List<MediaVariant> = emptyList(),
    val notice: String? = null,
    val refererUrl: String? = null,
    val eTag: String? = null,
)

data class SniffedMedia(
    val url: String,
    val title: String,
    val mimeType: String,
    val sourceKind: SourceKind,
    val pageUrl: String,
    val sizeBytes: Long = -1L,
    val detectedAt: Long = System.currentTimeMillis(),
)

data class SpeedSample(
    val timestampMs: Long,
    val wifiBps: Long,
    val cellularBps: Long,
    val totalBps: Long,
)

data class NetworkStatus(
    val wifiConnected: Boolean = false,
    val wifiName: String = "Wi-Fi",
    val wifiValidated: Boolean = false,
    val cellularConnected: Boolean = false,
    val cellularLabel: String = "Mobile Data",
    val cellularMetered: Boolean = true,
    val cellularToggleEnabled: Boolean = true,
    val dualReady: Boolean = false,
    val dualHint: String = "",
    val wifiSpeedBps: Long = 0L,
    val cellularSpeedBps: Long = 0L,
    val activeDefaultLane: NetworkLane = NetworkLane.NONE,
) {
    val combinedSpeedBps: Long get() = wifiSpeedBps + cellularSpeedBps

    val bondingState: BondingState
        get() = when {
            wifiSpeedBps > 0L && cellularSpeedBps > 0L -> BondingState.BONDING_ACTIVE
            dualReady -> BondingState.DUAL_READY
            wifiConnected && !cellularConnected -> BondingState.WIFI_ONLY
            !wifiConnected && cellularConnected -> BondingState.CELLULAR_ONLY
            !wifiConnected && !cellularConnected -> BondingState.OFFLINE
            else -> BondingState.UNAVAILABLE
        }
}
