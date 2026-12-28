package com.example.engine

import android.net.Uri
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Resolves Mobile-Data-signed direct `googlevideo.com` stream URLs directly over a bound
 * Cellular [OkHttpClient] using YouTube's InnerTube `/youtubei/v1/player` JSON endpoint.
 *
 * Why this exists:
 *  - Spawning a second Python `yt-dlp` process through a loopback proxy takes 6–12s and
 *    frequently hits timeouts or format mismatches on mobile carriers.
 *  - Calling InnerTube directly over `cellClient` takes ~300ms, uses zero loopback proxy,
 *    and returns `googlevideo.com` URLs signed directly for the Mobile Data public IP with
 *    exact `itag` and `contentLength` matching.
 */
object YouTubeInnerTubeResolver {

    private const val TAG = "BoltFetch-YTCell"
    private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
    private const val PLAYER_URL = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false"

    private data class ClientProfile(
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

    private val PROFILES = listOf(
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
            name = "ANDROID_VR",
            version = "1.56.21",
            userAgent = "com.google.android.apps.youtube.vr.oculus/1.56.21 (Linux; U; Android 12; eureka-user Build/SQ3A.220605.009.A1) gzip",
            clientId = "28",
            osName = "Android",
            osVersion = "12",
            deviceMake = "Oculus",
            deviceModel = "Quest 3",
            androidSdkVersion = 32,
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
        ClientProfile(
            name = "ANDROID",
            version = "19.29.37",
            userAgent = "com.google.android.youtube/19.29.37 (Linux; U; Android 14) gzip",
            clientId = "3",
            osName = "Android",
            osVersion = "14",
            androidSdkVersion = 34,
        ),
    )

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
     * Returns a map of `itag` (as String) -> direct `ResolvedStreamPart` signed for the IP of [cellClient].
     * Only includes direct unencrypted formats (no signatureCipher / no n-challenge).
     */
    fun resolveFormatsOverCellular(
        cellClient: OkHttpClient,
        rawUrl: String,
        targetFormatIds: Set<String>,
    ): Map<String, ResolvedStreamPart> {
        val videoId = extractVideoId(rawUrl) ?: return emptyMap()
        val wanted = targetFormatIds.filter { it.isNotBlank() }.toSet()
        val found = LinkedHashMap<String, ResolvedStreamPart>()

        for (profile in PROFILES) {
            try {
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

                val jsonText = cellClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        Log.w(TAG, "InnerTube ${profile.name} HTTP ${resp.code}")
                        return@use null
                    }
                    resp.body?.string()
                } ?: continue

                val root = JSONObject(jsonText)
                val status = root.optJSONObject("playabilityStatus")?.optString("status").orEmpty()
                if (status != "OK") {
                    Log.w(TAG, "InnerTube ${profile.name} status=$status")
                    continue
                }
                val streaming = root.optJSONObject("streamingData") ?: continue
                val arrays = listOfNotNull(
                    streaming.optJSONArray("formats"),
                    streaming.optJSONArray("adaptiveFormats"),
                )
                for (arr in arrays) {
                    parseFormatsArray(arr, profile.userAgent, wanted, found)
                }

                if (wanted.isNotEmpty() && wanted.all { found.containsKey(it) }) {
                    Log.i(TAG, "Resolved all ${wanted.size} YouTube format(s) over Mobile Data via ${profile.name}!")
                    return found
                }
            } catch (e: Exception) {
                Log.w(TAG, "InnerTube ${profile.name} failed: ${e.message}")
            }
        }
        return found
    }

    private fun parseFormatsArray(
        arr: JSONArray,
        userAgent: String,
        wanted: Set<String>,
        out: MutableMap<String, ResolvedStreamPart>,
    ) {
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val itag = obj.optInt("itag", -1)
            if (itag <= 0) continue
            val itagStr = itag.toString()
            if (wanted.isNotEmpty() && itagStr !in wanted) continue
            if (out.containsKey(itagStr)) continue

            // Skip ciphered/protected URLs that need JS signature decryption
            if (obj.has("signatureCipher") || obj.has("cipher")) continue
            val directUrl = obj.optString("url").takeIf { it.startsWith("http", ignoreCase = true) } ?: continue
            val rawMime = obj.optString("mimeType").substringBefore(';').trim()
            val ext = when {
                rawMime.contains("webm", true) -> "webm"
                rawMime.contains("audio/mp4", true) -> "m4a"
                rawMime.contains("mp4", true) -> "mp4"
                rawMime.contains("3gpp", true) -> "3gp"
                else -> "mp4"
            }
            val size = obj.optString("contentLength").toLongOrNull() ?: -1L
            out[itagStr] = ResolvedStreamPart(
                url = directUrl,
                headers = mapOf("User-Agent" to userAgent),
                mimeType = rawMime.ifBlank { "video/mp4" },
                extension = ext,
                sizeBytes = size,
                isHls = false,
                formatId = itagStr,
            )
        }
    }
}
