package com.syna.assistant.intelligence

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONObject

/**
 * Monitors network transport and validated internet reachability.
 */
class NetworkMonitor(private val context: Context) {

    data class NetworkState(
        val connected: Boolean,
        val connectionType: String,
        val internetValidated: Boolean
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("connected", connected)
            put("connectionType", connectionType)
            put("internetValidated", internetValidated)
        }
    }

    fun getState(): NetworkState {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return NetworkState(false, "Offline", false)
            val caps = cm.getNetworkCapabilities(network) ?: return NetworkState(false, "Offline", false)

            val type = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
                else -> "Other"
            }
            val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            NetworkState(hasInternet, type, validated)
        } catch (_: Exception) {
            NetworkState(false, "Unknown", false)
        }
    }
}
