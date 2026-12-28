package com.example.engine

import android.net.Network
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.BitSet
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Pure-Kotlin BitTorrent Cellular Peer Booster (zero root, zero VPN).
 *
 * Connects to the local `aria2c` process over `127.0.0.1:<btPort>` as a distinct BEP-3 peer,
 * learns which pieces `aria2c` already owns via BITFIELD/HAVE, then pulls *missing* pieces
 * strictly over Mobile Data from:
 *   1) HTTP/HTTPS web seeds (`url-list` / `ws=`) bound to `cellularClient`, AND
 *   2) External BitTorrent peers discovered from HTTP/HTTPS & BEP-15 UDP trackers bound to `cellularNetwork`.
 *
 * Every piece is SHA-1 verified before being announced to `aria2c` via `HAVE <idx>` and served
 * straight into `aria2c`'s own verified download files. Memory is capped at ~16 MB.
 */
class CellularTorrentBooster(
    private val btPort: Int,
    private val rpcPort: Int,
    private val rpcSecret: String,
    private val taskDir: File,
    private val initialTorrentFile: File?,
    private val magnetOrUrl: String,
    private val defaultTrackers: List<String>,
    private val cellularNetworkProvider: () -> Network?,
    private val cellularClientProvider: () -> OkHttpClient?,
    private val onCellularBytes: (Long) -> Unit,
    private val onShutdownRequested: () -> Unit = {},
) : Closeable {

    companion object {
        private const val TAG = "BoltFetch-BTBoost"
        private const val BLOCK_SIZE = 16 * 1024
        private const val MAX_CACHE_BYTES = 24L * 1024L * 1024L
        private const val MAX_CELLULAR_PEERS = 16
        private const val PEER_RETRY_COOLDOWN_MS = 15_000L
        private const val MSG_CHOKE = 0
        private const val MSG_UNCHOKE = 1
        private const val MSG_INTERESTED = 2
        private const val MSG_NOT_INTERESTED = 3
        private const val MSG_HAVE = 4
        private const val MSG_BITFIELD = 5
        private const val MSG_REQUEST = 6
        private const val MSG_PIECE = 7
        private val PROTOCOL_BYTES = "BitTorrent protocol".toByteArray(Charsets.US_ASCII)
        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
    }

    private val stopped = AtomicBoolean(false)
    private val peerId = ByteArray(20).also { arr ->
        "-BF0160-".toByteArray(Charsets.US_ASCII).copyInto(arr, 0)
        val rand = ByteArray(12)
        SecureRandom().nextBytes(rand)
        rand.copyInto(arr, 8)
    }

    private val localRpcClient = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .build()

    private val activeSockets = Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())
    private val pieceCache = ConcurrentHashMap<Int, ByteArray>()
    private val cachedBytes = AtomicLong(0L)
    private val inFlightPieces = Collections.newSetFromMap(ConcurrentHashMap<Int, Boolean>())
    private val peerLastQueuedMs = ConcurrentHashMap<String, Long>()
    private val peerQueue = LinkedBlockingDeque<Pair<String, Int>>()

    private val stateLock = Any()
    private var aria2Has = BitSet()
    @Volatile private var bridgeOut: DataOutputStream? = null
    @Volatile private var bridgeConnected = false
    private val bridgeWriteLock = Any()

    fun start(scope: CoroutineScope): Job = scope.launch(Dispatchers.IO) {
        try {
            // Always watch aria2c RPC so we shut it down cleanly when the torrent finishes
            // even if metadata never arrived or Mobile Data is OFF.
            val rpcWatcherJob = launch(Dispatchers.IO) { runAria2RpcPeerHarvester() }

            val meta = awaitTorrentMetadata()
            if (meta == null) {
                rpcWatcherJob.join()
                return@launch
            }
            aria2Has = BitSet(meta.pieceCount)
            Log.i(TAG, "Metadata ready: ${meta.pieceCount} pieces (${meta.totalLength} bytes), hash=${meta.infoHashHex.take(12)}")

            // Wait until Mobile Data is connected (re-checks periodically if toggled ON mid-torrent)
            var activeNet: Network? = null
            while (isActive && !stopped.get() && activeNet == null) {
                activeNet = cellularNetworkProvider()
                if (activeNet == null) delay(1200L)
            }
            if (!isActive || stopped.get() || activeNet == null) {
                rpcWatcherJob.join()
                return@launch
            }

            // Connect local BEP-3 bridge to aria2c on 127.0.0.1:<btPort>
            val bridgeJob = launch(Dispatchers.IO) { runAria2BridgeLoop(meta) }

            // Wait briefly for bridge handshake so we know which pieces aria2c already owns
            var waited = 0
            while (isActive && !stopped.get() && !bridgeConnected && waited < 8_000) {
                delay(200L)
                waited += 200
            }

            // Seed web-seed workers (if single-file web-seed URL exists)
            val webSeedJobs = if (meta.isSingleFile && meta.webSeeds.isNotEmpty()) {
                (0 until minOf(4, meta.webSeeds.size * 2)).map { idx ->
                    launch(Dispatchers.IO) {
                        runWebSeedWorker(meta, meta.webSeeds[idx % meta.webSeeds.size])
                    }
                }
            } else emptyList()

            // Announce to ALL HTTP/HTTPS and BEP-15 UDP trackers in PARALLEL strictly over Mobile Data
            val allTrackers = (meta.trackers + defaultTrackers).distinct()
            val trackerJob = launch(Dispatchers.IO) {
                runTrackerAnnounceLoop(meta, allTrackers)
            }

            // Spawn up to MAX_CELLULAR_PEERS concurrent TCP BEP-3 workers strictly over Mobile Data
            val peerJobs = (0 until MAX_CELLULAR_PEERS).map {
                launch(Dispatchers.IO) { runCellularPeerWorker(meta) }
            }

            // Wait until all pieces are owned by aria2c or booster is stopped
            while (isActive && !stopped.get()) {
                val complete = synchronized(stateLock) { aria2Has.cardinality() >= meta.pieceCount }
                if (complete) {
                    delay(800L)
                    onShutdownRequested()
                    break
                }
                delay(800L)
            }

            trackerJob.cancel()
            webSeedJobs.forEach { it.cancel() }
            peerJobs.forEach { it.cancel() }
            bridgeJob.cancel()
            rpcWatcherJob.cancel()
        } catch (_: CancellationException) {
            // Normal stop
        } catch (e: Exception) {
            Log.w(TAG, "Cellular booster stopped gracefully: ${e.message}")
        } finally {
            close()
        }
    }

    private fun enqueuePeer(ip: String, port: Int, prioritize: Boolean = false) {
        if (port !in 1..65535 || ip.isBlank() || ip == "0.0.0.0" || ip.startsWith("127.") || ip == "::1") return
        val key = "$ip:$port"
        val now = System.currentTimeMillis()
        val prev = peerLastQueuedMs[key] ?: 0L
        if (now - prev < PEER_RETRY_COOLDOWN_MS) return
        peerLastQueuedMs[key] = now
        if (prioritize) {
            peerQueue.offerFirst(ip to port)
        } else {
            peerQueue.offerLast(ip to port)
        }
    }

    private fun callAria2Rpc(method: String, extraParams: JSONArray = JSONArray()): JSONObject? = runCatching {
        val params = JSONArray().apply {
            put("token:$rpcSecret")
            for (i in 0 until extraParams.length()) put(extraParams.get(i))
        }
        val body = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", "bf_boost")
            put("method", method)
            put("params", params)
        }.toString().toRequestBody(JSON_TYPE)
        val req = Request.Builder()
            .url("http://127.0.0.1:$rpcPort/jsonrpc")
            .post(body)
            .build()
        localRpcClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) null
            else resp.body?.string()?.let { JSONObject(it) }
        }
    }.getOrNull()

    /**
     * Polls local aria2c JSON-RPC to:
     *  1) Immediately harvest LIVE DHT/PEX/tracker seeders (IPv4 & IPv6!) and prioritize them on Mobile Data.
     *  2) Cleanly call aria2.shutdown once the torrent finishes (since --enable-rpc keeps aria2c alive).
     */
    private suspend fun runAria2RpcPeerHarvester() {
        var sawActiveNonMetadata = false
        var emptyTicksAfterActive = 0
        while (!stopped.get()) {
            val activeJson = callAria2Rpc(
                "aria2.tellActive",
                JSONArray().apply {
                    put(JSONArray().apply {
                        put("gid"); put("status"); put("totalLength"); put("completedLength"); put("bittorrent")
                    })
                },
            )
            val activeArr = activeJson?.optJSONArray("result")
            if (activeArr != null && activeArr.length() > 0) {
                emptyTicksAfterActive = 0
                for (i in 0 until activeArr.length()) {
                    val item = activeArr.optJSONObject(i) ?: continue
                    val gid = item.optString("gid")
                    val total = item.optString("totalLength").toLongOrNull() ?: 0L
                    val hasBtInfo = item.optJSONObject("bittorrent")?.has("info") == true
                    if (hasBtInfo && total > 0L) sawActiveNonMetadata = true
                    if (gid.isNotBlank() && cellularNetworkProvider() != null) {
                        val peersResp = callAria2Rpc("aria2.getPeers", JSONArray().apply { put(gid) })
                        val peersArr = peersResp?.optJSONArray("result")
                        if (peersArr != null) {
                            var added = 0
                            for (j in 0 until peersArr.length()) {
                                val p = peersArr.optJSONObject(j) ?: continue
                                val ip = p.optString("ip")
                                val port = p.optString("port").toIntOrNull() ?: 0
                                val isSeeder = p.optString("seeder") == "true"
                                val isUnchoking = p.optString("peerChoking") == "false"
                                if (ip.isNotBlank() && port in 1..65535) {
                                    enqueuePeer(ip, port, prioritize = isSeeder || isUnchoking)
                                    added++
                                }
                            }
                            if (added > 0) {
                                Log.i(TAG, "Harvested $added live peer(s) from aria2c RPC for Mobile Data")
                            }
                        }
                    }
                }
            } else if (sawActiveNonMetadata) {
                // Verify via tellStopped if the torrent actually completed
                val stoppedJson = callAria2Rpc(
                    "aria2.tellStopped",
                    JSONArray().apply {
                        put(0); put(5)
                        put(JSONArray().apply { put("gid"); put("status"); put("bittorrent") })
                    },
                )
                val stoppedArr = stoppedJson?.optJSONArray("result")
                val hasCompleted = (0 until (stoppedArr?.length() ?: 0)).any { idx ->
                    val o = stoppedArr?.optJSONObject(idx)
                    o?.optString("status") == "complete" && o.optJSONObject("bittorrent")?.has("info") == true
                }
                emptyTicksAfterActive++
                if (hasCompleted || emptyTicksAfterActive >= 4) {
                    Log.i(TAG, "Torrent complete — requesting clean aria2c RPC shutdown")
                    onShutdownRequested()
                    break
                }
            }
            delay(1500L)
        }
    }

    private suspend fun awaitTorrentMetadata(): ParsedTorrentMeta? {
        // Direct .torrent file already downloaded
        val initFile = initialTorrentFile
        if (initFile != null && initFile.exists() && initFile.length() > 0L) {
            runCatching { BencodeParser.parseTorrentFile(initFile.readBytes(), magnetOrUrl) }
                .getOrNull()?.let { return it }
        }
        // Magnet link: watch taskDir for aria2c's --bt-save-metadata=true dump (*.torrent)
        var elapsed = 0
        while (!stopped.get() && elapsed < 120_000) {
            val found = taskDir.listFiles()?.firstOrNull { f ->
                f.isFile && f.name.endsWith(".torrent", ignoreCase = true) &&
                    f.name != "source.torrent" && f.length() > 64L
            }
            if (found != null) {
                val parsed = runCatching { BencodeParser.parseTorrentFile(found.readBytes(), magnetOrUrl) }.getOrNull()
                if (parsed != null) return parsed
            }
            delay(750L)
            elapsed += 750
        }
        return null
    }

    private suspend fun runAria2BridgeLoop(meta: ParsedTorrentMeta) {
        while (!stopped.get()) {
            var socket: Socket? = null
            try {
                socket = Socket()
                socket.tcpNoDelay = true
                socket.soTimeout = 60_000
                socket.connect(InetSocketAddress("127.0.0.1", btPort), 5_000)
                activeSockets.add(socket)

                val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 64 * 1024))
                val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 64 * 1024))

                // Handshake with aria2c
                sendHandshake(output, meta.infoHash)
                val remoteHash = readHandshake(input) ?: throw IOException("aria2c rejected local handshake")
                if (!remoteHash.contentEquals(meta.infoHash)) {
                    throw IOException("info_hash mismatch on local bridge")
                }

                synchronized(bridgeWriteLock) {
                    bridgeOut = output
                    bridgeConnected = true
                }
                // Immediately unchoke aria2c so it can request verified cellular pieces anytime
                sendSimpleMessage(output, MSG_UNCHOKE)
                // Re-announce any pieces we already have cached
                pieceCache.keys.forEach { idx -> sendHave(output, idx) }

                while (!stopped.get()) {
                    val msgLen = try {
                        input.readInt()
                    } catch (_: java.net.SocketTimeoutException) {
                        sendKeepAlive(output)
                        continue
                    }
                    if (msgLen == 0) continue
                    if (msgLen < 0 || msgLen > 4 * 1024 * 1024) break

                    val msgId = input.readUnsignedByte()
                    val payloadLen = msgLen - 1
                    when (msgId) {
                        MSG_HAVE -> {
                            if (payloadLen == 4) {
                                val idx = input.readInt()
                                if (idx in 0 until meta.pieceCount) {
                                    synchronized(stateLock) { aria2Has.set(idx) }
                                    inFlightPieces.remove(idx)
                                    val evicted = pieceCache.remove(idx)
                                    if (evicted != null) {
                                        cachedBytes.addAndGet(-evicted.size.toLong())
                                    }
                                }
                            } else {
                                skipFully(input, payloadLen)
                            }
                        }
                        MSG_BITFIELD -> {
                            val bf = ByteArray(payloadLen)
                            input.readFully(bf)
                            synchronized(stateLock) {
                                for (i in 0 until meta.pieceCount) {
                                    val byteIdx = i ushr 3
                                    val bitMask = 0x80 ushr (i and 7)
                                    if (byteIdx < bf.size && (bf[byteIdx].toInt() and bitMask) != 0) {
                                        aria2Has.set(i)
                                        val evicted = pieceCache.remove(i)
                                        if (evicted != null) {
                                            cachedBytes.addAndGet(-evicted.size.toLong())
                                        }
                                    }
                                }
                            }
                        }
                        MSG_REQUEST -> {
                            if (payloadLen == 12) {
                                val idx = input.readInt()
                                val begin = input.readInt()
                                val length = input.readInt()
                                val piece = pieceCache[idx]
                                if (piece != null && begin >= 0 && length > 0 && begin + length <= piece.size) {
                                    sendPieceBlock(output, idx, begin, piece, length)
                                    onCellularBytes(length.toLong())
                                }
                            } else {
                                skipFully(input, payloadLen)
                            }
                        }
                        else -> {
                            if (payloadLen > 0) skipFully(input, payloadLen)
                        }
                    }
                }
            } catch (_: Exception) {
                // Retry bridge briefly while aria2c is starting up or restarting socket
            } finally {
                synchronized(bridgeWriteLock) {
                    bridgeConnected = false
                    bridgeOut = null
                }
                if (socket != null) {
                    activeSockets.remove(socket)
                    runCatching { socket.close() }
                }
            }
            if (!stopped.get()) delay(1500L)
        }
    }

    private suspend fun runTrackerAnnounceLoop(meta: ParsedTorrentMeta, trackers: List<String>) {
        while (!stopped.get()) {
            val cellNet = cellularNetworkProvider()
            val cellClient = cellularClientProvider()
            if (cellNet != null) {
                // Query ALL HTTP/HTTPS and UDP trackers in PARALLEL so slow/blocked UDP trackers
                // never stall peer discovery for 40+ seconds!
                coroutineScope {
                    trackers.map { tr ->
                        async(Dispatchers.IO) {
                            runCatching {
                                when {
                                    tr.startsWith("http://", true) || tr.startsWith("https://", true) ->
                                        if (cellClient != null) queryHttpTracker(cellClient, tr, meta) else emptyList()
                                    tr.startsWith("udp://", true) ->
                                        queryUdpTracker(cellNet, tr, meta)
                                    else -> emptyList()
                                }
                            }.getOrDefault(emptyList())
                        }
                    }.awaitAll().flatten().forEach { (ip, port) ->
                        enqueuePeer(ip, port, prioritize = false)
                    }
                }
            }
            delay(20_000L)
        }
    }

    private fun queryHttpTracker(
        client: OkHttpClient,
        trackerUrl: String,
        meta: ParsedTorrentMeta,
    ): List<Pair<String, Int>> {
        val sep = if (trackerUrl.contains('?')) '&' else '?'
        val encodedHash = BencodeParser.urlEncodeBytes(meta.infoHash)
        val encodedPeer = BencodeParser.urlEncodeBytes(peerId)
        val left = meta.totalLength
        val url = "$trackerUrl${sep}info_hash=$encodedHash&peer_id=$encodedPeer&port=6881&uploaded=0&downloaded=0&left=$left&compact=1&numwant=60"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "BoltFetch/1.6")
            .build()
        return client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use emptyList()
            val body = resp.body?.bytes() ?: return@use emptyList()
            val dict = BencodeParser.parse(body)?.first as? BencodeParser.BVal.BDict ?: return@use emptyList()
            val out = mutableListOf<Pair<String, Int>>()
            when (val peersVal = dict.map["peers"]) {
                is BencodeParser.BVal.BBytes -> out.addAll(BencodeParser.parseCompactPeersV4(peersVal.value))
                is BencodeParser.BVal.BList -> out.addAll(BencodeParser.parseDictPeers(peersVal.items))
                else -> Unit
            }
            when (val peers6Val = dict.map["peers6"]) {
                is BencodeParser.BVal.BBytes -> out.addAll(BencodeParser.parseCompactPeersV6(peers6Val.value))
                else -> Unit
            }
            out
        }
    }

    private fun queryUdpTracker(
        network: Network,
        trackerUrl: String,
        meta: ParsedTorrentMeta,
    ): List<Pair<String, Int>> {
        val uri = runCatching { URI(trackerUrl) }.getOrNull() ?: return emptyList()
        val host = uri.host ?: return emptyList()
        val port = if (uri.port > 0) uri.port else 80
        val addr = network.getAllByName(host).firstOrNull() ?: return emptyList()

        val ds = DatagramSocket()
        return try {
            network.bindSocket(ds)
            ds.soTimeout = 4_000

            // Step 1: BEP-15 connect request
            val txId1 = Random.nextInt()
            val connectReq = ByteBuffer.allocate(16).apply {
                putLong(0x41727101980L)
                putInt(0) // action = connect
                putInt(txId1)
            }.array()
            ds.send(DatagramPacket(connectReq, connectReq.size, addr, port))

            val connectBuf = ByteArray(16)
            val connectResp = DatagramPacket(connectBuf, connectBuf.size)
            ds.receive(connectResp)
            val cb = ByteBuffer.wrap(connectBuf)
            if (cb.int != 0 || cb.int != txId1) return emptyList()
            val connId = cb.long

            // Step 2: BEP-15 announce request
            val txId2 = Random.nextInt()
            val annReq = ByteBuffer.allocate(98).apply {
                putLong(connId)
                putInt(1) // action = announce
                putInt(txId2)
                put(meta.infoHash)
                put(peerId)
                putLong(0L) // downloaded
                putLong(meta.totalLength) // left
                putLong(0L) // uploaded
                putInt(0) // event
                putInt(0) // IP address default
                putInt(Random.nextInt()) // key
                putInt(50) // num_want
                putShort(6881.toShort()) // port
            }.array()
            ds.send(DatagramPacket(annReq, annReq.size, addr, port))

            val annBuf = ByteArray(2048)
            val annResp = DatagramPacket(annBuf, annBuf.size)
            ds.receive(annResp)
            if (annResp.length < 20) return emptyList()
            val ab = ByteBuffer.wrap(annBuf, 0, annResp.length)
            if (ab.int != 1 || ab.int != txId2) return emptyList()
            ab.position(20)
            val peersBytes = ByteArray(annResp.length - 20)
            ab.get(peersBytes)
            BencodeParser.parseCompactPeersV4(peersBytes)
        } catch (_: Exception) {
            emptyList()
        } finally {
            runCatching { ds.close() }
        }
    }

    private suspend fun runWebSeedWorker(meta: ParsedTorrentMeta, seedUrl: String) {
        while (!stopped.get()) {
            val cellClient = cellularClientProvider()
            if (cellClient == null || !bridgeConnected || cachedBytes.get() >= MAX_CACHE_BYTES) {
                delay(500L)
                continue
            }
            val pieceIdx = claimNextPiece(meta, peerHas = null) ?: run {
                delay(400L)
                continue
            }
            try {
                val start = pieceIdx.toLong() * meta.pieceLength
                val size = meta.pieceSize(pieceIdx)
                val end = start + size - 1L
                val req = Request.Builder()
                    .url(seedUrl)
                    .header("Range", "bytes=$start-$end")
                    .header("User-Agent", LinkInspector.MOBILE_UA)
                    .build()
                val bytes = cellClient.newCall(req).execute().use { resp ->
                    if (resp.code != 206 && !resp.isSuccessful) null
                    else resp.body?.bytes()
                }
                if (bytes != null && bytes.size == size && verifyAndPublishPiece(meta, pieceIdx, bytes)) {
                    // Published successfully to aria2c!
                } else {
                    inFlightPieces.remove(pieceIdx)
                    delay(1000L)
                }
            } catch (_: Exception) {
                inFlightPieces.remove(pieceIdx)
                delay(1500L)
            }
        }
    }

    private suspend fun runCellularPeerWorker(meta: ParsedTorrentMeta) {
        while (!stopped.get()) {
            val cellNet = cellularNetworkProvider()
            if (cellNet == null || !bridgeConnected) {
                delay(800L)
                continue
            }
            val peer = peerQueue.poll() ?: run {
                delay(500L)
                continue
            }
            connectAndPullFromPeer(cellNet, meta, peer.first, peer.second)
        }
    }

    private suspend fun connectAndPullFromPeer(
        network: Network,
        meta: ParsedTorrentMeta,
        ip: String,
        port: Int,
    ) {
        var socket: Socket? = null
        var currentPiece = -1
        try {
            socket = network.socketFactory.createSocket()
            socket.tcpNoDelay = true
            socket.soTimeout = 12_000
            socket.connect(InetSocketAddress(InetAddress.getByName(ip), port), 6_000)
            activeSockets.add(socket)

            val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 64 * 1024))
            val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 16 * 1024))

            sendHandshake(output, meta.infoHash)
            val remoteHash = readHandshake(input) ?: return
            if (!remoteHash.contentEquals(meta.infoHash)) return

            val peerHas = BitSet(meta.pieceCount)
            var peerChoking = true
            sendSimpleMessage(output, MSG_INTERESTED)

            var pieceBuf: ByteArray? = null
            var receivedBlocks = 0
            var totalBlocks = 0
            var nextReqOffset = 0
            var inFlightBlocks = 0
            var consecutiveTimeouts = 0

            while (!stopped.get() && bridgeConnected) {
                // Respect bounded RAM cache
                if (cachedBytes.get() >= MAX_CACHE_BYTES && currentPiece < 0) {
                    delay(300L)
                    continue
                }

                // Pick next piece & pipeline up to 16 blocks when unchoked
                if (!peerChoking) {
                    if (currentPiece < 0) {
                        val picked = claimNextPiece(meta, peerHas)
                        if (picked != null) {
                            currentPiece = picked
                            val size = meta.pieceSize(picked)
                            pieceBuf = ByteArray(size)
                            receivedBlocks = 0
                            totalBlocks = (size + BLOCK_SIZE - 1) / BLOCK_SIZE
                            nextReqOffset = 0
                            inFlightBlocks = 0
                        }
                    }
                    val buf = pieceBuf
                    while (currentPiece >= 0 && buf != null && inFlightBlocks < 16 && nextReqOffset < buf.size) {
                        val reqLen = minOf(BLOCK_SIZE, buf.size - nextReqOffset)
                        sendRequest(output, currentPiece, nextReqOffset, reqLen)
                        nextReqOffset += reqLen
                        inFlightBlocks++
                    }
                    output.flush()
                }

                val msgLen = try {
                    val v = input.readInt()
                    consecutiveTimeouts = 0
                    v
                } catch (_: java.net.SocketTimeoutException) {
                    consecutiveTimeouts++
                    if (peerChoking || consecutiveTimeouts >= 2 || currentPiece < 0) return
                    continue
                }
                if (msgLen == 0) continue
                if (msgLen < 0 || msgLen > 2 * 1024 * 1024) return

                val msgId = input.readUnsignedByte()
                val payloadLen = msgLen - 1
                when (msgId) {
                    MSG_CHOKE -> {
                        peerChoking = true
                        if (currentPiece >= 0 && receivedBlocks == 0) {
                            inFlightPieces.remove(currentPiece)
                            currentPiece = -1
                            pieceBuf = null
                        }
                    }
                    MSG_UNCHOKE -> {
                        peerChoking = false
                    }
                    MSG_HAVE -> {
                        if (payloadLen == 4) {
                            val idx = input.readInt()
                            if (idx in 0 until meta.pieceCount) peerHas.set(idx)
                        } else skipFully(input, payloadLen)
                    }
                    MSG_BITFIELD -> {
                        val bf = ByteArray(payloadLen)
                        input.readFully(bf)
                        for (i in 0 until meta.pieceCount) {
                            val byteIdx = i ushr 3
                            val bitMask = 0x80 ushr (i and 7)
                            if (byteIdx < bf.size && (bf[byteIdx].toInt() and bitMask) != 0) {
                                peerHas.set(i)
                            }
                        }
                    }
                    MSG_PIECE -> {
                        if (payloadLen < 8) {
                            skipFully(input, payloadLen)
                            return
                        }
                        val idx = input.readInt()
                        val begin = input.readInt()
                        val dataLen = payloadLen - 8
                        val buf = pieceBuf
                        if (idx == currentPiece && buf != null && begin >= 0 && begin + dataLen <= buf.size) {
                            input.readFully(buf, begin, dataLen)
                            receivedBlocks++
                            inFlightBlocks = (inFlightBlocks - 1).coerceAtLeast(0)
                            if (receivedBlocks >= totalBlocks) {
                                verifyAndPublishPiece(meta, idx, buf)
                                currentPiece = -1
                                pieceBuf = null
                                receivedBlocks = 0
                                totalBlocks = 0
                                nextReqOffset = 0
                                inFlightBlocks = 0
                            }
                        } else {
                            skipFully(input, dataLen)
                        }
                    }
                    14 -> { // BEP-6 HAVE_ALL
                        if (payloadLen == 0) peerHas.set(0, meta.pieceCount)
                        else skipFully(input, payloadLen)
                    }
                    15 -> { // BEP-6 HAVE_NONE
                        if (payloadLen > 0) skipFully(input, payloadLen)
                    }
                    else -> if (payloadLen > 0) skipFully(input, payloadLen)
                }
            }
        } catch (_: Exception) {
            // Normal peer disconnect / NAT timeout on mobile data
        } finally {
            if (currentPiece >= 0) inFlightPieces.remove(currentPiece)
            if (socket != null) {
                activeSockets.remove(socket)
                runCatching { socket.close() }
            }
        }
    }

    private fun claimNextPiece(meta: ParsedTorrentMeta, peerHas: BitSet?): Int? {
        synchronized(stateLock) {
            // Walk from a random position (biased toward the tail) so Mobile Data avoids colliding
            // with sequential pieces Wi-Fi/aria2c is currently pulling!
            val count = meta.pieceCount
            if (count <= 0) return null
            val start = Random.nextInt(count)
            for (offset in 0 until count) {
                val idx = (start + offset) % count
                if (aria2Has.get(idx)) continue
                if (pieceCache.containsKey(idx)) continue
                if (inFlightPieces.contains(idx)) continue
                if (peerHas != null && !peerHas.get(idx)) continue
                inFlightPieces.add(idx)
                return idx
            }
        }
        return null
    }

    private fun verifyAndPublishPiece(meta: ParsedTorrentMeta, index: Int, data: ByteArray): Boolean {
        val digest = MessageDigest.getInstance("SHA-1").digest(data)
        val ok = digest.contentEquals(meta.pieceHashes[index])
        if (!ok) {
            inFlightPieces.remove(index)
            return false
        }
        val alreadyOwned = synchronized(stateLock) { aria2Has.get(index) }
        if (alreadyOwned) {
            inFlightPieces.remove(index)
            return false
        }
        pieceCache[index] = data
        cachedBytes.addAndGet(data.size.toLong())
        inFlightPieces.remove(index)
        synchronized(bridgeWriteLock) {
            val out = bridgeOut
            if (out != null) {
                runCatching { sendHave(out, index) }
            }
        }
        return true
    }

    private fun sendHandshake(out: DataOutputStream, infoHash: ByteArray) {
        out.writeByte(PROTOCOL_BYTES.size)
        out.write(PROTOCOL_BYTES)
        out.write(ByteArray(8)) // reserved
        out.write(infoHash)
        out.write(peerId)
        out.flush()
    }

    private fun readHandshake(input: DataInputStream): ByteArray? {
        val pstrlen = input.readUnsignedByte()
        if (pstrlen != 19) return null
        val pstr = ByteArray(19)
        input.readFully(pstr)
        if (!pstr.contentEquals(PROTOCOL_BYTES)) return null
        skipFully(input, 8) // reserved
        val infoHash = ByteArray(20)
        input.readFully(infoHash)
        skipFully(input, 20) // peer_id
        return infoHash
    }

    private fun sendKeepAlive(out: DataOutputStream) {
        synchronized(bridgeWriteLock) {
            out.writeInt(0)
            out.flush()
        }
    }

    private fun sendSimpleMessage(out: DataOutputStream, msgId: Int) {
        synchronized(bridgeWriteLock) {
            out.writeInt(1)
            out.writeByte(msgId)
            out.flush()
        }
    }

    private fun sendHave(out: DataOutputStream, pieceIndex: Int) {
        synchronized(bridgeWriteLock) {
            out.writeInt(5)
            out.writeByte(MSG_HAVE)
            out.writeInt(pieceIndex)
            out.flush()
        }
    }

    private fun sendRequest(out: DataOutputStream, index: Int, begin: Int, length: Int) {
        out.writeInt(13)
        out.writeByte(MSG_REQUEST)
        out.writeInt(index)
        out.writeInt(begin)
        out.writeInt(length)
    }

    private fun sendPieceBlock(out: DataOutputStream, index: Int, begin: Int, piece: ByteArray, length: Int) {
        synchronized(bridgeWriteLock) {
            out.writeInt(9 + length)
            out.writeByte(MSG_PIECE)
            out.writeInt(index)
            out.writeInt(begin)
            out.write(piece, begin, length)
            out.flush()
        }
    }

    private fun skipFully(input: DataInputStream, count: Int) {
        var left = count
        val tmp = ByteArray(minOf(left, 8192).coerceAtLeast(1))
        while (left > 0) {
            val r = input.read(tmp, 0, minOf(tmp.size, left))
            if (r <= 0) throw IOException("EOF while skipping")
            left -= r
        }
    }

    override fun close() {
        if (!stopped.compareAndSet(false, true)) return
        activeSockets.forEach { runCatching { it.close() } }
        activeSockets.clear()
        pieceCache.clear()
        cachedBytes.set(0L)
        inFlightPieces.clear()
    }
}
