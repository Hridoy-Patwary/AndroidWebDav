package com.example.webdav

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class MediaMeta(
    val width: Int? = null,
    val height: Int? = null,
    val durationMs: Long? = null,
    val hasThumb: Boolean = false,
)

interface MediaInspector {
    fun getCachedMetadata(node: DavNodeHandle): MediaMeta? = null
    fun hasCachedThumbnail(node: DavNodeHandle, maxSize: Int = 400): Boolean = false
    fun getMetadata(node: DavNodeHandle): MediaMeta
    fun getThumbnailJpeg(node: DavNodeHandle, maxSize: Int = 400): ByteArray?
    fun flush() {}
}

class AndroidMediaInspector(private val context: Context) : MediaInspector {
    private val metaCache = ConcurrentHashMap<String, MediaMeta>()
    private val metaFile: File by lazy { File(context.filesDir, "dav_media_meta.json") }
    private val metaSaveLock = Any()
    private val metaDirty = AtomicBoolean(false)
    @Volatile private var lastMetaSaveMs = 0L

    // Store thumbnails in durable filesDir (not cacheDir) so Android and restarts don't wipe them.
    private val thumbDir: File by lazy {
        File(context.filesDir, "dav_thumbs").apply { mkdirs() }
    }
    private val legacyThumbDir: File by lazy {
        File(context.cacheDir, "dav_thumbs")
    }

    init {
        loadMetaCacheFromDisk()
    }

    override fun getCachedMetadata(node: DavNodeHandle): MediaMeta? {
        val info = node.info
        if (info.isDirectory) return null
        return metaCache[buildCacheKey(node, info)]
    }

    override fun hasCachedThumbnail(node: DavNodeHandle, maxSize: Int): Boolean {
        val info = node.info
        if (info.isDirectory) return false
        val mime = info.mimeType.lowercase(Locale.US)
        if (!mime.startsWith("image/") && !mime.startsWith("video/")) return false
        val keyHash = sha256Short("v5w400|${buildCacheKey(node, info)}|$maxSize")
        val file = File(thumbDir, "$keyHash.jpg")
        return file.exists() && file.length() > 0L
    }

    override fun flush() {
        if (metaDirty.get()) {
            saveMetaCacheToDisk(force = true)
        }
    }

    override fun getMetadata(node: DavNodeHandle): MediaMeta {
        val info = node.info
        if (info.isDirectory) return MediaMeta()
        val mime = info.mimeType.lowercase(Locale.US)
        val isImage = mime.startsWith("image/")
        val isVideo = mime.startsWith("video/")
        val isAudio = mime.startsWith("audio/")
        if (!isImage && !isVideo && !isAudio) return MediaMeta()

        val cacheKey = buildCacheKey(node, info)
        metaCache[cacheKey]?.let { return it }

        val result = when {
            isImage -> extractImageMeta(node)
            isVideo -> extractVideoMeta(node)
            isAudio -> extractAudioMeta(node)
            else -> MediaMeta()
        }

        if (metaCache.size > 10_000) {
            val keysToDrop = metaCache.keys().toList().take(2000)
            keysToDrop.forEach { metaCache.remove(it) }
        }
        metaCache[cacheKey] = result
        metaDirty.set(true)
        saveMetaCacheToDisk(force = false)
        return result
    }

    override fun getThumbnailJpeg(node: DavNodeHandle, maxSize: Int): ByteArray? {
        val info = node.info
        if (info.isDirectory) return null
        val mime = info.mimeType.lowercase(Locale.US)
        val isImage = mime.startsWith("image/")
        val isVideo = mime.startsWith("video/")
        if (!isImage && !isVideo) return null

        val keyHash = sha256Short("v5w400|${buildCacheKey(node, info)}|$maxSize")
        val cacheFile = File(thumbDir, "$keyHash.jpg")
        if (cacheFile.exists() && cacheFile.length() > 0L) {
            return runCatching { cacheFile.readBytes() }.getOrNull()
        }

        val bitmap = when {
            isImage -> decodeImageThumbnail(node, maxSize)
            isVideo -> decodeVideoThumbnail(node, maxSize)
            else -> null
        } ?: run {
            Log.w(TAG, "No thumbnail decoded for ${info.name} (${info.mimeType}, size=${info.size})")
            return null
        }

        val compactBitmap = toCompactRgb565Bitmap(ensureSoftwareBitmap(bitmap))
        val bytes = try {
            val out = ByteArrayOutputStream(8 * 1024)
            compactBitmap.compress(Bitmap.CompressFormat.JPEG, THUMB_JPEG_QUALITY, out)
            out.toByteArray()
        } catch (t: Throwable) {
            Log.w(TAG, "JPEG compression failed for ${info.name}: ${t.message}")
            return null
        } finally {
            compactBitmap.recycle()
        }

        if (bytes.isEmpty()) return null

        runCatching {
            val files = thumbDir.listFiles()
            if (files != null && files.size > 2500) {
                files.sortedBy { it.lastModified() }.take(400).forEach { it.delete() }
            }
            val tmp = File(thumbDir, "$keyHash.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(cacheFile)) {
                tmp.copyTo(cacheFile, overwrite = true)
                tmp.delete()
            }
        }
        return bytes
    }

    private fun loadMetaCacheFromDisk() {
        if (!metaFile.exists() || metaFile.length() == 0L) return
        runCatching {
            val root = JSONObject(metaFile.readText(Charsets.UTF_8))
            val keys = root.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val obj = root.optJSONObject(k) ?: continue
                val w = if (obj.has("w")) obj.optInt("w", 0).takeIf { it > 0 } else null
                val h = if (obj.has("h")) obj.optInt("h", 0).takeIf { it > 0 } else null
                val dur = if (obj.has("d")) obj.optLong("d", 0L).takeIf { it > 0L } else null
                val ht = obj.optBoolean("t", false)
                metaCache[k] = MediaMeta(width = w, height = h, durationMs = dur, hasThumb = ht)
            }
        }
    }

    private fun saveMetaCacheToDisk(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && (now - lastMetaSaveMs) < 1_500L) return
        synchronized(metaSaveLock) {
            if (!metaDirty.get()) return
            val nowLocked = System.currentTimeMillis()
            if (!force && (nowLocked - lastMetaSaveMs) < 1_500L) return
            runCatching {
                metaFile.parentFile?.mkdirs()
                val root = JSONObject()
                for ((k, m) in metaCache) {
                    val obj = JSONObject().put("t", m.hasThumb)
                    if (m.width != null) obj.put("w", m.width)
                    if (m.height != null) obj.put("h", m.height)
                    if (m.durationMs != null) obj.put("d", m.durationMs)
                    root.put(k, obj)
                }
                val tmp = File(metaFile.parentFile, "${metaFile.name}.tmp")
                tmp.writeText(root.toString(), Charsets.UTF_8)
                if (!tmp.renameTo(metaFile)) {
                    tmp.copyTo(metaFile, overwrite = true)
                    tmp.delete()
                }
                metaDirty.set(false)
                lastMetaSaveMs = System.currentTimeMillis()
            }
        }
    }

    private fun extractImageMeta(node: DavNodeHandle): MediaMeta {
        return runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val file = node.backingFile
            if (file != null && file.exists()) {
                BitmapFactory.decodeFile(file.absolutePath, opts)
            } else {
                node.openInputStream()?.use { inp ->
                    BitmapFactory.decodeStream(inp, null, opts)
                }
            }
            val w = opts.outWidth.takeIf { it > 0 }
            val h = opts.outHeight.takeIf { it > 0 }
            MediaMeta(width = w, height = h, hasThumb = w != null && h != null)
        }.getOrDefault(MediaMeta(hasThumb = true))
    }

    private fun extractVideoMeta(node: DavNodeHandle): MediaMeta {
        var width: Int? = null
        var height: Int? = null
        var durationMs: Long? = null

        withRetriever(node) { retriever ->
            var w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            var h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (w != null && h != null && (rotation == 90 || rotation == 270)) {
                val tmp = w
                w = h
                h = tmp
            }
            width = w?.takeIf { it > 0 }
            height = h?.takeIf { it > 0 }
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.takeIf { it > 0L }
        }

        // Fallback to MediaExtractor when retriever misses metadata on some 4K/1440p containers.
        if (width == null || height == null || durationMs == null) {
            extractVideoMetaWithExtractor(node)?.let { fallback ->
                if (width == null) width = fallback.width
                if (height == null) height = fallback.height
                if (durationMs == null) durationMs = fallback.durationMs
            }
        }

        // Always keep hasThumb = true for video nodes so /__api/thumb can run all fallbacks on demand.
        return MediaMeta(
            width = width,
            height = height,
            durationMs = durationMs,
            hasThumb = true,
        )
    }

    private fun extractVideoMetaWithExtractor(node: DavNodeHandle): MediaMeta? {
        val extractor = MediaExtractor()
        var pfd: ParcelFileDescriptor? = null
        var fis: FileInputStream? = null
        return try {
            val file = node.backingFile
            val uri = node.contentUri
            when {
                file != null && file.exists() -> {
                    fis = FileInputStream(file)
                    extractor.setDataSource(fis.fd)
                }
                uri != null -> {
                    pfd = context.contentResolver.openFileDescriptor(uri, "r")
                        ?: return null
                    extractor.setDataSource(pfd.fileDescriptor)
                }
                else -> return null
            }
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("video/")) continue
                var w = if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else 0
                var h = if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else 0
                val rot = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
                if (w > 0 && h > 0 && (rot == 90 || rot == 270)) {
                    val tmp = w
                    w = h
                    h = tmp
                }
                val durUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
                return MediaMeta(
                    width = w.takeIf { it > 0 },
                    height = h.takeIf { it > 0 },
                    durationMs = (durUs / 1_000L).takeIf { it > 0L },
                    hasThumb = true,
                )
            }
            null
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { extractor.release() }
            runCatching { pfd?.close() }
            runCatching { fis?.close() }
        }
    }

    private fun extractAudioMeta(node: DavNodeHandle): MediaMeta {
        var durationMs: Long? = null
        withRetriever(node) { retriever ->
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.takeIf { it > 0L }
        }
        return MediaMeta(durationMs = durationMs, hasThumb = false)
    }

    private fun decodeImageThumbnail(node: DavNodeHandle, maxSize: Int): Bitmap? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val file = node.backingFile
            if (file != null && file.exists()) {
                BitmapFactory.decodeFile(file.absolutePath, bounds)
            } else {
                node.openInputStream()?.use { BitmapFactory.decodeStream(it, null, bounds) }
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null

            val sampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxSize)
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val raw = if (file != null && file.exists()) {
                BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
            } else {
                node.openInputStream()?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
            } ?: return@runCatching null

            scaleDownIfNeeded(ensureSoftwareBitmap(raw), maxSize)
        }.getOrNull()
    }

    private fun decodeVideoThumbnail(node: DavNodeHandle, maxSize: Int): Bitmap? {
        val trackProbe = probeVideoCodecInfo(node)
        val isHighResAv1 = trackProbe != null &&
            trackProbe.mime.equals("video/av01", ignoreCase = true) &&
            (trackProbe.width > 1920 || trackProbe.height > 1080)

        // AV1 1440p/4K often fails on hardware MediaMetadataRetriever decoders; try software decoder first.
        if (isHighResAv1) {
            SoftwareVideoThumbnailDecoder.decode(
                context = context,
                node = node,
                targetWidth = maxSize,
                brightnessScore = { bmp ->
                    val s = analyzeFrameBrightness(bmp)
                    s.avgLuminance + s.maxLuminance * 0.25 + s.stdDev * 1.5
                },
                isMostlyBlack = { bmp -> isFrameMostlyBlack(analyzeFrameBrightness(bmp)) },
            )?.let { return scaleDownToWidth(ensureSoftwareBitmap(it), maxSize) }
        }

        var bestBitmap: Bitmap? = null
        var bestScore = -1.0

        withRetriever(node) { retriever ->
            var srcW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            var srcH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (srcW > 0 && srcH > 0 && (rot == 90 || rot == 270)) {
                val tmp = srcW
                srcW = srcH
                srcH = tmp
            }
            val (targetW, targetH) = computeWidthFitSize(srcW, srcH, maxSize)

            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.coerceAtLeast(0L) ?: 0L
            val candidatesUs = buildThumbnailCandidateTimesUs(durationMs)

            for (timeUs in candidatesUs) {
                val frame = grabSafeVideoFrame(
                    retriever = retriever,
                    timeUs = timeUs,
                    targetW = targetW,
                    targetH = targetH,
                    maxSize = maxSize,
                    option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                ) ?: continue

                val stats = runCatching { analyzeFrameBrightness(frame) }.getOrNull()
                if (stats == null || !isFrameMostlyBlack(stats)) {
                    bestBitmap?.recycle()
                    bestBitmap = frame
                    bestScore = Double.MAX_VALUE
                    return@withRetriever
                }
                val score = stats.avgLuminance + stats.maxLuminance * 0.25 + stats.stdDev * 1.5
                if (score > bestScore) {
                    bestBitmap?.recycle()
                    bestBitmap = frame
                    bestScore = score
                } else {
                    frame.recycle()
                }
            }

            // If sync frames were all missing or dark/black, try OPTION_PREVIOUS_SYNC & OPTION_CLOSEST.
            val fallbackTimes = buildList {
                if (durationMs > 2_000L) {
                    add((durationMs * 250L).coerceIn(500_000L, durationMs * 950L))
                    add((durationMs * 500L).coerceIn(500_000L, durationMs * 950L))
                } else {
                    add(0L)
                }
            }
            for (timeUs in fallbackTimes) {
                val exact = grabSafeVideoFrame(
                    retriever = retriever,
                    timeUs = timeUs,
                    targetW = targetW,
                    targetH = targetH,
                    maxSize = maxSize,
                    option = MediaMetadataRetriever.OPTION_CLOSEST,
                ) ?: grabSafeVideoFrame(
                    retriever = retriever,
                    timeUs = timeUs,
                    targetW = targetW,
                    targetH = targetH,
                    maxSize = maxSize,
                    option = MediaMetadataRetriever.OPTION_PREVIOUS_SYNC,
                ) ?: continue

                val stats = runCatching { analyzeFrameBrightness(exact) }.getOrNull()
                val score = stats?.let { it.avgLuminance + it.maxLuminance * 0.25 + it.stdDev * 1.5 } ?: Double.MAX_VALUE
                if (stats == null || !isFrameMostlyBlack(stats) || score > bestScore) {
                    bestBitmap?.recycle()
                    bestBitmap = exact
                    bestScore = score
                    if (stats == null || !isFrameMostlyBlack(stats)) return@withRetriever
                } else {
                    exact.recycle()
                }
            }

            // Last retriever attempt: codec's default representative frame.
            if (bestBitmap == null) {
                bestBitmap = grabSafeVideoFrame(
                    retriever = retriever,
                    timeUs = -1L,
                    targetW = targetW,
                    targetH = targetH,
                    maxSize = maxSize,
                    option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                )
            }
        }

        bestBitmap?.let { return scaleDownToWidth(it, maxSize) }

        // Software MediaCodec fallback (handles AV1 1440p/4K, HEVC/VP9 hardware caps, 10-bit profiles)
        if (!isHighResAv1) {
            SoftwareVideoThumbnailDecoder.decode(
                context = context,
                node = node,
                targetWidth = maxSize,
                brightnessScore = { bmp ->
                    val s = analyzeFrameBrightness(bmp)
                    s.avgLuminance + s.maxLuminance * 0.25 + s.stdDev * 1.5
                },
                isMostlyBlack = { bmp -> isFrameMostlyBlack(analyzeFrameBrightness(bmp)) },
            )?.let { return scaleDownToWidth(ensureSoftwareBitmap(it), maxSize) }
        }

        // Final fallback: system ThumbnailUtils / ContentResolver.
        return decodeVideoThumbnailWithSystemFallback(node, maxSize)
    }

    private data class VideoTrackProbe(val mime: String, val width: Int, val height: Int)

    private fun probeVideoCodecInfo(node: DavNodeHandle): VideoTrackProbe? {
        val extractor = MediaExtractor()
        var pfd: ParcelFileDescriptor? = null
        var fis: FileInputStream? = null
        return try {
            val file = node.backingFile
            val uri = node.contentUri
            when {
                file != null && file.exists() -> {
                    fis = FileInputStream(file)
                    extractor.setDataSource(fis.fd)
                }
                uri != null -> {
                    pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return null
                    extractor.setDataSource(pfd.fileDescriptor)
                }
                else -> return null
            }
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("video/")) continue
                val w = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else 0
                val h = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else 0
                return VideoTrackProbe(mime = mime, width = w, height = h)
            }
            null
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { extractor.release() }
            runCatching { pfd?.close() }
            runCatching { fis?.close() }
        }
    }

    private fun decodeVideoThumbnailWithSystemFallback(node: DavNodeHandle, maxSize: Int): Bitmap? {
        val file = node.backingFile
        if (file != null && file.exists()) {
            val bmp = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ThumbnailUtils.createVideoThumbnail(file, Size(maxSize, maxSize), null)
                } else {
                    @Suppress("DEPRECATION")
                    ThumbnailUtils.createVideoThumbnail(file.absolutePath, MediaStore.Images.Thumbnails.MINI_KIND)
                }
            }.getOrNull()
            if (bmp != null) {
                return scaleDownIfNeeded(ensureSoftwareBitmap(bmp), maxSize)
            }
        }

        val uri = node.contentUri
        if (uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val bmp = runCatching {
                context.contentResolver.loadThumbnail(uri, Size(maxSize, maxSize), null)
            }.getOrNull()
            if (bmp != null) {
                return scaleDownIfNeeded(ensureSoftwareBitmap(bmp), maxSize)
            }
        }

        return null
    }

    private fun grabSafeVideoFrame(
        retriever: MediaMetadataRetriever,
        timeUs: Long,
        targetW: Int,
        targetH: Int,
        maxSize: Int,
        option: Int,
    ): Bitmap? {
        // 1. On API 30+, request explicit ARGB_8888 scaled frame (helps 10-bit/HDR 4K decoders).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bmp = runCatching {
                val params = MediaMetadataRetriever.BitmapParams().apply {
                    preferredConfig = Bitmap.Config.ARGB_8888
                }
                retriever.getScaledFrameAtTime(timeUs, option, targetW, targetH, params)
            }.getOrNull()
            if (bmp != null) {
                return scaleDownIfNeeded(ensureSoftwareBitmap(bmp), maxSize)
            }
        }

        // 2. On API 27+, try aspect-ratio-matched scaled decode.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            val bmp = runCatching {
                retriever.getScaledFrameAtTime(timeUs, option, targetW, targetH)
            }.getOrNull()
            if (bmp != null) {
                return scaleDownIfNeeded(ensureSoftwareBitmap(bmp), maxSize)
            }
        }

        // 3. Fallback to unscaled getFrameAtTime — crucial for 4K/1440p codecs where getScaledFrameAtTime returns null.
        val unscaled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val params = MediaMetadataRetriever.BitmapParams().apply {
                    preferredConfig = Bitmap.Config.ARGB_8888
                }
                retriever.getFrameAtTime(timeUs, option, params)
            }.getOrNull()
        } else {
            null
        } ?: runCatching {
            retriever.getFrameAtTime(timeUs, option)
        }.getOrNull() ?: return null

        return scaleDownIfNeeded(ensureSoftwareBitmap(unscaled), maxSize)
    }

    /**
     * Copies HARDWARE-backed bitmaps to software ARGB_8888 so getPixel() and JPEG compress() never throw.
     */
    private fun ensureSoftwareBitmap(bitmap: Bitmap): Bitmap {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bitmap.config == Bitmap.Config.HARDWARE) {
            val copy = bitmap.copy(Bitmap.Config.ARGB_8888, false)
            if (copy != null) {
                bitmap.recycle()
                return copy
            }
        }
        return bitmap
    }

    private fun withRetriever(node: DavNodeHandle, block: (MediaMetadataRetriever) -> Unit) {
        val file = node.backingFile
        val uri = node.contentUri

        // Primary attempt
        val primaryOk = runRetrieverAttempt(
            setup = { retriever ->
                when {
                    file != null && file.exists() -> retriever.setDataSource(file.absolutePath)
                    uri != null -> retriever.setDataSource(context, uri)
                    else -> throw IllegalStateException("No readable data source")
                }
            },
            block = block,
        )
        if (primaryOk) return

        // Secondary attempt via FileDescriptor (more reliable for large 4K files / SAF URIs)
        runRetrieverAttempt(
            setup = { retriever ->
                when {
                    file != null && file.exists() -> {
                        FileInputStream(file).use { fis ->
                            retriever.setDataSource(fis.fd)
                        }
                    }
                    uri != null -> {
                        context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                            retriever.setDataSource(pfd.fileDescriptor)
                        } ?: throw IllegalStateException("Cannot open ParcelFileDescriptor")
                    }
                    else -> throw IllegalStateException("No readable data source")
                }
            },
            block = block,
        )
    }

    private fun runRetrieverAttempt(
        setup: (MediaMetadataRetriever) -> Unit,
        block: (MediaMetadataRetriever) -> Unit,
    ): Boolean {
        val retriever = MediaMetadataRetriever()
        return try {
            setup(retriever)
            block(retriever)
            true
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { retriever.release() }
        }
    }

    private data class FrameStats(
        val avgLuminance: Double,
        val maxLuminance: Double,
        val stdDev: Double,
    )

    private fun analyzeFrameBrightness(bitmap: Bitmap): FrameStats {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return FrameStats(0.0, 0.0, 0.0)

        val stepsX = minOf(w, 16)
        val stepsY = minOf(h, 12)
        val samples = DoubleArray(stepsX * stepsY)
        var idx = 0
        var sum = 0.0
        var maxLum = 0.0

        for (sy in 0 until stepsY) {
            val y = ((sy + 0.5) * h / stepsY).toInt().coerceIn(0, h - 1)
            for (sx in 0 until stepsX) {
                val x = ((sx + 0.5) * w / stepsX).toInt().coerceIn(0, w - 1)
                val color = bitmap.getPixel(x, y)
                val r = (color shr 16) and 0xFF
                val g = (color shr 8) and 0xFF
                val b = color and 0xFF
                val lum = 0.299 * r + 0.587 * g + 0.114 * b
                samples[idx++] = lum
                sum += lum
                if (lum > maxLum) maxLum = lum
            }
        }

        val count = idx.coerceAtLeast(1)
        val avg = sum / count
        var varianceSum = 0.0
        for (i in 0 until idx) {
            val diff = samples[i] - avg
            varianceSum += diff * diff
        }
        val stdDev = kotlin.math.sqrt(varianceSum / count)
        return FrameStats(avgLuminance = avg, maxLuminance = maxLum, stdDev = stdDev)
    }

    private fun isFrameMostlyBlack(stats: FrameStats): Boolean {
        return stats.avgLuminance < 16.0 || (stats.avgLuminance < 26.0 && stats.stdDev < 8.0 && stats.maxLuminance < 55.0)
    }

    private fun computeInSampleSize(width: Int, height: Int, reqSize: Int): Int {
        var sample = 1
        var halfW = width / 2
        var halfH = height / 2
        while (halfW / sample >= reqSize && halfH / sample >= reqSize) {
            sample *= 2
        }
        return sample.coerceAtLeast(1)
    }

    private fun toCompactRgb565Bitmap(bitmap: Bitmap): Bitmap {
        if (bitmap.config == Bitmap.Config.RGB_565) return bitmap
        val copy = runCatching { bitmap.copy(Bitmap.Config.RGB_565, false) }.getOrNull()
        if (copy != null) {
            bitmap.recycle()
            return copy
        }
        return bitmap
    }

    private fun scaleDownIfNeeded(src: Bitmap, maxSize: Int): Bitmap = scaleDownToWidth(src, maxSize)

    private fun scaleDownToWidth(src: Bitmap, targetWidth: Int): Bitmap {
        if (src.width <= targetWidth) return src
        val (newW, newH) = computeWidthFitSize(src.width, src.height, targetWidth)
        if (newW == src.width && newH == src.height) return src
        val scaled = Bitmap.createScaledBitmap(src, newW, newH, true)
        if (scaled != src) src.recycle()
        return scaled
    }

    private fun buildCacheKey(node: DavNodeHandle, info: DavNodeInfo): String {
        val loc = node.backingFile?.absolutePath ?: node.contentUri?.toString() ?: info.name
        return "$loc|${info.size}|${info.lastModifiedMillis}"
    }

    private fun sha256Short(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "MediaInspector"
        private const val THUMB_JPEG_QUALITY = 66
    }
}

/**
 * Scales dimensions so width is at most [targetWidth] (default 400px) and height adjusts
 * automatically preserving aspect ratio. Never upscales smaller images/videos.
 */
internal fun computeWidthFitSize(srcW: Int, srcH: Int, targetWidth: Int = 400): Pair<Int, Int> {
    if (srcW <= 0 || srcH <= 0) return targetWidth to ((targetWidth * 9) / 16).coerceAtLeast(1)
    if (srcW <= targetWidth) return srcW to srcH
    val ratio = targetWidth.toDouble() / srcW.toDouble()
    val h = (srcH * ratio).toInt().coerceAtLeast(1)
    return targetWidth to h
}

internal fun computeAspectFitSize(srcW: Int, srcH: Int, maxSize: Int): Pair<Int, Int> {
    if (srcW <= 0 || srcH <= 0) return maxSize to maxSize
    val maxDim = maxOf(srcW, srcH)
    if (maxDim <= maxSize) return srcW to srcH
    val ratio = maxSize.toFloat() / maxDim.toFloat()
    val w = (srcW * ratio).toInt().coerceAtLeast(1)
    val h = (srcH * ratio).toInt().coerceAtLeast(1)
    return w to h
}

internal fun buildThumbnailCandidateTimesUs(durationMs: Long): List<Long> {
    if (durationMs <= 0L) {
        return listOf(1_000_000L, 5_000_000L, 10_000_000L, 0L)
    }
    val durationUs = durationMs * 1_000L
    val maxUs = (durationUs - 100_000L).coerceAtLeast(0L)
    val candidates = linkedSetOf<Long>()
    listOf(
        1_000_000L,
        (durationUs * 0.10).toLong(),
        (durationUs * 0.25).toLong(),
        (durationUs * 0.50).toLong(),
        (durationUs * 0.70).toLong(),
        5_000_000L,
        0L,
    ).forEach { raw ->
        candidates.add(raw.coerceIn(0L, maxUs))
    }
    return candidates.toList()
}
