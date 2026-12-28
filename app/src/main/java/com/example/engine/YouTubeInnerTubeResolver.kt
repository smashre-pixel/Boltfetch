package com.example.engine

import android.net.Uri
import android.util.Log
import com.example.data.InspectedLink
import com.example.data.MediaKind
import com.example.data.MediaVariant
import com.example.data.OutputFormat
import com.example.data.SourceKind
import com.example.util.Formatters
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Resolves direct, unencrypted `googlevideo.com` stream URLs over ANY bound [OkHttpClient]
 * (Wi-Fi OR Mobile Data) using YouTube's InnerTube `/youtubei/v1/player` JSON endpoint.
 *
 * Why this exists:
 *  - Avoids spawning slow Python `yt-dlp` processes (~300ms vs 6–12s) and avoids outdated
 *    `yt-dlp` `Requested format is not available` failures.
 *  - Guarantees each `googlevideo.com` URL is paired with its exact matching client `User-Agent`
 *    (preventing HTTP 403s that previously aborted Wi-Fi + Cellular dual-network chunking).
 *  - Lets Wi-Fi and Mobile Data each fetch independently IP-signed URLs for the exact same
 *    `itag` and `contentLength`.
 */
object YouTubeInnerTubeResolver {

    private const val TAG = "BoltFetch-YTCell"
    private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
    private const val PLAYER_URL = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false"

    internal data class ClientProfile(
        val name: String,
        val version: String,
        val userAgent: String,
        val clientId: String,
        val osName: String? = null,
        val osVersion: String? = null,
        val deviceMake: String? = null,
        val deviceModel: String? = null,
        val androidSdkVersion: Int? = null,
    )

    internal data class InnerTubeFormat(
        val itag: Int,
        val url: String,
        val mimeType: String,
        val codecs: String,
        val width: Int,
        val height: Int,
        val fps: Int,
        val bitrate: Long,
        val contentLength: Long,
        val isVideo: Boolean,
        val isAudio: Boolean,
        val userAgent: String,
        val clientProfileName: String,
    ) {
        val isMuxed: Boolean get() = isVideo && isAudio
        val isVideoOnly: Boolean get() = isVideo && !isAudio
        val isAudioOnly: Boolean get() = isAudio && !isVideo
        val isMp4: Boolean get() = mimeType.contains("mp4", ignoreCase = true)
        val isWebm: Boolean get() = mimeType.contains("webm", ignoreCase = true)
        val isAvc: Boolean get() = codecs.contains("avc", ignoreCase = true)
        val isVp9: Boolean get() = codecs.contains("vp9", ignoreCase = true) || codecs.contains("vp09", ignoreCase = true)

        val extension: String
            get() = when {
                isAudioOnly && isMp4 -> "m4a"
                isWebm -> "webm"
                isMp4 -> "mp4"
                mimeType.contains("3gpp", true) -> "3gp"
                else -> if (isAudioOnly) "m4a" else "mp4"
            }

        fun toResolvedPart(): ResolvedStreamPart = ResolvedStreamPart(
            url = url,
            headers = mapOf("User-Agent" to userAgent),
            mimeType = mimeType.ifBlank { if (isAudioOnly) "audio/mp4" else "video/mp4" },
            extension = extension,
            sizeBytes = contentLength,
            isHls = false,
            formatId = itag.toString(),
        )
    }

    internal data class PlayerResponse(
        val title: String,
        val author: String,
        val lengthSeconds: Long,
        val thumbnailUrl: String?,
        val formats: List<InnerTubeFormat>,
        val clientProfileName: String,
    )

    internal val PROFILES = listOf(
        ClientProfile(
            name = "ANDROID_VR",
            version = "1.65.10",
            userAgent = "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
            clientId = "28",
            osName = "Android",
            osVersion = "12L",
            deviceMake = "Oculus",
            deviceModel = "Quest 3",
            androidSdkVersion = 32,
        ),
        ClientProfile(
            name = "ANDROID",
            version = "21.03.36",
            userAgent = "com.google.android.youtube/21.03.36 (Linux; U; Android 15) gzip",
            clientId = "3",
            osName = "Android",
            osVersion = "15",
            androidSdkVersion = 35,
        ),
        ClientProfile(
            name = "IOS",
            version = "20.11.6",
            userAgent = "com.google.ios.youtube/20.11.6 (iPhone16,2; U; CPU iOS 18_3 like Mac OS X;)",
            clientId = "5",
            osName = "iPhone",
            osVersion = "18.3.0.22D63",
            deviceMake = "Apple",
            deviceModel = "iPhone16,2",
        ),
        ClientProfile(
            name = "ANDROID_VR",
            version = "1.60.19",
            userAgent = "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
            clientId = "28",
            osName = "Android",
            osVersion = "12L",
            deviceMake = "Oculus",
            deviceModel = "Quest 3",
            androidSdkVersion = 32,
        ),
        ClientProfile(
            name = "ANDROID",
            version = "20.10.38",
            userAgent = "com.google.android.youtube/20.10.38 (Linux; U; Android 14) gzip",
            clientId = "3",
            osName = "Android",
            osVersion = "14",
            androidSdkVersion = 34,
        ),
        ClientProfile(
            name = "IOS",
            version = "19.29.1",
            userAgent = "com.google.ios.youtube/19.29.1 (iPhone16,2; U; CPU iOS 17_5_1 like Mac OS X;)",
            clientId = "5",
            osName = "iPhone",
            osVersion = "17.5.1.21F90",
            deviceMake = "Apple",
            deviceModel = "iPhone16,2",
        ),
    )

    /**
     * Infers the matching native YouTube User-Agent from a `googlevideo.com` URL's `c=` query param
     * so OkHttp probes never get HTTP 403 from sending a Chrome desktop UA on mobile-signed URLs.
     */
    fun userAgentForGoogleVideoUrl(url: String): String? {
        val clientParam = runCatching { Uri.parse(url).getQueryParameter("c") }.getOrNull()?.uppercase() ?: return null
        return when {
            clientParam.startsWith("ANDROID_VR") -> PROFILES.firstOrNull { it.name == "ANDROID_VR" }?.userAgent
            clientParam.startsWith("ANDROID") -> PROFILES.firstOrNull { it.name == "ANDROID" }?.userAgent
            clientParam.startsWith("IOS") -> PROFILES.firstOrNull { it.name == "IOS" }?.userAgent
            else -> null
        }
    }

    fun extractVideoId(rawUrl: String): String? {
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return null
        val host = uri.host.orEmpty().lowercase()
        if (host.contains("youtu.be")) {
            return uri.pathSegments.firstOrNull()?.takeIf { it.length >= 10 }
        }
        if (!host.contains("youtube.com") && !host.contains("youtube-nocookie.com")) {
            return null
        }
        uri.getQueryParameter("v")?.takeIf { it.length >= 10 }?.let { return it }
        val segs = uri.pathSegments
        for (marker in listOf("shorts", "embed", "live", "v")) {
            val idx = segs.indexOf(marker)
            if (idx >= 0 && idx + 1 < segs.size) {
                return segs[idx + 1].takeIf { it.length >= 10 }
            }
        }
        return null
    }

    /**
     * Resolves video/audio streams directly via InnerTube over [client] (typically Wi-Fi primary),
     * selecting the best unencrypted format pair honoring [maxHeight] (with graceful fallback to
     * the closest available resolution so YouTube downloads never abort with format errors).
     */
    fun resolveBestStreams(
        client: OkHttpClient,
        rawUrl: String,
        maxHeight: Int?,
        isAudioTarget: Boolean,
        outputFormat: OutputFormat,
        preferMuxedOnly: Boolean = false,
        verifyStream: ((ResolvedMediaStreams) -> Boolean)? = null,
    ): ResolvedMediaStreams? {
        val videoId = extractVideoId(rawUrl) ?: return null
        var bestFallback: ResolvedMediaStreams? = null
        var bestFallbackHeight = -1

        for (profile in PROFILES) {
            val response = fetchPlayerResponse(client, videoId, profile) ?: continue
            val picked = pickBestStreams(
                formats = response.formats,
                maxHeight = maxHeight,
                isAudioTarget = isAudioTarget,
                outputFormat = outputFormat,
                clientProfileName = profile.name,
                preferMuxedOnly = preferMuxedOnly,
            ) ?: continue
            if (verifyStream != null && !verifyStream(picked)) {
                Log.w(TAG, "InnerTube ${profile.name} ${profile.version} failed mid-stream probe (likely PO-token 403), trying next client")
                continue
            }
            if (isAudioTarget || preferMuxedOnly) return picked

            val pickedHeight = response.formats
                .firstOrNull { it.itag.toString() == picked.videoOrPrimary.formatId }
                ?.height ?: 0
            if (maxHeight == null || pickedHeight >= maxHeight) {
                return picked
            }
            if (pickedHeight > bestFallbackHeight) {
                bestFallbackHeight = pickedHeight
                bestFallback = picked
            }
        }
        return bestFallback
    }

    /**
     * Fast fallback metadata inspector when `yt-dlp` cannot inspect a YouTube link.
     */
    fun inspectVideo(client: OkHttpClient, rawUrl: String): InspectedLink? {
        val videoId = extractVideoId(rawUrl) ?: return null
        for (profile in PROFILES) {
            val resp = fetchPlayerResponse(client, videoId, profile) ?: continue
            if (resp.formats.isEmpty()) continue

            val heights = resp.formats
                .filter { it.isVideo && it.height > 0 }
                .map { it.height }
                .distinct()
                .sortedDescending()
            val bestAudio = resp.formats
                .filter { it.isAudioOnly }
                .maxByOrNull { it.bitrate }
            val bestAudioSize = bestAudio?.contentLength?.takeIf { it > 0L } ?: 0L

            val variants = mutableListOf<MediaVariant>()
            for (h in heights) {
                val bestAtH = resp.formats
                    .filter { it.isVideo && it.height == h }
                    .sortedWith(compareByDescending<InnerTubeFormat> { it.isMuxed }.thenByDescending { it.isMp4 && it.isAvc }.thenByDescending { it.bitrate })
                    .firstOrNull() ?: continue
                val estTotal = if (bestAtH.contentLength > 0L) {
                    if (bestAtH.isVideoOnly) bestAtH.contentLength + bestAudioSize else bestAtH.contentLength
                } else -1L
                val label = when {
                    h >= 4320 -> "8K ${h}p"
                    h >= 2160 -> "4K ${h}p"
                    h >= 1440 -> "2K ${h}p"
                    else -> "${h}p"
                }
                val fpsNote = if (bestAtH.fps >= 50) " ${bestAtH.fps}fps" else ""
                variants.add(
                    MediaVariant(
                        id = "it_h_$h",
                        url = rawUrl,
                        label = "$label$fpsNote",
                        width = bestAtH.width,
                        height = h,
                        mimeType = if (bestAtH.isMp4) "video/mp4" else "video/webm",
                        isAudioOnly = false,
                        sourceKind = SourceKind.YTDLP,
                        estimatedSizeBytes = estTotal,
                        formatSelector = "bestvideo[height<=$h]+bestaudio/best[height<=$h]/bv*+ba/b",
                    )
                )
            }
            if (variants.isEmpty()) continue
            variants.add(
                MediaVariant(
                    id = "it_best_audio",
                    url = rawUrl,
                    label = "Best Audio",
                    mimeType = "audio/mp4",
                    isAudioOnly = true,
                    sourceKind = SourceKind.YTDLP,
                    estimatedSizeBytes = if (bestAudioSize > 0L) bestAudioSize else -1L,
                    formatSelector = "bestaudio/best",
                )
            )
            val title = resp.title.ifBlank { "YouTube Video" }
            val ext = variants.first().mimeType.substringAfter('/').ifBlank { "mp4" }
            val noticeParts = mutableListOf("Direct InnerTube extraction • Dual-network ready")
            if (resp.author.isNotBlank()) noticeParts.add(resp.author)
            noticeParts.add("${variants.size} quality options")
            return InspectedLink(
                originalUrl = rawUrl,
                resolvedUrl = rawUrl,
                title = title,
                fileName = Formatters.sanitizeFileName(title, fallbackExt = ext),
                mimeType = Formatters.guessMimeType("file.$ext"),
                mediaKind = MediaKind.VIDEO,
                sourceKind = SourceKind.YTDLP,
                totalBytes = variants.first().estimatedSizeBytes,
                supportsRanges = true,
                thumbnailUrl = resp.thumbnailUrl,
                hostLabel = "YouTube",
                variants = variants,
                refererUrl = rawUrl,
                notice = noticeParts.joinToString(" • "),
            )
        }
        return null
    }

    /**
     * Returns a map of `itag` (as String) -> direct [ResolvedStreamPart] signed for the IP of [cellClient].
     * Tries [preferredClientName] first so the Cellular profile matches the Wi-Fi profile cleanly.
     */
    fun resolveFormatsOverCellular(
        cellClient: OkHttpClient,
        rawUrl: String,
        targetFormatIds: Set<String>,
        preferredClientName: String? = null,
    ): Map<String, ResolvedStreamPart> {
        val videoId = extractVideoId(rawUrl) ?: return emptyMap()
        val wanted = targetFormatIds.filter { it.isNotBlank() }.toSet()
        val found = LinkedHashMap<String, ResolvedStreamPart>()

        val orderedProfiles = if (!preferredClientName.isNullOrBlank()) {
            PROFILES.sortedByDescending { it.name.equals(preferredClientName, ignoreCase = true) }
        } else {
            PROFILES
        }

        for (profile in orderedProfiles) {
            val resp = fetchPlayerResponse(cellClient, videoId, profile) ?: continue
            for (fmt in resp.formats) {
                val itagStr = fmt.itag.toString()
                if (wanted.isNotEmpty() && itagStr !in wanted) continue
                if (found.containsKey(itagStr)) continue
                found[itagStr] = fmt.toResolvedPart()
            }
            if (wanted.isNotEmpty() && wanted.all { found.containsKey(it) }) {
                Log.i(TAG, "Resolved all ${wanted.size} YouTube format(s) over Mobile Data via ${profile.name}!")
                return found
            }
        }
        return found
    }

    internal fun pickBestStreams(
        formats: List<InnerTubeFormat>,
        maxHeight: Int?,
        isAudioTarget: Boolean,
        outputFormat: OutputFormat,
        clientProfileName: String,
        preferMuxedOnly: Boolean = false,
    ): ResolvedMediaStreams? {
        if (formats.isEmpty()) return null

        if (preferMuxedOnly && !isAudioTarget) {
            val muxed = formats
                .filter { it.isMuxed }
                .sortedWith(
                    compareByDescending<InnerTubeFormat> { if (maxHeight == null || it.height <= maxHeight) 1 else 0 }
                        .thenByDescending { it.height }
                        .thenByDescending { it.isMp4 }
                )
                .firstOrNull()
                ?: return null
            return ResolvedMediaStreams(
                videoOrPrimary = muxed.toResolvedPart(),
                separateAudio = null,
                finalExtension = muxed.extension,
                clientProfileName = clientProfileName,
            )
        }

        if (isAudioTarget) {
            val bestAudio = formats
                .filter { it.isAudioOnly }
                .sortedWith(
                    compareByDescending<InnerTubeFormat> {
                        if (outputFormat == OutputFormat.OGG || outputFormat == OutputFormat.WEBM) it.isWebm else it.isMp4
                    }.thenByDescending { it.bitrate }
                )
                .firstOrNull()
                ?: formats.filter { it.isAudio }.maxByOrNull { it.bitrate }
                ?: return null
            val targetExt = if (outputFormat != OutputFormat.ORIGINAL && outputFormat.extension.isNotBlank()) {
                outputFormat.extension
            } else bestAudio.extension
            return ResolvedMediaStreams(
                videoOrPrimary = bestAudio.toResolvedPart(),
                separateAudio = null,
                finalExtension = targetExt,
                clientProfileName = clientProfileName,
            )
        }

        val combined = formats
            .filter { it.isMuxed }
            .filter { maxHeight == null || it.height <= maxHeight || it.height == 0 }
            .sortedWith(
                compareByDescending<InnerTubeFormat> { it.height }
                    .thenByDescending { it.isMp4 }
                    .thenByDescending { it.bitrate }
            )
            .firstOrNull()

        val videoOnly = formats
            .filter { it.isVideoOnly }
            .filter { maxHeight == null || it.height <= maxHeight }
            .sortedWith(
                compareByDescending<InnerTubeFormat> { it.height }
                    .thenByDescending { it.isMp4 && it.isAvc }
                    .thenByDescending { it.isMp4 }
                    .thenByDescending { it.isVp9 }
                    .thenByDescending { it.bitrate }
            )
            .firstOrNull()
            ?: if (combined == null) {
                // Requested height exceeded what this client exposes; gracefully pick highest available
                formats.filter { it.isVideoOnly }
                    .sortedWith(
                        compareByDescending<InnerTubeFormat> { it.height }
                            .thenByDescending { it.isMp4 && it.isAvc }
                            .thenByDescending { it.bitrate }
                    )
                    .firstOrNull()
            } else null

        if (combined != null && (videoOnly == null || combined.height >= videoOnly.height)) {
            return ResolvedMediaStreams(
                videoOrPrimary = combined.toResolvedPart(),
                separateAudio = null,
                finalExtension = when (outputFormat) {
                    OutputFormat.MKV -> "mkv"
                    OutputFormat.WEBM -> if (combined.isWebm) "webm" else combined.extension
                    else -> combined.extension
                },
                clientProfileName = clientProfileName,
            )
        }

        if (videoOnly != null) {
            val preferM4a = outputFormat != OutputFormat.WEBM
            val bestAudio = formats
                .filter { it.isAudioOnly }
                .sortedWith(
                    compareByDescending<InnerTubeFormat> { if (preferM4a) it.isMp4 else it.isWebm }
                        .thenByDescending { it.bitrate }
                )
                .firstOrNull()
            if (bestAudio != null) {
                val targetExt = when {
                    outputFormat == OutputFormat.MKV -> "mkv"
                    outputFormat == OutputFormat.WEBM -> if (videoOnly.isWebm && bestAudio.isWebm) "webm" else "mkv"
                    videoOnly.isWebm && bestAudio.isWebm -> "webm"
                    videoOnly.isWebm -> "mkv"
                    else -> "mp4"
                }
                return ResolvedMediaStreams(
                    videoOrPrimary = videoOnly.toResolvedPart(),
                    separateAudio = bestAudio.toResolvedPart(),
                    finalExtension = targetExt,
                    clientProfileName = clientProfileName,
                )
            }
        }

        val fallbackMuxed = combined ?: formats.filter { it.isMuxed }.maxByOrNull { it.height }
        return fallbackMuxed?.let {
            ResolvedMediaStreams(
                videoOrPrimary = it.toResolvedPart(),
                separateAudio = null,
                finalExtension = it.extension,
                clientProfileName = clientProfileName,
            )
        }
    }

    private fun fetchPlayerResponse(
        client: OkHttpClient,
        videoId: String,
        profile: ClientProfile,
    ): PlayerResponse? {
        return try {
            val payload = JSONObject().apply {
                put("videoId", videoId)
                put("contentCheckOk", true)
                put("racyCheckOk", true)
                put("context", JSONObject().apply {
                    put("client", JSONObject().apply {
                        put("clientName", profile.name)
                        put("clientVersion", profile.version)
                        put("hl", "en")
                        put("gl", "US")
                        put("userAgent", profile.userAgent)
                        profile.osName?.let { put("osName", it) }
                        profile.osVersion?.let { put("osVersion", it) }
                        profile.deviceMake?.let { put("deviceMake", it) }
                        profile.deviceModel?.let { put("deviceModel", it) }
                        profile.androidSdkVersion?.let { put("androidSdkVersion", it) }
                    })
                })
            }
            val req = Request.Builder()
                .url(PLAYER_URL)
                .post(payload.toString().toRequestBody(JSON_TYPE))
                .header("User-Agent", profile.userAgent)
                .header("X-YouTube-Client-Name", profile.clientId)
                .header("X-YouTube-Client-Version", profile.version)
                .header("Origin", "https://www.youtube.com")
                .header("Accept-Language", "en-US,en;q=0.9")
                .build()

            val jsonText = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "InnerTube ${profile.name} ${profile.version} HTTP ${resp.code}")
                    return@use null
                }
                resp.body?.string()
            } ?: return null

            val root = JSONObject(jsonText)
            val status = root.optJSONObject("playabilityStatus")?.optString("status").orEmpty()
            if (status != "OK") {
                Log.w(TAG, "InnerTube ${profile.name} ${profile.version} status=$status")
                return null
            }
            val streaming = root.optJSONObject("streamingData") ?: return null
            val formats = mutableListOf<InnerTubeFormat>()
            streaming.optJSONArray("formats")?.let { parseFormatsInto(it, profile, formats) }
            streaming.optJSONArray("adaptiveFormats")?.let { parseFormatsInto(it, profile, formats) }
            if (formats.isEmpty()) return null

            val details = root.optJSONObject("videoDetails")
            val thumbs = details?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
            val bestThumb = if (thumbs != null && thumbs.length() > 0) {
                thumbs.optJSONObject(thumbs.length() - 1)?.optString("url")?.takeIf { it.startsWith("http") }
            } else null

            PlayerResponse(
                title = details?.optString("title").orEmpty(),
                author = details?.optString("author").orEmpty(),
                lengthSeconds = details?.optString("lengthSeconds")?.toLongOrNull() ?: 0L,
                thumbnailUrl = bestThumb,
                formats = formats,
                clientProfileName = profile.name,
            )
        } catch (e: Exception) {
            Log.w(TAG, "InnerTube ${profile.name} ${profile.version} failed: ${e.message}")
            null
        }
    }

    internal fun parseFormatsInto(
        arr: JSONArray,
        profile: ClientProfile,
        out: MutableList<InnerTubeFormat>,
    ) {
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val itag = obj.optInt("itag", -1)
            if (itag <= 0) continue
            // Skip ciphered/protected URLs that need JS signature decryption
            if (obj.has("signatureCipher") || obj.has("cipher")) continue
            val directUrl = obj.optString("url").takeIf { it.startsWith("http", ignoreCase = true) } ?: continue
            val fullMime = obj.optString("mimeType")
            val rawMime = fullMime.substringBefore(';').trim()
            val codecs = Regex("""codecs="([^"]+)"""").find(fullMime)?.groupValues?.get(1).orEmpty()
            val isVideo = rawMime.startsWith("video/", ignoreCase = true)
            val isAudio = rawMime.startsWith("audio/", ignoreCase = true) ||
                (isVideo && (codecs.contains("mp4a", true) || codecs.contains("opus", true) || codecs.contains("vorbis", true) || obj.has("audioQuality")))
            val size = obj.optString("contentLength").toLongOrNull() ?: -1L
            out.add(
                InnerTubeFormat(
                    itag = itag,
                    url = directUrl,
                    mimeType = rawMime.ifBlank { if (isAudio && !isVideo) "audio/mp4" else "video/mp4" },
                    codecs = codecs,
                    width = obj.optInt("width", 0),
                    height = obj.optInt("height", 0),
                    fps = obj.optInt("fps", 0),
                    bitrate = obj.optLong("bitrate", obj.optLong("averageBitrate", 0L)),
                    contentLength = size,
                    isVideo = isVideo,
                    isAudio = isAudio,
                    userAgent = profile.userAgent,
                    clientProfileName = profile.name,
                )
            )
        }
    }
}
