package com.example.ui

import android.app.Application
import android.net.Uri
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.ServerConfig
import com.example.data.ServerPreferences
import com.example.network.LocalIpInfo
import com.example.network.LocalNetworkHelper
import com.example.service.ServerRuntimeSnapshot
import com.example.service.WebDavService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class FolderAccessInfo(
    val isSafGranted: Boolean,
    val visibleItemCount: Int,
    val needsSafHintOnAndroid11Plus: Boolean,
)

data class MainUiState(
    val config: ServerConfig = ServerConfig(),
    val runtime: ServerRuntimeSnapshot = ServerRuntimeSnapshot(),
    val ipAddresses: List<LocalIpInfo> = emptyList(),
    val folderAccess: FolderAccessInfo = FolderAccessInfo(
        isSafGranted = false,
        visibleItemCount = 0,
        needsSafHintOnAndroid11Plus = false,
    ),
) {
    val primaryIp: String? get() = ipAddresses.firstOrNull()?.address
    val activePort: Int get() = if (runtime.isRunning) runtime.port else config.port
    val primaryUrl: String? get() = primaryIp?.let { "http://$it:$activePort" }
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = ServerPreferences(application)
    private val folderAccessFlow = MutableStateFlow(
        FolderAccessInfo(isSafGranted = false, visibleItemCount = 0, needsSafHintOnAndroid11Plus = false)
    )

    val uiState: StateFlow<MainUiState> = combine(
        prefs.configFlow,
        WebDavService.runtimeState,
        LocalNetworkHelper.observeLocalIpAddresses(application),
        folderAccessFlow,
    ) { config, runtime, ips, access ->
        MainUiState(
            config = config,
            runtime = runtime,
            ipAddresses = ips,
            folderAccess = access,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = MainUiState(),
    )

    init {
        viewModelScope.launch {
            prefs.configFlow.collect { config ->
                refreshFolderAccessInfo(config)
            }
        }
    }

    fun refreshFolderAccess() {
        refreshFolderAccessInfo(uiState.value.config)
    }

    private fun refreshFolderAccessInfo(config: ServerConfig) {
        viewModelScope.launch(Dispatchers.IO) {
            val context = getApplication<Application>()
            val storage = ServerPreferences.buildStorage(context, config)
            val root = storage.resolve(emptyList())
            val count = root?.listChildren()?.size ?: 0
            val needsHint = !storage.isSafBacked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
            folderAccessFlow.value = FolderAccessInfo(
                isSafGranted = storage.isSafBacked,
                visibleItemCount = count,
                needsSafHintOnAndroid11Plus = needsHint,
            )
        }
    }

    fun startServer() {
        WebDavService.clearError()
        WebDavService.start(getApplication())
    }

    fun stopServer() {
        WebDavService.stop(getApplication())
    }

    fun toggleServer() {
        if (uiState.value.runtime.isRunning) {
            stopServer()
        } else {
            startServer()
        }
    }

    fun onFolderSelected(uri: Uri) {
        viewModelScope.launch {
            val context = getApplication<Application>()
            ServerPreferences.takePersistablePermission(context, uri)
            val name = ServerPreferences.extractFolderDisplayName(context, uri)
            prefs.setFolderUri(uri, name)
            WebDavService.restartIfRunning(context)
        }
    }

    fun resetToDefaultDownloads() {
        viewModelScope.launch {
            prefs.resetToDefaultDownloads()
            WebDavService.restartIfRunning(getApplication())
        }
    }

    fun updatePort(port: Int) {
        viewModelScope.launch {
            prefs.setPort(port)
            WebDavService.restartIfRunning(getApplication())
        }
    }

    fun setReadOnly(readOnly: Boolean) {
        viewModelScope.launch {
            prefs.setReadOnly(readOnly)
            WebDavService.restartIfRunning(getApplication())
        }
    }

    fun setServerMode(mode: com.example.data.ServerMode) {
        viewModelScope.launch {
            prefs.setServerMode(mode)
            WebDavService.restartIfRunning(getApplication())
        }
    }

    fun clearError() {
        WebDavService.clearError()
    }
}
