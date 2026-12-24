package com.instanthotspot.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.util.concurrent.Executors

data class AdbEndpoint(
    val host: String,
    val port: Int,
    val serviceName: String,
)

/**
 * Discovers the phone's own Wireless Debugging pairing and connect ports
 * using Android's built-in NsdManager (zero extra dependencies).
 */
class AdbMdnsDiscovery(context: Context) {
    private val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val executor = Executors.newSingleThreadExecutor()

    private val _pairingEndpoint = MutableStateFlow<AdbEndpoint?>(null)
    val pairingEndpoint: StateFlow<AdbEndpoint?> = _pairingEndpoint.asStateFlow()

    private val _connectEndpoint = MutableStateFlow<AdbEndpoint?>(null)
    val connectEndpoint: StateFlow<AdbEndpoint?> = _connectEndpoint.asStateFlow()

    private var started = false
    private val activeCallbacks = mutableListOf<Any>()

    private val pairingListener = makeListener(SERVICE_PAIRING, _pairingEndpoint)
    private val connectListener = makeListener(SERVICE_CONNECT, _connectEndpoint)

    fun start() {
        if (started) return
        started = true
        runCatching { nsd.discoverServices(SERVICE_PAIRING, NsdManager.PROTOCOL_DNS_SD, pairingListener) }
        runCatching { nsd.discoverServices(SERVICE_CONNECT, NsdManager.PROTOCOL_DNS_SD, connectListener) }
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { nsd.stopServiceDiscovery(pairingListener) }
        runCatching { nsd.stopServiceDiscovery(connectListener) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            synchronized(activeCallbacks) {
                for (cb in activeCallbacks) {
                    @Suppress("UNCHECKED_CAST")
                    runCatching { nsd.unregisterServiceInfoCallback(cb as NsdManager.ServiceInfoCallback) }
                }
                activeCallbacks.clear()
            }
        }
        _pairingEndpoint.value = null
        _connectEndpoint.value = null
    }

    private fun makeListener(
        serviceType: String,
        target: MutableStateFlow<AdbEndpoint?>,
    ): NsdManager.DiscoveryListener = object : NsdManager.DiscoveryListener {
        override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {}
        override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
        override fun onDiscoveryStarted(serviceType: String?) {}
        override fun onDiscoveryStopped(serviceType: String?) {}

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            resolveEndpoint(serviceInfo, target)
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            if (target.value?.serviceName == serviceInfo.serviceName) {
                target.value = null
            }
        }
    }

    private fun resolveEndpoint(info: NsdServiceInfo, target: MutableStateFlow<AdbEndpoint?>) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val cb = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
                override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                    val host = pickHost(serviceInfo) ?: return
                    if (serviceInfo.port > 0) {
                        target.value = AdbEndpoint(host, serviceInfo.port, serviceInfo.serviceName)
                    }
                }
                override fun onServiceLost() {
                    if (target.value?.serviceName == info.serviceName) {
                        target.value = null
                    }
                }
                override fun onServiceInfoCallbackUnregistered() {}
            }
            synchronized(activeCallbacks) { activeCallbacks.add(cb) }
            runCatching { nsd.registerServiceInfoCallback(info, executor, cb) }
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {}
                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        val host = serviceInfo.host?.hostAddress ?: return
                        if (serviceInfo.port > 0) {
                            target.value = AdbEndpoint(host, serviceInfo.port, serviceInfo.serviceName)
                        }
                    }
                })
            }
        }
    }

    private fun pickHost(info: NsdServiceInfo): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val addrs = info.hostAddresses
            val ipv4 = addrs.firstOrNull { it is Inet4Address } ?: addrs.firstOrNull()
            return ipv4?.hostAddress
        }
        @Suppress("DEPRECATION")
        return info.host?.hostAddress
    }

    companion object {
        const val SERVICE_PAIRING = "_adb-tls-pairing._tcp."
        const val SERVICE_CONNECT = "_adb-tls-connect._tcp."
    }
}
