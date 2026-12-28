package com.example.util

import android.net.Uri
import android.webkit.MimeTypeMap
import com.example.data.MediaKind
import java.util.Locale
import kotlin.math.log10
import kotlin.math.pow

object Formatters {

    fun formatBytes(bytes: Long): String {
        if (bytes < 0L) return "Unknown size"
        if (bytes < 1024L) return "$bytes B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        val digitGroups = (log10(bytes.toDouble()) / log10(1024.0)).toInt().coerceIn(0, units.lastIndex)
        val value = bytes / 1024.0.pow(digitGroups.toDouble())
        return if (value >= 100 || digitGroups == 0) {
            String.format(Locale.US, "%.0f %s", value, units[digitGroups])
        } else if (value >= 10) {
            String.format(Locale.US, "%.1f %s", value, units[digitGroups])
        } else {
            String.format(Locale.US, "%.2f %s", value, units[digitGroups])
        }
    }

    fun formatSpeed(bytesPerSec: Long): String {
        if (bytesPerSec <= 0L) return "0 KB/s"
        return "${formatBytes(bytesPerSec)}/s"
    }

    fun formatEta(seconds: Long?): String {
        if (seconds == null || seconds < 0L) return "--:--"
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return when {
            h > 99 -> ">99h"
            h > 0 -> String.format(Locale.US, "%dh %02dm", h, m)
            m > 0 -> String.format(Locale.US, "%dm %02ds", m, s)
            else -> "${s}s"
        }
    }

    fun formatBitrate(bps: Long): String {
        if (bps <= 0L) return ""
        val kbps = bps / 1000.0
        return if (kbps >= 1000) {
            String.format(Locale.US, "%.1f Mbps", kbps / 1000.0)
        } else {
            String.format(Locale.US, "%.0f kbps", kbps)
        }
    }

    fun sanitizeFileName(raw: String, fallbackExt: String = "bin"): String {
        val cleaned = raw
            .substringBefore('?')
            .substringBefore('#')
            .replace(Regex("[\\\\/:*?\"<>|\\r\\n\\t]+"), "_")
            .trim()
            .trimStart('.')
            .take(120)
        if (cleaned.isBlank()) return "boltfetch_${System.currentTimeMillis()}.$fallbackExt"
        return if (cleaned.contains('.') && cleaned.substringAfterLast('.').length in 1..6) {
            cleaned
        } else if (fallbackExt.isNotBlank()) {
            "$cleaned.$fallbackExt"
        } else {
            cleaned
        }
    }

    fun replaceExtension(fileName: String, newExt: String): String {
        if (newExt.isBlank()) return fileName
        val cleanExt = newExt.trimStart('.')
        val base = if (fileName.contains('.')) fileName.substringBeforeLast('.') else fileName
        return "$base.$cleanExt"
    }

    fun guessMimeType(fileName: String, fallback: String = "application/octet-stream"): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext.isBlank()) return fallback
        return when (ext) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "ts" -> "video/mp2t"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "aac" -> "audio/aac"
            "wav" -> "audio/wav"
            "flac" -> "audio/flac"
            "ogg", "opus" -> "audio/ogg"
            "m3u8" -> "application/vnd.apple.mpegurl"
            "pdf" -> "application/pdf"
            "zip" -> "application/zip"
            "apk" -> "application/vnd.android.package-archive"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: fallback
        }
    }

    fun classifyMediaKind(mimeType: String, fileName: String = ""): MediaKind {
        val mime = mimeType.lowercase(Locale.US)
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        return when {
            mime.startsWith("video/") || ext in setOf("mp4", "mkv", "webm", "mov", "avi", "flv", "ts", "m4v", "3gp") ->
                MediaKind.VIDEO
            mime.startsWith("audio/") || ext in setOf("mp3", "m4a", "aac", "wav", "flac", "ogg", "opus", "wma") ->
                MediaKind.AUDIO
            mime.startsWith("image/") || ext in setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "svg", "heic") ->
                MediaKind.IMAGE
            mime.contains("pdf") || mime.startsWith("text/") || ext in setOf("pdf", "doc", "docx", "txt", "csv", "epub", "pptx", "xlsx") ->
                MediaKind.DOCUMENT
            mime.contains("zip") || mime.contains("rar") || mime.contains("tar") || mime.contains("gzip") ||
                ext in setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz", "iso") ->
                MediaKind.ARCHIVE
            else -> MediaKind.OTHER
        }
    }

    fun extractFirstUrl(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val magnetRegex = Regex("""magnet:\?[^\s"'<>]+""", RegexOption.IGNORE_CASE)
        magnetRegex.find(text)?.value?.let { return it }
        val regex = Regex("https?://[\\w\\-._~:/?#\\[\\]@!$&'()*+,;=%]+", RegexOption.IGNORE_CASE)
        return regex.find(text)?.value?.trimEnd('.', ',', ')', ']')
    }

    fun isMagnetUrl(url: String?): Boolean {
        return url?.trim()?.startsWith("magnet:", ignoreCase = true) == true
    }

    fun isTorrentUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        if (isMagnetUrl(url)) return true
        val clean = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        return clean.endsWith(".torrent")
    }

    fun extractMagnetDisplayName(magnetUrl: String): String {
        val dnMatch = Regex("""[?&]dn=([^&]+)""", RegexOption.IGNORE_CASE).find(magnetUrl)
        val raw = dnMatch?.groupValues?.get(1)?.let {
            runCatching { java.net.URLDecoder.decode(it.replace('+', ' '), "UTF-8") }.getOrNull()
        }
        return raw?.takeIf { it.isNotBlank() } ?: "Torrent_${System.currentTimeMillis() % 10000}"
    }

    fun extractHostLabel(url: String): String {
        if (isMagnetUrl(url)) return "BitTorrent"
        val host = runCatching { Uri.parse(url).host.orEmpty() }.getOrDefault("")
            .removePrefix("www.")
            .removePrefix("m.")
            .lowercase(Locale.US)
        return when {
            host.contains("youtube") || host.contains("youtu.be") -> "YouTube"
            host.contains("instagram") || host.contains("instagr.am") || host == "ig.me" -> "Instagram"
            host.contains("tiktok") -> "TikTok"
            host.contains("twitter") || host == "x.com" || host.endsWith(".x.com") -> "X / Twitter"
            host.contains("facebook") || host.contains("fb.watch") || host == "fb.com" || host.endsWith(".fb.com") -> "Facebook"
            host.contains("reddit") || host.contains("v.redd.it") -> "Reddit"
            host.contains("vimeo") -> "Vimeo"
            host.contains("twitch") -> "Twitch"
            host.contains("pinterest") -> "Pinterest"
            host.contains("dailymotion") -> "Dailymotion"
            host.contains("soundcloud") -> "SoundCloud"
            host.contains("drive.google.com") || host == "drive.usercontent.google.com" -> "Google Drive"
            host.contains("dropbox.com") || host.contains("dropboxusercontent.com") -> "Dropbox"
            host.isNotBlank() -> host
            else -> "Web Link"
        }
    }

    fun isYouTubeUrl(url: String): Boolean = extractHostLabel(url) == "YouTube"
    fun isFacebookUrl(url: String): Boolean = extractHostLabel(url) == "Facebook"
    fun isInstagramUrl(url: String): Boolean = extractHostLabel(url) == "Instagram"
    fun isGoogleDriveUrl(url: String): Boolean = extractHostLabel(url) == "Google Drive"
    fun isDropboxUrl(url: String): Boolean = extractHostLabel(url) == "Dropbox"

    fun extractInstagramShortcode(url: String): String? {
        return Regex("""/(?:reel|reels|p|tv)/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
            .find(url)?.groupValues?.get(1)
    }

    /**
     * Converts publicly shared Google Drive or Dropbox viewer links into direct download endpoints.
     * Private/authenticated links still require sign-in and are never bypassed.
     */
    fun normalizeCloudDownloadUrl(url: String): String {
        val trimmed = url.trim()
        if (isGoogleDriveUrl(trimmed)) {
            val fileId = Regex("""/file/d/([A-Za-z0-9_-]+)""").find(trimmed)?.groupValues?.get(1)
                ?: Regex("""[?&]id=([A-Za-z0-9_-]+)""").find(trimmed)?.groupValues?.get(1)
            if (!fileId.isNullOrBlank()) {
                return "https://drive.usercontent.google.com/download?id=$fileId&export=download&confirm=t"
            }
        }
        if (isDropboxUrl(trimmed) && trimmed.contains("dropbox.com", ignoreCase = true)) {
            return when {
                trimmed.contains("dl=0") -> trimmed.replace("dl=0", "dl=1")
                trimmed.contains("dl=1") -> trimmed
                trimmed.contains("?") -> "$trimmed&dl=1"
                else -> "$trimmed?dl=1"
            }
        }
        return trimmed
    }

    fun isSocialHost(url: String): Boolean {
        val label = extractHostLabel(url)
        return label in setOf(
            "YouTube", "Instagram", "TikTok", "X / Twitter",
            "Facebook", "Reddit", "Vimeo", "Twitch", "Pinterest",
            "Dailymotion", "SoundCloud"
        )
    }

    fun isAnalyticsOrTrackerUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        val path = lower.substringBefore('?').substringBefore('#')
        val host = runCatching { Uri.parse(url).host.orEmpty().lowercase(Locale.US) }.getOrDefault("")
        val blockedHosts = listOf(
            "jwpltx.com", "google-analytics.com", "googletagmanager.com",
            "doubleclick.net", "googlesyndication.com", "googleadservices.com",
            "scorecardresearch.com", "quantserve.com", "mixpanel.com",
            "segment.io", "segment.com", "amplitude.com", "sentry.io",
            "newrelic.com", "hotjar.com", "datadoghq.com",
        )
        if (blockedHosts.any { host == it || host.endsWith(".$it") }) return true
        if (host.startsWith("analytics.") || host.startsWith("telemetry.") || host.startsWith("metrics.")) return true
        val blockedPathTokens = listOf(
            "/ping", "/ping.gif", "/beacon", "/pixel", "/collect",
            "/analytics", "/telemetry", "/metrics", "/events", "/tr/", "/log?",
        )
        if (blockedPathTokens.any { path.endsWith(it) || path.contains("$it/") || path.contains("$it.") }) return true
        val staticExts = listOf(".gif", ".png", ".jpg", ".jpeg", ".webp", ".svg", ".ico", ".css", ".js", ".woff", ".woff2", ".ttf", ".json")
        if (staticExts.any { path.endsWith(it) }) return true
        return false
    }

    fun isHlsUrl(url: String): Boolean {
        if (isAnalyticsOrTrackerUrl(url)) return false
        val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        return path.endsWith(".m3u8") || path.contains("/hls/") && path.contains(".m3u8")
    }

    /**
     * Unwraps real media stream URLs embedded inside analytics/player query parameters
     * (e.g. JWPlayer `prd.jwpltx.com/...ping?mu=https%3A%2F%2F...master.m3u8`).
     */
    fun extractEmbeddedMediaUrl(url: String): String? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        val paramKeys = listOf("mu", "media_url", "file", "src", "video_url", "stream", "url", "playlist")
        for (key in paramKeys) {
            val raw = runCatching { uri.getQueryParameter(key) }.getOrNull() ?: continue
            val decoded = if (raw.contains("%3A", ignoreCase = true) || raw.contains("%2F", ignoreCase = true)) {
                runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw).trim()
            } else {
                raw.trim()
            }
            if (decoded.startsWith("http://", true) || decoded.startsWith("https://", true)) {
                if (!isAnalyticsOrTrackerUrl(decoded) && isMediaStreamUrl(decoded)) {
                    return decoded
                }
            }
        }
        return null
    }

    fun isMediaStreamUrl(url: String): Boolean {
        val clean = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        if (url.contains("cdninstagram.com", ignoreCase = true) &&
            !url.contains("static.cdninstagram.com", ignoreCase = true) &&
            !url.contains("profile_pic", ignoreCase = true) &&
            (clean.endsWith(".mp4") || clean.endsWith(".jpg") || clean.endsWith(".webp"))
        ) {
            return true
        }
        if (isAnalyticsOrTrackerUrl(url)) return false
        val exts = listOf(".mp4", ".m3u8", ".mpd", ".webm", ".mkv", ".mov", ".mp3", ".m4a", ".aac", ".ogg", ".opus", ".flac", ".wav")
        return exts.any { clean.endsWith(it) } ||
            url.contains("mime=video", ignoreCase = true) ||
            url.contains("mime=audio", ignoreCase = true) ||
            (url.contains("videoplayback", ignoreCase = true) && !clean.endsWith(".gif")) ||
            (url.contains("fbcdn.net", ignoreCase = true) && (clean.endsWith(".mp4") || url.contains("bytestart", true)))
    }

    fun isDirectImageUrl(url: String): Boolean {
        val clean = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        return clean.endsWith(".jpg") || clean.endsWith(".jpeg") || clean.endsWith(".png") || clean.endsWith(".webp")
    }
}
