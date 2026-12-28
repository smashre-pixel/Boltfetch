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
import kotlinx.coroutines.async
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class NotificationSnapshot(
    val activeCount: Int,
    val primaryName: String,
    val overallPercent: Int,
    val wifiBps: Long,
    val cellBps: Long,
    val totalBps: Long,
)

data class TorrentLiveStats(
    val uploadSpeedBps: Long = 0L,
    val peerCount: Int = 0,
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

    private val _torrentLiveStats = MutableStateFlow<Map<Long, TorrentLiveStats>>(emptyMap())
    val torrentLiveStats: StateFlow<Map<Long, TorrentLiveStats>> = _torrentLiveStats.asStateFlow()

    private class LiveSpeedTracker(
        val wifiBytesWindow: AtomicLong = AtomicLong(0),
        val cellBytesWindow: AtomicLong = AtomicLong(0),
        val defaultBytesWindow: AtomicLong = AtomicLong(0),
        val totalWifiBytes: AtomicLong = AtomicLong(0),
        val totalCellBytes: AtomicLong = AtomicLong(0),
        @Volatile var externalTotalTracker: Boolean = false,
        @Volatile var lastWifiBps: Long = 0L,
        @Volatile var lastCellBps: Long = 0L,
        @Volatile var lastTotalBps: Long = 0L,
    )

    private val initJob: Job

    init {
        initJob = scope.launch {
            dao.pauseAllInterrupted()
            cleanupStaleTempFiles()
        }
        startGlobalSpeedSampler()
    }

    private suspend fun cleanupStaleTempFiles() {
        runCatching {
            val cutoff = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
            // Only remove orphaned temp files that belong to no active/paused download
            val activePaths = dao.getActiveDownloads().mapNotNull { it.localTempPath.takeIf { p -> p.isNotBlank() } }.toSet()
            tempDir.listFiles()?.forEach { f ->
                if (f.lastModified() < cutoff && f.absolutePath !in activePaths) {
                    if (f.name.startsWith("yt_v_") || f.name.startsWith("yt_a_") || f.name.startsWith("yt_m_")) {
                        f.deleteRecursively()
                    }
                }
            }
        }
    }

    private fun ensureFreeSpace(dir: File?, requiredBytes: Long) {
        if (dir == null || requiredBytes <= 0L) return
        val usable = runCatching { dir.usableSpace }.getOrDefault(Long.MAX_VALUE)
        // Leave a small 16 MB safety margin so Android SQLite/MediaStore stay healthy
        if (usable < requiredBytes + 16L * 1024L * 1024L) {
            throw IllegalStateException(
                "Not enough storage space (${Formatters.formatBytes(usable)} free, need ${Formatters.formatBytes(requiredBytes)})."
            )
        }
    }

    private fun startGlobalSpeedSampler() {
        scope.launch {
            while (isActive) {
                delay(1000L)
                var globalWifi = 0L
                var globalCell = 0L
                val now = System.currentTimeMillis()
                val updatedHistories = mutableMapOf<Long, List<SpeedSample>>()
                val netSnap = networkManager.networkStatus.value
                val defaultIsCell = !netSnap.wifiConnected && netSnap.cellularConnected

                liveTelemetry.forEach { (id, tracker) ->
                    if (activeJobs[id]?.isActive == true) {
                        val w = tracker.wifiBytesWindow.getAndSet(0L)
                        val c = tracker.cellBytesWindow.getAndSet(0L)
                        val d = tracker.defaultBytesWindow.getAndSet(0L)
                        val attributedWifi: Long
                        val attributedCell: Long
                        val totalSample: Long
                        if (tracker.externalTotalTracker) {
                            attributedCell = c
                            attributedWifi = tracker.lastWifiBps
                            totalSample = maxOf(tracker.lastTotalBps, attributedWifi + attributedCell)
                            tracker.lastCellBps = attributedCell
                        } else {
                            attributedWifi = w + if (!defaultIsCell) d else 0L
                            attributedCell = c + if (defaultIsCell) d else 0L
                            totalSample = w + c + d
                            tracker.lastWifiBps = attributedWifi
                            tracker.lastCellBps = attributedCell
                            tracker.lastTotalBps = totalSample
                        }
                        globalWifi += attributedWifi
                        globalCell += attributedCell

                        val prev = _speedHistories.value[id].orEmpty()
                        val next = (prev + SpeedSample(now, attributedWifi, attributedCell, totalSample)).takeLast(45)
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
            outputFormat in setOf(
                OutputFormat.M4A, OutputFormat.AAC, OutputFormat.WAV,
                OutputFormat.MP3, OutputFormat.FLAC, OutputFormat.OGG,
            ) &&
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
            _speedHistories.update { it - id }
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
        initJob.join()
        var entity = dao.getDownload(id) ?: return
        val settings = settingsRepository.settings.first()
        val clients = networkManager.prepareActiveClients(
            dualEnabled = entity.dualNetworkEnabled && settings.dualNetworkEnabled,
            wifiOnly = settings.wifiOnlyMode,
            waitForDualMs = 800L,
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
            SourceKind.TORRENT -> runTorrentDownload(entity, settings, tracker)
            SourceKind.YTDLP -> runYtdlpDownload(entity, clients, tracker, settings)
            SourceKind.HLS_STREAM -> runHlsDownload(entity, clients, tracker, settings)
            else -> runDirectChunkedDownload(entity, clients, tracker)
        }
    }

    private suspend fun ensureSyntheticChunks(downloadId: Long, count: Int): List<ChunkEntity> {
        val existing = dao.getChunks(downloadId)
        val safe = count.coerceIn(1, 32)
        if (existing.size == safe) return existing
        if (existing.isNotEmpty()) dao.deleteChunksForDownload(downloadId)
        val created = (0 until safe).map { idx ->
            ChunkEntity(
                downloadId = downloadId,
                chunkIndex = idx,
                startByte = idx * 100L,
                endByte = idx * 100L + 99L,
                downloadedBytes = 0L,
                status = DownloadStatus.QUEUED,
            )
        }
        dao.insertChunks(created)
        return created
    }

    private suspend fun updateSyntheticChunks(
        downloadId: Long,
        chunks: List<ChunkEntity>,
        overallPercent: Int,
        speedBps: Long,
        primaryLane: NetworkLane,
        completed: Boolean = false,
    ) {
        if (chunks.isEmpty()) return
        val n = chunks.size
        val pct = if (completed) 100 else overallPercent.coerceIn(0, 100)
        val perChunkSpeed = if (!completed && speedBps > 0L) (speedBps / n).coerceAtLeast(1L) else 0L
        val status = when {
            completed || pct >= 100 -> DownloadStatus.COMPLETED
            pct > 0 -> DownloadStatus.DOWNLOADING
            else -> DownloadStatus.QUEUED
        }
        // Single batched SQLite UPDATE instead of 32 separate write transactions per tick!
        dao.updateAllChunksProgress(
            downloadId = downloadId,
            downloadedBytes = pct.toLong(),
            status = status,
            lane = primaryLane,
            speed = if (status == DownloadStatus.DOWNLOADING) perChunkSpeed else 0L,
        )
    }

    private suspend fun runTorrentDownload(
        entity: DownloadEntity,
        settings: EngineSettings,
        tracker: LiveSpeedTracker,
    ) {
        val id = entity.id
        dao.updateProgress(
            id, DownloadStatus.PROBING, entity.downloadedBytes, entity.totalBytes,
            0L, 0L, 0L, entity.wifiBytesDownloaded, entity.cellularBytesDownloaded,
            entity.completedSegments, 100, null,
        )
        val visualChunks = ensureSyntheticChunks(id, entity.chunkCount.coerceIn(1, 32))
        val dualAllowed = entity.dualNetworkEnabled && settings.dualNetworkEnabled && !settings.wifiOnlyMode
        tracker.externalTotalTracker = true

        var lastEmitMs = 0L
        val finished = AtomicBoolean(false)
        val result = torrentEngine.downloadTorrent(
            taskId = id,
            target = entity.url,
            chunkConnections = entity.chunkCount,
            dualEnabled = dualAllowed,
            cellularNetworkProvider = { if (dualAllowed) networkManager.getCellularNetwork() else null },
            cellularClientProvider = { if (dualAllowed) networkManager.getCellularClient() else null },
            onCellularBytes = { n ->
                if (n > 0L) {
                    tracker.cellBytesWindow.addAndGet(n)
                    tracker.totalCellBytes.addAndGet(n)
                }
            },
            onProgress = { prog ->
                if (finished.get()) return@downloadTorrent
                _torrentLiveStats.update {
                    it + (id to TorrentLiveStats(uploadSpeedBps = prog.uploadSpeedBytesPerSec, peerCount = prog.peers))
                }
                val now = System.currentTimeMillis()
                val cellBps = tracker.lastCellBps
                val wifiBps = (prog.speedBytesPerSec - cellBps).coerceAtLeast(0L)
                tracker.lastTotalBps = maxOf(prog.speedBytesPerSec, wifiBps + cellBps)
                tracker.lastWifiBps = wifiBps
                if (now - lastEmitMs >= 450L || prog.percent >= 100) {
                    lastEmitMs = now
                    val total = if (prog.totalBytes > 0L) prog.totalBytes else entity.totalBytes
                    val done = if (prog.downloadedBytes > 0L) prog.downloadedBytes
                    else if (total > 0L) (prog.percent / 100.0 * total).toLong() else entity.downloadedBytes
                    val cellTotal = tracker.totalCellBytes.get()
                    val wifiTotal = (done - cellTotal).coerceAtLeast(0L)
                    tracker.totalWifiBytes.set(wifiTotal)
                    scope.launch {
                        if (finished.get()) return@launch
                        dao.updateProgress(
                            id = id,
                            status = if (prog.totalBytes <= 0L && prog.percent == 0) DownloadStatus.PROBING else DownloadStatus.DOWNLOADING,
                            downloadedBytes = done,
                            totalBytes = total,
                            speed = maxOf(prog.speedBytesPerSec, wifiBps + cellBps),
                            wifiSpeed = wifiBps,
                            cellularSpeed = cellBps,
                            wifiBytes = wifiTotal,
                            cellularBytes = cellTotal,
                            completedSegments = prog.percent.coerceIn(0, 100),
                            totalSegments = 100,
                            errorMessage = null,
                        )
                        updateSyntheticChunks(
                            downloadId = id,
                            chunks = visualChunks,
                            overallPercent = prog.percent,
                            speedBps = maxOf(prog.speedBytesPerSec, wifiBps + cellBps),
                            primaryLane = NetworkLane.WIFI,
                        )
                        if (cellTotal > 0L && done > 0L && visualChunks.size >= 2) {
                            val cellShare = ((cellTotal.toDouble() / done.toDouble()) * visualChunks.size)
                                .toInt()
                                .coerceIn(1, visualChunks.size - 1)
                            dao.updateChunkLaneRange(id, visualChunks.size - cellShare, visualChunks.size, NetworkLane.CELLULAR)
                        }
                    }
                }
            },
        )
        finished.set(true)
        _torrentLiveStats.update { it - id }

        result.fold(
            onSuccess = { dl ->
                updateSyntheticChunks(id, visualChunks, 100, 0L, NetworkLane.WIFI, completed = true)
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
        clients: List<BoundClient>,
        tracker: LiveSpeedTracker,
        settings: EngineSettings,
    ) {
        val id = entity.id
        val outFormat = runCatching { OutputFormat.valueOf(entity.targetFormat) }.getOrDefault(OutputFormat.MP4)
        dao.updateProgress(
            id, DownloadStatus.PROBING, 0L, entity.totalBytes,
            0L, 0L, 0L, 0L, 0L, 0, 100, null,
        )

        // Phase 1: Always resolve stream URL(s) first (video, audio, OR HLS) so EVERY platform —
        // YouTube, Facebook, Instagram, X/Twitter, TikTok, Reddit, Vimeo, Twitch, AND audio formats
        // (MP3, FLAC, OGG, M4A, AAC, WAV) — uses BOTH Wi-Fi AND Mobile Data simultaneously!
        val isYtUrl = Formatters.isYouTubeUrl(entity.url) || YouTubeInnerTubeResolver.extractVideoId(entity.url) != null
        val isAudioTarget = outFormat in setOf(
            OutputFormat.MP3, OutputFormat.M4A, OutputFormat.AAC,
            OutputFormat.WAV, OutputFormat.FLAC, OutputFormat.OGG,
        )
        val requestedMaxHeight = Regex("""height<=(\d+)""").find(entity.formatSelector)?.groupValues?.get(1)?.toIntOrNull()

        suspend fun tryDualStart(streams: ResolvedMediaStreams): Boolean = try {
            if (streams.videoOrPrimary.isHls) {
                downloadResolvedHlsDual(entity, streams, clients, tracker, settings, outFormat)
            } else {
                downloadResolvedStreamsDualChunked(entity, streams, clients, tracker, settings, outFormat)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("BoltFetch", "Phase-1 dual download failed: ${e.message}")
            false
        }

        fun probeStreamPair(client: okhttp3.OkHttpClient, s: ResolvedMediaStreams): Boolean {
            val vOk = probeDirectPart(client, s.videoOrPrimary) != null
            if (!vOk) return false
            val aPart = s.separateAudio ?: return true
            return probeDirectPart(client, aPart) != null
        }

        // Phase 1A (YouTube fast path): query InnerTube directly over the primary radio (~300ms,
        // matching User-Agent, unencrypted direct googlevideo.com URLs, zero Python spawn).
        // Each candidate is verified with a real mid-stream byte-range probe so PO-token HTTP 403
        // clients are skipped automatically instead of dying at 7%!
        var innerTubeFallback: ResolvedMediaStreams? = null
        var innerTubeMuxedFallback: ResolvedMediaStreams? = null
        if (isYtUrl && clients.isNotEmpty()) {
            val primaryYt = withContext(Dispatchers.IO) {
                YouTubeInnerTubeResolver.resolveBestStreams(
                    client = clients.first().client,
                    rawUrl = entity.url,
                    maxHeight = requestedMaxHeight,
                    isAudioTarget = isAudioTarget,
                    outputFormat = outFormat,
                    verifyStream = { s -> probeStreamPair(clients.first().client, s) },
                )
            }
            if (primaryYt != null) {
                innerTubeFallback = primaryYt
                if (isAudioTarget || requestedMaxHeight == null || requestedMaxHeight <= 1080) {
                    if (tryDualStart(primaryYt)) return
                    innerTubeFallback = null
                }
            } else if (!isAudioTarget) {
                // Adaptive streams hit HTTP 403 — check muxed progressive MP4 (often exempt from PO token)
                innerTubeMuxedFallback = withContext(Dispatchers.IO) {
                    YouTubeInnerTubeResolver.resolveBestStreams(
                        client = clients.first().client,
                        rawUrl = entity.url,
                        maxHeight = requestedMaxHeight,
                        isAudioTarget = false,
                        outputFormat = outFormat,
                        preferMuxedOnly = true,
                        verifyStream = { s -> probeStreamPair(clients.first().client, s) },
                    )
                }
            }
        }

        // Phase 1B: yt-dlp direct stream extraction (used for all non-YouTube platforms, or for
        // high-res 1440p/4K YouTube when InnerTube didn't expose that exact height directly).
        val resolvedRes = youtubeDLEngine.extractDirectStreams(
            rawUrl = entity.url,
            formatSelector = entity.formatSelector,
            outputFormat = outFormat,
        )
        val resolved = resolvedRes.getOrNull()
        if (resolved != null) {
            if (tryDualStart(resolved)) return
        } else if (resolvedRes.isFailure) {
            android.util.Log.w("BoltFetch", "Direct stream resolve skipped: ${resolvedRes.exceptionOrNull()?.message}")
        }

        // Phase 1C: If yt-dlp couldn't probe/deliver a direct dual-network YouTube stream (e.g. 403 or
        // requested format unavailable), retry with the verified InnerTube streams (adaptive then muxed)
        // so BOTH Wi-Fi AND Mobile Data still bond cleanly instead of failing in Phase 2.
        if (innerTubeFallback != null) {
            android.util.Log.i("BoltFetch", "Using verified InnerTube fallback streams for dual-network YouTube download")
            if (tryDualStart(innerTubeFallback)) return
        }
        if (isYtUrl && clients.size >= 2) {
            val secYt = withContext(Dispatchers.IO) {
                YouTubeInnerTubeResolver.resolveBestStreams(
                    client = clients[1].client,
                    rawUrl = entity.url,
                    maxHeight = requestedMaxHeight,
                    isAudioTarget = isAudioTarget,
                    outputFormat = outFormat,
                    verifyStream = { s -> probeStreamPair(clients[1].client, s) },
                )
            }
            if (secYt != null) {
                val reordered = listOf(clients[1], clients[0])
                val ok = try {
                    downloadResolvedStreamsDualChunked(entity, secYt, reordered, tracker, settings, outFormat)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w("BoltFetch", "Cellular-primary YouTube dual start failed: ${e.message}")
                    false
                }
                if (ok) return
            }
        }
        if (innerTubeMuxedFallback != null) {
            android.util.Log.i("BoltFetch", "Using verified muxed progressive InnerTube stream (PO-token safe)")
            if (tryDualStart(innerTubeMuxedFallback)) return
        }

        // Phase 2: Fallback to full yt-dlp subprocess (handles encrypted HLS/DASH, unusual sites, etc.)
        dao.deleteChunksForDownload(id)
        val primaryLane = clients.firstOrNull()?.lane ?: NetworkLane.WIFI
        val visualChunks = ensureSyntheticChunks(id, entity.chunkCount.coerceIn(1, 32))
        tracker.externalTotalTracker = true

        var lastEmitMs = 0L
        val finished = AtomicBoolean(false)
        val result = youtubeDLEngine.executeDownload(
            processId = "bf_$id",
            rawUrl = entity.url,
            desiredFileName = entity.fileName,
            formatSelector = entity.formatSelector,
            outputFormat = outFormat,
            chunkCount = entity.chunkCount,
            onProgress = { prog ->
                if (finished.get()) return@executeDownload
                val now = System.currentTimeMillis()
                tracker.lastTotalBps = prog.speedBytesPerSec
                if (primaryLane == NetworkLane.CELLULAR) tracker.lastCellBps = prog.speedBytesPerSec
                else tracker.lastWifiBps = prog.speedBytesPerSec
                if (now - lastEmitMs >= 400L || prog.percent >= 99.5f) {
                    lastEmitMs = now
                    val total = if (prog.totalBytes > 0L) prog.totalBytes else entity.totalBytes
                    val done = if (total > 0L) ((prog.percent / 100f) * total).toLong() else 0L
                    val status = when {
                        prog.statusLine.contains("[Merger]", ignoreCase = true) ||
                            prog.statusLine.contains("[ExtractAudio]", ignoreCase = true) -> DownloadStatus.CONVERTING
                        else -> DownloadStatus.DOWNLOADING
                    }
                    scope.launch {
                        if (finished.get()) return@launch
                        dao.updateProgress(
                            id = id,
                            status = status,
                            downloadedBytes = done,
                            totalBytes = total,
                            speed = prog.speedBytesPerSec,
                            wifiSpeed = if (primaryLane == NetworkLane.CELLULAR) 0L else prog.speedBytesPerSec,
                            cellularSpeed = if (primaryLane == NetworkLane.CELLULAR) prog.speedBytesPerSec else 0L,
                            wifiBytes = if (primaryLane == NetworkLane.CELLULAR) 0L else done,
                            cellularBytes = if (primaryLane == NetworkLane.CELLULAR) done else 0L,
                            completedSegments = prog.percent.toInt().coerceIn(0, 100),
                            totalSegments = 100,
                            errorMessage = null,
                        )
                        updateSyntheticChunks(
                            downloadId = id,
                            chunks = visualChunks,
                            overallPercent = prog.percent.toInt(),
                            speedBps = prog.speedBytesPerSec,
                            primaryLane = primaryLane,
                        )
                    }
                }
            },
        )
        finished.set(true)

        result.fold(
            onSuccess = { dl ->
                updateSyntheticChunks(id, visualChunks, 100, 0L, primaryLane, completed = true)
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

    /**
     * Downloads resolved video (and optional separate audio) URLs across BOTH Wi-Fi and Mobile Data
     * using real byte-range chunks, then muxes with FFmpeg if needed. Returns true on success.
     */
    private suspend fun downloadResolvedStreamsDualChunked(
        entity: DownloadEntity,
        resolved: ResolvedMediaStreams,
        clients: List<BoundClient>,
        tracker: LiveSpeedTracker,
        settings: EngineSettings,
        outFormat: OutputFormat,
    ): Boolean {
        val id = entity.id
        val primaryPart = resolved.videoOrPrimary
        val audioPart = resolved.separateAudio
        val dualAllowed = entity.dualNetworkEnabled && settings.dualNetworkEnabled && !settings.wifiOnlyMode

        // Probe primary video & separate audio streams in PARALLEL to cut start time in half!
        // Try primary lane first, then fallback to secondary lane if available.
        val (probe, audioProbe) = coroutineScope {
            val vDef = async(Dispatchers.IO) {
                probeDirectPart(clients.first().client, primaryPart)
                    ?: if (clients.size >= 2) probeDirectPart(clients[1].client, primaryPart) else null
            }
            val aDef = if (audioPart != null) {
                async(Dispatchers.IO) {
                    probeDirectPart(clients.first().client, audioPart)
                        ?: if (clients.size >= 2) probeDirectPart(clients[1].client, audioPart) else null
                }
            } else null
            vDef.await() to aDef?.await()
        }
        if (probe == null) {
            android.util.Log.w("BoltFetch", "Primary stream probe returned null for ${primaryPart.url.take(80)}")
            return false
        }
        if (audioPart != null && audioProbe == null) {
            android.util.Log.w("BoltFetch", "Audio stream probe returned null for ${audioPart.url.take(80)}")
            return false
        }

        val primaryTotal = probe.totalBytes
        val audioTotal = audioProbe?.totalBytes ?: 0L
        val combinedTotal = if (primaryTotal > 0L && audioTotal >= 0L) primaryTotal + audioTotal else primaryTotal

        val videoTemp = File(tempDir, "yt_v_${id}_${System.currentTimeMillis()}.${primaryPart.extension}")
        val audioTemp = if (audioPart != null) File(tempDir, "yt_a_${id}_${System.currentTimeMillis()}.${audioPart.extension}") else null
        val muxTemp = File(tempDir, "yt_m_${id}_${System.currentTimeMillis()}.${resolved.finalExtension}")

        try {
            dao.deleteChunksForDownload(id)
            val chunks = ChunkPlanner.buildByteRangeChunks(
                downloadId = id,
                totalBytes = primaryTotal,
                requestedChunks = entity.chunkCount,
                supportsRanges = probe.supportsRanges,
            )
            dao.insertChunks(chunks)
            // Pre-allocate both video and audio temp files up front when ranges & sizes are known
            if (primaryTotal > 0L && probe.supportsRanges) {
                ensureFreeSpace(videoTemp.parentFile, combinedTotal)
                RandomAccessFile(videoTemp, "rw").use { it.setLength(primaryTotal) }
            }
            if (audioPart != null && audioTemp != null && audioProbe != null && audioTotal > 0L && audioProbe.supportsRanges) {
                RandomAccessFile(audioTemp, "rw").use { it.setLength(audioTotal) }
            }

            val totalDownloaded = AtomicLong(0L)

            dao.updateProgress(
                id, DownloadStatus.DOWNLOADING, 0L, combinedTotal,
                0L, 0L, 0L, 0L, 0L, 0, 0, null,
            )

            // Download primary video stream AND separate audio stream CONCURRENTLY using TRUE
            // parallel bounded byte-range chunks across ALL active networks (Wi-Fi + Mobile Data).
            // Smart worker budget prevents hammering googlevideo.com with 48 simultaneous TLS sockets:
            //   - Single radio on YouTube: up to 12 total workers (8-10 video + 2-4 audio)
            //   - Dual radio on YouTube:   up to 24 total workers split across Wi-Fi + Mobile Data
            //   - Non-YouTube CDNs:        full requested chunk count up to 32
            val isYtCdn = isThrottledCdnUrl(primaryPart.url) || YouTubeInnerTubeResolver.extractVideoId(entity.url) != null
            val hasSeparateAudio = audioPart != null && audioTemp != null && audioProbe != null
            val maxTotalWorkers = when {
                isYtCdn && clients.size >= 2 -> entity.chunkCount.coerceIn(4, 24)
                isYtCdn -> entity.chunkCount.coerceIn(4, 12)
                else -> entity.chunkCount.coerceIn(1, 32)
            }
            val audioWorkerBudget = if (hasSeparateAudio && audioProbe!!.supportsRanges && audioTotal > 0L) {
                if (isYtCdn) (maxTotalWorkers / 4).coerceIn(2, if (clients.size >= 2) 6 else 4)
                else (maxTotalWorkers / 4).coerceIn(2, 8)
            } else 0
            val videoWorkerBudget = (maxTotalWorkers - audioWorkerBudget).coerceAtLeast(2)

            val chunkEntityBase = entity.copy(
                url = primaryPart.url,
                supportsRanges = probe.supportsRanges,
                totalBytes = primaryTotal,
            )
            val videoWindowBytes = if (probe.supportsRanges && isYtCdn) {
                2L * 1024L * 1024L
            } else 0L

            // Background Mobile-Data URL resolver:
            //   1. Non-YouTube URLs with `ip=`: probe directly on secondary first (zero proxy if 200/206).
            //   2. YouTube: call InnerTube `/youtubei/v1/player` directly over Cellular OkHttp (~300ms,
            //      zero Python subprocess, zero loopback proxy) to get Mobile-Data-signed googlevideo URLs.
            //   3. Fallback: LocalCellularProxy + yt-dlp (for ciphered YouTube or other IP-locked CDNs).
            val secondaryVideoRef = AtomicReference<ResolvedStreamPart?>(null)
            val secondaryAudioRef = AtomicReference<ResolvedStreamPart?>(null)
            val isIpBound = primaryPart.url.contains("ip=", ignoreCase = true) || isYtCdn
            val secondaryResolveMutex = Mutex()
            val secondaryResolveAttempted = AtomicBoolean(false)

            suspend fun resolveSecondaryStreams(secBound: BoundClient) {
                if (!dualAllowed || !isIpBound) return
                secondaryResolveMutex.withLock {
                    if (secondaryResolveAttempted.get()) return
                    secondaryResolveAttempted.set(true)
                    val secClient = secBound.client
                    val cellNet = if (secBound.lane == NetworkLane.CELLULAR) networkManager.getCellularNetwork() else null

                    if (!isYtCdn) {
                        val directV = probeDirectPart(secClient, primaryPart)
                        if (directV != null) {
                            secondaryVideoRef.set(primaryPart)
                            if (audioPart != null && probeDirectPart(secClient, audioPart) != null) {
                                secondaryAudioRef.set(audioPart)
                            }
                            return
                        }
                    }

                    if (isYtCdn) {
                        val wantedIds = setOfNotNull(
                            primaryPart.formatId.ifBlank { null },
                            audioPart?.formatId?.ifBlank { null },
                        )
                        runCatching {
                            val ytResolved = YouTubeInnerTubeResolver.resolveFormatsOverCellular(
                                cellClient = secClient,
                                rawUrl = entity.url,
                                targetFormatIds = wantedIds,
                                preferredClientName = resolved.clientProfileName,
                            )
                            val cVideo = primaryPart.formatId.takeIf { it.isNotBlank() }?.let { ytResolved[it] }
                            if (cVideo != null) {
                                val vProbe = probeDirectPart(secClient, cVideo)
                                val vSizeMatch = vProbe != null && (
                                    primaryTotal <= 0L ||
                                        vProbe.totalBytes == primaryTotal ||
                                        (vProbe.totalBytes <= 0L && cVideo.sizeBytes == primaryTotal)
                                    )
                                if (vSizeMatch) {
                                    secondaryVideoRef.set(cVideo)
                                    android.util.Log.i("BoltFetch", "InnerTube resolved Cellular YouTube video itag=${cVideo.formatId}")
                                }
                            }
                            val aId = audioPart?.formatId?.takeIf { it.isNotBlank() }
                            val cAudio = if (audioPart != null && aId != null) ytResolved[aId] else null
                            if (audioPart != null && cAudio != null) {
                                val aProbe = probeDirectPart(secClient, cAudio)
                                val aSizeMatch = aProbe != null && (
                                    audioTotal <= 0L ||
                                        aProbe.totalBytes == audioTotal ||
                                        (aProbe.totalBytes <= 0L && cAudio.sizeBytes == audioTotal)
                                    )
                                if (aSizeMatch) {
                                    secondaryAudioRef.set(cAudio)
                                    android.util.Log.i("BoltFetch", "InnerTube resolved Cellular YouTube audio itag=${cAudio.formatId}")
                                }
                            }
                        }.onFailure { err ->
                            android.util.Log.w("BoltFetch", "InnerTube cellular resolve failed: ${err.message}")
                        }
                    }

                    val needVideo = secondaryVideoRef.get() == null
                    val needAudio = audioPart != null && secondaryAudioRef.get() == null
                    if (!needVideo && !needAudio) return

                    if (cellNet != null) {
                        runCatching {
                            LocalCellularProxy(cellNet).use { proxy ->
                                val cellRes = youtubeDLEngine.extractDirectStreams(
                                    rawUrl = entity.url,
                                    formatSelector = entity.formatSelector,
                                    outputFormat = outFormat,
                                    proxyUrl = proxy.proxyUrl,
                                    preferredVideoFormatId = primaryPart.formatId.ifBlank { null },
                                    preferredAudioFormatId = audioPart?.formatId?.ifBlank { null },
                                ).getOrNull()
                                if (cellRes != null && !cellRes.videoOrPrimary.isHls) {
                                    if (needVideo) {
                                        val cVideo = cellRes.videoOrPrimary
                                        val vFormatMatch = primaryPart.formatId.isBlank() || cVideo.formatId == primaryPart.formatId
                                        val vProbe = if (vFormatMatch) probeDirectPart(secClient, cVideo) else null
                                        val vSizeMatch = vProbe != null && (
                                            primaryTotal <= 0L ||
                                                vProbe.totalBytes == primaryTotal ||
                                                (vProbe.totalBytes <= 0L && cVideo.sizeBytes == primaryTotal)
                                            )
                                        if (vSizeMatch) {
                                            secondaryVideoRef.set(cVideo)
                                            android.util.Log.i("BoltFetch", "Verified Cellular-signed video URL via proxy (exact format & size match)")
                                        }
                                    }
                                    if (needAudio) {
                                        val cAudio = cellRes.separateAudio
                                        if (audioPart != null && cAudio != null) {
                                            val aFormatMatch = audioPart.formatId.isBlank() || cAudio.formatId == audioPart.formatId
                                            val aProbe = if (aFormatMatch) probeDirectPart(secClient, cAudio) else null
                                            val aSizeMatch = aProbe != null && (
                                                audioTotal <= 0L ||
                                                    aProbe.totalBytes == audioTotal ||
                                                    (aProbe.totalBytes <= 0L && cAudio.sizeBytes == audioTotal)
                                                )
                                            if (aSizeMatch) {
                                                secondaryAudioRef.set(cAudio)
                                            }
                                        }
                                    }
                                }
                            }
                        }.onFailure { err ->
                            android.util.Log.w("BoltFetch", "Cellular proxy URL resolve skipped: ${err.message}")
                        }
                    }

                    // Final direct check in case carrier shares egress IP or URL wasn't strictly IP-locked.
                    if (isYtCdn && secondaryVideoRef.get() == null) {
                        if (probeDirectPart(secClient, primaryPart) != null) {
                            secondaryVideoRef.set(primaryPart)
                        }
                    }
                    if (isYtCdn && audioPart != null && secondaryAudioRef.get() == null) {
                        if (probeDirectPart(secClient, audioPart) != null) {
                            secondaryAudioRef.set(audioPart)
                        }
                    }
                }
            }

            val secondaryBound = if (dualAllowed && clients.size >= 2) clients[1] else null

            coroutineScope {
                val cellResolveJob = if (secondaryBound != null && isIpBound) {
                    launch(Dispatchers.IO) {
                        resolveSecondaryStreams(secondaryBound)
                    }
                } else null

                val sharedReporter = launch {
                    while (isActive) {
                        delay(350L)
                        dao.updateProgress(
                            id = id,
                            status = DownloadStatus.DOWNLOADING,
                            downloadedBytes = totalDownloaded.get(),
                            totalBytes = combinedTotal,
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

                val videoJob = launch {
                    runDualBondedWorkLoop(
                        entity = chunkEntityBase,
                        chunks = chunks,
                        clients = clients,
                        tempFile = videoTemp,
                        tracker = tracker,
                        totalBytesForUi = combinedTotal,
                        totalDownloaded = totalDownloaded,
                        extraHeaders = primaryPart.headers,
                        allowSecondary403Fallback = true,
                        persistChunks = true,
                        manageReporter = false,
                        maxRangeWindowBytes = videoWindowBytes,
                        workerLimit = videoWorkerBudget,
                        secondarySourceRef = secondaryVideoRef,
                        secondaryResolveJob = cellResolveJob,
                        waitForSecondaryBeforeFirstRequest = isYtCdn,
                        secondaryLazyResolver = if (isIpBound) { bound -> resolveSecondaryStreams(bound) } else null,
                    )
                }

                val audioJob = if (audioPart != null && audioTemp != null && audioProbe != null) {
                    launch {
                        if (audioProbe.supportsRanges && audioTotal > 0L) {
                            val audioChunkCount = audioWorkerBudget.coerceIn(2, 8)
                            val audioChunks = ChunkPlanner.buildByteRangeChunks(
                                downloadId = id,
                                totalBytes = audioTotal,
                                requestedChunks = audioChunkCount,
                                supportsRanges = true,
                            )
                            val audioEntity = entity.copy(
                                url = audioPart.url,
                                supportsRanges = true,
                                totalBytes = audioTotal,
                                chunkCount = audioChunkCount,
                            )
                            val audioWindowBytes = if (isThrottledCdnUrl(audioPart.url)) {
                                1L * 1024L * 1024L
                            } else {
                                2L * 1024L * 1024L
                            }
                            runDualBondedWorkLoop(
                                entity = audioEntity,
                                chunks = audioChunks,
                                clients = clients,
                                tempFile = audioTemp,
                                tracker = tracker,
                                totalBytesForUi = combinedTotal,
                                totalDownloaded = totalDownloaded,
                                extraHeaders = audioPart.headers,
                                allowSecondary403Fallback = true,
                                persistChunks = false,
                                manageReporter = false,
                                maxRangeWindowBytes = audioWindowBytes,
                                workerLimit = audioWorkerBudget,
                                secondarySourceRef = secondaryAudioRef,
                                secondaryResolveJob = cellResolveJob,
                                waitForSecondaryBeforeFirstRequest = isYtCdn,
                                secondaryLazyResolver = if (isIpBound) { bound -> resolveSecondaryStreams(bound) } else null,
                            )
                        } else {
                            // Unknown-size / non-range fallback with bounded 1 MB Range windows when supported
                            fetchAudioSequentialAntiThrottle(
                                audioPart = audioPart,
                                audioProbe = audioProbe,
                                audioTemp = audioTemp,
                                clients = clients,
                                tracker = tracker,
                                totalDownloaded = totalDownloaded,
                            )
                        }
                    }
                } else null

                try {
                    videoJob.join()
                    audioJob?.join()
                } finally {
                    cellResolveJob?.cancel()
                    sharedReporter.cancel()
                }
            }

            if (audioPart != null && audioTemp != null) {
                dao.updateProgress(
                    id, DownloadStatus.ASSEMBLING, totalDownloaded.get(), combinedTotal,
                    0L, 0L, 0L, tracker.totalWifiBytes.get(), tracker.totalCellBytes.get(),
                    0, 0, null,
                )
                val muxed = youtubeDLEngine.muxWithFfmpeg(videoTemp, audioTemp, muxTemp)
                runCatching { videoTemp.delete() }
                runCatching { audioTemp.delete() }
                if (!muxed) {
                    runCatching { muxTemp.delete() }
                    return false
                }
            }

            val finalFile = if (audioPart != null) muxTemp else videoTemp
            if (!finalFile.exists() || finalFile.length() == 0L) return false

            val finalExt = if (outFormat != OutputFormat.ORIGINAL && outFormat.extension.isNotBlank() && audioPart == null && outFormat in setOf(OutputFormat.M4A, OutputFormat.AAC, OutputFormat.WAV)) {
                finalFile.extension
            } else resolved.finalExtension
            val finalName = Formatters.replaceExtension(Formatters.sanitizeFileName(entity.fileName, finalExt), finalExt)
            val finalMime = Formatters.guessMimeType(finalName)

            finalizeAndSave(
                entity = entity.copy(
                    fileName = finalName,
                    mimeType = finalMime,
                    totalBytes = finalFile.length(),
                    downloadedBytes = finalFile.length(),
                    wifiBytesDownloaded = tracker.totalWifiBytes.get(),
                    cellularBytesDownloaded = tracker.totalCellBytes.get(),
                    extractAudioAfter = outFormat in setOf(
                        OutputFormat.M4A, OutputFormat.AAC, OutputFormat.WAV,
                        OutputFormat.MP3, OutputFormat.FLAC, OutputFormat.OGG,
                    ) && !finalMime.startsWith("audio/"),
                    extractFormat = if (outFormat in setOf(
                        OutputFormat.M4A, OutputFormat.AAC, OutputFormat.WAV,
                        OutputFormat.MP3, OutputFormat.FLAC, OutputFormat.OGG,
                    )) outFormat.name else "",
                ),
                sourceFile = finalFile,
                tracker = tracker,
            )
            return true
        } catch (e: CancellationException) {
            runCatching { videoTemp.delete() }
            runCatching { audioTemp?.delete() }
            runCatching { muxTemp.delete() }
            throw e
        } catch (e: Exception) {
            android.util.Log.w("BoltFetch", "downloadResolvedStreamsDualChunked failed: ${e.message}")
            runCatching { videoTemp.delete() }
            runCatching { audioTemp?.delete() }
            runCatching { muxTemp.delete() }
            return false
        }
    }

    private data class DirectPartProbe(val totalBytes: Long, val supportsRanges: Boolean)

    private fun isThrottledCdnUrl(url: String): Boolean =
        url.contains("googlevideo.com", ignoreCase = true) ||
            url.contains("youtube.com", ignoreCase = true)

    private suspend fun fetchAudioSequentialAntiThrottle(
        audioPart: ResolvedStreamPart,
        audioProbe: DirectPartProbe,
        audioTemp: File,
        clients: List<BoundClient>,
        tracker: LiveSpeedTracker,
        totalDownloaded: AtomicLong,
    ) {
        var activeBound = clients.first()
        var downloaded = 0L
        var attempt = 0
        val windowBytes = 1L * 1024L * 1024L
        var lastErr: Exception? = null
        while (true) {
            attempt++
            try {
                val reqBuilder = Request.Builder().url(audioPart.url)
                val forbiddenHeaders = setOf("range", "accept-encoding", "host", "connection", "content-length", "transfer-encoding")
                audioPart.headers.forEach { (k, v) ->
                    if (k.lowercase() !in forbiddenHeaders) {
                        reqBuilder.header(k, v)
                    }
                }
                reqBuilder.header("Accept-Encoding", "identity")
                if (audioProbe.supportsRanges) {
                    val end = downloaded + windowBytes - 1L
                    reqBuilder.header("Range", "bytes=$downloaded-$end")
                }
                val hasMore = activeBound.client.newCall(reqBuilder.build()).execute().use { resp ->
                    if ((resp.code == 403 || resp.code == 401) && activeBound != clients.first()) {
                        activeBound = clients.first()
                        throw IllegalStateException("Audio auth ${resp.code} on secondary lane")
                    }
                    if (resp.code == 416) return@use false
                    if (!resp.isSuccessful && resp.code != 206) {
                        throw IllegalStateException("Audio HTTP ${resp.code}")
                    }
                    val body = resp.body ?: throw IllegalStateException("Empty audio body")
                    val append = resp.code == 206 && downloaded > 0L
                    if (!append && downloaded > 0L) {
                        totalDownloaded.addAndGet(-downloaded)
                        downloaded = 0L
                    }
                    var readThisCall = 0L
                    BufferedOutputStream(FileOutputStream(audioTemp, append), 64 * 1024).use { out ->
                        body.byteStream().use { input ->
                            val buf = ByteArray(64 * 1024)
                            var read: Int
                            while (input.read(buf).also { read = it } != -1) {
                                out.write(buf, 0, read)
                                val n = read.toLong()
                                downloaded += n
                                readThisCall += n
                                totalDownloaded.addAndGet(n)
                                when (activeBound.lane) {
                                    NetworkLane.WIFI -> {
                                        tracker.wifiBytesWindow.addAndGet(n)
                                        tracker.totalWifiBytes.addAndGet(n)
                                    }
                                    NetworkLane.CELLULAR -> {
                                        tracker.cellBytesWindow.addAndGet(n)
                                        tracker.totalCellBytes.addAndGet(n)
                                    }
                                    else -> tracker.defaultBytesWindow.addAndGet(n)
                                }
                            }
                            out.flush()
                        }
                    }
                    if (readThisCall > 0L) attempt = 0
                    val contentRange = resp.header("Content-Range")
                    val fullTotal = contentRange?.substringAfterLast('/')?.trim()?.toLongOrNull() ?: -1L
                    audioProbe.supportsRanges && resp.code == 206 && readThisCall > 0L && (fullTotal <= 0L || downloaded < fullTotal)
                }
                if (!hasMore) return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastErr = e
                if (attempt >= 4) throw lastErr ?: IllegalStateException("Failed to download audio stream")
                delay(500L * attempt)
            }
        }
    }

    private fun probeDirectPart(
        client: okhttp3.OkHttpClient,
        part: ResolvedStreamPart,
        useRange: Boolean = true,
    ): DirectPartProbe? = runCatching {
        val reqBuilder = Request.Builder().url(part.url)
        val forbiddenHeaders = setOf("range", "accept-encoding", "host", "connection", "content-length", "transfer-encoding")
        part.headers.forEach { (k, v) ->
            if (k.lowercase() !in forbiddenHeaders) reqBuilder.header(k, v)
        }
        if (useRange) reqBuilder.header("Range", "bytes=0-0")
        reqBuilder.header("Accept-Encoding", "identity")
        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (useRange && resp.code in setOf(400, 416, 501)) {
                return@use probeDirectPart(client, part, useRange = false)
            }
            if (!resp.isSuccessful && resp.code != 206) return@use null
            val contentType = resp.header("Content-Type").orEmpty()
            if (contentType.contains("text/html", true) || contentType.contains("mpegurl", true)) return@use null
            val contentRange = resp.header("Content-Range")
            val total = when {
                resp.code == 206 && contentRange != null && contentRange.contains('/') ->
                    contentRange.substringAfterLast('/').trim().toLongOrNull() ?: part.sizeBytes
                else -> resp.header("Content-Length")?.toLongOrNull() ?: part.sizeBytes
            }
            val ranges = resp.code == 206 || resp.header("Accept-Ranges").equals("bytes", ignoreCase = true)
            // On YouTube googlevideo.com, PO-token enforcement often allows bytes=0-0 (206 OK)
            // and then drops mid-file ranges with HTTP 403. Run a 1-byte mid-stream check upfront.
            if (ranges && total > 2L * 1024L * 1024L && part.url.contains("googlevideo.com", ignoreCase = true)) {
                val checkOffset = minOf(total / 2L, 4L * 1024L * 1024L)
                val midReq = Request.Builder().url(part.url).apply {
                    part.headers.forEach { (k, v) ->
                        if (k.lowercase() !in forbiddenHeaders) header(k, v)
                    }
                    header("Range", "bytes=$checkOffset-$checkOffset")
                    header("Accept-Encoding", "identity")
                }.build()
                val midOk = client.newCall(midReq).execute().use { midResp ->
                    midResp.isSuccessful || midResp.code == 206
                }
                if (!midOk) return@use null
            }
            DirectPartProbe(totalBytes = total, supportsRanges = ranges)
        }
    }.getOrNull()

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

        // Probe server if size is unknown (fail over to secondary active network if primary drops)
        if (totalBytes <= 0L) {
            var attempt = 0
            var probeClient = primaryClient
            while (true) {
                attempt++
                val probeReq = Request.Builder()
                    .url(entity.url)
                    .header("User-Agent", LinkInspector.MOBILE_UA)
                    .header("Accept", "*/*")
                    .header("Range", "bytes=0-0")
                    .apply { if (!entity.refererUrl.isNullOrBlank()) header("Referer", entity.refererUrl!!) }
                    .build()
                val shouldRetry = try {
                    probeClient.newCall(probeReq).execute().use { resp ->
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
                } catch (e: java.io.IOException) {
                    val altClient = clients.firstOrNull { it.client !== probeClient }?.client
                    if (altClient != null && attempt <= 2) {
                        probeClient = altClient
                        300L
                    } else {
                        throw e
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

        // Initialize or load persisted chunks — reset cleanly if the temp file was deleted or truncated
        var chunks = dao.getChunks(id)
        val tempFileCorrupt = chunks.isNotEmpty() && (!tempFile.exists() || !supportsRanges || (totalBytes > 0L && tempFile.length() < totalBytes))
        if (tempFileCorrupt) {
            dao.deleteChunksForDownload(id)
            runCatching { tempFile.delete() }
            chunks = emptyList()
        }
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
                ensureFreeSpace(tempFile.parentFile, totalBytes)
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
            val pendingChunks = chunks.filter { it.status != DownloadStatus.COMPLETED }
            dao.updateProgress(
                id, DownloadStatus.DOWNLOADING, totalDownloaded.get(), totalBytes,
                0L, 0L, 0L, tracker.totalWifiBytes.get(), tracker.totalCellBytes.get(),
                0, 0, null,
            )
            try {
                runDualBondedWorkLoop(
                    entity = entity,
                    chunks = pendingChunks,
                    clients = clients,
                    tempFile = tempFile,
                    tracker = tracker,
                    totalBytesForUi = totalBytes,
                    totalDownloaded = totalDownloaded,
                    extraHeaders = emptyMap(),
                    allowSecondary403Fallback = false,
                )
            } catch (e: IllegalStateException) {
                if (supportsRanges && e.message?.contains("ignored byte-range", true) == true) {
                    // Server claimed range support on probe, then returned HTTP 200 on download:
                    // fall back cleanly to a single un-ranged stream so it still completes uncorrupted!
                    dao.deleteChunksForDownload(id)
                    runCatching { tempFile.delete() }
                    val singleEntity = entity.copy(supportsRanges = false, chunkCount = 1, downloadedBytes = 0L)
                    val singleChunk = ChunkPlanner.buildByteRangeChunks(id, totalBytes, 1, false)
                    dao.insertChunks(singleChunk)
                    totalDownloaded.set(0L)
                    runDualBondedWorkLoop(
                        entity = singleEntity,
                        chunks = singleChunk,
                        clients = listOf(clients.first()),
                        tempFile = tempFile,
                        tracker = tracker,
                        totalBytesForUi = totalBytes,
                        totalDownloaded = totalDownloaded,
                        extraHeaders = emptyMap(),
                        allowSecondary403Fallback = false,
                    )
                } else {
                    throw e
                }
            }
        }

        // Verify completion & finalize
        finalizeAndSave(entity.copy(totalBytes = if (totalBytes > 0L) totalBytes else tempFile.length(), mimeType = mimeType), tempFile, tracker)
    }

    private class DynamicRangeTask(
        val dbChunkIndex: Int,
        val startByte: Long,
        val initialDownloaded: Long,
        val endByteRef: AtomicLong,
        val sharedDbProgress: AtomicLong,
        val pendingHelpers: AtomicInteger,
        val isHelper: Boolean,
        @Volatile var currentLane: NetworkLane = NetworkLane.NONE,
        @Volatile var done: Boolean = false,
    ) {
        val writtenByThisTask = AtomicLong(initialDownloaded)
    }

    /**
     * TRUE simultaneous dual-network turbo engine:
     * - Launches parallel workers on EVERY active network (Wi-Fi AND Mobile Data) at the exact same time.
     * - Dynamically splits the tail half of any slow in-progress chunk (>= 512 KB left) whenever a faster
     *   lane becomes idle, keeping BOTH connections saturated to 100% completion with zero corruption.
     */
    private suspend fun runDualBondedWorkLoop(
        entity: DownloadEntity,
        chunks: List<ChunkEntity>,
        clients: List<BoundClient>,
        tempFile: File,
        tracker: LiveSpeedTracker,
        totalBytesForUi: Long,
        totalDownloaded: AtomicLong,
        extraHeaders: Map<String, String>,
        allowSecondary403Fallback: Boolean,
        persistChunks: Boolean = true,
        manageReporter: Boolean = true,
        maxRangeWindowBytes: Long = if (entity.supportsRanges && isThrottledCdnUrl(entity.url)) 2L * 1024L * 1024L else 0L,
        workerLimit: Int = entity.chunkCount,
        secondarySourceRef: AtomicReference<ResolvedStreamPart?>? = null,
        secondaryResolveJob: Job? = null,
        waitForSecondaryBeforeFirstRequest: Boolean = false,
        secondaryLazyResolver: (suspend (BoundClient) -> Unit)? = null,
    ) {
        val isSingleChunkMode = !entity.supportsRanges || chunks.size == 1
        val minStealBytes = 256L * 1024L
        val poolLock = Any()
        val pendingQueue = ArrayDeque<DynamicRangeTask>()
        val activeTasks = mutableListOf<DynamicRangeTask>()

        chunks.forEach { c ->
            val sharedProg = AtomicLong(c.downloadedBytes)
            pendingQueue.addLast(
                DynamicRangeTask(
                    dbChunkIndex = c.chunkIndex,
                    startByte = c.startByte,
                    initialDownloaded = c.downloadedBytes,
                    endByteRef = AtomicLong(c.endByte),
                    sharedDbProgress = sharedProg,
                    pendingHelpers = AtomicInteger(1),
                    isHelper = false,
                    currentLane = c.lastNetworkLane,
                )
            )
        }

        fun takeNextOrSteal(lane: NetworkLane): DynamicRangeTask? = synchronized(poolLock) {
            if (pendingQueue.isNotEmpty()) {
                val task = pendingQueue.removeFirst()
                task.currentLane = lane
                activeTasks.add(task)
                return@synchronized task
            }
            if (!entity.supportsRanges) return@synchronized null
            // Find the active task with the largest remaining byte tail and cut it in half!
            var bestVictim: DynamicRangeTask? = null
            var bestRemaining = 0L
            for (candidate in activeTasks) {
                if (candidate.done) continue
                val end = candidate.endByteRef.get()
                if (end <= 0L) continue
                val rem = synchronized(candidate) {
                    val curPos = candidate.startByte + candidate.writtenByThisTask.get()
                    (candidate.endByteRef.get() - curPos + 1L)
                }
                if (rem >= minStealBytes && rem > bestRemaining) {
                    bestRemaining = rem
                    bestVictim = candidate
                }
            }
            val victim = bestVictim ?: return@synchronized null
            val stolen = synchronized(victim) {
                val curPos = victim.startByte + victim.writtenByThisTask.get()
                val curEnd = victim.endByteRef.get()
                val rem = curEnd - curPos + 1L
                if (rem < minStealBytes) return@synchronized null
                val splitPoint = curPos + (rem / 2L)
                victim.endByteRef.set(splitPoint - 1L)
                victim.pendingHelpers.incrementAndGet()
                DynamicRangeTask(
                    dbChunkIndex = victim.dbChunkIndex,
                    startByte = splitPoint,
                    initialDownloaded = 0L,
                    endByteRef = AtomicLong(curEnd),
                    sharedDbProgress = victim.sharedDbProgress,
                    pendingHelpers = victim.pendingHelpers,
                    isHelper = true,
                    currentLane = lane,
                )
            }
            if (stolen != null) activeTasks.add(stolen)
            stolen
        }

        fun requeueTask(task: DynamicRangeTask) = synchronized(poolLock) {
            activeTasks.remove(task)
            if (!task.done) pendingQueue.addFirst(task)
        }

        fun finishTask(task: DynamicRangeTask) = synchronized(poolLock) {
            task.done = true
            activeTasks.remove(task)
        }

        val effectiveLimit = workerLimit.coerceIn(1, 32)
        val workerBounds = buildList {
            if (clients.size >= 2) {
                // TRUE simultaneous bonding: split active workers evenly across Wi-Fi AND Mobile Data!
                val perLane = (effectiveLimit / 2).coerceIn(1, 16)
                repeat(perLane) {
                    add(clients[0]) // Wi-Fi lane
                    add(clients[1]) // Cellular lane
                }
                if (effectiveLimit % 2 == 1) {
                    add(clients[0])
                }
            } else {
                val count = effectiveLimit.coerceAtMost(maxOf(chunks.size, 1))
                repeat(count) { add(clients.first()) }
            }
        }

        coroutineScope {
            val reporterJob = if (manageReporter) {
                launch {
                    while (isActive) {
                        delay(400L)
                        dao.updateProgress(
                            id = entity.id,
                            status = DownloadStatus.DOWNLOADING,
                            downloadedBytes = totalDownloaded.get(),
                            totalBytes = totalBytesForUi,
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
            } else null

            val workers = workerBounds.map { bound ->
                launch(Dispatchers.IO) {
                    var currentBound = bound
                    var failedSecondaryOnThisWorker = false
                    var waitedForSecondaryUrl = false
                    var failovers = 0
                    while (isActive) {
                        var effectiveBound = if (failedSecondaryOnThisWorker && allowSecondary403Fallback) clients.first() else currentBound
                        var isSecondaryLane = effectiveBound != clients.first()
                        if (isSecondaryLane && waitForSecondaryBeforeFirstRequest && !waitedForSecondaryUrl) {
                            waitedForSecondaryUrl = true
                            if (secondaryResolveJob != null && secondaryResolveJob.isActive) {
                                secondaryResolveJob.join()
                            }
                            if (secondarySourceRef != null && secondarySourceRef.get() == null) {
                                // Cellular URL could not be resolved for this IP-locked stream;
                                // shift cleanly to primary lane instead of spamming HTTP 403s.
                                failedSecondaryOnThisWorker = true
                                effectiveBound = clients.first()
                                isSecondaryLane = false
                            }
                        }
                        val secOverride = if (isSecondaryLane) secondarySourceRef?.get() else null
                        val task = takeNextOrSteal(effectiveBound.lane) ?: break
                        try {
                            downloadDynamicRangeTask(
                                entity = entity,
                                task = task,
                                bound = effectiveBound,
                                tempFile = tempFile,
                                tracker = tracker,
                                totalDownloaded = totalDownloaded,
                                extraHeaders = secOverride?.headers ?: extraHeaders,
                                persistChunks = persistChunks,
                                maxRangeWindowBytes = maxRangeWindowBytes,
                                isSingleChunkMode = isSingleChunkMode,
                                overrideUrl = secOverride?.url,
                            )
                            finishTask(task)
                        } catch (e: CancellationException) {
                            requeueTask(task)
                            throw e
                        } catch (e: Exception) {
                            val msg = e.message.orEmpty()
                            val isAuthReject = msg.contains("403") || msg.contains("401")
                            if (allowSecondary403Fallback && isSecondaryLane && isAuthReject) {
                                if (!waitedForSecondaryUrl && secondaryResolveJob != null && secondaryResolveJob.isActive) {
                                    waitedForSecondaryUrl = true
                                    secondaryResolveJob.join()
                                    if (secondarySourceRef?.get() != null) {
                                        requeueTask(task)
                                        continue
                                    }
                                } else if (!waitedForSecondaryUrl && secondarySourceRef?.get() != null && secOverride == null) {
                                    waitedForSecondaryUrl = true
                                    requeueTask(task)
                                    continue
                                }
                                failedSecondaryOnThisWorker = true
                                requeueTask(task)
                            } else if (e is java.io.IOException && failovers < 3) {
                                // Seamless radio failover: if Wi-Fi drops keep downloading on Mobile Data (and vice versa)!
                                val liveClients = networkManager.getActiveClients(
                                    dualEnabled = entity.dualNetworkEnabled,
                                    wifiOnly = false,
                                )
                                val surviving = liveClients.firstOrNull { it.lane != effectiveBound.lane }
                                if (surviving != null) {
                                    failovers++
                                    if (surviving.lane != clients.first().lane && secondaryLazyResolver != null && secondarySourceRef?.get() == null) {
                                        secondaryLazyResolver(surviving)
                                    }
                                    currentBound = surviving
                                    failedSecondaryOnThisWorker = false
                                    requeueTask(task)
                                    delay(250L)
                                    continue
                                }
                                finishTask(task)
                                throw e
                            } else {
                                finishTask(task)
                                throw e
                            }
                        }
                    }
                }
            }.toList()

            val extraWorkerJobs = java.util.concurrent.CopyOnWriteArrayList<kotlinx.coroutines.Job>()
            val parentScope = this
            // Dynamic mid-download Dual Booster: if download started on a single radio and the second
            // radio (e.g. Mobile Data) wakes up mid-download, immediately spin up parallel workers on it!
            val boosterWatcher = if (entity.dualNetworkEnabled && clients.size == 1) {
                launch(Dispatchers.IO) {
                    val primaryLane = clients.first().lane
                    while (isActive) {
                        delay(350L)
                        val live = networkManager.getActiveClients(dualEnabled = true, wifiOnly = false)
                        val secondary = live.firstOrNull { it.lane != primaryLane }
                        if (secondary != null) {
                            val hasRemainingWork = synchronized(poolLock) {
                                pendingQueue.isNotEmpty() || activeTasks.any { !it.done }
                            }
                            if (hasRemainingWork) {
                                if (secondaryLazyResolver != null && secondarySourceRef != null && secondarySourceRef.get() == null) {
                                    secondaryLazyResolver(secondary)
                                }
                                if (waitForSecondaryBeforeFirstRequest && secondarySourceRef != null && secondarySourceRef.get() == null) {
                                    break
                                }
                                val extraCount = (effectiveLimit / 2).coerceIn(2, 16)
                                repeat(extraCount) {
                                    extraWorkerJobs.add(
                                        parentScope.launch(Dispatchers.IO) {
                                            while (isActive) {
                                                val task = takeNextOrSteal(secondary.lane) ?: break
                                                try {
                                                    val secOverride = secondarySourceRef?.get()
                                                    downloadDynamicRangeTask(
                                                        entity = entity,
                                                        task = task,
                                                        bound = secondary,
                                                        tempFile = tempFile,
                                                        tracker = tracker,
                                                        totalDownloaded = totalDownloaded,
                                                        extraHeaders = secOverride?.headers ?: extraHeaders,
                                                        persistChunks = persistChunks,
                                                        maxRangeWindowBytes = maxRangeWindowBytes,
                                                        isSingleChunkMode = isSingleChunkMode,
                                                        overrideUrl = secOverride?.url,
                                                    )
                                                    finishTask(task)
                                                } catch (e: Exception) {
                                                    val msg = e.message.orEmpty()
                                                    val isAuthReject = msg.contains("403") || msg.contains("401")
                                                    if (allowSecondary403Fallback && isAuthReject) {
                                                        requeueTask(task)
                                                        break
                                                    } else {
                                                        finishTask(task)
                                                        throw e
                                                    }
                                                }
                                            }
                                        }
                                    )
                                }
                            }
                            break
                        }
                    }
                }
            } else null

            workers.forEach { it.join() }
            boosterWatcher?.cancel()
            extraWorkerJobs.forEach { it.join() }
            reporterJob?.cancel()
        }
    }

    private suspend fun downloadDynamicRangeTask(
        entity: DownloadEntity,
        task: DynamicRangeTask,
        bound: BoundClient,
        tempFile: File,
        tracker: LiveSpeedTracker,
        totalDownloaded: AtomicLong,
        extraHeaders: Map<String, String>,
        persistChunks: Boolean = true,
        maxRangeWindowBytes: Long = 0L,
        isSingleChunkMode: Boolean = false,
        overrideUrl: String? = null,
    ) {
        val resumeStart = task.startByte + task.writtenByThisTask.get()
        val initialEnd = task.endByteRef.get()
        if (initialEnd > 0L && resumeStart > initialEnd) {
            if (persistChunks && task.pendingHelpers.decrementAndGet() <= 0) {
                dao.updateChunkProgress(
                    entity.id, task.dbChunkIndex, task.sharedDbProgress.get(),
                    DownloadStatus.COMPLETED, bound.lane, 0L,
                )
            }
            return
        }

        if (persistChunks) {
            dao.updateChunkProgress(
                entity.id, task.dbChunkIndex, task.sharedDbProgress.get(),
                DownloadStatus.DOWNLOADING, bound.lane, 0L,
            )
        }

        var lastPersist = System.currentTimeMillis()
        var windowBytes = 0L
        var windowStart = System.currentTimeMillis()

        var attempt = 0
        var throttleReconnects = 0
        val maxThrottleReconnects = 2
        var activeWindowBytes = maxRangeWindowBytes
        val isYtCdn = isThrottledCdnUrl(entity.url)
        val forbiddenHeaders = setOf("range", "accept-encoding", "host", "connection", "content-length", "transfer-encoding")
        while (true) {
            attempt++
            val currentStart = task.startByte + task.writtenByThisTask.get()
            val currentEnd = task.endByteRef.get()
            if (currentEnd > 0L && currentStart > currentEnd) break

            val requestEnd = when {
                entity.supportsRanges && activeWindowBytes > 0L && currentEnd > 0L ->
                    minOf(currentEnd, currentStart + activeWindowBytes - 1L)
                entity.supportsRanges && activeWindowBytes > 0L ->
                    currentStart + activeWindowBytes - 1L
                else -> currentEnd
            }

            val reqBuilder = Request.Builder()
                .url(overrideUrl ?: entity.url)
                .header("Accept-Encoding", "identity")
            if (extraHeaders.keys.none { it.equals("User-Agent", true) }) {
                reqBuilder.header("User-Agent", LinkInspector.MOBILE_UA)
            }
            extraHeaders.forEach { (k, v) ->
                if (k.lowercase() !in forbiddenHeaders) {
                    reqBuilder.header(k, v)
                }
            }
            if (!entity.refererUrl.isNullOrBlank() && extraHeaders.keys.none { it.equals("Referer", true) } && !isYtCdn) {
                reqBuilder.header("Referer", entity.refererUrl)
            }
            if (entity.supportsRanges && requestEnd > 0L) {
                reqBuilder.header("Range", "bytes=$currentStart-$requestEnd")
            } else if (entity.supportsRanges) {
                reqBuilder.header("Range", "bytes=$currentStart-")
            }

            val nextActionMs = try {
                bound.client.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code == 429 && attempt <= 3) {
                        val waitSec = resp.header("Retry-After")?.toLongOrNull()?.coerceIn(1L, 8L) ?: (attempt * 2L)
                        return@use waitSec * 1000L
                    }
                    if (resp.code == 429) {
                        throw IllegalStateException("Rate-limited (HTTP 429). Lower chunks to 4–8 and retry.")
                    }
                    if ((resp.code == 400 || resp.code == 416) && activeWindowBytes > 0L && attempt == 1 && task.writtenByThisTask.get() == 0L) {
                        // Server disliked bounded Range window; retry with open-ended Range once
                        activeWindowBytes = 0L
                        return@use -1L
                    }
                    if (resp.code == 416) {
                        return@use 0L
                    }
                    if (!resp.isSuccessful && resp.code != 206) {
                        throw IllegalStateException("Chunk #${task.dbChunkIndex} failed: HTTP ${resp.code}")
                    }
                    // CRITICAL: Never let parallel workers overwrite offset 0 when a server ignores Range and returns 200 OK!
                    if (resp.code != 206 && (!isSingleChunkMode || task.startByte > 0L)) {
                        throw IllegalStateException("Server ignored byte-range header (HTTP ${resp.code})")
                    }
                    val body = resp.body ?: throw IllegalStateException("Empty body for chunk #${task.dbChunkIndex}")
                    val writeBase = if (resp.code == 206) currentStart else 0L
                    if (resp.code != 206 && task.writtenByThisTask.get() > 0L) {
                        val reset = task.writtenByThisTask.getAndSet(0L)
                        totalDownloaded.addAndGet(-reset)
                        task.sharedDbProgress.addAndGet(-reset)
                    }

                    val reqStartMs = System.currentTimeMillis()
                    var bytesThisRequest = 0L
                    var throttleReconnect = false
                    var reachedTaskEnd = false

                    RandomAccessFile(tempFile, "rw").use { raf ->
                        raf.seek(writeBase)
                        body.byteStream().use { input ->
                            val buf = ByteArray(64 * 1024)
                            val writeAcc = ByteArray(128 * 1024)
                            var accLen = 0
                            try {
                                while (true) {
                                    val read = input.read(buf)
                                    if (read == -1) break

                                    // Check dynamically shrunk upper boundary safely so a stealing lane never overlaps!
                                    val allowed = synchronized(task) {
                                        val end = task.endByteRef.get()
                                        if (end <= 0L) {
                                            task.writtenByThisTask.addAndGet(read.toLong())
                                            read
                                        } else {
                                            val curPos = task.startByte + task.writtenByThisTask.get()
                                            val remaining = end - curPos + 1L
                                            if (remaining <= 0L) {
                                                0
                                            } else {
                                                val take = minOf(read.toLong(), remaining).toInt()
                                                task.writtenByThisTask.addAndGet(take.toLong())
                                                take
                                            }
                                        }
                                    }
                                    if (allowed <= 0) {
                                        reachedTaskEnd = true
                                        break
                                    }

                                    if (accLen + allowed > writeAcc.size) {
                                        if (accLen > 0) {
                                            raf.write(writeAcc, 0, accLen)
                                            accLen = 0
                                        }
                                    }
                                    if (allowed >= writeAcc.size) {
                                        raf.write(buf, 0, allowed)
                                    } else {
                                        System.arraycopy(buf, 0, writeAcc, accLen, allowed)
                                        accLen += allowed
                                    }

                                    bytesThisRequest += allowed
                                    windowBytes += allowed
                                    val dbDone = task.sharedDbProgress.addAndGet(allowed.toLong())
                                    totalDownloaded.addAndGet(allowed.toLong())

                                    when (bound.lane) {
                                        NetworkLane.WIFI -> {
                                            tracker.wifiBytesWindow.addAndGet(allowed.toLong())
                                            tracker.totalWifiBytes.addAndGet(allowed.toLong())
                                        }
                                        NetworkLane.CELLULAR -> {
                                            tracker.cellBytesWindow.addAndGet(allowed.toLong())
                                            tracker.totalCellBytes.addAndGet(allowed.toLong())
                                        }
                                        else -> tracker.defaultBytesWindow.addAndGet(allowed.toLong())
                                    }

                                    val now = System.currentTimeMillis()
                                    if (persistChunks && now - lastPersist >= 700L) {
                                        val elapsedSec = ((now - windowStart).coerceAtLeast(1L)) / 1000.0
                                        val chunkSpeed = (windowBytes / elapsedSec).toLong()
                                        dao.updateChunkProgress(
                                            entity.id, task.dbChunkIndex, dbDone,
                                            DownloadStatus.DOWNLOADING, bound.lane, chunkSpeed,
                                        )
                                        lastPersist = now
                                        if (now - windowStart >= 1400L) {
                                            windowBytes = 0L
                                            windowStart = now
                                        }
                                    }

                                    // Exit immediately if we just reached the dynamically shrunk boundary
                                    val hitSplit = synchronized(task) {
                                        val end = task.endByteRef.get()
                                        end > 0L && (task.startByte + task.writtenByThisTask.get()) > end
                                    }
                                    if (hitSplit) {
                                        reachedTaskEnd = true
                                        break
                                    }

                                    // Anti-throttle recovery ONLY for known throttled CDNs (googlevideo.com):
                                    // avoids thrashing TLS sockets on legitimately slow mobile data connections.
                                    if (isYtCdn && entity.supportsRanges && throttleReconnects < maxThrottleReconnects) {
                                        val elapsedMs = now - reqStartMs
                                        val remInWindow = if (requestEnd > 0L) (requestEnd - (currentStart + bytesThisRequest) + 1L) else Long.MAX_VALUE
                                        if (elapsedMs >= 5000L && bytesThisRequest >= 128L * 1024L && remInWindow > 256L * 1024L) {
                                            val avgBps = (bytesThisRequest * 1000L) / elapsedMs
                                            if (avgBps < 80L * 1024L) {
                                                throttleReconnect = true
                                                throttleReconnects++
                                                break
                                            }
                                        }
                                    }
                                }
                            } finally {
                                if (accLen > 0) {
                                    raf.write(writeAcc, 0, accLen)
                                }
                            }
                        }
                    }

                    if (reachedTaskEnd) {
                        0L
                    } else if (bytesThisRequest > 0L) {
                        attempt = 0
                        val moreToFetch = resp.code == 206 && (
                            throttleReconnect ||
                                (activeWindowBytes > 0L && (currentEnd <= 0L || (task.startByte + task.writtenByThisTask.get()) <= currentEnd))
                            )
                        if (moreToFetch) -1L else 0L
                    } else {
                        0L
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: java.io.IOException) {
                if (attempt <= 3 && entity.supportsRanges) {
                    (attempt * 600L)
                } else {
                    throw e
                }
            }
            if (nextActionMs > 0L) {
                delay(nextActionMs)
            } else if (nextActionMs == 0L) {
                break
            }
            // nextActionMs == -1L loops immediately to fetch the next bounded Range window
        }

        val remainingParts = task.pendingHelpers.decrementAndGet()
        if (persistChunks) {
            dao.updateChunkProgress(
                entity.id,
                task.dbChunkIndex,
                task.sharedDbProgress.get(),
                if (remainingParts <= 0) DownloadStatus.COMPLETED else DownloadStatus.DOWNLOADING,
                bound.lane,
                0L,
            )
        }
    }

    private fun readCappedPlaylist(
        client: okhttp3.OkHttpClient,
        url: String,
        referer: String?,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Pair<Int, String> {
        val reqBuilder = Request.Builder().url(url)
        val forbidden = setOf("host", "connection", "content-length", "transfer-encoding", "accept-encoding")
        extraHeaders.forEach { (k, v) ->
            if (k.lowercase() !in forbidden) reqBuilder.header(k, v)
        }
        if (extraHeaders.keys.none { it.equals("User-Agent", true) }) {
            reqBuilder.header("User-Agent", LinkInspector.MOBILE_UA)
        }
        if (!referer.isNullOrBlank() && extraHeaders.keys.none { it.equals("Referer", true) }) {
            reqBuilder.header("Referer", referer)
        }
        return client.newCall(reqBuilder.build()).execute().use { resp ->
            val text = resp.body?.source()?.let { source ->
                source.request(2_000_000L)
                val take = minOf(source.buffer.size, 2_000_000L)
                source.buffer.snapshot(take.toInt()).utf8()
            }.orEmpty()
            resp.code to text
        }
    }

    /**
     * Downloads resolved HLS (.m3u8) video (+ optional separate audio for Reddit v.redd.it, X/Twitter,
     * Twitch, Vimeo, etc.) across BOTH Wi-Fi AND Mobile Data simultaneously, muxes with FFmpeg if needed,
     * and converts audio targets (MP3/FLAC/OGG/M4A/WAV) via finalizeAndSave.
     */
    private suspend fun downloadResolvedHlsDual(
        entity: DownloadEntity,
        resolved: ResolvedMediaStreams,
        clients: List<BoundClient>,
        tracker: LiveSpeedTracker,
        settings: EngineSettings,
        outFormat: OutputFormat,
    ): Boolean {
        val id = entity.id
        val primaryPart = resolved.videoOrPrimary
        val audioPart = resolved.separateAudio
        val videoTemp = File(tempDir, "hls_v_${id}_${System.currentTimeMillis()}.${if (audioPart != null) "ts" else resolved.finalExtension}")
        val audioTemp = if (audioPart != null) File(tempDir, "hls_a_${id}_${System.currentTimeMillis()}.${if (audioPart.isHls) "ts" else audioPart.extension}") else null
        val muxTemp = File(tempDir, "hls_m_${id}_${System.currentTimeMillis()}.${resolved.finalExtension}")
        val dualAllowed = entity.dualNetworkEnabled && settings.dualNetworkEnabled && !settings.wifiOnlyMode
        val totalBytesCounter = AtomicLong(0L)
        val completedSegs = AtomicInteger(0)
        val totalSegsRef = AtomicInteger(0)

        try {
            dao.deleteChunksForDownload(id)
            val visualChunks = ensureSyntheticChunks(id, entity.chunkCount.coerceIn(1, 32))
            val cellCount = AtomicInteger(0)
            val totalDoneSegs = AtomicInteger(0)

            suspend fun fetchHlsPartToFile(
                part: ResolvedStreamPart,
                outFile: File,
                trackUiChunks: Boolean,
            ): Boolean {
                val (code, text) = readCappedPlaylist(clients.first().client, part.url, entity.refererUrl, part.headers)
                if (code >= 400 || !text.contains("#EXTM3U", ignoreCase = true)) return false
                val nested = linkInspector.parseHlsMasterVariants(text, part.url)
                val mediaUrl = if (nested.isNotEmpty()) nested.first().url else part.url
                val finalText = if (nested.isNotEmpty()) {
                    val (nc, nt) = readCappedPlaylist(clients.first().client, mediaUrl, entity.refererUrl, part.headers)
                    if (nc >= 400) return false
                    nt
                } else text
                // Encrypted HLS falls back to yt-dlp for native decryption
                if (finalText.contains("#EXT-X-KEY:METHOD=AES-128", ignoreCase = true) ||
                    finalText.contains("#EXT-X-KEY:METHOD=SAMPLE-AES", ignoreCase = true)
                ) {
                    return false
                }
                val segments = linkInspector.parseHlsSegments(finalText, mediaUrl)
                if (segments.isEmpty()) return false
                if (trackUiChunks) totalSegsRef.set(segments.size)

                val segDir = File(outFile.absolutePath + ".segs").apply { mkdirs() }
                try {
                    val workChannel = Channel<Pair<Int, String>>(Channel.UNLIMITED)
                    segments.forEachIndexed { idx, u -> workChannel.trySend(idx to u) }
                    workChannel.close()

                    val liveClientsRef = AtomicReference(clients)
                    coroutineScope {
                        val watcher = if (dualAllowed && clients.size == 1) {
                            launch(Dispatchers.IO) {
                                while (isActive) {
                                    delay(500L)
                                    val refreshed = networkManager.getActiveClients(dualEnabled = true, wifiOnly = false)
                                    if (refreshed.size >= 2) {
                                        liveClientsRef.set(refreshed)
                                        break
                                    }
                                }
                            }
                        } else null

                        val workerCount = entity.chunkCount.coerceIn(2, minOf(32, segments.size))
                        val forbidden = setOf("host", "connection", "content-length", "transfer-encoding")
                        val workers = (0 until workerCount).map { wIdx ->
                            launch(Dispatchers.IO) {
                                for ((segIdx, segUrl) in workChannel) {
                                    val target = File(segDir, String.format("seg_%06d.ts", segIdx))
                                    val tmp = File(segDir, String.format("seg_%06d.tmp", segIdx))
                                    var attempt = 0
                                    var ok = false
                                    var finalLane = clients.first().lane
                                    while (attempt < 3 && !ok) {
                                        attempt++
                                        val activeList = liveClientsRef.get()
                                        val bound = if (attempt == 1) activeList[wIdx % activeList.size] else activeList.first()
                                        finalLane = bound.lane
                                        var written = 0L
                                        try {
                                            val reqB = Request.Builder().url(segUrl)
                                            part.headers.forEach { (k, v) ->
                                                if (k.lowercase() !in forbidden) reqB.header(k, v)
                                            }
                                            if (part.headers.keys.none { it.equals("User-Agent", true) }) {
                                                reqB.header("User-Agent", LinkInspector.MOBILE_UA)
                                            }
                                            bound.client.newCall(reqB.build()).execute().use { resp ->
                                                if (!resp.isSuccessful) {
                                                    throw java.io.IOException("HLS seg #$segIdx HTTP ${resp.code}")
                                                }
                                                val body = resp.body ?: throw java.io.IOException("Empty HLS seg")
                                                BufferedOutputStream(FileOutputStream(tmp), 64 * 1024).use { out ->
                                                    body.byteStream().use { input ->
                                                        val buf = ByteArray(64 * 1024)
                                                        var r: Int
                                                        while (input.read(buf).also { r = it } != -1) {
                                                            out.write(buf, 0, r)
                                                            val n = r.toLong()
                                                            written += n
                                                            totalBytesCounter.addAndGet(n)
                                                            when (bound.lane) {
                                                                NetworkLane.WIFI -> {
                                                                    tracker.wifiBytesWindow.addAndGet(n)
                                                                    tracker.totalWifiBytes.addAndGet(n)
                                                                }
                                                                NetworkLane.CELLULAR -> {
                                                                    tracker.cellBytesWindow.addAndGet(n)
                                                                    tracker.totalCellBytes.addAndGet(n)
                                                                }
                                                                else -> tracker.defaultBytesWindow.addAndGet(n)
                                                            }
                                                        }
                                                        out.flush()
                                                    }
                                                }
                                            }
                                            ok = true
                                        } catch (e: CancellationException) {
                                            runCatching { tmp.delete() }
                                            throw e
                                        } catch (_: Exception) {
                                            if (written > 0L) totalBytesCounter.addAndGet(-written)
                                            runCatching { tmp.delete() }
                                            if (attempt < 3) delay(350L * attempt)
                                        }
                                    }
                                    if (!ok) throw IllegalStateException("HLS segment #$segIdx failed")
                                    tmp.renameTo(target)
                                    if (trackUiChunks) {
                                        val done = completedSegs.incrementAndGet()
                                        totalDoneSegs.incrementAndGet()
                                        if (finalLane == NetworkLane.CELLULAR) cellCount.incrementAndGet()
                                        val bucketIdx = ((segIdx * visualChunks.size) / segments.size).coerceIn(0, visualChunks.lastIndex)
                                        dao.updateChunkProgress(
                                            id, bucketIdx, done.toLong(), DownloadStatus.DOWNLOADING, finalLane, tracker.lastTotalBps,
                                        )
                                    }
                                }
                            }
                        }
                        workers.forEach { it.join() }
                        watcher?.cancel()
                    }

                    BufferedOutputStream(FileOutputStream(outFile), 128 * 1024).use { out ->
                        val buf = ByteArray(128 * 1024)
                        for (idx in segments.indices) {
                            val segFile = File(segDir, String.format("seg_%06d.ts", idx))
                            if (segFile.exists()) {
                                FileInputStream(segFile).use { input ->
                                    var r: Int
                                    while (input.read(buf).also { r = it } != -1) out.write(buf, 0, r)
                                }
                            }
                        }
                    out.flush()
                    }
                } finally {
                    runCatching { segDir.deleteRecursively() }
                }
                return true
            }

            var videoOk = false
            var audioOk = audioPart == null
            coroutineScope {
                val reporter = launch {
                    while (isActive) {
                        delay(400L)
                        dao.updateProgress(
                            id, DownloadStatus.DOWNLOADING, totalBytesCounter.get(), -1L,
                            tracker.lastTotalBps, tracker.lastWifiBps, tracker.lastCellBps,
                            tracker.totalWifiBytes.get(), tracker.totalCellBytes.get(),
                            completedSegs.get(), totalSegsRef.get(), null,
                        )
                    }
                }
                val vJob = launch(Dispatchers.IO) {
                    videoOk = fetchHlsPartToFile(primaryPart, videoTemp, trackUiChunks = true)
                }
                val aJob = if (audioPart != null && audioTemp != null) {
                    launch(Dispatchers.IO) {
                        audioOk = if (audioPart.isHls) {
                            fetchHlsPartToFile(audioPart, audioTemp, trackUiChunks = false)
                        } else {
                            val probe = probeDirectPart(clients.first().client, audioPart)
                                ?: return@launch
                            fetchAudioSequentialAntiThrottle(audioPart, probe, audioTemp, clients, tracker, totalBytesCounter)
                            audioTemp.exists() && audioTemp.length() > 0L
                        }
                    }
                } else null
                vJob.join()
                aJob?.join()
                reporter.cancel()
            }

            if (!videoOk || !audioOk) {
                runCatching { videoTemp.delete() }
                runCatching { audioTemp?.delete() }
                return false
            }

            val finalFile = if (audioPart != null && audioTemp != null) {
                dao.updateProgress(
                    id, DownloadStatus.ASSEMBLING, totalBytesCounter.get(), totalBytesCounter.get(),
                    0L, 0L, 0L, tracker.totalWifiBytes.get(), tracker.totalCellBytes.get(),
                    totalSegsRef.get(), totalSegsRef.get(), null,
                )
                val muxed = youtubeDLEngine.muxWithFfmpeg(videoTemp, audioTemp, muxTemp)
                runCatching { videoTemp.delete() }
                runCatching { audioTemp.delete() }
                if (!muxed) {
                    runCatching { muxTemp.delete() }
                    return false
                }
                muxTemp
            } else {
                videoTemp
            }

            if (!finalFile.exists() || finalFile.length() == 0L) return false
            dao.markAllChunksCompleted(id)

            val finalExt = resolved.finalExtension
            val finalName = Formatters.replaceExtension(Formatters.sanitizeFileName(entity.fileName, finalExt), finalExt)
            val finalMime = Formatters.guessMimeType(finalName)
            val isAudioTarget = outFormat in setOf(
                OutputFormat.M4A, OutputFormat.AAC, OutputFormat.WAV,
                OutputFormat.MP3, OutputFormat.FLAC, OutputFormat.OGG,
            )
            finalizeAndSave(
                entity = entity.copy(
                    fileName = finalName,
                    mimeType = finalMime,
                    totalBytes = finalFile.length(),
                    downloadedBytes = finalFile.length(),
                    wifiBytesDownloaded = tracker.totalWifiBytes.get(),
                    cellularBytesDownloaded = tracker.totalCellBytes.get(),
                    extractAudioAfter = isAudioTarget && !finalMime.startsWith("audio/"),
                    extractFormat = if (isAudioTarget) outFormat.name else "",
                ),
                sourceFile = finalFile,
                tracker = tracker,
            )
            return true
        } catch (e: CancellationException) {
            runCatching { videoTemp.delete() }
            runCatching { audioTemp?.delete() }
            runCatching { muxTemp.delete() }
            throw e
        } catch (e: Exception) {
            android.util.Log.w("BoltFetch", "downloadResolvedHlsDual failed: ${e.message}")
            runCatching { videoTemp.delete() }
            runCatching { audioTemp?.delete() }
            runCatching { muxTemp.delete() }
            return false
        }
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

        // Auto-unwrap tracker/analytics URLs that contain a real embedded stream URL (e.g. JWPlayer ?mu=...)
        val effectiveUrl = if (Formatters.isAnalyticsOrTrackerUrl(entity.url)) {
            Formatters.extractEmbeddedMediaUrl(entity.url)
                ?: throw IllegalStateException("This link is a player tracking ping (not a video stream). Open the page in Sniffer and play the video once.")
        } else {
            entity.url
        }

        // Fetch media playlist (capped to 2 MB) with HTTP error & #EXTM3U validation
        val (statusCode, playlistText) = readCappedPlaylist(clients.first().client, effectiveUrl, entity.refererUrl)

        if (statusCode >= 400) {
            throw IllegalStateException("HLS playlist returned HTTP $statusCode. Re-open the page in Sniffer to refresh the link.")
        }
        if (!playlistText.contains("#EXTM3U", ignoreCase = true)) {
            throw IllegalStateException("Not a valid HLS playlist (.m3u8). Open the video page in Sniffer and tap play to capture the real stream.")
        }

        val nestedVariants = linkInspector.parseHlsMasterVariants(playlistText, effectiveUrl)
        val mediaPlaylistUrl = if (nestedVariants.isNotEmpty()) nestedVariants.first().url else effectiveUrl
        val finalPlaylistText = if (nestedVariants.isNotEmpty()) {
            val (nestedCode, nestedText) = readCappedPlaylist(clients.first().client, mediaPlaylistUrl, entity.refererUrl)
            if (nestedCode >= 400) throw IllegalStateException("HLS variant playlist returned HTTP $nestedCode.")
            nestedText
        } else playlistText

        // Encrypted HLS (#EXT-X-KEY) requires yt-dlp/FFmpeg decryption so output is playable
        if (finalPlaylistText.contains("#EXT-X-KEY:METHOD=AES-128", ignoreCase = true) ||
            finalPlaylistText.contains("#EXT-X-KEY:METHOD=SAMPLE-AES", ignoreCase = true)
        ) {
            runYtdlpDownload(entity.copy(url = mediaPlaylistUrl), clients, tracker, settings)
            return
        }

        val segments = linkInspector.parseHlsSegments(finalPlaylistText, mediaPlaylistUrl)
        if (segments.isEmpty()) {
            throw IllegalStateException("No downloadable segments found in HLS playlist.")
        }

        val segDir = File(entity.localTempPath + ".segs").apply { if (!exists()) mkdirs() }
        val completedCounter = AtomicInteger(0)
        val totalBytesCounter = AtomicLong(0L)

        // Represent chunks visually using up to 32 bucket chunks in Room
        val bucketCount = minOf(entity.chunkCount.coerceIn(1, 32), segments.size)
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

        val liveClientsRef = AtomicReference(clients)
        val dualAllowed = entity.dualNetworkEnabled && settings.dualNetworkEnabled && !settings.wifiOnlyMode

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

            // Live mid-download dual-network attach for HLS streams when Mobile Data wakes up late
            val boosterWatcher = if (dualAllowed && clients.size == 1) {
                launch(Dispatchers.IO) {
                    while (isActive) {
                        delay(500L)
                        val refreshed = networkManager.getActiveClients(dualEnabled = true, wifiOnly = false)
                        if (refreshed.size >= 2) {
                            liveClientsRef.set(refreshed)
                            break
                        }
                    }
                }
            } else null

            val workerCount = entity.chunkCount.coerceIn(1, minOf(32, segments.size))
            val workers = (0 until workerCount).map { wIdx ->
                launch(Dispatchers.IO) {
                    for ((segIdx, segUrl) in workChannel) {
                        val target = File(segDir, String.format("seg_%06d.ts", segIdx))
                        val tmp = File(segDir, String.format("seg_%06d.tmp", segIdx))
                        val activeList = liveClientsRef.get()
                        var attempt = 0
                        var lastErr: Exception? = null
                        var succeeded = false
                        var finalBound = activeList[wIdx % activeList.size]

                        while (attempt < 3 && !succeeded) {
                            attempt++
                            val bound = if (attempt == 1) {
                                activeList[wIdx % activeList.size]
                            } else {
                                activeList[(wIdx + attempt) % activeList.size]
                            }
                            finalBound = bound
                            var writtenThisAttempt = 0L
                            try {
                                val req = Request.Builder()
                                    .url(segUrl)
                                    .header("User-Agent", LinkInspector.MOBILE_UA)
                                    .apply { if (!entity.refererUrl.isNullOrBlank()) header("Referer", entity.refererUrl) }
                                    .build()
                                bound.client.newCall(req).execute().use { resp ->
                                    if (!resp.isSuccessful) {
                                        if ((resp.code == 429 || resp.code >= 500) && attempt < 3) {
                                            throw java.io.IOException("Transient HTTP ${resp.code}")
                                        }
                                        throw IllegalStateException("Segment #$segIdx failed: HTTP ${resp.code}")
                                    }
                                    val body = resp.body ?: throw java.io.IOException("Empty segment body #$segIdx")
                                    body.byteStream().use { input ->
                                        BufferedOutputStream(FileOutputStream(tmp), 64 * 1024).use { out ->
                                            val buf = ByteArray(64 * 1024)
                                            var read: Int
                                            while (input.read(buf).also { read = it } != -1) {
                                                out.write(buf, 0, read)
                                                val n = read.toLong()
                                                writtenThisAttempt += n
                                                totalBytesCounter.addAndGet(n)
                                                when (bound.lane) {
                                                    NetworkLane.WIFI -> {
                                                        tracker.wifiBytesWindow.addAndGet(n)
                                                        tracker.totalWifiBytes.addAndGet(n)
                                                    }
                                                    NetworkLane.CELLULAR -> {
                                                        tracker.cellBytesWindow.addAndGet(n)
                                                        tracker.totalCellBytes.addAndGet(n)
                                                    }
                                                    else -> tracker.defaultBytesWindow.addAndGet(n)
                                                }
                                            }
                                            out.flush()
                                        }
                                    }
                                }
                                succeeded = true
                            } catch (e: CancellationException) {
                                runCatching { tmp.delete() }
                                throw e
                            } catch (e: Exception) {
                                if (writtenThisAttempt > 0L) {
                                    totalBytesCounter.addAndGet(-writtenThisAttempt)
                                }
                                runCatching { tmp.delete() }
                                lastErr = e
                                if (attempt < 3) delay(450L * attempt)
                            }
                        }

                        if (!succeeded) {
                            throw lastErr ?: IllegalStateException("Segment #$segIdx failed")
                        }
                        tmp.renameTo(target)
                        val done = completedCounter.incrementAndGet()
                        val bucketIdx = (segIdx * bucketCount) / segments.size
                        dao.updateChunkProgress(
                            id, bucketIdx.coerceIn(0, chunks.lastIndex),
                            done.toLong(), DownloadStatus.DOWNLOADING, finalBound.lane, tracker.lastTotalBps,
                        )
                    }
                }
            }
            workers.forEach { it.join() }
            boosterWatcher?.cancel()
            reporter.cancel()
        }

        // Assemble segments sequentially into single output file with 128 KB buffered I/O
        dao.updateProgress(
            id, DownloadStatus.ASSEMBLING, totalBytesCounter.get(), totalBytesCounter.get(),
            0L, 0L, 0L, tracker.totalWifiBytes.get(), tracker.totalCellBytes.get(),
            segments.size, segments.size, null,
        )
        val mergedFile = File(entity.localTempPath)
        BufferedOutputStream(FileOutputStream(mergedFile), 128 * 1024).use { out ->
            val buf = ByteArray(128 * 1024)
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
        dao.markAllChunksCompleted(id)
        finalizeAndSave(entity.copy(totalBytes = mergedFile.length()), mergedFile, tracker)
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
            val targetFmt = runCatching { OutputFormat.valueOf(entity.extractFormat) }.getOrDefault(OutputFormat.M4A)
            val ext = targetFmt.extension.ifBlank { "m4a" }
            val audioFile = File(tempDir, "audio_${entity.id}.$ext")
            val ok = when (targetFmt) {
                OutputFormat.WAV -> OnDeviceAudioExtractor.extractToWav(context, null, sourceFile, audioFile) ||
                    youtubeDLEngine.convertAudioWithFfmpeg(sourceFile, audioFile, targetFmt)
                OutputFormat.M4A -> OnDeviceAudioExtractor.extractToM4a(context, null, sourceFile, audioFile) ||
                    youtubeDLEngine.convertAudioWithFfmpeg(sourceFile, audioFile, targetFmt)
                OutputFormat.AAC, OutputFormat.MP3, OutputFormat.FLAC, OutputFormat.OGG ->
                    youtubeDLEngine.convertAudioWithFfmpeg(sourceFile, audioFile, targetFmt)
                else -> OnDeviceAudioExtractor.extractToM4a(context, null, sourceFile, audioFile)
            }
            if (ok) {
                finalFile = audioFile
                finalName = Formatters.replaceExtension(entity.fileName, ext)
                finalMime = Formatters.guessMimeType(finalName)
                runCatching { sourceFile.delete() }
            }
        }

        val finalSize = finalFile.length()
        val saved = MediaStoreSaver.saveCompletedFile(context, finalFile, finalName, finalMime)
        runCatching { finalFile.delete() }
        val resolvedSize = finalSize.takeIf { it > 0L }
            ?: entity.totalBytes.takeIf { it > 0L }
            ?: entity.downloadedBytes

        dao.updateProgress(
            id = entity.id,
            status = DownloadStatus.ASSEMBLING,
            downloadedBytes = resolvedSize,
            totalBytes = resolvedSize,
            speed = 0L,
            wifiSpeed = 0L,
            cellularSpeed = 0L,
            wifiBytes = tracker.totalWifiBytes.get(),
            cellularBytes = tracker.totalCellBytes.get(),
            completedSegments = entity.completedSegments,
            totalSegments = entity.totalSegments,
            errorMessage = null,
        )

        dao.markCompleted(
            id = entity.id,
            status = DownloadStatus.COMPLETED,
            savedUri = saved.uriString,
            savedDisplayPath = saved.displayPath,
            mimeType = finalMime,
            mediaKind = Formatters.classifyMediaKind(finalMime, saved.finalFileName),
            totalBytes = resolvedSize,
            downloadedBytes = resolvedSize,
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
