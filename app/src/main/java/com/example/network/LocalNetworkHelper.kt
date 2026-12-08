package com.example.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.net.Inet4Address
import java.net.NetworkInterface

data class LocalIpInfo(
    val address: String,
    val interfaceLabel: String,
    val isWifiOrLan: Boolean,
)

object LocalNetworkHelper {

    fun getLocalIpAddresses(context: Context): List<LocalIpInfo> {
        val results = LinkedHashMap<String, LocalIpInfo>()

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null) {
            val activeNetwork = cm.activeNetwork
            val caps = activeNetwork?.let { cm.getNetworkCapabilities(it) }
            val lp = activeNetwork?.let { cm.getLinkProperties(it) }
            if (lp != null && caps != null) {
                val isWifiOrEth = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                if (isWifiOrEth) {
                    val label = if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) "Wi-Fi" else "Ethernet"
                    extractIpv4FromLinkProperties(lp, label, isWifiOrLan = true, results)
                }
            }
        }

        // Also scan all up interfaces (catches Wi-Fi hotspot / USB tethering / secondary interfaces)
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.lowercase()
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("tun") || name.startsWith("ppp")) {
                    continue
                }
                val label = when {
                    name.startsWith("wlan") -> "Wi-Fi"
                    name.startsWith("ap") || name.startsWith("swlan") -> "Hotspot"
                    name.startsWith("eth") -> "Ethernet"
                    name.startsWith("rndis") || name.startsWith("usb") -> "USB Tethering"
                    else -> nif.name
                }
                val addresses = nif.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val host = addr.hostAddress ?: continue
                        if (!results.containsKey(host)) {
                            results[host] = LocalIpInfo(
                                address = host,
                                interfaceLabel = label,
                                isWifiOrLan = name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("ap") || name.startsWith("swlan"),
                            )
                        }
                    }
                }
            }
        }

        return results.values.sortedByDescending { it.isWifiOrLan }
    }

    private fun extractIpv4FromLinkProperties(
        lp: LinkProperties,
        label: String,
        isWifiOrLan: Boolean,
        out: MutableMap<String, LocalIpInfo>,
    ) {
        for (linkAddr in lp.linkAddresses) {
            val addr = linkAddr.address
            if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                val host = addr.hostAddress ?: continue
                out[host] = LocalIpInfo(host, label, isWifiOrLan)
            }
        }
    }

    fun observeLocalIpAddresses(context: Context): Flow<List<LocalIpInfo>> = callbackFlow {
        trySend(getLocalIpAddresses(context))
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) {
            close()
            return@callbackFlow
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                trySend(getLocalIpAddresses(context))
            }

            override fun onLost(network: Network) {
                trySend(getLocalIpAddresses(context))
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                trySend(getLocalIpAddresses(context))
            }
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        runCatching { cm.registerNetworkCallback(request, callback) }
        awaitClose {
            runCatching { cm.unregisterNetworkCallback(callback) }
        }
    }
}
