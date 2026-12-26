package com.example.engine

import android.content.Context
import com.yausername.aria2c.Aria2c
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class TorrentProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long,
    val percent: Int,
    val peers: Int,
    val statusLine: String,
)

data class TorrentDownloadResult(
    val primaryFile: File,
    val allFiles: List<File>,
    val totalSizeBytes: Long,
)

/**
 * Real BitTorrent, Magnet link, and aria2c multi-connection downloader powered by the bundled
 * `libaria2c.so` binary shipped with `io.github.junkfood02.youtubedl-android:aria2c`.
 */
class TorrentEngine(private val context: Context) {

    private val initMutex = Mutex()
    @Volatile private var initialized = false
    private val processes = ConcurrentHashMap<Long, Process>()
    private val torrentRoot = File(context.filesDir, "bf_torrents").apply { if (!exists()) mkdirs() }

    private val defaultTrackers = listOf(
        "udp://tracker.opentrackr.org:1337/announce",
        "udp://open.stealth.si:80/announce",
        "udp://tracker.torrent.eu.org:451/announce",
        "udp://tracker.bittor.pw:1337/announce",
        "udp://public.popcorn-tracker.org:6969/announce",
        "udp://exodus.desync.com:6969/announce",
        "udp://tracker.dler.org:6969/announce",
        "udp://open.tracker.cl:1337/announce",
    ).joinToString(",")

    suspend fun ensureInitialized(): Boolean = withContext(Dispatchers.IO) {
        if (initialized) return@withContext true
        initMutex.withLock {
            if (initialized) return@withLock true
            try {
                Aria2c.getInstance().init(context)
                initialized = true
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    suspend fun downloadTorrent(
        taskId: Long,
        target: String,
        chunkConnections: Int,
        onProgress: (TorrentProgress) -> Unit,
    ): Result<TorrentDownloadResult> = withContext(Dispatchers.IO) {
        if (!ensureInitialized()) {
            return@withContext Result.failure(IllegalStateException("aria2c BitTorrent engine failed to initialize."))
        }
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val aria2Bin = File(nativeDir, "libaria2c.so")
        if (!aria2Bin.exists()) {
            return@withContext Result.failure(IllegalStateException("aria2c native binary not found on this device architecture."))
        }

        val taskDir = File(torrentRoot, "t_$taskId").apply { if (!exists()) mkdirs() }
        val maxConns = chunkConnections.coerceIn(1, 16)

        try {
            val cmd = mutableListOf(
                aria2Bin.absolutePath,
                "--dir=${taskDir.absolutePath}",
                "--continue=true",
                "--enable-dht=true",
                "--enable-peer-exchange=true",
                "--bt-enable-lpd=true",
                "--bt-tracker=$defaultTrackers",
                "--seed-time=0",
                "--bt-stop-timeout=300",
                "--max-connection-per-server=$maxConns",
                "--split=$maxConns",
                "--min-split-size=1M",
                "--check-certificate=false",
                "--summary-interval=1",
                "--console-log-level=notice",
                "--allow-overwrite=true",
                "--follow-torrent=true",
                "--file-allocation=none",
                "--user-agent=${LinkInspector.MOBILE_UA}",
                target,
            )

            val pb = ProcessBuilder(cmd)
            pb.redirectErrorStream(true)
            pb.environment()["LD_LIBRARY_PATH"] = listOfNotNull(
                nativeDir.absolutePath,
                pb.environment()["LD_LIBRARY_PATH"],
            ).joinToString(":")

            val process = pb.start()
            processes[taskId] = process

            val lastLines = ArrayDeque<String>(12)
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val trimmed = line?.trim().orEmpty()
                    if (trimmed.isNotEmpty()) {
                        if (lastLines.size >= 12) lastLines.removeFirst()
                        lastLines.addLast(trimmed)
                        parseAria2Progress(trimmed)?.let(onProgress)
                    }
                }
            }

            val exitCode = process.waitFor()
            processes.remove(taskId)

            if (exitCode != 0) {
                val tail = lastLines.lastOrNull {
                    it.contains("error", ignoreCase = true) || it.contains("failed", ignoreCase = true)
                } ?: lastLines.lastOrNull() ?: "Exit code $exitCode"
                return@withContext Result.failure(IllegalStateException("Torrent/aria2c failed: ${tail.take(160)}"))
            }

            val downloadedFiles = taskDir.walkTopDown()
                .filter {
                    it.isFile &&
                        !it.name.endsWith(".aria2", true) &&
                        !it.name.endsWith(".torrent", true) &&
                        it.length() > 0L
                }
                .toList()
                .sortedByDescending { it.length() }

            if (downloadedFiles.isEmpty()) {
                return@withContext Result.failure(IllegalStateException("No files were downloaded from this torrent."))
            }

            Result.success(
                TorrentDownloadResult(
                    primaryFile = downloadedFiles.first(),
                    allFiles = downloadedFiles,
                    totalSizeBytes = downloadedFiles.sumOf { it.length() },
                )
            )
        } catch (e: Exception) {
            processes.remove(taskId)
            Result.failure(IllegalStateException(e.message ?: "Torrent download error"))
        }
    }

    fun cancel(taskId: Long) {
        processes.remove(taskId)?.let { proc ->
            runCatching { proc.destroy() }
        }
    }

    fun deleteTaskFiles(taskId: Long) {
        cancel(taskId)
        runCatching { File(torrentRoot, "t_$taskId").deleteRecursively() }
    }

    private fun parseAria2Progress(line: String): TorrentProgress? {
        // Example aria2c line:
        // [#a1b2c3 12MiB/100MiB(12%) CN:16 DL:3.2MiB ETA:28s]
        if (!line.contains('%') && !line.contains("DL:") && !line.contains("CN:")) return null
        val pct = Regex("""\((\d{1,3})%\)""").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val peers = Regex("""CN:(\d+)""").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val dlSpeedStr = Regex("""DL:([\d.]+[A-Za-z]+)""").find(line)?.groupValues?.get(1)
        val sizePair = Regex("""([\d.]+[A-Za-z]+)/([\d.]+[A-Za-z]+)""").find(line)

        val doneBytes = sizePair?.groupValues?.get(1)?.let(::parseSizeBytes) ?: 0L
        val totalBytes = sizePair?.groupValues?.get(2)?.let(::parseSizeBytes) ?: -1L
        val speedBps = dlSpeedStr?.let(::parseSizeBytes) ?: 0L

        return TorrentProgress(
            downloadedBytes = doneBytes,
            totalBytes = totalBytes,
            speedBytesPerSec = speedBps,
            percent = pct.coerceIn(0, 100),
            peers = peers,
            statusLine = line,
        )
    }

    private fun parseSizeBytes(token: String): Long {
        val m = Regex("""([\d.]+)\s*(GiB|MiB|KiB|GB|MB|KB|B)""", RegexOption.IGNORE_CASE).find(token)
            ?: return 0L
        val v = m.groupValues[1].toDoubleOrNull() ?: return 0L
        val mult = when (m.groupValues[2].lowercase(Locale.US)) {
            "gib" -> 1024.0 * 1024.0 * 1024.0
            "mib" -> 1024.0 * 1024.0
            "kib" -> 1024.0
            "gb" -> 1000.0 * 1000.0 * 1000.0
            "mb" -> 1000.0 * 1000.0
            "kb" -> 1000.0
            else -> 1.0
        }
        return (v * mult).toLong()
    }
}
