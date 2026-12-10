package dev.seeksoul.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Tells whether the phone has a network at all, so reconnecting waits for one instead of failing. */
class NetworkMonitor(context: Context) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val _online = MutableStateFlow(runCatching { manager.activeNetwork != null }.getOrDefault(true))
    val online: StateFlow<Boolean> = _online.asStateFlow()

    init {
        // Registered for the life of the app, so it is never unregistered.
        runCatching {
            manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { _online.value = true }
                override fun onLost(network: Network) { _online.value = false }
            })
        }.onFailure {
            // Without the callback we can't tell: say "online" so a retry is still made.
            AppLog.w("Could not watch the network state", it)
            _online.value = true
        }
    }
}
