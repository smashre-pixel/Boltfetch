package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.BoltFetchApp
import com.example.data.ChunkEntity
import com.example.data.DownloadEntity
import com.example.data.EngineSettings
import com.example.data.InspectedLink
import com.example.data.MediaVariant
import com.example.data.NetworkStatus
import com.example.data.OutputFormat
import com.example.data.SniffedMedia
import com.example.data.SourceKind
import com.example.data.SpeedSample
import com.example.engine.MediaStoreSaver
import com.example.engine.TorrentLiveStats
import com.example.ui.theme.ThemeMode
import com.example.util.Formatters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class AppTab { QUEUE, BROWSER, FILES, SETTINGS }

enum class QueueFilter(val label: String) {
    ALL("All"),
    ACTIVE("Active"),
    PAUSED("Paused"),
    DONE("Done"),
}

sealed interface LinkInspectUiState {
    data object Idle : LinkInspectUiState
    data class Loading(val url: String) : LinkInspectUiState
    data class Ready(val info: InspectedLink) : LinkInspectUiState
    data class Error(val url: String, val message: String) : LinkInspectUiState
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as BoltFetchApp
    private val dao = app.database.downloadDao()
    private val engine = app.downloadEngine
    private val inspector = app.linkInspector
    private val settingsRepo = app.settingsRepository
    private val networkManager = app.networkManager

    val downloads: StateFlow<List<DownloadEntity>> = dao.observeAllDownloads()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val chunksByDownload: StateFlow<Map<Long, List<ChunkEntity>>> = dao.observeAllChunks()
        .map { list -> list.groupBy { it.downloadId } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    val settings: StateFlow<EngineSettings> = settingsRepo.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), EngineSettings())

    val networkStatus: StateFlow<NetworkStatus> = networkManager.networkStatus
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), NetworkStatus())

    val speedHistories: StateFlow<Map<Long, List<SpeedSample>>> = engine.speedHistories

    val torrentLiveStats: StateFlow<Map<Long, TorrentLiveStats>> = engine.torrentLiveStats

    private val _selectedTab = MutableStateFlow(AppTab.QUEUE)
    val selectedTab: StateFlow<AppTab> = _selectedTab.asStateFlow()

    private val _queueFilter = MutableStateFlow(QueueFilter.ALL)
    val queueFilter: StateFlow<QueueFilter> = _queueFilter.asStateFlow()

    private val _inspectedDownloadId = MutableStateFlow<Long?>(null)
    val inspectedDownloadId: StateFlow<Long?> = _inspectedDownloadId.asStateFlow()

    private val _showLinkSheet = MutableStateFlow(false)
    val showLinkSheet: StateFlow<Boolean> = _showLinkSheet.asStateFlow()

    private val _linkInput = MutableStateFlow("")
    val linkInput: StateFlow<String> = _linkInput.asStateFlow()

    private val _inspectState = MutableStateFlow<LinkInspectUiState>(LinkInspectUiState.Idle)
    val inspectState: StateFlow<LinkInspectUiState> = _inspectState.asStateFlow()

    private val _clipboardCandidate = MutableStateFlow<String?>(null)
    val clipboardCandidate: StateFlow<String?> = _clipboardCandidate.asStateFlow()
    private var lastDismissedClipboard: String? = null

    private val _browserTargetUrl = MutableStateFlow<String?>(null)
    val browserTargetUrl: StateFlow<String?> = _browserTargetUrl.asStateFlow()

    private val _sniffedMedia = MutableStateFlow<List<SniffedMedia>>(emptyList())
    val sniffedMedia: StateFlow<List<SniffedMedia>> = _sniffedMedia.asStateFlow()

    private val _extractingId = MutableStateFlow<Long?>(null)
    val extractingId: StateFlow<Long?> = _extractingId.asStateFlow()

    private val _ytdlpVersion = MutableStateFlow("Bundled")
    val ytdlpVersion: StateFlow<String> = _ytdlpVersion.asStateFlow()

    private val _isUpdatingYtdlp = MutableStateFlow(false)
    val isUpdatingYtdlp: StateFlow<Boolean> = _isUpdatingYtdlp.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    init {
        viewModelScope.launch {
            _ytdlpVersion.value = app.youtubeDLEngine.getVersion()
        }
    }

    fun updateYtdlpEngine() {
        if (_isUpdatingYtdlp.value) return
        _isUpdatingYtdlp.value = true
        viewModelScope.launch {
            val res = app.youtubeDLEngine.updateEngine()
            _isUpdatingYtdlp.value = false
            res.fold(
                onSuccess = { msg ->
                    _ytdlpVersion.value = app.youtubeDLEngine.getVersion()
                    _messages.tryEmit(msg)
                },
                onFailure = { err ->
                    _messages.tryEmit(err.message ?: "Failed to update yt-dlp")
                },
            )
        }
    }

    fun selectTab(tab: AppTab) {
        _selectedTab.value = tab
        if (tab != AppTab.QUEUE) {
            _inspectedDownloadId.value = null
        }
    }

    fun setQueueFilter(filter: QueueFilter) {
        _queueFilter.value = filter
    }

    fun openInspector(downloadId: Long) {
        _inspectedDownloadId.value = downloadId
    }

    fun closeInspector() {
        _inspectedDownloadId.value = null
    }

    fun openAddLinkSheet(prefillUrl: String? = null, autoInspect: Boolean = false) {
        if (!prefillUrl.isNullOrBlank()) {
            _linkInput.value = prefillUrl
        }
        _showLinkSheet.value = true
        if (autoInspect && !prefillUrl.isNullOrBlank()) {
            inspectLink(prefillUrl)
        }
    }

    fun dismissAddLinkSheet() {
        _showLinkSheet.value = false
        _inspectState.value = LinkInspectUiState.Idle
    }

    fun updateLinkInput(value: String) {
        _linkInput.value = value
    }

    fun inspectLink(rawUrl: String = _linkInput.value) {
        val clean = Formatters.extractFirstUrl(rawUrl)
        if (clean == null) {
            _inspectState.value = LinkInspectUiState.Error(rawUrl, "Please enter a valid http://, https://, or magnet: link.")
            return
        }
        _linkInput.value = clean
        _inspectState.value = LinkInspectUiState.Loading(clean)
        viewModelScope.launch {
            val result = inspector.inspect(clean)
            result.fold(
                onSuccess = { info -> _inspectState.value = LinkInspectUiState.Ready(info) },
                onFailure = { err ->
                    _inspectState.value = LinkInspectUiState.Error(
                        clean,
                        err.message ?: "Could not inspect this link. Try opening it in the Sniffer tab.",
                    )
                },
            )
        }
    }

    fun openUrlInSniffer(url: String) {
        _showLinkSheet.value = false
        _browserTargetUrl.value = url
        _selectedTab.value = AppTab.BROWSER
        _inspectedDownloadId.value = null
    }

    fun consumeBrowserTargetUrl() {
        _browserTargetUrl.value = null
    }

    fun registerSniffedMedia(media: SniffedMedia) {
        _sniffedMedia.update { current ->
            if (current.any { it.url == media.url }) current
            else (listOf(media) + current).take(40)
        }
    }

    fun clearSniffedMedia() {
        _sniffedMedia.value = emptyList()
    }

    fun startFromInspected(
        info: InspectedLink,
        selectedVariant: MediaVariant?,
        outputFormat: OutputFormat,
        customFileName: String,
        chunkCount: Int,
        dualNetwork: Boolean,
    ) {
        val targetUrl = selectedVariant?.url ?: info.resolvedUrl
        val targetMime = selectedVariant?.mimeType ?: info.mimeType
        val targetSource = selectedVariant?.sourceKind ?: info.sourceKind
        val resolutionLabel = selectedVariant?.label ?: "Source"
        val sizeBytes = selectedVariant?.estimatedSizeBytes?.takeIf { it > 0L } ?: info.totalBytes
        val nameToUse = customFileName.ifBlank { info.fileName }

        _showLinkSheet.value = false
        _inspectState.value = LinkInspectUiState.Idle
        _selectedTab.value = AppTab.QUEUE
        _inspectedDownloadId.value = null

        viewModelScope.launch {
            engine.enqueueDownload(
                url = targetUrl,
                fileName = nameToUse,
                mimeType = targetMime,
                sourceKind = targetSource,
                resolutionLabel = resolutionLabel,
                outputFormat = outputFormat,
                totalBytes = sizeBytes,
                supportsRanges = info.supportsRanges || targetSource == SourceKind.HLS_STREAM,
                chunkCount = chunkCount,
                dualNetworkEnabled = dualNetwork,
                formatSelector = selectedVariant?.formatSelector.orEmpty(),
                refererUrl = info.refererUrl,
                thumbnailUrl = info.thumbnailUrl,
                eTag = info.eTag,
                startImmediately = true,
            )
            _messages.tryEmit(
                when (targetSource) {
                    SourceKind.TORRENT -> "Added torrent • aria2c DHT/PEX"
                    SourceKind.YTDLP -> "Added to queue • yt-dlp + FFmpeg"
                    else -> "Added to queue • $chunkCount chunks"
                }
            )
        }
    }

    fun startQuickDownload(url: String, customName: String = "") {
        val clean = Formatters.extractFirstUrl(url) ?: return
        if (Formatters.isSocialHost(clean) && !Formatters.isMediaStreamUrl(clean)) {
            _linkInput.value = clean
            _showLinkSheet.value = true
            inspectLink(clean)
            _messages.tryEmit("Inspecting ${Formatters.extractHostLabel(clean)} link first...")
            return
        }
        val s = settings.value
        val isTorrent = Formatters.isTorrentUrl(clean)
        val fallbackName = customName.ifBlank {
            when {
                Formatters.isMagnetUrl(clean) -> Formatters.sanitizeFileName(
                    Formatters.extractMagnetDisplayName(clean),
                    fallbackExt = "",
                )
                else -> {
                    val seg = android.net.Uri.parse(clean).lastPathSegment.orEmpty()
                    Formatters.sanitizeFileName(
                        seg,
                        fallbackExt = if (clean.contains(".m3u8")) "ts" else "mp4",
                    )
                }
            }
        }
        val sourceKind = when {
            isTorrent -> SourceKind.TORRENT
            clean.contains(".m3u8", ignoreCase = true) -> SourceKind.HLS_STREAM
            else -> SourceKind.DIRECT
        }
        _selectedTab.value = AppTab.QUEUE
        _showLinkSheet.value = false
        viewModelScope.launch {
            engine.enqueueDownload(
                url = clean,
                fileName = fallbackName,
                mimeType = if (isTorrent) "application/x-bittorrent" else Formatters.guessMimeType(fallbackName),
                sourceKind = sourceKind,
                resolutionLabel = if (isTorrent) "Torrent" else "Source",
                outputFormat = OutputFormat.ORIGINAL,
                totalBytes = -1L,
                supportsRanges = true,
                chunkCount = s.defaultChunkCount,
                dualNetworkEnabled = s.dualNetworkEnabled,
                startImmediately = true,
            )
            _messages.tryEmit(if (isTorrent) "Started torrent download" else "Started chunked download")
        }
    }

    fun onClipboardDetected(text: String?) {
        if (!settings.value.clipboardMonitor) return
        val url = Formatters.extractFirstUrl(text) ?: return
        if (url != lastDismissedClipboard) {
            _clipboardCandidate.value = url
        }
    }

    fun dismissClipboardCandidate() {
        lastDismissedClipboard = _clipboardCandidate.value
        _clipboardCandidate.value = null
    }

    fun pauseDownload(id: Long) = engine.pauseDownload(id)
    fun resumeDownload(id: Long) = engine.startDownload(id)
    fun pauseAll() = engine.pauseAll()
    fun resumeAll() = engine.resumeAll()

    fun deleteDownload(id: Long, deleteFile: Boolean = false) {
        if (_inspectedDownloadId.value == id) _inspectedDownloadId.value = null
        engine.deleteDownload(id, deleteFile)
        _messages.tryEmit(if (deleteFile) "Deleted task and file" else "Removed from queue")
    }

    fun updateTaskChunkCount(id: Long, count: Int) {
        engine.updateChunkCountForPaused(id, count)
        _messages.tryEmit("Chunks set to $count")
    }

    fun openFile(entity: DownloadEntity) {
        val uri = entity.savedUri ?: run {
            _messages.tryEmit("File is not finished yet.")
            return
        }
        val ok = MediaStoreSaver.openFile(app, uri, entity.mimeType)
        if (!ok) _messages.tryEmit("No app found to open this file type.")
    }

    fun shareFile(entity: DownloadEntity) {
        val uri = entity.savedUri ?: return
        val ok = MediaStoreSaver.shareFile(app, uri, entity.mimeType, entity.fileName)
        if (!ok) _messages.tryEmit("Unable to share this file.")
    }

    fun extractAudio(entity: DownloadEntity, targetExt: String) {
        if (_extractingId.value != null) return
        _extractingId.value = entity.id
        viewModelScope.launch(Dispatchers.IO) {
            val result = engine.extractAudioFromCompleted(entity, targetExt)
            _extractingId.value = null
            result.fold(
                onSuccess = { path -> _messages.tryEmit("Saved audio to $path") },
                onFailure = { err -> _messages.tryEmit(err.message ?: "Audio extraction failed") },
            )
        }
    }

    fun setDualNetworkEnabled(enabled: Boolean) {
        if (enabled) networkManager.rebindNetworks()
        viewModelScope.launch { settingsRepo.setDualNetworkEnabled(enabled) }
    }

    fun setWifiOnlyMode(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setWifiOnlyMode(enabled) }
    }

    fun setDefaultChunkCount(count: Int) {
        viewModelScope.launch { settingsRepo.setDefaultChunkCount(count) }
    }

    fun setMaxConcurrentDownloads(count: Int) {
        viewModelScope.launch { settingsRepo.setMaxConcurrentDownloads(count) }
    }

    fun setClipboardMonitor(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setClipboardMonitor(enabled) }
    }

    fun setCellularWarnMb(mb: Int) {
        viewModelScope.launch { settingsRepo.setCellularWarnMb(mb) }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { settingsRepo.setThemeMode(mode) }
    }
}
