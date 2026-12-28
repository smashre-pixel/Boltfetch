package com.example.engine

import android.net.Uri
import com.example.data.InspectedLink
import com.example.data.MediaKind
import com.example.data.MediaVariant
import com.example.data.SourceKind
import com.example.util.Formatters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URL
import java.net.URLDecoder
import java.util.Locale

class LinkInspector(
    private val networkManager: DualNetworkManager,
    private val youtubeDLEngine: YoutubeDLEngine,
) {

    private val client: OkHttpClient
        get() = networkManager.getDefaultClient()

    companion object {
        const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    }

    suspend fun inspect(rawInput: String): Result<InspectedLink> = withContext(Dispatchers.IO) {
        val url = Formatters.extractFirstUrl(rawInput)
            ?: return@withContext Result.failure(IllegalArgumentException("Enter a valid http://, https://, or magnet: link"))
        try {
            if (Formatters.isTorrentUrl(url)) {
                val displayName = if (Formatters.isMagnetUrl(url)) {
                    Formatters.extractMagnetDisplayName(url)
                } else {
                    val seg = runCatching {
                        URLDecoder.decode(Uri.parse(url).lastPathSegment.orEmpty(), "UTF-8")
                    }.getOrDefault("")
                    seg.substringBeforeLast(".torrent").ifBlank { "Torrent_${System.currentTimeMillis() % 10000}" }
                }
                val fileName = Formatters.sanitizeFileName(displayName, fallbackExt = "")
                return@withContext Result.success(
                    InspectedLink(
                        originalUrl = url,
                        resolvedUrl = url,
                        title = displayName,
                        fileName = fileName,
                        mimeType = "application/x-bittorrent",
                        mediaKind = MediaKind.ARCHIVE,
                        sourceKind = SourceKind.TORRENT,
                        totalBytes = -1L,
                        supportsRanges = true,
                        hostLabel = "BitTorrent",
                        variants = listOf(
                            MediaVariant(
                                id = "torrent_source",
                                url = url,
                                label = "Torrent",
                                mimeType = "application/x-bittorrent",
                                sourceKind = SourceKind.TORRENT,
                            )
                        ),
                        notice = "BitTorrent via bundled aria2c (DHT + PEX + public trackers).",
                    )
                )
            }
            if (Formatters.isAnalyticsOrTrackerUrl(url)) {
                val embedded = Formatters.extractEmbeddedMediaUrl(url)
                if (embedded != null) {
                    return@withContext inspect(embedded)
                }
                return@withContext Result.failure(
                    IllegalArgumentException("That link is a player tracking ping (not a video file). Open the webpage in Sniffer and play the video to capture the real stream.")
                )
            }
            if (Formatters.isHlsUrl(url)) {
                return@withContext Result.success(inspectHlsPlaylist(url, referer = null))
            }

            // Route social media links directly through real yt-dlp extractor (fast, avoids HTTP 429 HTML probes)
            if (Formatters.isSocialHost(url) && !Formatters.isMediaStreamUrl(url)) {
                val ytResult = youtubeDLEngine.inspect(url)
                if (ytResult.isSuccess) return@withContext ytResult
                // Surface the real yt-dlp diagnostic error for known social sites
                return@withContext ytResult
            }

            val effectiveUrl = Formatters.normalizeCloudDownloadUrl(url)
            val isCloudLink = effectiveUrl != url

            // Probe headers with Range: bytes=0-0 (widely supported and fast)
            val probe = try {
                probeUrl(effectiveUrl, referer = if (isCloudLink) url else null)
            } catch (primaryErr: Exception) {
                val altClient = networkManager.getActiveClients(dualEnabled = true, wifiOnly = false)
                    .map { it.client }
                    .firstOrNull { it !== client }
                if (altClient != null) {
                    probeUrl(effectiveUrl, referer = if (isCloudLink) url else null, clientOverride = altClient)
                } else {
                    throw primaryErr
                }
            }
            val isHtml = probe.mimeType.contains("text/html", ignoreCase = true) ||
                probe.mimeType.contains("application/xhtml", ignoreCase = true)

            if (isHtml) {
                if (Formatters.isGoogleDriveUrl(url)) {
                    return@withContext Result.failure(
                        IllegalStateException("Google Drive returned a webpage or sign-in prompt. Confirm the file is shared publicly or open it in the Sniffer tab.")
                    )
                }
                val ytResult = youtubeDLEngine.inspect(probe.finalUrl)
                if (ytResult.isSuccess) return@withContext ytResult
                return@withContext Result.success(inspectHtmlPage(probe.finalUrl, probe.hostLabel))
            }

            if (probe.mimeType.contains("mpegurl", ignoreCase = true) ||
                Formatters.isHlsUrl(probe.finalUrl)
            ) {
                return@withContext Result.success(inspectHlsPlaylist(probe.finalUrl, referer = url))
            }

            val mediaKind = Formatters.classifyMediaKind(probe.mimeType, probe.fileName)
            val variants = buildDirectVariants(probe.finalUrl, probe.mimeType, mediaKind, probe.totalBytes)

            Result.success(
                InspectedLink(
                    originalUrl = url,
                    resolvedUrl = probe.finalUrl,
                    title = probe.fileName,
                    fileName = probe.fileName,
                    mimeType = probe.mimeType,
                    mediaKind = mediaKind,
                    sourceKind = SourceKind.DIRECT,
                    totalBytes = probe.totalBytes,
                    supportsRanges = probe.supportsRanges,
                    hostLabel = probe.hostLabel,
                    variants = variants,
                    eTag = probe.eTag,
                    notice = if (!probe.supportsRanges && probe.totalBytes > 0L) {
                        "Server does not support byte ranges — falling back to single-stream download."
                    } else null,
                )
            )
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            val isHardDeadLink = e is java.net.UnknownHostException ||
                msg.contains("HTTP 404", ignoreCase = true) ||
                msg.contains("HTTP 410", ignoreCase = true)
            if (isHardDeadLink) {
                Result.failure(e)
            } else {
                // Last-chance attempt with yt-dlp for non-standard video pages (e.g. redirects, 403/429 probes)
                val ytFallback = youtubeDLEngine.inspect(url)
                if (ytFallback.isSuccess) ytFallback else Result.failure(e)
            }
        }
    }

    private data class ProbeResult(
        val finalUrl: String,
        val fileName: String,
        val mimeType: String,
        val totalBytes: Long,
        val supportsRanges: Boolean,
        val hostLabel: String,
        val eTag: String?,
    )

    private fun probeUrl(
        url: String,
        referer: String?,
        useRange: Boolean = true,
        clientOverride: OkHttpClient? = null,
    ): ProbeResult {
        val activeClient = clientOverride ?: client
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", MOBILE_UA)
            .header("Accept", "*/*")
        if (useRange) reqBuilder.header("Range", "bytes=0-0")
        if (!referer.isNullOrBlank()) reqBuilder.header("Referer", referer)

        activeClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (useRange && resp.code in setOf(400, 416, 501)) {
                return probeUrl(url, referer, useRange = false, clientOverride = activeClient)
            }
            val finalUrl = resp.request.url.toString()
            val contentType = resp.header("Content-Type")?.substringBefore(';')?.trim().orEmpty()
                .ifBlank { Formatters.guessMimeType(finalUrl) }
            val contentRange = resp.header("Content-Range")
            val acceptRanges = resp.header("Accept-Ranges")
            val eTag = resp.header("ETag")
            val totalBytes = when {
                resp.code == 206 && contentRange != null && contentRange.contains('/') ->
                    contentRange.substringAfterLast('/').trim().toLongOrNull() ?: -1L
                else -> resp.header("Content-Length")?.toLongOrNull() ?: -1L
            }
            val supportsRanges = resp.code == 206 || acceptRanges.equals("bytes", ignoreCase = true)

            val cdName = parseContentDispositionFilename(resp.header("Content-Disposition"))
            val urlName = runCatching {
                val seg = Uri.parse(finalUrl).lastPathSegment.orEmpty()
                URLDecoder.decode(seg, "UTF-8")
            }.getOrDefault("")
            val ext = extensionForMime(contentType)
            val rawName = when {
                cdName.isNotBlank() -> cdName
                urlName.isNotBlank() -> urlName
                else -> "download_${System.currentTimeMillis() % 100000}.$ext"
            }
            val fileName = Formatters.sanitizeFileName(rawName, fallbackExt = ext)

            return ProbeResult(
                finalUrl = finalUrl,
                fileName = fileName,
                mimeType = contentType,
                totalBytes = totalBytes,
                supportsRanges = supportsRanges,
                hostLabel = Formatters.extractHostLabel(finalUrl),
                eTag = eTag,
            )
        }
    }

    private fun inspectHlsPlaylist(url: String, referer: String?): InspectedLink {
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", MOBILE_UA)
            .header("Accept", "*/*")
        if (!referer.isNullOrBlank()) reqBuilder.header("Referer", referer)

        val (statusCode, contentType, bodyText) = client.newCall(reqBuilder.build()).execute().use { resp ->
            val text = resp.body?.source()?.let { source ->
                source.request(2_000_000L)
                val take = minOf(source.buffer.size, 2_000_000L)
                source.buffer.snapshot(take.toInt()).utf8()
            }.orEmpty()
            Triple(
                resp.code,
                resp.header("Content-Type").orEmpty(),
                text,
            )
        }
        if (statusCode >= 400) {
            throw IllegalStateException("HLS playlist returned HTTP $statusCode. Open the page in Sniffer to capture a fresh link.")
        }
        if (!bodyText.contains("#EXTM3U", ignoreCase = true)) {
            if (contentType.contains("video/", true) || contentType.contains("audio/", true)) {
                throw IllegalStateException("Link is a direct media stream ($contentType), not an HLS playlist.")
            }
            throw IllegalStateException("Link is not a valid HLS (.m3u8) playlist. Open the webpage in Sniffer and play the video once.")
        }

        val hostLabel = Formatters.extractHostLabel(url)
        val rawTitle = runCatching {
            Uri.parse(url).lastPathSegment?.substringBeforeLast('.')?.takeIf { it.isNotBlank() }
        }.getOrNull() ?: "stream_${System.currentTimeMillis() % 10000}"
        val fileName = Formatters.sanitizeFileName(rawTitle, fallbackExt = "ts")

        val variants = parseHlsMasterVariants(bodyText, url)
        val notice = if (variants.isEmpty()) {
            "Media HLS stream detected. Segments will download in parallel across chunks."
        } else {
            "Found ${variants.size} selectable stream quality options from the HLS playlist."
        }

        return InspectedLink(
            originalUrl = url,
            resolvedUrl = url,
            title = rawTitle,
            fileName = fileName,
            mimeType = "video/mp2t",
            mediaKind = MediaKind.VIDEO,
            sourceKind = SourceKind.HLS_STREAM,
            totalBytes = -1L,
            supportsRanges = true,
            hostLabel = hostLabel,
            variants = variants.ifEmpty {
                listOf(
                    MediaVariant(
                        id = "hls_source",
                        url = url,
                        label = "Source Stream",
                        mimeType = "video/mp2t",
                        sourceKind = SourceKind.HLS_STREAM,
                    )
                )
            },
            refererUrl = referer,
            notice = notice,
        )
    }

    fun parseHlsMasterVariants(playlist: String, baseUrl: String): List<MediaVariant> {
        val lines = playlist.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val variants = mutableListOf<MediaVariant>()
        var pendingInf: String? = null

        for (line in lines) {
            if (line.startsWith("#EXT-X-MEDIA:") && line.contains("TYPE=AUDIO", ignoreCase = true)) {
                val uriMatch = Regex("""URI="([^"]+)"""").find(line)?.groupValues?.get(1)
                val nameMatch = Regex("""NAME="([^"]+)"""").find(line)?.groupValues?.get(1) ?: "Audio Track"
                if (uriMatch != null) {
                    val resolved = resolveUrl(baseUrl, uriMatch)
                    variants.add(
                        MediaVariant(
                            id = "hls_audio_${variants.size}",
                            url = resolved,
                            label = "Audio • $nameMatch",
                            mimeType = "audio/aac",
                            isAudioOnly = true,
                            sourceKind = SourceKind.HLS_STREAM,
                        )
                    )
                }
            } else if (line.startsWith("#EXT-X-STREAM-INF:")) {
                pendingInf = line
            } else if (!line.startsWith("#") && pendingInf != null) {
                val inf = pendingInf
                pendingInf = null
                val resMatch = Regex("""RESOLUTION=(\d+)x(\d+)""").find(inf)
                val width = resMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val height = resMatch?.groupValues?.get(2)?.toIntOrNull() ?: 0
                val bw = Regex("""BANDWIDTH=(\d+)""").find(inf)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val codecs = Regex("""CODECS="([^"]+)"""").find(inf)?.groupValues?.get(1).orEmpty()
                val label = when {
                    height >= 2160 -> "4K 2160p"
                    height >= 1440 -> "2K 1440p"
                    height > 0 -> "${height}p"
                    bw > 0 -> Formatters.formatBitrate(bw)
                    else -> "Stream #${variants.size + 1}"
                }
                val resolved = resolveUrl(baseUrl, line)
                variants.add(
                    MediaVariant(
                        id = "hls_${height}_${bw}_${variants.size}",
                        url = resolved,
                        label = label,
                        width = width,
                        height = height,
                        bandwidthBps = bw,
                        codecs = codecs,
                        mimeType = "video/mp2t",
                        sourceKind = SourceKind.HLS_STREAM,
                    )
                )
            }
        }
        return variants.sortedWith(compareBy<MediaVariant> { it.isAudioOnly }.thenByDescending { it.height }.thenByDescending { it.bandwidthBps })
    }

    fun parseHlsSegments(playlist: String, baseUrl: String): List<String> {
        val segments = mutableListOf<String>()
        val lines = playlist.lines().map { it.trim() }
        for (line in lines) {
            if (line.isBlank()) continue
            if (line.startsWith("#EXT-X-MAP:", ignoreCase = true)) {
                val initUri = Regex("""URI="([^"]+)"""").find(line)?.groupValues?.get(1)
                if (!initUri.isNullOrBlank()) {
                    segments.add(resolveUrl(baseUrl, initUri))
                }
                continue
            }
            if (line.startsWith("#")) continue
            segments.add(resolveUrl(baseUrl, line))
        }
        return segments
    }

    private fun inspectHtmlPage(pageUrl: String, hostLabel: String): InspectedLink {
        val req = Request.Builder()
            .url(pageUrl)
            .header("User-Agent", MOBILE_UA)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .build()

        val html = client.newCall(req).execute().use { resp ->
            // Read at most 1.5 MB of HTML to avoid huge pages blowing up memory
            val source = resp.body?.source() ?: return@use ""
            source.request(1_500_000L)
            val take = minOf(source.buffer.size, 1_500_000L)
            source.buffer.snapshot(take.toInt()).utf8()
        }

        val unescaped = html
            .replace("\\u002F", "/")
            .replace("\\u0026", "&")
            .replace("\\/", "/")
            .replace("&amp;", "&")

        val title = extractMetaContent(html, "og:title")
            ?: Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                .find(html)?.groupValues?.get(1)?.replace(Regex("\\s+"), " ")?.trim()
            ?: "$hostLabel Media"

        val thumb = extractMetaContent(html, "og:image")
            ?.let { resolveUrl(pageUrl, it) }

        val candidates = linkedSetOf<String>()
        listOf("og:video:secure_url", "og:video:url", "og:video", "twitter:player:stream", "og:audio")
            .forEach { prop ->
                extractMetaContent(html, prop)?.let { candidates.add(resolveUrl(pageUrl, it)) }
            }

        // JSON-LD contentUrl
        Regex(""""contentUrl"\s*:\s*"(https?://[^"]+)"""", RegexOption.IGNORE_CASE)
            .findAll(unescaped)
            .forEach { candidates.add(it.groupValues[1]) }

        // Direct <video>/<source> src
        Regex("""<(?:video|source)[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html)
            .forEach { candidates.add(resolveUrl(pageUrl, it.groupValues[1])) }

        // Embedded direct .mp4 / .m3u8 / .webm / .mp3 / .m4a URLs
        Regex("""https?://[^\s"'<>\\]+?\.(?:m3u8|mp4|webm|mp3|m4a)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)
            .findAll(unescaped)
            .take(25)
            .forEach { candidates.add(it.value.trimEnd('\\', '"', '\'')) }

        val filtered = candidates.filter { url ->
            url.startsWith("http") && !url.endsWith(".jpg", true) && !url.endsWith(".png", true) && !url.endsWith(".js", true)
        }.distinct()

        val variants = mutableListOf<MediaVariant>()
        for ((idx, mediaUrl) in filtered.take(8).withIndex()) {
            val isHls = mediaUrl.contains(".m3u8", ignoreCase = true)
            val isAudio = mediaUrl.contains(".mp3", ignoreCase = true) ||
                mediaUrl.contains(".m4a", ignoreCase = true) ||
                mediaUrl.contains(".aac", ignoreCase = true)
            val ext = when {
                isHls -> "ts"
                mediaUrl.contains(".webm", true) -> "webm"
                mediaUrl.contains(".mp3", true) -> "mp3"
                mediaUrl.contains(".m4a", true) -> "m4a"
                else -> "mp4"
            }
            val label = when {
                isHls -> "Adaptive HLS #${idx + 1}"
                isAudio -> "Audio (${ext.uppercase(Locale.US)})"
                else -> "Video (${ext.uppercase(Locale.US)}) #${idx + 1}"
            }
            variants.add(
                MediaVariant(
                    id = "page_$idx",
                    url = mediaUrl,
                    label = label,
                    mimeType = Formatters.guessMimeType("file.$ext"),
                    isAudioOnly = isAudio,
                    sourceKind = if (isHls) SourceKind.HLS_STREAM else SourceKind.DIRECT,
                )
            )
        }

        val cleanTitle = Formatters.sanitizeFileName(title, fallbackExt = if (variants.firstOrNull()?.isAudioOnly == true) "m4a" else "mp4")
        val primary = variants.firstOrNull()

        if (primary == null) {
            val notice = if (Formatters.isSocialHost(pageUrl)) {
                "$hostLabel loads protected or JS-rendered video streams. Tap 'Open in Sniffer' below, play the video once, and BoltFetch will capture the real stream URL for chunked download."
            } else {
                "No direct media stream found in static HTML. Try opening this link in the Sniffer browser to intercept dynamic media streams."
            }
            return InspectedLink(
                originalUrl = pageUrl,
                resolvedUrl = pageUrl,
                title = title,
                fileName = cleanTitle,
                mimeType = "text/html",
                mediaKind = MediaKind.VIDEO,
                sourceKind = SourceKind.SOCIAL_PAGE,
                totalBytes = -1L,
                supportsRanges = false,
                thumbnailUrl = thumb,
                hostLabel = hostLabel,
                variants = emptyList(),
                refererUrl = pageUrl,
                notice = notice,
            )
        }

        return InspectedLink(
            originalUrl = pageUrl,
            resolvedUrl = primary.url,
            title = title,
            fileName = cleanTitle,
            mimeType = primary.mimeType,
            mediaKind = if (primary.isAudioOnly) MediaKind.AUDIO else MediaKind.VIDEO,
            sourceKind = primary.sourceKind,
            totalBytes = -1L,
            supportsRanges = true,
            thumbnailUrl = thumb,
            hostLabel = hostLabel,
            variants = variants,
            refererUrl = pageUrl,
            notice = "Extracted ${variants.size} media stream(s) from $hostLabel page.",
        )
    }

    private fun buildDirectVariants(
        url: String,
        mimeType: String,
        mediaKind: MediaKind,
        totalBytes: Long,
    ): List<MediaVariant> {
        val label = when (mediaKind) {
            MediaKind.VIDEO -> "Original Quality"
            MediaKind.AUDIO -> "Original Audio"
            else -> "Original File"
        }
        return listOf(
            MediaVariant(
                id = "direct_source",
                url = url,
                label = label,
                mimeType = mimeType,
                isAudioOnly = mediaKind == MediaKind.AUDIO,
                sourceKind = SourceKind.DIRECT,
                estimatedSizeBytes = totalBytes,
            )
        )
    }

    private fun extractMetaContent(html: String, propertyName: String): String? {
        val pattern1 = Regex(
            """<meta[^>]+(?:property|name)=["']${Regex.escape(propertyName)}["'][^>]+content=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE,
        )
        val pattern2 = Regex(
            """<meta[^>]+content=["']([^"']+)["'][^>]+(?:property|name)=["']${Regex.escape(propertyName)}["']""",
            RegexOption.IGNORE_CASE,
        )
        return pattern1.find(html)?.groupValues?.get(1)
            ?: pattern2.find(html)?.groupValues?.get(1)
    }

    private fun parseContentDispositionFilename(header: String?): String {
        if (header.isNullOrBlank()) return ""
        val utf8Match = Regex("""filename\*\s*=\s*UTF-8''([^;\r\n]+)""", RegexOption.IGNORE_CASE).find(header)
        if (utf8Match != null) {
            return runCatching { URLDecoder.decode(utf8Match.groupValues[1].trim(), "UTF-8") }.getOrDefault("")
        }
        val plainMatch = Regex("""filename\s*=\s*"?([^";\r\n]+)"?""", RegexOption.IGNORE_CASE).find(header)
        return plainMatch?.groupValues?.get(1)?.trim().orEmpty()
    }

    private fun resolveUrl(baseUrl: String, relativeOrAbsolute: String): String {
        val trimmed = relativeOrAbsolute.trim()
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return trimmed
        if (trimmed.startsWith("//")) return "https:$trimmed"
        return runCatching { URL(URL(baseUrl), trimmed).toString() }.getOrDefault(trimmed)
    }

    private fun extensionForMime(mime: String): String = when (mime.lowercase(Locale.US)) {
        "video/mp4" -> "mp4"
        "video/webm" -> "webm"
        "video/x-matroska" -> "mkv"
        "video/quicktime" -> "mov"
        "video/mp2t" -> "ts"
        "audio/mpeg" -> "mp3"
        "audio/mp4" -> "m4a"
        "audio/aac" -> "aac"
        "audio/wav" -> "wav"
        "audio/flac" -> "flac"
        "audio/ogg" -> "ogg"
        "application/pdf" -> "pdf"
        "application/zip" -> "zip"
        "application/vnd.android.package-archive" -> "apk"
        "image/jpeg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        else -> "bin"
    }
}
