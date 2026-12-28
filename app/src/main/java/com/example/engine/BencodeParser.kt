package com.example.engine

import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.security.MessageDigest

internal data class TorrentFileEntry(
    val path: String,
    val length: Long,
)

internal data class ParsedTorrentMeta(
    val infoHash: ByteArray,
    val infoHashHex: String,
    val pieceLength: Long,
    val pieceCount: Int,
    val pieceHashes: List<ByteArray>,
    val totalLength: Long,
    val files: List<TorrentFileEntry>,
    val trackers: List<String>,
    val webSeeds: List<String>,
    val isSingleFile: Boolean,
) {
    fun pieceSize(index: Int): Int {
        if (index < 0 || index >= pieceCount) return 0
        if (index == pieceCount - 1) {
            val rem = totalLength - (index.toLong() * pieceLength)
            return rem.coerceIn(0L, pieceLength).toInt()
        }
        return pieceLength.toInt()
    }
}

/**
 * Minimal, zero-dependency bencode parser and .torrent metadata extractor.
 * Computes the exact SHA-1 info_hash over the raw bencoded `info` dictionary slice.
 */
internal object BencodeParser {

    sealed class BVal {
        data class BInt(val value: Long) : BVal()
        data class BBytes(val value: ByteArray) : BVal() {
            fun asUtf8(): String = String(value, Charsets.UTF_8)
        }
        data class BList(val items: List<BVal>) : BVal()
        data class BDict(
            val map: Map<String, BVal>,
            val rawStart: Int,
            val rawEnd: Int,
        ) : BVal()
    }

    fun parse(data: ByteArray, offset: Int = 0): Pair<BVal, Int>? {
        if (offset >= data.size) return null
        return when (data[offset].toInt().toChar()) {
            'i' -> {
                val end = indexOf(data, 'e'.code.toByte(), offset + 1)
                if (end < 0) return null
                val num = String(data, offset + 1, end - offset - 1, Charsets.US_ASCII).toLongOrNull() ?: return null
                BVal.BInt(num) to (end + 1)
            }
            'l' -> {
                val items = mutableListOf<BVal>()
                var cur = offset + 1
                while (cur < data.size && data[cur].toInt().toChar() != 'e') {
                    val (v, next) = parse(data, cur) ?: return null
                    items.add(v)
                    cur = next
                }
                if (cur >= data.size) return null
                BVal.BList(items) to (cur + 1)
            }
            'd' -> {
                val map = LinkedHashMap<String, BVal>()
                var cur = offset + 1
                while (cur < data.size && data[cur].toInt().toChar() != 'e') {
                    val (k, afterKey) = parseBytes(data, cur) ?: return null
                    val (v, afterVal) = parse(data, afterKey) ?: return null
                    map[k.asUtf8()] = v
                    cur = afterVal
                }
                if (cur >= data.size) return null
                BVal.BDict(map, offset, cur + 1) to (cur + 1)
            }
            in '0'..'9' -> parseBytes(data, offset)
            else -> null
        }
    }

    private fun parseBytes(data: ByteArray, offset: Int): Pair<BVal.BBytes, Int>? {
        val colon = indexOf(data, ':'.code.toByte(), offset)
        if (colon <= offset) return null
        val len = String(data, offset, colon - offset, Charsets.US_ASCII).toIntOrNull() ?: return null
        if (len < 0) return null
        val start = colon + 1
        val end = start + len
        if (end > data.size) return null
        return BVal.BBytes(data.copyOfRange(start, end)) to end
    }

    private fun indexOf(data: ByteArray, needle: Byte, from: Int): Int {
        for (i in from until data.size) {
            if (data[i] == needle) return i
        }
        return -1
    }

    fun parseTorrentFile(data: ByteArray, magnetFallback: String? = null): ParsedTorrentMeta? {
        val root = parse(data)?.first as? BVal.BDict ?: return null
        // Support both full .torrent files (with root["info"]) and aria2c metadata dumps
        val infoDict = (root.map["info"] as? BVal.BDict) ?: run {
            if (root.map.containsKey("pieces") && root.map.containsKey("piece length")) root else return null
        }

        val infoBytes = data.copyOfRange(infoDict.rawStart, infoDict.rawEnd)
        val infoHash = MessageDigest.getInstance("SHA-1").digest(infoBytes)
        val infoHashHex = infoHash.joinToString("") { "%02x".format(it) }

        val pieceLength = (infoDict.map["piece length"] as? BVal.BInt)?.value ?: return null
        val piecesRaw = (infoDict.map["pieces"] as? BVal.BBytes)?.value ?: return null
        if (pieceLength <= 0L || piecesRaw.isEmpty() || piecesRaw.size % 20 != 0) return null

        val pieceCount = piecesRaw.size / 20
        val pieceHashes = ArrayList<ByteArray>(pieceCount)
        for (i in 0 until pieceCount) {
            pieceHashes.add(piecesRaw.copyOfRange(i * 20, i * 20 + 20))
        }

        val singleLength = (infoDict.map["length"] as? BVal.BInt)?.value
        val filesList = mutableListOf<TorrentFileEntry>()
        val totalLength: Long
        val isSingleFile: Boolean
        if (singleLength != null && singleLength > 0L) {
            val name = (infoDict.map["name"] as? BVal.BBytes)?.asUtf8() ?: "file"
            filesList.add(TorrentFileEntry(name, singleLength))
            totalLength = singleLength
            isSingleFile = true
        } else {
            val rawFiles = (infoDict.map["files"] as? BVal.BList)?.items ?: return null
            var sum = 0L
            for (item in rawFiles) {
                val fd = item as? BVal.BDict ?: continue
                val len = (fd.map["length"] as? BVal.BInt)?.value ?: continue
                val pathParts = (fd.map["path"] as? BVal.BList)?.items
                    ?.mapNotNull { (it as? BVal.BBytes)?.asUtf8() }
                    .orEmpty()
                if (len >= 0L && pathParts.isNotEmpty()) {
                    filesList.add(TorrentFileEntry(pathParts.joinToString("/"), len))
                    sum += len
                }
            }
            if (sum <= 0L) return null
            totalLength = sum
            isSingleFile = false
        }

        val trackers = linkedSetOf<String>()
        (root.map["announce"] as? BVal.BBytes)?.asUtf8()?.takeIf { it.isNotBlank() }?.let(trackers::add)
        (root.map["announce-list"] as? BVal.BList)?.items?.forEach { tier ->
            (tier as? BVal.BList)?.items?.forEach { entry ->
                (entry as? BVal.BBytes)?.asUtf8()?.takeIf { it.isNotBlank() }?.let(trackers::add)
            }
        }

        val webSeeds = linkedSetOf<String>()
        when (val ul = root.map["url-list"]) {
            is BVal.BBytes -> ul.asUtf8().takeIf { it.startsWith("http", true) }?.let(webSeeds::add)
            is BVal.BList -> ul.items.forEach { item ->
                (item as? BVal.BBytes)?.asUtf8()?.takeIf { it.startsWith("http", true) }?.let(webSeeds::add)
            }
            else -> Unit
        }

        if (!magnetFallback.isNullOrBlank() && magnetFallback.startsWith("magnet:", true)) {
            extractMagnetParams(magnetFallback, "tr").forEach(trackers::add)
            extractMagnetParams(magnetFallback, "ws").filter { it.startsWith("http", true) }.forEach(webSeeds::add)
        }

        return ParsedTorrentMeta(
            infoHash = infoHash,
            infoHashHex = infoHashHex,
            pieceLength = pieceLength,
            pieceCount = pieceCount,
            pieceHashes = pieceHashes,
            totalLength = totalLength,
            files = filesList,
            trackers = trackers.toList(),
            webSeeds = webSeeds.toList(),
            isSingleFile = isSingleFile,
        )
    }

    fun extractMagnetParams(magnetUri: String, paramKey: String): List<String> {
        val qIdx = magnetUri.indexOf('?')
        if (qIdx < 0) return emptyList()
        val query = magnetUri.substring(qIdx + 1)
        val out = mutableListOf<String>()
        query.split('&').forEach { part ->
            val eq = part.indexOf('=')
            if (eq > 0 && part.substring(0, eq).equals(paramKey, ignoreCase = true)) {
                val decoded = runCatching { URLDecoder.decode(part.substring(eq + 1), "UTF-8") }.getOrNull()
                if (!decoded.isNullOrBlank()) out.add(decoded)
            }
        }
        return out
    }

    fun urlEncodeBytes(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 3)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            val isUnreserved = (v in 'A'.code..'Z'.code) ||
                (v in 'a'.code..'z'.code) ||
                (v in '0'.code..'9'.code) ||
                v == '-'.code || v == '_'.code || v == '.'.code || v == '~'.code
            if (isUnreserved) {
                sb.append(v.toChar())
            } else {
                sb.append('%')
                sb.append("0123456789ABCDEF"[v ushr 4])
                sb.append("0123456789ABCDEF"[v and 0x0F])
            }
        }
        return sb.toString()
    }

    fun parseCompactPeersV4(bytes: ByteArray): List<Pair<String, Int>> {
        val out = mutableListOf<Pair<String, Int>>()
        var i = 0
        while (i + 6 <= bytes.size) {
            val ip = "${bytes[i].toInt() and 0xFF}.${bytes[i + 1].toInt() and 0xFF}.${bytes[i + 2].toInt() and 0xFF}.${bytes[i + 3].toInt() and 0xFF}"
            val port = ((bytes[i + 4].toInt() and 0xFF) shl 8) or (bytes[i + 5].toInt() and 0xFF)
            if (port in 1..65535 && ip != "0.0.0.0" && !ip.startsWith("127.")) {
                out.add(ip to port)
            }
            i += 6
        }
        return out
    }

    fun parseCompactPeersV6(bytes: ByteArray): List<Pair<String, Int>> {
        val out = mutableListOf<Pair<String, Int>>()
        var i = 0
        while (i + 18 <= bytes.size) {
            val addrBytes = bytes.copyOfRange(i, i + 16)
            val port = ((bytes[i + 16].toInt() and 0xFF) shl 8) or (bytes[i + 17].toInt() and 0xFF)
            val ip = runCatching { java.net.InetAddress.getByAddress(addrBytes).hostAddress }.getOrNull()
            if (!ip.isNullOrBlank() && port in 1..65535 && !ip.startsWith("::1") && ip != "::") {
                out.add(ip to port)
            }
            i += 18
        }
        return out
    }

    fun parseDictPeers(items: List<BVal>): List<Pair<String, Int>> {
        val out = mutableListOf<Pair<String, Int>>()
        for (item in items) {
            val d = item as? BVal.BDict ?: continue
            val ip = (d.map["ip"] as? BVal.BBytes)?.asUtf8() ?: continue
            val port = (d.map["port"] as? BVal.BInt)?.value?.toInt() ?: continue
            if (port in 1..65535 && !ip.startsWith("127.")) {
                out.add(ip to port)
            }
        }
        return out
    }

    fun readBytesExact(out: ByteArrayOutputStream, input: java.io.InputStream, len: Int): Boolean {
        out.reset()
        val buf = ByteArray(minOf(len, 16 * 1024))
        var left = len
        while (left > 0) {
            val r = input.read(buf, 0, minOf(buf.size, left))
            if (r <= 0) return false
            out.write(buf, 0, r)
            left -= r
        }
        return true
    }
}
