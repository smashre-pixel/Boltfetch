package com.example

import com.example.engine.ChunkPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChunkPlannerTest {

    @Test
    fun `split large multi-gigabyte video covers every byte without gaps`() {
        val total = 4L * 1024L * 1024L * 1024L + 777L // 4 GB + 777 bytes
        val chunks = ChunkPlanner.buildByteRangeChunks(
            downloadId = 1L,
            totalBytes = total,
            requestedChunks = 16,
            supportsRanges = true,
        )
        assertEquals(16, chunks.size)
        assertEquals(0L, chunks.first().startByte)
        assertEquals(total - 1L, chunks.last().endByte)

        var expectedStart = 0L
        var sumLengths = 0L
        for (chunk in chunks) {
            assertEquals(expectedStart, chunk.startByte)
            assertTrue(chunk.endByte >= chunk.startByte)
            sumLengths += chunk.totalLength
            expectedStart = chunk.endByte + 1L
        }
        assertEquals(total, sumLengths)
    }

    @Test
    fun `tiny file uses single chunk`() {
        val chunks = ChunkPlanner.buildByteRangeChunks(
            downloadId = 2L,
            totalBytes = 10_000L,
            requestedChunks = 16,
            supportsRanges = true,
        )
        assertEquals(1, chunks.size)
        assertEquals(0L, chunks.first().startByte)
        assertEquals(9_999L, chunks.first().endByte)
    }

    @Test
    fun `no range support falls back to single chunk`() {
        val chunks = ChunkPlanner.buildByteRangeChunks(
            downloadId = 3L,
            totalBytes = 50L * 1024L * 1024L,
            requestedChunks = 8,
            supportsRanges = false,
        )
        assertEquals(1, chunks.size)
    }
}
