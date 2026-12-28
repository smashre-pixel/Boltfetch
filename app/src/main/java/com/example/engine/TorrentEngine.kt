package com.example.engine

import android.content.Context
import android.net.Network
import com.yausername.aria2c.Aria2c
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class TorrentProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long,
    val uploadSpeedBytesPerSec: Long = 0L,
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
 * Real BitTorrent, Magnet link, and aria2c downloader powered by the bundled
 * `libaria2c.so` + extracted `usr/lib` shared libraries from
 * `io.github.junkfood02.youtubedl-android:aria2c:0.18.1`.
 */
class TorrentEngine(private val context: Context) {

    private val initMutex = Mutex()
    @Volatile private var initialized = false
    private val processes = ConcurrentHashMap<Long, Process>()
    private val activeBoosters = ConcurrentHashMap<Long, CellularTorrentBooster>()
    private val activeRpcEndpoints = ConcurrentHashMap<Long, Pair<Int, String>>()
    private val torrentRoot = File(context.filesDir, "bf_torrents").apply { if (!exists()) mkdirs() }
    private val aria2StateDir = File(context.filesDir, "bf_aria2_state").apply { if (!exists()) mkdirs() }
    private val localRpcClient = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .build()
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val defaultTrackerList = listOf(
        "udp://tracker.opentrackr.org:1337/announce",
        "udp://open.stealth.si:80/announce",
        "udp://tracker.torrent.eu.org:451/announce",
        "udp://tracker.bittor.pw:1337/announce",
        "udp://public.popcorn-tracker.org:6969/announce",
        "udp://exodus.desync.com:6969/announce",
        "udp://tracker.dler.org:6969/announce",
        "udp://open.tracker.cl:1337/announce",
        "udp://tracker.openbittorrent.com:6969/announce",
        "udp://explodie.org:6969/announce",
        "http://tracker.opentrackr.org:1337/announce",
        "https://tracker.tamersunion.org:443/announce",
        "http://tracker.openbittorrent.com:80/announce",
        "udp://tracker.moeking.me:6969/announce",
    )
    private val defaultTrackers = defaultTrackerList.joinToString(",")

    private fun pickFreePort(exclude: Int = -1): Int {
        repeat(5) {
            val p = runCatching { ServerSocket(0).use { it.localPort } }.getOrDefault(6881)
            if (p != exclude && p > 1024) return p
        }
        return if (exclude == 6881) 6882 else 6881
    }

    private fun generateRpcSecret(): String {
        val bytes = ByteArray(12)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    internal fun shutdownAria2Rpc(rpcPort: Int, rpcSecret: String, force: Boolean = false) {
        runCatching {
            val method = if (force) "aria2.forceShutdown" else "aria2.shutdown"
            val body = JSONObject().apply {
                put("jsonrpc", "2.0")
                put("id", "bf_stop")
                put("method", method)
                put("params", JSONArray().apply { put("token:$rpcSecret") })
            }.toString().toRequestBody(jsonType)
            val req = Request.Builder()
                .url("http://127.0.0.1:$rpcPort/jsonrpc")
                .post(body)
                .build()
            localRpcClient.newCall(req).execute().use { /* ignore */ }
        }
    }

    private fun isAria2FinishedAllDownloads(rpcPort: Int, rpcSecret: String): Boolean = runCatching {
        fun call(method: String, extra: JSONArray = JSONArray()): JSONObject? {
            val params = JSONArray().apply {
                put("token:$rpcSecret")
                for (i in 0 until extra.length()) put(extra.get(i))
            }
            val body = JSONObject().apply {
                put("jsonrpc", "2.0")
                put("id", "bf_chk")
                put("method", method)
                put("params", params)
            }.toString().toRequestBody(jsonType)
            val req = Request.Builder().url("http://127.0.0.1:$rpcPort/jsonrpc").post(body).build()
            return localRpcClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.string()?.let { JSONObject(it) }
            }
        }
        val active = call("aria2.tellActive")?.optJSONArray("result")
        val waiting = call("aria2.tellWaiting", JSONArray().apply { put(0); put(5) })?.optJSONArray("result")
        if (active == null || waiting == null) return@runCatching false
        if (active.length() > 0 || waiting.length() > 0) return@runCatching false
        val stopped = call("aria2.tellStopped", JSONArray().apply { put(0); put(10) })?.optJSONArray("result")
        stopped != null && stopped.length() > 0
    }.getOrDefault(false)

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

    private fun resolveAria2LibPaths(): List<String> {
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val aria2UsrLib = File(
            context.noBackupFilesDir,
            "youtubedl-android/packages/aria2c/usr/lib",
        )
        // Re-check alternate locations just in case
        val ytdlUsrLib = File(
            context.noBackupFilesDir,
            "youtubedl-android/packages/python/usr/lib",
        )
        return buildList {
            if (aria2UsrLib.exists()) add(aria2UsrLib.absolutePath)
            if (ytdlUsrLib.exists()) add(ytdlUsrLib.absolutePath)
            if (!nativeDir.isNullOrBlank()) add(nativeDir)
        }
    }

    suspend fun downloadTorrent(
        taskId: Long,
        target: String,
        chunkConnections: Int,
        dualEnabled: Boolean = true,
        cellularNetworkProvider: () -> Network? = { null },
        cellularClientProvider: () -> OkHttpClient? = { null },
        onCellularBytes: (Long) -> Unit = {},
        onProgress: (TorrentProgress) -> Unit,
    ): Result<TorrentDownloadResult> = withContext(Dispatchers.IO) {
        if (!ensureInitialized()) {
            return@withContext Result.failure(IllegalStateException("aria2c BitTorrent engine failed to initialize."))
        }
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val aria2Bin = File(nativeDir, "libaria2c.so")
        if (!aria2Bin.exists()) {
            return@withContext Result.failure(IllegalStateException("aria2c binary not found for this device architecture."))
        }

        val aria2UsrLib = File(context.noBackupFilesDir, "youtubedl-android/packages/aria2c/usr/lib")
        if (!aria2UsrLib.exists() || aria2UsrLib.listFiles().isNullOrEmpty()) {
            // Force re-init once if extracted shared libs were cleared
            initialized = false
            if (!ensureInitialized()) {
                return@withContext Result.failure(IllegalStateException("aria2c shared libraries missing and could not be extracted."))
            }
        }
        val aria2LibPaths = resolveAria2LibPaths()

        val taskDir = File(torrentRoot, "t_$taskId").apply { if (!exists()) mkdirs() }
        val splitCount = chunkConnections.coerceIn(1, 32)
        // aria2c hard-caps --max-connection-per-server at 16 per single server; --split supports 32+.
        val maxConns = splitCount.coerceIn(1, 16)
        val dhtFile = File(aria2StateDir, "dht.dat")
        val dht6File = File(aria2StateDir, "dht6.dat")

        // For http(s):// .torrent URLs, download the .torrent file via OkHttp first so Android TLS/CA certs work 100%
        val effectiveTarget = if (target.startsWith("http://", true) || target.startsWith("https://", true)) {
            val localTorrent = File(taskDir, "source.torrent")
            val downloaded = runCatching {
                val req = Request.Builder()
                    .url(target)
                    .header("User-Agent", LinkInspector.MOBILE_UA)
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("Failed to fetch .torrent file (HTTP ${resp.code})")
                    val bytes = resp.body?.bytes() ?: throw IllegalStateException("Empty .torrent file")
                    if (bytes.isEmpty()) throw IllegalStateException("Empty .torrent file")
                    localTorrent.writeBytes(bytes)
                    localTorrent.absolutePath
                }
            }
            downloaded.getOrElse { err ->
                return@withContext Result.failure(IllegalStateException(err.message ?: "Could not download .torrent file"))
            }
        } else {
            target
        }

        if (!kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive.let { it == null || it }) {
            return@withContext Result.failure(IllegalStateException("Torrent cancelled"))
        }

        val btPort = pickFreePort()
        val rpcPort = pickFreePort(exclude = btPort)
        val rpcSecret = generateRpcSecret()
        val initialTorrentFile = File(taskDir, "source.torrent").takeIf {
            effectiveTarget == it.absolutePath && it.exists()
        }
        var booster: CellularTorrentBooster? = null
        var boosterJob: kotlinx.coroutines.Job? = null
        try {
            val cmd = mutableListOf(
                aria2Bin.absolutePath,
                "--dir=${taskDir.absolutePath}",
                "--continue=true",
                // CRITICAL on Android: /etc/resolv.conf does not exist, so c-ares async DNS fails!
                // Disable async-dns so aria2c uses Android Bionic's system DNS resolver.
                "--async-dns=false",
                "--listen-port=$btPort",
                "--enable-rpc=true",
                "--rpc-listen-port=$rpcPort",
                "--rpc-listen-all=false",
                "--rpc-secret=$rpcSecret",
                "--rpc-allow-origin-all=false",
                "--bt-save-metadata=true",
                "--peer-id-prefix=-AR1360-",
                "--enable-dht=true",
                "--enable-dht6=true",
                "--dht-file-path=${dhtFile.absolutePath}",
                "--dht-file-path6=${dht6File.absolutePath}",
                "--dht-entry-point=router.bittorrent.com:6881",
                "--dht-entry-point=dht.transmissionbt.com:6881",
                "--dht-entry-point6=router.bittorrent.com:6881",
                "--enable-peer-exchange=true",
                "--bt-enable-lpd=true",
                "--bt-tracker=$defaultTrackers",
                "--bt-tracker-connect-timeout=10",
                "--bt-tracker-timeout=10",
                "--bt-require-crypto=false",
                "--bt-min-crypto-level=plain",
                "--bt-max-peers=80",
                "--bt-request-peer-speed-limit=0",
                "--bt-hash-check-seed=false",
                "--seed-time=0",
                "--bt-stop-timeout=300",
                "--max-connection-per-server=$maxConns",
                "--split=$splitCount",
                "--min-split-size=1M",
                "--check-certificate=false",
                "--summary-interval=1",
                "--console-log-level=notice",
                "--allow-overwrite=true",
                "--follow-torrent=true",
                "--file-allocation=none",
                "--user-agent=${LinkInspector.MOBILE_UA}",
                effectiveTarget,
            )

            val pb = ProcessBuilder(cmd)
            pb.directory(taskDir)
            pb.redirectErrorStream(true)
            val env = pb.environment()
            // CRITICAL: Include aria2c's unzipped usr/lib (libgnutls, libxml2, libnettle, libc++_shared, libcares, etc.)
            env["LD_LIBRARY_PATH"] = (aria2LibPaths + listOfNotNull(env["LD_LIBRARY_PATH"]))
                .distinct()
                .joinToString(":")
            env["HOME"] = aria2StateDir.absolutePath
            env["XDG_CACHE_HOME"] = aria2StateDir.absolutePath
            env["TMPDIR"] = context.cacheDir.absolutePath

            val process = pb.start()
            processes[taskId] = process
            activeRpcEndpoints[taskId] = rpcPort to rpcSecret

            // Launch real pure-Kotlin Cellular BitTorrent peer & web-seed booster when Dual Network is enabled
            if (dualEnabled) {
                booster = CellularTorrentBooster(
                    btPort = btPort,
                    rpcPort = rpcPort,
                    rpcSecret = rpcSecret,
                    taskDir = taskDir,
                    initialTorrentFile = initialTorrentFile,
                    magnetOrUrl = target,
                    defaultTrackers = defaultTrackerList,
                    cellularNetworkProvider = cellularNetworkProvider,
                    cellularClientProvider = cellularClientProvider,
                    onCellularBytes = onCellularBytes,
                    onShutdownRequested = { shutdownAria2Rpc(rpcPort, rpcSecret, force = false) },
                )
                activeBoosters[taskId] = booster
                boosterJob = booster.start(CoroutineScope(kotlinx.coroutines.currentCoroutineContext()))
            }

            val lastLines = ArrayDeque<String>(24)
            val rpcWatchShutdownSent = java.util.concurrent.atomic.AtomicBoolean(false)
            val rpcPollerRunning = java.util.concurrent.atomic.AtomicBoolean(false)
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    if (!processes.containsKey(taskId)) break
                    val trimmed = line?.trim().orEmpty()
                    if (trimmed.isNotEmpty()) {
                        if (lastLines.size >= 24) lastLines.removeFirst()
                        lastLines.addLast(trimmed)
                        parseAria2Progress(trimmed)?.let(onProgress)
                        // With --enable-rpc=true, aria2c stays alive after download finishes unless shut down via RPC.
                        // Never shut down on magnet [METADATA] completion — verify via RPC that active/waiting queues are empty!
                        val lineLooksComplete = (
                            trimmed.contains("download complete", ignoreCase = true) ||
                                trimmed.contains("download completed", ignoreCase = true)
                            ) &&
                            !trimmed.contains("[METADATA]", ignoreCase = true) &&
                            !trimmed.contains("metadata", ignoreCase = true) &&
                            !trimmed.contains(".torrent", ignoreCase = true)
                        if (lineLooksComplete && !rpcWatchShutdownSent.get() && rpcPollerRunning.compareAndSet(false, true)) {
                            Thread {
                                try {
                                    Thread.sleep(1500L)
                                    if (processes.containsKey(taskId) && isAria2FinishedAllDownloads(rpcPort, rpcSecret)) {
                                        if (rpcWatchShutdownSent.compareAndSet(false, true)) {
                                            shutdownAria2Rpc(rpcPort, rpcSecret, force = false)
                                        }
                                    }
                                } finally {
                                    rpcPollerRunning.set(false)
                                }
                            }.start()
                        }
                    }
                }
            }

            val exitCode = process.waitFor()
            processes.remove(taskId)
            activeRpcEndpoints.remove(taskId)
            activeBoosters.remove(taskId)?.close()
            boosterJob?.cancel()

            if (exitCode != 0) {
                val tail = lastLines.lastOrNull {
                    it.contains("error", ignoreCase = true) ||
                        it.contains("exception", ignoreCase = true) ||
                        it.contains("cannot link", ignoreCase = true) ||
                        it.contains("failed", ignoreCase = true) ||
                        it.contains("not found", ignoreCase = true)
                } ?: lastLines.lastOrNull() ?: "Exit code $exitCode"
                val friendly = when {
                    exitCode == 2 -> "Torrent timed out waiting for peers/metadata. Try a torrent with active seeders."
                    exitCode == 3 -> "Torrent metadata not found via DHT or trackers (no active peers)."
                    tail.contains("CANNOT LINK", true) -> "Native engine link error: ${tail.take(120)}"
                    else -> "Torrent error ($exitCode): ${tail.take(160)}"
                }
                return@withContext Result.failure(IllegalStateException(friendly))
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
        } catch (e: UnsatisfiedLinkError) {
            processes.remove(taskId)
            Result.failure(IllegalStateException("BitTorrent native engine incompatible with this device: ${e.message ?: "link error"}"))
        } catch (e: Exception) {
            processes.remove(taskId)
            Result.failure(IllegalStateException(e.message ?: "Torrent download error"))
        } finally {
            activeRpcEndpoints.remove(taskId)
            activeBoosters.remove(taskId)?.close()
            boosterJob?.cancel()
            booster?.close()
        }
    }

    fun cancel(taskId: Long) {
        activeBoosters.remove(taskId)?.close()
        activeRpcEndpoints.remove(taskId)?.let { (rpcPort, rpcSecret) ->
            Thread { shutdownAria2Rpc(rpcPort, rpcSecret, force = true) }.start()
        }
        processes.remove(taskId)?.let { proc ->
            runCatching {
                proc.destroy()
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O && proc.isAlive) {
                    proc.destroyForcibly()
                }
            }
        }
    }

    fun deleteTaskFiles(taskId: Long) {
        cancel(taskId)
        runCatching { File(torrentRoot, "t_$taskId").deleteRecursively() }
    }

    internal fun parseAria2Progress(line: String): TorrentProgress? {
        if (!line.contains('%') && !line.contains("DL:") && !line.contains("CN:")) return null
        val pct = Regex("""\((\d{1,3})%\)""").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val peers = Regex("""CN:(\d+)""").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val dlSpeedStr = Regex("""DL:([\d.]+[A-Za-z]+)""").find(line)?.groupValues?.get(1)
        val ulSpeedStr = Regex("""UL:([\d.]+[A-Za-z]+)""").find(line)?.groupValues?.get(1)
        val sizePair = Regex("""([\d.]+[A-Za-z]+)/([\d.]+[A-Za-z]+)""").find(line)

        val doneBytes = sizePair?.groupValues?.get(1)?.let(::parseSizeBytes) ?: 0L
        val totalBytes = sizePair?.groupValues?.get(2)?.let(::parseSizeBytes) ?: -1L
        val speedBps = dlSpeedStr?.let(::parseSizeBytes) ?: 0L
        val uploadBps = ulSpeedStr?.let(::parseSizeBytes) ?: 0L

        return TorrentProgress(
            downloadedBytes = doneBytes,
            totalBytes = totalBytes,
            speedBytesPerSec = speedBps,
            uploadSpeedBytesPerSec = uploadBps,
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
