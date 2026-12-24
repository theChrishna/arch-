package com.instanthotspot.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.instanthotspot.adb.AdbMdnsDiscovery
import com.instanthotspot.adb.AdbPairingManager
import com.instanthotspot.adb.HelperBinderHolder
import com.instanthotspot.adb.HelperClient
import com.instanthotspot.adb.HelperLauncher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Restarts the detached hotspot helper automatically after boot + first unlock:
 * 1. If not paired or helper is already running, does nothing.
 * 2. If WRITE_SECURE_SETTINGS is missing, shows one notification explaining what to do.
 * 3. If no Wi-Fi is connected, shows one notification explaining to connect to Wi-Fi,
 *    and waits for Wi-Fi via ConnectivityManager.NetworkCallback.
 * 4. Once Wi-Fi connects: turns Wireless debugging ON, discovers the connect port,
 *    starts the detached helper, and turns Wireless debugging back OFF in finally.
 *
 * Writes non-secret trace lines to filesDir/reboot_recovery.log so reboot behavior
 * can always be verified even after logcat rolls off.
 */
object RebootRecoveryManager {
    private const val TAG = "IH_BOOT"
    private const val CHANNEL_ID = "ih_reboot_recovery"
    private const val NOTIFICATION_ID = 3001
    private const val SETTING_ADB_WIFI = "adb_wifi_enabled"
    private const val MDNS_TIMEOUT_MS = 15_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inProgress = AtomicBoolean(false)
    private val waitingForWifi = AtomicBoolean(false)
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null

    private fun log(context: Context, msg: String) {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val line = "[$ts] $msg"
        Log.i(TAG, msg)
        runCatching {
            val f = File(context.filesDir, "reboot_recovery.log")
            f.appendText("$line\n")
        }
    }

    fun hasWriteSecureSettings(context: Context): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_SECURE_SETTINGS,
        ) == PackageManager.PERMISSION_GRANTED

    private fun isWifiConnected(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val allNetworks = cm.allNetworks
        return allNetworks.any { net ->
            val caps = cm.getNetworkCapabilities(net)
            caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }
    }

    fun onBootCompleted(context: Context) {
        val appCtx = context.applicationContext
        log(appCtx, "BOOT_COMPLETED received")

        val pairing = AdbPairingManager(appCtx)
        val (paired, pairErr) = pairing.checkPairingState()
        log(appCtx, "Pairing state check: paired=$paired err=${pairErr ?: "none"}")
        if (!paired) {
            if (pairErr != null) {
                showNotification(
                    appCtx,
                    "Instant Hotspot: re-pairing needed",
                    pairErr,
                )
            }
            return
        }

        if (HelperBinderHolder.getAliveBinder() != null) {
            log(appCtx, "Helper already running; nothing to do")
            cancelNotification(appCtx)
            return
        }

        if (!hasWriteSecureSettings(appCtx)) {
            log(appCtx, "WRITE_SECURE_SETTINGS not granted")
            showNotification(
                appCtx,
                "Instant Hotspot needs one-time setup",
                "Open the app and tap Start Helper once to enable automatic restart after reboot.",
            )
            return
        }

        if (isWifiConnected(appCtx)) {
            log(appCtx, "Wi-Fi is connected after boot; attempting auto-start")
            attemptAutoStart(appCtx)
        } else {
            log(appCtx, "No Wi-Fi after boot; showing notification and waiting for Wi-Fi")
            showNotification(
                appCtx,
                "Instant Hotspot needs Wi-Fi to restart",
                "Connect to a trusted Wi-Fi network to restart automatically, or turn on Wireless debugging and tap Start Helper.",
            )
            registerWifiWatcher(appCtx)
        }
    }

    private fun registerWifiWatcher(context: Context) {
        if (!waitingForWifi.compareAndSet(false, true)) return
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                log(context, "Wi-Fi became available; triggering auto-start")
                unregisterWifiWatcher(context)
                attemptAutoStart(context)
            }
        }
        wifiCallback = cb
        runCatching {
            cm.registerNetworkCallback(request, cb)
        }.onFailure { err ->
            waitingForWifi.set(false)
            wifiCallback = null
            log(context, "Failed to register Wi-Fi callback: ${err.message}")
        }
    }

    private fun unregisterWifiWatcher(context: Context) {
        val cb = wifiCallback ?: return
        wifiCallback = null
        waitingForWifi.set(false)
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    private fun attemptAutoStart(context: Context) {
        if (!inProgress.compareAndSet(false, true)) return
        scope.launch {
            var weTurnedOnAdbWifi = false
            val discovery = AdbMdnsDiscovery(context)
            try {
                if (HelperBinderHolder.getAliveBinder() != null) {
                    log(context, "Helper already alive before auto-start")
                    cancelNotification(context)
                    return@launch
                }

                val pairing = AdbPairingManager(context)
                val (paired, pairErr) = pairing.checkPairingState()
                if (!paired) {
                    log(context, "Abort auto-start: not paired (${pairErr ?: "flag false"})")
                    showNotification(
                        context,
                        "Instant Hotspot: re-pairing needed",
                        pairErr ?: "Open Instant Hotspot and pair over Wireless debugging.",
                    )
                    return@launch
                }

                val prevSetting = runCatching {
                    Settings.Global.getInt(context.contentResolver, SETTING_ADB_WIFI, 0)
                }.getOrDefault(0)
                log(context, "Previous adb_wifi_enabled=$prevSetting")

                if (prevSetting == 0) {
                    val ok = runCatching {
                        Settings.Global.putInt(context.contentResolver, SETTING_ADB_WIFI, 1)
                    }.getOrElse { err ->
                        log(context, "Failed to enable adb_wifi_enabled: ${err.message}")
                        false
                    }
                    if (!ok) {
                        showNotification(
                            context,
                            "Instant Hotspot could not restart",
                            "Could not turn on Wireless debugging automatically. Open the app and tap Start Helper.",
                        )
                        return@launch
                    }
                    weTurnedOnAdbWifi = true
                    log(context, "Turned Wireless debugging ON")
                }

                // Wait for Android to advertise the local Wireless debugging connect port.
                discovery.start()
                val endpoint = withTimeoutOrNull(MDNS_TIMEOUT_MS) {
                    discovery.connectEndpoint.firstOrNull { it != null }
                }
                if (endpoint == null) {
                    log(context, "Timed out waiting for _adb-tls-connect._tcp. (untrusted Wi-Fi or Wireless debugging disabled)")
                    showNotification(
                        context,
                        "Instant Hotspot needs Wireless debugging",
                        "Make sure this Wi-Fi is trusted for Wireless debugging, then open the app and tap Start Helper.",
                    )
                    return@launch
                }

                log(context, "Discovered ADB endpoint ${endpoint.host}:${endpoint.port}; launching helper")
                val helperClient = HelperClient()
                val launcher = HelperLauncher(context, helperClient)
                val res = launcher.startDetached(endpoint.host, endpoint.port)
                res.fold(
                    onSuccess = { ping ->
                        log(context, "AUTO-START SUCCESS pid=${ping.pid}")
                        cancelNotification(context)
                    },
                    onFailure = { err ->
                        log(context, "AUTO-START FAILED: ${err.javaClass.simpleName}: ${err.message}")
                        showNotification(
                            context,
                            "Instant Hotspot could not restart",
                            "Open the app and tap Start Helper. (${err.message?.take(80) ?: "unknown error"})",
                        )
                    },
                )
            } finally {
                discovery.stop()
                if (weTurnedOnAdbWifi) {
                    delay(300)
                    runCatching {
                        Settings.Global.putInt(context.contentResolver, SETTING_ADB_WIFI, 0)
                        log(context, "Turned Wireless debugging back OFF")
                    }.onFailure { err ->
                        log(context, "Failed to turn Wireless debugging back OFF: ${err.message}")
                    }
                }
                inProgress.set(false)
            }
        }
    }

    private fun showNotification(context: Context, title: String, text: String) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Instant Hotspot Recovery",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "Alerts when the hotspot helper needs help restarting after a reboot"
        }
        nm.createNotificationChannel(channel)

        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val pending = launch?.let {
            PendingIntent.getActivity(context, 1, it, PendingIntent.FLAG_IMMUTABLE)
        }

        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pending)
            .build()
        runCatching { nm.notify(NOTIFICATION_ID, notif) }
    }

    private fun cancelNotification(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.cancel(NOTIFICATION_ID) }
    }
}
