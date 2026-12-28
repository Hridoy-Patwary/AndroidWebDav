package com.example.webdav

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.Locale

/**
 * Streaming MPEG-TS -> MP4 muxer that appends and muxes HLS .ts segments incrementally
 * as they download (similar to Video DownloadHelper), avoiding a heavy post-download merge.
 *
 * Extracts H.264 SPS/PPS (including exact width/height) and AAC AudioSpecificConfig directly
 * from the TS elementary streams so Android's MediaMuxer always writes a playable video track
 * alongside audio (fixing the common audio-only MP4 issue from raw MediaExtractor remuxing).
 */
internal class IncrementalTsToMp4Muxer(
    private val outputMp4: File,
) {
    private val TS_PACKET_SIZE = 188
    private var remainder = ByteArray(0)

    private var pmtPid = -1
    private var videoPid = -1
    private var audioPid = -1
    private var sawVideoInPmt = false
    private var sawAudioInPmt = false
    private var unsupportedVideoCodec = false

    private val pesBuffers = HashMap<Int, ByteArrayOutputStream>()
    private val pesPts90k = HashMap<Int, Long>()
    private val pesDts90k = HashMap<Int, Long>()

    // Discovered codec configs
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var videoWidth = 0
    private var videoHeight = 0

    private var aacAsc: ByteArray? = null
    private var aacSampleRate = 0
    private var aacChannels = 0

    // Base timestamp (90kHz) to align video/audio starting at 0us
    private var basePts90k: Long? = null
    private var lastVideoPtsUs = -1L
    private var lastAudioPtsUs = -1L

    private data class PendingSample(
        val isVideo: Boolean,
        val data: ByteArray,
        val ptsUs: Long,
        val isKeyFrame: Boolean,
    )

    private val pendingSamples = ArrayList<PendingSample>()
    private var muxer: MediaMuxer? = null
    private var muxerStarted = false
    private var muxerFailed = false
    private var outVideoTrack = -1
    private var outAudioTrack = -1
    private var videoSamplesWritten = 0
    private var audioSamplesWritten = 0

    val hasVideoTrack: Boolean get() = outVideoTrack >= 0 && videoSamplesWritten > 0
    val isFailed: Boolean get() = muxerFailed || unsupportedVideoCodec

    fun append(chunk: ByteArray) {
        if (isFailed || chunk.isEmpty()) return
        val data = if (remainder.isEmpty()) {
            chunk
        } else {
            ByteArray(remainder.size + chunk.size).also {
                System.arraycopy(remainder, 0, it, 0, remainder.size)
                System.arraycopy(chunk, 0, it, remainder.size, chunk.size)
            }
        }

        var offset = 0
        // Sync to 0x47 TS packet boundary
        while (offset + TS_PACKET_SIZE <= data.size) {
            if (data[offset].toInt() and 0xFF != 0x47) {
                offset++
                continue
            }
            if (offset + TS_PACKET_SIZE < data.size && (data[offset + TS_PACKET_SIZE].toInt() and 0xFF) != 0x47) {
                offset++
                continue
            }
            parseTsPacket(data, offset)
            offset += TS_PACKET_SIZE
        }
        remainder = if (offset < data.size) data.copyOfRange(offset, data.size) else ByteArray(0)
        tryStartMuxerAndFlush()
    }

    /**
     * Flushes any trailing buffered PES packets and closes the MP4 container.
     * Returns true only when a valid MP4 was produced (and if the stream had video, video frames were written).
     */
    fun finish(): Boolean {
        if (!isFailed) {
            flushPesPid(videoPid)
            flushPesPid(audioPid)
            tryStartMuxerAndFlush(forceStart = true)
        }

        val ok = muxerStarted &&
            !isFailed &&
            (!sawVideoInPmt || videoSamplesWritten > 0) &&
            (videoSamplesWritten > 0 || audioSamplesWritten > 0)

        if (muxerStarted) {
            runCatching { muxer?.stop() }.onFailure { muxerFailed = true }
        }
        runCatching { muxer?.release() }
        muxer = null

        val valid = ok && !muxerFailed && outputMp4.exists() && outputMp4.length() > 1024L
        if (!valid) {
            runCatching { outputMp4.delete() }
        }
        return valid
    }

    fun abort() {
        muxerFailed = true
        if (muxerStarted) runCatching { muxer?.stop() }
        runCatching { muxer?.release() }
        muxer = null
        runCatching { outputMp4.delete() }
    }

    private fun parseTsPacket(data: ByteArray, start: Int) {
        val b1 = data[start + 1].toInt() and 0xFF
        val b2 = data[start + 2].toInt() and 0xFF
        val b3 = data[start + 3].toInt() and 0xFF

        val payloadUnitStart = (b1 and 0x40) != 0
        val pid = ((b1 and 0x1F) shl 8) or b2
        val adaptationFieldControl = (b3 ushr 4) and 0x03
        val hasPayload = (adaptationFieldControl and 0x01) != 0
        if (!hasPayload) return

        var payloadStart = start + 4
        if ((adaptationFieldControl and 0x02) != 0) {
            if (payloadStart >= start + TS_PACKET_SIZE) return
            val adaptLen = data[payloadStart].toInt() and 0xFF
            payloadStart += 1 + adaptLen
        }
        val packetEnd = start + TS_PACKET_SIZE
        if (payloadStart >= packetEnd) return

        when (pid) {
            0x0000 -> parsePat(data, payloadStart, packetEnd, payloadUnitStart)
            pmtPid -> if (pmtPid >= 0) parsePmt(data, payloadStart, packetEnd, payloadUnitStart)
            videoPid -> if (videoPid >= 0) feedPes(pid, data, payloadStart, packetEnd, payloadUnitStart)
            audioPid -> if (audioPid >= 0) feedPes(pid, data, payloadStart, packetEnd, payloadUnitStart)
        }
    }

    private fun parsePat(data: ByteArray, start: Int, end: Int, pusi: Boolean) {
        var idx = start
        if (pusi) {
            val pointer = data[idx].toInt() and 0xFF
            idx += 1 + pointer
        }
        if (idx + 8 > end) return
        if ((data[idx].toInt() and 0xFF) != 0x00) return
        val secLen = ((data[idx + 1].toInt() and 0x0F) shl 8) or (data[idx + 2].toInt() and 0xFF)
        val secEnd = minOf(end, idx + 3 + secLen - 4)
        var pos = idx + 8
        while (pos + 4 <= secEnd) {
            val programNum = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
            val pid = ((data[pos + 2].toInt() and 0x1F) shl 8) or (data[pos + 3].toInt() and 0xFF)
            if (programNum != 0) {
                pmtPid = pid
                return
            }
            pos += 4
        }
    }

    private fun parsePmt(data: ByteArray, start: Int, end: Int, pusi: Boolean) {
        var idx = start
        if (pusi) {
            val pointer = data[idx].toInt() and 0xFF
            idx += 1 + pointer
        }
        if (idx + 12 > end) return
        if ((data[idx].toInt() and 0xFF) != 0x02) return
        val secLen = ((data[idx + 1].toInt() and 0x0F) shl 8) or (data[idx + 2].toInt() and 0xFF)
        val secEnd = minOf(end, idx + 3 + secLen - 4)
        val progInfoLen = ((data[idx + 10].toInt() and 0x0F) shl 8) or (data[idx + 11].toInt() and 0xFF)
        var pos = idx + 12 + progInfoLen
        while (pos + 5 <= secEnd) {
            val streamType = data[pos].toInt() and 0xFF
            val esPid = ((data[pos + 1].toInt() and 0x1F) shl 8) or (data[pos + 2].toInt() and 0xFF)
            val esInfoLen = ((data[pos + 3].toInt() and 0x0F) shl 8) or (data[pos + 4].toInt() and 0xFF)
            when (streamType) {
                0x1B -> { // H.264 / AVC
                    videoPid = esPid
                    sawVideoInPmt = true
                }
                0x24 -> { // HEVC / H.265 (fall back to MediaExtractor or .ts)
                    sawVideoInPmt = true
                    unsupportedVideoCodec = true
                }
                0x0F -> { // AAC ADTS
                    audioPid = esPid
                    sawAudioInPmt = true
                }
            }
            pos += 5 + esInfoLen
        }
    }

    private fun feedPes(pid: Int, data: ByteArray, start: Int, end: Int, pusi: Boolean) {
        if (pusi) {
            flushPesPid(pid)
            pesBuffers[pid] = ByteArrayOutputStream(end - start)
        }
        val buf = pesBuffers[pid] ?: return
        buf.write(data, start, end - start)
    }

    private fun flushPesPid(pid: Int) {
        if (pid < 0) return
        val pesOut = pesBuffers.remove(pid) ?: return
        val pes = pesOut.toByteArray()
        if (pes.size < 9) return
        if (pes[0] != 0.toByte() || pes[1] != 0.toByte() || pes[2] != 1.toByte()) return

        val flags2 = pes[7].toInt() and 0xFF
        val hdrDataLen = pes[8].toInt() and 0xFF
        val payloadOffset = 9 + hdrDataLen
        if (payloadOffset >= pes.size) return

        val hasPts = (flags2 and 0x80) != 0
        val hasDts = (flags2 and 0x40) != 0
        val pts90k = if (hasPts && pes.size >= 14) readPts90k(pes, 9) else (pesPts90k[pid] ?: 0L)
        val dts90k = if (hasDts && pes.size >= 19) readPts90k(pes, 14) else pts90k
        pesPts90k[pid] = pts90k
        pesDts90k[pid] = dts90k

        val payload = pes.copyOfRange(payloadOffset, pes.size)
        if (pid == videoPid) {
            handleH264Pes(payload, pts90k)
        } else if (pid == audioPid) {
            handleAacPes(payload, pts90k)
        }
    }

    private fun readPts90k(pes: ByteArray, off: Int): Long {
        val b0 = pes[off].toLong() and 0xFF
        val b1 = pes[off + 1].toLong() and 0xFF
        val b2 = pes[off + 2].toLong() and 0xFF
        val b3 = pes[off + 3].toLong() and 0xFF
        val b4 = pes[off + 4].toLong() and 0xFF
        return ((b0 and 0x0E) shl 29) or
            (b1 shl 22) or
            ((b2 and 0xFE) shl 14) or
            (b3 shl 7) or
            (b4 ushr 1)
    }

    private fun toNormalizedPtsUs(pts90k: Long): Long {
        val base = basePts90k
        if (base == null) {
            basePts90k = pts90k
            return 0L
        }
        val diff = pts90k - base
        if (diff < -90_000L) {
            basePts90k = pts90k
            return 0L
        }
        return ((diff.coerceAtLeast(0L)) * 1_000_000L) / 90_000L
    }

    private fun handleH264Pes(payload: ByteArray, pts90k: Long) {
        val nals = splitAnnexBNals(payload)
        if (nals.isEmpty()) return

        var isKey = false
        val outFrame = ByteArrayOutputStream(payload.size)
        var hasVcl = false

        for (nal in nals) {
            if (nal.isEmpty()) continue
            val nalType = nal[0].toInt() and 0x1F
            when (nalType) {
                7 -> { // SPS
                    if (sps == null) {
                        sps = nal
                        parseH264SpsSize(nal)?.let { (w, h) ->
                            videoWidth = w
                            videoHeight = h
                        }
                    }
                    outFrame.write(START_CODE_4)
                    outFrame.write(nal)
                }
                8 -> { // PPS
                    if (pps == null) pps = nal
                    outFrame.write(START_CODE_4)
                    outFrame.write(nal)
                }
                5 -> { // IDR keyframe
                    isKey = true
                    hasVcl = true
                    outFrame.write(START_CODE_4)
                    outFrame.write(nal)
                }
                1, 2, 3, 4 -> { // non-IDR slice
                    hasVcl = true
                    outFrame.write(START_CODE_4)
                    outFrame.write(nal)
                }
                9, 12 -> {
                    // Skip AUD & filler NALUs
                }
                else -> {
                    outFrame.write(START_CODE_4)
                    outFrame.write(nal)
                }
            }
        }
        if (!hasVcl) return

        val ptsUs = toNormalizedPtsUs(pts90k)
        enqueueOrWriteSample(PendingSample(isVideo = true, data = outFrame.toByteArray(), ptsUs = ptsUs, isKeyFrame = isKey))
    }

    private fun handleAacPes(payload: ByteArray, pts90k: Long) {
        var pos = 0
        var frameIndex = 0
        val basePtsUs = toNormalizedPtsUs(pts90k)

        while (pos + 7 <= payload.size) {
            if ((payload[pos].toInt() and 0xFF) != 0xFF || (payload[pos + 1].toInt() and 0xF0) != 0xF0) {
                pos++
                continue
            }
            val protectionAbsent = (payload[pos + 1].toInt() and 0x01) == 1
            val profile = (payload[pos + 2].toInt() and 0xC0) ushr 6
            val sampleRateIdx = (payload[pos + 2].toInt() and 0x3C) ushr 2
            val channelCfg = ((payload[pos + 2].toInt() and 0x01) shl 2) or
                ((payload[pos + 3].toInt() and 0xC0) ushr 6)
            val frameLen = ((payload[pos + 3].toInt() and 0x03) shl 11) or
                ((payload[pos + 4].toInt() and 0xFF) shl 3) or
                ((payload[pos + 5].toInt() and 0xE0) ushr 5)
            val headerLen = if (protectionAbsent) 7 else 9

            if (frameLen <= headerLen || pos + frameLen > payload.size) break
            val sr = AAC_SAMPLE_RATES.getOrNull(sampleRateIdx) ?: break
            val ch = channelCfg.coerceAtLeast(1)

            if (aacAsc == null) {
                val aot = (profile + 1).coerceIn(1, 31)
                val b0 = ((aot shl 3) or (sampleRateIdx ushr 1)).toByte()
                val b1 = (((sampleRateIdx and 1) shl 7) or (ch shl 3)).toByte()
                aacAsc = byteArrayOf(b0, b1)
                aacSampleRate = sr
                aacChannels = ch
            }

            val rawAac = payload.copyOfRange(pos + headerLen, pos + frameLen)
            val framePtsUs = basePtsUs + (frameIndex * 1024L * 1_000_000L) / sr
            enqueueOrWriteSample(PendingSample(isVideo = false, data = rawAac, ptsUs = framePtsUs, isKeyFrame = true))
            pos += frameLen
            frameIndex++
        }
    }

    private fun enqueueOrWriteSample(sample: PendingSample) {
        if (muxerStarted) {
            writeSampleToMuxer(sample)
        } else {
            if (pendingSamples.size < 400) {
                pendingSamples.add(sample)
            }
        }
    }

    private fun tryStartMuxerAndFlush(forceStart: Boolean = false) {
        if (muxerStarted || isFailed) return
        val videoReady = !sawVideoInPmt || (sps != null && pps != null && videoWidth > 0 && videoHeight > 0)
        val audioReady = !sawAudioInPmt || aacAsc != null
        val waitMore = !forceStart && pendingSamples.size < 180
        if (waitMore && (!videoReady || !audioReady)) return

        val hasV = sps != null && pps != null && videoWidth > 0 && videoHeight > 0
        val hasA = aacAsc != null
        if (!hasV && !hasA) {
            if (forceStart) muxerFailed = true
            return
        }
        // Never start an audio-only MP4 if PMT actually advertised a video track
        if (sawVideoInPmt && !hasV) {
            if (forceStart) muxerFailed = true
            return
        }

        try {
            val m = MediaMuxer(outputMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (hasV) {
                val vFmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, videoWidth, videoHeight).apply {
                    setByteBuffer("csd-0", ByteBuffer.wrap(START_CODE_4 + sps!!))
                    setByteBuffer("csd-1", ByteBuffer.wrap(START_CODE_4 + pps!!))
                }
                outVideoTrack = m.addTrack(vFmt)
            }
            if (hasA) {
                val aFmt = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC,
                    aacSampleRate,
                    aacChannels,
                ).apply {
                    setByteBuffer("csd-0", ByteBuffer.wrap(aacAsc!!))
                }
                outAudioTrack = m.addTrack(aFmt)
            }
            m.start()
            muxer = m
            muxerStarted = true

            val queued = pendingSamples.toList()
            pendingSamples.clear()
            for (s in queued) {
                writeSampleToMuxer(s)
            }
        } catch (_: Throwable) {
            muxerFailed = true
            runCatching { muxer?.release() }
            muxer = null
            runCatching { outputMp4.delete() }
        }
    }

    private fun writeSampleToMuxer(sample: PendingSample) {
        val m = muxer ?: return
        val track = if (sample.isVideo) outVideoTrack else outAudioTrack
        if (track < 0 || sample.data.isEmpty()) return

        var ptsUs = sample.ptsUs
        if (sample.isVideo) {
            if (ptsUs <= lastVideoPtsUs) ptsUs = lastVideoPtsUs + 1_000L
            lastVideoPtsUs = ptsUs
            videoSamplesWritten++
        } else {
            if (ptsUs <= lastAudioPtsUs) ptsUs = lastAudioPtsUs + 1_000L
            lastAudioPtsUs = ptsUs
            audioSamplesWritten++
        }

        try {
            val info = MediaCodec.BufferInfo().apply {
                offset = 0
                size = sample.data.size
                presentationTimeUs = ptsUs
                flags = if (sample.isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            }
            m.writeSampleData(track, ByteBuffer.wrap(sample.data), info)
        } catch (_: Throwable) {
            muxerFailed = true
        }
    }

    companion object {
        private val START_CODE_4 = byteArrayOf(0, 0, 0, 1)
        private val AAC_SAMPLE_RATES = intArrayOf(
            96000, 88200, 64000, 48000, 44100, 32000,
            24000, 22050, 16000, 12000, 11025, 8000, 7350,
        )

        internal fun splitAnnexBNals(data: ByteArray): List<ByteArray> {
            val nals = ArrayList<ByteArray>()
            var i = 0
            var nalStart = -1

            fun emit(end: Int) {
                if (nalStart in 0 until end) {
                    nals.add(data.copyOfRange(nalStart, end))
                }
            }

            while (i + 2 < data.size) {
                if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                    if (i + 3 < data.size && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) {
                        emit(i)
                        i += 4
                        nalStart = i
                        continue
                    } else if (data[i + 2].toInt() == 1) {
                        emit(i)
                        i += 3
                        nalStart = i
                        continue
                    }
                }
                i++
            }
            emit(data.size)
            return nals
        }

        /**
         * Decodes width & height directly from an H.264 SPS NAL unit (without start code).
         */
        internal fun parseH264SpsSize(spsNal: ByteArray): Pair<Int, Int>? {
            if (spsNal.size < 4 || (spsNal[0].toInt() and 0x1F) != 7) return null
            // Strip emulation prevention bytes (00 00 03 -> 00 00)
            val rbsp = ByteArrayOutputStream(spsNal.size)
            var zeros = 0
            for (i in 1 until spsNal.size) {
                val b = spsNal[i].toInt() and 0xFF
                if (zeros >= 2 && b == 3) {
                    zeros = 0
                    continue
                }
                rbsp.write(b)
                zeros = if (b == 0) zeros + 1 else 0
            }
            val reader = BitReader(rbsp.toByteArray())
            return runCatching {
                val profileIdc = reader.readBits(8)
                reader.skipBits(8) // constraint flags
                reader.skipBits(8) // level_idc
                reader.readUE() // seq_parameter_set_id

                var chromaFormatIdc = 1
                var separateColourPlaneFlag = 0
                if (profileIdc in intArrayOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
                    chromaFormatIdc = reader.readUE()
                    if (chromaFormatIdc == 3) separateColourPlaneFlag = reader.readBits(1)
                    reader.readUE() // bit_depth_luma_minus8
                    reader.readUE() // bit_depth_chroma_minus8
                    reader.skipBits(1) // qpprime_y_zero_transform_bypass_flag
                    val seqScalingMatrixPresent = reader.readBits(1)
                    if (seqScalingMatrixPresent == 1) {
                        val count = if (chromaFormatIdc != 3) 8 else 12
                        for (i in 0 until count) {
                            if (reader.readBits(1) == 1) {
                                val size = if (i < 6) 16 else 64
                                var lastScale = 8
                                var nextScale = 8
                                for (j in 0 until size) {
                                    if (nextScale != 0) {
                                        val delta = reader.readSE()
                                        nextScale = (lastScale + delta + 256) % 256
                                    }
                                    lastScale = if (nextScale == 0) lastScale else nextScale
                                }
                            }
                        }
                    }
                }

                reader.readUE() // log2_max_frame_num_minus4
                val picOrderCntType = reader.readUE()
                if (picOrderCntType == 0) {
                    reader.readUE()
                } else if (picOrderCntType == 1) {
                    reader.skipBits(1)
                    reader.readSE()
                    reader.readSE()
                    val numRef = reader.readUE()
                    repeat(numRef) { reader.readSE() }
                }

                reader.readUE() // max_num_ref_frames
                reader.skipBits(1) // gaps_in_frame_num_value_allowed_flag
                val picWidthInMbsMinus1 = reader.readUE()
                val picHeightInMapUnitsMinus1 = reader.readUE()
                val frameMbsOnlyFlag = reader.readBits(1)
                if (frameMbsOnlyFlag == 0) reader.skipBits(1)
                reader.skipBits(1) // direct_8x8_inference_flag

                var cropLeft = 0
                var cropRight = 0
                var cropTop = 0
                var cropBottom = 0
                if (reader.readBits(1) == 1) {
                    cropLeft = reader.readUE()
                    cropRight = reader.readUE()
                    cropTop = reader.readUE()
                    cropBottom = reader.readUE()
                }

                val subW = if (chromaFormatIdc == 1 || chromaFormatIdc == 2) 2 else 1
                val subH = if (chromaFormatIdc == 1) 2 else 1
                val cropUnitX = if (separateColourPlaneFlag == 1 || chromaFormatIdc == 0) 1 else subW
                val cropUnitY = (if (separateColourPlaneFlag == 1 || chromaFormatIdc == 0) 1 else subH) * (2 - frameMbsOnlyFlag)

                val w = ((picWidthInMbsMinus1 + 1) * 16) - (cropLeft + cropRight) * cropUnitX
                val h = ((2 - frameMbsOnlyFlag) * (picHeightInMapUnitsMinus1 + 1) * 16) - (cropTop + cropBottom) * cropUnitY
                if (w in 16..8192 && h in 16..8192) w to h else null
            }.getOrNull()
        }

        private class BitReader(private val data: ByteArray) {
            private var bytePos = 0
            private var bitPos = 0

            fun readBits(n: Int): Int {
                var value = 0
                repeat(n) {
                    if (bytePos >= data.size) return value
                    val bit = (data[bytePos].toInt() ushr (7 - bitPos)) and 1
                    value = (value shl 1) or bit
                    bitPos++
                    if (bitPos == 8) {
                        bitPos = 0
                        bytePos++
                    }
                }
                return value
            }

            fun skipBits(n: Int) {
                val total = bytePos * 8 + bitPos + n
                bytePos = total / 8
                bitPos = total % 8
            }

            fun readUE(): Int {
                var zeros = 0
                while (bytePos < data.size && readBits(1) == 0) {
                    zeros++
                    if (zeros > 30) return 0
                }
                return if (zeros == 0) 0 else ((1 shl zeros) - 1 + readBits(zeros))
            }

            fun readSE(): Int {
                val ue = readUE()
                return if ((ue and 1) == 0) -(ue ushr 1) else (ue + 1) ushr 1
            }
        }
    }
}
