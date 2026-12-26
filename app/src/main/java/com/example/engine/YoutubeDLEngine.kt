package com.example.engine

import android.content.Context
import android.webkit.CookieManager
import com.example.data.InspectedLink
import com.example.data.MediaKind
import com.example.data.MediaVariant
import com.example.data.OutputFormat
import com.example.data.SourceKind
import com.example.util.Formatters
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.mapper.VideoFormat
import com.yausername.youtubedl_android.mapper.VideoInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

data class YtdlpProgress(
    val percent: Float,
    val speedBytesPerSec: Long,
    val totalBytes: Long,
    val etaSeconds: Long,
    val statusLine: String,
)

data class YtdlpDownloadResult(
    val outputFile: File,
    val finalFileName: String,
    val mimeType: String,
    val sizeBytes: Long,
)

class YoutubeDLEngine(private val context: Context) {

    private val initMutex = Mutex()
    @Volatile private var initialized = false
    @Volatile private var attemptedAutoUpdate = false
    private val workRoot = File(context.filesDir, "ytdlp_work").apply { if (!exists()) mkdirs() }

    suspend fun ensureInitialized(): Boolean = withContext(Dispatchers.IO) {
        if (initialized) return@withContext true
        initMutex.withLock {
            if (initialized) return@withLock true
            try {
                YoutubeDL.getInstance().init(context)
                runCatching { FFmpeg.getInstance().init(context) }
                initialized = true
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    suspend fun updateEngine(useNightly: Boolean = false): Result<String> = withContext(Dispatchers.IO) {
        if (!ensureInitialized()) {
            return@withContext Result.failure(IllegalStateException("Extractor engine could not initialize on this device."))
        }
        runCatching {
            val channel = if (useNightly) YoutubeDL.UpdateChannel.NIGHTLY else YoutubeDL.UpdateChannel.STABLE
            val status = YoutubeDL.getInstance().updateYoutubeDL(context, channel)
            val version = runCatching { YoutubeDL.getInstance().version(context) }.getOrNull().orEmpty()
            when (status) {
                YoutubeDL.UpdateStatus.DONE -> "Updated yt-dlp successfully${if (version.isNotBlank()) " ($version)" else ""}"
                YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "yt-dlp is already up to date${if (version.isNotBlank()) " ($version)" else ""}"
                else -> "Update check completed."
            }
        }
    }

    suspend fun getVersion(): String = withContext(Dispatchers.IO) {
        if (!ensureInitialized()) return@withContext "Initializing..."
        runCatching { YoutubeDL.getInstance().version(context) ?: "Bundled" }.getOrDefault("Bundled")
    }

    suspend fun inspect(url: String): Result<InspectedLink> = withContext(Dispatchers.IO) {
        if (!ensureInitialized()) {
            return@withContext Result.failure(IllegalStateException("yt-dlp engine failed to initialize."))
        }
        val clientStrategies = listOf(
            null,
            "youtube:player_client=android",
            "youtube:player_client=web_embedded,web,tv",
        )
        var lastError: Exception? = null
        for (clientArg in clientStrategies) {
            try {
                val request = YoutubeDLRequest(url).apply {
                    addOption("--no-playlist")
                    addOption("--no-warnings")
                    addOption("--no-check-certificates")
                    addOption("--geo-bypass")
                    addOption("--force-ipv4")
                    addOption("--socket-timeout", "20")
                    addOption("--retries", "4")
                    if (clientArg != null) addOption("--extractor-args", clientArg)
                    applyBrowserCookiesIfPresent(this, url)
                }
                val info: VideoInfo = YoutubeDL.getInstance().getInfo(request)
                val hostLabel = info.extractor?.takeIf { it.isNotBlank() }
                    ?.replaceFirstChar { it.uppercase(Locale.US) }
                    ?: Formatters.extractHostLabel(url)

                val rawTitle = info.title?.takeIf { it.isNotBlank() } ?: "$hostLabel Video"
                val ext = info.ext?.takeIf { it.isNotBlank() } ?: "mp4"
                val fileName = Formatters.sanitizeFileName(rawTitle, fallbackExt = ext)

                val variants = buildSmartVariants(url, info)
                val durationLabel = if (info.duration > 0) formatDuration(info.duration.toLong()) else ""
                val uploader = info.uploader?.takeIf { it.isNotBlank() }.orEmpty()
                val noticeParts = mutableListOf("Powered by yt-dlp + FFmpeg")
                if (durationLabel.isNotBlank()) noticeParts.add(durationLabel)
                if (uploader.isNotBlank()) noticeParts.add(uploader)
                if (variants.size > 1) noticeParts.add("${variants.size} quality options")

                return@withContext Result.success(
                    InspectedLink(
                        originalUrl = url,
                        resolvedUrl = url,
                        title = rawTitle,
                        fileName = fileName,
                        mimeType = Formatters.guessMimeType("file.$ext"),
                        mediaKind = MediaKind.VIDEO,
                        sourceKind = SourceKind.YTDLP,
                        totalBytes = variants.firstOrNull()?.estimatedSizeBytes ?: -1L,
                        supportsRanges = true,
                        thumbnailUrl = info.thumbnail?.takeIf { it.isNotBlank() },
                        hostLabel = hostLabel,
                        variants = variants,
                        refererUrl = url,
                        notice = noticeParts.joinToString(" • "),
                    )
                )
            } catch (e: Exception) {
                lastError = e
                val msg = e.message.orEmpty()
                if (msg.contains("Unsupported URL", ignoreCase = true) ||
                    msg.contains("Private video", ignoreCase = true)
                ) {
                    break
                }
            }
        }
        Result.failure(IllegalStateException(cleanYtdlpError(lastError?.message)))
    }

    suspend fun executeDownload(
        processId: String,
        url: String,
        desiredFileName: String,
        formatSelector: String,
        outputFormat: OutputFormat,
        chunkCount: Int,
        onProgress: (YtdlpProgress) -> Unit,
    ): Result<YtdlpDownloadResult> = withContext(Dispatchers.IO) {
        if (!ensureInitialized()) {
            return@withContext Result.failure(IllegalStateException("yt-dlp engine failed to initialize."))
        }

        val isAudioTarget = outputFormat in setOf(
            OutputFormat.MP3,
            OutputFormat.M4A,
            OutputFormat.AAC,
            OutputFormat.WAV,
            OutputFormat.FLAC,
            OutputFormat.OGG,
        )

        val progressiveFallback = if (isAudioTarget) {
            "bestaudio/best"
        } else {
            val hMatch = Regex("""height<=(\d+)""").find(formatSelector)?.groupValues?.get(1)
            if (hMatch != null) "best[height<=$hMatch]/best" else "best"
        }

        data class Strategy(
            val clientArg: String?,
            val selector: String,
            val clearCache: Boolean,
            val fragments: Int,
            val autoUpdateFirst: Boolean = false,
        )

        val safeFragments = chunkCount.coerceIn(1, 4) // Keep fragment concurrency modest on YouTube to prevent HTTP 403
        val strategies = listOf(
            Strategy("youtube:player_client=android", formatSelector.ifBlank { "bestvideo+bestaudio/best" }, false, safeFragments),
            Strategy("youtube:player_client=web_embedded,web,tv", progressiveFallback, true, 1),
            Strategy("youtube:player_client=android,ios", progressiveFallback, true, 1, autoUpdateFirst = true),
        )

        var lastError: Exception? = null

        for ((idx, strategy) in strategies.withIndex()) {
            if (strategy.autoUpdateFirst && !attemptedAutoUpdate) {
                attemptedAutoUpdate = true
                onProgress(YtdlpProgress(0f, 0L, -1L, -1L, "Updating yt-dlp extractor..."))
                runCatching { YoutubeDL.getInstance().updateYoutubeDL(context, YoutubeDL.UpdateChannel.STABLE) }
            }

            val taskDir = File(workRoot, "task_${processId}_${idx}_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                // ALWAYS use safe ASCII temp filename inside taskDir so Bengali/Arabic/Emoji titles never break yt-dlp/ffmpeg
                val request = YoutubeDLRequest(url).apply {
                    addOption("--no-playlist")
                    addOption("--no-mtime")
                    addOption("--no-warnings")
                    addOption("--no-check-certificates")
                    addOption("--geo-bypass")
                    addOption("--force-ipv4")
                    addOption("--newline")
                    if (strategy.clearCache) addOption("--rm-cache-dir")
                    if (strategy.clientArg != null) addOption("--extractor-args", strategy.clientArg)
                    addOption("--concurrent-fragments", strategy.fragments.toString())
                    addOption("--retries", "12")
                    addOption("--fragment-retries", "12")
                    addOption("--file-access-retries", "5")
                    addOption("-o", "${taskDir.absolutePath}/media.%(ext)s")
                    applyBrowserCookiesIfPresent(this, url)

                    if (isAudioTarget) {
                        val audioExt = when (outputFormat) {
                            OutputFormat.MP3 -> "mp3"
                            OutputFormat.M4A -> "m4a"
                            OutputFormat.AAC -> "aac"
                            OutputFormat.WAV -> "wav"
                            OutputFormat.FLAC -> "flac"
                            OutputFormat.OGG -> "vorbis"
                            else -> "m4a"
                        }
                        addOption("-f", strategy.selector.ifBlank { "bestaudio/best" })
                        addOption("-x")
                        addOption("--audio-format", audioExt)
                        addOption("--audio-quality", "0")
                    } else {
                        addOption("-f", strategy.selector)
                        val mergeExt = when (outputFormat) {
                            OutputFormat.MP4 -> "mp4"
                            OutputFormat.MKV -> "mkv"
                            OutputFormat.WEBM -> "webm"
                            else -> "mp4"
                        }
                        addOption("--merge-output-format", mergeExt)
                    }
                }

                var lastTotalBytes = -1L
                YoutubeDL.getInstance().execute(request, processId) { progress, etaInSeconds, line ->
                    val speed = parseSpeedBytesPerSec(line)
                    val parsedTotal = parseTotalBytes(line)
                    if (parsedTotal > 0L) lastTotalBytes = parsedTotal
                    onProgress(
                        YtdlpProgress(
                            percent = progress.coerceIn(0f, 100f),
                            speedBytesPerSec = speed,
                            totalBytes = lastTotalBytes,
                            etaSeconds = etaInSeconds,
                            statusLine = line,
                        )
                    )
                }

                val outputFile = taskDir.listFiles()
                    ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") && !it.name.endsWith(".temp") && it.length() > 0L }
                    ?.maxByOrNull { it.length() }
                    ?: throw IllegalStateException("Download finished without producing a media file.")

                val actualExt = outputFile.extension.ifBlank { if (isAudioTarget) "m4a" else "mp4" }
                val finalName = Formatters.replaceExtension(
                    Formatters.sanitizeFileName(desiredFileName, fallbackExt = actualExt),
                    actualExt,
                )
                val mime = Formatters.guessMimeType(finalName)
                return@withContext Result.success(
                    YtdlpDownloadResult(
                        outputFile = outputFile,
                        finalFileName = finalName,
                        mimeType = mime,
                        sizeBytes = outputFile.length(),
                    )
                )
            } catch (e: Exception) {
                lastError = e
                runCatching { taskDir.deleteRecursively() }
                val msg = e.message.orEmpty()
                val shouldRetry = msg.contains("403", ignoreCase = true) ||
                    msg.contains("429", ignoreCase = true) ||
                    msg.contains("unable to download video data", ignoreCase = true) ||
                    msg.contains("fragment", ignoreCase = true) ||
                    msg.contains("requested format", ignoreCase = true)
                if (!shouldRetry) break
            }
        }
        Result.failure(IllegalStateException(cleanYtdlpError(lastError?.message)))
    }

    fun cancel(processId: String) {
        runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
    }

    fun cleanupTaskFile(file: File) {
        runCatching { file.parentFile?.deleteRecursively() }
    }

    private fun buildSmartVariants(url: String, info: VideoInfo): List<MediaVariant> {
        val formats: List<VideoFormat> = info.formats.orEmpty()
        val variants = mutableListOf<MediaVariant>()

        val heights = formats
            .filter { it.height > 0 && it.vcodec != "none" }
            .map { it.height }
            .distinct()
            .sortedDescending()

        val bestAudio = formats
            .filter { it.acodec != "none" && (it.vcodec == "none" || it.vcodec.isNullOrBlank()) }
            .maxByOrNull { maxOf(it.fileSize, it.fileSizeApproximate) }
        val bestAudioSize = bestAudio?.let { maxOf(it.fileSize, it.fileSizeApproximate) }?.takeIf { it > 0L } ?: 0L

        for (h in heights) {
            val bestAtHeight = formats
                .filter { it.height == h && it.vcodec != "none" }
                .maxByOrNull { maxOf(it.fileSize, it.fileSizeApproximate) }
            val vSize = bestAtHeight?.let { maxOf(it.fileSize, it.fileSizeApproximate) }?.takeIf { it > 0L } ?: -1L
            val estTotal = if (vSize > 0L) {
                if (bestAtHeight?.acodec == "none") vSize + bestAudioSize else vSize
            } else -1L
            val label = when {
                h >= 4320 -> "8K ${h}p"
                h >= 2160 -> "4K ${h}p"
                h >= 1440 -> "2K ${h}p"
                else -> "${h}p"
            }
            val fpsNote = bestAtHeight?.fps?.takeIf { it >= 50 }?.let { " ${it}fps" }.orEmpty()
            val selector = "bestvideo[height<=$h]+bestaudio/best[height<=$h]/best"
            variants.add(
                MediaVariant(
                    id = "yt_h_$h",
                    url = url,
                    label = "$label$fpsNote",
                    width = bestAtHeight?.width ?: 0,
                    height = h,
                    mimeType = "video/mp4",
                    isAudioOnly = false,
                    sourceKind = SourceKind.YTDLP,
                    estimatedSizeBytes = estTotal,
                    formatSelector = selector,
                )
            )
        }

        if (variants.isEmpty()) {
            variants.add(
                MediaVariant(
                    id = "yt_best",
                    url = url,
                    label = "Best Quality",
                    mimeType = "video/mp4",
                    sourceKind = SourceKind.YTDLP,
                    estimatedSizeBytes = maxOf(info.fileSize, info.fileSizeApproximate).takeIf { it > 0L } ?: -1L,
                    formatSelector = "bestvideo+bestaudio/best",
                )
            )
        }

        variants.add(
            MediaVariant(
                id = "yt_best_audio",
                url = url,
                label = "Best Audio",
                mimeType = "audio/mp4",
                isAudioOnly = true,
                sourceKind = SourceKind.YTDLP,
                estimatedSizeBytes = if (bestAudioSize > 0L) bestAudioSize else -1L,
                formatSelector = "bestaudio/best",
            )
        )

        return variants
    }

    private fun applyBrowserCookiesIfPresent(request: YoutubeDLRequest, url: String) {
        val cookie = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
        if (!cookie.isNullOrBlank()) {
            request.addOption("--add-header", "Cookie:$cookie")
        }
    }

    private fun parseSpeedBytesPerSec(line: String): Long {
        val m = Regex("""at\s+([\d.]+)\s*(KiB|MiB|GiB|KB|MB|GB|B)/s""", RegexOption.IGNORE_CASE).find(line)
            ?: return 0L
        val value = m.groupValues[1].toDoubleOrNull() ?: return 0L
        val mult = when (m.groupValues[2].lowercase(Locale.US)) {
            "gib" -> 1024.0 * 1024.0 * 1024.0
            "mib" -> 1024.0 * 1024.0
            "kib" -> 1024.0
            "gb" -> 1000.0 * 1000.0 * 1000.0
            "mb" -> 1000.0 * 1000.0
            "kb" -> 1000.0
            else -> 1.0
        }
        return (value * mult).toLong()
    }

    private fun parseTotalBytes(line: String): Long {
        val m = Regex("""of\s+~?\s*([\d.]+)\s*(KiB|MiB|GiB|KB|MB|GB|B)""", RegexOption.IGNORE_CASE).find(line)
            ?: return -1L
        val value = m.groupValues[1].toDoubleOrNull() ?: return -1L
        val mult = when (m.groupValues[2].lowercase(Locale.US)) {
            "gib" -> 1024.0 * 1024.0 * 1024.0
            "mib" -> 1024.0 * 1024.0
            "kib" -> 1024.0
            "gb" -> 1000.0 * 1000.0 * 1000.0
            "mb" -> 1000.0 * 1000.0
            "kb" -> 1000.0
            else -> 1.0
        }
        return (value * mult).toLong()
    }

    private fun formatDuration(totalSec: Long): String {
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%d:%02d", m, s)
    }

    private fun cleanYtdlpError(raw: String?): String {
        val msg = raw.orEmpty().trim()
        return when {
            msg.contains("Sign in to confirm", ignoreCase = true) ->
                "Sign-in required. Log in inside the Sniffer tab first, then retry."
            msg.contains("HTTP Error 403", ignoreCase = true) || msg.contains("unable to download video data", ignoreCase = true) ->
                "Blocked by server (HTTP 403). Tap 'Update yt-dlp Engine' in Engine tab, or open in Sniffer."
            msg.contains("HTTP Error 429", ignoreCase = true) ->
                "Rate-limited (HTTP 429). Wait a moment or tap 'Update yt-dlp Engine' in Engine tab."
            msg.contains("Private video", ignoreCase = true) ->
                "This video is private or requires login."
            msg.contains("Unsupported URL", ignoreCase = true) ->
                "Unsupported link — open it in the Sniffer tab to capture the stream."
            msg.contains("Video unavailable", ignoreCase = true) ->
                "Video is unavailable or region-locked."
            msg.isNotBlank() -> msg.lines().lastOrNull { it.isNotBlank() }?.take(180) ?: msg.take(180)
            else -> "Extraction failed. Tap 'Update yt-dlp Engine' in Engine settings."
        }
    }
}
