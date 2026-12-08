package com.example.webdav

import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal object WebDavXml {
    private val httpDateFormat = ThreadLocal.withInitial {
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT")
        }
    }

    private val isoDateFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
    }

    fun formatHttpDate(millis: Long): String {
        val safeMillis = if (millis > 0L) millis else System.currentTimeMillis()
        return httpDateFormat.get()!!.format(Date(safeMillis))
    }

    private fun formatIsoDate(millis: Long): String {
        val safeMillis = if (millis > 0L) millis else System.currentTimeMillis()
        return isoDateFormat.get()!!.format(Date(safeMillis))
    }

    fun xmlEscape(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

    fun htmlEscape(value: String): String = xmlEscape(value)

    fun encodeHrefPath(segments: List<String>, isDirectory: Boolean): String {
        if (segments.isEmpty()) return "/"
        val joined = segments.joinToString(separator = "/") { encodePathSegment(it) }
        return if (isDirectory) "/$joined/" else "/$joined"
    }

    private fun encodePathSegment(segment: String): String {
        val bytes = segment.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(bytes.size)
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            val isUnreserved = (c in 'a'.code..'z'.code) ||
                (c in 'A'.code..'Z'.code) ||
                (c in '0'.code..'9'.code) ||
                c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code
            if (isUnreserved) {
                sb.append(c.toChar())
            } else {
                sb.append('%')
                sb.append("0123456789ABCDEF"[c ushr 4])
                sb.append("0123456789ABCDEF"[c and 0x0F])
            }
        }
        return sb.toString()
    }

    fun decodePathSegments(rawPath: String): List<String> {
        val pathOnly = rawPath.substringBefore('?').substringBefore('#')
        if (pathOnly.isEmpty() || pathOnly == "/") return emptyList()
        return pathOnly
            .split('/')
            .filter { it.isNotEmpty() }
            .map { percentDecode(it) }
    }

    fun percentDecode(encoded: String): String {
        if (!encoded.contains('%')) return encoded
        val out = ByteArrayOutputStream(encoded.length)
        var i = 0
        while (i < encoded.length) {
            val ch = encoded[i]
            if (ch == '%' && i + 2 < encoded.length) {
                val hi = encoded[i + 1].digitToIntOrNull(16)
                val lo = encoded[i + 2].digitToIntOrNull(16)
                if (hi != null && lo != null) {
                    out.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            val utf8 = ch.toString().toByteArray(Charsets.UTF_8)
            out.write(utf8)
            i++
        }
        return out.toString(Charsets.UTF_8.name())
    }

    data class PropEntry(
        val segments: List<String>,
        val info: DavNodeInfo,
        val activeLock: DavLock? = null,
    )

    fun buildMultiStatus(entries: List<PropEntry>, propNamesOnly: Boolean): String {
        val sb = StringBuilder(1024)
        sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        sb.append("<D:multistatus xmlns:D=\"DAV:\">\n")
        for (entry in entries) {
            val info = entry.info
            val href = encodeHrefPath(entry.segments, info.isDirectory)
            val displayName = if (entry.segments.isEmpty()) "root" else info.name
            sb.append("  <D:response>\n")
            sb.append("    <D:href>").append(xmlEscape(href)).append("</D:href>\n")
            sb.append("    <D:propstat>\n")
            sb.append("      <D:prop>\n")
            if (propNamesOnly) {
                sb.append("        <D:displayname/>\n")
                sb.append("        <D:resourcetype/>\n")
                sb.append("        <D:getlastmodified/>\n")
                sb.append("        <D:creationdate/>\n")
                if (!info.isDirectory) {
                    sb.append("        <D:getcontentlength/>\n")
                    sb.append("        <D:getcontenttype/>\n")
                    sb.append("        <D:getetag/>\n")
                }
                sb.append("        <D:supportedlock/>\n")
                sb.append("        <D:lockdiscovery/>\n")
            } else {
                sb.append("        <D:displayname>").append(xmlEscape(displayName)).append("</D:displayname>\n")
                if (info.isDirectory) {
                    sb.append("        <D:resourcetype><D:collection/></D:resourcetype>\n")
                    sb.append("        <D:getcontenttype>httpd/unix-directory</D:getcontenttype>\n")
                } else {
                    sb.append("        <D:resourcetype/>\n")
                    sb.append("        <D:getcontentlength>").append(info.size).append("</D:getcontentlength>\n")
                    sb.append("        <D:getcontenttype>").append(xmlEscape(info.mimeType)).append("</D:getcontenttype>\n")
                    sb.append("        <D:getetag>").append(xmlEscape(info.etag)).append("</D:getetag>\n")
                }
                sb.append("        <D:getlastmodified>").append(formatHttpDate(info.lastModifiedMillis)).append("</D:getlastmodified>\n")
                sb.append("        <D:creationdate>").append(formatIsoDate(info.lastModifiedMillis)).append("</D:creationdate>\n")
                sb.append("        <D:supportedlock>\n")
                sb.append("          <D:lockentry>\n")
                sb.append("            <D:lockscope><D:exclusive/></D:lockscope>\n")
                sb.append("            <D:locktype><D:write/></D:locktype>\n")
                sb.append("          </D:lockentry>\n")
                sb.append("        </D:supportedlock>\n")
                if (entry.activeLock != null) {
                    sb.append("        <D:lockdiscovery>\n")
                    appendActiveLock(sb, entry.activeLock)
                    sb.append("        </D:lockdiscovery>\n")
                } else {
                    sb.append("        <D:lockdiscovery/>\n")
                }
            }
            sb.append("      </D:prop>\n")
            sb.append("      <D:status>HTTP/1.1 200 OK</D:status>\n")
            sb.append("    </D:propstat>\n")
            sb.append("  </D:response>\n")
        }
        sb.append("</D:multistatus>\n")
        return sb.toString()
    }

    fun buildPropPatchResponse(segments: List<String>, isDirectory: Boolean): String {
        val href = encodeHrefPath(segments, isDirectory)
        return buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
            append("<D:multistatus xmlns:D=\"DAV:\">\n")
            append("  <D:response>\n")
            append("    <D:href>").append(xmlEscape(href)).append("</D:href>\n")
            append("    <D:propstat>\n")
            append("      <D:prop/>\n")
            append("      <D:status>HTTP/1.1 200 OK</D:status>\n")
            append("    </D:propstat>\n")
            append("  </D:response>\n")
            append("</D:multistatus>\n")
        }
    }

    fun buildLockResponse(lock: DavLock): String {
        return buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
            append("<D:prop xmlns:D=\"DAV:\">\n")
            append("  <D:lockdiscovery>\n")
            appendActiveLock(this, lock)
            append("  </D:lockdiscovery>\n")
            append("</D:prop>\n")
        }
    }

    private fun appendActiveLock(sb: StringBuilder, lock: DavLock) {
        sb.append("          <D:activelock>\n")
        sb.append("            <D:locktype><D:write/></D:locktype>\n")
        sb.append("            <D:lockscope><D:exclusive/></D:lockscope>\n")
        sb.append("            <D:depth>").append(xmlEscape(lock.depth)).append("</D:depth>\n")
        sb.append("            <D:owner><D:href>").append(xmlEscape(lock.owner)).append("</D:href></D:owner>\n")
        sb.append("            <D:timeout>Second-").append(lock.timeoutSeconds).append("</D:timeout>\n")
        sb.append("            <D:locktoken><D:href>").append(xmlEscape(lock.token)).append("</D:href></D:locktoken>\n")
        sb.append("          </D:activelock>\n")
    }

    fun buildHtmlDirectoryPage(
        folderLabel: String,
        currentSegments: List<String>,
        children: List<DavNodeHandle>,
    ): String {
        val currentPath = encodeHrefPath(currentSegments, isDirectory = true)
        val sb = StringBuilder(2048)
        sb.append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
        sb.append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
        sb.append("<title>DAVShare - ").append(htmlEscape(currentPath)).append("</title>")
        sb.append("<style>")
        sb.append("body{font-family:system-ui,-apple-system,sans-serif;max-width:860px;margin:24px auto;padding:0 16px;background:#0b1318;color:#dfe3e6;}")
        sb.append("h1{font-size:1.25rem;margin-bottom:4px;color:#54d7f5;}p.sub{color:#8a9296;margin-top:0;font-size:.9rem;}")
        sb.append("table{width:100%;border-collapse:collapse;margin-top:16px;background:#0f181e;border-radius:12px;overflow:hidden;}")
        sb.append("th,td{padding:11px 14px;text-align:left;border-bottom:1px solid #212c33;}th{color:#8a9296;font-size:.8rem;text-transform:uppercase;}")
        sb.append("a{color:#54d7f5;text-decoration:none;}a:hover{text-decoration:underline;}")
        sb.append(".size{color:#8a9296;font-family:monospace;font-size:.85rem;}")
        sb.append("</style></head><body>")
        sb.append("<h1>DAVShare &middot; ").append(htmlEscape(folderLabel)).append("</h1>")
        sb.append("<p class=\"sub\">Path: ").append(htmlEscape(currentPath)).append(" &mdash; Connect via WebDAV in your file manager for full upload/manage support.</p>")
        sb.append("<table><thead><tr><th>Name</th><th>Size</th></tr></thead><tbody>")
        if (currentSegments.isNotEmpty()) {
            val parentHref = encodeHrefPath(currentSegments.dropLast(1), isDirectory = true)
            sb.append("<tr><td><a href=\"").append(htmlEscape(parentHref)).append("\">.. (Parent Folder)</a></td><td class=\"size\">-</td></tr>")
        }
        for (child in children) {
            val info = child.info
            val childHref = encodeHrefPath(currentSegments + info.name, info.isDirectory)
            val label = if (info.isDirectory) "${info.name}/" else info.name
            val sizeText = if (info.isDirectory) "Folder" else formatByteSize(info.size)
            sb.append("<tr><td><a href=\"").append(htmlEscape(childHref)).append("\">")
            sb.append(htmlEscape(label)).append("</a></td><td class=\"size\">")
            sb.append(htmlEscape(sizeText)).append("</td></tr>")
        }
        sb.append("</tbody></table></body></html>")
        return sb.toString()
    }

    private fun formatByteSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f GB", gb)
    }
}
