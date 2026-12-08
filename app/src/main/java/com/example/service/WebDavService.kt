package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.data.ServerConfig
import com.example.data.ServerPreferences
import com.example.network.LocalNetworkHelper
import com.example.webdav.DavActivityEvent
import com.example.webdav.WebDavServer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking

data class ServerRuntimeSnapshot(
    val isRunning: Boolean = false,
    val port: Int = 8080,
    val readOnly: Boolean = false,
    val folderName: String = "Downloads",
    val requestCount: Long = 0L,
    val recentEvents: List<DavActivityEvent> = emptyList(),
    val errorMessage: String? = null,
)

class WebDavService : Service() {

    private var server: WebDavServer? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopServerAndService()
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                stopServerOnly()
                startServerInForeground()
                return START_STICKY
            }
            else -> {
                startServerInForeground()
                return START_STICKY
            }
        }
    }

    private fun startServerInForeground() {
        createNotificationChannel()
        val config = runBlocking { ServerPreferences(applicationContext).configFlow.first() }
        val storage = ServerPreferences.buildStorage(applicationContext, config)

        val primaryIp = LocalNetworkHelper.getLocalIpAddresses(applicationContext).firstOrNull()?.address
        val urlText = if (primaryIp != null) "http://$primaryIp:${config.port}" else "Port ${config.port}"

        val notification = buildNotification(
            contentText = "${storage.displayName} • $urlText",
        )
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            },
        )

        if (server?.isRunning == true) return

        acquireWifiLock()
        val newServer = WebDavServer(
            port = config.port,
            storage = storage,
            readOnly = config.readOnly,
            onActivity = { event ->
                _runtimeState.update { current ->
                    current.copy(
                        recentEvents = (listOf(event) + current.recentEvents).take(12),
                    )
                }
            },
            onRequestCountChanged = { count ->
                _runtimeState.update { it.copy(requestCount = count) }
            },
        )

        try {
            newServer.start()
            server = newServer
            _runtimeState.value = ServerRuntimeSnapshot(
                isRunning = true,
                port = config.port,
                readOnly = config.readOnly,
                folderName = storage.displayName,
                requestCount = 0L,
                recentEvents = emptyList(),
                errorMessage = null,
            )
        } catch (e: Exception) {
            releaseWifiLock()
            val message = e.localizedMessage ?: "Failed to start server on port ${config.port}"
            _runtimeState.value = ServerRuntimeSnapshot(
                isRunning = false,
                port = config.port,
                readOnly = config.readOnly,
                folderName = storage.displayName,
                errorMessage = "Could not bind port ${config.port}: $message",
            )
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun stopServerOnly() {
        server?.stop()
        server = null
        releaseWifiLock()
        _runtimeState.update { it.copy(isRunning = false) }
    }

    private fun stopServerAndService() {
        stopServerOnly()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopServerOnly()
        super.onDestroy()
    }

    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wifiManager.createWifiLock(mode, "DAVShare:WebDavLock").apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }
    }

    private fun releaseWifiLock() {
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.notif_channel_desc)
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, WebDavService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
            .addAction(
                android.R.drawable.ic_media_pause,
                getString(R.string.notif_stop_action),
                stopIntent,
            )
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "webdav_server_channel"
        private const val NOTIFICATION_ID = 1042

        const val ACTION_START = "com.example.action.START_WEBDAV"
        const val ACTION_STOP = "com.example.action.STOP_WEBDAV"
        const val ACTION_RESTART = "com.example.action.RESTART_WEBDAV"

        private val _runtimeState = MutableStateFlow(ServerRuntimeSnapshot())
        val runtimeState: StateFlow<ServerRuntimeSnapshot> = _runtimeState.asStateFlow()

        fun clearError() {
            _runtimeState.update { it.copy(errorMessage = null) }
        }

        fun start(context: Context) {
            val intent = Intent(context, WebDavService::class.java).apply { action = ACTION_START }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, WebDavService::class.java).apply { action = ACTION_STOP }
            context.startService(intent)
        }

        fun restartIfRunning(context: Context) {
            if (_runtimeState.value.isRunning) {
                val intent = Intent(context, WebDavService::class.java).apply { action = ACTION_RESTART }
                ContextCompat.startForegroundService(context, intent)
            }
        }
    }
}
