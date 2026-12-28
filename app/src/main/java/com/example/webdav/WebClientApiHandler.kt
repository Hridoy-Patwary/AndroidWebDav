package com.example.webdav

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale

internal class WebClientApiHandler(
    private val storage: DavStorage,
    private val readOnly: Boolean,
    private val serverMode: com.example.data.ServerMode,
    private val mediaInspector: MediaInspector?,
    private val previewProvider: VideoPreviewProvider? = null,
    private val tagStore: ItemTagStore? = null,
    private val progressStore: PlaybackProgressStore? = null,
    private val generationManager: MediaGenerationManager? = null,
    private val downloadManager: UrlDownloadManager? = null,
    private val sendHeaders: (OutputStream, Int, String, Map<String, String>, Long, Boolean) -> Unit,
    private val sendSimpleResponse: (OutputStream, Int, String, String, Boolean, Boolean) -> Int,
    private val copyFixedBody: (InputStream, OutputStream, Long) -> Unit,
    private val copyChunkedBody: (BufferedInputStream, OutputStream) -> Unit,
    private val drainBody: (Map<String, String>, BufferedInputStream) -> Unit,
    private val parseByteRange: (String, Long) -> Pair<Long, Long>? = { _, _ -> null },
    private val skipFully: (InputStream, Long) -> Unit = { inp, n -> inp.skip(n) },
) {
    fun handle(
        method: String,
        rawTarget: String,
        headers: Map<String, String>,
        input: BufferedInputStream,
        output: OutputStream,
        close: Boolean,
    ): Int {
        val pathOnly = rawTarget.substringBefore('?')
        val query = parseQuery(rawTarget.substringAfter('?', ""))
        val headOnly = method == "HEAD"

        return when (pathOnly) {
            "/__api/list" -> {
                drainBody(headers, input)
                handleList(query, output, headOnly, close)
            }
            "/__api/meta" -> {
                handleMeta(method, query, headers, input, output, headOnly, close)
            }
            "/__api/thumb" -> {
                drainBody(headers, input)
                handleThumb(query, output, headOnly, close)
            }
            "/__api/preview" -> {
                drainBody(headers, input)
                handlePreview(method, query, headers, output, headOnly, close)
            }
            "/__api/tags" -> {
                handleTags(method, query, headers, input, output, headOnly, close)
            }
            "/__api/search" -> {
                handleSearch(method, query, headers, input, output, headOnly, close)
            }
            "/__api/download" -> {
                handleDownload(method, query, headers, input, output, headOnly, close)
            }
            "/__api/progress" -> {
                handleProgress(method, query, headers, input, output, headOnly, close)
            }
            "/__api/generate" -> {
                drainBody(headers, input)
                handleGenerate(method, query, output, headOnly, close)
            }
            "/__api/mkdir" -> {
                drainBody(headers, input)
                if (method != "POST") return sendSimpleResponse(output, 405, "Method Not Allowed", "POST required", close, false)
                handleMkdir(query, output, close)
            }
            "/__api/rename" -> {
                drainBody(headers, input)
                if (method != "POST") return sendSimpleResponse(output, 405, "Method Not Allowed", "POST required", close, false)
                handleRename(query, output, close)
            }
            "/__api/delete" -> {
                drainBody(headers, input)
                if (method != "POST") return sendSimpleResponse(output, 405, "Method Not Allowed", "POST required", close, false)
                handleDelete(query, output, close)
            }
            "/__api/upload" -> {
                if (method != "POST" && method != "PUT") {
                    drainBody(headers, input)
                    return sendSimpleResponse(output, 405, "Method Not Allowed", "POST required", close, false)
                }
                handleUpload(query, headers, input, output, close)
            }
            "/__api/save" -> {
                if (method != "POST" && method != "PUT") {
                    drainBody(headers, input)
                    return sendSimpleResponse(output, 405, "Method Not Allowed", "POST required", close, false)
                }
                handleSaveFile(query, headers, input, output, close)
            }
            else -> {
                drainBody(headers, input)
                sendJson(output, 404, "Not Found", JSONObject().put("error", "Unknown endpoint"), close, headOnly)
            }
        }
    }

    private fun buildItemJson(child: DavNodeHandle, childSegments: List<String>): JSONObject {
        val info = child.info
        val href = WebDavXml.encodeHrefPath(childSegments, info.isDirectory)
        val ext = if (info.isDirectory) "" else info.name.substringAfterLast('.', "").lowercase(Locale.US)
        val mimeLower = info.mimeType.lowercase(Locale.US)
        val isVisualMedia = !info.isDirectory && (mimeLower.startsWith("image/") || mimeLower.startsWith("video/"))
        val isAnyMedia = isVisualMedia || (!info.isDirectory && mimeLower.startsWith("audio/"))
        val cachedMeta = if (isAnyMedia) mediaInspector?.getCachedMetadata(child) else null
        val childPath = "/${childSegments.joinToString("/")}"
        val obj = JSONObject()
            .put("name", info.name)
            .put("isDir", info.isDirectory)
            .put("size", info.size)
            .put("modified", info.lastModifiedMillis)
            .put("mime", info.mimeType)
            .put("ext", ext)
            .put("href", href)
            .put("path", childPath)
            .put("hasThumb", if (cachedMeta != null) cachedMeta.hasThumb else (mediaInspector != null && isVisualMedia))
            .put("metaLoaded", !isAnyMedia || cachedMeta != null || mediaInspector == null)
        if (cachedMeta?.width != null && cachedMeta.height != null) {
            obj.put("width", cachedMeta.width)
            obj.put("height", cachedMeta.height)
        }
        if (cachedMeta?.durationMs != null) {
            obj.put("durationMs", cachedMeta.durationMs)
        }
        val tagsArr = JSONArray()
        tagStore?.getTags(childPath)?.forEach { tagsArr.put(it) }
        obj.put("tags", tagsArr)
        if (!info.isDirectory) {
            progressStore?.getProgress(childPath)?.let { p ->
                obj.put(
                    "progress",
                    JSONObject()
                        .put("pos", p.positionSec)
                        .put("dur", p.durationSec)
                        .put("pct", p.percent)
                        .put("completed", p.isCompleted),
                )
            }
        }
        return obj
    }

    private fun buildAllTagsJson(): JSONArray {
        val arr = JSONArray()
        tagStore?.getAllTagsWithCounts()?.forEach { (tag, count) ->
            arr.put(JSONObject().put("tag", tag).put("count", count))
        }
        return arr
    }

    private fun handleList(
        query: Map<String, String>,
        output: OutputStream,
        headOnly: Boolean,
        close: Boolean,
    ): Int {
        val requestedPath = query["path"] ?: "/"
        val segments = WebDavXml.decodePathSegments(requestedPath)
        val node = storage.resolve(segments)
            ?: return sendJson(output, 404, "Not Found", JSONObject().put("error", "Folder not found"), close, headOnly)
        if (!node.info.isDirectory) {
            return sendJson(output, 400, "Bad Request", JSONObject().put("error", "Not a folder"), close, headOnly)
        }

        val itemsArray = JSONArray()
        for (child in node.listChildren()) {
            itemsArray.put(buildItemJson(child, segments + child.info.name))
        }

        val response = JSONObject()
            .put("path", if (segments.isEmpty()) "/" else "/${segments.joinToString("/")}")
            .put("folderLabel", storage.displayName)
            .put("readOnly", readOnly)
            .put("webDavEnabled", serverMode.webDavEnabled)
            .put("serverMode", serverMode.storageKey)
            .put("tagsEnabled", tagStore != null)
            .put("previewEnabled", previewProvider != null)
            .put("progressEnabled", progressStore != null)
            .put("generationEnabled", generationManager != null)
            .put("downloadEnabled", downloadManager != null)
            .put("allTags", buildAllTagsJson())
            .put("items", itemsArray)
        return sendJson(output, 200, "OK", response, close, headOnly)
    }

    private fun handleMeta(
        method: String,
        query: Map<String, String>,
        headers: Map<String, String>,
        input: BufferedInputStream,
        output: OutputStream,
        headOnly: Boolean,
        close: Boolean,
    ): Int {
        val inspector = mediaInspector
        if (method == "POST") {
            val bodyBytes = readRequestBodyBytes(headers, input, maxBytes = 64 * 1024)
                ?: return sendJson(output, 413, "Payload Too Large", JSONObject().put("error", "Request too large"), close, false)
            val json = runCatching { JSONObject(String(bodyBytes, Charsets.UTF_8)) }.getOrNull()
                ?: return sendJson(output, 400, "Bad Request", JSONObject().put("error", "Invalid JSON"), close, false)
            val paths = json.optJSONArray("paths") ?: JSONArray()
            val results = JSONObject()
            val limit = minOf(paths.length(), 40)
            for (i in 0 until limit) {
                val p = paths.optString(i, "")
                if (p.isBlank()) continue
                val segs = WebDavXml.decodePathSegments(p)
                val node = storage.resolve(segs) ?: continue
                if (node.info.isDirectory) continue
                val meta = inspector?.getMetadata(node) ?: MediaMeta()
                val itemObj = JSONObject().put("hasThumb", meta.hasThumb)
                if (meta.width != null && meta.height != null) {
                    itemObj.put("width", meta.width)
                    itemObj.put("height", meta.height)
                }
                if (meta.durationMs != null) {
                    itemObj.put("durationMs", meta.durationMs)
                }
                results.put(p, itemObj)
            }
            return sendJson(output, 200, "OK", JSONObject().put("items", results), close, headOnly)
        }

        drainBody(headers, input)
        val requestedPath = query["path"]
            ?: return sendJson(output, 400, "Bad Request", JSONObject().put("error", "Missing path"), close, headOnly)
        val node = storage.resolve(WebDavXml.decodePathSegments(requestedPath))
            ?: return sendJson(output, 404, "Not Found", JSONObject().put("error", "File not found"), close, headOnly)
        if (node.info.isDirectory) {
            return sendJson(output, 400, "Bad Request", JSONObject().put("error", "Not a file"), close, headOnly)
        }
        val meta = inspector?.getMetadata(node) ?: MediaMeta()
        val obj = JSONObject()
            .put("path", requestedPath)
            .put("hasThumb", meta.hasThumb)
        if (meta.width != null && meta.height != null) {
            obj.put("width", meta.width)
            obj.put("height", meta.height)
        }
        if (meta.durationMs != null) {
            obj.put("durationMs", meta.durationMs)
        }
        return sendJson(output, 200, "OK", obj, close, headOnly)
    }

    private fun handlePreview(
        method: String,
        query: Map<String, String>,
        headers: Map<String, String>,
        output: OutputStream,
        headOnly: Boolean,
        close: Boolean,
    ): Int {
        val provider = previewProvider
            ?: return sendJson(output, 404, "Not Found", JSONObject().put("status", "error").put("error", "Previews unavailable"), close, headOnly)
        val requestedPath = query["path"]
            ?: return sendJson(output, 400, "Bad Request", JSONObject().put("status", "error").put("error", "Missing path"), close, headOnly)
        val segments = WebDavXml.decodePathSegments(requestedPath)
        val node = storage.resolve(segments)
            ?: return sendJson(output, 404, "Not Found", JSONObject().put("status", "error").put("error", "File not found"), close, headOnly)
        if (node.info.isDirectory) {
            return sendJson(output, 400, "Bad Request", JSONObject().put("status", "error").put("error", "Not a video"), close, headOnly)
        }

        val statusOnly = query["status"] == "1" || method == "POST"
        return when (val previewState = provider.getOrRequestPreview(node)) {
            is PreviewStatus.Generating -> {
                sendJson(output, 202, "Accepted", JSONObject().put("status", "generating"), close, headOnly)
            }
            is PreviewStatus.Failed -> {
                sendJson(
                    output,
                    422,
                    "Unprocessable Entity",
                    JSONObject().put("status", "error").put("error", previewState.reason),
                    close,
                    headOnly,
                )
            }
            is PreviewStatus.Ready -> {
                if (statusOnly) {
                    val encoded = java.net.URLEncoder.encode(requestedPath, "UTF-8")
                    sendJson(
                        output,
                        200,
                        "OK",
                        JSONObject().put("status", "ready").put("url", "/__api/preview?path=$encoded"),
                        close,
                        headOnly,
                    )
                } else {
                    servePreviewFileWithRange(previewState.file, headers, output, headOnly, close)
                }
            }
        }
    }

    private fun servePreviewFileWithRange(
        file: java.io.File,
        headers: Map<String, String>,
        output: OutputStream,
        headOnly: Boolean,
        close: Boolean,
    ): Int {
        if (!file.exists()) {
            return sendJson(output, 404, "Not Found", JSONObject().put("status", "error").put("error", "Preview missing"), close, headOnly)
        }
        val totalSize = file.length()
        val rangeHeader = headers["range"]
        var start = 0L
        var end = if (totalSize > 0) totalSize - 1 else -1L
        var isPartial = false

        if (rangeHeader != null && rangeHeader.startsWith("bytes=", ignoreCase = true) && totalSize > 0) {
            val spec = rangeHeader.substringAfter('=').substringBefore(',').trim()
            val parsed = parseByteRange(spec, totalSize)
            if (parsed == null) {
                sendHeaders(output, 416, "Range Not Satisfiable", mapOf("Content-Range" to "bytes */$totalSize"), 0, close)
                output.flush()
                return 416
            }
            start = parsed.first
            end = parsed.second
            isPartial = true
        }

        val contentLength = if (totalSize == 0L) 0L else (end - start + 1)
        val respHeaders = LinkedHashMap<String, String>().apply {
            put("Content-Type", "video/mp4")
            put("Accept-Ranges", "bytes")
            put("Cache-Control", "public, max-age=86400")
            if (isPartial) {
                put("Content-Range", "bytes $start-$end/$totalSize")
            }
        }
        val status = if (isPartial) 206 else 200
        val reason = if (isPartial) "Partial Content" else "OK"

        if (headOnly || contentLength == 0L) {
            sendHeaders(output, status, reason, respHeaders, contentLength, close)
            output.flush()
            return status
        }

        FileInputStream(file).use { inp ->
            if (start > 0) skipFully(inp, start)
            sendHeaders(output, status, reason, respHeaders, contentLength, close)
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

    private fun handleTags(
        method: String,
        query: Map<String, String>,
        headers: Map<String, String>,
        input: BufferedInputStream,
        output: OutputStream,
        headOnly: Boolean,
        close: Boolean,
    ): Int {
        val store = tagStore
            ?: return sendJson(output, 404, "Not Found", JSONObject().put("error", "Tags unavailable"), close, headOnly)

        if (method == "POST") {
            if (readOnly) {
                drainBody(headers, input)
                return sendJson(output, 403, "Forbidden", JSONObject().put("error", "Server is read-only"), close, false)
            }
            val bodyBytes = readRequestBodyBytes(headers, input, maxBytes = 32 * 1024)
                ?: return sendJson(output, 413, "Payload Too Large", JSONObject().put("error", "Request too large"), close, false)
            val json = runCatching { JSONObject(String(bodyBytes, Charsets.UTF_8)) }.getOrNull()
                ?: return sendJson(output, 400, "Bad Request", JSONObject().put("error", "Invalid JSON"), close, false)
            val targetPath = json.optString("path", "").takeIf { it.isNotBlank() }
                ?: return sendJson(output, 400, "Bad Request", JSONObject().put("error", "Missing path"), close, false)
            val normPath = ItemTagStore.normalizePath(targetPath)
            val rawTagsArr = json.optJSONArray("tags") ?: JSONArray()
            val rawTags = mutableListOf<String>()
            for (i in 0 until rawTagsArr.length()) {
                rawTagsArr.optString(i, "").takeIf { it.isNotBlank() }?.let { rawTags.add(it) }
            }
            val saved = store.setTags(normPath, rawTags)
            val tagsJson = JSONArray()
            saved.forEach { tagsJson.put(it) }
            return sendJson(
                output,
                200,
                "OK",
                JSONObject()
                    .put("ok", true)
                    .put("path", normPath)
                    .put("tags", tagsJson)
                    .put("allTags", buildAllTagsJson()),
                close,
                false,
            )
        }

        drainBody(headers, input)
        val itemPath = query["path"]
        if (!itemPath.isNullOrBlank()) {
            val normPath = ItemTagStore.normalizePath(itemPath)
            val tagsJson = JSONArray()
            store.getTags(normPath).forEach { tagsJson.put(it) }
            return sendJson(output, 200, "OK", JSONObject().put("path", normPath).put("tags", tagsJson), close, headOnly)
        }

        return sendJson(output, 200, "OK", JSONObject().put("tags", buildAllTagsJson()), close, headOnly)
    }

    internal fun handleSearch(
        method: String,
        query: Map<String, String>,
        headers: Map<String, String>,
        input: BufferedInputStream,
        output: OutputStream,
        headOnly: Boolean,
        close: Boolean,
    ): Int {
        var tagQuery = query["tag"]?.trim().orEmpty()
        var nameQuery = (query["search"] ?: query["q"] ?: query["query"])?.trim().orEmpty()
        var basePath = query["path"]?.trim().orEmpty()
        var minPct = query["minMatch"]?.toIntOrNull() ?: 35
        var maxResults = query["limit"]?.toIntOrNull() ?: 100

        if (method == "POST") {
            val bodyBytes = readRequestBodyBytes(headers, input, maxBytes = 16 * 1024)
            if (bodyBytes != null && bodyBytes.isNotEmpty()) {
                val rawBody = String(bodyBytes, Charsets.UTF_8).trim()
                val contentType = headers["content-type"]?.lowercase(Locale.US).orEmpty()
                if (contentType.contains("json") || rawBody.startsWith("{")) {
                    val json = runCatching { JSONObject(rawBody) }.getOrNull()
                    if (json != null) {
                        if (tagQuery.isEmpty()) tagQuery = json.optString("tag", "").trim()
                        if (nameQuery.isEmpty()) {
                            nameQuery = json.optString("search", "")
                                .ifBlank { json.optString("query", "") }
                                .ifBlank { json.optString("q", "") }
                                .trim()
                        }
                        if (basePath.isEmpty()) basePath = json.optString("path", "").trim()
                        if (json.has("minMatch")) minPct = json.optInt("minMatch", minPct)
                        if (json.has("limit")) maxResults = json.optInt("limit", maxResults)
                    }
                } else if (contentType.contains("x-www-form-urlencoded") || rawBody.contains('=')) {
                    val form = parseQuery(rawBody)
                    if (tagQuery.isEmpty()) tagQuery = form["tag"]?.trim().orEmpty()
                    if (nameQuery.isEmpty()) {
                        nameQuery = (form["search"] ?: form["query"] ?: form["q"])?.trim().orEmpty()
                    }
                    if (basePath.isEmpty()) basePath = form["path"]?.trim().orEmpty()
                } else if (nameQuery.isEmpty() && tagQuery.isEmpty()) {
                    nameQuery = rawBody
                }
            }
        } else {
            drainBody(headers, input)
        }

        // Tag search (supports "#tag" inside search query too)
        if (nameQuery.startsWith("#") && nameQuery.length > 1 && tagQuery.isEmpty()) {
            tagQuery = nameQuery.removePrefix("#")
            nameQuery = ""
        }

        if (tagQuery.isNotEmpty()) {
            val store = tagStore
                ?: return sendJson(output, 404, "Not Found", JSONObject().put("error", "Tags unavailable"), close, headOnly)
            val matchedPaths = store.findPathsByTag(tagQuery)
            val itemsArray = JSONArray()
            for (p in matchedPaths) {
                val segs = WebDavXml.decodePathSegments(p)
                if (segs.isEmpty()) continue
                val node = storage.resolve(segs) ?: continue
                val obj = buildItemJson(node, segs)
                    .put("matchPercent", 100)
                    .put("matchLabel", "100%")
                itemsArray.put(obj)
            }
            val resp = JSONObject()
                .put("tag", ItemTagStore.normalizeSingleTag(tagQuery) ?: tagQuery)
                .put("total", itemsArray.length())
                .put("allTags", buildAllTagsJson())
                .put("items", itemsArray)
            return sendJson(output, 200, "OK", resp, close, headOnly)
        }

        if (nameQuery.isEmpty()) {
            return sendJson(
                output,
                400,
                "Bad Request",
                JSONObject().put("error", "Missing search or tag parameter"),
                close,
                headOnly,
            )
        }

        val baseSegs = if (basePath.isNotEmpty()) WebDavXml.decodePathSegments(basePath) else emptyList()
        val matches = searchStorageByName(
            storage = storage,
            query = nameQuery,
            baseSegments = baseSegs,
            minMatchPercent = minPct.coerceIn(1, 100),
            maxResults = maxResults.coerceIn(1, 200),
        )
        val itemsArray = JSONArray()
        for (m in matches) {
            val obj = buildItemJson(m.node, m.segments)
                .put("matchPercent", m.matchPercent)
                .put("matchLabel", "${m.matchPercent}%")
            itemsArray.put(obj)
        }
        val resp = JSONObject()
            .put("query", nameQuery)
            .put("total", itemsArray.length())
            .put("allTags", buildAllTagsJson())
            .put("items", itemsArray)
        return sendJson(output, 200, "OK", resp, close, headOnly)
    }

    private fun handleDownload(
        method: String,
        query: Map<String, String>,
        headers: Map<String, String>,
        input: BufferedInputStream,
        output: OutputStream,
        headOnly: Boolean,
        close: Boolean,
    ): Int {
        val manager = downloadManager
            ?: return sendJson(output, 404, "Not Found", JSONObject().put("error", "URL downloader unavailable"), close, headOnly)

        if (method == "POST") {
            if (readOnly) {
                drainBody(headers, input)
                return sendJson(output, 403, "Forbidden", JSONObject().put("error", "Server is read-only"), close, false)
            }
            val bodyBytes = readRequestBodyBytes(headers, input, maxBytes = 16 * 1024)
            val json = bodyBytes?.takeIf { it.isNotEmpty() }?.let {
                runCatching { JSONObject(String(it, Charsets.UTF_8)) }.getOrNull()
            }
            val action = (query["action"] ?: json?.optString("action", "start") ?: "start").lowercase(Locale.US)
            return when (action) {
                "cancel" -> {
                    val id = query["id"] ?: json?.optString("id", "").orEmpty()
                    if (id.isBlank()) {
                        sendJson(output, 400, "Bad Request", JSONObject().put("error", "Missing id"), close, false)
                    } else {
                        val ok = manager.cancel(id)
                        sendJson(output, 200, "OK", JSONObject().put("ok", ok).put("tasks", manager.listTasksJson()), close, false)
                    }
                }
                "probe" -> {
                    val url = (query["url"] ?: json?.optString("url", "")).orEmpty().trim()
                    if (url.isEmpty()) {
                        return sendJson(output, 400, "Bad Request", JSONObject().put("error", "Missing url"), close, false)
                    }
                    manager.probeUrl(url).fold(
                        onSuccess = { probe ->
                            sendJson(output, 200, "OK", probe.toJson().put("ok", true), close, false)
                        },
                        onFailure = { err ->
                            sendJson(output, 400, "Bad Request", JSONObject().put("error", err.message ?: "Could not inspect URL"), close, false)
                        },
                    )
                }
                "clear" -> {
                    manager.clearFinished()
                    sendJson(output, 200, "OK", JSONObject().put("ok", true).put("tasks", manager.listTasksJson()), close, false)
                }
                else -> {
                    val url = (query["url"] ?: json?.optString("url", "")).orEmpty().trim()
                    val fileName = (query["name"] ?: json?.optString("name", "")).orEmpty().trim()
                    val targetDir = (query["path"] ?: json?.optString("path", "/")).orEmpty().ifBlank { "/" }
                    val streamType = (query["streamType"] ?: json?.optString("streamType", "auto")).orEmpty().ifBlank { "auto" }
                    val referer = (query["referer"] ?: json?.optString("referer", "")).orEmpty().ifBlank { null }
                    val userAgent = (query["userAgent"] ?: json?.optString("userAgent", "")).orEmpty().ifBlank { null }
                    if (url.isEmpty()) {
                        return sendJson(output, 400, "Bad Request", JSONObject().put("error", "Missing url"), close, false)
                    }
                    val result = manager.enqueue(
                        rawUrl = url,
                        requestedName = fileName.ifBlank { null },
                        targetDirPath = targetDir,
                        streamType = streamType,
                        referer = referer,
                        userAgent = userAgent,
                    )
                    result.fold(
                        onSuccess = { task ->
                            sendJson(
                                output,
                                202,
                                "Accepted",
                                JSONObject().put("ok", true).put("task", task.toJson()).put("tasks", manager.listTasksJson()),
                                close,
                                false,
                            )
                        },
                        onFailure = { err ->
                            sendJson(output, 400, "Bad Request", JSONObject().put("error", err.message ?: "Invalid request"), close, false)
                        },
                    )
                }
            }
        }

        drainBody(headers, input)
        return sendJson(output, 200, "OK", JSONObject().put("tasks", manager.listTasksJson()), close, headOnly)
    }

    private fun handleProgress(
        method: String,
        query: Map<String, String>,
        headers: Map<String, String>,
        input: BufferedInputStream,
        output: OutputStream,
        headOnly: Boolean,
        close: Boolean,
    ): Int {
        val store = progressStore
            ?: return sendJson(output, 404, "Not Found", JSONObject().put("error", "Playback progress unavailable"), close, headOnly)

        if (method == "POST") {
            val bodyBytes = readRequestBodyBytes(headers, input, maxBytes = 8 * 1024)
                ?: return sendJson(output, 413, "Payload Too Large", JSONObject().put("error", "Request too large"), close, false)
            val json = runCatching { JSONObject(String(bodyBytes, Charsets.UTF_8)) }.getOrNull()
                ?: return sendJson(output, 400, "Bad Request", JSONObject().put("error", "Invalid JSON"), close, false)
            val targetPath = json.optString("path", "").takeIf { it.isNotBlank() }
                ?: return sendJson(output, 400, "Bad Request", JSONObject().put("error", "Missing path"), close, false)
            val pos = json.optDouble("pos", 0.0)
            val dur = json.optDouble("dur", 0.0)
            val saved = store.setProgress(targetPath, pos, dur)
            val resp = JSONObject().put("ok", true).put("path", ItemTagStore.normalizePath(targetPath))
            if (saved != null) {
                resp.put(
                    "progress",
                    JSONObject()
                        .put("pos", saved.positionSec)
                        .put("dur", saved.durationSec)
                        .put("pct", saved.percent)
                        .put("completed", saved.isCompleted),
                )
            }
            return sendJson(output, 200, "OK", resp, close, false)
        }

        drainBody(headers, input)
        val requestedPath = query["path"]?.takeIf { it.isNotBlank() }
            ?: return sendJson(output, 400, "Bad Request", JSONObject().put("error", "Missing path"), close, headOnly)
        if (method == "DELETE") {
            store.clearProgress(requestedPath)
            return sendJson(output, 200, "OK", JSONObject().put("ok", true), close, false)
        }

        val p = store.getProgress(requestedPath)
        val resp = JSONObject().put("path", ItemTagStore.normalizePath(requestedPath))
        if (p != null) {
            resp.put(
                "progress",
                JSONObject()
                    .put("pos", p.positionSec)
                    .put("dur", p.durationSec)
                    .put("pct", p.percent)
                    .put("completed", p.isCompleted),
            )
        }
        return sendJson(output, 200, "OK", resp, close, headOnly)
    }

    private fun handleGenerate(
        method: String,
        query: Map<String, String>,
        output: OutputStream,
        headOnly: Boolean,
        close: Boolean,
    ): Int {
        val manager = generationManager
            ?: return sendJson(output, 404, "Not Found", JSONObject().put("error", "Generator unavailable"), close, headOnly)
        if (method == "POST") {
            val action = query["action"]?.lowercase(Locale.US) ?: "start"
            val snap = if (action == "stop") {
                manager.stopGeneration()
            } else {
                val mode = query["mode"] ?: "all"
                manager.startGeneration(mode)
            }
            return sendJson(output, 200, "OK", snap.toJson(), close, false)
        }
        if (query["refresh"] == "1") {
            manager.refreshCountsAsync()
        }
        return sendJson(output, 200, "OK", manager.getSnapshot().toJson(), close, headOnly)
    }

    private fun readRequestBodyBytes(
        headers: Map<String, String>,
        input: BufferedInputStream,
        maxBytes: Int,
    ): ByteArray? {
        val isChunked = headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
        val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
        if (!isChunked && contentLength > maxBytes) {
            drainBody(headers, input)
            return null
        }
        val baos = java.io.ByteArrayOutputStream()
        if (isChunked) {
            copyChunkedBody(input, baos)
        } else if (contentLength > 0) {
            copyFixedBody(input, baos, contentLength)
        }
        return if (baos.size() > maxBytes) null else baos.toByteArray()
    }

    private fun handleThumb(
        query: Map<String, String>,
        output: OutputStream,
        headOnly: Boolean,
        close: Boolean,
    ): Int {
        val inspector = mediaInspector
            ?: return sendSimpleResponse(output, 404, "Not Found", "Thumbnails unavailable", close, headOnly)
        val requestedPath = query["path"] ?: return sendSimpleResponse(output, 400, "Bad Request", "Missing path", close, headOnly)
        val segments = WebDavXml.decodePathSegments(requestedPath)
        val node = storage.resolve(segments)
            ?: return sendSimpleResponse(output, 404, "Not Found", "File not found", close, headOnly)
        if (node.info.isDirectory) {
            return sendSimpleResponse(output, 400, "Bad Request", "Not a file", close, headOnly)
        }
        val bytes = inspector.getThumbnailJpeg(node, maxSize = 400)
            ?: return sendSimpleResponse(output, 404, "Not Found", "No thumbnail", close, headOnly)

        val headers = mapOf(
            "Content-Type" to "image/jpeg",
            "Cache-Control" to "public, max-age=86400",
            "ETag" to node.info.etag,
        )
        sendHeaders(output, 200, "OK", headers, bytes.size.toLong(), close)
        if (!headOnly) {
            output.write(bytes)
        }
        output.flush()
        return 200
    }

    private fun handleMkdir(query: Map<String, String>, output: OutputStream, close: Boolean): Int {
        if (readOnly) return sendJson(output, 403, "Forbidden", JSONObject().put("error", "Server is read-only"), close, false)
        val dirPath = query["path"] ?: "/"
        val name = (query["name"] ?: "").trim()
        if (!isValidChildName(name)) {
            return sendJson(output, 400, "Bad Request", JSONObject().put("error", "Invalid folder name"), close, false)
        }
        val parentSegments = WebDavXml.decodePathSegments(dirPath)
        val parent = storage.resolve(parentSegments)
            ?: return sendJson(output, 404, "Not Found", JSONObject().put("error", "Parent folder not found"), close, false)
        if (storage.resolve(parentSegments + name) != null) {
            return sendJson(output, 409, "Conflict", JSONObject().put("error", "Already exists"), close, false)
        }
        val created = parent.createDirectory(name)
            ?: return sendJson(output, 500, "Internal Server Error", JSONObject().put("error", "Could not create folder"), close, false)
        return sendJson(output, 201, "Created", JSONObject().put("ok", true).put("name", created.info.name), close, false)
    }

    private fun handleRename(query: Map<String, String>, output: OutputStream, close: Boolean): Int {
        if (readOnly) return sendJson(output, 403, "Forbidden", JSONObject().put("error", "Server is read-only"), close, false)
        val targetPath = query["path"] ?: return sendJson(output, 400, "Bad Request", JSONObject().put("error", "Missing path"), close, false)
        val newName = (query["newName"] ?: "").trim()
        if (!isValidChildName(newName)) {
            return sendJson(output, 400, "Bad Request", JSONObject().put("error", "Invalid name"), close, false)
        }
        val segments = WebDavXml.decodePathSegments(targetPath)
        if (segments.isEmpty()) return sendJson(output, 403, "Forbidden", JSONObject().put("error", "Cannot rename root"), close, false)
        val node = storage.resolve(segments)
            ?: return sendJson(output, 404, "Not Found", JSONObject().put("error", "Item not found"), close, false)
        val (parent, _) = storage.resolveParentAndName(segments)
            ?: return sendJson(output, 404, "Not Found", JSONObject().put("error", "Parent not found"), close, false)
        if (newName != segments.last() && storage.resolve(segments.dropLast(1) + newName) != null) {
            return sendJson(output, 409, "Conflict", JSONObject().put("error", "Target name already exists"), close, false)
        }
        val ok = node.moveTo(parent, newName, overwrite = false)
        return if (ok) {
            val oldNorm = "/${segments.joinToString("/")}"
            val newNorm = "/${(segments.dropLast(1) + newName).joinToString("/")}"
            tagStore?.onRename(oldNorm, newNorm)
            progressStore?.onRename(oldNorm, newNorm)
            sendJson(output, 200, "OK", JSONObject().put("ok", true), close, false)
        } else {
            sendJson(output, 500, "Internal Server Error", JSONObject().put("error", "Rename failed"), close, false)
        }
    }

    private fun handleDelete(query: Map<String, String>, output: OutputStream, close: Boolean): Int {
        if (readOnly) return sendJson(output, 403, "Forbidden", JSONObject().put("error", "Server is read-only"), close, false)
        val targetPath = query["path"] ?: return sendJson(output, 400, "Bad Request", JSONObject().put("error", "Missing path"), close, false)
        val segments = WebDavXml.decodePathSegments(targetPath)
        if (segments.isEmpty()) return sendJson(output, 403, "Forbidden", JSONObject().put("error", "Cannot delete root"), close, false)
        val node = storage.resolve(segments)
            ?: return sendJson(output, 404, "Not Found", JSONObject().put("error", "Item not found"), close, false)
        return if (node.deleteRecursively()) {
            val norm = "/${segments.joinToString("/")}"
            tagStore?.onDelete(norm)
            progressStore?.onDelete(norm)
            sendJson(output, 200, "OK", JSONObject().put("ok", true), close, false)
        } else {
            sendJson(output, 500, "Internal Server Error", JSONObject().put("error", "Delete failed"), close, false)
        }
    }

    private fun handleUpload(
        query: Map<String, String>,
        headers: Map<String, String>,
        input: BufferedInputStream,
        output: OutputStream,
        close: Boolean,
    ): Int {
        val dirPath = query["path"] ?: "/"
        val fileName = (query["name"] ?: "").trim()
        if (readOnly) {
            drainBody(headers, input)
            return sendJson(output, 403, "Forbidden", JSONObject().put("error", "Server is read-only"), close, false)
        }
        if (!isValidChildName(fileName)) {
            drainBody(headers, input)
            return sendJson(output, 400, "Bad Request", JSONObject().put("error", "Invalid file name"), close, false)
        }
        val parentSegments = WebDavXml.decodePathSegments(dirPath)
        val parent = storage.resolve(parentSegments) ?: run {
            drainBody(headers, input)
            return sendJson(output, 404, "Not Found", JSONObject().put("error", "Folder not found"), close, false)
        }
        val existing = storage.resolve(parentSegments + fileName)
        if (existing != null && existing.info.isDirectory) {
            drainBody(headers, input)
            return sendJson(output, 409, "Conflict", JSONObject().put("error", "A folder with this name exists"), close, false)
        }
        val handle = existing ?: parent.createFile(fileName, guessMimeType(fileName, false)) ?: run {
            drainBody(headers, input)
            return sendJson(output, 500, "Internal Server Error", JSONObject().put("error", "Could not create file"), close, false)
        }
        return writeStreamToNode(handle, headers, input, output, close)
    }

    private fun handleSaveFile(
        query: Map<String, String>,
        headers: Map<String, String>,
        input: BufferedInputStream,
        output: OutputStream,
        close: Boolean,
    ): Int {
        if (readOnly) {
            drainBody(headers, input)
            return sendJson(output, 403, "Forbidden", JSONObject().put("error", "Server is read-only"), close, false)
        }
        val targetPath = query["path"] ?: run {
            drainBody(headers, input)
            return sendJson(output, 400, "Bad Request", JSONObject().put("error", "Missing path"), close, false)
        }
        val segments = WebDavXml.decodePathSegments(targetPath)
        val handle = storage.resolve(segments) ?: run {
            drainBody(headers, input)
            return sendJson(output, 404, "Not Found", JSONObject().put("error", "File not found"), close, false)
        }
        if (handle.info.isDirectory) {
            drainBody(headers, input)
            return sendJson(output, 400, "Bad Request", JSONObject().put("error", "Cannot save to folder"), close, false)
        }
        return writeStreamToNode(handle, headers, input, output, close)
    }

    private fun writeStreamToNode(
        handle: DavNodeHandle,
        headers: Map<String, String>,
        input: BufferedInputStream,
        output: OutputStream,
        close: Boolean,
    ): Int {
        val isChunked = headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
        val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
        val outStream = handle.openOutputStream() ?: run {
            drainBody(headers, input)
            return sendJson(output, 500, "Internal Server Error", JSONObject().put("error", "Cannot open file for writing"), close, false)
        }
        outStream.use { fileOut ->
            if (isChunked) {
                copyChunkedBody(input, fileOut)
            } else if (contentLength > 0) {
                copyFixedBody(input, fileOut, contentLength)
            }
        }
        return sendJson(output, 200, "OK", JSONObject().put("ok", true).put("name", handle.info.name), close, false)
    }

    private fun sendJson(
        output: OutputStream,
        status: Int,
        reason: String,
        json: JSONObject,
        close: Boolean,
        headOnly: Boolean,
    ): Int {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        sendHeaders(
            output,
            status,
            reason,
            mapOf(
                "Content-Type" to "application/json; charset=utf-8",
                "Cache-Control" to "no-store",
            ),
            bytes.size.toLong(),
            close,
        )
        if (!headOnly) {
            output.write(bytes)
        }
        output.flush()
        return status
    }

    private fun parseQuery(rawQuery: String): Map<String, String> {
        if (rawQuery.isBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isBlank()) continue
            val key = WebDavXml.percentDecode(pair.substringBefore('=').replace('+', ' '))
            val value = if (pair.contains('=')) {
                WebDavXml.percentDecode(pair.substringAfter('=').replace('+', ' '))
            } else {
                ""
            }
            map[key] = value
        }
        return map
    }

    private fun isValidChildName(name: String): Boolean =
        name.isNotBlank() && name != "." && name != ".." && !name.contains('/') && !name.contains('\\')
}
