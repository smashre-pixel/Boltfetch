package com.example.engine

import com.example.data.ChunkEntity
import com.example.data.DownloadStatus

object ChunkPlanner {

    const val MIN_CHUNK_SIZE_BYTES = 128L * 1024L // 128 KB

    fun computeChunkCount(totalBytes: Long, requestedChunks: Int, supportsRanges: Boolean): Int {
        if (!supportsRanges || totalBytes <= 0L) return 1
        val safeRequested = requestedChunks.coerceIn(1, 32)
        if (totalBytes <= MIN_CHUNK_SIZE_BYTES) return 1
        val maxUsefulChunks = (totalBytes / MIN_CHUNK_SIZE_BYTES).toInt().coerceAtLeast(1)
        return minOf(safeRequested, maxUsefulChunks)
    }

    fun buildByteRangeChunks(
        downloadId: Long,
        totalBytes: Long,
        requestedChunks: Int,
        supportsRanges: Boolean,
    ): List<ChunkEntity> {
        if (!supportsRanges || totalBytes <= 0L) {
            return listOf(
                ChunkEntity(
                    downloadId = downloadId,
                    chunkIndex = 0,
                    startByte = 0L,
                    endByte = if (totalBytes > 0L) totalBytes - 1L else -1L,
                    downloadedBytes = 0L,
                    status = DownloadStatus.QUEUED,
                )
            )
        }

        val count = computeChunkCount(totalBytes, requestedChunks, supportsRanges)
        val baseSize = totalBytes / count
        val remainder = totalBytes % count
        val chunks = ArrayList<ChunkEntity>(count)
        var cursor = 0L
        for (i in 0 until count) {
            val size = baseSize + if (i < remainder) 1L else 0L
            val end = cursor + size - 1L
            chunks.add(
                ChunkEntity(
                    downloadId = downloadId,
                    chunkIndex = i,
                    startByte = cursor,
                    endByte = end,
                    downloadedBytes = 0L,
                    status = DownloadStatus.QUEUED,
                )
            )
            cursor = end + 1L
        }
        return chunks
    }
}
