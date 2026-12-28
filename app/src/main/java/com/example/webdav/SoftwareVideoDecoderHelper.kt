package com.example.webdav

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.util.Locale

internal data class VideoCodecCandidate(
    val name: String,
    val isSoftware: Boolean,
)

/**
 * Selects decoders for [mime], ordering software decoders first when [preferSoftware] is true
 * (and prioritizing faster AV1 dav1d software decoders over libgav1 when available).
 * Essential for AV1 1440p/4K where hardware decoders often cap out at 1080p.
 */
internal fun selectVideoDecoderName(
    mime: String,
    preferSoftware: Boolean,
): String? {
    val targetMime = mime.lowercase(Locale.US)
    val candidates = runCatching {
        val list = MediaCodecList(MediaCodecList.ALL_CODECS)
        buildList {
            for (info in list.codecInfos) {
                if (info.isEncoder) continue
                val supportsMime = info.supportedTypes.any { it.equals(targetMime, ignoreCase = true) }
                if (!supportsMime) continue
                val lowerName = info.name.lowercase(Locale.US)
                val isSw = isSoftwareCodecInfo(info, lowerName)
                add(VideoCodecCandidate(name = info.name, isSoftware = isSw))
            }
        }
    }.getOrDefault(emptyList())

    return pickBestDecoderCandidate(candidates, preferSoftware)
}

internal fun pickBestDecoderCandidate(
    candidates: List<VideoCodecCandidate>,
    preferSoftware: Boolean,
): String? {
    if (candidates.isEmpty()) return null
    val pool = if (preferSoftware) {
        candidates.filter { it.isSoftware }
    } else {
        candidates
    }
    if (pool.isEmpty()) return null
    return pool.minByOrNull { c ->
        val n = c.name.lowercase(Locale.US)
        when {
            preferSoftware && n.contains("dav1d") -> 0
            preferSoftware && n.contains("c2.android") -> 1
            preferSoftware && n.contains("omx.google") -> 2
            preferSoftware -> 3
            !c.isSoftware -> 0
            n.contains("dav1d") -> 1
            else -> 2
        }
    }?.name
}

private fun isSoftwareCodecInfo(info: MediaCodecInfo, lowerName: String): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        return info.isSoftwareOnly
    }
    return lowerName.startsWith("omx.google.") ||
        lowerName.startsWith("c2.android.") ||
        lowerName.contains(".sw.")
}

internal object SoftwareVideoThumbnailDecoder {
    private const val TAG = "SwVideoThumb"
    private const val MAX_SAMPLES_PER_SEEK = 48
    private const val MAX_TOTAL_TIME_MS = 14_000L

    fun decode(
        context: Context,
        node: DavNodeHandle,
        targetWidth: Int,
        brightnessScore: (Bitmap) -> Double,
        isMostlyBlack: (Bitmap) -> Boolean,
    ): Bitmap? {
        val extractor = MediaExtractor()
        var pfd: ParcelFileDescriptor? = null
        var fis: FileInputStream? = null
        var decoder: MediaCodec? = null

        try {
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

            var videoTrack = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    videoTrack = i
                    format = fmt
                    break
                }
            }
            if (videoTrack < 0 || format == null) return null

            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
            val durationMs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                (format.getLong(MediaFormat.KEY_DURATION) / 1_000L).coerceAtLeast(0L)
            } else {
                0L
            }

            // Always prefer software decoder here (e.g. c2.android.av1-dav1d.decoder / c2.android.av1.decoder),
            // then fall back to default decoder only if no explicit software decoder exists.
            val decoderName = selectVideoDecoderName(mime, preferSoftware = true)
            decoder = if (decoderName != null) {
                Log.i(TAG, "Decoding thumbnail for ${node.info.name} ($mime) using SW decoder $decoderName")
                MediaCodec.createByCodecName(decoderName)
            } else {
                MediaCodec.createDecoderByType(mime)
            }

            val configuredFormat = MediaFormat.createVideoFormat(
                mime,
                if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else 1920,
                if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else 1080,
            )
            // Copy CSD buffers & color metadata from extractor track format.
            val trackFmt = format
            for (csdKey in listOf("csd-0", "csd-1", "csd-2", MediaFormat.KEY_COLOR_STANDARD, MediaFormat.KEY_COLOR_RANGE, MediaFormat.KEY_COLOR_TRANSFER)) {
                if (!trackFmt.containsKey(csdKey)) continue
                when (csdKey) {
                    "csd-0", "csd-1", "csd-2" -> trackFmt.getByteBuffer(csdKey)?.let { configuredFormat.setByteBuffer(csdKey, it) }
                    else -> configuredFormat.setInteger(csdKey, trackFmt.getInteger(csdKey))
                }
            }
            configuredFormat.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
            )

            val configured = runCatching {
                decoder.configure(configuredFormat, null, null, 0)
            }.isSuccess || runCatching {
                // Retry with raw extractor format if synthetic format was rejected
                trackFmt.setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
                )
                decoder.configure(trackFmt, null, null, 0)
            }.isSuccess || runCatching {
                trackFmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, 0)
                decoder.configure(format, null, null, 0)
            }.isSuccess

            if (!configured) {
                Log.w(TAG, "Could not configure SW decoder for ${node.info.name}")
                return null
            }

            decoder.start()
            extractor.selectTrack(videoTrack)

            val candidatesUs = buildThumbnailCandidateTimesUs(durationMs)
            val deadlineMs = System.currentTimeMillis() + MAX_TOTAL_TIME_MS
            val bufInfo = MediaCodec.BufferInfo()
            var bestBitmap: Bitmap? = null
            var bestScore = -1.0

            for (timeUs in candidatesUs) {
                if (System.currentTimeMillis() > deadlineMs) break
                extractor.seekTo(timeUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                runCatching { decoder.flush() }

                var inputDone = false
                var decodedSamples = 0
                var gotFrameForSeek = false

                while (!gotFrameForSeek && decodedSamples < MAX_SAMPLES_PER_SEEK && System.currentTimeMillis() <= deadlineMs) {
                    if (!inputDone) {
                        val inIdx = decoder.dequeueInputBuffer(15_000L)
                        if (inIdx >= 0) {
                            val inBuf = decoder.getInputBuffer(inIdx)
                            val sampleSize = if (inBuf != null) extractor.readSampleData(inBuf, 0) else -1
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }

                    val outIdx = decoder.dequeueOutputBuffer(bufInfo, 25_000L)
                    when {
                        outIdx >= 0 -> {
                            decodedSamples++
                            val isEos = (bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            if (bufInfo.size > 0) {
                                val image = runCatching { decoder.getOutputImage(outIdx) }.getOrNull()
                                if (image != null) {
                                    val bmp = try {
                                        yuvImageToScaledBitmap(image, targetWidth, rotation)
                                    } finally {
                                        runCatching { image.close() }
                                    }
                                    if (bmp != null) {
                                        gotFrameForSeek = true
                                        val isBlack = runCatching { isMostlyBlack(bmp) }.getOrDefault(false)
                                        if (!isBlack) {
                                            bestBitmap?.recycle()
                                            return bmp
                                        }
                                        val score = runCatching { brightnessScore(bmp) }.getOrDefault(0.0)
                                        if (score > bestScore) {
                                            bestBitmap?.recycle()
                                            bestBitmap = bmp
                                            bestScore = score
                                        } else {
                                            bmp.recycle()
                                        }
                                    }
                                }
                            }
                            decoder.releaseOutputBuffer(outIdx, false)
                            if (isEos) break
                        }
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && inputDone -> break
                    }
                }
            }

            return bestBitmap
        } catch (t: Throwable) {
            Log.w(TAG, "SW thumbnail decode failed for ${node.info.name}: ${t.message}")
            return null
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
            runCatching { pfd?.close() }
            runCatching { fis?.close() }
        }
    }

    /**
     * Directly downscales an 8-bit YUV_420_888 or 10-bit P010 [Image] into a compact RGB_565 Bitmap
     * at [targetWidth] (height auto) without ever allocating a full 4K ARGB Bitmap in RAM.
     */
    private fun yuvImageToScaledBitmap(
        image: Image,
        targetWidth: Int,
        rotationDegrees: Int,
    ): Bitmap? {
        val planes = image.planes
        if (planes.size < 3) return null

        val crop = image.cropRect
        val srcLeft = crop.left.coerceAtLeast(0)
        val srcTop = crop.top.coerceAtLeast(0)
        val srcW = crop.width().takeIf { it > 0 } ?: image.width
        val srcH = crop.height().takeIf { it > 0 } ?: image.height
        if (srcW <= 0 || srcH <= 0) return null

        // Account for rotation before choosing output dimensions so visual width is <= targetWidth.
        val swap = rotationDegrees == 90 || rotationDegrees == 270
        val dispW = if (swap) srcH else srcW
        val dispH = if (swap) srcW else srcH
        val (outDispW, outDispH) = computeWidthFitSize(dispW, dispH, targetWidth)
        val dstW = if (swap) outDispH else outDispW
        val dstH = if (swap) outDispW else outDispH

        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixelStride = vPlane.pixelStride

        val isP010 = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && image.format == ImageFormat.YCBCR_P010) ||
            yPixelStride == 2

        val pixels = IntArray(dstW * dstH)
        val yLimit = yBuf.limit()
        val uLimit = uBuf.limit()
        val vLimit = vBuf.limit()

        for (dy in 0 until dstH) {
            val sy = (srcTop + ((dy.toLong() * srcH) / dstH).toInt()).coerceIn(0, image.height - 1)
            val uvRow = sy / 2
            val yRowOff = sy * yRowStride
            val uRowOff = uvRow * uRowStride
            val vRowOff = uvRow * vRowStride

            for (dx in 0 until dstW) {
                val sx = (srcLeft + ((dx.toLong() * srcW) / dstW).toInt()).coerceIn(0, image.width - 1)
                val uvCol = sx / 2
                val yIdx = yRowOff + sx * yPixelStride
                val uIdx = uRowOff + uvCol * uPixelStride
                val vIdx = vRowOff + uvCol * vPixelStride

                val yVal: Int
                val uVal: Int
                val vVal: Int
                if (isP010) {
                    // P010 stores 10-bit sample in the high 10 bits of a little-endian 16-bit word -> MSB byte is the 8-bit value
                    yVal = if (yIdx + 1 < yLimit) (yBuf.get(yIdx + 1).toInt() and 0xFF) else 16
                    uVal = if (uIdx + 1 < uLimit) (uBuf.get(uIdx + 1).toInt() and 0xFF) else 128
                    vVal = if (vIdx + 1 < vLimit) (vBuf.get(vIdx + 1).toInt() and 0xFF) else 128
                } else {
                    yVal = if (yIdx < yLimit) (yBuf.get(yIdx).toInt() and 0xFF) else 16
                    uVal = if (uIdx < uLimit) (uBuf.get(uIdx).toInt() and 0xFF) else 128
                    vVal = if (vIdx < vLimit) (vBuf.get(vIdx).toInt() and 0xFF) else 128
                }

                // BT.709 / studio-range approximation suitable for compact thumbnails
                val c = (yVal - 16).coerceAtLeast(0)
                val d = uVal - 128
                val e = vVal - 128
                val r = ((298 * c + 409 * e + 128) shr 8).coerceIn(0, 255)
                val g = ((298 * c - 100 * d - 208 * e + 128) shr 8).coerceIn(0, 255)
                val b = ((298 * c + 516 * d + 128) shr 8).coerceIn(0, 255)
                pixels[dy * dstW + dx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        val argb = Bitmap.createBitmap(pixels, dstW, dstH, Bitmap.Config.RGB_565)
        if (rotationDegrees % 360 == 0) return argb
        val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        val rotated = Bitmap.createBitmap(argb, 0, 0, argb.width, argb.height, matrix, true)
        if (rotated != argb) argb.recycle()
        return rotated
    }
}
