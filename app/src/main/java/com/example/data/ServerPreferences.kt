package com.example.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.webdav.DavStorage
import com.example.webdav.FileDavStorage
import com.example.webdav.SafDavStorage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "davshare_prefs")

data class ServerConfig(
    val folderTreeUri: String? = null,
    val folderDisplayName: String = "Downloads",
    val port: Int = 8080,
    val readOnly: Boolean = false,
    val serverMode: ServerMode = ServerMode.BOTH,
)

class ServerPreferences(private val context: Context) {

    private object Keys {
        val FOLDER_TREE_URI = stringPreferencesKey("folder_tree_uri")
        val FOLDER_NAME = stringPreferencesKey("folder_name")
        val PORT = intPreferencesKey("port")
        val READ_ONLY = booleanPreferencesKey("read_only")
        val SERVER_MODE = stringPreferencesKey("server_mode")
    }

    val configFlow: Flow<ServerConfig> = context.dataStore.data.map { prefs ->
        ServerConfig(
            folderTreeUri = prefs[Keys.FOLDER_TREE_URI],
            folderDisplayName = prefs[Keys.FOLDER_NAME] ?: "Downloads",
            port = prefs[Keys.PORT] ?: 8080,
            readOnly = prefs[Keys.READ_ONLY] ?: false,
            serverMode = ServerMode.fromKey(prefs[Keys.SERVER_MODE]),
        )
    }

    suspend fun setFolderUri(uri: Uri, displayName: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.FOLDER_TREE_URI] = uri.toString()
            prefs[Keys.FOLDER_NAME] = displayName
        }
    }

    suspend fun resetToDefaultDownloads() {
        context.dataStore.edit { prefs ->
            prefs.remove(Keys.FOLDER_TREE_URI)
            prefs[Keys.FOLDER_NAME] = "Downloads"
        }
    }

    suspend fun setPort(port: Int) {
        context.dataStore.edit { prefs ->
            prefs[Keys.PORT] = port.coerceIn(1024, 65535)
        }
    }

    suspend fun setReadOnly(readOnly: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.READ_ONLY] = readOnly
        }
    }

    suspend fun setServerMode(mode: ServerMode) {
        context.dataStore.edit { prefs ->
            prefs[Keys.SERVER_MODE] = mode.storageKey
        }
    }

    companion object {
        fun getDefaultDownloadsDir() =
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

        fun getDownloadsPickerInitialUri(): Uri =
            DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents",
                "primary:Download",
            )

        fun extractFolderDisplayName(context: Context, treeUri: Uri): String {
            val docUri = DocumentsContract.buildDocumentUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri),
            )
            runCatching {
                context.contentResolver.query(
                    docUri,
                    arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val name = cursor.getString(0)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
            val treeId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull().orEmpty()
            val tail = treeId.substringAfter(':', treeId).substringAfterLast('/').trim()
            return tail.ifEmpty { "Selected Folder" }
        }

        fun hasPersistedUriPermission(context: Context, treeUri: Uri): Boolean {
            return context.contentResolver.persistedUriPermissions.any { perm ->
                perm.uri == treeUri && perm.isReadPermission
            }
        }

        fun takePersistablePermission(context: Context, uri: Uri) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, flags)
            }.onFailure {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
            }
        }

        fun buildStorage(context: Context, config: ServerConfig): DavStorage {
            val uriStr = config.folderTreeUri
            if (!uriStr.isNullOrBlank()) {
                val uri = Uri.parse(uriStr)
                if (hasPersistedUriPermission(context, uri)) {
                    return SafDavStorage(context, uri, config.folderDisplayName)
                }
            }
            return FileDavStorage(getDefaultDownloadsDir(), "Downloads")
        }
    }
}
