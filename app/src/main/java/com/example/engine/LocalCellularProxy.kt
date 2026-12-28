package com.example.engine

import android.net.Network
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight in-process HTTP + HTTPS CONNECT loopback proxy bound strictly to a specific
 * Android [Network] (typically Mobile Data). Used so yt-dlp can resolve IP-signed stream URLs
 * (e.g., YouTube googlevideo.com `&ip=...`, Instagram, TikTok) through the Cellular public IP
 * without root or VPN permission.
 */
class LocalCellularProxy(private val network: Network) : Closeable {

    private val closed = AtomicBoolean(false)
    private val serverSocket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
    private val activeSockets = CopyOnWriteArraySet<Socket>()
    private val executor: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "bf-cell-proxy").apply { isDaemon = true }
    }

    val port: Int = serverSocket.localPort
    val proxyUrl: String = "http://127.0.0.1:$port"

    init {
        executor.execute { acceptLoop() }
    }

    private fun acceptLoop() {
        while (!closed.get()) {
            val client = try {
                serverSocket.accept()
            } catch (_: IOException) {
                break
            }
            if (closed.get()) {
                runCatching { client.close() }
                break
            }
            activeSockets.add(client)
            executor.execute { handleClient(client) }
        }
    }

    private fun handleClient(client: Socket) {
        var upstream: Socket? = null
        try {
            client.soTimeout = 20_000
            val cIn = BufferedInputStream(client.getInputStream(), 16 * 1024)
            val cOut = client.getOutputStream()

            val requestLine = readLineAscii(cIn) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.US)
            val target = parts[1]
            val version = parts.getOrNull(2) ?: "HTTP/1.1"

            val headers = mutableListOf<String>()
            while (true) {
                val line = readLineAscii(cIn) ?: break
                if (line.isEmpty()) break
                val lower = line.lowercase(Locale.US)
                if (lower.startsWith("proxy-connection:") || lower.startsWith("proxy-authorization:")) {
                    continue
                }
                headers.add(line)
            }

            if (method == "CONNECT") {
                val colon = target.lastIndexOf(':')
                val host = if (colon > 0) target.substring(0, colon).trim('[', ']') else target.trim('[', ']')
                val dstPort = if (colon > 0) target.substring(colon + 1).toIntOrNull() ?: 443 else 443
                upstream = openUpstream(host, dstPort)
                activeSockets.add(upstream)
                cOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
                cOut.flush()
                relayBidirectional(client, cIn, cOut, upstream)
            } else {
                val uri = runCatching { URI(target) }.getOrNull() ?: return
                val host = uri.host ?: headers.firstOrNull { it.lowercase(Locale.US).startsWith("host:") }
                    ?.substringAfter(':')?.trim()?.substringBefore(':') ?: return
                val dstPort = when {
                    uri.port > 0 -> uri.port
                    uri.scheme.equals("https", true) -> 443
                    else -> 80
                }
                val pathAndQuery = buildString {
                    append(uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
                    if (!uri.rawQuery.isNullOrEmpty()) {
                        append('?')
                        append(uri.rawQuery)
                    }
                }
                upstream = openUpstream(host, dstPort)
                activeSockets.add(upstream)
                val uOut = upstream.getOutputStream()
                val headerBlock = buildString {
                    append("$method $pathAndQuery $version\r\n")
                    var hasHost = false
                    for (h in headers) {
                        if (h.lowercase(Locale.US).startsWith("host:")) hasHost = true
                        if (h.lowercase(Locale.US).startsWith("connection:")) continue
                        append(h).append("\r\n")
                    }
                    if (!hasHost) {
                        append("Host: ").append(host)
                        if (dstPort != 80 && dstPort != 443) append(':').append(dstPort)
                        append("\r\n")
                    }
                    append("Connection: close\r\n\r\n")
                }
                uOut.write(headerBlock.toByteArray(Charsets.US_ASCII))
                uOut.flush()
                relayBidirectional(client, cIn, cOut, upstream)
            }
        } catch (_: Exception) {
            // Best-effort proxy; caller handles failures gracefully
        } finally {
            activeSockets.remove(client)
            runCatching { client.close() }
            if (upstream != null) {
                activeSockets.remove(upstream)
                runCatching { upstream.close() }
            }
        }
    }

    private fun openUpstream(host: String, port: Int): Socket {
        val addrs = network.getAllByName(host)
        var lastErr: IOException? = null
        for (addr in addrs) {
            val s = network.socketFactory.createSocket()
            try {
                s.soTimeout = 20_000
                s.connect(InetSocketAddress(addr, port), 10_000)
                return s
            } catch (e: IOException) {
                lastErr = e
                runCatching { s.close() }
            }
        }
        throw lastErr ?: IOException("Could not resolve/connect $host:$port over bound network")
    }

    private fun relayBidirectional(
        client: Socket,
        cIn: InputStream,
        cOut: OutputStream,
        upstream: Socket,
    ) {
        val uIn = upstream.getInputStream()
        val uOut = upstream.getOutputStream()
        val upPump = executor.submit {
            pipe(cIn, uOut)
            runCatching { upstream.shutdownOutput() }
        }
        pipe(uIn, cOut)
        runCatching { client.shutdownOutput() }
        runCatching { upPump.get() }
    }

    private fun pipe(input: InputStream, output: OutputStream) {
        val buf = ByteArray(16 * 1024)
        try {
            while (!closed.get()) {
                val n = input.read(buf)
                if (n <= 0) break
                output.write(buf, 0, n)
                output.flush()
            }
        } catch (_: IOException) {
            // Connection closed/reset normally
        }
    }

    private fun readLineAscii(input: InputStream): String? {
        val sb = StringBuilder(128)
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > 8192) return null
        }
        return sb.toString()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { serverSocket.close() }
        activeSockets.forEach { s -> runCatching { s.close() } }
        activeSockets.clear()
        executor.shutdownNow()
    }
}
