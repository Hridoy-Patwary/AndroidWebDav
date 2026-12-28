package com.example.webdav

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.nio.ByteBuffer
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class ProbeStreamOption(
    val id: String,
    val label: String,
    val url: String,
    val type: String, // "hls", "mp4", "file"
    val width: Int? = null,
    val height: Int? = null,
    val bandwidthBps: Long? = null,
    val durationSec: Double? = null,
    val estimatedBytes: Long? = null,
    val contentType: String? = null,
    val referer: String? = null,
    val userAgent: String? = null,
    val encrypted: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("label", label)
        .put("url", url)
        .put("type", type)
        .put("width", width ?: JSONObject.NULL)
        .put("height", height ?: JSONObject.NULL)
        .put("bandwidthBps", bandwidthBps ?: JSONObject.NULL)
        .put("durationSec", durationSec ?: JSONObject.NULL)
        .put("estimatedBytes", estimatedBytes ?: JSONObject.NULL)
        .put("contentType", contentType ?: JSONObject.NULL)
        .put("referer", referer ?: JSONObject.NULL)
        .put("userAgent", userAgent ?: JSONObject.NULL)
        .put("encrypted", encrypted)
}

data class UrlProbeResult(
    val sourceUrl: String,
    val title: String,
    val suggestedFileName: String,
    val sourceType: String, // "file", "hls", "page"
    val usedHeadlessBrowser: Boolean,
    val options: List<ProbeStreamOption>,
) {
    fun toJson(): JSONObject {
        val opts = JSONArray()
        options.forEach { opts.put(it.toJson()) }
        return JSONObject()
            .put("sourceUrl", sourceUrl)
            .put("title", title)
            .put("suggestedFileName", suggestedFileName)
            .put("sourceType", sourceType)
            .put("usedHeadlessBrowser", usedHeadlessBrowser)
            .put("options", opts)
    }
}

data class SniffedPageResult(
    val title: String? = null,
    val streamUrls: List<String> = emptyList(),
    val referer: String? = null,
    val userAgent: String? = null,
)

internal data class HlsMasterVariant(
    val url: String,
    val width: Int? = null,
    val height: Int? = null,
    val bandwidthBps: Long? = null,
    val codecs: String? = null,
    val name: String? = null,
)

internal data class HlsSegment(
    val url: String,
    val durationSec: Double,
    val sequence: Long,
    val byteRangeLength: Long? = null,
    val byteRangeOffset: Long? = null,
    val keyUri: String? = null,
    val keyIvHex: String? = null,
    val mapUri: String? = null,
    val mapByteRangeLength: Long? = null,
    val mapByteRangeOffset: Long? = null,
)

internal data class HlsMediaPlaylist(
    val segments: List<HlsSegment>,
    val initMapUrl: String? = null,
    val initMapByteRange: Pair<Long, Long>? = null,
    val totalDurationSec: Double = 0.0,
    val hasAes128: Boolean = false,
    val unsupportedEncryption: String? = null,
)

internal object HlsParser {
    private val ATTR_REGEX = Regex("""([A-Z0-9\-]+)=("([^"]*)"|[^,]*)""")
    private val MEDIA_URL_REGEX = Regex(
        """https?:\/\/[^\s"'<>\\)]+?(?:\.m3u8|\.mp4|\.m4v|\.webm|\.mov)(?:\?[^\s"'<>\\)]*)?""",
        RegexOption.IGNORE_CASE,
    )
    private val RELATIVE_M3U8_REGEX = Regex(
        """["']((?:/|\.\.?/)[^"'<>\\\s]+?\.m3u8(?:\?[^"'<>\\\s]*)?)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val SRC_ATTR_REGEX = Regex(
        """<(?:source|video)[^>]+src=["']([^"']+)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val IFRAME_SRC_REGEX = Regex(
        """<iframe[^>]+src=["']([^"']+)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val OG_TITLE_REGEX = Regex(
        """<meta[^>]+(?:property|name)=["'](?:og:title|twitter:title)["'][^>]+content=["']([^"']+)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val OG_TITLE_REV_REGEX = Regex(
        """<meta[^>]+content=["']([^"']+)["'][^>]+(?:property|name)=["'](?:og:title|twitter:title)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val HTML_TITLE_REGEX = Regex(
        """<title[^>]*>(.*?)</title>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )

    fun isMasterPlaylist(content: String): Boolean =
        content.contains("#EXT-X-STREAM-INF", ignoreCase = true)

    fun looksLikeHlsUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        val path = lower.substringBefore('?').substringBefore('#')
        return path.endsWith(".m3u8") || lower.contains(".m3u8?") || lower.contains("format=m3u8")
    }

    fun looksLikeDirectMediaUrl(url: String): Boolean {
        val path = url.lowercase(Locale.US).substringBefore('?').substringBefore('#')
        return path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".webm") ||
            path.endsWith(".mov") || path.endsWith(".m4v") || path.endsWith(".avi") ||
            path.endsWith(".mp3") || path.endsWith(".m4a") || path.endsWith(".wav") ||
            path.endsWith(".flac")
    }

    fun resolveUrl(baseUrl: String, ref: String): String {
        val clean = ref.trim()
        if (clean.startsWith("http://", ignoreCase = true) || clean.startsWith("https://", ignoreCase = true)) {
            return clean
        }
        if (clean.startsWith("//")) {
            val scheme = runCatching { URI(baseUrl).scheme }.getOrNull() ?: "https"
            return "$scheme:$clean"
        }
        return runCatching { URI(baseUrl).resolve(clean).toString() }.getOrDefault(clean)
    }

    fun parseAttributes(attrLine: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        for (m in ATTR_REGEX.findAll(attrLine)) {
            val key = m.groupValues[1].uppercase(Locale.US)
            val valRaw = if (m.groupValues[3].isNotEmpty() || m.groupValues[2].startsWith("\"")) {
                m.groupValues[3]
            } else {
                m.groupValues[2]
            }
            map[key] = valRaw.trim()
        }
        return map
    }

    fun parseM3u8Master(content: String, baseUrl: String): List<HlsMasterVariant> {
        val lines = content.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val variants = mutableListOf<HlsMasterVariant>()
        var pendingAttrs: Map<String, String>? = null

        for (line in lines) {
            if (line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) {
                pendingAttrs = parseAttributes(line.substringAfter(':'))
            } else if (line.startsWith("#")) {
                continue
            } else if (pendingAttrs != null) {
                val url = resolveUrl(baseUrl, line)
                val res = pendingAttrs["RESOLUTION"]
                var w: Int? = null
                var h: Int? = null
                if (res != null && res.contains('x', ignoreCase = true)) {
                    val parts = res.lowercase(Locale.US).split('x')
                    w = parts.getOrNull(0)?.trim()?.toIntOrNull()
                    h = parts.getOrNull(1)?.trim()?.toIntOrNull()
                }
                val bw = pendingAttrs["BANDWIDTH"]?.toLongOrNull()
                    ?: pendingAttrs["AVERAGE-BANDWIDTH"]?.toLongOrNull()
                variants.add(
                    HlsMasterVariant(
                        url = url,
                        width = w,
                        height = h,
                        bandwidthBps = bw,
                        codecs = pendingAttrs["CODECS"],
                        name = pendingAttrs["NAME"],
                    ),
                )
                pendingAttrs = null
            }
        }

        // Deduplicate by URL and sort highest quality first
        return variants
            .distinctBy { it.url }
            .sortedWith(
                compareByDescending<HlsMasterVariant> { (it.height ?: 0) * 10000 + (it.width ?: 0) }
                    .thenByDescending { it.bandwidthBps ?: 0L },
            )
    }

    fun parseM3u8Media(content: String, baseUrl: String): HlsMediaPlaylist {
        val lines = content.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val segments = mutableListOf<HlsSegment>()
        var mediaSeq = 0L
        var pendingDur = 0.0
        var hasExtInf = false
        var currentKeyUri: String? = null
        var currentKeyIv: String? = null
        var hasAes128 = false
        var unsupportedEnc: String? = null
        var initMapUrl: String? = null
        var initMapRange: Pair<Long, Long>? = null
        var currentMapUri: String? = null
        var currentMapRange: Pair<Long, Long>? = null
        var pendingByteRange: Pair<Long, Long>? = null
        var lastByteRangeEnd = 0L
        var totalDuration = 0.0

        for (line in lines) {
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:", ignoreCase = true) -> {
                    mediaSeq = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                }
                line.startsWith("#EXT-X-KEY:", ignoreCase = true) -> {
                    val attrs = parseAttributes(line.substringAfter(':'))
                    val method = attrs["METHOD"]?.uppercase(Locale.US) ?: "NONE"
                    when (method) {
                        "NONE" -> {
                            currentKeyUri = null
                            currentKeyIv = null
                        }
                        "AES-128" -> {
                            hasAes128 = true
                            val rawUri = attrs["URI"]
                            currentKeyUri = rawUri?.takeIf { it.isNotBlank() }?.let { resolveUrl(baseUrl, it) }
                            currentKeyIv = attrs["IV"]?.trim()
                        }
                        else -> {
                            unsupportedEnc = method
                            currentKeyUri = null
                            currentKeyIv = null
                        }
                    }
                }
                line.startsWith("#EXT-X-MAP:", ignoreCase = true) -> {
                    val attrs = parseAttributes(line.substringAfter(':'))
                    val uri = attrs["URI"]?.takeIf { it.isNotBlank() }?.let { resolveUrl(baseUrl, it) }
                    val range = attrs["BYTERANGE"]?.let { parseByteRangeSpec(it, 0L) }
                    if (uri != null) {
                        currentMapUri = uri
                        currentMapRange = range
                        if (initMapUrl == null) {
                            initMapUrl = uri
                            initMapRange = range
                        }
                    }
                }
                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    pendingDur = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                    hasExtInf = true
                }
                line.startsWith("#EXT-X-BYTERANGE:", ignoreCase = true) -> {
                    val parsed = parseByteRangeSpec(line.substringAfter(':').trim(), lastByteRangeEnd)
                    if (parsed != null) {
                        pendingByteRange = parsed
                        lastByteRangeEnd = parsed.second + parsed.first
                    }
                }
                line.startsWith("#") -> {
                    // ignore other tags
                }
                hasExtInf -> {
                    val segUrl = resolveUrl(baseUrl, line)
                    segments.add(
                        HlsSegment(
                            url = segUrl,
                            durationSec = pendingDur,
                            sequence = mediaSeq + segments.size,
                            byteRangeLength = pendingByteRange?.first,
                            byteRangeOffset = pendingByteRange?.second,
                            keyUri = currentKeyUri,
                            keyIvHex = currentKeyIv,
                            mapUri = currentMapUri,
                            mapByteRangeLength = currentMapRange?.first,
                            mapByteRangeOffset = currentMapRange?.second,
                        ),
                    )
                    totalDuration += pendingDur
                    pendingDur = 0.0
                    hasExtInf = false
                    pendingByteRange = null
                }
            }
        }

        return HlsMediaPlaylist(
            segments = segments,
            initMapUrl = initMapUrl,
            initMapByteRange = initMapRange,
            totalDurationSec = totalDuration,
            hasAes128 = hasAes128,
            unsupportedEncryption = unsupportedEnc,
        )
    }

    private fun parseByteRangeSpec(raw: String, fallbackOffset: Long): Pair<Long, Long>? {
        val parts = raw.trim().split('@')
        val len = parts.getOrNull(0)?.toLongOrNull() ?: return null
        val offset = parts.getOrNull(1)?.toLongOrNull() ?: fallbackOffset
        return len to offset
    }

    fun extractTitleFromHtml(html: String): String? {
        val raw = OG_TITLE_REGEX.find(html)?.groupValues?.getOrNull(1)
            ?: OG_TITLE_REV_REGEX.find(html)?.groupValues?.getOrNull(1)
            ?: HTML_TITLE_REGEX.find(html)?.groupValues?.getOrNull(1)
            ?: return null
        val decoded = decodeHtmlEntities(raw)
            .replace(Regex("\\s+"), " ")
            .trim()
        return decoded.takeIf { it.isNotEmpty() }?.take(140)
    }

    fun extractMediaUrlsFromHtml(html: String, baseUrl: String): List<String> {
        // Unescape common JSON-escaped slashes so regex catches URLs inside script blocks
        val normalized = html
            .replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("&amp;", "&")
        val found = LinkedHashSet<String>()

        for (m in MEDIA_URL_REGEX.findAll(normalized)) {
            val u = m.value.trimEnd('.', ',', ';', '\\')
            if (!isNoiseMediaUrl(u)) found.add(u)
        }
        for (m in RELATIVE_M3U8_REGEX.findAll(normalized)) {
            val rel = m.groupValues[1]
            val resolved = resolveUrl(baseUrl, rel)
            if (!isNoiseMediaUrl(resolved)) found.add(resolved)
        }
        for (m in SRC_ATTR_REGEX.findAll(normalized)) {
            val src = m.groupValues[1].trim()
            if (src.isEmpty() || src.startsWith("data:") || src.startsWith("blob:")) continue
            val resolved = resolveUrl(baseUrl, src)
            if (looksLikeHlsUrl(resolved) || looksLikeDirectMediaUrl(resolved)) {
                if (!isNoiseMediaUrl(resolved)) found.add(resolved)
            }
        }

        return found
            .sortedBy { if (looksLikeHlsUrl(it)) 0 else 1 }
            .take(12)
    }

    fun extractIframeUrlsFromHtml(html: String, baseUrl: String): List<String> {
        val found = LinkedHashSet<String>()
        for (m in IFRAME_SRC_REGEX.findAll(html)) {
            val src = m.groupValues[1].trim()
            if (src.isEmpty() || src.startsWith("about:") || src.startsWith("javascript:")) continue
            val lower = src.lowercase(Locale.US)
            if (lower.contains("ads") || lower.contains("doubleclick") || lower.contains("analytics") ||
                lower.contains("facebook.com/plugins") || lower.contains("recaptcha")
            ) continue
            found.add(resolveUrl(baseUrl, src))
        }
        return found.take(3)
    }

    internal fun looksLikePreviewVideoUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        val path = lower.substringBefore('?').substringBefore('#')
        return path.contains("/preview") ||
            path.contains("_preview") ||
            path.contains("-preview") ||
            path.contains("preview.") ||
            path.contains("/thumb") ||
            path.contains("thumbnail") ||
            path.contains("teaser") ||
            path.contains("storyboard") ||
            path.contains("sprite") ||
            path.contains("preroll") ||
            path.contains("midroll") ||
            path.contains("hover_") ||
            path.contains("hover-")
    }

    internal fun isMasterPlaylistUrlHint(url: String): Boolean {
        val lower = url.lowercase(Locale.US).substringBefore('?')
        return lower.contains("master") || lower.contains("playlist") || lower.contains("index.m3u8")
    }

    private fun isNoiseMediaUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        return lower.contains("doubleclick") ||
            lower.contains("googlesyndication") ||
            lower.contains("preview_ad") ||
            (lower.contains("vast") && lower.contains("ad"))
    }

    fun formatResolutionLabel(width: Int?, height: Int?, bandwidthBps: Long?): String {
        val parts = mutableListOf<String>()
        val resLabel = when {
            height != null && height > 0 -> {
                val h = height
                when {
                    h >= 2100 -> "4K (${wOrH(width, h)})"
                    h >= 1400 -> "1440p"
                    h >= 1050 -> "1080p"
                    h >= 700 -> "720p"
                    h >= 460 -> "480p"
                    h >= 340 -> "360p"
                    h >= 220 -> "240p"
                    else -> "${h}p"
                }
            }
            width != null && width > 0 -> "${width}w"
            else -> "HLS Stream"
        }
        parts.add(resLabel)
        if (width != null && height != null && width > 0 && height > 0 && !resLabel.contains('×')) {
            parts.add("${width}×${height}")
        }
        if (bandwidthBps != null && bandwidthBps > 0L) {
            val mbps = bandwidthBps.toDouble() / 1_000_000.0
            if (mbps >= 1.0) {
                parts.add(String.format(Locale.US, "%.1f Mbps", mbps))
            } else {
                parts.add("${bandwidthBps / 1000L} kbps")
            }
        }
        return parts.joinToString(" · ")
    }

    private fun wOrH(width: Int?, height: Int): String =
        if (width != null && width > 0) "${width}×${height}" else "${height}p"

    fun sanitizeTitleForFileName(title: String, ext: String = "mp4"): String {
        val decoded = decodeHtmlEntities(title)
        val cleaned = decoded
            .replace(Regex("&[a-zA-Z0-9#]{1,16};"), " ")
            .replace(Regex("[/\\\\\\r\\n\\t:*?\"<>|;]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trim('.')
            .take(120)
        val base = cleaned.ifEmpty { "video_${System.currentTimeMillis()}" }
        val cleanExt = ext.trimStart('.').lowercase(Locale.US).ifEmpty { "mp4" }
        return if (base.lowercase(Locale.US).endsWith(".$cleanExt")) base else "$base.$cleanExt"
    }

    internal fun decodeHtmlEntities(raw: String): String = raw
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&#39;", "'")
        .replace("&#x27;", "'")
        .replace("&nbsp;", " ")
        .replace("&ndash;", "-")
        .replace("&mdash;", "-")
        .replace("&hellip;", "...")
        .replace("&rsquo;", "'")
        .replace("&lsquo;", "'")
        .replace("&rdquo;", "\"")
        .replace("&ldquo;", "\"")
        .replace("&copy;", "")
        .replace("&reg;", "")
        .replace("&trade;", "")
        .replace("&times;", "x")
        .replace("&middot;", " ")
        .replace(Regex("&#x([0-9a-fA-F]+);")) { m ->
            val code = m.groupValues[1].toIntOrNull(16)
            if (code != null && code in 32..65535) code.toChar().toString() else ""
        }
        .replace(Regex("&#(\\d+);")) { m ->
            val code = m.groupValues[1].toIntOrNull()
            if (code != null && code in 32..65535) code.toChar().toString() else ""
        }
        .replace(Regex("&[a-zA-Z]{2,12};"), "")

    fun decryptAes128Segment(
        data: ByteArray,
        keyBytes: ByteArray,
        ivHex: String?,
        mediaSequence: Long,
    ): ByteArray {
        val ivBytes = ByteArray(16)
        if (!ivHex.isNullOrBlank()) {
            val hex = ivHex.removePrefix("0x").removePrefix("0X").padStart(32, '0').takeLast(32)
            for (i in 0 until 16) {
                ivBytes[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        } else {
            // Default IV per HLS spec: big-endian media sequence number
            var seq = mediaSequence
            for (i in 15 downTo 8) {
                ivBytes[i] = (seq and 0xFF).toByte()
                seq = seq ushr 8
            }
        }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
        return cipher.doFinal(data)
    }

    /**
     * Remuxes an MPEG-TS file into a standard MP4 container without re-encoding.
     * Returns true when the output file was created and contains playable media.
     */
    fun remuxTsToMp4(tsFile: File, mp4File: File): Boolean {
        if (!tsFile.exists() || tsFile.length() == 0L) return false
        var extractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var started = false
        return try {
            extractor = MediaExtractor().apply {
                setDataSource(tsFile.absolutePath)
            }
            muxer = MediaMuxer(mp4File.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val trackMap = LinkedHashMap<Int, Int>()
            var maxInputSize = 512 * 1024
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME)?.lowercase(Locale.US).orEmpty()
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    extractor.selectTrack(i)
                    val outIdx = muxer.addTrack(fmt)
                    trackMap[i] = outIdx
                    if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        maxInputSize = maxOf(maxInputSize, fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                    }
                }
            }
            if (trackMap.isEmpty()) return false

            muxer.start()
            started = true
            val buffer = ByteBuffer.allocateDirect(maxInputSize.coerceIn(64 * 1024, 4 * 1024 * 1024))
            val info = MediaCodec.BufferInfo()
            val lastPtsByTrack = HashMap<Int, Long>()

            while (true) {
                info.offset = 0
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break
                val trackIdx = extractor.sampleTrackIndex
                val outTrack = trackMap[trackIdx]
                if (outTrack != null) {
                    var pts = extractor.sampleTime
                    val prevPts = lastPtsByTrack[outTrack]
                    if (pts < 0L) pts = (prevPts ?: 0L)
                    if (prevPts != null && pts < prevPts) pts = prevPts + 1L
                    lastPtsByTrack[outTrack] = pts

                    info.size = sampleSize
                    info.presentationTimeUs = pts
                    info.flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else {
                        0
                    }
                    muxer.writeSampleData(outTrack, buffer, info)
                }
                extractor.advance()
            }
            mp4File.exists() && mp4File.length() > 1024L
        } catch (_: Throwable) {
            runCatching { mp4File.delete() }
            false
        } finally {
            if (started) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { extractor?.release() }
        }
    }
}
