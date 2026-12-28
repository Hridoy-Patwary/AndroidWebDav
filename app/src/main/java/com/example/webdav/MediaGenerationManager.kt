package com.example.webdav

import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

data class MediaGenerationSnapshot(
    val isRunning: Boolean = false,
    val phase: String = "idle",
    val currentFile: String = "",
    val metaTotal: Int = 0,
    val metaDone: Int = 0,
    val thumbTotal: Int = 0,
    val thumbDone: Int = 0,
    val previewTotal: Int = 0,
    val previewDone: Int = 0,
    val failedCount: Int = 0,
    val lastUpdatedMillis: Long = 0L,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("isRunning", isRunning)
        .put("phase", phase)
        .put("currentFile", currentFile)
        .put("metaTotal", metaTotal)
        .put("metaDone", metaDone)
        .put("metaRemaining", (metaTotal - metaDone).coerceAtLeast(0))
        .put("thumbTotal", thumbTotal)
        .put("thumbDone", thumbDone)
        .put("thumbRemaining", (thumbTotal - thumbDone).coerceAtLeast(0))
        .put("previewTotal", previewTotal)
        .put("previewDone", previewDone)
        .put("previewRemaining", (previewTotal - previewDone).coerceAtLeast(0))
        .put("failedCount", failedCount)
        .put("lastUpdatedMillis", lastUpdatedMillis)
}

/**
 * Coordinates background library scanning and manual generation of metadata, thumbnails,
 * and 480p hover previews with live finished/remaining counters.
 */
class MediaGenerationManager(
    private val storage: DavStorage,
    private val mediaInspector: MediaInspector?,
    private val previewProvider: VideoPreviewProvider?,
) {
    private val snapshotRef = AtomicReference(MediaGenerationSnapshot())
    private val lock = Any()
    @Volatile private var cancelRequested = false
    @Volatile private var shutdownRequested = false
    private var workerThread: Thread? = null

    fun getSnapshot(): MediaGenerationSnapshot = snapshotRef.get()

    /**
     * Performs a lightweight directory walk checking only on-disk/in-memory caches
     * so finished/remaining counters are ready immediately on server start without decoding media.
     */
    fun refreshCountsAsync() {
        synchronized(lock) {
            if (shutdownRequested || workerThread?.isAlive == true) return
            cancelRequested = false
            workerThread = Thread({
                try {
                    val mediaNodes = collectMediaNodes()
                    val counts = computeCounts(mediaNodes)
                    snapshotRef.set(counts.copy(isRunning = false, phase = "idle", currentFile = "", lastUpdatedMillis = System.currentTimeMillis()))
                } catch (_: Throwable) {
                    // Ignore transient scan error
                }
            }, "DAVShare-LibCount").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
                start()
            }
        }
    }

    /**
     * Starts background generation for the requested target: "all", "meta", "thumb", or "preview".
     * Returns immediately so the user can keep browsing and playing media without waiting.
     */
    fun startGeneration(mode: String = "all"): MediaGenerationSnapshot {
        val normMode = when (mode.lowercase(Locale.US)) {
            "meta", "metadata" -> "meta"
            "thumb", "thumbs", "thumbnail", "thumbnails" -> "thumb"
            "preview", "previews" -> "preview"
            else -> "all"
        }

        synchronized(lock) {
            if (shutdownRequested) return snapshotRef.get()
            if (workerThread?.isAlive == true && snapshotRef.get().isRunning) {
                return snapshotRef.get()
            }
            cancelRequested = false
            val initial = snapshotRef.get().copy(
                isRunning = true,
                phase = "scanning",
                currentFile = "Scanning folders...",
                failedCount = 0,
                lastUpdatedMillis = System.currentTimeMillis(),
            )
            snapshotRef.set(initial)

            workerThread = Thread({
                runGenerationJob(normMode)
            }, "DAVShare-MediaGen").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
                start()
            }
            return initial
        }
    }

    fun stopGeneration(): MediaGenerationSnapshot {
        cancelRequested = true
        synchronized(lock) {
            workerThread?.interrupt()
        }
        val current = snapshotRef.get()
        val updated = current.copy(isRunning = false, phase = "idle", currentFile = "", lastUpdatedMillis = System.currentTimeMillis())
        snapshotRef.set(updated)
        return updated
    }

    fun shutdown() {
        shutdownRequested = true
        stopGeneration()
        runCatching { mediaInspector?.flush() }
    }

    private data class MediaNode(
        val node: DavNodeHandle,
        val isImage: Boolean,
        val isVideo: Boolean,
        val isAudio: Boolean,
    ) {
        val needsMeta: Boolean get() = isImage || isVideo || isAudio
        val needsThumb: Boolean get() = isImage || isVideo
        val needsPreview: Boolean get() = isVideo
    }

    private fun runGenerationJob(mode: String) {
        try {
            val allMedia = collectMediaNodes()
            if (cancelRequested || shutdownRequested) return

            val counts = computeCounts(allMedia)
            var metaDone = counts.metaDone
            var thumbDone = counts.thumbDone
            var previewDone = counts.previewDone
            var failed = 0

            val doMeta = mode == "all" || mode == "meta"
            val doThumb = mode == "all" || mode == "thumb"
            val doPreview = mode == "all" || mode == "preview"

            fun publish(phase: String, file: String) {
                snapshotRef.set(
                    MediaGenerationSnapshot(
                        isRunning = true,
                        phase = phase,
                        currentFile = file,
                        metaTotal = counts.metaTotal,
                        metaDone = metaDone,
                        thumbTotal = counts.thumbTotal,
                        thumbDone = thumbDone,
                        previewTotal = counts.previewTotal,
                        previewDone = previewDone,
                        failedCount = failed,
                        lastUpdatedMillis = System.currentTimeMillis(),
                    ),
                )
            }

            val inspector = mediaInspector
            if (doMeta && inspector != null) {
                for (item in allMedia) {
                    if (cancelRequested || shutdownRequested) break
                    if (!item.needsMeta) continue
                    if (inspector.getCachedMetadata(item.node) != null) continue
                    publish("metadata", item.node.info.name)
                    val ok = runCatching { inspector.getMetadata(item.node) }.isSuccess
                    if (ok) metaDone++ else failed++
                }
                inspector.flush()
            }

            if (doThumb && inspector != null && !cancelRequested && !shutdownRequested) {
                for (item in allMedia) {
                    if (cancelRequested || shutdownRequested) break
                    if (!item.needsThumb) continue
                    if (inspector.hasCachedThumbnail(item.node)) continue
                    publish("thumbnails", item.node.info.name)
                    val bytes = runCatching { inspector.getThumbnailJpeg(item.node) }.getOrNull()
                    if (bytes != null && bytes.isNotEmpty()) thumbDone++ else failed++
                }
            }

            val preview = previewProvider
            if (doPreview && preview != null && !cancelRequested && !shutdownRequested) {
                for (item in allMedia) {
                    if (cancelRequested || shutdownRequested) break
                    if (!item.needsPreview) continue
                    if (preview.hasCachedPreview(item.node)) continue
                    publish("previews", item.node.info.name)
                    val status = runCatching { preview.generatePreviewBlocking(item.node) }.getOrNull()
                    if (status is PreviewStatus.Ready) previewDone++ else failed++
                }
            }

            val finalCounts = computeCounts(allMedia)
            snapshotRef.set(
                finalCounts.copy(
                    isRunning = false,
                    phase = "idle",
                    currentFile = "",
                    failedCount = failed,
                    lastUpdatedMillis = System.currentTimeMillis(),
                ),
            )
        } finally {
            runCatching { mediaInspector?.flush() }
            val cur = snapshotRef.get()
            if (cur.isRunning) {
                snapshotRef.set(cur.copy(isRunning = false, phase = "idle", currentFile = "", lastUpdatedMillis = System.currentTimeMillis()))
            }
        }
    }

    private fun computeCounts(nodes: List<MediaNode>): MediaGenerationSnapshot {
        var metaTotal = 0
        var metaDone = 0
        var thumbTotal = 0
        var thumbDone = 0
        var previewTotal = 0
        var previewDone = 0

        for (item in nodes) {
            if (item.needsMeta && mediaInspector != null) {
                metaTotal++
                if (mediaInspector.getCachedMetadata(item.node) != null) metaDone++
            }
            if (item.needsThumb && mediaInspector != null) {
                thumbTotal++
                if (mediaInspector.hasCachedThumbnail(item.node)) thumbDone++
            }
            if (item.needsPreview && previewProvider != null) {
                previewTotal++
                if (previewProvider.hasCachedPreview(item.node)) previewDone++
            }
        }
        return MediaGenerationSnapshot(
            metaTotal = metaTotal,
            metaDone = metaDone,
            thumbTotal = thumbTotal,
            thumbDone = thumbDone,
            previewTotal = previewTotal,
            previewDone = previewDone,
            lastUpdatedMillis = System.currentTimeMillis(),
        )
    }

    private fun collectMediaNodes(): List<MediaNode> {
        val result = mutableListOf<MediaNode>()
        fun walk(dir: DavNodeHandle?, depth: Int) {
            if (cancelRequested || shutdownRequested || dir == null || !dir.info.isDirectory) return
            if (depth > MAX_SCAN_DEPTH) return
            val children = runCatching { dir.listChildren() }.getOrDefault(emptyList())
            for (child in children) {
                if (cancelRequested || shutdownRequested) return
                val info = child.info
                if (info.isDirectory) {
                    walk(child, depth + 1)
                } else {
                    val mime = info.mimeType.lowercase(Locale.US)
                    val isImg = mime.startsWith("image/")
                    val isVid = mime.startsWith("video/")
                    val isAud = mime.startsWith("audio/")
                    if (isImg || isVid || isAud) {
                        result.add(MediaNode(child, isImg, isVid, isAud))
                    }
                }
            }
        }
        walk(storage.resolve(emptyList()), depth = 0)
        return result
    }

    companion object {
        private const val MAX_SCAN_DEPTH = 12
    }
}
