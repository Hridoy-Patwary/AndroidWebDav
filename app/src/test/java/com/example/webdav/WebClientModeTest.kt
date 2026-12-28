package com.example.webdav

import com.example.data.ServerMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.Socket

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WebClientModeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val metaCache = mutableMapOf<String, MediaMeta>()

    private val fakeInspector = object : MediaInspector {
        override fun getCachedMetadata(node: DavNodeHandle): MediaMeta? {
            return metaCache[node.info.name]
        }

        override fun getMetadata(node: DavNodeHandle): MediaMeta {
            val meta = if (node.info.name.endsWith(".mp4")) {
                MediaMeta(width = 1920, height = 1080, durationMs = 125_000L, hasThumb = true)
            } else {
                MediaMeta()
            }
            metaCache[node.info.name] = meta
            return meta
        }

        override fun getThumbnailJpeg(node: DavNodeHandle, maxSize: Int): ByteArray? {
            return if (node.info.name.endsWith(".mp4")) byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()) else null
        }
    }

    @Test
    fun `web client mode serves ui api metadata and blocks webdav methods`() {
        metaCache.clear()
        val root = tempFolder.newFolder("web_only")
        File(root, "movie.mp4").writeText("video-data")

        val server = WebDavServer(
            port = 0,
            storage = FileDavStorage(root, "Movies"),
            readOnly = false,
            serverMode = ServerMode.WEB_CLIENT,
            mediaInspector = fakeInspector,
            webClientHtmlProvider = { "<html><body>WEB_CLIENT_OK</body></html>" },
            onActivity = {},
            onRequestCountChanged = {},
        )
        server.start()
        try {
            val port = server.actualPort

            val rootResp = sendRawHttp(port, "GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
            assertTrue(rootResp.startsWith("HTTP/1.1 200 OK"))
            assertTrue(rootResp.contains("WEB_CLIENT_OK"))

            // First list call is lazy: uncached media metadata is not eagerly extracted.
            val listResp = sendRawHttp(port, "GET /__api/list?path=/ HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
            assertTrue(listResp.startsWith("HTTP/1.1 200 OK"))
            assertTrue(listResp.contains("\"metaLoaded\":false"))
            assertFalse(listResp.contains("\"width\":1920"))
            assertFalse(listResp.contains("\"durationMs\":125000"))

            // On-demand single GET /__api/meta populates metadata.
            val metaGetResp = sendRawHttp(port, "GET /__api/meta?path=/movie.mp4 HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
            assertTrue(metaGetResp.startsWith("HTTP/1.1 200 OK"))
            assertTrue(metaGetResp.contains("\"width\":1920"))
            assertTrue(metaGetResp.contains("\"height\":1080"))
            assertTrue(metaGetResp.contains("\"durationMs\":125000"))
            assertTrue(metaGetResp.contains("\"hasThumb\":true"))

            // Batch POST /__api/meta also returns metadata for requested visible paths.
            val batchBody = """{"paths":["/movie.mp4"]}"""
            val metaPostResp = sendRawHttp(
                port,
                "POST /__api/meta HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: ${batchBody.toByteArray(Charsets.UTF_8).size}\r\nConnection: close\r\n\r\n$batchBody",
            )
            assertTrue(metaPostResp.startsWith("HTTP/1.1 200 OK"))
            val postJson = org.json.JSONObject(metaPostResp.substringAfter("\r\n\r\n"))
            val movieMeta = postJson.getJSONObject("items").getJSONObject("/movie.mp4")
            assertEquals(1920, movieMeta.getInt("width"))
            assertEquals(1080, movieMeta.getInt("height"))
            assertEquals(125_000L, movieMeta.getLong("durationMs"))
            assertTrue(movieMeta.getBoolean("hasThumb"))

            // Subsequent /__api/list returns the now-cached metadata immediately.
            val cachedListResp = sendRawHttp(port, "GET /__api/list?path=/ HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
            assertTrue(cachedListResp.startsWith("HTTP/1.1 200 OK"))
            assertTrue(cachedListResp.contains("\"metaLoaded\":true"))
            assertTrue(cachedListResp.contains("\"width\":1920"))
            assertTrue(cachedListResp.contains("\"height\":1080"))
            assertTrue(cachedListResp.contains("\"durationMs\":125000"))

            val thumbResp = sendRawHttp(port, "GET /__api/thumb?path=/movie.mp4 HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
            assertTrue(thumbResp.startsWith("HTTP/1.1 200 OK"))
            assertTrue(thumbResp.contains("Content-Type: image/jpeg"))

            val propfindResp = sendRawHttp(port, "PROPFIND / HTTP/1.1\r\nHost: localhost\r\nDepth: 1\r\nConnection: close\r\n\r\n")
            assertTrue(propfindResp.startsWith("HTTP/1.1 403 Forbidden"))

            val mkdirResp = sendRawHttp(port, "POST /__api/mkdir?path=/&name=Clips HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            assertTrue(mkdirResp.startsWith("HTTP/1.1 201 Created"))
            assertTrue(File(root, "Clips").isDirectory)

            val renameResp = sendRawHttp(port, "POST /__api/rename?path=/Clips&newName=Shorts HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            assertTrue(renameResp.startsWith("HTTP/1.1 200 OK"))
            assertFalse(File(root, "Clips").exists())
            assertTrue(File(root, "Shorts").isDirectory)

            val delResp = sendRawHttp(port, "POST /__api/delete?path=/Shorts HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            assertTrue(delResp.startsWith("HTTP/1.1 200 OK"))
            assertFalse(File(root, "Shorts").exists())
        } finally {
            server.stop()
        }
    }

    @Test
    fun `webdav only mode disables web client api and serves classic directory`() {
        val root = tempFolder.newFolder("dav_only")
        File(root, "notes.txt").writeText("hi")

        val server = WebDavServer(
            port = 0,
            storage = FileDavStorage(root, "Classic"),
            readOnly = false,
            serverMode = ServerMode.WEBDAV_ONLY,
            mediaInspector = fakeInspector,
            webClientHtmlProvider = { "<html><body>WEB_CLIENT_SHOULD_NOT_SHOW</body></html>" },
            onActivity = {},
            onRequestCountChanged = {},
        )
        server.start()
        try {
            val port = server.actualPort

            val rootResp = sendRawHttp(port, "GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
            assertTrue(rootResp.startsWith("HTTP/1.1 200 OK"))
            assertFalse(rootResp.contains("WEB_CLIENT_SHOULD_NOT_SHOW"))
            assertTrue(rootResp.contains("notes.txt"))

            val apiResp = sendRawHttp(port, "GET /__api/list?path=/ HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
            assertTrue(apiResp.startsWith("HTTP/1.1 404 Not Found"))

            val propfindResp = sendRawHttp(port, "PROPFIND / HTTP/1.1\r\nHost: localhost\r\nDepth: 1\r\nConnection: close\r\n\r\n")
            assertEquals(true, propfindResp.startsWith("HTTP/1.1 207 Multi-Status"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun `buildThumbnailCandidateTimesUs clamps and deduplicates candidate timestamps`() {
        val unknown = buildThumbnailCandidateTimesUs(0L)
        assertTrue(unknown.isNotEmpty())
        assertEquals(unknown.size, unknown.toSet().size)
        assertTrue(unknown.all { it >= 0L })

        val shortVideo = buildThumbnailCandidateTimesUs(1_500L)
        assertTrue(shortVideo.isNotEmpty())
        assertEquals(shortVideo.size, shortVideo.toSet().size)
        assertTrue(shortVideo.all { it in 0L..1_400_000L })

        val normalVideo = buildThumbnailCandidateTimesUs(60_000L)
        assertTrue(normalVideo.size >= 4)
        assertEquals(normalVideo.size, normalVideo.toSet().size)
        assertTrue(normalVideo.contains(1_000_000L))
        assertTrue(normalVideo.contains(6_000_000L))
        assertTrue(normalVideo.contains(15_000_000L))
        assertTrue(normalVideo.all { it in 0L..59_900_000L })
    }

    @Test
    fun `preview segments skip first 7 seconds and split remaining duration into 10 four second clips`() {
        val tenMin = buildPreviewSegments(durationMs = 600_000L)
        assertEquals(10, tenMin.size)
        for (i in 0 until 10) {
            val expectedStart = 7_000L + i * 59_300L
            assertEquals(expectedStart, tenMin[i].startMs)
            assertEquals(expectedStart + 4_000L, tenMin[i].endMs)
        }

        val shortVid = buildPreviewSegments(durationMs = 25_000L)
        assertEquals(1, shortVid.size)
        assertEquals(7_000L, shortVid[0].startMs)
        assertEquals(25_000L, shortVid[0].endMs)

        val veryShortVid = buildPreviewSegments(durationMs = 5_000L)
        assertEquals(1, veryShortVid.size)
        assertEquals(0L, veryShortVid[0].startMs)
        assertEquals(5_000L, veryShortVid[0].endMs)

        val unknown = buildPreviewSegments(durationMs = 0L)
        assertEquals(1, unknown.size)
        assertEquals(7_000L, unknown[0].startMs)
        assertEquals(47_000L, unknown[0].endMs)

        val twoMin = buildPreviewSegments(durationMs = 120_000L)
        assertEquals(10, twoMin.size)
        assertEquals(7_000L, twoMin[0].startMs)
        assertEquals(18_300L, twoMin[1].startMs)
        assertEquals(108_700L, twoMin[9].startMs)
        assertEquals(112_700L, twoMin[9].endMs)
    }

    @Test
    fun `compute480pDimensions and computeAspectFitSize preserve aspect ratio without upscaling`() {
        val (w4k, h4k) = compute480pDimensions(3840, 2160)
        assertEquals(480, h4k)
        assertEquals(0, w4k % 2)
        assertTrue(w4k in 850..856)

        val (w1440, h1440) = compute480pDimensions(2560, 1440)
        assertEquals(480, h1440)
        assertEquals(0, w1440 % 2)

        val (wp, hp) = compute480pDimensions(1080, 1920)
        assertEquals(480, wp)
        assertEquals(0, hp % 2)
        assertTrue(hp in 850..856)

        val (ws, hs) = compute480pDimensions(640, 360)
        assertEquals(640, ws)
        assertEquals(360, hs)

        val (tw, th) = computeAspectFitSize(3840, 2160, 380)
        assertEquals(380, tw)
        assertTrue(th in 212..215)
    }

    @Test
    fun `tags persist across operations support global search and follow rename delete`() {
        val root = tempFolder.newFolder("tag_root")
        File(root, "movie.mp4").writeText("video")
        val sub = File(root, "Sub").apply { mkdirs() }
        File(sub, "photo.jpg").writeText("img")
        val tagsFile = File(tempFolder.newFolder("store"), "tags.json")
        val store = ItemTagStore(tagsFile, storageScope = "test")

        val server = WebDavServer(
            port = 0,
            storage = FileDavStorage(root, "Media"),
            readOnly = false,
            serverMode = ServerMode.BOTH,
            mediaInspector = fakeInspector,
            tagStore = store,
            webClientHtmlProvider = { "<html></html>" },
            onActivity = {},
            onRequestCountChanged = {},
        )
        server.start()
        try {
            val port = server.actualPort

            val body1 = """{"path":"/movie.mp4","tags":["4k","Vacation","#vacation"]}"""
            val setResp1 = sendRawHttp(
                port,
                "POST /__api/tags HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: ${body1.toByteArray(Charsets.UTF_8).size}\r\nConnection: close\r\n\r\n$body1",
            )
            assertTrue(setResp1.startsWith("HTTP/1.1 200 OK"))
            val setJson1 = org.json.JSONObject(setResp1.substringAfter("\r\n\r\n"))
            assertEquals(2, setJson1.getJSONArray("tags").length())

            val body2 = """{"path":"/Sub/photo.jpg","tags":["Vacation","Summer"]}"""
            val setResp2 = sendRawHttp(
                port,
                "POST /__api/tags HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: ${body2.toByteArray(Charsets.UTF_8).size}\r\nConnection: close\r\n\r\n$body2",
            )
            assertTrue(setResp2.startsWith("HTTP/1.1 200 OK"))

            val searchResp = sendRawHttp(port, "GET /__api/search?tag=vacation HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
            assertTrue(searchResp.startsWith("HTTP/1.1 200 OK"))
            val searchJson = org.json.JSONObject(searchResp.substringAfter("\r\n\r\n"))
            assertEquals(2, searchJson.getJSONArray("items").length())

            // Rename moves tags with the file
            val renameResp = sendRawHttp(port, "POST /__api/rename?path=/movie.mp4&newName=trip.mp4 HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            assertTrue(renameResp.startsWith("HTTP/1.1 200 OK"))
            assertTrue(store.getTags("/movie.mp4").isEmpty())
            assertEquals(listOf("4k", "Vacation"), store.getTags("/trip.mp4"))

            // Delete removes tags
            val delResp = sendRawHttp(port, "POST /__api/delete?path=/trip.mp4 HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            assertTrue(delResp.startsWith("HTTP/1.1 200 OK"))
            assertTrue(store.getTags("/trip.mp4").isEmpty())

            // Persistence check: new store instance loads remaining tags from disk
            val reloaded = ItemTagStore(tagsFile, storageScope = "test")
            assertEquals(listOf("Vacation", "Summer"), reloaded.getTags("/Sub/photo.jpg"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun `preview endpoint handles generating status ready json and byte range streaming`() {
        val root = tempFolder.newFolder("preview_root")
        File(root, "clip.mp4").writeText("video")
        val fakePreviewFile = File(tempFolder.newFolder("preview_cache"), "clip480.mp4").apply {
            writeBytes("0123456789ABCDEF".toByteArray(Charsets.US_ASCII))
        }
        var isReady = false
        val fakeProvider = object : VideoPreviewProvider {
            override fun getOrRequestPreview(node: DavNodeHandle): PreviewStatus {
                return if (isReady) PreviewStatus.Ready(fakePreviewFile) else PreviewStatus.Generating
            }
        }

        val server = WebDavServer(
            port = 0,
            storage = FileDavStorage(root, "Videos"),
            readOnly = false,
            serverMode = ServerMode.WEB_CLIENT,
            mediaInspector = fakeInspector,
            previewProvider = fakeProvider,
            webClientHtmlProvider = { "<html></html>" },
            onActivity = {},
            onRequestCountChanged = {},
        )
        server.start()
        try {
            val port = server.actualPort

            val genResp = sendRawHttp(port, "GET /__api/preview?path=/clip.mp4&status=1 HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
            assertTrue(genResp.startsWith("HTTP/1.1 202 Accepted"))
            assertTrue(genResp.contains("\"generating\""))

            isReady = true
            val readyResp = sendRawHttp(port, "GET /__api/preview?path=/clip.mp4&status=1 HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
            assertTrue(readyResp.startsWith("HTTP/1.1 200 OK"))
            assertTrue(readyResp.contains("\"ready\""))

            val rangeResp = sendRawHttp(port, "GET /__api/preview?path=/clip.mp4 HTTP/1.1\r\nHost: localhost\r\nRange: bytes=2-5\r\nConnection: close\r\n\r\n")
            assertTrue(rangeResp.startsWith("HTTP/1.1 206 Partial Content"))
            assertTrue(rangeResp.contains("Content-Type: video/mp4"))
            assertTrue(rangeResp.contains("Content-Range: bytes 2-5/16"))
            assertEquals("2345", rangeResp.substringAfter("\r\n\r\n"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun `playback progress persists across restarts appears in list and follows rename delete`() {
        val root = tempFolder.newFolder("progress_root")
        File(root, "episode.mp4").writeText("video")
        val progressFile = File(tempFolder.newFolder("progress_store"), "progress.json")
        val store = PlaybackProgressStore(progressFile, storageScope = "test")

        val server = WebDavServer(
            port = 0,
            storage = FileDavStorage(root, "Shows"),
            readOnly = true, // viewer progress should still save even when share is read-only
            serverMode = ServerMode.WEB_CLIENT,
            mediaInspector = fakeInspector,
            progressStore = store,
            webClientHtmlProvider = { "<html></html>" },
            onActivity = {},
            onRequestCountChanged = {},
        )
        server.start()
        try {
            val port = server.actualPort

            val body = """{"path":"/episode.mp4","pos":95.5,"dur":200.0}"""
            val saveResp = sendRawHttp(
                port,
                "POST /__api/progress HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\nConnection: close\r\n\r\n$body",
            )
            assertTrue(saveResp.startsWith("HTTP/1.1 200 OK"))

            val getResp = sendRawHttp(port, "GET /__api/progress?path=/episode.mp4 HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
            assertTrue(getResp.startsWith("HTTP/1.1 200 OK"))
            val getJson = org.json.JSONObject(getResp.substringAfter("\r\n\r\n")).getJSONObject("progress")
            assertEquals(95.5, getJson.getDouble("pos"), 0.01)
            assertEquals(200.0, getJson.getDouble("dur"), 0.01)
            assertFalse(getJson.getBoolean("completed"))

            val listResp = sendRawHttp(port, "GET /__api/list?path=/ HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
            assertTrue(listResp.startsWith("HTTP/1.1 200 OK"))
            val listJson = org.json.JSONObject(listResp.substringAfter("\r\n\r\n"))
            assertTrue(listJson.getBoolean("progressEnabled"))
            val itemProg = listJson.getJSONArray("items").getJSONObject(0).getJSONObject("progress")
            assertEquals(95.5, itemProg.getDouble("pos"), 0.01)

            // Reload from disk to verify persistence across restarts
            val reloaded = PlaybackProgressStore(progressFile, storageScope = "test")
            assertEquals(95.5, reloaded.getProgress("/episode.mp4")?.positionSec ?: 0.0, 0.01)

            // Rename and delete sync
            store.onRename("/episode.mp4", "/ep1.mp4")
            assertEquals(null, store.getProgress("/episode.mp4"))
            assertEquals(95.5, store.getProgress("/ep1.mp4")?.positionSec ?: 0.0, 0.01)

            val delResp = sendRawHttp(port, "DELETE /__api/progress?path=/ep1.mp4 HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
            assertTrue(delResp.startsWith("HTTP/1.1 200 OK"))
            assertEquals(null, store.getProgress("/ep1.mp4"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun `generation api reports counts and runs background metadata generation`() {
        metaCache.clear()
        val root = tempFolder.newFolder("gen_root")
        File(root, "one.mp4").writeText("video1")
        File(root, "two.mp4").writeText("video2")
        val storage = FileDavStorage(root, "Lib")
        val fakePreview = object : VideoPreviewProvider {
            override fun getOrRequestPreview(node: DavNodeHandle): PreviewStatus = PreviewStatus.Generating
            override fun hasCachedPreview(node: DavNodeHandle): Boolean = false
        }
        val manager = MediaGenerationManager(
            storage = storage,
            mediaInspector = fakeInspector,
            previewProvider = fakePreview,
        )

        val server = WebDavServer(
            port = 0,
            storage = storage,
            readOnly = false,
            serverMode = ServerMode.WEB_CLIENT,
            mediaInspector = fakeInspector,
            previewProvider = fakePreview,
            generationManager = manager,
            webClientHtmlProvider = { "<html></html>" },
            onActivity = {},
            onRequestCountChanged = {},
        )
        server.start()
        try {
            val port = server.actualPort

            val startResp = sendRawHttp(port, "POST /__api/generate?action=start&mode=meta HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            assertTrue(startResp.startsWith("HTTP/1.1 200 OK"))

            var snap = org.json.JSONObject()
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline) {
                val statusResp = sendRawHttp(port, "GET /__api/generate HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
                assertTrue(statusResp.startsWith("HTTP/1.1 200 OK"))
                snap = org.json.JSONObject(statusResp.substringAfter("\r\n\r\n"))
                if (!snap.getBoolean("isRunning") && snap.getInt("metaTotal") == 2) break
                Thread.sleep(50L)
            }
            assertFalse(snap.getBoolean("isRunning"))
            assertEquals(2, snap.getInt("metaTotal"))
            assertEquals(2, snap.getInt("metaDone"))
            assertEquals(0, snap.getInt("metaRemaining"))
            assertEquals(2, snap.getInt("previewTotal"))
            assertEquals(0, snap.getInt("previewDone"))
            assertEquals(2, snap.getInt("previewRemaining"))
        } finally {
            manager.shutdown()
            server.stop()
        }
    }

    @Test
    fun `computeWidthFitSize and computePreviewDimensions target 400w auto height without upscaling`() {
        assertEquals(400 to 225, computeWidthFitSize(3840, 2160, 400))
        assertEquals(400 to 225, computeWidthFitSize(2560, 1440, 400))
        assertEquals(200 to 100, computeWidthFitSize(200, 100, 400))
        assertEquals(400 to 711, computeWidthFitSize(1080, 1920, 400))

        assertEquals(400 to 224, computePreviewDimensions(3840, 2160, 400))
        val (pw, ph) = computePreviewDimensions(1080, 1920, 400)
        assertEquals(400, pw)
        assertEquals(0, ph % 2)
        assertEquals(710, ph)
        assertEquals(240 to 134, computePreviewDimensions(241, 135, 400))
    }

    @Test
    fun `hls parser handles master playlists media playlists aes128 html extraction and probe api`() {
        val master = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=854x480
            low/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1920x1080
            hd/index.m3u8
        """.trimIndent()
        val variants = HlsParser.parseM3u8Master(master, "https://cdn.example.com/v/master.m3u8")
        assertEquals(2, variants.size)
        assertEquals(1080, variants[0].height)
        assertEquals("https://cdn.example.com/v/hd/index.m3u8", variants[0].url)
        assertEquals(480, variants[1].height)
        assertEquals("https://cdn.example.com/v/low/index.m3u8", variants[1].url)
        assertTrue(HlsParser.formatResolutionLabel(1920, 1080, 4_500_000L).contains("1080p"))
        assertTrue(HlsParser.formatResolutionLabel(1920, 1080, 4_500_000L).contains("4.5 Mbps"))

        val mediaText = """
            #EXTM3U
            #EXT-X-MEDIA-SEQUENCE:5
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-KEY:METHOD=AES-128,URI="key.bin"
            #EXTINF:6.0,
            seg5.m4s
            #EXTINF:4.5,
            seg6.m4s
        """.trimIndent()
        val media = HlsParser.parseM3u8Media(mediaText, "https://cdn.example.com/v/hd/index.m3u8")
        assertEquals(2, media.segments.size)
        assertEquals("https://cdn.example.com/v/hd/init.mp4", media.initMapUrl)
        assertTrue(media.hasAes128)
        assertEquals("https://cdn.example.com/v/hd/key.bin", media.segments[0].keyUri)
        assertEquals(5L, media.segments[0].sequence)
        assertEquals(6L, media.segments[1].sequence)
        assertEquals(10.5, media.totalDurationSec, 0.01)

        // AES-128 round-trip
        val key = ByteArray(16) { (it + 1).toByte() }
        val plain = "hello hls segment payload".toByteArray(Charsets.UTF_8)
        val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
        val iv = ByteArray(16).apply { this[15] = 5 }
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"), javax.crypto.spec.IvParameterSpec(iv))
        val encrypted = cipher.doFinal(plain)
        assertEquals(
            "hello hls segment payload",
            String(HlsParser.decryptAes128Segment(encrypted, key, null, 5L), Charsets.UTF_8),
        )

        val html = """
            <html><head>
              <meta property="og:title" content="Big Buck &amp; Friends 4K">
              <title>Fallback Title</title>
            </head><body>
              <script>var cfg = {"src":"https:\/\/cdn.example.com\/stream\/master.m3u8?t=1"};</script>
            </body></html>
        """.trimIndent()
        assertEquals("Big Buck & Friends 4K", HlsParser.extractTitleFromHtml(html))
        val extracted = HlsParser.extractMediaUrlsFromHtml(html, "https://site.example.com/watch/1")
        assertEquals(listOf("https://cdn.example.com/stream/master.m3u8?t=1"), extracted)
        assertEquals("Big Buck & Friends 4K.mp4", HlsParser.sanitizeTitleForFileName("Big Buck & Friends 4K", "mp4"))
        assertEquals(
            "playlist.mp4",
            UrlDownloadManager.deriveSafeFileName("playlist.m3u8", "https://cdn.example.com/playlist.m3u8", forceMp4Ext = true),
        )

        // Probe API end-to-end against a local mock streaming page + master m3u8
        val mockHttp = java.net.ServerSocket(0)
        val mockPort = mockHttp.localPort
        val mockThread = Thread {
            repeat(2) {
                runCatching {
                    mockHttp.accept().use { sock ->
                        val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                        val reqLine = reader.readLine().orEmpty()
                        while (true) {
                            val h = reader.readLine() ?: break
                            if (h.isEmpty()) break
                        }
                        val (ctype, body) = if (reqLine.contains("/watch")) {
                            "text/html; charset=utf-8" to
                                """<html><head><title>Ocean Documentary</title></head><body><script>var u="http://127.0.0.1:$mockPort/master.m3u8";</script></body></html>"""
                        } else {
                            "application/vnd.apple.mpegurl" to
                                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720\n720p.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360\n360p.m3u8\n"
                        }
                        val bytes = body.toByteArray(Charsets.UTF_8)
                        val resp = "HTTP/1.1 200 OK\r\nContent-Type: $ctype\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                        sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                        sock.getOutputStream().write(bytes)
                        sock.getOutputStream().flush()
                    }
                }
            }
        }.apply { start() }

        val root = tempFolder.newFolder("probe_root")
        val dlManager = UrlDownloadManager(FileDavStorage(root, "Downloads"))
        val server = WebDavServer(
            port = 0,
            storage = FileDavStorage(root, "Downloads"),
            readOnly = false,
            serverMode = ServerMode.WEB_CLIENT,
            downloadManager = dlManager,
            webClientHtmlProvider = { "<html></html>" },
            onActivity = {},
            onRequestCountChanged = {},
        )
        server.start()
        try {
            val probeBody = """{"url":"http://127.0.0.1:$mockPort/watch"}"""
            val probeResp = sendRawHttp(
                server.actualPort,
                "POST /__api/download?action=probe HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: ${probeBody.toByteArray(Charsets.UTF_8).size}\r\nConnection: close\r\n\r\n$probeBody",
            )
            assertTrue(probeResp.startsWith("HTTP/1.1 200 OK"))
            val json = org.json.JSONObject(probeResp.substringAfter("\r\n\r\n"))
            assertEquals("Ocean Documentary", json.getString("title"))
            assertEquals("Ocean Documentary.mp4", json.getString("suggestedFileName"))
            assertEquals("page", json.getString("sourceType"))
            val opts = json.getJSONArray("options")
            assertEquals(2, opts.length())
            assertEquals(720, opts.getJSONObject(0).getInt("height"))
            assertEquals(360, opts.getJSONObject(1).getInt("height"))
            assertEquals("hls", opts.getJSONObject(0).getString("type"))
        } finally {
            mockThread.join(2000L)
            runCatching { mockHttp.close() }
            dlManager.shutdown()
            server.stop()
        }
    }

    @Test
    fun `pickBestDecoderCandidate prefers dav1d software decoder for high-res AV1`() {
        val candidates = listOf(
            VideoCodecCandidate(name = "c2.qti.av1.decoder", isSoftware = false),
            VideoCodecCandidate(name = "c2.android.av1.decoder", isSoftware = true),
            VideoCodecCandidate(name = "c2.android.av1-dav1d.decoder", isSoftware = true),
            VideoCodecCandidate(name = "OMX.google.av1.decoder", isSoftware = true),
        )
        assertEquals(
            "c2.android.av1-dav1d.decoder",
            pickBestDecoderCandidate(candidates, preferSoftware = true),
        )
        assertEquals(
            "c2.qti.av1.decoder",
            pickBestDecoderCandidate(candidates, preferSoftware = false),
        )
        assertEquals(
            null,
            pickBestDecoderCandidate(
                listOf(VideoCodecCandidate(name = "c2.qti.av1.decoder", isSoftware = false)),
                preferSoftware = true,
            ),
        )
    }

    @Test
    fun `computeFuzzyMatchPercent scores exact prefix substring typo and unrelated accurately`() {
        assertEquals(100, computeFuzzyMatchPercent("Inception.2010.4K.mp4", "Inception.2010.4K.mp4"))
        assertEquals(100, computeFuzzyMatchPercent("Inception", "Inception.mp4"))
        val prefix = computeFuzzyMatchPercent("Incep", "Inception.2010.mp4")
        assertTrue("Expected prefix >= 85, got $prefix", prefix >= 85)
        val substr = computeFuzzyMatchPercent("2010", "Inception.2010.mp4")
        assertTrue("Expected substring >= 72, got $substr", substr >= 72)
        val typo = computeFuzzyMatchPercent("Incepton", "Inception.mp4")
        assertTrue("Expected typo >= 70, got $typo", typo >= 70)
        val unrelated = computeFuzzyMatchPercent("banana", "Inception.2010.4K.mp4")
        assertTrue("Expected unrelated < 40, got $unrelated", unrelated < 40)
    }

    @Test
    fun `post fuzzy search endpoint root query and api return match percentages sorted descending`() {
        val root = tempFolder.newFolder("search_root")
        File(root, "Inception.mp4").writeText("a")
        File(root, "Inception_Director_Cut_4K.mp4").writeText("b")
        File(root, "Interstellar.mp4").writeText("c")
        File(root, "notes.txt").writeText("d")

        val server = WebDavServer(
            port = 0,
            storage = FileDavStorage(root, "Media"),
            readOnly = false,
            serverMode = ServerMode.WEB_CLIENT,
            mediaInspector = fakeInspector,
            webClientHtmlProvider = { "<html><body>WEB</body></html>" },
            onActivity = {},
            onRequestCountChanged = {},
        )
        server.start()
        try {
            val port = server.actualPort

            val rootPost = sendRawHttp(
                port,
                "POST /?search=Inception HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
            )
            assertTrue(rootPost.startsWith("HTTP/1.1 200 OK"))
            val rootJson = org.json.JSONObject(rootPost.substringAfter("\r\n\r\n"))
            val rootItems = rootJson.getJSONArray("items")
            assertTrue(rootItems.length() >= 2)
            assertEquals("Inception.mp4", rootItems.getJSONObject(0).getString("name"))
            assertEquals(100, rootItems.getJSONObject(0).getInt("matchPercent"))
            assertEquals("100%", rootItems.getJSONObject(0).getString("matchLabel"))
            assertTrue(
                rootItems.getJSONObject(0).getInt("matchPercent") >=
                    rootItems.getJSONObject(1).getInt("matchPercent"),
            )

            val apiBody = """{"search":"Incepton"}"""
            val apiPost = sendRawHttp(
                port,
                "POST /__api/search HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: ${apiBody.toByteArray(Charsets.UTF_8).size}\r\nConnection: close\r\n\r\n$apiBody",
            )
            assertTrue(apiPost.startsWith("HTTP/1.1 200 OK"))
            val apiJson = org.json.JSONObject(apiPost.substringAfter("\r\n\r\n"))
            val apiItems = apiJson.getJSONArray("items")
            assertTrue(apiItems.length() >= 1)
            assertEquals("Inception.mp4", apiItems.getJSONObject(0).getString("name"))
            assertTrue(apiItems.getJSONObject(0).getInt("matchPercent") in 70..99)
            assertTrue(apiItems.getJSONObject(0).getString("matchLabel").endsWith("%"))

            val getJsonResp = sendRawHttp(
                port,
                "GET /?search=Inception HTTP/1.1\r\nHost: localhost\r\nAccept: application/json\r\nConnection: close\r\n\r\n",
            )
            assertTrue(getJsonResp.startsWith("HTTP/1.1 200 OK"))
            assertTrue(getJsonResp.contains("\"matchLabel\":\"100%\""))
        } finally {
            server.stop()
        }
    }

    @Test
    fun `download api validates permissions and urls and sanitizes filenames`() {
        assertEquals("safe_file.mp4", UrlDownloadManager.deriveSafeFileName("safe/file.mp4", "https://example.com/a.mp4"))
        assertEquals("clip.mp4", UrlDownloadManager.deriveSafeFileName("", "https://example.com/videos/clip.mp4?token=1"))
        assertEquals(null, UrlDownloadManager.deriveSafeFileName("..", "https://example.com/a.mp4"))

        val root = tempFolder.newFolder("dl_root")
        val storage = FileDavStorage(root, "Downloads")
        val dlManager = UrlDownloadManager(storage)

        val readOnlyServer = WebDavServer(
            port = 0,
            storage = storage,
            readOnly = true,
            serverMode = ServerMode.WEB_CLIENT,
            downloadManager = dlManager,
            webClientHtmlProvider = { "<html></html>" },
            onActivity = {},
            onRequestCountChanged = {},
        )
        readOnlyServer.start()
        try {
            val body = """{"action":"start","url":"https://example.com/test.mp4","name":"test.mp4","path":"/"}"""
            val roResp = sendRawHttp(
                readOnlyServer.actualPort,
                "POST /__api/download HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\nConnection: close\r\n\r\n$body",
            )
            assertTrue(roResp.startsWith("HTTP/1.1 403 Forbidden"))
        } finally {
            readOnlyServer.stop()
        }

        val rwServer = WebDavServer(
            port = 0,
            storage = storage,
            readOnly = false,
            serverMode = ServerMode.WEB_CLIENT,
            downloadManager = dlManager,
            webClientHtmlProvider = { "<html></html>" },
            onActivity = {},
            onRequestCountChanged = {},
        )
        rwServer.start()
        try {
            val badScheme = """{"action":"start","url":"ftp://example.com/test.mp4","name":"test.mp4","path":"/"}"""
            val badResp = sendRawHttp(
                rwServer.actualPort,
                "POST /__api/download HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: ${badScheme.toByteArray(Charsets.UTF_8).size}\r\nConnection: close\r\n\r\n$badScheme",
            )
            assertTrue(badResp.startsWith("HTTP/1.1 400 Bad Request"))

            val missingUrl = """{"action":"start","path":"/"}"""
            val missResp = sendRawHttp(
                rwServer.actualPort,
                "POST /__api/download HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: ${missingUrl.toByteArray(Charsets.UTF_8).size}\r\nConnection: close\r\n\r\n$missingUrl",
            )
            assertTrue(missResp.startsWith("HTTP/1.1 400 Bad Request"))

            val listResp = sendRawHttp(
                rwServer.actualPort,
                "GET /__api/download HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n",
            )
            assertTrue(listResp.startsWith("HTTP/1.1 200 OK"))
            assertTrue(listResp.contains("\"tasks\":[]"))
        } finally {
            dlManager.shutdown()
            rwServer.stop()
        }
    }

    @Test
    fun `pwa manifest service worker and icon endpoints serve valid headers`() {
        val root = tempFolder.newFolder("pwa_root")
        val server = WebDavServer(
            port = 0,
            storage = FileDavStorage(root, "PWA"),
            readOnly = false,
            serverMode = ServerMode.WEB_CLIENT,
            webClientHtmlProvider = { "<html></html>" },
            onActivity = {},
            onRequestCountChanged = {},
        )
        server.start()
        try {
            val port = server.actualPort

            val manifestResp = sendRawHttp(port, "GET /manifest.webmanifest HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
            assertTrue(manifestResp.startsWith("HTTP/1.1 200 OK"))
            assertTrue(manifestResp.contains("application/manifest+json"))
            assertTrue(manifestResp.contains("DAVShare"))

            val swResp = sendRawHttp(port, "GET /sw.js HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
            assertTrue(swResp.startsWith("HTTP/1.1 200 OK"))
            assertTrue(swResp.contains("Service-Worker-Allowed: /"))

            val iconResp = sendRawHttp(port, "GET /__pwa/icon.svg HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
            assertTrue(iconResp.startsWith("HTTP/1.1 200 OK"))
            assertTrue(iconResp.contains("image/svg+xml"))
            assertTrue(iconResp.contains("<svg"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun `html entities including exec entity and semicolons are stripped from titles and filenames`() {
        val cleanedTitle = HlsParser.sanitizeTitleForFileName("My&exec; Video&ndash;Clip&#x27;s; Best", "mp4")
        assertTrue("Unexpected &exec; or ; in $cleanedTitle", !cleanedTitle.contains("&exec;") && !cleanedTitle.contains(";"))
        assertTrue("Expected decoded title in $cleanedTitle", cleanedTitle.contains("My") && cleanedTitle.contains("Video"))
        assertTrue(cleanedTitle.endsWith(".mp4"))

        val safeName = UrlDownloadManager.deriveSafeFileName("Cool&exec;Clip&#x21;.mp4", "https://example.com/v.mp4")
        assertEquals("CoolClip!.mp4", safeName)
        assertEquals("It's Great.mp4", HlsParser.decodeHtmlEntities("It&#x27;s Great.mp4"))
    }

    @Test
    fun `preview url filter rejects thumbnail previews and prioritizes master playlists`() {
        assertTrue(HlsParser.looksLikePreviewVideoUrl("https://cdn.example.com/previews/12345_preview.mp4"))
        assertTrue(HlsParser.looksLikePreviewVideoUrl("https://cdn.example.com/thumbs/hover.m3u8"))
        assertTrue(!HlsParser.looksLikePreviewVideoUrl("https://cdn.example.com/videos/12345/master.m3u8"))
        assertTrue(HlsParser.isMasterPlaylistUrlHint("https://cdn.example.com/videos/12345/master.m3u8"))
        assertTrue(!HlsParser.isMasterPlaylistUrlHint("https://cdn.example.com/videos/12345/720p.m3u8"))
    }

    @Test
    fun `multi word fuzzy search returns partial single word matches ranked below full matches`() {
        val both = computeFuzzyMatchPercent("honey bun", "honey_bun_recipe.mp4")
        val honeyOnly = computeFuzzyMatchPercent("honey bun", "honey_cake.mp4")
        val bunOnly = computeFuzzyMatchPercent("honey bun", "fresh_bun.mp4")
        val unrelated = computeFuzzyMatchPercent("honey bun", "quantum_physics.mp4")

        assertTrue("Expected both ($both) > honeyOnly ($honeyOnly)", both > honeyOnly)
        assertTrue("Expected both ($both) > bunOnly ($bunOnly)", both > bunOnly)
        assertTrue("Expected honeyOnly >= 42, got $honeyOnly", honeyOnly >= 42)
        assertTrue("Expected bunOnly >= 42, got $bunOnly", bunOnly >= 42)
        assertTrue("Expected unrelated < 35, got $unrelated", unrelated < 35)
    }

    @Test
    fun `incremental muxer splits Annex-B NAL units and parses H264 SPS dimensions`() {
        val sps = byteArrayOf(
            0x67.toByte(), 0x42.toByte(), 0xC0.toByte(), 0x1F.toByte(),
            0xF6.toByte(), 0x02.toByte(), 0x80.toByte(), 0x2D.toByte(),
            0xC8.toByte(),
        )
        val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val annexB = byteArrayOf(0, 0, 0, 1) + sps + byteArrayOf(0, 0, 1) + pps
        val nals = IncrementalTsToMp4Muxer.splitAnnexBNals(annexB)
        assertEquals(2, nals.size)
        assertEquals(7, nals[0][0].toInt() and 0x1F)
        assertEquals(8, nals[1][0].toInt() and 0x1F)

        val dims = IncrementalTsToMp4Muxer.parseH264SpsSize(nals[0])
        assertEquals(1280 to 720, dims)
    }

    @Test
    fun `api endpoints and OPTIONS preflight include CORS headers for browser extension`() {
        val root = tempFolder.newFolder("cors_root")
        val server = WebDavServer(
            port = 0,
            storage = FileDavStorage(root, "CORS"),
            readOnly = false,
            serverMode = ServerMode.WEB_CLIENT,
            webClientHtmlProvider = { "<html></html>" },
            onActivity = {},
            onRequestCountChanged = {},
        )
        server.start()
        try {
            val port = server.actualPort
            val optResp = sendRawHttp(
                port,
                "OPTIONS /__api/download HTTP/1.1\r\nHost: localhost\r\nOrigin: chrome-extension://abc\r\nConnection: close\r\n\r\n",
            )
            assertTrue(optResp.startsWith("HTTP/1.1 200 OK"))
            assertTrue(optResp.contains("Access-Control-Allow-Origin: *"))

            val listResp = sendRawHttp(
                port,
                "GET /__api/list?path=/ HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n",
            )
            assertTrue(listResp.startsWith("HTTP/1.1 200 OK"))
            assertTrue(listResp.contains("Access-Control-Allow-Origin: *"))
        } finally {
            server.stop()
        }
    }

    private fun sendRawHttp(port: Int, rawRequest: String): String {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5000
            socket.getOutputStream().write(rawRequest.toByteArray(Charsets.UTF_8))
            socket.getOutputStream().flush()
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            return reader.readText()
        }
    }
}
