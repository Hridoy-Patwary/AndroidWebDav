package com.example.webdav

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class UrlDownloadTask(
    val id: String,
    val url: String,
    val fileName: String,
    val targetPath: String,
    val streamType: String = "file", // "file" or "hls"
    @Volatile var status: String = "queued", // queued, downloading, done, error, cancelled
    @Volatile var downloadedBytes: Long = 0L,
    @Volatile var totalBytes: Long = -1L,
    @Volatile var segmentsDone: Int = 0,
    @Volatile var segmentsTotal: Int = 0,
    @Volatile var statusDetail: String? = null,
    @Volatile var speedBps: Long = 0L,
    @Volatile var errorMessage: String? = null,
    val createdAtMillis: Long = System.currentTimeMillis(),
    @Volatile var completedAtMillis: Long = 0L,
) {
    val cancelFlag = AtomicBoolean(false)

    val percent: Int
        get() = when {
            status == "done" -> 100
            segmentsTotal > 0 -> ((segmentsDone * 100L) / segmentsTotal).toInt().coerceIn(0, 99)
            totalBytes > 0L -> ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
            else -> 0
        }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("url", url)
        .put("fileName", fileName)
        .put("targetPath", targetPath)
        .put("streamType", streamType)
        .put("status", status)
        .put("downloadedBytes", downloadedBytes)
        .put("totalBytes", totalBytes)
        .put("segmentsDone", segmentsDone)
        .put("segmentsTotal", segmentsTotal)
        .put("statusDetail", statusDetail ?: JSONObject.NULL)
        .put("percent", percent)
        .put("speedBps", speedBps)
        .put("error", errorMessage ?: JSONObject.NULL)
        .put("createdAtMillis", createdAtMillis)
        .put("completedAtMillis", completedAtMillis)
}

/**
 * Downloads remote HTTP/HTTPS files, direct HLS (.m3u8) streams, and videos discovered on
 * streaming web pages (via fast HTML scan + optional headless WebView sniffer) directly into
 * a folder in [DavStorage] with live progress, speed, segment counters, and cancellation.
 */
class UrlDownloadManager(
    private val storage: DavStorage,
    private val tempDir: File? = null,
    private val headlessSniffer: ((String) -> SniffedPageResult?)? = null,
    private val onFileCompleted: (() -> Unit)? = null,
) {
    private val executor = Executors.newFixedThreadPool(2)
    private val tasksById = ConcurrentHashMap<String, UrlDownloadTask>()
    private val taskOrder = CopyOnWriteArrayList<UrlDownloadTask>()
    private val activeConnections = ConcurrentHashMap<String, HttpURLConnection>()
    @Volatile private var shutdownRequested = false

    fun probeUrl(rawUrl: String): Result<UrlProbeResult> {
        val cleanUrl = rawUrl.trim()
        val parsedUri = validateHttpUrl(cleanUrl)
            ?: return Result.failure(IllegalArgumentException("Enter a valid http:// or https:// URL"))

        return runCatching {
            val defaultUa = HeadlessStreamSniffer.DESKTOP_USER_AGENT
            val conn = openFollowingRedirects(
                startUrl = cleanUrl,
                maxRedirects = 5,
                referer = null,
                userAgent = defaultUa,
            )
            val finalUrl = conn.url?.toString() ?: cleanUrl
            val code = conn.responseCode
            val contentType = conn.contentType?.lowercase(Locale.US).orEmpty()
            val contentLength = conn.contentLengthLong

            if (code !in 200..299) {
                conn.disconnect()
                throw IllegalStateException("Server returned HTTP $code")
            }

            // 1. Direct HLS / m3u8 URL
            if (isHlsResponse(finalUrl, contentType)) {
                val text = readLimitedText(conn, 2 * 1024 * 1024)
                conn.disconnect()
                val title = deriveTitleFromUrlPath(finalUrl)
                val options = buildHlsOptions(
                    playlistUrl = finalUrl,
                    playlistText = text,
                    referer = cleanUrl,
                    userAgent = defaultUa,
                    idPrefix = "hls",
                )
                return@runCatching UrlProbeResult(
                    sourceUrl = finalUrl,
                    title = title,
                    suggestedFileName = HlsParser.sanitizeTitleForFileName(title, "mp4"),
                    sourceType = "hls",
                    usedHeadlessBrowser = false,
                    options = options,
                )
            }

            // 2. HTML streaming page URL
            if (contentType.contains("text/html") || contentType.contains("application/xhtml")) {
                val html = readLimitedText(conn, 1500 * 1024)
                conn.disconnect()

                var pageTitle = HlsParser.extractTitleFromHtml(html)
                    ?: deriveTitleFromUrlPath(finalUrl)
                val candidateUrls = LinkedHashSet<String>()
                candidateUrls.addAll(HlsParser.extractMediaUrlsFromHtml(html, finalUrl))

                // Fast check up to 2 embedded player iframes for .m3u8/.mp4
                if (candidateUrls.none { HlsParser.looksLikeHlsUrl(it) }) {
                    val iframes = HlsParser.extractIframeUrlsFromHtml(html, finalUrl)
                    for (iframeUrl in iframes.take(2)) {
                        runCatching {
                            val iframeConn = openFollowingRedirects(iframeUrl, 3, finalUrl, defaultUa)
                            if (iframeConn.responseCode in 200..299) {
                                val iframeText = readLimitedText(iframeConn, 768 * 1024)
                                candidateUrls.addAll(HlsParser.extractMediaUrlsFromHtml(iframeText, iframeUrl))
                            }
                            iframeConn.disconnect()
                        }
                    }
                }

                // If static HTML didn't yield any stream URLs, invoke headless WebView sniffer
                var usedHeadless = false
                var referer = finalUrl
                var userAgent = defaultUa
                if (candidateUrls.isEmpty() && headlessSniffer != null) {
                    usedHeadless = true
                    val sniffed = runCatching { headlessSniffer?.invoke(finalUrl) }.getOrNull()
                    if (sniffed != null) {
                        if (!sniffed.title.isNullOrBlank()) {
                            pageTitle = sniffed.title
                        }
                        if (!sniffed.referer.isNullOrBlank()) referer = sniffed.referer
                        if (!sniffed.userAgent.isNullOrBlank()) userAgent = sniffed.userAgent
                        candidateUrls.addAll(sniffed.streamUrls)
                    }
                }

                // Filter out obvious small preview/thumbnail clips before probing playlists
                val filteredCandidates = candidateUrls.filterNot { HlsParser.looksLikePreviewVideoUrl(it) }
                val usableCandidates = if (filteredCandidates.isNotEmpty()) filteredCandidates else candidateUrls.toList()

                val options = mutableListOf<ProbeStreamOption>()
                val hlsSegmentCounts = HashMap<String, Int>()
                val hlsCandidates = usableCandidates
                    .filter { HlsParser.looksLikeHlsUrl(it) }
                    .sortedByDescending { if (HlsParser.isMasterPlaylistUrlHint(it)) 1 else 0 }
                    .take(4)
                for ((idx, hlsUrl) in hlsCandidates.withIndex()) {
                    val playlistText = runCatching {
                        val pc = openFollowingRedirects(hlsUrl, 4, referer, userAgent)
                        if (pc.responseCode in 200..299) {
                            readLimitedText(pc, 2 * 1024 * 1024).also { pc.disconnect() }
                        } else {
                            pc.disconnect()
                            null
                        }
                    }.getOrNull()
                    if (!playlistText.isNullOrBlank()) {
                        val built = buildHlsOptions(
                            playlistUrl = hlsUrl,
                            playlistText = playlistText,
                            referer = referer,
                            userAgent = userAgent,
                            idPrefix = "hls$idx",
                            segmentCountOut = hlsSegmentCounts,
                        )
                        options.addAll(built)
                    } else {
                        options.add(
                            ProbeStreamOption(
                                id = "hls$idx",
                                label = "HLS Stream #${idx + 1}",
                                url = hlsUrl,
                                type = "hls",
                                referer = referer,
                                userAgent = userAgent,
                            ),
                        )
                    }
                }

                // Drop short HLS preview/bumper streams when a full-length stream is present
                val hasLongHls = options.any { opt ->
                    opt.type == "hls" && (
                        (opt.durationSec != null && opt.durationSec >= 45.0) ||
                            (hlsSegmentCounts[opt.url] ?: 0) >= 8 ||
                            opt.width != null || opt.height != null
                        )
                }
                if (hasLongHls) {
                    options.removeAll { opt ->
                        if (opt.type != "hls" || opt.width != null || opt.height != null) return@removeAll false
                        val dur = opt.durationSec
                        val segs = hlsSegmentCounts[opt.url]
                        (dur != null && dur > 0.0 && dur < 20.0) || (segs != null && segs in 1..3)
                    }
                }

                val directCandidates = usableCandidates.filter { !HlsParser.looksLikeHlsUrl(it) }.take(6)
                val directOptions = mutableListOf<ProbeStreamOption>()
                for ((idx, mediaUrl) in directCandidates.withIndex()) {
                    val ext = mediaUrl.substringBefore('?').substringAfterLast('.', "mp4").lowercase(Locale.US)
                    val remoteSize = probeRemoteContentLength(mediaUrl, referer, userAgent)
                    val sizeSuffix = remoteSize?.takeIf { it > 0L }?.let { " (${formatBytesShort(it)})" }.orEmpty()
                    directOptions.add(
                        ProbeStreamOption(
                            id = "mp4$idx",
                            label = "Direct ${ext.uppercase(Locale.US)} Video${if (directCandidates.size > 1) " #${idx + 1}" else ""}$sizeSuffix",
                            url = mediaUrl,
                            type = "mp4",
                            estimatedBytes = remoteSize?.takeIf { it > 0L },
                            referer = referer,
                            userAgent = userAgent,
                        ),
                    )
                }

                // Filter out tiny direct preview/thumbnail clips when larger videos or HLS streams exist
                val hasSubstantialDirect = directOptions.any { (it.estimatedBytes ?: 0L) >= 1_000_000L }
                val hasHlsOptions = options.isNotEmpty()
                val keptDirect = if (hasSubstantialDirect || hasHlsOptions) {
                    directOptions.filter { opt ->
                        val bytes = opt.estimatedBytes
                        when {
                            bytes == null -> true
                            hasSubstantialDirect -> bytes >= 1_000_000L
                            hasHlsOptions -> bytes >= 250_000L
                            else -> true
                        }
                    }
                } else if (directOptions.size > 1) {
                    val nonTiny = directOptions.filter { (it.estimatedBytes ?: Long.MAX_VALUE) >= 250_000L }
                    if (nonTiny.isNotEmpty()) nonTiny else directOptions
                } else {
                    directOptions
                }
                options.addAll(keptDirect)

                // If filtering somehow removed every single direct option, restore originals
                if (options.isEmpty() && directOptions.isNotEmpty()) {
                    options.addAll(directOptions)
                }

                if (options.isEmpty()) {
                    throw IllegalStateException("No downloadable video or HLS (.m3u8) stream found on that page")
                }

                val ext = if (options.first().type == "mp4") {
                    options.first().url.substringBefore('?').substringAfterLast('.', "mp4")
                        .takeIf { it.length in 2..5 } ?: "mp4"
                } else {
                    "mp4"
                }

                return@runCatching UrlProbeResult(
                    sourceUrl = finalUrl,
                    title = pageTitle,
                    suggestedFileName = HlsParser.sanitizeTitleForFileName(pageTitle, ext),
                    sourceType = "page",
                    usedHeadlessBrowser = usedHeadless,
                    options = options.distinctBy { it.url },
                )
            }

            // 3. Direct file URL
            conn.disconnect()
            val rawName = deriveSafeFileName(null, finalUrl) ?: "download.bin"
            val title = rawName.substringBeforeLast('.', rawName)
            val label = buildString {
                append(rawName.substringAfterLast('.', "FILE").uppercase(Locale.US))
                append(" · Direct File")
                if (contentLength > 0L) append(" (${formatBytesShort(contentLength)})")
            }
            UrlProbeResult(
                sourceUrl = finalUrl,
                title = title,
                suggestedFileName = rawName,
                sourceType = "file",
                usedHeadlessBrowser = false,
                options = listOf(
                    ProbeStreamOption(
                        id = "file0",
                        label = label,
                        url = finalUrl,
                        type = "file",
                        estimatedBytes = contentLength.takeIf { it > 0L },
                        contentType = contentType.ifBlank { null },
                    ),
                ),
            )
        }
    }

    fun enqueue(
        rawUrl: String,
        requestedName: String?,
        targetDirPath: String,
        streamType: String = "auto",
        referer: String? = null,
        userAgent: String? = null,
    ): Result<UrlDownloadTask> {
        if (shutdownRequested) return Result.failure(IllegalStateException("Downloader stopped"))
        val cleanUrl = rawUrl.trim()
        validateHttpUrl(cleanUrl)
            ?: return Result.failure(IllegalArgumentException("Only http:// and https:// URLs are supported"))

        val dirSegments = WebDavXml.decodePathSegments(targetDirPath)
        val parent = storage.resolve(dirSegments)
            ?: return Result.failure(IllegalArgumentException("Target folder not found"))
        if (!parent.info.isDirectory) {
            return Result.failure(IllegalArgumentException("Target path is not a folder"))
        }

        val resolvedType = when (streamType.lowercase(Locale.US)) {
            "hls", "m3u8" -> "hls"
            "file", "mp4" -> "file"
            else -> if (HlsParser.looksLikeHlsUrl(cleanUrl)) "hls" else "file"
        }

        val derivedName = deriveSafeFileName(
            requestedName = requestedName,
            rawUrl = cleanUrl,
            forceMp4Ext = (resolvedType == "hls"),
        ) ?: return Result.failure(IllegalArgumentException("Invalid file name"))

        val task = UrlDownloadTask(
            id = UUID.randomUUID().toString().substring(0, 8),
            url = cleanUrl,
            fileName = derivedName,
            targetPath = if (dirSegments.isEmpty()) "/$derivedName" else "/${dirSegments.joinToString("/")}/$derivedName",
            streamType = resolvedType,
            statusDetail = if (resolvedType == "hls") "Fetching playlist…" else null,
        )
        tasksById[task.id] = task
        taskOrder.add(0, task)
        while (taskOrder.size > 40) {
            val oldest = taskOrder.removeAt(taskOrder.lastIndex)
            if (oldest.status != "downloading" && oldest.status != "queued") {
                tasksById.remove(oldest.id)
            }
        }

        executor.submit {
            if (resolvedType == "hls") {
                runHlsDownload(task, dirSegments, referer, userAgent ?: HeadlessStreamSniffer.DESKTOP_USER_AGENT)
            } else {
                runDirectDownload(task, dirSegments, referer, userAgent ?: "DAVShare-Downloader/1.0")
            }
        }
        return Result.success(task)
    }

    fun cancel(id: String): Boolean {
        val task = tasksById[id] ?: return false
        task.cancelFlag.set(true)
        if (task.status == "queued" || task.status == "downloading") {
            task.status = "cancelled"
            task.speedBps = 0L
            task.statusDetail = null
            task.completedAtMillis = System.currentTimeMillis()
        }
        activeConnections[id]?.let { conn ->
            runCatching { conn.disconnect() }
        }
        return true
    }

    fun clearFinished() {
        val toRemove = taskOrder.filter { it.status == "done" || it.status == "error" || it.status == "cancelled" }
        toRemove.forEach {
            taskOrder.remove(it)
            tasksById.remove(it.id)
        }
    }

    fun listTasksJson(): JSONArray {
        val arr = JSONArray()
        for (task in taskOrder) {
            arr.put(task.toJson())
        }
        return arr
    }

    fun shutdown() {
        shutdownRequested = true
        for (task in taskOrder) {
            if (task.status == "queued" || task.status == "downloading") {
                cancel(task.id)
            }
        }
        executor.shutdownNow()
    }

    private fun runDirectDownload(
        task: UrlDownloadTask,
        dirSegments: List<String>,
        referer: String?,
        userAgent: String,
    ) {
        if (task.cancelFlag.get() || shutdownRequested) {
            task.status = "cancelled"
            task.completedAtMillis = System.currentTimeMillis()
            return
        }
        task.status = "downloading"
        var connection: HttpURLConnection? = null
        var createdNode: DavNodeHandle? = null
        var createdNew = false

        try {
            val parent = storage.resolve(dirSegments)
                ?: throw IllegalStateException("Target folder unavailable")

            connection = openFollowingRedirects(task.url, 5, referer, userAgent)
            activeConnections[task.id] = connection
            val code = connection.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("Server returned HTTP $code")
            }

            // If an auto-detected direct URL turns out to be an m3u8 playlist, switch to HLS downloader
            val cType = connection.contentType?.lowercase(Locale.US).orEmpty()
            val finalUrl = connection.url?.toString() ?: task.url
            if (isHlsResponse(finalUrl, cType)) {
                connection.disconnect()
                activeConnections.remove(task.id)
                runHlsDownload(task, dirSegments, referer, userAgent)
                return
            }

            val contentLength = connection.contentLengthLong
            task.totalBytes = if (contentLength > 0L) contentLength else -1L

            val existing = storage.resolve(dirSegments + task.fileName)
            if (existing != null && existing.info.isDirectory) {
                throw IllegalStateException("A folder named '${task.fileName}' already exists")
            }
            val mime = guessMimeType(task.fileName, false)
            val targetNode = existing ?: parent.createFile(task.fileName, mime)
                ?: throw IllegalStateException("Could not create file '${task.fileName}'")
            if (existing == null) {
                createdNode = targetNode
                createdNew = true
            }

            val outStream = targetNode.openOutputStream()
                ?: throw IllegalStateException("Could not open file for writing")

            BufferedInputStream(connection.inputStream, 32 * 1024).use { inp ->
                outStream.use { out ->
                    val buffer = ByteArray(32 * 1024)
                    var totalRead = 0L
                    var lastSampleTime = System.currentTimeMillis()
                    var lastSampleBytes = 0L

                    while (true) {
                        if (task.cancelFlag.get() || shutdownRequested) {
                            throw InterruptedException("Cancelled")
                        }
                        val read = inp.read(buffer)
                        if (read == -1) break
                        out.write(buffer, 0, read)
                        totalRead += read
                        task.downloadedBytes = totalRead

                        val now = System.currentTimeMillis()
                        val elapsed = now - lastSampleTime
                        if (elapsed >= 350L) {
                            task.speedBps = (((totalRead - lastSampleBytes) * 1000L) / elapsed).coerceAtLeast(0L)
                            lastSampleTime = now
                            lastSampleBytes = totalRead
                        }
                    }
                    out.flush()
                }
            }

            if (task.cancelFlag.get()) {
                if (createdNew) runCatching { createdNode?.deleteRecursively() }
                task.status = "cancelled"
                task.speedBps = 0L
                task.completedAtMillis = System.currentTimeMillis()
                return
            }

            task.status = "done"
            if (task.totalBytes <= 0L) task.totalBytes = task.downloadedBytes
            task.speedBps = 0L
            task.statusDetail = null
            task.completedAtMillis = System.currentTimeMillis()
            onFileCompleted?.invoke()
        } catch (t: Throwable) {
            if (createdNew) {
                runCatching { createdNode?.deleteRecursively() }
            }
            if (task.cancelFlag.get() || t is InterruptedException) {
                task.status = "cancelled"
                task.errorMessage = null
            } else {
                task.status = "error"
                task.errorMessage = t.message?.take(180) ?: "Download failed"
            }
            task.speedBps = 0L
            task.statusDetail = null
            task.completedAtMillis = System.currentTimeMillis()
        } finally {
            activeConnections.remove(task.id)
            runCatching { connection?.disconnect() }
        }
    }

    private fun runHlsDownload(
        task: UrlDownloadTask,
        dirSegments: List<String>,
        referer: String?,
        userAgent: String,
    ) {
        if (task.cancelFlag.get() || shutdownRequested) {
            task.status = "cancelled"
            task.completedAtMillis = System.currentTimeMillis()
            return
        }
        task.status = "downloading"
        val workDir = (tempDir ?: File(System.getProperty("java.io.tmpdir") ?: ".", "dav_hls"))
            .apply { mkdirs() }
        val tmpRaw = File(workDir, "hls_${task.id}.raw")
        val tmpMp4 = File(workDir, "hls_${task.id}.mp4")
        var tsMuxer: IncrementalTsToMp4Muxer? = null

        try {
            val effectiveReferer = referer ?: task.url
            var playlistUrl = task.url
            var playlistText = fetchText(playlistUrl, effectiveReferer, userAgent, task.id)

            // If user provided a master playlist directly, pick the highest resolution variant
            if (HlsParser.isMasterPlaylist(playlistText)) {
                val variants = HlsParser.parseM3u8Master(playlistText, playlistUrl)
                val best = variants.firstOrNull()
                    ?: throw IllegalStateException("HLS master playlist has no stream variants")
                playlistUrl = best.url
                task.statusDetail = "Loading ${HlsParser.formatResolutionLabel(best.width, best.height, best.bandwidthBps)}…"
                playlistText = fetchText(playlistUrl, effectiveReferer, userAgent, task.id)
            }

            val media = HlsParser.parseM3u8Media(playlistText, playlistUrl)
            if (media.unsupportedEncryption != null) {
                throw IllegalStateException("Encrypted DRM stream (${media.unsupportedEncryption}) is not supported")
            }
            if (media.segments.isEmpty()) {
                throw IllegalStateException("No video segments found in HLS playlist")
            }

            val isFmp4 = media.initMapUrl != null
            if (!isFmp4) {
                tsMuxer = IncrementalTsToMp4Muxer(tmpMp4)
            }

            task.segmentsTotal = media.segments.size
            task.segmentsDone = 0
            task.statusDetail = if (isFmp4) "0/${media.segments.size} segments" else "Muxing 0/${media.segments.size}"

            val keyCache = HashMap<String, ByteArray>()
            var lastMapWritten: String? = null
            var totalBytes = 0L
            var lastSampleTime = System.currentTimeMillis()
            var lastSampleBytes = 0L

            FileOutputStream(tmpRaw).use { rawOut ->
                // Write initial fMP4 header segment if present
                val initUrl = media.initMapUrl
                if (initUrl != null) {
                    val initBytes = fetchSegmentWithRetry(
                        url = initUrl,
                        referer = effectiveReferer,
                        userAgent = userAgent,
                        task = task,
                        byteRange = media.initMapByteRange,
                    )
                    rawOut.write(initBytes)
                    totalBytes += initBytes.size
                    task.downloadedBytes = totalBytes
                    lastMapWritten = initUrl
                }

                for ((index, seg) in media.segments.withIndex()) {
                    if (task.cancelFlag.get() || shutdownRequested) {
                        throw InterruptedException("Cancelled")
                    }
                    // Handle mid-stream EXT-X-MAP changes
                    if (seg.mapUri != null && seg.mapUri != lastMapWritten) {
                        val mapRange = if (seg.mapByteRangeLength != null && seg.mapByteRangeOffset != null) {
                            seg.mapByteRangeLength to seg.mapByteRangeOffset
                        } else null
                        val mapBytes = fetchSegmentWithRetry(seg.mapUri, effectiveReferer, userAgent, task, mapRange)
                        rawOut.write(mapBytes)
                        totalBytes += mapBytes.size
                        lastMapWritten = seg.mapUri
                    }

                    val segRange = if (seg.byteRangeLength != null && seg.byteRangeOffset != null) {
                        seg.byteRangeLength to seg.byteRangeOffset
                    } else null
                    var bytes = fetchSegmentWithRetry(seg.url, effectiveReferer, userAgent, task, segRange)

                    if (seg.keyUri != null) {
                        val key = keyCache.getOrPut(seg.keyUri) {
                            fetchSegmentWithRetry(seg.keyUri, effectiveReferer, userAgent, task, null)
                        }
                        bytes = HlsParser.decryptAes128Segment(bytes, key, seg.keyIvHex, seg.sequence)
                    }

                    // Incrementally append/mux MPEG-TS segments while downloading (VDH-style)
                    if (tsMuxer != null && !tsMuxer.isFailed) {
                        tsMuxer.append(bytes)
                    }
                    rawOut.write(bytes)
                    totalBytes += bytes.size
                    task.downloadedBytes = totalBytes
                    task.segmentsDone = index + 1
                    task.statusDetail = if (tsMuxer != null && !tsMuxer.isFailed) {
                        "Muxing ${index + 1}/${media.segments.size}"
                    } else {
                        "Seg ${index + 1}/${media.segments.size}"
                    }

                    val now = System.currentTimeMillis()
                    val elapsed = now - lastSampleTime
                    if (elapsed >= 350L) {
                        task.speedBps = (((totalBytes - lastSampleBytes) * 1000L) / elapsed).coerceAtLeast(0L)
                        lastSampleTime = now
                        lastSampleBytes = totalBytes
                    }
                }
                rawOut.flush()
            }

            if (task.cancelFlag.get()) {
                throw InterruptedException("Cancelled")
            }

            var finalFile = tmpRaw
            var finalName = task.fileName
            var muxedToMp4 = isFmp4
            if (!isFmp4 && tsMuxer != null) {
                task.statusDetail = "Finalizing MP4…"
                val finishedOk = tsMuxer.finish()
                if (finishedOk && tsMuxer.hasVideoTrack && tmpMp4.exists() && tmpMp4.length() > 0L) {
                    finalFile = tmpMp4
                    muxedToMp4 = true
                    if (!finalName.lowercase(Locale.US).endsWith(".mp4")) {
                        finalName = finalName.substringBeforeLast('.', finalName) + ".mp4"
                    }
                } else {
                    // Safe fallback: keep merged playable TS stream rather than writing audio-only MP4
                    tsMuxer.abort()
                    if (finalName.lowercase(Locale.US).endsWith(".mp4")) {
                        finalName = finalName.substringBeforeLast('.', finalName) + ".ts"
                    }
                }
                tsMuxer = null
            }

            val parent = storage.resolve(dirSegments)
                ?: throw IllegalStateException("Target folder unavailable")
            val existing = storage.resolve(dirSegments + finalName)
            if (existing != null && existing.info.isDirectory) {
                throw IllegalStateException("A folder named '$finalName' already exists")
            }
            val mime = guessMimeType(finalName, false)
            val targetNode = existing ?: parent.createFile(finalName, mime)
                ?: throw IllegalStateException("Could not create file '$finalName'")
            val outStream = targetNode.openOutputStream()
                ?: throw IllegalStateException("Could not open file for writing")

            task.statusDetail = "Saving file…"
            FileInputStream(finalFile).use { inp ->
                outStream.use { out ->
                    inp.copyTo(out, 64 * 1024)
                    out.flush()
                }
            }

            task.downloadedBytes = finalFile.length()
            task.totalBytes = finalFile.length()
            task.status = "done"
            task.speedBps = 0L
            task.statusDetail = if (muxedToMp4) "Saved MP4" else "Saved TS"
            task.completedAtMillis = System.currentTimeMillis()
            onFileCompleted?.invoke()
        } catch (t: Throwable) {
            runCatching { tsMuxer?.abort() }
            tsMuxer = null
            if (task.cancelFlag.get() || t is InterruptedException) {
                task.status = "cancelled"
                task.errorMessage = null
            } else {
                task.status = "error"
                task.errorMessage = t.message?.take(180) ?: "HLS download failed"
            }
            task.speedBps = 0L
            task.statusDetail = null
            task.completedAtMillis = System.currentTimeMillis()
        } finally {
            runCatching { tsMuxer?.abort() }
            activeConnections.remove(task.id)
            runCatching { tmpRaw.delete() }
            runCatching { tmpMp4.delete() }
        }
    }

    private fun buildHlsOptions(
        playlistUrl: String,
        playlistText: String,
        referer: String?,
        userAgent: String?,
        idPrefix: String,
        segmentCountOut: MutableMap<String, Int>? = null,
    ): List<ProbeStreamOption> {
        if (HlsParser.isMasterPlaylist(playlistText)) {
            val variants = HlsParser.parseM3u8Master(playlistText, playlistUrl)
            if (variants.isNotEmpty()) {
                return variants.mapIndexed { i, v ->
                    ProbeStreamOption(
                        id = "${idPrefix}_v$i",
                        label = HlsParser.formatResolutionLabel(v.width, v.height, v.bandwidthBps),
                        url = v.url,
                        type = "hls",
                        width = v.width,
                        height = v.height,
                        bandwidthBps = v.bandwidthBps,
                        referer = referer,
                        userAgent = userAgent,
                    )
                }
            }
        }
        val media = HlsParser.parseM3u8Media(playlistText, playlistUrl)
        segmentCountOut?.put(playlistUrl, media.segments.size)
        val label = buildString {
            append("HLS Stream")
            if (media.segments.isNotEmpty()) append(" · ${media.segments.size} segments")
            if (media.totalDurationSec > 1.0) append(" · ${formatDurationSec(media.totalDurationSec)}")
            if (media.hasAes128) append(" · AES-128")
        }
        return listOf(
            ProbeStreamOption(
                id = "${idPrefix}_single",
                label = label,
                url = playlistUrl,
                type = "hls",
                durationSec = media.totalDurationSec.takeIf { it > 0.0 },
                referer = referer,
                userAgent = userAgent,
                encrypted = media.hasAes128,
            ),
        )
    }

    private fun probeRemoteContentLength(url: String, referer: String?, userAgent: String): Long? {
        runCatching {
            val conn = openFollowingRedirects(url, 3, referer, userAgent, method = "HEAD")
            try {
                if (conn.responseCode in 200..299 && conn.contentLengthLong > 0L) {
                    return conn.contentLengthLong
                }
            } finally {
                conn.disconnect()
            }
        }
        return runCatching {
            val conn = openFollowingRedirects(url, 3, referer, userAgent, rangeHeader = "bytes=0-0")
            try {
                val code = conn.responseCode
                if (code == 206) {
                    val cr = conn.getHeaderField("Content-Range").orEmpty()
                    cr.substringAfter('/', "").trim().toLongOrNull()?.takeIf { it > 0L }
                } else if (code in 200..299 && conn.contentLengthLong > 0L) {
                    conn.contentLengthLong
                } else {
                    null
                }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    private fun fetchText(url: String, referer: String?, userAgent: String, taskId: String): String {
        val conn = openFollowingRedirects(url, 5, referer, userAgent)
        activeConnections[taskId] = conn
        try {
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("Playlist HTTP ${conn.responseCode}")
            }
            return readLimitedText(conn, 2 * 1024 * 1024)
        } finally {
            activeConnections.remove(taskId)
            runCatching { conn.disconnect() }
        }
    }

    private fun fetchSegmentWithRetry(
        url: String,
        referer: String?,
        userAgent: String,
        task: UrlDownloadTask,
        byteRange: Pair<Long, Long>?,
    ): ByteArray {
        var lastError: Throwable? = null
        repeat(3) { attempt ->
            if (task.cancelFlag.get() || shutdownRequested) throw InterruptedException("Cancelled")
            var conn: HttpURLConnection? = null
            try {
                val rangeHeader = byteRange?.let { (len, off) -> "bytes=$off-${off + len - 1}" }
                conn = openFollowingRedirects(url, 4, referer, userAgent, rangeHeader)
                activeConnections[task.id] = conn
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("Segment HTTP $code")
                }
                return conn.inputStream.use { it.readBytes() }
            } catch (t: Throwable) {
                if (t is InterruptedException || task.cancelFlag.get()) throw t
                lastError = t
                if (attempt < 2) runCatching { Thread.sleep(350L * (attempt + 1)) }
            } finally {
                activeConnections.remove(task.id)
                runCatching { conn?.disconnect() }
            }
        }
        throw lastError ?: IllegalStateException("Failed to fetch segment")
    }

    private fun readLimitedText(conn: HttpURLConnection, maxBytes: Int): String {
        val baos = ByteArrayOutputStream()
        BufferedInputStream(conn.inputStream, 16 * 1024).use { inp ->
            val buf = ByteArray(16 * 1024)
            while (baos.size() < maxBytes) {
                val read = inp.read(buf, 0, minOf(buf.size, maxBytes - baos.size()))
                if (read == -1) break
                baos.write(buf, 0, read)
            }
        }
        return baos.toString(Charsets.UTF_8.name())
    }

    private fun openFollowingRedirects(
        startUrl: String,
        maxRedirects: Int,
        referer: String?,
        userAgent: String,
        rangeHeader: String? = null,
        method: String = "GET",
    ): HttpURLConnection {
        var currentUrl = startUrl
        repeat(maxRedirects + 1) {
            val uri = URI(currentUrl)
            val scheme = uri.scheme?.lowercase(Locale.US)
            if (scheme != "http" && scheme != "https") {
                throw IllegalArgumentException("Unsupported redirect scheme: $scheme")
            }
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 30_000
                requestMethod = method
                setRequestProperty("User-Agent", userAgent)
                if (!referer.isNullOrBlank()) {
                    setRequestProperty("Referer", referer)
                    runCatching {
                        val refUri = URI(referer)
                        if (!refUri.scheme.isNullOrBlank() && !refUri.host.isNullOrBlank()) {
                            setRequestProperty("Origin", "${refUri.scheme}://${refUri.authority}")
                        }
                    }
                }
                if (!rangeHeader.isNullOrBlank()) {
                    setRequestProperty("Range", rangeHeader)
                }
            }
            conn.connect()
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                    ?: throw IllegalStateException("Redirect missing Location header")
                conn.disconnect()
                currentUrl = URI(currentUrl).resolve(loc).toString()
            } else {
                return conn
            }
        }
        throw IllegalStateException("Too many redirects")
    }

    private fun isHlsResponse(url: String, contentType: String): Boolean =
        HlsParser.looksLikeHlsUrl(url) ||
            contentType.contains("mpegurl") ||
            contentType.contains("vnd.apple.mpegurl")

    private fun validateHttpUrl(rawUrl: String): URI? {
        val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.US)
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank()) return null
        return uri
    }

    private fun deriveTitleFromUrlPath(rawUrl: String): String {
        val path = runCatching { URI(rawUrl).path.orEmpty() }.getOrDefault("")
        val last = path.trimEnd('/').substringAfterLast('/').trim()
        val decoded = WebDavXml.percentDecode(last)
        val stem = decoded.substringBeforeLast('.', decoded)
        return stem.replace('_', ' ').replace('-', ' ').trim().ifEmpty { "video_${System.currentTimeMillis()}" }
    }

    private fun formatBytesShort(bytes: Long): String {
        val units = arrayOf("B", "KB", "MB", "GB")
        var v = bytes.toDouble()
        var idx = 0
        while (v >= 1024.0 && idx < units.lastIndex) {
            v /= 1024.0
            idx++
        }
        return if (idx == 0) "$bytes B" else String.format(Locale.US, "%.1f %s", v, units[idx])
    }

    private fun formatDurationSec(sec: Double): String {
        val total = sec.toLong().coerceAtLeast(0L)
        val h = total / 3600L
        val m = (total % 3600L) / 60L
        val s = total % 60L
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    companion object {
        internal fun deriveSafeFileName(
            requestedName: String?,
            rawUrl: String,
            forceMp4Ext: Boolean = false,
        ): String? {
            val candidate = requestedName?.trim().takeIf { !it.isNullOrEmpty() }
                ?: runCatching {
                    val path = URI(rawUrl).path.orEmpty()
                    val last = path.substringAfterLast('/').trim()
                    if (last.isNotEmpty()) last else "download_${System.currentTimeMillis()}"
                }.getOrDefault("download_${System.currentTimeMillis()}")

            var cleaned = HlsParser.decodeHtmlEntities(candidate)
                .replace(Regex("&[a-zA-Z0-9#]{1,16};"), "")
                .replace(";", "")
                .replace('/', '_')
                .replace('\\', '_')
                .replace(Regex("[\\r\\n\\t:*?\"<>|]"), "_")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return null
            if (forceMp4Ext) {
                val lower = cleaned.lowercase(Locale.US)
                if (lower.endsWith(".m3u8")) {
                    cleaned = cleaned.dropLast(5) + ".mp4"
                } else if (!lower.endsWith(".mp4") && !lower.endsWith(".ts") && !lower.endsWith(".mkv")) {
                    cleaned += ".mp4"
                }
            }
            return cleaned.take(180)
        }
    }
}
