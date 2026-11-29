package com.alipay.pi.service.adb

import android.annotation.SuppressLint
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

data class DiscoveredAdbDevice(
    val serviceName: String,
    val host: String,
    val port: Int,
    val displayName: String = serviceName
)

/**
 * Discovers ADB devices on the local network via mDNS (NsdManager).
 *
 * Supports two service types:
 * - `_adb-tls-connect._tcp.` — Android 11+ wireless debugging (TLS)
 * - `_adb._tcp.` — Classic ADB
 */
@Singleton
class AdbDeviceDiscovery @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "AdbDeviceDiscovery"
        private const val SERVICE_TYPE_TLS = "_adb-tls-connect._tcp."
        private const val SERVICE_TYPE_CLASSIC = "_adb._tcp."
    }

    private val nsdManager by lazy { context.getSystemService(Context.NSD_SERVICE) as NsdManager }

    private val _discoveredDevices = MutableStateFlow<List<DiscoveredAdbDevice>>(emptyList())
    val discoveredDevices: StateFlow<List<DiscoveredAdbDevice>> = _discoveredDevices.asStateFlow()

    private val _isDiscovering = MutableStateFlow(false)
    val isDiscovering: StateFlow<Boolean> = _isDiscovering.asStateFlow()

    private var discoveryListenerTls: NsdManager.DiscoveryListener? = null
    private var discoveryListenerClassic: NsdManager.DiscoveryListener? = null
    private val resolveQueue = mutableListOf<NsdServiceInfo>()
    private var isResolving = false

    fun startDiscovery() {
        if (_isDiscovering.value) return
        stopDiscovery()
        _isDiscovering.value = true
        _discoveredDevices.value = emptyList()

        discoveryListenerTls = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                Log.d(TAG, "TLS discovery started")
            }
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                Log.d(TAG, "TLS service found: ${serviceInfo.serviceName}")
                resolveService(serviceInfo)
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                Log.d(TAG, "TLS service lost: ${serviceInfo.serviceName}")
                _discoveredDevices.update { devices ->
                    devices.filter { it.serviceName != serviceInfo.serviceName }
                }
            }
            override fun onDiscoveryStopped(serviceType: String) {
                Log.d(TAG, "TLS discovery stopped")
            }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.e(TAG, "TLS discovery start failed: $errorCode")
                _isDiscovering.value = false
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.e(TAG, "TLS discovery stop failed: $errorCode")
            }
        }

        discoveryListenerClassic = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                Log.d(TAG, "Classic service found: ${serviceInfo.serviceName}")
                resolveService(serviceInfo)
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                _discoveredDevices.update { devices ->
                    devices.filter { it.serviceName != serviceInfo.serviceName }
                }
            }
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }

        try {
            nsdManager.discoverServices(SERVICE_TYPE_TLS, NsdManager.PROTOCOL_DNS_SD, discoveryListenerTls)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start TLS discovery", e)
        }

        try {
            nsdManager.discoverServices(SERVICE_TYPE_CLASSIC, NsdManager.PROTOCOL_DNS_SD, discoveryListenerClassic)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start classic discovery", e)
        }
    }

    fun stopDiscovery() {
        discoveryListenerTls?.let {
            try { nsdManager.stopServiceDiscovery(it) } catch (e: Exception) {
                Log.w(TAG, "Error stopping TLS discovery", e)
            }
        }
        discoveryListenerClassic?.let {
            try { nsdManager.stopServiceDiscovery(it) } catch (e: Exception) {
                Log.w(TAG, "Error stopping classic discovery", e)
            }
        }
        discoveryListenerTls = null
        discoveryListenerClassic = null
        synchronized(resolveQueue) {
            resolveQueue.clear()
            isResolving = false
        }
        _isDiscovering.value = false
    }

    private fun resolveService(serviceInfo: NsdServiceInfo) {
        synchronized(resolveQueue) {
            resolveQueue.add(serviceInfo)
            if (!isResolving) {
                isResolving = true
                resolveNext()
            }
        }
    }

    private fun resolveNext() {
        if (!_isDiscovering.value) return
        val info: NsdServiceInfo
        synchronized(resolveQueue) {
            info = resolveQueue.removeFirstOrNull() ?: run {
                isResolving = false
                return
            }
        }

        @Suppress("DEPRECATION")
        nsdManager.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "Resolve failed for ${serviceInfo.serviceName}: $errorCode")
                resolveNext()
            }

            @SuppressLint("NewApi")
            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                val host = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    serviceInfo.hostAddresses.firstOrNull()?.hostAddress
                } else {
                    @Suppress("DEPRECATION")
                    serviceInfo.host?.hostAddress
                } ?: run {
                    resolveNext()
                    return
                }
                val port = serviceInfo.port
                val device = DiscoveredAdbDevice(
                    serviceName = serviceInfo.serviceName,
                    host = host,
                    port = port,
                    displayName = serviceInfo.serviceName
                )
                Log.i(TAG, "Resolved: ${device.displayName} -> $host:$port")
                _discoveredDevices.update { devices ->
                    val existing = devices.mapIndexed { index, d ->
                        if (d.serviceName == device.serviceName) index else -1
                    }.firstOrNull { it >= 0 }
                    if (existing != null) {
                        devices.toMutableList().apply { set(existing, device) }
                    } else {
                        devices + device
                    }
                }
                resolveNext()
            }
        })
    }
}