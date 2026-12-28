package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.BondingState
import com.example.data.MediaKind
import com.example.data.NetworkStatus
import com.example.data.OutputFormat
import com.example.engine.BencodeParser
import com.example.engine.TorrentEngine
import com.example.engine.YouTubeInnerTubeResolver
import com.example.engine.YoutubeDLEngine
import com.example.util.Formatters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONArray
import org.json.JSONObject
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BoltFetchEngineTest {

    @Test
    fun `normalizeCloudDownloadUrl handles Google Drive and Dropbox public links`() {
        assertEquals(
            "https://drive.usercontent.google.com/download?id=1AbC_dEf-12345&export=download&confirm=t",
            Formatters.normalizeCloudDownloadUrl("https://drive.google.com/file/d/1AbC_dEf-12345/view?usp=sharing"),
        )
        assertEquals(
            "https://drive.usercontent.google.com/download?id=998877ZZ&export=download&confirm=t",
            Formatters.normalizeCloudDownloadUrl("https://drive.google.com/open?id=998877ZZ"),
        )
        assertEquals(
            "https://www.dropbox.com/s/abc123/archive.zip?dl=1",
            Formatters.normalizeCloudDownloadUrl("https://www.dropbox.com/s/abc123/archive.zip?dl=0"),
        )
        assertEquals(
            "https://www.dropbox.com/s/abc123/archive.zip?dl=1",
            Formatters.normalizeCloudDownloadUrl("https://www.dropbox.com/s/abc123/archive.zip"),
        )
        assertEquals(
            "https://example.com/file.mp4",
            Formatters.normalizeCloudDownloadUrl("https://example.com/file.mp4"),
        )
    }

    @Test
    fun `extractInstagramShortcode parses reels posts and tv URLs`() {
        assertEquals("C9xAbCd1234", Formatters.extractInstagramShortcode("https://www.instagram.com/reel/C9xAbCd1234/?igsh=xyz"))
        assertEquals("DA12345_xyz", Formatters.extractInstagramShortcode("https://instagram.com/p/DA12345_xyz/"))
        assertEquals("TvCode-99", Formatters.extractInstagramShortcode("https://www.instagram.com/tv/TvCode-99/"))
        assertNull(Formatters.extractInstagramShortcode("https://www.instagram.com/explore/"))
    }

    @Test
    fun `analytics filter and embedded media unwrapping work accurately`() {
        assertTrue(Formatters.isAnalyticsOrTrackerUrl("https://prd.jwpltx.com/v1/jwplayer6/ping.gif?mu=https%3A%2F%2Fcdn.example.com%2Fvideo.m3u8"))
        assertFalse(Formatters.isAnalyticsOrTrackerUrl("https://cdn.example.com/hls/master.m3u8"))
        assertEquals(
            "https://cdn.example.com/hls/master.m3u8",
            Formatters.extractEmbeddedMediaUrl(
                "https://prd.jwpltx.com/v1/jwplayer6/ping.gif?mu=https%3A%2F%2Fcdn.example.com%2Fhls%2Fmaster.m3u8"
            ),
        )
        assertTrue(Formatters.isMediaStreamUrl("https://scontent.cdninstagram.com/v/t51.2885-15/photo.jpg?stp=dst"))
        assertTrue(Formatters.isMediaStreamUrl("https://scontent.cdninstagram.com/v/t50.2886-16/reel.mp4"))
    }

    @Test
    fun `NetworkStatus bondingState reflects truthful radio activity`() {
        assertEquals(
            BondingState.BONDING_ACTIVE,
            NetworkStatus(
                wifiConnected = true,
                cellularConnected = true,
                dualReady = true,
                wifiSpeedBps = 1_200_000L,
                cellularSpeedBps = 250_000L,
            ).bondingState,
        )
        assertEquals(
            BondingState.DUAL_READY,
            NetworkStatus(
                wifiConnected = true,
                cellularConnected = true,
                dualReady = true,
                wifiSpeedBps = 1_200_000L,
                cellularSpeedBps = 0L,
            ).bondingState,
        )
        assertEquals(
            BondingState.WIFI_ONLY,
            NetworkStatus(wifiConnected = true, cellularConnected = false, dualReady = false).bondingState,
        )
        assertEquals(
            BondingState.CELLULAR_ONLY,
            NetworkStatus(wifiConnected = false, cellularConnected = true, dualReady = false).bondingState,
        )
        assertEquals(
            BondingState.UNAVAILABLE,
            NetworkStatus(wifiConnected = true, cellularConnected = true, dualReady = false).bondingState,
        )
        assertEquals(
            BondingState.OFFLINE,
            NetworkStatus(wifiConnected = false, cellularConnected = false, dualReady = false).bondingState,
        )
    }

    @Test
    fun `BencodeParser parses synthetic torrent with valid infoHash and trackers`() {
        val pieceHash = ByteArray(20) { (it + 1).toByte() }
        val infoBytes = bencodeDict(
            "length" to bencodeInt(1_048_576L),
            "name" to bencodeString("sample.mp4"),
            "piece length" to bencodeInt(1_048_576L),
            "pieces" to bencodeBytes(pieceHash),
        )
        val expectedHashHex = MessageDigest.getInstance("SHA-1")
            .digest(infoBytes)
            .joinToString("") { "%02x".format(it) }

        val torrentBytes = bencodeDict(
            "announce" to bencodeString("udp://tracker.example.com:1337/announce"),
            "announce-list" to bencodeList(
                bencodeList(bencodeString("http://tracker2.example.com:6969/announce")),
            ),
            "info" to infoBytes,
            "url-list" to bencodeList(bencodeString("https://mirror.example.com/sample.mp4")),
        )

        val meta = BencodeParser.parseTorrentFile(torrentBytes)
        assertNotNull(meta)
        meta!!
        assertEquals(expectedHashHex, meta.infoHashHex)
        assertEquals(1_048_576L, meta.totalLength)
        assertEquals(1, meta.pieceCount)
        assertTrue(meta.isSingleFile)
        assertEquals("sample.mp4", meta.files.single().path)
        assertEquals(
            listOf(
                "udp://tracker.example.com:1337/announce",
                "http://tracker2.example.com:6969/announce",
            ),
            meta.trackers,
        )
        assertEquals(listOf("https://mirror.example.com/sample.mp4"), meta.webSeeds)
    }

    @Test
    fun `BencodeParser parses compact IPv4 IPv6 peers and magnet params`() {
        val v4 = byteArrayOf(
            203.toByte(), 0, 113, 10, 0x1A, 0xE1.toByte(), // 203.0.113.10:6881
            127, 0, 0, 1, 0x1A, 0xE1.toByte(),             // loopback filtered
        )
        assertEquals(listOf("203.0.113.10" to 6881), BencodeParser.parseCompactPeersV4(v4))

        val v6 = byteArrayOf(
            0x20, 0x01, 0x0d, 0xb8.toByte(), 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0x05,
            0xC8.toByte(), 0xD5.toByte(), // port 51413
        )
        val parsedV6 = BencodeParser.parseCompactPeersV6(v6)
        assertEquals(1, parsedV6.size)
        assertEquals(51413, parsedV6.first().second)
        assertTrue(parsedV6.first().first.startsWith("2001:db8:"))

        val magnet = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567" +
            "&dn=Test+File&tr=udp%3A%2F%2Ftracker.opentrackr.org%3A1337%2Fannounce"
        assertEquals(
            listOf("udp://tracker.opentrackr.org:1337/announce"),
            BencodeParser.extractMagnetParams(magnet, "tr"),
        )
    }

    @Test
    fun `TorrentEngine parseAria2Progress extracts DL UL peers percent and byte sizes`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = TorrentEngine(context)
        val line = "[#a1b2c3 45MiB/100MiB(45%) CN:18 SD:4 DL:2.5MiB UL:512KiB ETA:22s]"
        val progress = engine.parseAria2Progress(line)
        assertNotNull(progress)
        progress!!
        assertEquals(45, progress.percent)
        assertEquals(18, progress.peers)
        assertEquals(45L * 1024L * 1024L, progress.downloadedBytes)
        assertEquals(100L * 1024L * 1024L, progress.totalBytes)
        assertEquals((2.5 * 1024.0 * 1024.0).toLong(), progress.speedBytesPerSec)
        assertEquals(512L * 1024L, progress.uploadSpeedBytesPerSec)
    }

    @Test
    fun `YoutubeDLEngine parseInstagramMediaFromHtml extracts reel single image and carousel`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = YoutubeDLEngine(context)

        val reelHtml = """
            <html><head>
            <meta property="og:title" content="Sample Reel" />
            <meta property="og:image" content="https://scontent.cdninstagram.com/v/thumb.jpg" />
            </head><body>
            <script>{"video_url":"https:\/\/scontent.cdninstagram.com\/v\/reel123.mp4?token=abc\u0026sig=1"}</script>
            </body></html>
        """.trimIndent()
        val reelResult = engine.parseInstagramMediaFromHtml("https://www.instagram.com/reel/ABC123/", reelHtml)
        assertNotNull(reelResult)
        assertEquals(MediaKind.VIDEO, reelResult!!.mediaKind)
        assertEquals(1, reelResult.variants.size)
        assertEquals("https://scontent.cdninstagram.com/v/reel123.mp4?token=abc&sig=1", reelResult.variants.first().url)

        val imageHtml = """
            <html><head>
            <meta property="og:image" content="https://scontent.cdninstagram.com/v/single_photo.jpg?a=1&amp;b=2" />
            </head><body></body></html>
        """.trimIndent()
        val imgResult = engine.parseInstagramMediaFromHtml("https://www.instagram.com/p/IMG123/", imageHtml)
        assertNotNull(imgResult)
        assertEquals(MediaKind.IMAGE, imgResult!!.mediaKind)
        assertEquals("https://scontent.cdninstagram.com/v/single_photo.jpg?a=1&b=2", imgResult.variants.first().url)

        val carouselHtml = """
            <html><body>
            <script>
            {"display_url":"https:\/\/scontent.cdninstagram.com\/v\/slide1.jpg"}
            {"display_url":"https:\/\/scontent.cdninstagram.com\/v\/slide2.webp"}
            {"video_url":"https:\/\/scontent.cdninstagram.com\/v\/slide3.mp4"}
            </script>
            </body></html>
        """.trimIndent()
        val carouselResult = engine.parseInstagramMediaFromHtml("https://www.instagram.com/p/CAR123/", carouselHtml)
        assertNotNull(carouselResult)
        assertEquals(3, carouselResult!!.variants.size)
        assertTrue(carouselResult.variants.any { it.mimeType == "video/mp4" })
        assertTrue(carouselResult.variants.any { it.mimeType == "image/jpeg" })
        assertTrue(carouselResult.variants.any { it.mimeType == "image/webp" })
    }

    @Test
    fun `YouTubeInnerTubeResolver extractVideoId supports all standard URL forms`() {
        assertEquals("dQw4w9WgXcQ", YouTubeInnerTubeResolver.extractVideoId("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=12s"))
        assertEquals("dQw4w9WgXcQ", YouTubeInnerTubeResolver.extractVideoId("https://youtu.be/dQw4w9WgXcQ?si=abc"))
        assertEquals("dQw4w9WgXcQ", YouTubeInnerTubeResolver.extractVideoId("https://www.youtube.com/shorts/dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", YouTubeInnerTubeResolver.extractVideoId("https://www.youtube.com/embed/dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", YouTubeInnerTubeResolver.extractVideoId("https://www.youtube.com/live/dQw4w9WgXcQ"))
        assertNull(YouTubeInnerTubeResolver.extractVideoId("https://example.com/watch?v=dQw4w9WgXcQ"))
    }

    @Test
    fun `YouTubeInnerTubeResolver infers matching UA and picks best 1440p fallback and audio streams`() {
        val vrUa = YouTubeInnerTubeResolver.userAgentForGoogleVideoUrl("https://rr1.googlevideo.com/videoplayback?expire=1&c=ANDROID_VR&itag=271")
        assertNotNull(vrUa)
        assertTrue(vrUa!!.contains("youtube.vr.oculus"))

        val androidUa = YouTubeInnerTubeResolver.userAgentForGoogleVideoUrl("https://rr1.googlevideo.com/videoplayback?c=ANDROID&itag=137")
        assertNotNull(androidUa)
        assertTrue(androidUa!!.contains("com.google.android.youtube"))

        val iosUa = YouTubeInnerTubeResolver.userAgentForGoogleVideoUrl("https://rr1.googlevideo.com/videoplayback?c=IOS&itag=137")
        assertNotNull(iosUa)
        assertTrue(iosUa!!.contains("com.google.ios.youtube"))

        assertNull(YouTubeInnerTubeResolver.userAgentForGoogleVideoUrl("https://rr1.googlevideo.com/videoplayback?c=WEB&itag=18"))

        val profile = YouTubeInnerTubeResolver.PROFILES.first()
        val formatsJson = JSONArray().apply {
            // Ciphered entry must be skipped
            put(JSONObject().apply {
                put("itag", 313)
                put("mimeType", "video/webm; codecs=\"vp9\"")
                put("height", 2160)
                put("signatureCipher", "s=abc")
            })
            // 1440p VP9 video-only
            put(JSONObject().apply {
                put("itag", 271)
                put("url", "https://rr1.googlevideo.com/videoplayback?itag=271&c=ANDROID_VR")
                put("mimeType", "video/webm; codecs=\"vp9\"")
                put("width", 2560)
                put("height", 1440)
                put("fps", 30)
                put("bitrate", 8_000_000L)
                put("contentLength", "50000000")
            })
            // 1080p AVC MP4 video-only
            put(JSONObject().apply {
                put("itag", 137)
                put("url", "https://rr1.googlevideo.com/videoplayback?itag=137&c=ANDROID_VR")
                put("mimeType", "video/mp4; codecs=\"avc1.640028\"")
                put("width", 1920)
                put("height", 1080)
                put("fps", 30)
                put("bitrate", 4_000_000L)
                put("contentLength", "25000000")
            })
            // M4A audio-only
            put(JSONObject().apply {
                put("itag", 140)
                put("url", "https://rr1.googlevideo.com/videoplayback?itag=140&c=ANDROID_VR")
                put("mimeType", "audio/mp4; codecs=\"mp4a.40.2\"")
                put("bitrate", 128_000L)
                put("contentLength", "3000000")
            })
        }

        val parsed = mutableListOf<YouTubeInnerTubeResolver.InnerTubeFormat>()
        YouTubeInnerTubeResolver.parseFormatsInto(formatsJson, profile, parsed)
        assertEquals(3, parsed.size)

        // 1440p request picks VP9 271 + M4A 140 with safe mkv container
        val res1440 = YouTubeInnerTubeResolver.pickBestStreams(parsed, 1440, false, OutputFormat.MP4, profile.name)
        assertNotNull(res1440)
        assertEquals("271", res1440!!.videoOrPrimary.formatId)
        assertEquals("140", res1440.separateAudio?.formatId)
        assertEquals("mkv", res1440.finalExtension)
        assertEquals(profile.userAgent, res1440.videoOrPrimary.headers["User-Agent"])

        // 1080p request picks AVC MP4 137 + M4A 140 with mp4 container
        val res1080 = YouTubeInnerTubeResolver.pickBestStreams(parsed, 1080, false, OutputFormat.MP4, profile.name)
        assertNotNull(res1080)
        assertEquals("137", res1080!!.videoOrPrimary.formatId)
        assertEquals("mp4", res1080.finalExtension)

        // 2160p request gracefully falls back to highest available (1440p) instead of failing
        val res2160 = YouTubeInnerTubeResolver.pickBestStreams(parsed, 2160, false, OutputFormat.MP4, profile.name)
        assertNotNull(res2160)
        assertEquals("271", res2160!!.videoOrPrimary.formatId)

        // Audio-only request picks M4A 140
        val resAudio = YouTubeInnerTubeResolver.pickBestStreams(parsed, null, true, OutputFormat.MP3, profile.name)
        assertNotNull(resAudio)
        assertEquals("140", resAudio!!.videoOrPrimary.formatId)
        assertNull(resAudio.separateAudio)
        assertEquals("mp3", resAudio.finalExtension)

        // Muxed progressive fallback selects muxed MP4 even when higher adaptive streams exist
        val muxedEntry = YouTubeInnerTubeResolver.InnerTubeFormat(
            itag = 18,
            url = "https://rr1.googlevideo.com/videoplayback?itag=18&c=ANDROID_VR",
            mimeType = "video/mp4",
            codecs = "avc1.42001E, mp4a.40.2",
            width = 640,
            height = 360,
            fps = 30,
            bitrate = 600_000L,
            contentLength = 5_000_000L,
            isVideo = true,
            isAudio = true,
            userAgent = profile.userAgent,
            clientProfileName = profile.name,
        )
        val resMuxed = YouTubeInnerTubeResolver.pickBestStreams(
            formats = parsed + muxedEntry,
            maxHeight = 1440,
            isAudioTarget = false,
            outputFormat = OutputFormat.MP4,
            clientProfileName = profile.name,
            preferMuxedOnly = true,
        )
        assertNotNull(resMuxed)
        assertEquals("18", resMuxed!!.videoOrPrimary.formatId)
        assertNull(resMuxed.separateAudio)
        assertEquals("mp4", resMuxed.finalExtension)
    }

    @Test
    fun `YoutubeDLEngine parses GitHub release version and validates zipapp headers`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = YoutubeDLEngine(context)

        assertEquals(
            "2026.12.20",
            engine.parseReleaseVersionFromUrl("https://github.com/yt-dlp/yt-dlp/releases/download/2026.12.20/yt-dlp"),
        )
        assertNull(engine.parseReleaseVersionFromUrl("https://github.com/yt-dlp/yt-dlp/releases/latest"))

        assertTrue(engine.isValidYtdlpZipapp("#!/u".toByteArray(), 3_000_000L))
        assertTrue(engine.isValidYtdlpZipapp(byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4), 3_000_000L))
        assertFalse(engine.isValidYtdlpZipapp("<htm".toByteArray(), 3_000_000L))
        assertFalse(engine.isValidYtdlpZipapp("#!/u".toByteArray(), 50_000L))
    }

    private fun bencodeInt(value: Long): ByteArray = "i${value}e".toByteArray(Charsets.US_ASCII)

    private fun bencodeString(value: String): ByteArray = bencodeBytes(value.toByteArray(Charsets.UTF_8))

    private fun bencodeBytes(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("${bytes.size}:".toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        return out.toByteArray()
    }

    private fun bencodeList(vararg items: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write('l'.code)
        items.forEach(out::write)
        out.write('e'.code)
        return out.toByteArray()
    }

    private fun bencodeDict(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write('d'.code)
        entries.sortedBy { it.first }.forEach { (key, value) ->
            out.write(bencodeString(key))
            out.write(value)
        }
        out.write('e'.code)
        return out.toByteArray()
    }
}
