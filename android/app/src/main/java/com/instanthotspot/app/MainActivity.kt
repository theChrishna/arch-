package com.instanthotspot.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.instanthotspot.ble.BleHotspotService
import com.instanthotspot.ble.BleStateBus
import com.instanthotspot.protocol.HotspotTransition
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private lateinit var controller: HotspotController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = HotspotController(this)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .safeDrawingPadding(),
                    ) {
                        InstantHotspotScreen(controller)
                    }
                }
            }
        }
    }
}

@Composable
private fun InstantHotspotScreen(controller: HotspotController) {
    val context = LocalContext.current
    val state by controller.uiState.collectAsState()
    val bleState by BleStateBus.state.collectAsState()
    val discoveredPair by controller.pairingEndpoint.collectAsState()
    val discoveredConnect by controller.connectEndpoint.collectAsState()
    val scope = rememberCoroutineScope()

    var pairHost by remember { mutableStateOf("127.0.0.1") }
    var pairPort by remember { mutableStateOf("") }
    var pairCode by remember { mutableStateOf("") }
    var connectHost by remember { mutableStateOf("127.0.0.1") }
    var connectPort by remember { mutableStateOf("") }
    var showRepairFields by remember { mutableStateOf(false) }
    var macCodeInput by remember { mutableStateOf("") }
    var showRemoteInput by remember { mutableStateOf(false) }
    var pendingConnectMac by remember { mutableStateOf(false) }
    var showWebcam by remember { mutableStateOf(false) }
    var webcamAutoStartToken by remember { mutableStateOf(0L) }
    var webcamRemoteStopToken by remember { mutableStateOf(0L) }
    var lastHandledWebcamSeq by remember { mutableStateOf(bleState.remoteWebcamCommandSeq) }
    var showNotifSync by remember { mutableStateOf(false) }
    var showScreenMirror by remember { mutableStateOf(false) }
    var bgHealth by remember { mutableStateOf(BackgroundReliability.readHealth(context)) }
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    com.instanthotspot.ble.BleStateBus.appInForeground = true
                    bgHealth = BackgroundReliability.readHealth(context)
                }
                Lifecycle.Event.ON_PAUSE -> {
                    com.instanthotspot.ble.BleStateBus.appInForeground = false
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            com.instanthotspot.ble.BleStateBus.appInForeground = false
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(bleState.remoteWebcamCommandSeq) {
        val seq = bleState.remoteWebcamCommandSeq
        if (seq > lastHandledWebcamSeq) {
            lastHandledWebcamSeq = seq
            if (bleState.remoteWebcamStart) {
                webcamAutoStartToken = seq
                showWebcam = true
            } else {
                webcamRemoteStopToken = seq
            }
        }
    }

    val requiredPermissions = remember {
        buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    fun hasBlePerms(): Boolean = requiredPermissions.all { perm ->
        perm == Manifest.permission.POST_NOTIFICATIONS ||
            ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    }

    var blePermsGranted by remember { mutableStateOf(hasBlePerms()) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        blePermsGranted = hasBlePerms()
        if (blePermsGranted) {
            BleHotspotService.start(context)
        }
    }

    LaunchedEffect(Unit) {
        controller.refreshStatus()
        if (hasBlePerms()) {
            BleHotspotService.start(context)
        } else if (requiredPermissions.isNotEmpty()) {
            permissionLauncher.launch(requiredPermissions.toTypedArray())
        }
    }

    LaunchedEffect(bleState.awaitingCodeEntry) {
        if (!bleState.awaitingCodeEntry) {
            macCodeInput = ""
        }
    }

    LaunchedEffect(state.hotspotState, state.transition, pendingConnectMac) {
        if (!pendingConnectMac) return@LaunchedEffect
        if (state.hotspotState.name == "ON" && state.transition != HotspotTransition.TURNING_OFF) {
            pendingConnectMac = false
            BleHotspotService.sendAction(context, BleHotspotService.ACTION_CONNECT_MAC_TO_HOTSPOT)
        } else if (state.transition == HotspotTransition.TURNING_OFF) {
            pendingConnectMac = false
        }
    }

    DisposableEffect(Unit) {
        controller.discovery.start()
        onDispose { controller.discovery.stop() }
    }

    LaunchedEffect(discoveredPair) {
        discoveredPair?.let {
            pairHost = it.host
            pairPort = it.port.toString()
        }
    }

    LaunchedEffect(discoveredConnect) {
        discoveredConnect?.let {
            connectHost = it.host
            connectPort = it.port.toString()
        }
    }

    val hotspotLabel = when (state.transition) {
        HotspotTransition.TURNING_ON -> "Turning on..."
        HotspotTransition.TURNING_OFF -> "Turning off..."
        HotspotTransition.NONE -> buildString {
            append(state.hotspotState.name)
            if (state.interfaces.isNotEmpty()) {
                append(" (${state.interfaces.joinToString()})")
            }
        }
    }

    if (showRemoteInput) {
        RemoteInputScreen(onBack = { showRemoteInput = false })
        return
    }

    if (showWebcam) {
        WebcamScreen(
            autoStartToken = webcamAutoStartToken,
            remoteStopToken = webcamRemoteStopToken,
            onBack = {
                webcamAutoStartToken = 0L
                showWebcam = false
            },
        )
        return
    }

    if (showNotifSync) {
        NotificationSyncScreen(onBack = { showNotifSync = false })
        return
    }

    if (showScreenMirror) {
        ScreenMirrorScreen(onBack = { showScreenMirror = false })
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "Instant Hotspot",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
        )

        // Setup checklist with ticks
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StepRow(done = state.paired, label = "Paired")
                StepRow(done = state.helperRunning, label = "Helper running")
                StepRow(done = state.autoStartGranted, label = "Auto-start permission (WRITE_SECURE_SETTINGS)")
                StepRow(done = bleState.advertising, label = "BLE active for Mac")
                StepRow(done = bgHealth.ignoringBatteryOptimizations, label = "Battery optimisation ignored")
                if (bgHealth.isSamsung) {
                    StepRow(
                        done = !bgHealth.backgroundRestricted && bgHealth.samsungNeverSleepingConfirmed,
                        label = "Samsung: Unrestricted & Never sleeping apps",
                    )
                }
            }
        }

        // Warning if any background reliability setting is missing (shown even when Ready)
        if (!bgHealth.allGood) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Keep working when closed or swiped away",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    if (!bgHealth.ignoringBatteryOptimizations) {
                        Text(
                            text = "• Battery optimisation is still ON. Android may kill the BLE service after you swipe the app away.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        Button(
                            onClick = { BackgroundReliability.requestIgnoreBatteryOptimizations(context) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Allow Ignore Battery Optimisation")
                        }
                    }
                    if (bgHealth.backgroundRestricted) {
                        Text(
                            text = "• Background usage is set to Restricted. Change Battery to Unrestricted in App info.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                    if (bgHealth.isSamsung) {
                        Text(
                            text = "On Samsung:\n1. Tap Open App Battery Settings → Battery → Unrestricted.\n2. Open Device Care → Battery → Background usage limits → Never sleeping apps → add Instant Hotspot.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = { BackgroundReliability.openAppBatterySettings(context) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("App Battery")
                            }
                            OutlinedButton(
                                onClick = { BackgroundReliability.openSamsungDeviceCare(context) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Device Care")
                            }
                        }
                        if (!bgHealth.samsungNeverSleepingConfirmed) {
                            Text(
                                text = "Android doesn't let apps read Samsung's Never sleeping list automatically. Confirm once you've added it:",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                            Button(
                                onClick = {
                                    BackgroundReliability.setNeverSleepingConfirmed(context, true)
                                    bgHealth = BackgroundReliability.readHealth(context)
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("I added it to Never sleeping apps")
                            }
                        }
                    }
                }
            }
        }

        // Big ready banner when both core steps are complete
        if (state.isReady) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                ),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Ready. You can use the hotspot now.",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
        } else if (state.paired && !state.helperRunning) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = if (state.helperWasRunning) "Helper stopped" else "Helper not running",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    Text(
                        text = "Turn on Wireless debugging on this phone, then tap Start Helper below. You usually do not need to re-pair.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
        }

        // Hotspot controls + live status
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = { scope.launch { controller.setHotspot(on = true) } },
                enabled = state.controlsEnabled,
                modifier = Modifier.weight(1f),
            ) {
                Text(if (state.transition == HotspotTransition.TURNING_ON) "Turning on..." else "ON")
            }
            OutlinedButton(
                onClick = { scope.launch { controller.setHotspot(on = false) } },
                enabled = state.controlsEnabled,
                modifier = Modifier.weight(1f),
            ) {
                Text(if (state.transition == HotspotTransition.TURNING_OFF) "Turning off..." else "OFF")
            }
            OutlinedButton(
                onClick = { scope.launch { controller.refreshStatus() } },
                enabled = state.controlsEnabled,
                modifier = Modifier.weight(1f),
            ) {
                Text("Status")
            }
        }

        if (bleState.paired) {
            Button(
                onClick = {
                    if (state.hotspotState.name == "ON") {
                        BleHotspotService.sendAction(context, BleHotspotService.ACTION_CONNECT_MAC_TO_HOTSPOT)
                    } else {
                        pendingConnectMac = true
                        scope.launch { controller.setHotspot(on = true) }
                    }
                },
                enabled = bleState.macConnected && !state.busy && state.transition != HotspotTransition.TURNING_OFF,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    when {
                        pendingConnectMac || state.transition == HotspotTransition.TURNING_ON -> "Turning on & connecting Mac..."
                        !bleState.macConnected -> "Connect Mac to Hotspot (BLE disconnected)"
                        state.hotspotState.name == "ON" -> "Connect Mac to Hotspot"
                        else -> "Turn ON & Connect Mac"
                    },
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                StatusRow("Hotspot", hotspotLabel)
                StatusRow(
                    "Helper",
                    if (state.helperRunning) {
                        "Running (PID ${state.helperPid}, started ${state.helperStartedAt})"
                    } else {
                        "Stopped"
                    },
                )
                StatusRow("Status updated", state.lastCheckedAt)
                StatusRow("Last result", state.lastResult)
                if (state.lastAdbEndpoint != "—") {
                    StatusRow("Last ADB", state.lastAdbEndpoint)
                }
                SelectionContainer {
                    StatusRow("Last error", state.lastError)
                }
            }
        }

        // Mac Bluetooth LE section
        HorizontalDivider()
        Text(
            text = "Mac Bluetooth LE",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StatusRow(
                    "Service",
                    when {
                        bleState.advertising -> "Advertising"
                        bleState.macConnected -> "Connected (not advertising)"
                        !bleState.serviceRunning -> "Stopped"
                        bleState.lastBleMessage == "Bluetooth is turned off" -> "Bluetooth off"
                        else -> "Not advertising"
                    },
                )
                StatusRow("Mac connected", if (bleState.macConnected) "Yes" else "No")
                StatusRow("Mac paired", if (bleState.paired) "Yes" else "No")
                StatusRow("BLE status", bleState.lastBleMessage)
                if (bleState.lastBleError != "None") {
                    SelectionContainer {
                        StatusRow("BLE error", bleState.lastBleError)
                    }
                }
                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Clipboard sync",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        val clipStatusText = when {
                            !bleState.clipboardEnabled -> "Off"
                            !state.helperRunning || bleState.clipboardPaused -> "Paused (helper stopped)"
                            else -> bleState.clipboardStatus
                        }
                        Text(
                            text = clipStatusText,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(
                        checked = bleState.clipboardEnabled,
                        onCheckedChange = { enabled ->
                            val intent = android.content.Intent(context, BleHotspotService::class.java)
                                .setAction(BleHotspotService.ACTION_SET_CLIPBOARD_ENABLED)
                                .putExtra(BleHotspotService.EXTRA_ENABLED, enabled)
                            androidx.core.content.ContextCompat.startForegroundService(context, intent)
                        },
                    )
                }

                if (!blePermsGranted) {
                    Button(
                        onClick = { permissionLauncher.launch(requiredPermissions.toTypedArray()) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Allow Bluetooth & Notifications")
                    }
                } else {
                    if (!bleState.advertising) {
                        Button(
                            onClick = { BleHotspotService.start(context) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Start BLE Service")
                        }
                    }

                    if (bleState.awaitingCodeEntry) {
                        Text(
                            text = "Type the 6-digit code shown on your Mac (${bleState.pairingAttemptsLeft} tries left):",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = macCodeInput,
                                onValueChange = { macCodeInput = it.filter(Char::isDigit).take(6) },
                                label = { Text("Mac 6-digit code") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f),
                            )
                            Button(
                                onClick = {
                                    BleHotspotService.sendAction(
                                        context,
                                        BleHotspotService.ACTION_SUBMIT_CODE,
                                        macCodeInput,
                                    )
                                },
                                enabled = macCodeInput.length == 6,
                                modifier = Modifier.padding(top = 8.dp),
                            ) {
                                Text("Confirm")
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (bleState.pairingModeActive) {
                            OutlinedButton(
                                onClick = { BleHotspotService.sendAction(context, BleHotspotService.ACTION_CANCEL_PAIRING) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Cancel Pairing")
                            }
                        } else {
                            Button(
                                onClick = { BleHotspotService.sendAction(context, BleHotspotService.ACTION_ENABLE_PAIRING) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(if (bleState.paired) "Re-pair Mac (2 min)" else "Enable Pairing (2 min)")
                            }
                        }
                        if (bleState.paired) {
                            OutlinedButton(
                                onClick = { BleHotspotService.sendAction(context, BleHotspotService.ACTION_UNPAIR) },
                            ) {
                                Text("Unpair")
                            }
                        }
                    }

                    if (bleState.paired) {
                        HorizontalDivider()
                        OutlinedButton(
                            onClick = { showRemoteInput = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Open Trackpad & Keyboard")
                        }
                        OutlinedButton(
                            onClick = { showWebcam = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Open Mac Webcam")
                        }
                        OutlinedButton(
                            onClick = { showNotifSync = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Notification Sync")
                        }
                        OutlinedButton(
                            onClick = { showScreenMirror = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Screen Mirroring")
                        }
                    }
                }
            }
        }

        // Hide ADB setup fields completely once Ready (both Paired and Helper running).
        if (!state.isReady) {
            HorizontalDivider()

            if (!state.paired || showRepairFields) {
                Text(
                    text = "1. Pair over Wireless Debugging",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = if (discoveredPair != null) {
                        "Detected pairing: ${discoveredPair!!.host}:${discoveredPair!!.port}"
                    } else {
                        "Open Wireless debugging → Pair device with pairing code (or enter manually)."
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = pairHost,
                        onValueChange = { pairHost = it },
                        label = { Text("Host") },
                        singleLine = true,
                        modifier = Modifier.weight(1.4f),
                    )
                    OutlinedTextField(
                        value = pairPort,
                        onValueChange = { pairPort = it },
                        label = { Text("Pair port") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = pairCode,
                        onValueChange = { pairCode = it.filter(Char::isDigit).take(6) },
                        label = { Text("6-digit code") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = { scope.launch { controller.pair(pairHost, pairPort, pairCode) } },
                        enabled = !state.busy && pairPort.isNotBlank() && pairCode.length == 6,
                        modifier = Modifier.padding(top = 8.dp),
                    ) {
                        Text("Pair")
                    }
                }
                HorizontalDivider()
            }

            Text(
                text = "2. Start Helper",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = if (discoveredConnect != null) {
                    "Detected ADB: ${discoveredConnect!!.host}:${discoveredConnect!!.port}"
                } else {
                    "Turn Wireless debugging ON to start the helper. You can turn it OFF afterward."
                },
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = connectHost,
                    onValueChange = { connectHost = it },
                    label = { Text("Host") },
                    singleLine = true,
                    modifier = Modifier.weight(1.4f),
                )
                OutlinedTextField(
                    value = connectPort,
                    onValueChange = { connectPort = it },
                    label = { Text("ADB port") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
            }
            Button(
                onClick = { scope.launch { controller.startHelper(connectHost, connectPort) } },
                enabled = !state.busy && connectPort.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (state.busy) "Starting..." else "Start Helper")
            }

            if (state.paired && !showRepairFields) {
                TextButton(onClick = { showRepairFields = true }) {
                    Text("Need to re-pair?")
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
    }
}

@Composable
private fun StepRow(done: Boolean, label: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = if (done) "✓" else "○",
            fontWeight = FontWeight.Bold,
            color = if (done) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = label,
            fontWeight = if (done) FontWeight.SemiBold else FontWeight.Normal,
            style = MaterialTheme.typography.bodyLarge,
        )
    }
}

@Composable
private fun StatusRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "$label: ",
            fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}
