package com.example.engine

import android.content.Context
import android.net.Uri
import com.example.data.ChunkEntity
import com.example.data.DownloadDao
import com.example.data.DownloadEntity
import com.example.data.DownloadStatus
import com.example.data.EngineSettings
import com.example.data.MediaKind
import com.example.data.NetworkLane
import com.example.data.OutputFormat
import com.example.data.SettingsRepository
import com.example.data.SourceKind
import com.example.data.SpeedSample
import com.example.util.Formatters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class NotificationSnapshot(
    val activeCount: Int,
    val primaryName: String,
    val overallPercent: Int,
    val wifiBps: Long,
    val cellBps: Long,
    val totalBps: Long,
)

class ChunkedDownloadEngine(
    private val context: Context,
    private val dao: DownloadDao,
    private val networkManager: DualNetworkManager,
    private val linkInspector: LinkInspector,
    private val youtubeDLEngine: YoutubeDLEngine,
    private val torrentEngine: TorrentEngine,
    private val settingsRepository: SettingsRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<Long, Job>()
    private val liveTelemetry = ConcurrentHashMap<Long, LiveSpeedTracker>()
    private val tempDir = File(context.filesDir, "bf_temp").apply { if (!exists()) mkdirs() }

    private val _speedHistories = MutableStateFlow<Map<Long, List<SpeedSample>>>(emptyMap())
    val speedHistories: StateFlow<Map<Long, List<SpeedSample>>> = _speedHistories.asStateFlow()

    private class LiveSpeedTracker(
        val wifiBytesWindow: AtomicLong = AtomicLong(0),
        val cellBytesWindow: AtomicLong = AtomicLong(0),
        val defaultBytesWindow: AtomicLong = AtomicLong(0),
        val totalWifiBytes: AtomicLong = AtomicLong(0),
        val totalCellBytes: AtomicLong = AtomicLong(0),
        @Volatile var lastWifiBps: Long = 0L,
        @Volatile var lastCellBps: Long = 0L,
        @Volatile var lastTotalBps: Long = 0L,
    )

    init {
        scope.launch {
            dao.pauseAllInterrupted()
        }
        startGlobalSpeedSampler()
    }

    private fun startGlobalSpeedSampler() {
        scope.launch {
            while (isActive) {
                delay(1000L)
                var globalWifi = 0L
                var globalCell = 0L
                val now = System.currentTimeMillis()
                val updatedHistories = mutableMapOf<Long, List<SpeedSample>>()

                liveTelemetry.forEach { (id, tracker) ->
                    if (activeJobs[id]?.isActive == true) {
                        val w = tracker.wifiBytesWindow.getAndSet(0L)
                        val c = tracker.cellBytesWindow.getAndSet(0L)
                        val d = tracker.defaultBytesWindow.getAndSet(0L)
                        tracker.lastWifiBps = w
                        tracker.lastCellBps = c
                        tracker.lastTotalBps = w + c + d
                        globalWifi += w + (if (c == 0L) d else 0L)
                        globalCell += c

                        val prev = _speedHistories.value[id].orEmpty()
                        val next = (prev + SpeedSample(now, w + d, c, w + c + d)).takeLast(45)
                        updatedHistories[id] = next
                    }
                }
                if (updatedHistories.isNotEmpty()) {
                    _speedHistories.update { current -> current + updatedHistories }
                }
                networkManager.updateLiveSpeeds(globalWifi, globalCell)
            }
        }
    }

    suspend fun enqueueDownload(
        url: String,
        fileName: String,
        mimeType: String,
        sourceKind: SourceKind,
        resolutionLabel: String,
        outputFormat: OutputFormat,
        totalBytes: Long,
        supportsRanges: Boolean,
        chunkCount: Int,
        dualNetworkEnabled: Boolean,
        formatSelector: String = "",
        refererUrl: String? = null,
        thumbnailUrl: String? = null,
        eTag: String? = null,
        startImmediately: Boolean = true,
    ): Long {
        val mediaKind = if (outputFormat != OutputFormat.ORIGINAL) {
            outputFormat.mediaKind
        } else {
            Formatters.classifyMediaKind(mimeType, fileName)
        }
        val shouldExtractAudio = sourceKind != SourceKind.YTDLP &&
            outputFormat in setOf(OutputFormat.M4A, OutputFormat.AAC, OutputFormat.WAV) &&
            !mimeType.startsWith("audio/", ignoreCase = true)

        val finalName = when {
            outputFormat != OutputFormat.ORIGINAL && outputFormat.extension.isNotBlank() && !shouldExtractAudio ->
                Formatters.replaceExtension(Formatters.sanitizeFileName(fileName), outputFormat.extension)
            else -> Formatters.sanitizeFileName(fileName)
        }

        val tempFile = File(tempDir, "dl_${System.currentTimeMillis()}_${finalName.hashCode()}.part")

        val id = dao.insertDownload(
            DownloadEntity(
                url = url,
                refererUrl = refererUrl,
                fileName = finalName,
                mimeType = mimeType.ifBlank { Formatters.guessMimeType(finalName) },
                mediaKind = mediaKind,
                sourceKind = sourceKind,
                resolutionLabel = resolutionLabel,
                targetFormat = outputFormat.name,
                formatSelector = formatSelector,
                extractAudioAfter = shouldExtractAudio,
                extractFormat = if (shouldExtractAudio) outputFormat.name else "",
                totalBytes = totalBytes,
                chunkCount = chunkCount.coerceIn(1, 32),
                supportsRanges = supportsRanges,
                dualNetworkEnabled = dualNetworkEnabled,
                status = DownloadStatus.QUEUED,
                localTempPath = tempFile.absolutePath,
                thumbnailUrl = thumbnailUrl,
                eTag = eTag,
            )
        )

        if (startImmediately) {
            startDownload(id)
        }
        return id
    }

    fun startDownload(id: Long) {
        if (activeJobs[id]?.isActive == true) return
        val job = scope.launch {
            try {
                runDownload(id)
            } catch (_: CancellationException) {
                // Handled by pause/cancel
            } catch (e: Exception) {
                val entity = dao.getDownload(id)
                if (entity != null) {
                    dao.updateProgress(
                        id = id,
                        status = DownloadStatus.FAILED,
                        downloadedBytes = entity.downloadedBytes,
                        totalBytes = entity.totalBytes,
                        speed = 0L,
                        wifiSpeed = 0L,
                        cellularSpeed = 0L,
                        wifiBytes = entity.wifiBytesDownloaded,
                        cellularBytes = entity.cellularBytesDownloaded,
                        completedSegments = entity.completedSegments,
                        totalSegments = entity.totalSegments,
                        errorMessage = e.message ?: "Download error",
                    )
                }
            } finally {
                activeJobs.remove(id)
                liveTelemetry.remove(id)
            }
        }
        activeJobs[id] = job
        DownloadForegroundService.start(context)
    }

    fun pauseDownload(id: Long) {
        activeJobs.remove(id)?.cancel()
        youtubeDLEngine.cancel("bf_$id")
        torrentEngine.cancel(id)
        scope.launch {
            val entity = dao.getDownload(id) ?: return@launch
            if (entity.status != DownloadStatus.COMPLETED && entity.status != DownloadStatus.CANCELLED) {
                dao.updateProgress(
                    id = id,
                    status = DownloadStatus.PAUSED,
                    downloadedBytes = entity.downloadedBytes,
                    totalBytes = entity.totalBytes,
                    speed = 0L,
                    wifiSpeed = 0L,
                    cellularSpeed = 0L,
                    wifiBytes = entity.wifiBytesDownloaded,
                    cellularBytes = entity.cellularBytesDownloaded,
                    completedSegments = entity.completedSegments,
                    totalSegments = entity.totalSegments,
                    errorMessage = null,
                )
            }
        }
    }

    fun pauseAll() {
        val ids = activeJobs.keys.toList()
        ids.forEach { pauseDownload(it) }
    }

    fun resumeAll() {
        scope.launch {
            val paused = dao.observeAllDownloads().first()
                .filter { it.status == DownloadStatus.PAUSED || it.status == DownloadStatus.FAILED }
            paused.forEach { startDownload(it.id) }
        }
    }

    fun deleteDownload(id: Long, deleteSavedFile: Boolean = false) {
        activeJobs.remove(id)?.cancel()
        youtubeDLEngine.cancel("bf_$id")
        torrentEngine.deleteTaskFiles(id)
        scope.launch {
            val entity = dao.getDownload(id)
            if (entity != null) {
                if (entity.localTempPath.isNotBlank()) {
                    runCatching { File(entity.localTempPath).delete() }
                    runCatching { File(entity.localTempPath + ".segs").deleteRecursively() }
                }
                if (deleteSavedFile) {
                    MediaStoreSaver.deleteSavedFile(context, entity.savedUri)
                }
            }
            dao.deleteDownloadById(id)
        }
    }

    fun updateChunkCountForPaused(id: Long, newCount: Int) {
        scope.launch {
            val entity = dao.getDownload(id) ?: return@launch
            if (entity.status == DownloadStatus.PAUSED || entity.status == DownloadStatus.QUEUED) {
                dao.updateChunkCount(id, newCount.coerceIn(1, 32))
                if (entity.downloadedBytes == 0L) {
                    dao.deleteChunksForDownload(id)
                }
            }
        }
    }

    suspend fun getNotificationSnapshot(): NotificationSnapshot {
        val active = dao.getActiveDownloads()
        val totalBps = active.sumOf { it.speedBytesPerSec }
        val wifiBps = active.sumOf { it.wifiSpeedBytesPerSec }
        val cellBps = active.sumOf { it.cellularSpeedBytesPerSec }
        val avgProgress = if (active.isEmpty()) 0 else (active.map { it.progress }.average() * 100).toInt()
        return NotificationSnapshot(
            activeCount = active.size,
            primaryName = active.firstOrNull()?.fileName ?: "BoltFetch",
            overallPercent = avgProgress.coerceIn(0, 100),
            wifiBps = wifiBps,
            cellBps = cellBps,
            totalBps = totalBps,
        )
    }

    private suspend fun runDownload(id: Long) {
        var entity = dao.getDownload(id) ?: return
        val settings = settingsRepository.settings.first()
        val clients = networkManager.getActiveClients(
            dualEnabled = entity.dualNetworkEnabled && settings.dualNetworkEnabled,
            wifiOnly = settings.wifiOnlyMode,
        )
        if (clients.isEmpty()) {
            val msg = if (settings.wifiOnlyMode) "Waiting for Wi-Fi connection (Wi-Fi Only mode enabled)."
            else "No internet connection available."
            dao.updateProgress(
                id, DownloadStatus.PAUSED, entity.downloadedBytes, entity.totalBytes,
                0L, 0L, 0L, entity.wifiBytesDownloaded, entity.cellularBytesDownloaded,
                entity.completedSegments, entity.totalSegments, msg,
            )
            return
        }

        val tracker = LiveSpeedTracker(
            totalWifiBytes = AtomicLong(entity.wifiBytesDownloaded),
            totalCellBytes = AtomicLong(entity.cellularBytesDownloaded),
        )
        liveTelemetry[id] = tracker

        when (entity.sourceKind) {
            SourceKind.TORRENT -> runTorrentDownload(entity, tracker)
            SourceKind.YTDLP -> runYtdlpDownload(entity, tracker)
            SourceKind.HLS_STREAM -> runHlsDownload(entity, clients, tracker, settings)
            else -> runDirectChunkedDownload(entity, clients, tracker)
        }
    }

    private suspend fun runTorrentDownload(
        entity: DownloadEntity,
        tracker: LiveSpeedTracker,
    ) {
        val id = entity.id
        dao.updateProgress(
            id, DownloadStatus.PROBING, 0L, entity.totalBytes,
            0L, 0L, 0L, 0L, 0L, 0, 100, null,
        )

        var lastEmitMs = 0L
        val result = torrentEngine.downloadTorrent(
            taskId = id,
            target = entity.url,
            chunkConnections = entity.chunkCount,
            onProgress = { prog ->
                val now = System.currentTimeMillis()
                tracker.lastTotalBps = prog.speedBytesPerSec
                tracker.lastWifiBps = prog.speedBytesPerSec
                if (now - lastEmitMs >= 400L || prog.percent >= 100) {
                    lastEmitMs = now
                    val total = if (prog.totalBytes > 0L) prog.totalBytes else entity.totalBytes
                    val done = if (prog.downloadedBytes > 0L) prog.downloadedBytes
                    else if (total > 0L) (prog.percent / 100.0 * total).toLong() else 0L
                    scope.launch {
                        dao.updateProgress(
                            id = id,
                            status = if (prog.totalBytes <= 0L && prog.percent == 0) DownloadStatus.PROBING else DownloadStatus.DOWNLOADING,
                            downloadedBytes = done,
                            totalBytes = total,
                            speed = prog.speedBytesPerSec,
                            wifiSpeed = prog.speedBytesPerSec,
                            cellularSpeed = 0L,
                            wifiBytes = done,
                            cellularBytes = 0L,
                            completedSegments = prog.percent.coerceIn(0, 100),
                            totalSegments = 100,
                            errorMessage = null,
                        )
                    }
                }
            },
        )

        result.fold(
            onSuccess = { dl ->
                var primarySaved: SavedFileResult? = null
                for (file in dl.allFiles) {
                    val mime = Formatters.guessMimeType(file.name)
                    val safeName = Formatters.sanitizeFileName(file.name, fallbackExt = file.extension.ifBlank { "bin" })
                    val saved = MediaStoreSaver.saveCompletedFile(context, file, safeName, mime)
                    if (file.absolutePath == dl.primaryFile.absolutePath) {
                        primarySaved = saved
                    }
                }
                val mainSaved = primarySaved ?: MediaStoreSaver.saveCompletedFile(
                    context,
                    dl.primaryFile,
                    Formatters.sanitizeFileName(dl.primaryFile.name, fallbackExt = dl.primaryFile.extension.ifBlank { "bin" }),
                    Formatters.guessMimeType(dl.primaryFile.name),
                )
                val mainMime = Formatters.guessMimeType(mainSaved.finalFileName)
                torrentEngine.deleteTaskFiles(id)
                dao.markCompleted(
                    id = id,
                    status = DownloadStatus.COMPLETED,
                    savedUri = mainSaved.uriString,
                    savedDisplayPath = if (dl.allFiles.size > 1) "${mainSaved.displayPath} (+${dl.allFiles.size - 1} files)" else mainSaved.displayPath,
                    mimeType = mainMime,
                    mediaKind = Formatters.classifyMediaKind(mainMime, mainSaved.finalFileName),
                    totalBytes = dl.totalSizeBytes,
                    downloadedBytes = dl.totalSizeBytes,
                )
            },
            onFailure = { err ->
                throw IllegalStateException(err.message ?: "Torrent download failed")
            },
        )
    }

    private suspend fun runYtdlpDownload(
        entity: DownloadEntity,
        tracker: LiveSpeedTracker,
    ) {
        val id = entity.id
        val outFormat = runCatching { OutputFormat.valueOf(entity.targetFormat) }.getOrDefault(OutputFormat.MP4)
        dao.updateProgress(
            id, DownloadStatus.PROBING, 0L, entity.totalBytes,
            0L, 0L, 0L, 0L, 0L, 0, 100, null,
        )

        var lastEmitMs = 0L
        val result = youtubeDLEngine.executeDownload(
            processId = "bf_$id",
            url = entity.url,
            desiredFileName = entity.fileName,
            formatSelector = entity.formatSelector,
            outputFormat = outFormat,
            chunkCount = entity.chunkCount,
            onProgress = { prog ->
                val now = System.currentTimeMillis()
                tracker.lastTotalBps = prog.speedBytesPerSec
                tracker.lastWifiBps = prog.speedBytesPerSec
                if (now - lastEmitMs >= 350L || prog.percent >= 99.5f) {
                    lastEmitMs = now
                    val total = if (prog.totalBytes > 0L) prog.totalBytes else entity.totalBytes
                    val done = if (total > 0L) ((prog.percent / 100f) * total).toLong() else 0L
                    val status = when {
                        prog.statusLine.contains("[Merger]", ignoreCase = true) ||
                            prog.statusLine.contains("[ExtractAudio]", ignoreCase = true) -> DownloadStatus.CONVERTING
                        else -> DownloadStatus.DOWNLOADING
                    }
                    scope.launch {
                        dao.updateProgress(
                            id = id,
                            status = status,
                            downloadedBytes = done,
                            totalBytes = total,
                            speed = prog.speedBytesPerSec,
                            wifiSpeed = prog.speedBytesPerSec,
                            cellularSpeed = 0L,
                            wifiBytes = done,
                            cellularBytes = 0L,
                            completedSegments = prog.percent.toInt().coerceIn(0, 100),
                            totalSegments = 100,
                            errorMessage = null,
                        )
                    }
                }
            },
        )

        result.fold(
            onSuccess = { dl ->
                val saved = MediaStoreSaver.saveCompletedFile(context, dl.outputFile, dl.finalFileName, dl.mimeType)
                youtubeDLEngine.cleanupTaskFile(dl.outputFile)
                dao.markCompleted(
                    id = id,
                    status = DownloadStatus.COMPLETED,
                    savedUri = saved.uriString,
                    savedDisplayPath = saved.displayPath,
                    mimeType = dl.mimeType,
                    mediaKind = Formatters.classifyMediaKind(dl.mimeType, saved.finalFileName),
                    totalBytes = dl.sizeBytes,
                    downloadedBytes = dl.sizeBytes,
                )
            },
            onFailure = { err ->
                throw IllegalStateException(err.message ?: "Extraction failed")
            },
        )
    }

    private suspend fun runDirectChunkedDownload(
        initialEntity: DownloadEntity,
        clients: List<BoundClient>,
        tracker: LiveSpeedTracker,
    ) {
        var entity = initialEntity
        val id = entity.id
        dao.updateProgress(
            id, DownloadStatus.PROBING, entity.downloadedBytes, entity.totalBytes,
            0L, 0L, 0L, entity.wifiBytesDownloaded, entity.cellularBytesDownloaded,
            0, 0, null,
        )

        val primaryClient = clients.first().client
        var totalBytes = entity.totalBytes
        var supportsRanges = entity.supportsRanges
        var mimeType = entity.mimeType

        // Probe server if size is unknown
        if (totalBytes <= 0L) {
            var attempt = 0
            while (true) {
                attempt++
                val probeReq = Request.Builder()
                    .url(entity.url)
                    .header("User-Agent", LinkInspector.MOBILE_UA)
                    .header("Accept", "*/*")
                    .header("Range", "bytes=0-0")
                    .apply { if (!entity.refererUrl.isNullOrBlank()) header("Referer", entity.refererUrl!!) }
                    .build()
                val shouldRetry = primaryClient.newCall(probeReq).execute().use { resp ->
                    if (resp.code == 429 && attempt <= 2) {
                        val waitSec = resp.header("Retry-After")?.toLongOrNull()?.coerceIn(1L, 8L) ?: 2L
                        waitSec * 1000L
                    } else if (resp.code == 429) {
                        throw IllegalStateException("Rate-limited by server (HTTP 429). Try fewer chunks or open in Sniffer.")
                    } else if (resp.code == 403) {
                        throw IllegalStateException("Access blocked (HTTP 403). Open in Sniffer to capture the live stream.")
                    } else if (!resp.isSuccessful && resp.code != 206) {
                        throw IllegalStateException("Server responded HTTP ${resp.code}")
                    } else {
                        val detectedMime = resp.header("Content-Type")?.substringBefore(';')?.trim().orEmpty()
                        if (detectedMime.contains("text/html", ignoreCase = true) ||
                            detectedMime.contains("application/xhtml", ignoreCase = true)
                        ) {
                            throw IllegalStateException("Link is a webpage, not a direct file. Open it in the Sniffer tab.")
                        }
                        val contentRange = resp.header("Content-Range")
                        if (resp.code == 206 && contentRange != null && contentRange.contains('/')) {
                            totalBytes = contentRange.substringAfterLast('/').trim().toLongOrNull() ?: -1L
                            supportsRanges = true
                        } else {
                            totalBytes = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                            supportsRanges = resp.header("Accept-Ranges").equals("bytes", ignoreCase = true)
                        }
                        if (detectedMime.isNotBlank()) mimeType = detectedMime
                        0L
                    }
                }
                if (shouldRetry > 0L) {
                    delay(shouldRetry)
                } else {
                    break
                }
            }
            entity = entity.copy(totalBytes = totalBytes, supportsRanges = supportsRanges, mimeType = mimeType)
            dao.updateDownload(entity)
        }

        val tempFile = File(entity.localTempPath.ifBlank { File(tempDir, "dl_$id.part").absolutePath })
        if (!tempFile.parentFile!!.exists()) tempFile.parentFile!!.mkdirs()

        // Initialize or load persisted chunks
        var chunks = dao.getChunks(id)
        if (chunks.isEmpty()) {
            chunks = ChunkPlanner.buildByteRangeChunks(
                downloadId = id,
                totalBytes = totalBytes,
                requestedChunks = entity.chunkCount,
                supportsRanges = supportsRanges,
            )
            dao.insertChunks(chunks)
            // Pre-allocate file size safely if known (helps sparse/direct offset seeking)
            if (totalBytes > 0L && supportsRanges) {
                RandomAccessFile(tempFile, "rw").use { raf ->
                    if (raf.length() < totalBytes) raf.setLength(totalBytes)
                }
            }
        }

        val chunkProgressMap = ConcurrentHashMap<Int, AtomicLong>()
        val chunkLaneMap = ConcurrentHashMap<Int, NetworkLane>()
        val totalDownloaded = AtomicLong(0L)
        chunks.forEach { c ->
            chunkProgressMap[c.chunkIndex] = AtomicLong(c.downloadedBytes)
            chunkLaneMap[c.chunkIndex] = c.lastNetworkLane
            totalDownloaded.addAndGet(c.downloadedBytes)
        }

        val pendingIndices = chunks.filter { it.status != DownloadStatus.COMPLETED }.map { it.chunkIndex }

        if (pendingIndices.isNotEmpty()) {
            dao.updateProgress(
                id, DownloadStatus.DOWNLOADING, totalDownloaded.get(), totalBytes,
                0L, 0L, 0L, tracker.totalWifiBytes.get(), tracker.totalCellBytes.get(),
                0, 0, null,
            )

            // Work-stealing channel distributes chunks across Wi-Fi & Cellular workers
            val workChannel = Channel<Int>(Channel.UNLIMITED)
            pendingIndices.forEach { workChannel.trySend(it) }
            workChannel.close()

            val chunkByIdx = chunks.associateBy { it.chunkIndex }

            coroutineScope {
                val reporterJob = launch {
                    while (isActive) {
                        delay(450L)
                        dao.updateProgress(
                            id = id,
                            status = DownloadStatus.DOWNLOADING,
                            downloadedBytes = totalDownloaded.get(),
                            totalBytes = totalBytes,
                            speed = tracker.lastTotalBps,
                            wifiSpeed = tracker.lastWifiBps,
                            cellularSpeed = tracker.lastCellBps,
                            wifiBytes = tracker.totalWifiBytes.get(),
                            cellularBytes = tracker.totalCellBytes.get(),
                            completedSegments = 0,
                            totalSegments = 0,
                            errorMessage = null,
                        )
                    }
                }

                // Distribute worker coroutines proportionally across active network lanes
                val workerCount = pendingIndices.size.coerceAtMost(maxOf(entity.chunkCount, 1))
                val workers = (0 until workerCount).map { workerIdx ->
                    val bound = clients[workerIdx % clients.size]
                    launch(Dispatchers.IO) {
                        for (chunkIdx in workChannel) {
                            val chunk = chunkByIdx[chunkIdx] ?: continue
                            downloadSingleChunk(
                                entity = entity,
                                chunk = chunk,
                                bound = bound,
                                tempFile = tempFile,
                                tracker = tracker,
                                chunkProgressMap = chunkProgressMap,
                                chunkLaneMap = chunkLaneMap,
                                totalDownloaded = totalDownloaded,
                            )
                        }
                    }
                }
                workers.forEach { it.join() }
                reporterJob.cancel()
            }
        }

        // Verify completion & finalize
        finalizeAndSave(entity.copy(totalBytes = if (totalBytes > 0L) totalBytes else tempFile.length(), mimeType = mimeType), tempFile, tracker)
    }

    private suspend fun downloadSingleChunk(
        entity: DownloadEntity,
        chunk: ChunkEntity,
        bound: BoundClient,
        tempFile: File,
        tracker: LiveSpeedTracker,
        chunkProgressMap: ConcurrentHashMap<Int, AtomicLong>,
        chunkLaneMap: ConcurrentHashMap<Int, NetworkLane>,
        totalDownloaded: AtomicLong,
    ) {
        val already = chunkProgressMap[chunk.chunkIndex]?.get() ?: 0L
        val resumeStart = chunk.startByte + already
        if (chunk.endByte > 0L && resumeStart > chunk.endByte) {
            dao.updateChunkProgress(entity.id, chunk.chunkIndex, already, DownloadStatus.COMPLETED, bound.lane, 0L)
            return
        }

        chunkLaneMap[chunk.chunkIndex] = bound.lane
        dao.updateChunkProgress(entity.id, chunk.chunkIndex, already, DownloadStatus.DOWNLOADING, bound.lane, 0L)

        val reqBuilder = Request.Builder()
            .url(entity.url)
            .header("User-Agent", LinkInspector.MOBILE_UA)
            .header("Accept-Encoding", "identity")
        if (!entity.refererUrl.isNullOrBlank()) reqBuilder.header("Referer", entity.refererUrl)
        if (entity.supportsRanges && chunk.endByte > 0L) {
            reqBuilder.header("Range", "bytes=$resumeStart-${chunk.endByte}")
        } else if (entity.supportsRanges && resumeStart > 0L) {
            reqBuilder.header("Range", "bytes=$resumeStart-")
        }

        var localChunkDone = already
        var lastPersist = System.currentTimeMillis()
        var windowBytes = 0L
        var windowStart = System.currentTimeMillis()

        var attempt = 0
        while (true) {
            attempt++
            val waitMs = bound.client.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 429 && attempt <= 2) {
                    val waitSec = resp.header("Retry-After")?.toLongOrNull()?.coerceIn(1L, 8L) ?: (attempt * 2L)
                    return@use waitSec * 1000L
                }
                if (resp.code == 429) {
                    throw IllegalStateException("Rate-limited (HTTP 429). Lower chunks to 4–8 and retry.")
                }
                if (!resp.isSuccessful && resp.code != 206) {
                    throw IllegalStateException("Chunk #${chunk.chunkIndex} failed: HTTP ${resp.code}")
                }
                val body = resp.body ?: throw IllegalStateException("Empty body for chunk #${chunk.chunkIndex}")
                val writeOffset = if (resp.code == 206) resumeStart else 0L
                if (resp.code != 206 && localChunkDone > 0L) {
                    totalDownloaded.addAndGet(-localChunkDone)
                    localChunkDone = 0L
                }

                RandomAccessFile(tempFile, "rw").use { raf ->
                    raf.seek(writeOffset)
                    body.byteStream().use { input ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buf)
                            if (read == -1) break
                            raf.write(buf, 0, read)
                            localChunkDone += read
                            windowBytes += read
                            chunkProgressMap[chunk.chunkIndex]?.set(localChunkDone)
                            totalDownloaded.addAndGet(read.toLong())

                            when (bound.lane) {
                                NetworkLane.WIFI -> {
                                    tracker.wifiBytesWindow.addAndGet(read.toLong())
                                    tracker.totalWifiBytes.addAndGet(read.toLong())
                                }
                                NetworkLane.CELLULAR -> {
                                    tracker.cellBytesWindow.addAndGet(read.toLong())
                                    tracker.totalCellBytes.addAndGet(read.toLong())
                                }
                                else -> tracker.defaultBytesWindow.addAndGet(read.toLong())
                            }

                            val now = System.currentTimeMillis()
                            if (now - lastPersist >= 350L) {
                                val elapsedSec = ((now - windowStart).coerceAtLeast(1L)) / 1000.0
                                val chunkSpeed = (windowBytes / elapsedSec).toLong()
                                dao.updateChunkProgress(
                                    entity.id, chunk.chunkIndex, localChunkDone,
                                    DownloadStatus.DOWNLOADING, bound.lane, chunkSpeed,
                                )
                                lastPersist = now
                                if (now - windowStart >= 1000L) {
                                    windowBytes = 0L
                                    windowStart = now
                                }
                            }
                        }
                    }
                }
                0L
            }
            if (waitMs > 0L) delay(waitMs) else break
        }

        dao.updateChunkProgress(
            entity.id, chunk.chunkIndex, localChunkDone,
            DownloadStatus.COMPLETED, bound.lane, 0L,
        )
    }

    private suspend fun runHlsDownload(
        entity: DownloadEntity,
        clients: List<BoundClient>,
        tracker: LiveSpeedTracker,
        settings: EngineSettings,
    ) {
        val id = entity.id
        dao.updateProgress(
            id, DownloadStatus.PROBING, entity.downloadedBytes, -1L,
            0L, 0L, 0L, tracker.totalWifiBytes.get(), tracker.totalCellBytes.get(),
            entity.completedSegments, entity.totalSegments, null,
        )

        // Fetch media playlist
        val playlistText = clients.first().client.newCall(
            Request.Builder()
                .url(entity.url)
                .header("User-Agent", LinkInspector.MOBILE_UA)
                .apply { if (!entity.refererUrl.isNullOrBlank()) header("Referer", entity.refererUrl) }
                .build()
        ).execute().use { it.body?.string().orEmpty() }

        val nestedVariants = linkInspector.parseHlsMasterVariants(playlistText, entity.url)
        val mediaPlaylistUrl = if (nestedVariants.isNotEmpty()) nestedVariants.first().url else entity.url
        val finalPlaylistText = if (nestedVariants.isNotEmpty()) {
            clients.first().client.newCall(
                Request.Builder()
                    .url(mediaPlaylistUrl)
                    .header("User-Agent", LinkInspector.MOBILE_UA)
                    .apply { if (!entity.refererUrl.isNullOrBlank()) header("Referer", entity.refererUrl) }
                    .build()
            ).execute().use { it.body?.string().orEmpty() }
        } else playlistText

        val segments = linkInspector.parseHlsSegments(finalPlaylistText, mediaPlaylistUrl)
        if (segments.isEmpty()) {
            throw IllegalStateException("No downloadable segments found in HLS playlist.")
        }

        val segDir = File(entity.localTempPath + ".segs").apply { if (!exists()) mkdirs() }
        val completedCounter = AtomicInteger(0)
        val totalBytesCounter = AtomicLong(0L)

        // Represent chunks visually using up to 16 bucket chunks in Room
        val bucketCount = minOf(entity.chunkCount.coerceIn(1, 16), segments.size)
        val chunks = dao.getChunks(id).ifEmpty {
            val created = (0 until bucketCount).map { idx ->
                ChunkEntity(
                    downloadId = id,
                    chunkIndex = idx,
                    startByte = idx.toLong(),
                    endByte = (segments.size / bucketCount).toLong(),
                    status = DownloadStatus.QUEUED,
                )
            }
            dao.insertChunks(created)
            created
        }

        val workChannel = Channel<Pair<Int, String>>(Channel.UNLIMITED)
        segments.forEachIndexed { idx, segUrl ->
            val segFile = File(segDir, String.format("seg_%06d.ts", idx))
            if (segFile.exists() && segFile.length() > 0L) {
                completedCounter.incrementAndGet()
                totalBytesCounter.addAndGet(segFile.length())
            } else {
                workChannel.trySend(idx to segUrl)
            }
        }
        workChannel.close()

        dao.updateProgress(
            id, DownloadStatus.DOWNLOADING, totalBytesCounter.get(), -1L,
            0L, 0L, 0L, tracker.totalWifiBytes.get(), tracker.totalCellBytes.get(),
            completedCounter.get(), segments.size, null,
        )

        coroutineScope {
            val reporter = launch {
                while (isActive) {
                    delay(450L)
                    dao.updateProgress(
                        id, DownloadStatus.DOWNLOADING, totalBytesCounter.get(), -1L,
                        tracker.lastTotalBps, tracker.lastWifiBps, tracker.lastCellBps,
                        tracker.totalWifiBytes.get(), tracker.totalCellBytes.get(),
                        completedCounter.get(), segments.size, null,
                    )
                }
            }

            val workerCount = entity.chunkCount.coerceIn(1, minOf(16, segments.size))
            val workers = (0 until workerCount).map { wIdx ->
                val bound = clients[wIdx % clients.size]
                launch(Dispatchers.IO) {
                    for ((segIdx, segUrl) in workChannel) {
                        val target = File(segDir, String.format("seg_%06d.ts", segIdx))
                        val tmp = File(segDir, String.format("seg_%06d.tmp", segIdx))
                        val req = Request.Builder()
                            .url(segUrl)
                            .header("User-Agent", LinkInspector.MOBILE_UA)
                            .apply { if (!entity.refererUrl.isNullOrBlank()) header("Referer", entity.refererUrl) }
                            .build()
                        bound.client.newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful) throw IllegalStateException("Segment #$segIdx failed: HTTP ${resp.code}")
                            resp.body?.byteStream()?.use { input ->
                                FileOutputStream(tmp).use { out ->
                                    val buf = ByteArray(32 * 1024)
                                    var read: Int
                                    while (input.read(buf).also { read = it } != -1) {
                                        out.write(buf, 0, read)
                                        totalBytesCounter.addAndGet(read.toLong())
                                        when (bound.lane) {
                                            NetworkLane.WIFI -> {
                                                tracker.wifiBytesWindow.addAndGet(read.toLong())
                                                tracker.totalWifiBytes.addAndGet(read.toLong())
                                            }
                                            NetworkLane.CELLULAR -> {
                                                tracker.cellBytesWindow.addAndGet(read.toLong())
                                                tracker.totalCellBytes.addAndGet(read.toLong())
                                            }
                                            else -> tracker.defaultBytesWindow.addAndGet(read.toLong())
                                        }
                                    }
                                }
                            }
                        }
                        tmp.renameTo(target)
                        val done = completedCounter.incrementAndGet()
                        val bucketIdx = (segIdx * bucketCount) / segments.size
                        dao.updateChunkProgress(
                            id, bucketIdx.coerceIn(0, chunks.lastIndex),
                            done.toLong(), DownloadStatus.DOWNLOADING, bound.lane, tracker.lastTotalBps,
                        )
                    }
                }
            }
            workers.forEach { it.join() }
            reporter.cancel()
        }

        // Assemble segments sequentially into single output file
        dao.updateProgress(
            id, DownloadStatus.ASSEMBLING, totalBytesCounter.get(), totalBytesCounter.get(),
            0L, 0L, 0L, tracker.totalWifiBytes.get(), tracker.totalCellBytes.get(),
            segments.size, segments.size, null,
        )
        val mergedFile = File(entity.localTempPath)
        FileOutputStream(mergedFile).use { out ->
            val buf = ByteArray(64 * 1024)
            for (idx in segments.indices) {
                val segFile = File(segDir, String.format("seg_%06d.ts", idx))
                if (segFile.exists()) {
                    FileInputStream(segFile).use { input ->
                        var read: Int
                        while (input.read(buf).also { read = it } != -1) {
                            out.write(buf, 0, read)
                        }
                    }
                }
            }
            out.flush()
        }
        runCatching { segDir.deleteRecursively() }
        chunks.forEach { c ->
            dao.updateChunkProgress(id, c.chunkIndex, c.totalLength.coerceAtLeast(1L), DownloadStatus.COMPLETED, c.lastNetworkLane, 0L)
        }
        finalizeAndSave(entity.copy(totalBytes = mergedFile.length()), mergedFile, tracker)
        @Suppress("UNUSED_EXPRESSION") settings
    }

    private suspend fun finalizeAndSave(
        entity: DownloadEntity,
        sourceFile: File,
        tracker: LiveSpeedTracker,
    ) {
        var finalFile = sourceFile
        var finalName = entity.fileName
        var finalMime = entity.mimeType

        if (entity.extractAudioAfter && entity.extractFormat.isNotBlank()) {
            dao.updateProgress(
                entity.id, DownloadStatus.CONVERTING, sourceFile.length(), sourceFile.length(),
                0L, 0L, 0L, tracker.totalWifiBytes.get(), tracker.totalCellBytes.get(),
                entity.completedSegments, entity.totalSegments, null,
            )
            val ext = if (entity.extractFormat == OutputFormat.WAV.name) "wav" else "m4a"
            val audioFile = File(tempDir, "audio_${entity.id}.$ext")
            val ok = if (ext == "wav") {
                OnDeviceAudioExtractor.extractToWav(context, null, sourceFile, audioFile)
            } else {
                OnDeviceAudioExtractor.extractToM4a(context, null, sourceFile, audioFile)
            }
            if (ok) {
                finalFile = audioFile
                finalName = Formatters.replaceExtension(entity.fileName, ext)
                finalMime = if (ext == "wav") "audio/wav" else "audio/mp4"
                runCatching { sourceFile.delete() }
            }
        }

        val saved = MediaStoreSaver.saveCompletedFile(context, finalFile, finalName, finalMime)
        runCatching { finalFile.delete() }

        dao.markCompleted(
            id = entity.id,
            status = DownloadStatus.COMPLETED,
            savedUri = saved.uriString,
            savedDisplayPath = saved.displayPath,
            mimeType = finalMime,
            mediaKind = Formatters.classifyMediaKind(finalMime, saved.finalFileName),
            totalBytes = entity.totalBytes.takeIf { it > 0L } ?: entity.downloadedBytes,
            downloadedBytes = entity.totalBytes.takeIf { it > 0L } ?: entity.downloadedBytes,
        )
    }

    suspend fun extractAudioFromCompleted(
        entity: DownloadEntity,
        targetExt: String,
    ): Result<String> {
        val uriString = entity.savedUri ?: return Result.failure(IllegalStateException("File URI unavailable"))
        val outFile = File(tempDir, "ext_${System.currentTimeMillis()}.$targetExt")
        val ok = if (targetExt.equals("wav", true)) {
            OnDeviceAudioExtractor.extractToWav(context, Uri.parse(uriString), null, outFile)
        } else {
            OnDeviceAudioExtractor.extractToM4a(context, Uri.parse(uriString), null, outFile)
        }
        if (!ok) {
            return Result.failure(IllegalStateException("No compatible audio track found in this file."))
        }
        val newName = Formatters.replaceExtension(entity.fileName, targetExt)
        val mime = if (targetExt.equals("wav", true)) "audio/wav" else "audio/mp4"
        val extractedSize = outFile.length()
        val saved = MediaStoreSaver.saveCompletedFile(context, outFile, newName, mime)
        runCatching { outFile.delete() }

        dao.insertDownload(
            DownloadEntity(
                url = entity.url,
                fileName = saved.finalFileName,
                mimeType = mime,
                mediaKind = MediaKind.AUDIO,
                sourceKind = SourceKind.DIRECT,
                resolutionLabel = targetExt.uppercase(),
                targetFormat = targetExt.uppercase(),
                totalBytes = extractedSize,
                downloadedBytes = extractedSize,
                chunkCount = 1,
                status = DownloadStatus.COMPLETED,
                savedUri = saved.uriString,
                savedDisplayPath = saved.displayPath,
                completedAt = System.currentTimeMillis(),
            )
        )
        return Result.success(saved.displayPath)
    }
}
