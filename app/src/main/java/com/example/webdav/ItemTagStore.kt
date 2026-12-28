package com.example.webdav

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Persistent tag store for files and folders served by DAVShare.
 * Keys are normalized absolute WebDAV paths scoped by [storageScope].
 */
class ItemTagStore(
    private val backingFile: File?,
    private val storageScope: String = "default",
) {
    // Map of scopedKey ("<scope>|/path") -> ordered list of tags
    private val tagsByKey = ConcurrentHashMap<String, List<String>>()
    private val lock = Any()

    init {
        loadFromDisk()
    }

    fun getTags(itemPath: String): List<String> {
        val norm = normalizePath(itemPath)
        return tagsByKey[scopedKey(norm)] ?: emptyList()
    }

    fun setTags(itemPath: String, rawTags: List<String>): List<String> {
        val norm = normalizePath(itemPath)
        val cleaned = sanitizeTagList(rawTags)
        synchronized(lock) {
            if (cleaned.isEmpty()) {
                tagsByKey.remove(scopedKey(norm))
            } else {
                tagsByKey[scopedKey(norm)] = cleaned
            }
            saveToDiskLocked()
        }
        return cleaned
    }

    /**
     * Returns all distinct tags within the current storage scope along with their item counts,
     * sorted by count descending then alphabetically.
     */
    fun getAllTagsWithCounts(): List<Pair<String, Int>> {
        val prefix = "$storageScope|"
        val counts = LinkedHashMap<String, Pair<String, Int>>() // lowercaseKey -> (displayLabel, count)
        for ((k, list) in tagsByKey) {
            if (!k.startsWith(prefix)) continue
            for (tag in list) {
                val lk = tag.lowercase(Locale.US)
                val existing = counts[lk]
                if (existing == null) {
                    counts[lk] = tag to 1
                } else {
                    counts[lk] = existing.first to (existing.second + 1)
                }
            }
        }
        return counts.values
            .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first.lowercase(Locale.US) })
    }

    /**
     * Returns normalized paths in the current storage scope that carry the given tag (case-insensitive).
     */
    fun findPathsByTag(tagQuery: String): List<String> {
        val target = normalizeSingleTag(tagQuery)?.lowercase(Locale.US) ?: return emptyList()
        val prefix = "$storageScope|"
        val matches = mutableListOf<String>()
        for ((k, list) in tagsByKey) {
            if (!k.startsWith(prefix)) continue
            if (list.any { it.lowercase(Locale.US) == target }) {
                matches.add(k.removePrefix(prefix))
            }
        }
        return matches.sorted()
    }

    fun onRename(oldPath: String, newPath: String) {
        val oldNorm = normalizePath(oldPath)
        val newNorm = normalizePath(newPath)
        if (oldNorm == newNorm || oldNorm == "/") return
        val oldPrefix = scopedKey("$oldNorm/")
        val oldExact = scopedKey(oldNorm)
        val updates = mutableListOf<Pair<String, List<String>>>()
        var changed = false

        synchronized(lock) {
            val iter = tagsByKey.entries.iterator()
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
                tagsByKey[nk] = nv
            }
            if (changed) saveToDiskLocked()
        }
    }

    fun onDelete(itemPath: String) {
        val norm = normalizePath(itemPath)
        if (norm == "/") return
        val exact = scopedKey(norm)
        val prefix = scopedKey("$norm/")
        var changed = false
        synchronized(lock) {
            val iter = tagsByKey.entries.iterator()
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
                val arr = root.optJSONArray(k) ?: continue
                val list = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    arr.optString(i, "").takeIf { it.isNotBlank() }?.let { list.add(it) }
                }
                if (list.isNotEmpty()) {
                    tagsByKey[k] = sanitizeTagList(list)
                }
            }
        }
    }

    private fun saveToDiskLocked() {
        val file = backingFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val root = JSONObject()
            for ((k, list) in tagsByKey) {
                if (list.isEmpty()) continue
                val arr = JSONArray()
                list.forEach { arr.put(it) }
                root.put(k, arr)
            }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }

    companion object {
        private const val MAX_TAGS_PER_ITEM = 20
        private const val MAX_TAG_LENGTH = 32

        fun normalizePath(rawPath: String): String {
            val segments = WebDavXml.decodePathSegments(rawPath)
            return if (segments.isEmpty()) "/" else "/${segments.joinToString("/")}"
        }

        fun normalizeSingleTag(raw: String): String? {
            val trimmed = raw
                .trim()
                .trimStart('#')
                .replace(Regex("[\\r\\n\\t]+"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (trimmed.isEmpty()) return null
            return trimmed.take(MAX_TAG_LENGTH)
        }

        fun sanitizeTagList(rawTags: List<String>): List<String> {
            val seen = HashSet<String>()
            val result = mutableListOf<String>()
            for (raw in rawTags) {
                val clean = normalizeSingleTag(raw) ?: continue
                val lk = clean.lowercase(Locale.US)
                if (seen.add(lk)) {
                    result.add(clean)
                    if (result.size >= MAX_TAGS_PER_ITEM) break
                }
            }
            return result
        }
    }
}
