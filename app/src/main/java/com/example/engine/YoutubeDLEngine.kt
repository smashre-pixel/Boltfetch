package com.example.engine

import android.content.Context
import android.net.Uri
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
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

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

data class ResolvedStreamPart(
    val url: String,
    val headers: Map<String, String>,
    val mimeType: String,
    val extension: String,
    val sizeBytes: Long,
    val isHls: Boolean,
    val formatId: String = "",
)

data class ResolvedMediaStreams(
    val videoOrPrimary: ResolvedStreamPart,
    val separateAudio: ResolvedStreamPart? = null,
    val finalExtension: String,
    val clientProfileName: String? = null,
)

class YoutubeDLEngine(private val context: Context) {

    private val initMutex = Mutex()
    @Volatile private var initialized = false
    @Volatile private var lastInitError: String = ""
    @Volatile private var attemptedAutoUpdate = false
    @Volatile private var attemptedNightlyUpdate = false
    private val workRoot = File(context.filesDir, "ytdlp_work").apply { if (!exists()) mkdirs() }
    private val cookieFile = File(context.cacheDir, "bf_cookies.txt")
    private val cookieLock = Any()
    private data class CachedVideoInfo(val info: VideoInfo, val cachedAtMs: Long)
    private val infoCache = ConcurrentHashMap<String, CachedVideoInfo>()
    private val infoCacheTtlMs = 5 * 60 * 1000L

    private fun cacheVideoInfo(rawUrl: String, resolvedUrl: String, info: VideoInfo) {
        val entry = CachedVideoInfo(info, System.currentTimeMillis())
        infoCache[rawUrl.trim()] = entry
        infoCache[resolvedUrl.trim()] = entry
    }

    private fun getCachedVideoInfo(url: String): VideoInfo? {
        val entry = infoCache[url.trim()] ?: return null
        if (System.currentTimeMillis() - entry.cachedAtMs > infoCacheTtlMs) {
            infoCache.remove(url.trim())
            return null
        }
        return entry.info
    }

    private val helperHttp = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    companion object {
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        private const val MOBILE_UA = LinkInspector.MOBILE_UA
    }

    suspend fun ensureInitialized(): Boolean = withContext(Dispatchers.IO) {
        if (initialized) return@withContext true
        initMutex.withLock {
            if (initialized) return@withLock true
            try {
                YoutubeDL.getInstance().init(context)
                runCatching { FFmpeg.getInstance().init(context) }
                initialized = true
                lastInitError = ""
                true
            } catch (e: UnsatisfiedLinkError) {
                lastInitError = "Incompatible native library: ${e.message ?: "link error"}"
                false
            } catch (e: Exception) {
                lastInitError = e.message ?: "Initialization failed"
                false
            }
        }
    }

    private val enginePrefs = context.getSharedPreferences("boltfetch_engine", Context.MODE_PRIVATE)
    private val updateHttp = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    internal fun parseReleaseVersionFromUrl(finalUrl: String): String? {
        return Regex("""/releases/download/([^/]+)/yt-dlp""", RegexOption.IGNORE_CASE)
            .find(finalUrl)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
    }

    internal fun isValidYtdlpZipapp(header: ByteArray, sizeBytes: Long): Boolean {
        if (sizeBytes < 500_000L || header.size < 4) return false
        val isShebang = header[0] == '#'.code.toByte() && header[1] == '!'.code.toByte()
        val isZip = header[0] == 'P'.code.toByte() && header[1] == 'K'.code.toByte() &&
            header[2] == 3.toByte() && header[3] == 4.toByte()
        return isShebang || isZip
    }

    private fun directUpdateYtdlp(useNightly: Boolean = false): Result<String> {
        val downloadUrl = if (useNightly) {
            "https://github.com/yt-dlp/yt-dlp-nightly-builds/releases/latest/download/yt-dlp"
        } else {
            "https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp"
        }
        val ytdlpDir = File(context.noBackupFilesDir, "youtubedl-android/yt-dlp").apply { mkdirs() }
        val ytdlpBin = File(ytdlpDir, "yt-dlp")
        val tmpFile = File(context.cacheDir, "yt-dlp-update-${System.currentTimeMillis()}.tmp")

        return try {
            val req = Request.Builder()
                .url(downloadUrl)
                .header("User-Agent", "BoltFetch/1.9 (Android)")
                .header("Accept", "application/octet-stream,*/*")
                .build()
            val (finalUrl, written) = updateHttp.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("GitHub download failed (HTTP ${resp.code})")
                }
                val body = resp.body ?: throw IllegalStateException("Empty update response")
                var total = 0L
                tmpFile.outputStream().use { out ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(32 * 1024)
                        var n: Int
                        while (input.read(buf).also { n = it } != -1) {
                            out.write(buf, 0, n)
                            total += n
                        }
                    }
                }
                resp.request.url.toString() to total
            }
            val header = tmpFile.inputStream().use { inp ->
                val b = ByteArray(4)
                val r = inp.read(b)
                if (r > 0) b.copyOf(r) else ByteArray(0)
            }
            if (!isValidYtdlpZipapp(header, written)) {
                throw IllegalStateException("Downloaded yt-dlp binary was incomplete or invalid ($written bytes)")
            }
            ytdlpBin.parentFile?.mkdirs()
            tmpFile.copyTo(ytdlpBin, overwrite = true)
            ytdlpBin.setReadable(true, false)
            ytdlpBin.setExecutable(true, false)
            runCatching { YoutubeDL.getInstance().init_ytdlp(context, ytdlpDir) }
            val tag = parseReleaseVersionFromUrl(finalUrl) ?: "latest"
            enginePrefs.edit().putString("ytdlp_version", tag).apply()
            Result.success("Updated yt-dlp successfully ($tag)")
        } catch (e: Exception) {
            Result.failure(IllegalStateException(e.message ?: "Direct yt-dlp update failed"))
        } finally {
            runCatching { tmpFile.delete() }
        }
    }

    suspend fun updateEngine(useNightly: Boolean = false): Result<String> = withContext(Dispatchers.IO) {
        if (!ensureInitialized()) {
            return@withContext Result.failure(IllegalStateException("Extractor engine could not initialize on this device."))
        }
        // Try direct GitHub zipapp download first (bypasses api.github.com anonymous rate limits &
        // the broken "failed to update youtube-dl" path in youtubedl-android 0.18.1).
        val directRes = directUpdateYtdlp(useNightly)
        if (directRes.isSuccess) return@withContext directRes

        // Fallback to built-in updater in case direct download is blocked by a proxy/network.
        val builtinRes = runCatching {
            val channel = if (useNightly) YoutubeDL.UpdateChannel.NIGHTLY else YoutubeDL.UpdateChannel.STABLE
            val status = YoutubeDL.getInstance().updateYoutubeDL(context, channel)
            val version = runCatching { YoutubeDL.getInstance().version(context) }.getOrNull().orEmpty()
            if (version.isNotBlank()) enginePrefs.edit().putString("ytdlp_version", version).apply()
            when (status) {
                YoutubeDL.UpdateStatus.DONE -> "Updated yt-dlp successfully${if (version.isNotBlank()) " ($version)" else ""}"
                YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "yt-dlp is already up to date${if (version.isNotBlank()) " ($version)" else ""}"
                else -> "Update check completed."
            }
        }
        if (builtinRes.isSuccess) builtinRes else directRes
    }

    suspend fun getVersion(): String = withContext(Dispatchers.IO) {
        if (!ensureInitialized()) return@withContext "Initializing..."
        val saved = enginePrefs.getString("ytdlp_version", null)?.takeIf { it.isNotBlank() }
        val libVer = runCatching { YoutubeDL.getInstance().version(context) }.getOrNull()?.takeIf { it.isNotBlank() }
        libVer ?: saved ?: "Bundled"
    }

    suspend fun inspect(rawUrl: String): Result<InspectedLink> = withContext(Dispatchers.IO) {
        if (!ensureInitialized()) {
            return@withContext Result.failure(
                IllegalStateException("yt-dlp engine failed to initialize${if (lastInitError.isNotBlank()) ": $lastInitError" else "."}")
            )
        }
        val url = resolveRedirectsIfNeeded(rawUrl)
        val strategies = buildInspectStrategies(url)
        var lastError: Exception? = null

        for (strategy in strategies) {
            try {
                val request = YoutubeDLRequest(strategy.targetUrl).apply {
                    addOption("--no-playlist")
                    addOption("--no-warnings")
                    addOption("--no-check-certificates")
                    addOption("--geo-bypass")
                    addOption("--socket-timeout", "8")
                    addOption("--retries", "1")
                    if (strategy.userAgent != null) addOption("--user-agent", strategy.userAgent)
                    if (strategy.referer != null) addOption("--add-header", "Referer:${strategy.referer}")
                    if (strategy.extractorArgs != null) addOption("--extractor-args", strategy.extractorArgs)
                    applyNetscapeCookies(this, strategy.targetUrl)
                }
                val info: VideoInfo = YoutubeDL.getInstance().getInfo(request)
                cacheVideoInfo(rawUrl, url, info)
                return@withContext Result.success(buildInspectedLink(url, info))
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

        // Fast InnerTube fallback for YouTube if yt-dlp returned no usable formats/failed
        if (Formatters.isYouTubeUrl(url)) {
            YouTubeInnerTubeResolver.inspectVideo(helperHttp, url)?.let { return@withContext Result.success(it) }
        }

        // Direct HTML/embed fallback for Facebook & Instagram public reels/videos
        if (Formatters.isFacebookUrl(url)) {
            extractFacebookDirectFallback(url)?.let { return@withContext Result.success(it) }
        }
        if (Formatters.isInstagramUrl(url)) {
            extractInstagramDirectFallback(url)?.let { return@withContext Result.success(it) }
        }

        // Auto-update yt-dlp once only for real extractor/signature/JS failures (never waste 15-30s on 404/private/invalid links)
        val errText = lastError?.message.orEmpty()
        val isNonExtractorFailure = errText.contains("Unsupported URL", ignoreCase = true) ||
            errText.contains("Private video", ignoreCase = true) ||
            errText.contains("Video unavailable", ignoreCase = true) ||
            errText.contains("HTTP Error 404", ignoreCase = true) ||
            errText.contains("HTTP Error 410", ignoreCase = true) ||
            errText.contains("Sign in to confirm", ignoreCase = true) ||
            errText.contains("Unable to resolve host", ignoreCase = true)
        if (!attemptedAutoUpdate && !isNonExtractorFailure) {
            attemptedAutoUpdate = true
            updateEngine(useNightly = false)
            try {
                val request = YoutubeDLRequest(url).apply {
                    addOption("--no-playlist")
                    addOption("--no-warnings")
                    addOption("--no-check-certificates")
                    addOption("--geo-bypass")
                    addOption("--socket-timeout", "8")
                    addOption("--retries", "1")
                    addOption("--user-agent", DESKTOP_UA)
                    applyNetscapeCookies(this, url)
                }
                val info: VideoInfo = YoutubeDL.getInstance().getInfo(request)
                cacheVideoInfo(rawUrl, url, info)
                return@withContext Result.success(buildInspectedLink(url, info))
            } catch (e: Exception) {
                lastError = e
            }
        }

        Result.failure(IllegalStateException(cleanYtdlpError(url, lastError?.message)))
    }

    /**
     * Resolves direct downloadable HTTP(S) media stream URL(s) + headers so BoltFetch's own
     * ChunkedDownloadEngine can download them in parallel byte-range chunks across BOTH
     * Wi-Fi and Mobile Data simultaneously.
     */
    suspend fun extractDirectStreams(
        rawUrl: String,
        formatSelector: String,
        outputFormat: OutputFormat,
        proxyUrl: String? = null,
        preferredVideoFormatId: String? = null,
        preferredAudioFormatId: String? = null,
    ): Result<ResolvedMediaStreams> = withContext(Dispatchers.IO) {
        if (!ensureInitialized()) {
            return@withContext Result.failure(IllegalStateException("yt-dlp not initialized"))
        }
        val url = resolveRedirectsIfNeeded(rawUrl)
        val isAudioTarget = outputFormat in setOf(
            OutputFormat.MP3, OutputFormat.M4A, OutputFormat.AAC,
            OutputFormat.WAV, OutputFormat.FLAC, OutputFormat.OGG,
        )

        val useCache = proxyUrl.isNullOrBlank()
        // FAST PATH: Reuse VideoInfo just fetched during inspect() — skips a full 5–8s Python spawn!
        // Skip cache when resolving via Cellular proxy so we get IP-signed URLs for Mobile Data.
        if (useCache) {
            (getCachedVideoInfo(rawUrl) ?: getCachedVideoInfo(url))?.let { cached ->
                pickBestStreams(url, cached, formatSelector, outputFormat, isAudioTarget, preferredVideoFormatId, preferredAudioFormatId)?.let {
                    return@withContext Result.success(it)
                }
            }
        }

        val strategies = buildInspectStrategies(url)

        for (strategy in strategies) {
            try {
                val request = YoutubeDLRequest(strategy.targetUrl).apply {
                    addOption("--no-playlist")
                    addOption("--no-warnings")
                    addOption("--no-check-certificates")
                    addOption("--geo-bypass")
                    addOption("--socket-timeout", if (proxyUrl.isNullOrBlank()) "8" else "15")
                    addOption("--retries", "1")
                    if (!proxyUrl.isNullOrBlank()) addOption("--proxy", proxyUrl)
                    if (strategy.userAgent != null) addOption("--user-agent", strategy.userAgent)
                    if (strategy.referer != null) addOption("--add-header", "Referer:${strategy.referer}")
                    if (strategy.extractorArgs != null) addOption("--extractor-args", strategy.extractorArgs)
                    applyNetscapeCookies(this, strategy.targetUrl)
                }
                val info: VideoInfo = YoutubeDL.getInstance().getInfo(request)
                if (useCache) cacheVideoInfo(rawUrl, url, info)
                val resolved = pickBestStreams(url, info, formatSelector, outputFormat, isAudioTarget, preferredVideoFormatId, preferredAudioFormatId)
                if (resolved != null) return@withContext Result.success(resolved)
            } catch (_: Exception) {
                // Try next strategy
            }
        }
        Result.failure(IllegalStateException("No direct chunkable stream URL resolved."))
    }

    private fun resolveFfmpegLibPaths(): String {
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val paths = listOfNotNull(
            File(context.noBackupFilesDir, "youtubedl-android/packages/ffmpeg/usr/lib").takeIf { it.exists() }?.absolutePath,
            File(context.noBackupFilesDir, "youtubedl-android/packages/python/usr/lib").takeIf { it.exists() }?.absolutePath,
            nativeDir?.takeIf { it.isNotBlank() },
        )
        return paths.distinct().joinToString(":")
    }

    /**
     * Muxes separate downloaded video + audio files using bundled FFmpeg binary.
     * Tries lossless stream copy first; if container/codec combo fails (e.g. Opus audio in MP4),
     * retries automatically with AAC audio re-encode so the downloaded video is never wasted!
     */
    suspend fun muxWithFfmpeg(videoFile: File, audioFile: File, outputFile: File): Boolean = withContext(Dispatchers.IO) {
        if (!ensureInitialized()) return@withContext false
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val ffmpegBin = File(nativeDir, "libffmpeg.so")
        if (!ffmpegBin.exists()) return@withContext false

        val libPath = resolveFfmpegLibPaths()
        fun runCmd(vararg args: String): Boolean = runCatching {
            val pb = ProcessBuilder(args.toList())
            pb.redirectErrorStream(true)
            pb.environment()["LD_LIBRARY_PATH"] = listOfNotNull(
                libPath.takeIf { it.isNotBlank() },
                pb.environment()["LD_LIBRARY_PATH"],
            ).joinToString(":")
            val proc = pb.start()
            proc.inputStream.bufferedReader().use { it.readText() }
            val code = proc.waitFor()
            code == 0 && outputFile.exists() && outputFile.length() > 0L
        }.getOrDefault(false)

        val isMp4Like = outputFile.extension.equals("mp4", true) || outputFile.extension.equals("m4v", true)
        val copyOk = if (isMp4Like) {
            runCmd(
                ffmpegBin.absolutePath, "-y",
                "-i", videoFile.absolutePath,
                "-i", audioFile.absolutePath,
                "-c", "copy",
                "-movflags", "+faststart",
                outputFile.absolutePath,
            )
        } else {
            runCmd(
                ffmpegBin.absolutePath, "-y",
                "-i", videoFile.absolutePath,
                "-i", audioFile.absolutePath,
                "-c", "copy",
                outputFile.absolutePath,
            )
        }
        if (copyOk) return@withContext true

        // Fallback: keep video stream untouched, transcode audio to universal AAC/Opus
        runCatching { outputFile.delete() }
        if (isMp4Like) {
            runCmd(
                ffmpegBin.absolutePath, "-y",
                "-i", videoFile.absolutePath,
                "-i", audioFile.absolutePath,
                "-c:v", "copy",
                "-c:a", "aac",
                "-b:a", "192k",
                "-movflags", "+faststart",
                outputFile.absolutePath,
            )
        } else {
            false
        }
    }

    /**
     * Converts any downloaded video/audio file to MP3, M4A, AAC, WAV, FLAC, or OGG via bundled FFmpeg.
     */
    suspend fun convertAudioWithFfmpeg(
        sourceFile: File,
        outputFile: File,
        targetFormat: OutputFormat,
    ): Boolean = withContext(Dispatchers.IO) {
        if (!ensureInitialized()) return@withContext false
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val ffmpegBin = File(nativeDir, "libffmpeg.so")
        if (!ffmpegBin.exists()) return@withContext false

        val codecArgs = when (targetFormat) {
            OutputFormat.MP3 -> listOf("-vn", "-c:a", "libmp3lame", "-q:a", "0")
            OutputFormat.M4A -> listOf("-vn", "-c:a", "aac", "-b:a", "192k")
            OutputFormat.AAC -> listOf("-vn", "-c:a", "aac", "-b:a", "192k")
            OutputFormat.FLAC -> listOf("-vn", "-c:a", "flac")
            OutputFormat.OGG -> listOf("-vn", "-c:a", "libvorbis", "-q:a", "6")
            OutputFormat.WAV -> listOf("-vn", "-c:a", "pcm_s16le")
            else -> listOf("-vn", "-c:a", "aac", "-b:a", "192k")
        }
        val cmd = buildList {
            add(ffmpegBin.absolutePath)
            add("-y")
            add("-i")
            add(sourceFile.absolutePath)
            addAll(codecArgs)
            add(outputFile.absolutePath)
        }
        val libPath = resolveFfmpegLibPaths()
        runCatching {
            val pb = ProcessBuilder(cmd)
            pb.redirectErrorStream(true)
            pb.environment()["LD_LIBRARY_PATH"] = listOfNotNull(
                libPath.takeIf { it.isNotBlank() },
                pb.environment()["LD_LIBRARY_PATH"],
            ).joinToString(":")
            val proc = pb.start()
            proc.inputStream.bufferedReader().use { it.readText() }
            val code = proc.waitFor()
            code == 0 && outputFile.exists() && outputFile.length() > 0L
        }.getOrDefault(false)
    }

    suspend fun executeDownload(
        processId: String,
        rawUrl: String,
        desiredFileName: String,
        formatSelector: String,
        outputFormat: OutputFormat,
        chunkCount: Int,
        onProgress: (YtdlpProgress) -> Unit,
    ): Result<YtdlpDownloadResult> = withContext(Dispatchers.IO) {
        if (!ensureInitialized()) {
            return@withContext Result.failure(IllegalStateException("yt-dlp engine failed to initialize."))
        }
        val url = resolveRedirectsIfNeeded(rawUrl)

        val isAudioTarget = outputFormat in setOf(
            OutputFormat.MP3, OutputFormat.M4A, OutputFormat.AAC,
            OutputFormat.WAV, OutputFormat.FLAC, OutputFormat.OGG,
        )

        val progressiveFallback = if (isAudioTarget) {
            "bestaudio/best"
        } else {
            val hMatch = Regex("""height<=(\d+)""").find(formatSelector)?.groupValues?.get(1)
            if (hMatch != null) "bv*[height<=$hMatch]+ba/b[height<=$hMatch]/best[height<=$hMatch]/bv*+ba/b"
            else "bv*+ba/b"
        }

        // Cap Python yt-dlp fragments (4 on YouTube to prevent GIL/403 stalls, 8 on other sites);
        // BoltFetch's native OkHttp dual-network chunk engine uses full Wi-Fi + Mobile Data bonding.
        val isYt = Formatters.isYouTubeUrl(url)
        val safeFragments = chunkCount.coerceIn(1, if (isYt) 4 else 8)
        val strategies = buildDownloadStrategies(url, formatSelector, progressiveFallback, isAudioTarget, safeFragments)
        var lastError: Exception? = null

        for ((idx, strategy) in strategies.withIndex()) {
            if (strategy.updateChannel != null) {
                val useNightly = strategy.updateChannel == YoutubeDL.UpdateChannel.NIGHTLY
                val shouldRun = if (useNightly) {
                    !attemptedNightlyUpdate.also { attemptedNightlyUpdate = true }
                } else {
                    !attemptedAutoUpdate.also { attemptedAutoUpdate = true }
                }
                if (shouldRun) {
                    onProgress(YtdlpProgress(0f, 0L, -1L, -1L, "Updating yt-dlp extractor..."))
                    updateEngine(useNightly = useNightly)
                }
            }

            val taskDir = File(workRoot, "task_${processId}_${idx}_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                // ALWAYS use safe ASCII temp filename inside taskDir so Unicode titles never break yt-dlp/ffmpeg
                val request = YoutubeDLRequest(strategy.targetUrl).apply {
                    addOption("--no-playlist")
                    addOption("--no-mtime")
                    addOption("--no-warnings")
                    addOption("--no-check-certificates")
                    addOption("--geo-bypass")
                    addOption("--newline")
                    addOption("--socket-timeout", "15")
                    // Only apply bounded HTTP chunking on YouTube to beat its single-stream 32 KB/s throttle
                    if (isYt) addOption("--http-chunk-size", "2M")
                    if (strategy.forceIpv4) addOption("--force-ipv4")
                    if (strategy.clearCache) addOption("--rm-cache-dir")
                    if (strategy.userAgent != null) addOption("--user-agent", strategy.userAgent)
                    if (strategy.referer != null) addOption("--add-header", "Referer:${strategy.referer}")
                    if (strategy.extractorArgs != null) addOption("--extractor-args", strategy.extractorArgs)
                    addOption("--concurrent-fragments", strategy.fragments.toString())
                    addOption("--retries", "6")
                    addOption("--fragment-retries", "6")
                    addOption("--file-access-retries", "3")
                    addOption("-o", "${taskDir.absolutePath}/media.%(ext)s")
                    applyNetscapeCookies(this, strategy.targetUrl)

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
                val shouldAbort = msg.contains("Private video", ignoreCase = true) && !Formatters.isInstagramUrl(url)
                if (shouldAbort) break
            }
        }
        Result.failure(IllegalStateException(cleanYtdlpError(url, lastError?.message)))
    }

    fun cancel(processId: String) {
        runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
    }

    fun cleanupTaskFile(file: File) {
        runCatching { file.parentFile?.deleteRecursively() }
    }

    private data class InspectStrategy(
        val targetUrl: String,
        val userAgent: String? = null,
        val referer: String? = null,
        val extractorArgs: String? = null,
    )

    private data class DownloadStrategy(
        val targetUrl: String,
        val selector: String,
        val clearCache: Boolean,
        val fragments: Int,
        val userAgent: String? = null,
        val referer: String? = null,
        val extractorArgs: String? = null,
        val forceIpv4: Boolean = false,
        val updateChannel: YoutubeDL.UpdateChannel? = null,
    )

    private fun buildInspectStrategies(url: String): List<InspectStrategy> = when {
        Formatters.isYouTubeUrl(url) -> listOf(
            InspectStrategy(url, extractorArgs = "youtube:player_client=tv_downgraded,tv"),
            InspectStrategy(url, extractorArgs = "youtube:player_client=web_embedded,ios"),
            InspectStrategy(url, extractorArgs = "youtube:player_client=mweb,web_safari"),
            InspectStrategy(url, extractorArgs = "youtube:player_client=android_vr"),
            InspectStrategy(url, extractorArgs = "youtube:player_client=android"),
            InspectStrategy(url),
        )
        Formatters.isFacebookUrl(url) -> listOf(
            InspectStrategy(url, userAgent = DESKTOP_UA, referer = "https://www.facebook.com/"),
            InspectStrategy(toMobileFacebookUrl(url), userAgent = MOBILE_UA, referer = "https://m.facebook.com/"),
        )
        Formatters.isInstagramUrl(url) -> listOf(
            InspectStrategy(url, userAgent = DESKTOP_UA, referer = "https://www.instagram.com/"),
            InspectStrategy(url, userAgent = MOBILE_UA, referer = "https://www.instagram.com/"),
        )
        Formatters.extractHostLabel(url) == "X / Twitter" -> listOf(
            InspectStrategy(url, userAgent = DESKTOP_UA, referer = "https://x.com/"),
            InspectStrategy(url, userAgent = MOBILE_UA, referer = "https://x.com/"),
        )
        else -> listOf(
            InspectStrategy(url, userAgent = DESKTOP_UA),
            InspectStrategy(url, userAgent = MOBILE_UA),
        )
    }

    private fun buildDownloadStrategies(
        url: String,
        formatSelector: String,
        progressiveFallback: String,
        isAudioTarget: Boolean,
        safeFragments: Int,
    ): List<DownloadStrategy> {
        val primarySelector = formatSelector.ifBlank {
            if (isAudioTarget) "bestaudio/best" else "bv*+ba/b"
        }
        val ytHeight = Regex("""height<=(\d+)""").find(primarySelector)?.groupValues?.get(1)
        val ytPreferredSelector = when {
            isAudioTarget -> "bestaudio/best"
            ytHeight != null -> "bestvideo[height<=$ytHeight][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=$ytHeight]+bestaudio/bv*[height<=$ytHeight]+ba/b[height<=$ytHeight]/bv*+ba/b"
            else -> "bestvideo[ext=mp4]+bestaudio[ext=m4a]/bv*+ba/b"
        }
        return when {
            Formatters.isYouTubeUrl(url) -> listOf(
                DownloadStrategy(url, ytPreferredSelector, false, safeFragments, extractorArgs = "youtube:player_client=tv_downgraded,tv"),
                DownloadStrategy(url, ytPreferredSelector, false, 2, extractorArgs = "youtube:player_client=web_embedded,ios"),
                DownloadStrategy(url, progressiveFallback, true, 1, extractorArgs = "youtube:player_client=mweb,web_safari", updateChannel = YoutubeDL.UpdateChannel.STABLE),
                DownloadStrategy(url, ytPreferredSelector, true, 1, extractorArgs = "youtube:player_client=android_vr"),
                DownloadStrategy(url, "bv*+ba/b", true, 1, extractorArgs = "youtube:player_client=android"),
                DownloadStrategy(url, "18/b[ext=mp4]/bv*+ba/b", true, 1, forceIpv4 = true, updateChannel = YoutubeDL.UpdateChannel.NIGHTLY),
            )
            Formatters.isFacebookUrl(url) -> listOf(
                DownloadStrategy(url, if (isAudioTarget) "bestaudio/best" else "best[ext=mp4]/bestvideo+bestaudio/best", false, safeFragments, userAgent = DESKTOP_UA, referer = "https://www.facebook.com/"),
                DownloadStrategy(toMobileFacebookUrl(url), progressiveFallback, true, 1, userAgent = MOBILE_UA, referer = "https://m.facebook.com/"),
                DownloadStrategy(url, "best", true, 1, userAgent = DESKTOP_UA, referer = "https://www.facebook.com/", updateChannel = YoutubeDL.UpdateChannel.STABLE),
            )
            Formatters.isInstagramUrl(url) -> listOf(
                DownloadStrategy(url, if (isAudioTarget) "bestaudio/best" else "best[ext=mp4]/bestvideo+bestaudio/best", false, safeFragments, userAgent = DESKTOP_UA, referer = "https://www.instagram.com/"),
                DownloadStrategy(url, progressiveFallback, true, 1, userAgent = MOBILE_UA, referer = "https://www.instagram.com/"),
                DownloadStrategy(url, "best", true, 1, userAgent = DESKTOP_UA, referer = "https://www.instagram.com/", updateChannel = YoutubeDL.UpdateChannel.STABLE),
            )
            Formatters.extractHostLabel(url) == "X / Twitter" -> listOf(
                DownloadStrategy(url, if (isAudioTarget) "bestaudio/best" else "best[ext=mp4]/bestvideo+bestaudio/best", false, safeFragments, userAgent = DESKTOP_UA, referer = "https://x.com/"),
                DownloadStrategy(url, progressiveFallback, true, 1, userAgent = MOBILE_UA, referer = "https://x.com/", updateChannel = YoutubeDL.UpdateChannel.STABLE),
            )
            else -> listOf(
                DownloadStrategy(url, primarySelector, false, safeFragments, userAgent = DESKTOP_UA),
                DownloadStrategy(url, progressiveFallback, true, 1, userAgent = MOBILE_UA, updateChannel = YoutubeDL.UpdateChannel.STABLE),
            )
        }
    }

    private fun pickBestStreams(
        pageUrl: String,
        info: VideoInfo,
        formatSelector: String,
        outputFormat: OutputFormat,
        isAudioTarget: Boolean,
        preferredVideoFormatId: String? = null,
        preferredAudioFormatId: String? = null,
    ): ResolvedMediaStreams? {
        val formats = info.formats.orEmpty().filter { f ->
            val u = f.url.orEmpty()
            u.startsWith("http", ignoreCase = true)
        }
        if (formats.isEmpty()) return null

        val maxHeight = Regex("""height<=(\d+)""").find(formatSelector)?.groupValues?.get(1)?.toIntOrNull()

        val cachedCookie = runCatching { CookieManager.getInstance().getCookie(pageUrl) }.getOrNull()
        val pageHost = runCatching { Uri.parse(pageUrl).host.orEmpty().lowercase(Locale.US).removePrefix("www.").removePrefix("m.") }.getOrDefault("")

        fun buildHeaders(f: VideoFormat): Map<String, String> {
            val map = linkedMapOf<String, String>()
            val urlHost = runCatching { Uri.parse(f.url.orEmpty()).host.orEmpty().lowercase(Locale.US) }.getOrDefault("")
            val isGoogleVideo = urlHost.contains("googlevideo.com")
            // CRITICAL: Never send youtube.com Cookies or mismatched Referer to signed googlevideo.com
            // URLs (triggers instant HTTP 403 on android_vr/ios/mweb streams!).
            if (!isGoogleVideo) {
                map["User-Agent"] = DESKTOP_UA
                map["Referer"] = when {
                    urlHost.contains("cdninstagram.com") || urlHost.contains("instagram.com") -> "https://www.instagram.com/"
                    urlHost.contains("fbcdn.net") || urlHost.contains("facebook.com") -> "https://www.facebook.com/"
                    else -> pageUrl
                }
                val sameSite = pageHost.isNotBlank() && (urlHost == pageHost || urlHost.endsWith(".$pageHost"))
                if (sameSite && !cachedCookie.isNullOrBlank()) {
                    map["Cookie"] = cachedCookie
                }
            }
            val forbidden = setOf("host", "connection", "content-length", "transfer-encoding")
            f.httpHeaders?.forEach { (k, v) ->
                if (k.isNotBlank() && v.isNotBlank() && k.lowercase(Locale.US) !in forbidden) {
                    map[k] = v
                }
            }
            if (isGoogleVideo && map.keys.none { it.equals("User-Agent", true) }) {
                map["User-Agent"] = YouTubeInnerTubeResolver.userAgentForGoogleVideoUrl(f.url.orEmpty())
                    ?: DESKTOP_UA
            }
            return map
        }

        fun toPart(f: VideoFormat): ResolvedStreamPart {
            val u = f.url.orEmpty()
            val isHls = u.contains(".m3u8", ignoreCase = true) || u.contains("/hls_playlist/", ignoreCase = true)
            val ext = f.ext?.takeIf { it.isNotBlank() } ?: if (isAudioTarget) "m4a" else "mp4"
            return ResolvedStreamPart(
                url = u,
                headers = buildHeaders(f),
                mimeType = Formatters.guessMimeType("file.$ext"),
                extension = ext,
                sizeBytes = maxOf(f.fileSize, f.fileSizeApproximate).takeIf { it > 0L } ?: -1L,
                isHls = isHls,
                formatId = f.formatId.orEmpty(),
            )
        }

        // Exact formatId match mode (used when resolving Cellular-signed URLs for an active Wi-Fi download)
        if (!preferredVideoFormatId.isNullOrBlank()) {
            val exactV = formats.firstOrNull { it.formatId == preferredVideoFormatId } ?: return null
            val exactA = if (!preferredAudioFormatId.isNullOrBlank()) {
                formats.firstOrNull { it.formatId == preferredAudioFormatId } ?: return null
            } else null
            return ResolvedMediaStreams(
                videoOrPrimary = toPart(exactV),
                separateAudio = exactA?.let(::toPart),
                finalExtension = exactV.ext?.takeIf { it.isNotBlank() } ?: "mp4",
            )
        }

        // First pass: direct byte-range chunkable HTTP(S) formats (skip manifests & storyboards)
        val directFormats = formats.filter { f ->
            val u = f.url.orEmpty().lowercase(Locale.US)
            val ext = f.ext.orEmpty().lowercase(Locale.US)
            val hasMedia = (f.vcodec != "none" && !f.vcodec.isNullOrBlank()) ||
                (f.acodec != "none" && !f.acodec.isNullOrBlank()) ||
                ext in setOf("mp4", "webm", "mkv", "m4a", "aac", "mp3", "mov")
            hasMedia &&
                ext != "mhtml" &&
                !u.contains("storyboard") &&
                !u.contains(".m3u8") &&
                !u.contains(".mpd") &&
                !u.contains("/hls_playlist/") &&
                !u.contains("manifest.googlevideo.com")
        }

        // Second pass: HLS (.m3u8) formats for platforms like X/Twitter, Reddit, Twitch, Vimeo
        // so they flow into BoltFetch's dual-network HLS segment engine instead of single-network yt-dlp!
        val hlsFormats = formats.filter { f ->
            val u = f.url.orEmpty().lowercase(Locale.US)
            val ext = f.ext.orEmpty().lowercase(Locale.US)
            val isHlsUrl = u.contains(".m3u8") || u.contains("/hls_playlist/")
            isHlsUrl &&
                ext != "mhtml" &&
                !u.contains("storyboard") &&
                !u.contains("manifest.googlevideo.com")
        }

        fun pickFromPool(pool: List<VideoFormat>, fallbackAudioPool: List<VideoFormat> = pool): ResolvedMediaStreams? {
            if (pool.isEmpty()) return null
            if (isAudioTarget) {
                val bestAudio = pool
                    .filter { it.acodec != "none" && (it.vcodec == "none" || it.vcodec.isNullOrBlank()) }
                    .sortedWith(compareByDescending<VideoFormat> { it.ext.equals("m4a", true) }.thenByDescending { it.abr })
                    .firstOrNull()
                    ?: pool.filter { it.acodec != "none" }.maxByOrNull { maxOf(it.fileSize, it.fileSizeApproximate) }
                    ?: return null
                val part = toPart(bestAudio)
                val targetExt = if (outputFormat != OutputFormat.ORIGINAL && outputFormat.extension.isNotBlank()) {
                    outputFormat.extension
                } else part.extension
                return ResolvedMediaStreams(videoOrPrimary = part, separateAudio = null, finalExtension = targetExt)
            }

            // Prefer combined progressive MP4 first (fastest, zero muxing needed, fully resumable on dual networks!)
            val combined = pool
                .filter { it.vcodec != "none" && it.acodec != "none" && !it.vcodec.isNullOrBlank() && !it.acodec.isNullOrBlank() }
                .filter { maxHeight == null || it.height <= maxHeight || it.height == 0 }
                .sortedWith(
                    compareByDescending<VideoFormat> { it.height }
                        .thenByDescending { it.ext.equals("mp4", true) }
                        .thenByDescending { maxOf(it.fileSize, it.fileSizeApproximate) }
                )
                .firstOrNull()

            val videoOnly = pool
                .filter { it.vcodec != "none" && !it.vcodec.isNullOrBlank() && (it.acodec == "none" || it.acodec.isNullOrBlank()) }
                .filter { maxHeight == null || it.height <= maxHeight }
                .sortedWith(
                    compareByDescending<VideoFormat> { it.height }
                        .thenByDescending { it.ext.equals("mp4", true) }
                        .thenByDescending { it.vcodec?.startsWith("avc", true) == true }
                        .thenByDescending { maxOf(it.fileSize, it.fileSizeApproximate) }
                )
                .firstOrNull()

            if (combined != null && (videoOnly == null || combined.height >= videoOnly.height)) {
                return ResolvedMediaStreams(
                    videoOrPrimary = toPart(combined),
                    separateAudio = null,
                    finalExtension = when (outputFormat) {
                        OutputFormat.MKV -> "mkv"
                        OutputFormat.WEBM -> if (combined.ext.equals("webm", true)) "webm" else combined.ext ?: "mp4"
                        else -> combined.ext?.takeIf { it.isNotBlank() } ?: "mp4"
                    },
                )
            }

            if (videoOnly != null) {
                val preferM4a = outputFormat != OutputFormat.WEBM
                val bestAudio = (pool + fallbackAudioPool).distinctBy { it.url }
                    .filter { it.acodec != "none" && (it.vcodec == "none" || it.vcodec.isNullOrBlank()) }
                    .sortedWith(
                        compareByDescending<VideoFormat> { if (preferM4a) it.ext.equals("m4a", true) else it.ext.equals("webm", true) }
                            .thenByDescending { it.abr }
                    )
                    .firstOrNull()
                if (bestAudio != null) {
                    val targetExt = when (outputFormat) {
                        OutputFormat.MKV -> "mkv"
                        OutputFormat.WEBM -> if (videoOnly.ext.equals("webm", true) && bestAudio.ext.equals("webm", true)) "webm" else "mkv"
                        else -> "mp4"
                    }
                    return ResolvedMediaStreams(
                        videoOrPrimary = toPart(videoOnly),
                        separateAudio = toPart(bestAudio),
                        finalExtension = targetExt,
                    )
                }
            }

            if (combined != null) {
                return ResolvedMediaStreams(
                    videoOrPrimary = toPart(combined),
                    separateAudio = null,
                    finalExtension = combined.ext?.takeIf { it.isNotBlank() } ?: "mp4",
                )
            }
            return null
        }

        val directPick = pickFromPool(directFormats)
        val hlsPick = pickFromPool(hlsFormats, directFormats)

        if (directPick != null) {
            // If direct matched quality or this is YouTube (avoid unnecessary HLS manifests on YT), prefer direct
            val isYt = Formatters.isYouTubeUrl(pageUrl)
            if (isYt || hlsPick == null || maxHeight == null) {
                return directPick
            }
            val directHeight = directFormats.firstOrNull { it.url == directPick.videoOrPrimary.url }?.height ?: 0
            val hlsHeight = hlsFormats.firstOrNull { it.url == hlsPick.videoOrPrimary.url }?.height ?: 0
            return if (hlsHeight > directHeight + 120) hlsPick else directPick
        }
        if (hlsPick != null) return hlsPick

        // Final fallback: combined HLS entry even when vcodec/acodec tags are missing (e.g. X/Twitter master variant)
        if (!isAudioTarget && hlsFormats.isNotEmpty()) {
            val bestHls = hlsFormats
                .filter { maxHeight == null || it.height <= maxHeight || it.height == 0 }
                .sortedWith(compareByDescending<VideoFormat> { it.height }.thenByDescending { it.tbr })
                .firstOrNull()
            if (bestHls != null) {
                return ResolvedMediaStreams(
                    videoOrPrimary = toPart(bestHls),
                    separateAudio = null,
                    finalExtension = if (outputFormat == OutputFormat.MKV) "mkv" else "mp4",
                )
            }
        }
        return null
    }

    private fun buildInspectedLink(url: String, info: VideoInfo): InspectedLink {
        val hostLabel = info.extractor?.takeIf { it.isNotBlank() }
            ?.replaceFirstChar { it.uppercase(Locale.US) }
            ?: Formatters.extractHostLabel(url)

        val rawTitle = info.title?.takeIf { it.isNotBlank() } ?: "$hostLabel Video"
        val ext = info.ext?.takeIf { it.isNotBlank() } ?: "mp4"
        val fileName = Formatters.sanitizeFileName(rawTitle, fallbackExt = ext)

        val variants = buildSmartVariants(url, info)
        val durationLabel = if (info.duration > 0) formatDuration(info.duration.toLong()) else ""
        val uploader = info.uploader?.takeIf { it.isNotBlank() }.orEmpty()
        val noticeParts = mutableListOf("Dual-network chunked extraction ready")
        if (durationLabel.isNotBlank()) noticeParts.add(durationLabel)
        if (uploader.isNotBlank()) noticeParts.add(uploader)
        if (variants.size > 1) noticeParts.add("${variants.size} quality options")

        return InspectedLink(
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
    }

    private fun resolveRedirectsIfNeeded(url: String): String {
        val needsResolve = url.contains("/share/", ignoreCase = true) ||
            url.contains("fb.watch", ignoreCase = true) ||
            url.contains("instagr.am", ignoreCase = true) ||
            url.contains("ig.me", ignoreCase = true) ||
            url.contains("vt.tiktok.com", ignoreCase = true) ||
            url.contains("vm.tiktok.com", ignoreCase = true) ||
            url.contains("://t.co/", ignoreCase = true) ||
            url.contains("://redd.it/", ignoreCase = true) ||
            url.contains("://pin.it/", ignoreCase = true)
        if (!needsResolve) return url
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", DESKTOP_UA)
                .build()
            helperHttp.newCall(req).execute().use { resp ->
                resp.request.url.toString().ifBlank { url }
            }
        }.getOrDefault(url)
    }

    private fun toMobileFacebookUrl(url: String): String {
        return url
            .replace("://www.facebook.com", "://m.facebook.com", ignoreCase = true)
            .replace("://web.facebook.com", "://m.facebook.com", ignoreCase = true)
            .replace("://facebook.com", "://m.facebook.com", ignoreCase = true)
    }

    private fun extractFacebookDirectFallback(url: String): InspectedLink? {
        val targets = listOf(url, toMobileFacebookUrl(url)).distinct()
        for (target in targets) {
            val html = fetchHtmlWithCookies(target, DESKTOP_UA, "https://www.facebook.com/") ?: continue
            val unescaped = html
                .replace("\\u0025", "%")
                .replace("\\u002F", "/")
                .replace("\\u0026", "&")
                .replace("\\/", "/")
                .replace("&amp;", "&")

            val hdUrl = findFirstMatch(
                unescaped,
                """"browser_native_hd_url"\s*:\s*"(https?://[^"]+)"""",
                """"playable_url_quality_hd"\s*:\s*"(https?://[^"]+)"""",
                """"hd_src"\s*:\s*"(https?://[^"]+)"""",
            )
            val sdUrl = findFirstMatch(
                unescaped,
                """"browser_native_sd_url"\s*:\s*"(https?://[^"]+)"""",
                """"playable_url"\s*:\s*"(https?://[^"]+)"""",
                """"sd_src"\s*:\s*"(https?://[^"]+)"""",
                """<meta[^>]+property=["']og:video(?::secure_url)?["'][^>]+content=["'](https?://[^"']+)["']""",
            )
            val variants = mutableListOf<MediaVariant>()
            if (!hdUrl.isNullOrBlank()) {
                variants.add(MediaVariant("fb_hd", hdUrl, "HD", height = 720, mimeType = "video/mp4", sourceKind = SourceKind.DIRECT))
            }
            if (!sdUrl.isNullOrBlank()) {
                variants.add(MediaVariant("fb_sd", sdUrl, "SD", height = 480, mimeType = "video/mp4", sourceKind = SourceKind.DIRECT))
            }
            if (variants.isNotEmpty()) {
                val title = findFirstMatch(html, """<meta[^>]+property=["']og:title["'][^>]+content=["']([^"']+)["']""")
                    ?: "Facebook Video"
                val thumb = findFirstMatch(html, """<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["']""")
                return InspectedLink(
                    originalUrl = url,
                    resolvedUrl = variants.first().url,
                    title = title,
                    fileName = Formatters.sanitizeFileName(title, fallbackExt = "mp4"),
                    mimeType = "video/mp4",
                    mediaKind = MediaKind.VIDEO,
                    sourceKind = SourceKind.DIRECT,
                    totalBytes = -1L,
                    supportsRanges = true,
                    thumbnailUrl = thumb,
                    hostLabel = "Facebook",
                    variants = variants,
                    refererUrl = "https://www.facebook.com/",
                    notice = "Direct Facebook stream extracted • Dual-network chunking enabled",
                )
            }
        }
        return null
    }

    private fun extractInstagramDirectFallback(url: String): InspectedLink? {
        val resolved = resolveRedirectsIfNeeded(url)
        val shortcode = Formatters.extractInstagramShortcode(resolved) ?: Formatters.extractInstagramShortcode(url)
        val candidates = buildList {
            if (!shortcode.isNullOrBlank()) {
                add("https://www.instagram.com/p/$shortcode/embed/captioned/")
                add("https://www.instagram.com/p/$shortcode/embed/")
                add("https://www.instagram.com/reel/$shortcode/")
                add("https://www.instagram.com/p/$shortcode/")
            }
            add(resolved)
        }.distinct()
        for (target in candidates) {
            val html = fetchHtmlWithCookies(target, DESKTOP_UA, "https://www.instagram.com/")
                ?: fetchHtmlWithCookies(target, MOBILE_UA, "https://www.instagram.com/")
                ?: continue
            parseInstagramMediaFromHtml(url, html)?.let { return it }
        }
        return null
    }

    internal fun parseInstagramMediaFromHtml(originalUrl: String, html: String): InspectedLink? {
        val unescaped = html
            .replace("\\u0026", "&")
            .replace("\\u002F", "/")
            .replace("\\u0025", "%")
            .replace("\\/", "/")
            .replace("&amp;", "&")

        val videoUrls = linkedSetOf<String>()
        listOf(
            """"video_url"\s*:\s*"(https?://[^"]+)"""",
            """"url"\s*:\s*"(https?://[^"]+\.mp4[^"]*)"""",
            """"contentUrl"\s*:\s*"(https?://[^"]+\.mp4[^"]*)"""",
            """<video[^>]+src=["'](https?://[^"']+)["']""",
            """<meta[^>]+property=["']og:video(?::secure_url)?["'][^>]+content=["'](https?://[^"']+)["']""",
        ).forEach { pattern ->
            Regex(pattern, RegexOption.IGNORE_CASE).findAll(unescaped).forEach { m ->
                val u = m.groupValues[1].trim()
                if (u.startsWith("http") && !u.contains("static.cdninstagram.com", true)) {
                    videoUrls.add(u)
                }
            }
        }

        val imageUrls = linkedSetOf<String>()
        listOf(
            """"display_url"\s*:\s*"(https?://[^"]+)"""",
            """<img[^>]+class=["'][^"']*EmbeddedMediaImage[^"']*["'][^>]+src=["'](https?://[^"']+)["']""",
        ).forEach { pattern ->
            Regex(pattern, RegexOption.IGNORE_CASE).findAll(unescaped).forEach { m ->
                val u = m.groupValues[1].trim()
                if (u.startsWith("http") && !u.contains("s150x150", true) && !u.contains("profile_pic", true)) {
                    imageUrls.add(u)
                }
            }
        }
        if (videoUrls.isEmpty() && imageUrls.isEmpty()) {
            val ogImg = findFirstMatch(html, """<meta[^>]+property=["']og:image["'][^>]+content=["'](https?://[^"']+)["']""")
                ?.replace("&amp;", "&")
            if (!ogImg.isNullOrBlank() && ogImg.contains("cdninstagram.com", true)) {
                imageUrls.add(ogImg)
            }
        }

        val variants = mutableListOf<MediaVariant>()
        videoUrls.take(10).forEachIndexed { idx, vUrl ->
            val label = if (videoUrls.size == 1 && imageUrls.isEmpty()) "Original Video" else "Video #${idx + 1}"
            variants.add(
                MediaVariant(
                    id = "ig_v_$idx",
                    url = vUrl,
                    label = label,
                    mimeType = "video/mp4",
                    sourceKind = SourceKind.DIRECT,
                )
            )
        }
        imageUrls.take(12).forEachIndexed { idx, iUrl ->
            val ext = if (iUrl.contains(".webp", true)) "webp" else if (iUrl.contains(".png", true)) "png" else "jpg"
            val mime = Formatters.guessMimeType("file.$ext")
            val label = if (variants.isEmpty() && imageUrls.size == 1) "Image (${ext.uppercase(Locale.US)})" else "Slide #${idx + 1} (${ext.uppercase(Locale.US)})"
            variants.add(
                MediaVariant(
                    id = "ig_img_$idx",
                    url = iUrl,
                    label = label,
                    mimeType = mime,
                    sourceKind = SourceKind.DIRECT,
                )
            )
        }
        if (variants.isEmpty()) return null

        val primary = variants.first()
        val isVideoPrimary = primary.mimeType.startsWith("video/")
        val primaryExt = if (isVideoPrimary) "mp4" else primary.mimeType.substringAfter('/').ifBlank { "jpg" }.replace("jpeg", "jpg")
        val title = findFirstMatch(html, """<meta[^>]+property=["']og:title["'][^>]+content=["']([^"']+)["']""")
            ?: if (isVideoPrimary) "Instagram Video" else "Instagram Post"
        val thumb = findFirstMatch(html, """<meta[^>]+property=["']og:image["'][^>]+content=["'](https?://[^"']+)["']""")
            ?.replace("&amp;", "&")
            ?: imageUrls.firstOrNull()
        val notice = when {
            variants.size > 1 -> "Extracted ${variants.size} Instagram media items (video/carousel) • Choose any item below"
            isVideoPrimary -> "Direct Instagram stream extracted • Dual-network chunking enabled"
            else -> "Direct Instagram image extracted • Public post"
        }

        return InspectedLink(
            originalUrl = originalUrl,
            resolvedUrl = primary.url,
            title = title,
            fileName = Formatters.sanitizeFileName(title, fallbackExt = primaryExt),
            mimeType = primary.mimeType,
            mediaKind = if (isVideoPrimary) MediaKind.VIDEO else MediaKind.IMAGE,
            sourceKind = SourceKind.DIRECT,
            totalBytes = -1L,
            supportsRanges = true,
            thumbnailUrl = thumb,
            hostLabel = "Instagram",
            variants = variants,
            refererUrl = "https://www.instagram.com/",
            notice = notice,
        )
    }

    private fun fetchHtmlWithCookies(url: String, ua: String, referer: String): String? = runCatching {
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", ua)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Referer", referer)
            .header("Sec-Fetch-Mode", "navigate")
            .header("Sec-Fetch-Site", "none")
            .header("Sec-Fetch-Dest", "document")
        val cookie = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
        if (!cookie.isNullOrBlank()) reqBuilder.header("Cookie", cookie)
        helperHttp.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val source = resp.body?.source() ?: return@use null
            source.request(1_800_000L)
            val take = minOf(source.buffer.size, 1_800_000L)
            source.buffer.snapshot(take.toInt()).utf8()
        }
    }.getOrNull()

    private fun findFirstMatch(text: String, vararg patterns: String): String? {
        for (p in patterns) {
            val m = Regex(p, RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)
            if (!m.isNullOrBlank()) return m
        }
        return null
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
            val selector = "bestvideo[height<=$h]+bestaudio/best[height<=$h]/bv*+ba/b"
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
                    formatSelector = "best[ext=mp4]/bestvideo+bestaudio/best",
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

    /**
     * Exports Android WebView cookies into a valid Netscape cookies.txt file so yt-dlp sends
     * logged-in Instagram, Facebook, YouTube, and TikTok cookies across redirects.
     */
    private fun applyNetscapeCookies(request: YoutubeDLRequest, url: String) {
        synchronized(cookieLock) {
            val written = runCatching {
                val cm = CookieManager.getInstance()
                cm.flush()
                val host = Uri.parse(url).host.orEmpty().removePrefix("www.").removePrefix("m.")
                val targets = linkedSetOf(url)
                if (host.isNotBlank()) {
                    targets.add("https://$host")
                    targets.add("https://www.$host")
                    if (host.contains("facebook") || host.contains("fb.")) {
                        targets.add("https://www.facebook.com")
                        targets.add("https://m.facebook.com")
                    }
                    if (host.contains("instagram") || host.contains("instagr.")) {
                        targets.add("https://www.instagram.com")
                    }
                    if (host.contains("youtube") || host.contains("youtu.be")) {
                        targets.add("https://www.youtube.com")
                    }
                }
                val lines = linkedSetOf<String>()
                for (t in targets) {
                    val cookieStr = cm.getCookie(t) ?: continue
                    val domain = Uri.parse(t).host.orEmpty().removePrefix("www.").removePrefix("m.")
                    if (domain.isBlank()) continue
                    val netscapeDomain = ".$domain"
                    cookieStr.split(';').forEach { pair ->
                        val idx = pair.indexOf('=')
                        if (idx > 0) {
                            val name = pair.substring(0, idx).trim()
                            val value = pair.substring(idx + 1).trim()
                            if (name.isNotEmpty()) {
                                lines.add("$netscapeDomain\tTRUE\t/\tTRUE\t2147483647\t$name\t$value")
                            }
                        }
                    }
                }
                if (lines.isEmpty()) return@runCatching false
                cookieFile.writeText("# Netscape HTTP Cookie File\n" + lines.joinToString("\n") + "\n")
                true
            }.getOrDefault(false)

            if (written && cookieFile.exists() && cookieFile.length() > 30L) {
                request.addOption("--cookies", cookieFile.absolutePath)
            }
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

    private fun cleanYtdlpError(url: String, raw: String?): String {
        val msg = raw.orEmpty().trim()
        val host = Formatters.extractHostLabel(url)
        return when {
            msg.contains("Sign in to confirm", ignoreCase = true) ||
                msg.contains("login required", ignoreCase = true) ||
                msg.contains("empty media response", ignoreCase = true) ->
                "$host requires login. Sign in inside the Sniffer tab once, then retry."
            msg.contains("HTTP Error 403", ignoreCase = true) || msg.contains("unable to download video data", ignoreCase = true) ->
                "$host blocked the stream (HTTP 403). Update yt-dlp in Engine tab or open in Sniffer."
            msg.contains("HTTP Error 429", ignoreCase = true) ->
                "Rate-limited by $host (HTTP 429). Wait a moment or sign in via Sniffer."
            msg.contains("Private video", ignoreCase = true) ->
                "This $host video is private or requires login in the Sniffer tab."
            msg.contains("Unsupported URL", ignoreCase = true) ->
                "Unsupported link — open it in the Sniffer tab to capture the video."
            msg.contains("Video unavailable", ignoreCase = true) ->
                "Video is unavailable or region-locked."
            msg.isNotBlank() -> msg.lines().lastOrNull { it.isNotBlank() }?.take(180) ?: msg.take(180)
            else -> "Extraction failed. Tap 'Update yt-dlp Engine' in Engine settings."
        }
    }
}
