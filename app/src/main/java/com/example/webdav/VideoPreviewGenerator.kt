package com.example.webdav

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.Surface
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

data class PreviewSegment(
    val startMs: Long,
    val endMs: Long,
) {
    val startUs: Long get() = startMs * 1_000L
    val endUs: Long get() = endMs * 1_000L
    val durationUs: Long get() = (endMs - startMs).coerceAtLeast(0L) * 1_000L
}

sealed class PreviewStatus {
    data class Ready(val file: File) : PreviewStatus()
    data object Generating : PreviewStatus()
    data class Failed(val reason: String) : PreviewStatus()
}

interface VideoPreviewProvider {
    fun getOrRequestPreview(node: DavNodeHandle): PreviewStatus
    fun hasCachedPreview(node: DavNodeHandle): Boolean = false
    fun generatePreviewBlocking(node: DavNodeHandle): PreviewStatus = getOrRequestPreview(node)
    fun startBackgroundWarmup(storage: DavStorage) {}
    fun shutdown() {}
}

/**
 * Generates and caches lightweight 480p H.264 MP4 hover-preview reels made of
 * 10 × 4-second clips sampled evenly across the video (skipping the first 7 seconds).
 * Stored in durable filesDir so previews survive server restarts.
 */
class AndroidVideoPreviewProvider(private val context: Context) : VideoPreviewProvider {
    private val previewDir: File by lazy {
        File(context.filesDir, "dav_previews").apply { mkdirs() }
    }
    private val encodeLock = Any()
    private val states = ConcurrentHashMap<String, PreviewStatus>()
    private val queueLock = Object()
    private val highPriorityQueue = ArrayDeque<QueuedPreviewJob>()
    private val backgroundQueue = ArrayDeque<QueuedPreviewJob>()
    private val queuedKeys = HashSet<String>()
    @Volatile private var activeKey: String? = null
    @Volatile private var stopped = false
    private var workerThread: Thread? = null
    private var scanThread: Thread? = null

    private data class QueuedPreviewJob(
        val key: String,
        val node: DavNodeHandle,
        val outFile: File,
    )

    override fun hasCachedPreview(node: DavNodeHandle): Boolean {
        val info = node.info
        if (info.isDirectory || !info.mimeType.lowercase().startsWith("video/")) return false
        val key = buildPreviewKey(node, info)
        val outFile = File(previewDir, "$key.mp4")
        return outFile.exists() && outFile.length() > 1024L
    }

    override fun generatePreviewBlocking(node: DavNodeHandle): PreviewStatus {
        val info = node.info
        if (info.isDirectory || !info.mimeType.lowercase().startsWith("video/")) {
            return PreviewStatus.Failed("Not a video")
        }
        val key = buildPreviewKey(node, info)
        val outFile = File(previewDir, "$key.mp4")
        if (outFile.exists() && outFile.length() > 1024L) {
            return PreviewStatus.Ready(outFile)
        }
        runPreviewJob(QueuedPreviewJob(key = key, node = node, outFile = outFile))
        return states[key] ?: PreviewStatus.Failed("Preview failed")
    }

    override fun getOrRequestPreview(node: DavNodeHandle): PreviewStatus {
        val info = node.info
        if (info.isDirectory || !info.mimeType.lowercase().startsWith("video/")) {
            return PreviewStatus.Failed("Not a video")
        }

        val key = buildPreviewKey(node, info)
        val outFile = File(previewDir, "$key.mp4")
        if (outFile.exists() && outFile.length() > 1024L) {
            return PreviewStatus.Ready(outFile)
        }

        val existing = states[key]
        if (existing is PreviewStatus.Ready && existing.file.exists()) return existing
        if (existing is PreviewStatus.Failed) return existing
        if (stopped) return PreviewStatus.Generating

        enqueueJob(QueuedPreviewJob(key = key, node = node, outFile = outFile), highPriority = true)
        return PreviewStatus.Generating
    }

    override fun startBackgroundWarmup(storage: DavStorage) {
        if (stopped) return
        synchronized(queueLock) {
            if (scanThread?.isAlive == true) return
            scanThread = Thread({
                try {
                    scanDirectoryForVideos(storage.resolve(emptyList()), depth = 0)
                } catch (_: InterruptedException) {
                    // Server stopping
                } catch (t: Throwable) {
                    Log.w(TAG, "Background preview scan stopped: ${t.message}")
                }
            }, "DAVShare-PreviewScan").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
                start()
            }
        }
    }

    override fun shutdown() {
        stopped = true
        synchronized(queueLock) {
            highPriorityQueue.clear()
            backgroundQueue.clear()
            queuedKeys.clear()
            scanThread?.interrupt()
            workerThread?.interrupt()
            scanThread = null
            workerThread = null
            queueLock.notifyAll()
        }
    }

    private fun scanDirectoryForVideos(dir: DavNodeHandle?, depth: Int) {
        if (stopped || Thread.currentThread().isInterrupted || dir == null || !dir.info.isDirectory) return
        if (depth > MAX_SCAN_DEPTH) return
        val children = runCatching { dir.listChildren() }.getOrDefault(emptyList())
        for (child in children) {
            if (stopped || Thread.currentThread().isInterrupted) return
            val info = child.info
            if (info.isDirectory) {
                scanDirectoryForVideos(child, depth + 1)
            } else if (info.mimeType.lowercase().startsWith("video/")) {
                val key = buildPreviewKey(child, info)
                val outFile = File(previewDir, "$key.mp4")
                if (!outFile.exists() || outFile.length() <= 1024L) {
                    enqueueJob(QueuedPreviewJob(key = key, node = child, outFile = outFile), highPriority = false)
                }
            }
        }
    }

    private fun enqueueJob(job: QueuedPreviewJob, highPriority: Boolean) {
        synchronized(queueLock) {
            if (stopped) return
            val existing = states[job.key]
            if (existing is PreviewStatus.Ready && existing.file.exists()) return
            if (existing is PreviewStatus.Failed) return

            if (activeKey == job.key) {
                states[job.key] = PreviewStatus.Generating
                return
            }

            if (queuedKeys.contains(job.key)) {
                if (highPriority) {
                    val idx = backgroundQueue.indexOfFirst { it.key == job.key }
                    if (idx >= 0) {
                        val promoted = backgroundQueue.removeAt(idx)
                        highPriorityQueue.addFirst(promoted)
                    }
                }
                return
            }

            states[job.key] = PreviewStatus.Generating
            queuedKeys.add(job.key)
            if (highPriority) {
                highPriorityQueue.addFirst(job)
            } else {
                backgroundQueue.addLast(job)
            }
            ensureWorkerStartedLocked()
            queueLock.notifyAll()
        }
    }

    private fun ensureWorkerStartedLocked() {
        if (workerThread?.isAlive == true) return
        workerThread = Thread({
            while (!stopped && !Thread.currentThread().isInterrupted) {
                val job = synchronized(queueLock) {
                    while (!stopped && highPriorityQueue.isEmpty() && backgroundQueue.isEmpty()) {
                        try {
                            queueLock.wait(5_000L)
                        } catch (_: InterruptedException) {
                            return@synchronized null
                        }
                    }
                    if (stopped) return@synchronized null
                    val next = if (highPriorityQueue.isNotEmpty()) {
                        highPriorityQueue.removeFirst()
                    } else if (backgroundQueue.isNotEmpty()) {
                        backgroundQueue.removeFirst()
                    } else {
                        return@synchronized null
                    }
                    queuedKeys.remove(next.key)
                    activeKey = next.key
                    next
                } ?: break

                runPreviewJob(job)
                synchronized(queueLock) {
                    activeKey = null
                }
            }
        }, "DAVShare-PreviewGen").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    private fun runPreviewJob(job: QueuedPreviewJob) {
        if (stopped) return
        synchronized(encodeLock) {
            if (stopped) return
            if (job.outFile.exists() && job.outFile.length() > 1024L) {
                states[job.key] = PreviewStatus.Ready(job.outFile)
                return
            }
            val tmpFile = File(previewDir, "${job.key}.tmp.mp4")
            try {
                evictCacheIfNeeded()
                val ok = transcodePreviewReel(job.node, tmpFile, preferSoftwareDecoder = false) ||
                    transcodePreviewReel(job.node, tmpFile, preferSoftwareDecoder = true)
                if (ok && tmpFile.exists() && tmpFile.length() > 1024L) {
                    if (!tmpFile.renameTo(job.outFile)) {
                        tmpFile.copyTo(job.outFile, overwrite = true)
                        tmpFile.delete()
                    }
                    states[job.key] = PreviewStatus.Ready(job.outFile)
                } else {
                    tmpFile.delete()
                    states[job.key] = PreviewStatus.Failed("Could not encode 400w preview")
                }
            } catch (t: Throwable) {
                tmpFile.delete()
                Log.w(TAG, "Preview generation failed for ${job.node.info.name}: ${t.message}")
                states[job.key] = PreviewStatus.Failed(t.message ?: "Preview failed")
            }
        }
    }

    private fun buildPreviewKey(node: DavNodeHandle, info: DavNodeInfo): String =
        sha256Short("p4w400|${node.backingFile?.absolutePath ?: node.contentUri}|${info.size}|${info.lastModifiedMillis}")

    private fun transcodePreviewReel(
        node: DavNodeHandle,
        outFile: File,
        preferSoftwareDecoder: Boolean,
    ): Boolean {
        val extractor = MediaExtractor()
        var pfd: ParcelFileDescriptor? = null
        var fis: FileInputStream? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var renderer: PreviewGlRenderer? = null
        var decoderSurface: Surface? = null
        var surfaceTexture: SurfaceTexture? = null
        var eglState: EglInputSurface? = null

        try {
            val file = node.backingFile
            val uri = node.contentUri
            when {
                file != null && file.exists() -> {
                    fis = FileInputStream(file)
                    extractor.setDataSource(fis.fd)
                }
                uri != null -> {
                    pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return false
                    extractor.setDataSource(pfd.fileDescriptor)
                }
                else -> return false
            }

            var videoTrackIndex = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    videoTrackIndex = i
                    inputFormat = fmt
                    break
                }
            }
            if (videoTrackIndex < 0 || inputFormat == null) return false

            val inputMime = inputFormat.getString(MediaFormat.KEY_MIME) ?: return false
            val codedW = if (inputFormat.containsKey(MediaFormat.KEY_WIDTH)) inputFormat.getInteger(MediaFormat.KEY_WIDTH) else 0
            val codedH = if (inputFormat.containsKey(MediaFormat.KEY_HEIGHT)) inputFormat.getInteger(MediaFormat.KEY_HEIGHT) else 0
            if (codedW <= 0 || codedH <= 0) return false

            val rotation = if (inputFormat.containsKey(MediaFormat.KEY_ROTATION)) inputFormat.getInteger(MediaFormat.KEY_ROTATION) else 0
            val displayW = if (rotation == 90 || rotation == 270) codedH else codedW
            val displayH = if (rotation == 90 || rotation == 270) codedW else codedH
            // Skip default HW decoder attempt for AV1 >1080p where HW decoders typically fail.
            val isHighResAv1 = inputMime.equals("video/av01", ignoreCase = true) && (displayW > 1920 || displayH > 1080)
            if (isHighResAv1 && !preferSoftwareDecoder) return false

            val (outW, outH) = computePreviewDimensions(displayW, displayH)

            val durationMs = if (inputFormat.containsKey(MediaFormat.KEY_DURATION)) {
                (inputFormat.getLong(MediaFormat.KEY_DURATION) / 1_000L).coerceAtLeast(0L)
            } else {
                0L
            }
            val segments = buildPreviewSegments(
                durationMs = durationMs,
                clipCount = CLIP_COUNT,
                clipDurationMs = CLIP_DURATION_MS,
                skipStartMs = SKIP_START_MS,
            )
            if (segments.isEmpty()) return false

            extractor.selectTrack(videoTrackIndex)

            val encFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, TARGET_BITRATE_BPS)
                setInteger(MediaFormat.KEY_FRAME_RATE, TARGET_FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 4)
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                val configured = runCatching {
                    configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                }.isSuccess
                if (!configured) {
                    runCatching { reset() }
                    val minimalFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
                        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                        setInteger(MediaFormat.KEY_BIT_RATE, TARGET_BITRATE_BPS)
                        setInteger(MediaFormat.KEY_FRAME_RATE, TARGET_FPS)
                        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 4)
                    }
                    configure(minimalFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                }
            }
            val encoderInputSurface = encoder.createInputSurface()
            encoder.start()

            eglState = EglInputSurface(encoderInputSurface)
            eglState.makeCurrent()

            renderer = PreviewGlRenderer(rotation)
            renderer.init()
            surfaceTexture = SurfaceTexture(renderer.textureId).apply {
                setDefaultBufferSize(codedW, codedH)
            }
            val frameSync = Object()
            var frameAvailable = false
            surfaceTexture.setOnFrameAvailableListener {
                synchronized(frameSync) {
                    frameAvailable = true
                    frameSync.notifyAll()
                }
            }
            decoderSurface = Surface(surfaceTexture)

            val swDecoderName = if (preferSoftwareDecoder) {
                selectVideoDecoderName(inputMime, preferSoftware = true)
            } else {
                null
            }
            decoder = try {
                val dec = if (swDecoderName != null) {
                    MediaCodec.createByCodecName(swDecoderName)
                } else {
                    MediaCodec.createDecoderByType(inputMime)
                }
                dec.configure(inputFormat, decoderSurface, null, 0)
                dec.start()
                dec
            } catch (t: Throwable) {
                Log.w(TAG, "Decoder init failed (sw=$preferSoftwareDecoder) for ${node.info.name}: ${t.message}")
                return false
            }

            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var muxerTrack = -1
            val encBufInfo = MediaCodec.BufferInfo()
            val decBufInfo = MediaCodec.BufferInfo()

            var outputTimelineOffsetUs = 0L
            var lastEncodedPtsUs = -1L
            var encodedFrameCount = 0
            val deadlineMs = System.currentTimeMillis() + MAX_ENCODE_TIME_MS

            fun drainEncoder(endOfStream: Boolean) {
                if (endOfStream) {
                    encoder.signalEndOfInputStream()
                }
                while (true) {
                    val outIndex = encoder.dequeueOutputBuffer(encBufInfo, if (endOfStream) 10_000L else 0L)
                    when {
                        outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) break
                        }
                        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                muxerTrack = muxer.addTrack(encoder.outputFormat)
                                muxer.start()
                                muxerStarted = true
                            }
                        }
                        outIndex >= 0 -> {
                            val outBuf = encoder.getOutputBuffer(outIndex)
                            if (outBuf != null && (encBufInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && encBufInfo.size > 0 && muxerStarted) {
                                outBuf.position(encBufInfo.offset)
                                outBuf.limit(encBufInfo.offset + encBufInfo.size)
                                muxer.writeSampleData(muxerTrack, outBuf, encBufInfo)
                            }
                            encoder.releaseOutputBuffer(outIndex, false)
                            if ((encBufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                        }
                    }
                }
            }

            for (seg in segments) {
                if (System.currentTimeMillis() > deadlineMs) break

                extractor.seekTo(seg.startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                decoder.flush()

                var segFirstRenderedPtsUs = -1L
                var segLastRenderedPtsUs = -1L
                var segLastKeptSourcePtsUs = -1L
                var inputDone = false
                var segDone = false

                while (!segDone && System.currentTimeMillis() <= deadlineMs) {
                    if (!inputDone) {
                        val inIdx = decoder.dequeueInputBuffer(10_000L)
                        if (inIdx >= 0) {
                            val inBuf = decoder.getInputBuffer(inIdx)
                            val sampleSize = if (inBuf != null) extractor.readSampleData(inBuf, 0) else -1
                            val sampleTimeUs = extractor.sampleTime
                            if (sampleSize < 0 || sampleTimeUs > seg.endUs + 500_000L) {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(inIdx, 0, sampleSize, sampleTimeUs, 0)
                                extractor.advance()
                            }
                        }
                    }

                    val outIdx = decoder.dequeueOutputBuffer(decBufInfo, 10_000L)
                    if (outIdx >= 0) {
                        val isEos = (decBufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val ptsUs = decBufInfo.presentationTimeUs
                        val inWindow = ptsUs >= seg.startUs && ptsUs <= seg.endUs
                        val shouldKeep = inWindow && (segLastKeptSourcePtsUs < 0L || (ptsUs - segLastKeptSourcePtsUs) >= MIN_FRAME_INTERVAL_US)

                        decoder.releaseOutputBuffer(outIdx, shouldKeep)
                        if (shouldKeep) {
                            val gotFrame = synchronized(frameSync) {
                                val waitEnd = System.currentTimeMillis() + 1_000L
                                while (!frameAvailable && System.currentTimeMillis() < waitEnd) {
                                    frameSync.wait(250L)
                                }
                                val ok = frameAvailable
                                frameAvailable = false
                                ok
                            }
                            if (gotFrame) {
                                surfaceTexture.updateTexImage()
                                val stMatrix = FloatArray(16)
                                surfaceTexture.getTransformMatrix(stMatrix)
                                renderer.draw(stMatrix)

                                if (segFirstRenderedPtsUs < 0L) segFirstRenderedPtsUs = ptsUs
                                val relPtsUs = (ptsUs - segFirstRenderedPtsUs).coerceAtLeast(0L)
                                val rawOutPts = outputTimelineOffsetUs + relPtsUs
                                val outPtsUs = if (rawOutPts <= lastEncodedPtsUs) {
                                    lastEncodedPtsUs + MIN_FRAME_INTERVAL_US
                                } else {
                                    rawOutPts
                                }
                                lastEncodedPtsUs = outPtsUs
                                segLastRenderedPtsUs = ptsUs
                                segLastKeptSourcePtsUs = ptsUs

                                eglState.setPresentationTime(outPtsUs * 1_000L)
                                eglState.swapBuffers()
                                encodedFrameCount++
                                drainEncoder(endOfStream = false)
                            }
                        }

                        if (isEos || ptsUs > seg.endUs) {
                            segDone = true
                        }
                    }
                }

                if (segFirstRenderedPtsUs >= 0L && segLastRenderedPtsUs >= segFirstRenderedPtsUs) {
                    outputTimelineOffsetUs = lastEncodedPtsUs + MIN_FRAME_INTERVAL_US
                }
            }

            if (encodedFrameCount < 2) return false
            drainEncoder(endOfStream = true)
            return muxerStarted && outFile.exists() && outFile.length() > 1024L
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching {
                if (muxerStarted) muxer?.stop()
                muxer?.release()
            }
            runCatching { decoderSurface?.release() }
            runCatching { surfaceTexture?.release() }
            runCatching { renderer?.release() }
            runCatching { eglState?.release() }
            runCatching { extractor.release() }
            runCatching { pfd?.close() }
            runCatching { fis?.close() }
        }
    }

    private fun evictCacheIfNeeded() {
        runCatching {
            val files = previewDir.listFiles()?.filter { it.isFile } ?: return
            var totalBytes = files.sumOf { it.length() }
            if (files.size <= MAX_CACHED_FILES && totalBytes <= MAX_CACHE_BYTES) return
            val sorted = files.sortedBy { it.lastModified() }
            var remainingCount = sorted.size
            for (f in sorted) {
                if (remainingCount <= MAX_CACHED_FILES && totalBytes <= MAX_CACHE_BYTES) break
                val len = f.length()
                if (f.delete()) {
                    totalBytes -= len
                    remainingCount--
                }
            }
        }
    }

    private fun sha256Short(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "VideoPreviewGen"
        const val CLIP_COUNT = 10
        const val CLIP_DURATION_MS = 4_000L
        const val SKIP_START_MS = 7_000L
        private const val TARGET_FPS = 10
        private const val MIN_FRAME_INTERVAL_US = 1_000_000L / TARGET_FPS
        private const val TARGET_BITRATE_BPS = 240_000
        private const val MAX_ENCODE_TIME_MS = 60_000L
        private const val MAX_CACHED_FILES = 250
        private const val MAX_CACHE_BYTES = 250L * 1024L * 1024L
        private const val MAX_SCAN_DEPTH = 12
    }
}

/**
 * Splits a video into [clipCount] evenly spaced [clipDurationMs] windows across its duration,
 * skipping the first [skipStartMs] (default 7 seconds) whenever the video is longer than [skipStartMs].
 * Videos shorter than or equal to [skipStartMs] fall back to starting at 0ms so a preview is still produced.
 */
internal fun buildPreviewSegments(
    durationMs: Long,
    clipCount: Int = 10,
    clipDurationMs: Long = 4_000L,
    skipStartMs: Long = 7_000L,
): List<PreviewSegment> {
    if (clipCount <= 0 || clipDurationMs <= 0L) return emptyList()
    val safeSkip = skipStartMs.coerceAtLeast(0L)
    if (durationMs <= 0L) {
        return listOf(PreviewSegment(startMs = safeSkip, endMs = safeSkip + clipCount * clipDurationMs))
    }
    val effectiveStart = if (durationMs > safeSkip) safeSkip else 0L
    val usableDurationMs = (durationMs - effectiveStart).coerceAtLeast(0L)
    if (usableDurationMs == 0L) return emptyList()

    val totalClipMs = clipCount * clipDurationMs
    if (usableDurationMs <= totalClipMs) {
        return listOf(PreviewSegment(startMs = effectiveStart, endMs = durationMs))
    }
    val stepMs = usableDurationMs / clipCount
    return (0 until clipCount).map { idx ->
        val start = effectiveStart + idx * stepMs
        val end = minOf(durationMs, start + clipDurationMs)
        PreviewSegment(startMs = start, endMs = end)
    }.filter { it.endMs > it.startMs }
}

/**
 * Scales dimensions so width <= [maxWidth] (default 400px) and height adjusts automatically,
 * preserving aspect ratio, never upscaling, and rounding both width and height to even numbers
 * required by H.264 encoders.
 */
internal fun computePreviewDimensions(srcW: Int, srcH: Int, maxWidth: Int = 400): Pair<Int, Int> {
    if (srcW <= 0 || srcH <= 0) return 400 to 224
    if (srcW <= maxWidth) {
        val evenW = (srcW and 1.inv()).coerceAtLeast(2)
        val evenH = (srcH and 1.inv()).coerceAtLeast(2)
        return evenW to evenH
    }
    val ratio = maxWidth.toDouble() / srcW.toDouble()
    val w = (maxWidth and 1.inv()).coerceAtLeast(2)
    val h = ((srcH * ratio).toInt() and 1.inv()).coerceAtLeast(2)
    return w to h
}

internal fun compute480pDimensions(srcW: Int, srcH: Int, maxShortSide: Int = 480): Pair<Int, Int> {
    if (srcW <= 0 || srcH <= 0) return 854 to 480
    val shortSide = minOf(srcW, srcH)
    if (shortSide <= maxShortSide) {
        val evenW = (srcW and 1.inv()).coerceAtLeast(2)
        val evenH = (srcH and 1.inv()).coerceAtLeast(2)
        return evenW to evenH
    }
    val ratio = maxShortSide.toDouble() / shortSide.toDouble()
    val w = ((srcW * ratio).toInt() and 1.inv()).coerceAtLeast(2)
    val h = ((srcH * ratio).toInt() and 1.inv()).coerceAtLeast(2)
    return w to h
}

private class EglInputSurface(private var surface: Surface?) {
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    init {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "Unable to get EGL14 display" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "Unable to initialize EGL14" }

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, configs.size, numConfigs, 0)) {
            "Unable to find RGB888+recordable EGL config"
        }

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "Failed to create EGL context" }

        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], surface, intArrayOf(EGL14.EGL_NONE), 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "Failed to create EGL window surface" }
    }

    fun makeCurrent() {
        check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) { "eglMakeCurrent failed" }
    }

    fun setPresentationTime(nsecs: Long) {
        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, nsecs)
    }

    fun swapBuffers(): Boolean = EGL14.eglSwapBuffers(eglDisplay, eglSurface)

    fun release() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(eglDisplay)
        }
        surface?.release()
        surface = null
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
    }
}

private class PreviewGlRenderer(private val rotationDegrees: Int) {
    private var program = 0
    var textureId = 0
        private set
    private var uMvpHandle = 0
    private var uStHandle = 0
    private var aPosHandle = 0
    private var aTexHandle = 0
    private val mvpMatrix = FloatArray(16)

    private val quadVertices: FloatBuffer = ByteBuffer.allocateDirect(QUAD_DATA.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply { put(QUAD_DATA).position(0) }

    fun init() {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)

        aPosHandle = GLES20.glGetAttribLocation(program, "aPosition")
        aTexHandle = GLES20.glGetAttribLocation(program, "aTextureCoord")
        uMvpHandle = GLES20.glGetUniformLocation(program, "uMVPMatrix")
        uStHandle = GLES20.glGetUniformLocation(program, "uSTMatrix")

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        textureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        Matrix.setIdentityM(mvpMatrix, 0)
        if (rotationDegrees != 0) {
            Matrix.rotateM(mvpMatrix, 0, -rotationDegrees.toFloat(), 0f, 0f, 1f)
        }
    }

    fun draw(stMatrix: FloatArray) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)

        quadVertices.position(0)
        GLES20.glVertexAttribPointer(aPosHandle, 3, GLES20.GL_FLOAT, false, 20, quadVertices)
        GLES20.glEnableVertexAttribArray(aPosHandle)

        quadVertices.position(3)
        GLES20.glVertexAttribPointer(aTexHandle, 2, GLES20.GL_FLOAT, false, 20, quadVertices)
        GLES20.glEnableVertexAttribArray(aTexHandle)

        GLES20.glUniformMatrix4fv(uMvpHandle, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(uStHandle, 1, false, stMatrix, 0)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    fun release() {
        if (textureId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
            textureId = 0
        }
        if (program != 0) {
            GLES20.glDeleteProgram(program)
            program = 0
        }
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        return shader
    }

    companion object {
        private val QUAD_DATA = floatArrayOf(
            -1f, -1f, 0f, 0f, 0f,
            1f, -1f, 0f, 1f, 0f,
            -1f, 1f, 0f, 0f, 1f,
            1f, 1f, 0f, 1f, 1f,
        )
        private const val VERTEX_SHADER = """
            uniform mat4 uMVPMatrix;
            uniform mat4 uSTMatrix;
            attribute vec4 aPosition;
            attribute vec4 aTextureCoord;
            varying vec2 vTextureCoord;
            void main() {
                gl_Position = uMVPMatrix * aPosition;
                vTextureCoord = (uSTMatrix * aTextureCoord).xy;
            }
        """
        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTextureCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTextureCoord);
            }
        """
    }
}
