package com.alipay.pi.service.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.NetworkInterface
import javax.inject.Inject
import javax.inject.Singleton

enum class WirelessAdbService(internal val serviceType: String) {
    CONNECTION("_adb-tls-connect._tcp."),
    PAIRING("_adb-tls-pairing._tcp.")
}

/** Finds Android wireless debugging services advertised by this device. */
@Singleton
class AdbDeviceDiscovery @Inject constructor(@param:ApplicationContext private val context: Context) {
    internal suspend fun connectionPort(): Int? {
        if (!DeviceDebugSettings.supportsWireless || DeviceDebugSettings.wirelessDebugging(context) == false) return null
        return withTimeoutOrNull(2_000L) {
            localPorts(WirelessAdbService.CONNECTION).firstOrNull { it.size == 1 }?.single()
        }
    }

    @Suppress("DEPRECATION")
    internal fun localPorts(service: WirelessAdbService): Flow<Set<Int>> = callbackFlow {
        val manager = context.getSystemService(NsdManager::class.java)
        if (manager == null) {
            close()
            return@callbackFlow
        }
        val lock = Any()
        val pending = ArrayDeque<NsdServiceInfo>()
        val found = mutableMapOf<String, NsdServiceInfo>()
        val ports = mutableMapOf<String, Int>()
        var resolving = false
        var stopped = false

        fun resolveNext() {
            if (resolving || stopped) return
            val serviceInfo = pending.removeFirstOrNull() ?: return
            resolving = true
            fun finish(port: Int?): Unit = synchronized(lock) {
                resolving = false
                if (!stopped && found[serviceInfo.serviceName] === serviceInfo && port != null) {
                    ports[serviceInfo.serviceName] = port
                    trySend(ports.values.toSet())
                }
                resolveNext()
            }
            try {
                manager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = finish(null)

                    override fun onServiceResolved(info: NsdServiceInfo) {
                        val addresses = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            info.hostAddresses
                        } else {
                            listOfNotNull(info.host)
                        }
                        // Code security: LAN advertisements only select a port on this device.
                        finish(info.port.takeIf { it in 1..65535 && addresses.any(::isLocalAdbAddress) })
                    }
                })
            } catch (_: RuntimeException) {
                finish(null)
            }
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { close() }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit

            override fun onServiceFound(info: NsdServiceInfo) {
                synchronized(lock) {
                    if (stopped || found.size >= 32 || info.serviceName in found) return
                    found[info.serviceName] = info
                    pending.addLast(info)
                    resolveNext()
                }
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                synchronized(lock) {
                    found.remove(info.serviceName)
                    pending.removeAll { it.serviceName == info.serviceName }
                    if (ports.remove(info.serviceName) != null) trySend(ports.values.toSet())
                }
            }
        }

        trySend(emptySet())
        try {
            manager.discoverServices(service.serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: RuntimeException) {
            close()
        }
        awaitClose {
            synchronized(lock) { stopped = true; pending.clear() }
            runCatching { manager.stopServiceDiscovery(listener) }
        }
    }
}

internal fun isLocalAdbAddress(address: InetAddress): Boolean =
    !address.isAnyLocalAddress && !address.isMulticastAddress &&
        runCatching { NetworkInterface.getByInetAddress(address) != null }.getOrDefault(false)
