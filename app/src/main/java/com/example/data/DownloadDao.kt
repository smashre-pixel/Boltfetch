package com.example.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface DownloadDao {

    @Query("SELECT * FROM downloads ORDER BY createdAt DESC")
    fun observeAllDownloads(): Flow<List<DownloadEntity>>

    @Query("SELECT * FROM downloads WHERE id = :id")
    fun observeDownload(id: Long): Flow<DownloadEntity?>

    @Query("SELECT * FROM downloads WHERE id = :id")
    suspend fun getDownload(id: Long): DownloadEntity?

    @Query("SELECT * FROM downloads WHERE status IN ('DOWNLOADING', 'PROBING', 'ASSEMBLING', 'CONVERTING', 'QUEUED')")
    suspend fun getActiveDownloads(): List<DownloadEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertDownload(entity: DownloadEntity): Long

    @Update
    suspend fun updateDownload(entity: DownloadEntity)

    @Query("DELETE FROM downloads WHERE id = :id")
    suspend fun deleteDownloadById(id: Long)

    @Query("SELECT * FROM chunks WHERE downloadId = :downloadId ORDER BY chunkIndex ASC")
    fun observeChunks(downloadId: Long): Flow<List<ChunkEntity>>

    @Query("SELECT * FROM chunks ORDER BY downloadId ASC, chunkIndex ASC")
    fun observeAllChunks(): Flow<List<ChunkEntity>>

    @Query("SELECT * FROM chunks WHERE downloadId = :downloadId ORDER BY chunkIndex ASC")
    suspend fun getChunks(downloadId: Long): List<ChunkEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChunks(chunks: List<ChunkEntity>)

    @Query(
        """
        UPDATE chunks
        SET downloadedBytes = :downloadedBytes,
            status = :status,
            lastNetworkLane = :lane,
            speedBytesPerSec = :speed
        WHERE downloadId = :downloadId AND chunkIndex = :chunkIndex
        """
    )
    suspend fun updateChunkProgress(
        downloadId: Long,
        chunkIndex: Int,
        downloadedBytes: Long,
        status: DownloadStatus,
        lane: NetworkLane,
        speed: Long,
    )

    @Query(
        """
        UPDATE chunks
        SET downloadedBytes = :downloadedBytes,
            status = :status,
            lastNetworkLane = :lane,
            speedBytesPerSec = :speed
        WHERE downloadId = :downloadId
        """
    )
    suspend fun updateAllChunksProgress(
        downloadId: Long,
        downloadedBytes: Long,
        status: DownloadStatus,
        lane: NetworkLane,
        speed: Long,
    )

    @Query(
        """
        UPDATE chunks
        SET lastNetworkLane = :lane
        WHERE downloadId = :downloadId AND chunkIndex >= :fromIndex AND chunkIndex < :toIndex
        """
    )
    suspend fun updateChunkLaneRange(
        downloadId: Long,
        fromIndex: Int,
        toIndex: Int,
        lane: NetworkLane,
    )

    @Query(
        """
        UPDATE chunks
        SET downloadedBytes = CASE WHEN endByte >= startByte THEN (endByte - startByte + 1) ELSE 1 END,
            status = 'COMPLETED',
            speedBytesPerSec = 0
        WHERE downloadId = :downloadId
        """
    )
    suspend fun markAllChunksCompleted(downloadId: Long)

    @Query("DELETE FROM chunks WHERE downloadId = :downloadId")
    suspend fun deleteChunksForDownload(downloadId: Long)

    @Query(
        """
        UPDATE downloads
        SET status = :status,
            downloadedBytes = :downloadedBytes,
            totalBytes = :totalBytes,
            speedBytesPerSec = :speed,
            wifiSpeedBytesPerSec = :wifiSpeed,
            cellularSpeedBytesPerSec = :cellularSpeed,
            wifiBytesDownloaded = :wifiBytes,
            cellularBytesDownloaded = :cellularBytes,
            completedSegments = :completedSegments,
            totalSegments = :totalSegments,
            errorMessage = :errorMessage,
            updatedAt = :updatedAt
        WHERE id = :id
        """
    )
    suspend fun updateProgress(
        id: Long,
        status: DownloadStatus,
        downloadedBytes: Long,
        totalBytes: Long,
        speed: Long,
        wifiSpeed: Long,
        cellularSpeed: Long,
        wifiBytes: Long,
        cellularBytes: Long,
        completedSegments: Int,
        totalSegments: Int,
        errorMessage: String?,
        updatedAt: Long = System.currentTimeMillis(),
    )

    @Query(
        """
        UPDATE downloads
        SET status = :status,
            savedUri = :savedUri,
            savedDisplayPath = :savedDisplayPath,
            mimeType = :mimeType,
            mediaKind = :mediaKind,
            totalBytes = :totalBytes,
            downloadedBytes = :downloadedBytes,
            speedBytesPerSec = 0,
            wifiSpeedBytesPerSec = 0,
            cellularSpeedBytesPerSec = 0,
            completedAt = :completedAt,
            updatedAt = :completedAt,
            errorMessage = NULL
        WHERE id = :id
        """
    )
    suspend fun markCompleted(
        id: Long,
        status: DownloadStatus = DownloadStatus.COMPLETED,
        savedUri: String?,
        savedDisplayPath: String?,
        mimeType: String,
        mediaKind: MediaKind,
        totalBytes: Long,
        downloadedBytes: Long,
        completedAt: Long = System.currentTimeMillis(),
    )

    @Query(
        """
        UPDATE downloads
        SET status = 'PAUSED',
            speedBytesPerSec = 0,
            wifiSpeedBytesPerSec = 0,
            cellularSpeedBytesPerSec = 0,
            updatedAt = :now
        WHERE status IN ('DOWNLOADING', 'PROBING', 'ASSEMBLING', 'CONVERTING')
        """
    )
    suspend fun pauseAllInterrupted(now: Long = System.currentTimeMillis())

    @Query("UPDATE downloads SET chunkCount = :chunkCount WHERE id = :id")
    suspend fun updateChunkCount(id: Long, chunkCount: Int)
}
