package com.example.desktop.network

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.InetSocketAddress
import java.net.Socket

class DesktopNetworkMonitor {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _isOnline = MutableStateFlow(checkCurrentConnectivity())
    val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()

    init {
        scope.launch {
            while (isActive) {
                val reachable = checkCurrentConnectivity()
                if (_isOnline.value != reachable) {
                    _isOnline.value = reachable
                }
                delay(4_000L)
            }
        }
    }

    fun checkCurrentConnectivity(): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("data-1bc56-default-rtdb.firebaseio.com", 443), 2_500)
                true
            }
        } catch (_: Exception) {
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("8.8.8.8", 53), 2_000)
                    true
                }
            } catch (_: Exception) {
                false
            }
        }
    }
}
