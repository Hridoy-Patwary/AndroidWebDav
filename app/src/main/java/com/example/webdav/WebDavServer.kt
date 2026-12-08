package com.example.webdav

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class DavLock(
    val token: String,
    val path: String,
    val owner: String,
    val depth: String,
    val timeoutSeconds: Long,
    val expiresAtMillis: Long,
)

data class DavActivityEvent(
    val id: Long,
    val timestampMillis: Long,
    val method: String,
    val path: String,
    val statusCode: Int,
    val clientIp: String,
)

class WebDavServer(
    private val port: Int,
    private val storage: DavStorage,
    private val readOnly: Boolean,
    private val onActivity: (DavActivityEvent) -> Unit,
    private val onRequestCountChanged: (Long) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private val locks = ConcurrentHashMap<String, DavLock>()
    private val eventIds = AtomicLong(0L)
    private val requestCounter = AtomicLong(0L)

    @Volatile
    var isRunning: Boolean = false
        private set

    val actualPort: Int
        get() = serverSocket?.localPort ?: port

    fun start() {
        if (isRunning) return
        val socket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), port))
        }
        serverSocket = socket
        isRunning = true

        acceptJob = scope.launch {
            while (isActive && isRunning) {
                try {
                    val client = socket.accept()
                    launch { handleClient(client) }
                } catch (_: IOException) {
                    if (!isRunning) break
                }
            }
        }
    }

    fun stop() {
        isRunning = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptJob?.cancel()
        scope.cancel()
        locks.clear()
    }

    private fun handleClient(socket: Socket) {
        val clientIp = socket.inetAddress?.hostAddress ?: "unknown"
        socket.use { sock ->
            sock.soTimeout = 30_000
            val input = BufferedInputStream(sock.getInputStream(), 32 * 1024)
            val output = BufferedOutputStream(sock.getOutputStream(), 32 * 1024)

            while (isRunning) {
                val request = try {
                    readHttpRequest(input) ?: break
                } catch (_: SocketTimeoutException) {
                    break
                } catch (_: IOException) {
                    break
                }

                val keepAliveHeader = request.headers["connection"]?.lowercase(Locale.US)
                val shouldClose = if (request.version == "HTTP/1.0") {
                    keepAliveHeader != "keep-alive"
                } else {
                    keepAliveHeader == "close"
                }

                val statusCode = try {
                    dispatchRequest(request, input, output, shouldClose)
                } catch (_: IOException) {
                    break
                } catch (_: Throwable) {
                    runCatching {
                        sendSimpleResponse(output, 500, "Internal Server Error", "Internal error", close = true)
                    }
                    break
                }

                val count = requestCounter.incrementAndGet()
                onRequestCountChanged(count)
                onActivity(
                    DavActivityEvent(
                        id = eventIds.incrementAndGet(),
                        timestampMillis = System.currentTimeMillis(),
                        method = request.method,
                        path = request.rawTarget,
                        statusCode = statusCode,
                        clientIp = clientIp,
                    )
                )

                if (shouldClose || statusCode >= 500) {
                    break
                }
            }
        }
    }

    private data class HttpRequest(
        val method: String,
        val rawTarget: String,
        val version: String,
        val headers: Map<String, String>,
    )

    private fun readHttpRequest(input: BufferedInputStream): HttpRequest? {
        val requestLine = readLineCrlf(input) ?: return null
        if (requestLine.isBlank()) return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) return null

        val method = parts[0].uppercase(Locale.US)
        val rawTarget = parts[1]
        val version = if (parts.size >= 3) parts[2].uppercase(Locale.US) else "HTTP/1.1"

        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readLineCrlf(input) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim().lowercase(Locale.US)
                val value = line.substring(colon + 1).trim()
                headers[key] = value
            }
        }
        return HttpRequest(method, rawTarget, version, headers)
    }

    private fun readLineCrlf(input: InputStream): String? {
        val sb = StringBuilder(128)
        var gotAny = false
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (gotAny) sb.toString() else null
            }
            gotAny = true
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return sb.toString()
            }
            sb.append(b.toChar())
            if (sb.length > 16 * 1024) {
                throw IOException("Header line too long")
            }
        }
    }

    private fun dispatchRequest(
        req: HttpRequest,
        input: BufferedInputStream,
        output: BufferedOutputStream,
        close: Boolean,
    ): Int {
        val expect = req.headers["expect"]?.lowercase(Locale.US)
        if (expect == "100-continue" && req.method != "PUT") {
            output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII))
            output.flush()
        }

        val targetPath = extractTargetPath(req.rawTarget)
        val segments = WebDavXml.decodePathSegments(targetPath)

        return when (req.method) {
            "OPTIONS" -> {
                drainRequestBody(req.headers, input)
                handleOptions(output, close)
            }
            "HEAD", "GET" -> {
                drainRequestBody(req.headers, input)
                handleGetOrHead(req, segments, output, headOnly = req.method == "HEAD", close = close)
            }
            "PROPFIND" -> {
                drainRequestBody(req.headers, input)
                handlePropFind(req, segments, output, close)
            }
            "PROPPATCH" -> {
                drainRequestBody(req.headers, input)
                handlePropPatch(segments, output, close)
            }
            "PUT" -> handlePut(req, segments, input, output, close)
            "MKCOL" -> {
                drainRequestBody(req.headers, input)
                handleMkcol(segments, output, close)
            }
            "DELETE" -> {
                drainRequestBody(req.headers, input)
                handleDelete(segments, output, close)
            }
            "COPY" -> {
                drainRequestBody(req.headers, input)
                handleCopyOrMove(req, segments, isMove = false, output, close)
            }
            "MOVE" -> {
                drainRequestBody(req.headers, input)
                handleCopyOrMove(req, segments, isMove = true, output, close)
            }
            "LOCK" -> {
                drainRequestBody(req.headers, input)
                handleLock(req, targetPath, output, close)
            }
            "UNLOCK" -> {
                drainRequestBody(req.headers, input)
                handleUnlock(req, output, close)
            }
            else -> {
                drainRequestBody(req.headers, input)
                sendSimpleResponse(output, 405, "Method Not Allowed", "Method not allowed", close)
            }
        }
    }

    private fun extractTargetPath(rawTarget: String): String {
        if (rawTarget.startsWith("/")) return rawTarget
        return runCatching {
            val uri = URI(rawTarget)
            uri.rawPath ?: "/"
        }.getOrDefault("/")
    }

    private fun handleOptions(output: OutputStream, close: Boolean): Int {
        val headers = mapOf(
            "DAV" to "1, 2",
            "Allow" to "OPTIONS, GET, HEAD, PUT, DELETE, PROPFIND, PROPPATCH, MKCOL, COPY, MOVE, LOCK, UNLOCK",
            "MS-Author-Via" to "DAV",
            "Accept-Ranges" to "bytes",
        )
        sendHeaders(output, 200, "OK", headers, contentLength = 0, close = close)
        output.flush()
        return 200
    }

    private fun handleGetOrHead(
        req: HttpRequest,
        segments: List<String>,
        output: OutputStream,
        headOnly: Boolean,
        close: Boolean,
    ): Int {
        val node = storage.resolve(segments)
            ?: return sendSimpleResponse(output, 404, "Not Found", "Not found", close, headOnly)
        val info = node.info

        if (info.isDirectory) {
            val children = node.listChildren()
            val html = WebDavXml.buildHtmlDirectoryPage(storage.displayName, segments, children)
            val bytes = html.toByteArray(Charsets.UTF_8)
            val headers = mapOf(
                "Content-Type" to "text/html; charset=utf-8",
                "Cache-Control" to "no-cache",
            )
            sendHeaders(output, 200, "OK", headers, bytes.size.toLong(), close)
            if (!headOnly) {
                output.write(bytes)
            }
            output.flush()
            return 200
        }

        val totalSize = info.size
        val rangeHeader = req.headers["range"]
        var start = 0L
        var end = if (totalSize > 0) totalSize - 1 else -1L
        var isPartial = false

        if (rangeHeader != null && rangeHeader.startsWith("bytes=", ignoreCase = true) && totalSize > 0) {
            val spec = rangeHeader.substringAfter('=').substringBefore(',').trim()
            val parsed = parseByteRange(spec, totalSize)
            if (parsed == null) {
                val headers = mapOf("Content-Range" to "bytes */$totalSize")
                sendHeaders(output, 416, "Range Not Satisfiable", headers, 0, close)
                output.flush()
                return 416
            }
            start = parsed.first
            end = parsed.second
            isPartial = true
        }

        val contentLength = if (totalSize == 0L) 0L else (end - start + 1)
        val extraHeaders = LinkedHashMap<String, String>().apply {
            put("Content-Type", info.mimeType)
            put("Accept-Ranges", "bytes")
            put("Last-Modified", WebDavXml.formatHttpDate(info.lastModifiedMillis))
            put("ETag", info.etag)
            if (isPartial) {
                put("Content-Range", "bytes $start-$end/$totalSize")
            }
        }

        val status = if (isPartial) 206 else 200
        val reason = if (isPartial) "Partial Content" else "OK"

        if (headOnly || contentLength == 0L) {
            sendHeaders(output, status, reason, extraHeaders, contentLength, close)
            output.flush()
            return status
        }

        val stream = node.openInputStream()
            ?: return sendSimpleResponse(output, 500, "Internal Server Error", "Cannot open file", close, headOnly)

        stream.use { inp ->
            if (start > 0) {
                skipFully(inp, start)
            }
            sendHeaders(output, status, reason, extraHeaders, contentLength, close)
            val buffer = ByteArray(64 * 1024)
            var remaining = contentLength
            while (remaining > 0) {
                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                val read = inp.read(buffer, 0, toRead)
                if (read == -1) break
                output.write(buffer, 0, read)
                remaining -= read
            }
            output.flush()
        }
        return status
    }

    private fun handlePropFind(
        req: HttpRequest,
        segments: List<String>,
        output: OutputStream,
        close: Boolean,
    ): Int {
        val node = storage.resolve(segments)
            ?: return sendSimpleResponse(output, 404, "Not Found", "Not found", close)

        val depthHeader = req.headers["depth"]?.lowercase(Locale.US) ?: "1"
        val maxDepth = when (depthHeader) {
            "0" -> 0
            "1" -> 1
            "infinity" -> 4
            else -> 1
        }

        val entries = mutableListOf<WebDavXml.PropEntry>()
        collectPropEntries(node, segments, maxDepth, currentDepth = 0, out = entries)

        val xml = WebDavXml.buildMultiStatus(entries, propNamesOnly = false)
        val bytes = xml.toByteArray(Charsets.UTF_8)
        val headers = mapOf(
            "Content-Type" to "application/xml; charset=utf-8",
            "DAV" to "1, 2",
        )
        sendHeaders(output, 207, "Multi-Status", headers, bytes.size.toLong(), close)
        output.write(bytes)
        output.flush()
        return 207
    }

    private fun collectPropEntries(
        node: DavNodeHandle,
        segments: List<String>,
        maxDepth: Int,
        currentDepth: Int,
        out: MutableList<WebDavXml.PropEntry>,
    ) {
        val path = WebDavXml.encodeHrefPath(segments, node.info.isDirectory)
        val lock = findActiveLock(path)
        out.add(WebDavXml.PropEntry(segments, node.info, lock))

        if (node.info.isDirectory && currentDepth < maxDepth) {
            for (child in node.listChildren()) {
                collectPropEntries(
                    node = child,
                    segments = segments + child.info.name,
                    maxDepth = maxDepth,
                    currentDepth = currentDepth + 1,
                    out = out,
                )
            }
        }
    }

    private fun handlePropPatch(
        segments: List<String>,
        output: OutputStream,
        close: Boolean,
    ): Int {
        if (readOnly) {
            return sendSimpleResponse(output, 403, "Forbidden", "Server is read-only", close)
        }
        val node = storage.resolve(segments)
            ?: return sendSimpleResponse(output, 404, "Not Found", "Not found", close)
        val xml = WebDavXml.buildPropPatchResponse(segments, node.info.isDirectory)
        val bytes = xml.toByteArray(Charsets.UTF_8)
        sendHeaders(
            output,
            207,
            "Multi-Status",
            mapOf("Content-Type" to "application/xml; charset=utf-8"),
            bytes.size.toLong(),
            close,
        )
        output.write(bytes)
        output.flush()
        return 207
    }

    private fun handlePut(
        req: HttpRequest,
        segments: List<String>,
        input: BufferedInputStream,
        output: OutputStream,
        close: Boolean,
    ): Int {
        val isChunked = req.headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
        val contentLength = req.headers["content-length"]?.toLongOrNull() ?: 0L

        if (readOnly) {
            if (req.headers["expect"]?.equals("100-continue", ignoreCase = true) != true) {
                drainRequestBody(req.headers, input)
            }
            return sendSimpleResponse(output, 403, "Forbidden", "Server is read-only", close)
        }

        val (parent, name) = storage.resolveParentAndName(segments) ?: run {
            if (req.headers["expect"]?.equals("100-continue", ignoreCase = true) != true) {
                drainRequestBody(req.headers, input)
            }
            return sendSimpleResponse(output, 409, "Conflict", "Parent directory not found", close)
        }

        val existing = storage.resolve(segments)
        if (existing != null && existing.info.isDirectory) {
            if (req.headers["expect"]?.equals("100-continue", ignoreCase = true) != true) {
                drainRequestBody(req.headers, input)
            }
            return sendSimpleResponse(output, 409, "Conflict", "Cannot overwrite directory with file", close)
        }

        val targetHandle = existing ?: parent.createFile(name, guessMimeType(name, false))
        if (targetHandle == null) {
            if (req.headers["expect"]?.equals("100-continue", ignoreCase = true) != true) {
                drainRequestBody(req.headers, input)
            }
            return sendSimpleResponse(output, 500, "Internal Server Error", "Unable to create file", close)
        }

        if (req.headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
            output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII))
            output.flush()
        }

        val outStream = targetHandle.openOutputStream()
            ?: return sendSimpleResponse(output, 500, "Internal Server Error", "Unable to write file", close)

        outStream.use { fileOut ->
            if (isChunked) {
                copyChunkedBody(input, fileOut)
            } else if (contentLength > 0) {
                copyFixedBody(input, fileOut, contentLength)
            }
        }

        val status = if (existing == null) 201 else 204
        val reason = if (existing == null) "Created" else "No Content"
        sendHeaders(output, status, reason, emptyMap(), 0, close)
        output.flush()
        return status
    }

    private fun handleMkcol(segments: List<String>, output: OutputStream, close: Boolean): Int {
        if (readOnly) {
            return sendSimpleResponse(output, 403, "Forbidden", "Server is read-only", close)
        }
        if (segments.isEmpty() || storage.resolve(segments) != null) {
            return sendSimpleResponse(output, 405, "Method Not Allowed", "Already exists", close)
        }
        val (parent, name) = storage.resolveParentAndName(segments)
            ?: return sendSimpleResponse(output, 409, "Conflict", "Parent directory missing", close)
        return if (parent.createDirectory(name) != null) {
            sendHeaders(output, 201, "Created", emptyMap(), 0, close)
            output.flush()
            201
        } else {
            sendSimpleResponse(output, 500, "Internal Server Error", "Failed to create folder", close)
        }
    }

    private fun handleDelete(segments: List<String>, output: OutputStream, close: Boolean): Int {
        if (readOnly) {
            return sendSimpleResponse(output, 403, "Forbidden", "Server is read-only", close)
        }
        if (segments.isEmpty()) {
            return sendSimpleResponse(output, 403, "Forbidden", "Cannot delete root folder", close)
        }
        val node = storage.resolve(segments)
            ?: return sendSimpleResponse(output, 404, "Not Found", "Not found", close)
        return if (node.deleteRecursively()) {
            sendHeaders(output, 204, "No Content", emptyMap(), 0, close)
            output.flush()
            204
        } else {
            sendSimpleResponse(output, 500, "Internal Server Error", "Delete failed", close)
        }
    }

    private fun handleCopyOrMove(
        req: HttpRequest,
        segments: List<String>,
        isMove: Boolean,
        output: OutputStream,
        close: Boolean,
    ): Int {
        if (readOnly) {
            return sendSimpleResponse(output, 403, "Forbidden", "Server is read-only", close)
        }
        if (segments.isEmpty()) {
            return sendSimpleResponse(output, 403, "Forbidden", "Cannot move or copy root", close)
        }
        val destHeader = req.headers["destination"]
            ?: return sendSimpleResponse(output, 400, "Bad Request", "Missing Destination header", close)
        val destPath = extractTargetPath(destHeader)
        val destSegments = WebDavXml.decodePathSegments(destPath)
        val source = storage.resolve(segments)
            ?: return sendSimpleResponse(output, 404, "Not Found", "Source not found", close)
        val (destParent, destName) = storage.resolveParentAndName(destSegments)
            ?: return sendSimpleResponse(output, 409, "Conflict", "Destination parent missing", close)

        val overwrite = req.headers["overwrite"]?.uppercase(Locale.US) != "F"
        val destExisting = storage.resolve(destSegments)
        if (destExisting != null && !overwrite) {
            return sendSimpleResponse(output, 412, "Precondition Failed", "Destination exists", close)
        }

        val ok = if (isMove) {
            source.moveTo(destParent, destName, overwrite)
        } else {
            source.copyTo(destParent, destName, overwrite)
        }
        if (!ok) {
            return sendSimpleResponse(output, 500, "Internal Server Error", "Operation failed", close)
        }
        val status = if (destExisting == null) 201 else 204
        val reason = if (destExisting == null) "Created" else "No Content"
        sendHeaders(output, status, reason, emptyMap(), 0, close)
        output.flush()
        return status
    }

    private fun handleLock(
        req: HttpRequest,
        targetPath: String,
        output: OutputStream,
        close: Boolean,
    ): Int {
        if (readOnly) {
            return sendSimpleResponse(output, 403, "Forbidden", "Server is read-only", close)
        }
        val token = "urn:uuid:${UUID.randomUUID()}"
        val depth = req.headers["depth"] ?: "infinity"
        val timeoutSeconds = 3600L
        val lock = DavLock(
            token = token,
            path = targetPath,
            owner = "webdav-client",
            depth = depth,
            timeoutSeconds = timeoutSeconds,
            expiresAtMillis = System.currentTimeMillis() + timeoutSeconds * 1000L,
        )
        locks[token] = lock
        val xml = WebDavXml.buildLockResponse(lock)
        val bytes = xml.toByteArray(Charsets.UTF_8)
        val headers = mapOf(
            "Content-Type" to "application/xml; charset=utf-8",
            "Lock-Token" to "<$token>",
        )
        sendHeaders(output, 200, "OK", headers, bytes.size.toLong(), close)
        output.write(bytes)
        output.flush()
        return 200
    }

    private fun handleUnlock(req: HttpRequest, output: OutputStream, close: Boolean): Int {
        val rawToken = req.headers["lock-token"]?.trim()?.removePrefix("<")?.removeSuffix(">")
        if (rawToken != null) {
            locks.remove(rawToken)
        }
        sendHeaders(output, 204, "No Content", emptyMap(), 0, close)
        output.flush()
        return 204
    }

    private fun findActiveLock(path: String): DavLock? {
        val now = System.currentTimeMillis()
        locks.entries.removeIf { it.value.expiresAtMillis < now }
        return locks.values.firstOrNull { it.path == path }
    }

    private fun drainRequestBody(headers: Map<String, String>, input: BufferedInputStream) {
        val isChunked = headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
        if (isChunked) {
            copyChunkedBody(input, nullOutputStream())
            return
        }
        val length = headers["content-length"]?.toLongOrNull() ?: 0L
        if (length > 0) {
            skipFully(input, length)
        }
    }

    private fun copyFixedBody(input: InputStream, output: OutputStream, length: Long) {
        val buffer = ByteArray(64 * 1024)
        var remaining = length
        while (remaining > 0) {
            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
            val read = input.read(buffer, 0, toRead)
            if (read == -1) throw EOFException("Unexpected end of request body")
            output.write(buffer, 0, read)
            remaining -= read
        }
    }

    private fun copyChunkedBody(input: BufferedInputStream, output: OutputStream) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val sizeLine = readLineCrlf(input) ?: throw EOFException("Unexpected EOF in chunked body")
            val chunkSize = sizeLine.substringBefore(';').trim().toIntOrNull(16)
                ?: throw IOException("Invalid chunk size: $sizeLine")
            if (chunkSize == 0) {
                while (true) {
                    val trailer = readLineCrlf(input) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            var remaining = chunkSize
            while (remaining > 0) {
                val read = input.read(buffer, 0, minOf(buffer.size, remaining))
                if (read == -1) throw EOFException("Unexpected EOF in chunk data")
                output.write(buffer, 0, read)
                remaining -= read
            }
            readLineCrlf(input) // Trailing CRLF after chunk payload
        }
    }

    private fun skipFully(input: InputStream, bytesToSkip: Long) {
        val buffer = ByteArray(16 * 1024)
        var remaining = bytesToSkip
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read == -1) break
            remaining -= read
        }
    }

    private fun parseByteRange(spec: String, totalSize: Long): Pair<Long, Long>? {
        val dash = spec.indexOf('-')
        if (dash == -1) return null
        val startStr = spec.substring(0, dash).trim()
        val endStr = spec.substring(dash + 1).trim()
        return if (startStr.isEmpty()) {
            val suffix = endStr.toLongOrNull() ?: return null
            if (suffix <= 0) return null
            val start = (totalSize - suffix).coerceAtLeast(0L)
            start to (totalSize - 1)
        } else {
            val start = startStr.toLongOrNull() ?: return null
            val end = if (endStr.isEmpty()) totalSize - 1 else (endStr.toLongOrNull() ?: return null)
            if (start < 0 || start >= totalSize || end < start) return null
            start to minOf(end, totalSize - 1)
        }
    }

    private fun sendHeaders(
        output: OutputStream,
        statusCode: Int,
        reason: String,
        headers: Map<String, String>,
        contentLength: Long,
        close: Boolean,
    ) {
        val sb = StringBuilder(256)
        sb.append("HTTP/1.1 ").append(statusCode).append(' ').append(reason).append("\r\n")
        sb.append("Server: DAVShare/1.0\r\n")
        sb.append("Date: ").append(WebDavXml.formatHttpDate(System.currentTimeMillis())).append("\r\n")
        sb.append("Connection: ").append(if (close) "close" else "keep-alive").append("\r\n")
        if (statusCode != 204 && statusCode != 304) {
            sb.append("Content-Length: ").append(contentLength).append("\r\n")
        }
        for ((k, v) in headers) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.US_ASCII))
    }

    private fun sendSimpleResponse(
        output: OutputStream,
        statusCode: Int,
        reason: String,
        message: String,
        close: Boolean,
        headOnly: Boolean = false,
    ): Int {
        val body = message.toByteArray(Charsets.UTF_8)
        sendHeaders(
            output,
            statusCode,
            reason,
            mapOf("Content-Type" to "text/plain; charset=utf-8"),
            body.size.toLong(),
            close,
        )
        if (!headOnly && statusCode != 204) {
            output.write(body)
        }
        output.flush()
        return statusCode
    }
}

private fun nullOutputStream(): OutputStream = object : OutputStream() {
    override fun write(b: Int) = Unit
    override fun write(b: ByteArray, off: Int, len: Int) = Unit
}
