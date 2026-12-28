package com.example.webdav

import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class PlaybackProgress(
    val positionSec: Double,
    val durationSec: Double,
    val updatedAtMillis: Long,
) {
    val isCompleted: Boolean
        get() = durationSec > 0.0 && positionSec >= (durationSec - minOf(5.0, durationSec * 0.04))

    val percent: Double
        get() = if (durationSec > 0.0) (positionSec / durationSec * 100.0).coerceIn(0.0, 100.0) else 0.0
}

/**
 * Persistent store for video/audio playback progress ("how much was watched"),
 * scoped per shared folder so progress survives browser refreshes, LAN clients, and server restarts.
 */
class PlaybackProgressStore(
    private val backingFile: File?,
    private val storageScope: String = "default",
) {
    private val progressByKey = ConcurrentHashMap<String, PlaybackProgress>()
    private val lock = Any()

    init {
        loadFromDisk()
    }

    fun getProgress(itemPath: String): PlaybackProgress? {
        return progressByKey[scopedKey(ItemTagStore.normalizePath(itemPath))]
    }

    fun setProgress(itemPath: String, positionSec: Double, durationSec: Double): PlaybackProgress? {
        val norm = ItemTagStore.normalizePath(itemPath)
        val safeDur = if (durationSec.isFinite() && durationSec > 0.0) durationSec else 0.0
        val safePos = if (positionSec.isFinite() && positionSec > 0.0) {
            if (safeDur > 0.0) positionSec.coerceAtMost(safeDur) else positionSec
        } else {
            0.0
        }

        synchronized(lock) {
            val key = scopedKey(norm)
            if (safePos < 1.0 && safeDur <= 0.0) {
                progressByKey.remove(key)
                saveToDiskLocked()
                return null
            }
            if (safePos < 1.0) {
                progressByKey.remove(key)
                saveToDiskLocked()
                return null
            }
            val entry = PlaybackProgress(
                positionSec = safePos,
                durationSec = safeDur,
                updatedAtMillis = System.currentTimeMillis(),
            )
            progressByKey[key] = entry
            saveToDiskLocked()
            return entry
        }
    }

    fun clearProgress(itemPath: String) {
        val norm = ItemTagStore.normalizePath(itemPath)
        synchronized(lock) {
            if (progressByKey.remove(scopedKey(norm)) != null) {
                saveToDiskLocked()
            }
        }
    }

    fun onRename(oldPath: String, newPath: String) {
        val oldNorm = ItemTagStore.normalizePath(oldPath)
        val newNorm = ItemTagStore.normalizePath(newPath)
        if (oldNorm == newNorm || oldNorm == "/") return
        val oldExact = scopedKey(oldNorm)
        val oldPrefix = scopedKey("$oldNorm/")
        val updates = mutableListOf<Pair<String, PlaybackProgress>>()
        var changed = false

        synchronized(lock) {
            val iter = progressByKey.entries.iterator()
            while (iter.hasNext()) {
                val (k, v) = iter.next()
                when {
                    k == oldExact -> {
                        iter.remove()
                        updates.add(scopedKey(newNorm) to v)
                        changed = true
                    }
                    k.startsWith(oldPrefix) -> {
                        iter.remove()
                        val suffix = k.removePrefix(oldPrefix)
                        updates.add(scopedKey("$newNorm/$suffix") to v)
                        changed = true
                    }
                }
            }
            for ((nk, nv) in updates) {
                progressByKey[nk] = nv
            }
            if (changed) saveToDiskLocked()
        }
    }

    fun onDelete(itemPath: String) {
        val norm = ItemTagStore.normalizePath(itemPath)
        if (norm == "/") return
        val exact = scopedKey(norm)
        val prefix = scopedKey("$norm/")
        var changed = false
        synchronized(lock) {
            val iter = progressByKey.entries.iterator()
            while (iter.hasNext()) {
                val k = iter.next().key
                if (k == exact || k.startsWith(prefix)) {
                    iter.remove()
                    changed = true
                }
            }
            if (changed) saveToDiskLocked()
        }
    }

    private fun scopedKey(normalizedPath: String): String = "$storageScope|$normalizedPath"

    private fun loadFromDisk() {
        val file = backingFile ?: return
        if (!file.exists() || file.length() == 0L) return
        runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val keys = root.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val obj = root.optJSONObject(k) ?: continue
                val pos = obj.optDouble("pos", 0.0)
                val dur = obj.optDouble("dur", 0.0)
                val ts = obj.optLong("ts", 0L)
                if (pos > 0.0 && pos.isFinite()) {
                    progressByKey[k] = PlaybackProgress(
                        positionSec = pos,
                        durationSec = if (dur.isFinite() && dur > 0.0) dur else 0.0,
                        updatedAtMillis = ts,
                    )
                }
            }
        }
    }

    private fun saveToDiskLocked() {
        val file = backingFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val root = JSONObject()
            for ((k, p) in progressByKey) {
                val obj = JSONObject()
                    .put("pos", p.positionSec)
                    .put("dur", p.durationSec)
                    .put("ts", p.updatedAtMillis)
                root.put(k, obj)
            }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }
}
