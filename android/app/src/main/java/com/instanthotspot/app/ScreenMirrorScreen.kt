package com.instanthotspot.app

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import java.net.Inet4Address
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.instanthotspot.adb.HelperBinderHolder
import com.instanthotspot.adb.HelperClient
import com.instanthotspot.ble.BleCrypto
import com.instanthotspot.ble.BlePairingStore
import com.instanthotspot.ble.BleStateBus
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun ScreenMirrorScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val helperClient = remember { HelperClient() }
    val prefs = remember { context.getSharedPreferences("ih_mirror", Context.MODE_PRIVATE) }
    val bleState by BleStateBus.state.collectAsState()

    var host by remember {
        mutableStateOf(
            prefs.getString("mac_host", "").orEmpty().ifBlank {
                context.getSharedPreferences("ih_remote_input", Context.MODE_PRIVATE)
                    .getString("mac_host", "").orEmpty()
            },
        )
    }
    var portText by remember { mutableStateOf(prefs.getInt("mac_port", 49560).toString()) }
    var highQuality by remember { mutableStateOf(prefs.getBoolean("high_quality_v2", true)) }
    var usbMode by remember { mutableStateOf(prefs.getBoolean("usb_mode_v1", false)) }
    var helperAlive by remember { mutableStateOf(HelperBinderHolder.getAliveBinder() != null) }
    var mirroring by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("Off") }
    var errorText by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(bleState.macEndpointHost) {
        val h = bleState.macEndpointHost?.trim().orEmpty()
        if (h.isNotEmpty() && h != host.trim()) {
            host = h
            prefs.edit().putString("mac_host", h).apply()
        }
    }

    // Auto-discover the paired Mac's live IPv4 on LAN/hotspot via Bonjour (_ihmirror._tcp.)
    // so the user never has to type the IP when switching Wi-Fi or when BLE is on the other device.
    DisposableEffect(context) {
        val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType?.contains("_ihmirror._tcp") != true) return
                @Suppress("DEPRECATION")
                nsd.resolveService(
                    serviceInfo,
                    object : NsdManager.ResolveListener {
                        override fun onResolveFailed(si: NsdServiceInfo, err: Int) {}
                        override fun onServiceResolved(si: NsdServiceInfo) {
                            val chosen = if (Build.VERSION.SDK_INT >= 34) {
                                val addrs = si.hostAddresses
                                addrs.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                                    ?: addrs.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                            } else {
                                @Suppress("DEPRECATION")
                                si.host
                            } ?: return
                            val foundIp = chosen.hostAddress?.substringBefore('%') ?: return
                            val foundPort = if (si.port > 0) si.port else 49560
                            val isIpv4 = chosen is Inet4Address
                            // Prefer IPv4 over IPv6 and replace any stale saved IP immediately.
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                if ((isIpv4 || host.isBlank() || host.contains(':')) && !mirroring) {
                                    host = foundIp
                                    portText = foundPort.toString()
                                    prefs.edit()
                                        .putString("mac_host", foundIp)
                                        .putInt("mac_port", foundPort)
                                        .apply()
                                }
                            }
                        }
                    },
                )
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        runCatching { nsd.discoverServices("_ihmirror._tcp.", NsdManager.PROTOCOL_DNS_SD, listener) }
        onDispose { runCatching { nsd.stopServiceDiscovery(listener) } }
    }

    LaunchedEffect(Unit) {
        while (true) {
            helperAlive = HelperBinderHolder.getAliveBinder() != null
            if (helperAlive) {
                helperClient.getMirrorStatus().onSuccess { st ->
                    mirroring = st.running
                    statusText = st.status
                    errorText = st.error.takeIf { it.isNotBlank() }
                }
            } else {
                mirroring = false
                statusText = "Helper stopped"
            }
            delay(1000L)
        }
    }

    fun currentPort(): Int = portText.toIntOrNull() ?: 49560

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Screen Mirroring",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            TextButton(onClick = onBack) {
                Text("Back")
            }
        }

        if (!helperAlive) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
            ) {
                Text(
                    text = "Helper is stopped. Start the helper (or re-pair Wireless debugging) from the main screen to use Screen Mirroring.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }

        Text(
            text = "Turn on 'Screen mirroring' in your Mac menu bar first, then tap Start. Supports touch, drag, scroll, keyboard typing, Back, Home, and Recents.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("USB‑C mode (wired, optional)", style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = "Uses 127.0.0.1 over adb reverse for locked 60 fps & <1 ms lag. Tap 'USB‑C' on Mac first.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = usbMode,
                enabled = !mirroring,
                onCheckedChange = { enabled ->
                    usbMode = enabled
                    prefs.edit().putBoolean("usb_mode_v1", enabled).apply()
                },
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = if (usbMode) "127.0.0.1 (USB‑C)" else host,
                onValueChange = { if (!usbMode) host = it },
                label = { Text("Mac IP") },
                singleLine = true,
                enabled = !mirroring && !usbMode,
                modifier = Modifier.weight(1.5f),
            )
            OutlinedTextField(
                value = portText,
                onValueChange = { portText = it.filter(Char::isDigit).take(5) },
                label = { Text("Port") },
                singleLine = true,
                enabled = !mirroring,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(0.9f),
            )
        }

        OutlinedButton(
            onClick = {
                highQuality = !highQuality
                prefs.edit().putBoolean("high_quality_v2", highQuality).apply()
            },
            enabled = !mirroring,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (highQuality) "Quality: Native Retina (1080×2340 · H.264 8 Mbps · 60 fps UDP)" else "Quality: Smooth (up to 1600 px · H.264 5 Mbps · 60 fps UDP)")
        }

        Button(
            onClick = {
                scope.launch {
                    if (mirroring) {
                        helperClient.stopMirror()
                        mirroring = false
                        statusText = "Stopped"
                        errorText = null
                    } else {
                        val cleanHost = if (usbMode) "127.0.0.1" else host.trim()
                        val port = currentPort()
                        if (!usbMode) {
                            prefs.edit().putString("mac_host", cleanHost).putInt("mac_port", port).apply()
                        } else {
                            prefs.edit().putInt("mac_port", port).apply()
                        }
                        val masterKey = BlePairingStore(context).readDeviceKey()
                        if (masterKey == null) {
                            errorText = "Pair with your Mac first"
                            return@launch
                        }
                        val derived = BleCrypto.hkdfSha256(
                            ikm = masterKey,
                            salt = "IH-MIRROR-SALT-V1".toByteArray(Charsets.UTF_8),
                            info = "IH-MIRROR-KEY-V1".toByteArray(Charsets.UTF_8),
                        )
                        masterKey.fill(0)
                        val maxDim = if (highQuality) 2400 else 1600
                        val bitrate = if (usbMode) 16_000_000 else if (highQuality) 8_000_000 else 5_000_000
                        val res = helperClient.startMirror(
                            host = cleanHost,
                            port = port,
                            deviceName = Build.MODEL ?: "Android",
                            maxDim = maxDim,
                            bitrate = bitrate,
                            derivedKey = derived,
                        )
                        derived.fill(0)
                        res.onSuccess { ok ->
                            if (ok) {
                                mirroring = true
                                statusText = "Connecting..."
                                errorText = null
                            } else {
                                errorText = "Helper refused start (check IP/helper version)"
                            }
                        }.onFailure { err ->
                            errorText = err.message ?: err.javaClass.simpleName
                        }
                    }
                }
            },
            enabled = helperAlive,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (mirroring) "Stop Mirroring" else "Start Mirroring")
        }

        Text(
            text = "Status: $statusText",
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
        )
        if (!errorText.isNullOrBlank()) {
            Text(
                text = "Error: $errorText",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Text(
            text = "Note: Banking, UPI, DRM video, and password screens appear black because Android blocks capturing FLAG_SECURE windows.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
