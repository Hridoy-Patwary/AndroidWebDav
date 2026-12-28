package com.example.webdav

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale

data class DavNodeInfo(
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModifiedMillis: Long,
    val mimeType: String,
    val etag: String,
)

interface DavNodeHandle {
    val info: DavNodeInfo
    val backingFile: File? get() = null
    val contentUri: android.net.Uri? get() = null
    fun listChildren(): List<DavNodeHandle>
    fun openInputStream(): InputStream?
    fun openOutputStream(): OutputStream?
    fun createFile(name: String, mimeType: String): DavNodeHandle?
    fun createDirectory(name: String): DavNodeHandle?
    fun deleteRecursively(): Boolean
    fun moveTo(targetParent: DavNodeHandle, targetName: String, overwrite: Boolean): Boolean
    fun copyTo(targetParent: DavNodeHandle, targetName: String, overwrite: Boolean): Boolean
}

interface DavStorage {
    val displayName: String
    val isSafBacked: Boolean
    fun resolve(pathSegments: List<String>): DavNodeHandle?
    fun resolveParentAndName(pathSegments: List<String>): Pair<DavNodeHandle, String>?
}

fun guessMimeType(name: String, isDirectory: Boolean): String {
    if (isDirectory) return "httpd/unix-directory"
    val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
    if (ext.isEmpty()) return "application/octet-stream"
    val mapped = runCatching { MimeTypeMap.getSingleton()?.getMimeTypeFromExtension(ext) }.getOrNull()
    return mapped ?: when (ext) {
        "txt", "log" -> "text/plain"
        "html", "htm" -> "text/html"
        "md", "markdown" -> "text/markdown"
        "json" -> "application/json"
        "xml" -> "application/xml"
        "csv" -> "text/csv"
        "pdf" -> "application/pdf"
        "zip" -> "application/zip"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "mp4" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "mp3" -> "audio/mpeg"
        "flac" -> "audio/flac"
        else -> "application/octet-stream"
    }
}

class FileDavStorage(
    private val rootDir: File,
    override val displayName: String,
) : DavStorage {
    override val isSafBacked: Boolean = false
    private val rootCanonical: String by lazy {
        if (!rootDir.exists()) {
            rootDir.mkdirs()
        }
        rootDir.canonicalPath
    }

    override fun resolve(pathSegments: List<String>): DavNodeHandle? {
        val target = resolveFile(pathSegments) ?: return null
        if (!target.exists()) return null
        return FileNodeHandle(target, if (pathSegments.isEmpty()) "" else target.name)
    }

    override fun resolveParentAndName(pathSegments: List<String>): Pair<DavNodeHandle, String>? {
        if (pathSegments.isEmpty()) return null
        val name = pathSegments.last()
        if (name.isBlank() || name == "." || name == ".." || name.contains('/') || name.contains('\\')) {
            return null
        }
        val parentFile = resolveFile(pathSegments.dropLast(1)) ?: return null
        if (!parentFile.exists() || !parentFile.isDirectory) return null
        return FileNodeHandle(parentFile, if (pathSegments.size == 1) "" else parentFile.name) to name
    }

    private fun resolveFile(pathSegments: List<String>): File? {
        var current = File(rootCanonical)
        for (segment in pathSegments) {
            if (segment.isBlank() || segment == "." || segment == ".." || segment.contains('/') || segment.contains('\\')) {
                return null
            }
            current = File(current, segment)
        }
        val canonical = runCatching { current.canonicalPath }.getOrNull() ?: return null
        if (canonical != rootCanonical && !canonical.startsWith(rootCanonical + File.separator)) {
            return null
        }
        return current
    }

    private inner class FileNodeHandle(
        val file: File,
        private val overrideName: String,
    ) : DavNodeHandle {
        override val backingFile: File
            get() = file

        override val info: DavNodeInfo
            get() {
                val isDir = file.isDirectory
                val length = if (isDir) 0L else file.length()
                val mod = file.lastModified()
                val display = overrideName.ifEmpty { file.name }
                return DavNodeInfo(
                    name = display,
                    isDirectory = isDir,
                    size = length,
                    lastModifiedMillis = mod,
                    mimeType = guessMimeType(display, isDir),
                    etag = "\"${length}-${mod}\"",
                )
            }

        override fun listChildren(): List<DavNodeHandle> {
            if (!file.isDirectory) return emptyList()
            val children = file.listFiles() ?: return emptyList()
            return children
                .sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase(Locale.US) }))
                .map { FileNodeHandle(it, it.name) }
        }

        override fun openInputStream(): InputStream? {
            if (!file.exists() || file.isDirectory) return null
            return runCatching { FileInputStream(file) }.getOrNull()
        }

        override fun openOutputStream(): OutputStream? {
            if (file.isDirectory) return null
            return runCatching { FileOutputStream(file, false) }.getOrNull()
        }

        override fun createFile(name: String, mimeType: String): DavNodeHandle? {
            if (!file.isDirectory) return null
            val child = File(file, name)
            if (child.exists()) {
                return if (child.isFile) FileNodeHandle(child, name) else null
            }
            return if (runCatching { child.createNewFile() }.getOrDefault(false)) {
                FileNodeHandle(child, name)
            } else {
                null
            }
        }

        override fun createDirectory(name: String): DavNodeHandle? {
            if (!file.isDirectory) return null
            val child = File(file, name)
            if (child.exists()) return null
            return if (child.mkdir()) FileNodeHandle(child, name) else null
        }

        override fun deleteRecursively(): Boolean {
            if (!file.exists()) return false
            return file.deleteRecursively()
        }

        override fun moveTo(targetParent: DavNodeHandle, targetName: String, overwrite: Boolean): Boolean {
            val destParent = (targetParent as? FileNodeHandle)?.file ?: return false
            if (!destParent.isDirectory) return false
            val dest = File(destParent, targetName)
            if (dest.exists()) {
                if (!overwrite) return false
                if (!dest.deleteRecursively()) return false
            }
            if (file.renameTo(dest)) return true
            if (copyTo(targetParent, targetName, overwrite = true)) {
                return deleteRecursively()
            }
            return false
        }

        override fun copyTo(targetParent: DavNodeHandle, targetName: String, overwrite: Boolean): Boolean {
            val destParent = (targetParent as? FileNodeHandle)?.file ?: return false
            if (!destParent.isDirectory) return false
            val dest = File(destParent, targetName)
            if (dest.canonicalPath == file.canonicalPath) return true
            if (dest.exists()) {
                if (!overwrite) return false
                if (!dest.deleteRecursively()) return false
            }
            return copyFileRecursive(file, dest)
        }

        private fun copyFileRecursive(src: File, dst: File): Boolean {
            return if (src.isDirectory) {
                if (!dst.mkdirs() && !dst.isDirectory) return false
                val children = src.listFiles() ?: return true
                children.all { child -> copyFileRecursive(child, File(dst, child.name)) }
            } else {
                runCatching {
                    FileInputStream(src).use { input ->
                        FileOutputStream(dst).use { output ->
                            input.copyTo(output, 64 * 1024)
                        }
                    }
                    true
                }.getOrDefault(false)
            }
        }
    }
}

class SafDavStorage(
    context: Context,
    private val treeUri: Uri,
    override val displayName: String,
) : DavStorage {
    override val isSafBacked: Boolean = true
    private val resolver: ContentResolver = context.contentResolver
    private val rootDocId: String = DocumentsContract.getTreeDocumentId(treeUri)

    override fun resolve(pathSegments: List<String>): DavNodeHandle? {
        var current = queryNodeById(rootDocId, overrideName = "") ?: return null
        for (segment in pathSegments) {
            if (segment.isBlank() || segment == "." || segment == "..") return null
            if (!current.info.isDirectory) return null
            current = findChild(current.docId, segment) ?: return null
        }
        return current
    }

    override fun resolveParentAndName(pathSegments: List<String>): Pair<DavNodeHandle, String>? {
        if (pathSegments.isEmpty()) return null
        val name = pathSegments.last()
        if (name.isBlank() || name == "." || name == ".." || name.contains('/') || name.contains('\\')) {
            return null
        }
        val parent = resolve(pathSegments.dropLast(1)) ?: return null
        if (!parent.info.isDirectory) return null
        return parent to name
    }

    private fun queryNodeById(docId: String, overrideName: String? = null): SafNodeHandle? {
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        return runCatching {
            resolver.query(docUri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val name = overrideName ?: (cursor.getString(1) ?: "")
                val mime = cursor.getString(2) ?: "application/octet-stream"
                val size = if (cursor.isNull(3)) 0L else cursor.getLong(3)
                val lastMod = if (cursor.isNull(4)) 0L else cursor.getLong(4)
                val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                SafNodeHandle(
                    docId = cursor.getString(0) ?: docId,
                    parentDocId = null,
                    info = DavNodeInfo(
                        name = name,
                        isDirectory = isDir,
                        size = if (isDir) 0L else size,
                        lastModifiedMillis = lastMod,
                        mimeType = if (isDir) "httpd/unix-directory" else guessMimeType(name, false),
                        etag = "\"${size}-${lastMod}\"",
                    ),
                )
            }
        }.getOrNull()
    }

    private fun findChild(parentDocId: String, targetName: String): SafNodeHandle? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        return runCatching {
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(1) ?: continue
                    if (name == targetName) {
                        val docId = cursor.getString(0) ?: continue
                        val mime = cursor.getString(2) ?: "application/octet-stream"
                        val size = if (cursor.isNull(3)) 0L else cursor.getLong(3)
                        val lastMod = if (cursor.isNull(4)) 0L else cursor.getLong(4)
                        val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                        return@use SafNodeHandle(
                            docId = docId,
                            parentDocId = parentDocId,
                            info = DavNodeInfo(
                                name = name,
                                isDirectory = isDir,
                                size = if (isDir) 0L else size,
                                lastModifiedMillis = lastMod,
                                mimeType = if (isDir) "httpd/unix-directory" else guessMimeType(name, false),
                                etag = "\"${size}-${lastMod}\"",
                            ),
                        )
                    }
                }
                null
            }
        }.getOrNull()
    }

    private inner class SafNodeHandle(
        val docId: String,
        val parentDocId: String?,
        override val info: DavNodeInfo,
    ) : DavNodeHandle {
        private val docUri: Uri
            get() = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)

        override val contentUri: Uri
            get() = docUri

        override fun listChildren(): List<DavNodeHandle> {
            if (!info.isDirectory) return emptyList()
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            )
            val items = mutableListOf<SafNodeHandle>()
            runCatching {
                resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val childId = cursor.getString(0) ?: continue
                        val name = cursor.getString(1) ?: continue
                        val mime = cursor.getString(2) ?: "application/octet-stream"
                        val size = if (cursor.isNull(3)) 0L else cursor.getLong(3)
                        val lastMod = if (cursor.isNull(4)) 0L else cursor.getLong(4)
                        val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                        items.add(
                            SafNodeHandle(
                                docId = childId,
                                parentDocId = docId,
                                info = DavNodeInfo(
                                    name = name,
                                    isDirectory = isDir,
                                    size = if (isDir) 0L else size,
                                    lastModifiedMillis = lastMod,
                                    mimeType = if (isDir) "httpd/unix-directory" else guessMimeType(name, false),
                                    etag = "\"${size}-${lastMod}\"",
                                ),
                            )
                        )
                    }
                }
            }
            return items.sortedWith(compareBy<SafNodeHandle>({ !it.info.isDirectory }, { it.info.name.lowercase(Locale.US) }))
        }

        override fun openInputStream(): InputStream? {
            if (info.isDirectory) return null
            return runCatching { resolver.openInputStream(docUri) }.getOrNull()
        }

        override fun openOutputStream(): OutputStream? {
            if (info.isDirectory) return null
            return runCatching { resolver.openOutputStream(docUri, "wt") }.getOrNull()
        }

        override fun createFile(name: String, mimeType: String): DavNodeHandle? {
            if (!info.isDirectory) return null
            val existing = findChild(docId, name)
            if (existing != null) {
                return if (!existing.info.isDirectory) existing else null
            }
            // Using application/octet-stream prevents DocumentsProvider from appending extra extensions.
            val createdUri = runCatching {
                DocumentsContract.createDocument(resolver, docUri, "application/octet-stream", name)
            }.getOrNull() ?: return null
            val newDocId = DocumentsContract.getDocumentId(createdUri)
            return queryNodeById(newDocId, overrideName = name)?.let {
                SafNodeHandle(it.docId, docId, it.info)
            }
        }

        override fun createDirectory(name: String): DavNodeHandle? {
            if (!info.isDirectory) return null
            if (findChild(docId, name) != null) return null
            val createdUri = runCatching {
                DocumentsContract.createDocument(
                    resolver,
                    docUri,
                    DocumentsContract.Document.MIME_TYPE_DIR,
                    name,
                )
            }.getOrNull() ?: return null
            val newDocId = DocumentsContract.getDocumentId(createdUri)
            return queryNodeById(newDocId, overrideName = name)?.let {
                SafNodeHandle(it.docId, docId, it.info)
            }
        }

        override fun deleteRecursively(): Boolean {
            return runCatching { DocumentsContract.deleteDocument(resolver, docUri) }.getOrDefault(false)
        }

        override fun moveTo(targetParent: DavNodeHandle, targetName: String, overwrite: Boolean): Boolean {
            val destParent = targetParent as? SafNodeHandle ?: return false
            if (!destParent.info.isDirectory) return false

            val existing = findChild(destParent.docId, targetName)
            if (existing != null) {
                if (existing.docId == docId) return true
                if (!overwrite) return false
                if (!existing.deleteRecursively()) return false
            }

            if (parentDocId == destParent.docId) {
                val renamed = runCatching {
                    DocumentsContract.renameDocument(resolver, docUri, targetName)
                }.getOrNull()
                if (renamed != null) return true
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && parentDocId != null && info.name == targetName) {
                val srcParentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
                val dstParentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, destParent.docId)
                val moved = runCatching {
                    DocumentsContract.moveDocument(resolver, docUri, srcParentUri, dstParentUri)
                }.getOrNull()
                if (moved != null) return true
            }

            if (copyTo(targetParent, targetName, overwrite = true)) {
                return deleteRecursively()
            }
            return false
        }

        override fun copyTo(targetParent: DavNodeHandle, targetName: String, overwrite: Boolean): Boolean {
            val destParent = targetParent as? SafNodeHandle ?: return false
            if (!destParent.info.isDirectory) return false
            val existing = findChild(destParent.docId, targetName)
            if (existing != null) {
                if (existing.docId == docId) return true
                if (!overwrite) return false
                if (!existing.deleteRecursively()) return false
            }
            return copyRecursiveSaf(this, destParent, targetName)
        }

        private fun copyRecursiveSaf(
            src: SafNodeHandle,
            destParent: SafNodeHandle,
            targetName: String,
        ): Boolean {
            return if (src.info.isDirectory) {
                val newDir = destParent.createDirectory(targetName) as? SafNodeHandle ?: return false
                src.listChildren().all { child ->
                    copyRecursiveSaf(child as SafNodeHandle, newDir, child.info.name)
                }
            } else {
                val newFile = destParent.createFile(targetName, src.info.mimeType) ?: return false
                val input = src.openInputStream() ?: return false
                val output = newFile.openOutputStream() ?: run {
                    input.close()
                    return false
                }
                runCatching {
                    input.use { inp ->
                        output.use { out ->
                            inp.copyTo(out, 64 * 1024)
                        }
                    }
                    true
                }.getOrDefault(false)
            }
        }
    }
}
