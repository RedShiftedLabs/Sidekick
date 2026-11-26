package com.genymobile.scrcpy.companion.engine.localadb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.Executors

data class LocalAdbEndpoint(
    val host: InetAddress,
    val port: Int,
    val serviceName: String,
)

/**
 * Discovers Android Wireless Debugging mDNS services (_adb-tls-connect._tcp and
 * _adb-tls-pairing._tcp) while strictly filtering out non-local LAN addresses so
 * rogue mDNS announcements on public Wi-Fi cannot hijack local ADB traffic.
 */
class WirelessAdbDiscovery(context: Context) {

    companion object {
        private const val TAG = "WirelessAdbDiscovery"
        const val SERVICE_CONNECT = "_adb-tls-connect._tcp"
        const val SERVICE_PAIRING = "_adb-tls-pairing._tcp"

        /**
         * Returns true only if [address] is loopback or belongs to one of this device's own
         * network interfaces. Rejects external peers on the same Wi-Fi network.
         */
        fun isLocalDeviceAddress(
            address: InetAddress,
            localAddresses: Set<ByteArray>? = null,
        ): Boolean {
            if (address.isLoopbackAddress) {
                return true
            }
            val targetBytes = address.address
            val owned = localAddresses ?: collectLocalInterfaceAddresses()
            return owned.any { it.contentEquals(targetBytes) }
        }

        fun collectLocalInterfaceAddresses(): Set<ByteArray> {
            val result = mutableSetOf<ByteArray>()
            runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
                while (ifaces.hasMoreElements()) {
                    val iface = ifaces.nextElement()
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        result.add(addrs.nextElement().address)
                    }
                }
            }
            return result
        }
    }

    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val resolveExecutor = Executors.newSingleThreadExecutor()

    suspend fun discoverConnectEndpoint(timeoutMs: Long = 3500L): LocalAdbEndpoint? {
        return discoverFirst(SERVICE_CONNECT, timeoutMs)
    }

    suspend fun discoverPairingEndpoint(timeoutMs: Long = 10_000L): LocalAdbEndpoint? {
        return discoverFirst(SERVICE_PAIRING, timeoutMs)
    }

    private suspend fun discoverFirst(serviceType: String, timeoutMs: Long): LocalAdbEndpoint? {
        val manager = nsdManager ?: return null
        val deferred = CompletableDeferred<LocalAdbEndpoint>()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "Discovery start failed for $serviceType: $errorCode")
                deferred.cancel()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}

            override fun onDiscoveryStarted(serviceType: String) {}

            override fun onDiscoveryStopped(serviceType: String) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                resolveService(manager, serviceInfo) { endpoint ->
                    if (!deferred.isCompleted) {
                        deferred.complete(endpoint)
                    }
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
        }

        runCatching {
            manager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            Log.w(TAG, "discoverServices failed for $serviceType", it)
            return null
        }

        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            runCatching { manager.stopServiceDiscovery(listener) }
        }
    }

    fun observeConnectService(): Flow<LocalAdbEndpoint> = callbackFlow {
        val manager = nsdManager
        if (manager == null) {
            close()
            return@callbackFlow
        }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "observeConnectService start failed: $errorCode")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                resolveService(manager, serviceInfo) { endpoint ->
                    trySend(endpoint)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
        }

        runCatching {
            manager.discoverServices(SERVICE_CONNECT, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            close(it)
            return@callbackFlow
        }

        awaitClose {
            runCatching { manager.stopServiceDiscovery(listener) }
        }
    }

    private fun resolveService(
        manager: NsdManager,
        serviceInfo: NsdServiceInfo,
        onResolved: (LocalAdbEndpoint) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}

                override fun onServiceUpdated(updated: NsdServiceInfo) {
                    val hosts = updated.hostAddresses
                    val port = updated.port
                    val localHost = hosts.firstOrNull { isLocalDeviceAddress(it) }
                    if (localHost != null && port in 1..65535) {
                        runCatching { manager.unregisterServiceInfoCallback(this) }
                        onResolved(LocalAdbEndpoint(localHost, port, updated.serviceName))
                    } else if (hosts.isNotEmpty()) {
                        Log.w(TAG, "Rejected non-local mDNS endpoint ${hosts.firstOrNull()} for ${updated.serviceType}")
                    }
                }

                override fun onServiceLost() {}

                override fun onServiceInfoCallbackUnregistered() {}
            }
            runCatching {
                manager.registerServiceInfoCallback(serviceInfo, resolveExecutor, callback)
            }
        } else {
            @Suppress("DEPRECATION")
            manager.resolveService(
                serviceInfo,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}

                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        val host = resolved.host ?: return
                        val port = resolved.port
                        if (isLocalDeviceAddress(host) && port in 1..65535) {
                            onResolved(LocalAdbEndpoint(host, port, resolved.serviceName))
                        } else {
                            Log.w(TAG, "Rejected non-local mDNS endpoint $host for ${resolved.serviceType}")
                        }
                    }
                },
            )
        }
    }
}
