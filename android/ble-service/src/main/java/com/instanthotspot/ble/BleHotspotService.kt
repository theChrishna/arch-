package com.instanthotspot.ble

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.ParcelUuid
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.instanthotspot.adb.HelperBinderHolder
import com.instanthotspot.adb.HelperClient
import com.instanthotspot.protocol.HelperStatusSnapshot
import com.instanthotspot.protocol.HotspotState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.security.KeyPair
import java.security.interfaces.ECPublicKey
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Foreground BLE GATT server that lets the paired M4 Mac send ONLY:
 *   - STATUS (0x21)
 *   - ON     (0x22)
 *   - OFF    (0x23)
 * to the existing detached hotspot helper.
 *
 * Security:
 *   - Commit-then-reveal P-256 ECDH pairing gated by explicit user pairing mode
 *     (120s timeout, max 3 wrong code attempts).
 *   - Every command requires a fresh single-use 16-byte challenge nonce,
 *     a strictly increasing persisted counter, and a constant-time HMAC-SHA256 tag.
 *   - Responses and live state events are HMAC-SHA256 authenticated.
 */
@SuppressLint("MissingPermission")
class BleHotspotService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var pairingStore: BlePairingStore
    private lateinit var clipboardSync: ClipboardSyncEngine
    private lateinit var universalClipboard: UniversalClipboardClient
    private val helperClient = HelperClient()

    private var bluetoothManager: BluetoothManager? = null
    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var activeAdvertisingSet: AdvertisingSet? = null
    private var btRestartJob: Job? = null
    private var receiverRegistered = false
    private var charPair: BluetoothGattCharacteristic? = null
    private var charCommand: BluetoothGattCharacteristic? = null
    private var charResponse: BluetoothGattCharacteristic? = null

    private var connectedDevice: BluetoothDevice? = null
    private var currentMtu: Int = 23
    private val pairReassembler = BleFraming.Reassembler()
    private val cmdReassembler = BleFraming.Reassembler()
    private val msgIdCounter = AtomicInteger(1)
    private val eventSeq = AtomicLong(1)

    private data class QueuedNotify(
        val device: BluetoothDevice,
        val characteristic: BluetoothGattCharacteristic,
        val payload: ByteArray,
        val msgType: Byte,
    )
    // Two-priority queues so hotspot/control frames ALWAYS go before clipboard frames.
    private val controlNotifyChannel = Channel<QueuedNotify>(capacity = Channel.UNLIMITED)
    private val clipNotifyChannel = Channel<QueuedNotify>(capacity = Channel.UNLIMITED)
    private val notifySignal = Channel<Unit>(capacity = Channel.CONFLATED)
    @Volatile private var pendingNotifyAck: CompletableDeferred<Int>? = null
    private var notifyWorkerJob: Job? = null

    // Pairing session (only exists when user explicitly enables pairing mode).
    private data class PendingPairSession(
        val keyPair: KeyPair,
        val pubPhone: ByteArray,
        val noncePhone: ByteArray,
        val commitPhone: ByteArray,
        var pubMac: ByteArray? = null,
        var nonceMac: ByteArray? = null,
        var deviceKey: ByteArray? = null,
        var sasCode: String? = null,
        var device: BluetoothDevice? = null,
    )

    private var pairingModeActive = false
    private var pairingExpiresAtMs = 0L
    private var pairingAttemptsLeft = BleConstants.MAX_PAIR_ATTEMPTS
    private var pendingPair: PendingPairSession? = null
    private var pairingTimeoutJob: Job? = null

    // Single-use command challenge (in memory only, consumed immediately on first use).
    @Volatile private var activeChallenge: ByteArray? = null
    @Volatile private var activeChallengeExpiresAtMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        pairingStore = BlePairingStore(this)
        clipboardSync = ClipboardSyncEngine(
            context = this,
            helperClient = helperClient,
            onSendEncryptedClip = { payload ->
                val dev = connectedDevice ?: return@ClipboardSyncEngine false
                val rsp = charResponse ?: return@ClipboardSyncEngine false
                enqueueClipMessage(dev, rsp, payload)
                true
            },
        )
        universalClipboard = UniversalClipboardClient(
            context = this,
            helperClient = helperClient,
            pairingStore = pairingStore,
            isEnabled = { clipboardSync.isEnabled() },
            isHelperAlive = { HelperBinderHolder.getAliveBinder() != null },
            onStatusUpdate = { status ->
                BleStateBus.update { it.copy(clipboardStatus = status) }
            },
        )
        clipboardSync.onSendOverLan = { kind, mime, createdAtMs, bytes ->
            universalClipboard.pushLocalClip(kind, mime, createdAtMs, bytes)
        }
        universalClipboard.start()
        BleStateBus.update {
            it.copy(
                serviceRunning = true,
                paired = pairingStore.isPaired(),
                lastBleError = "None",
            )
        }
        startForegroundSafely()
        registerBluetoothStateReceiver()
        startNotifyWorker()
        startBleStack()
        observeHelperBinder()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_ENABLE_PAIRING -> enablePairingMode()
            ACTION_CANCEL_PAIRING -> cancelPairingMode("Pairing cancelled")
            ACTION_SUBMIT_CODE -> submitPairingCode(intent.getStringExtra(EXTRA_CODE).orEmpty())
            ACTION_UNPAIR -> unpairMac()
            ACTION_CONNECT_MAC_TO_HOTSPOT -> {
                pushCustomEventIfConnected(BleConstants.STATE_JOIN_MAC, "Connect Mac")
                BleStateBus.update { it.copy(lastBleMessage = "Sent connect request to Mac") }
            }
            ACTION_SET_CLIPBOARD_ENABLED -> {
                clipboardSync.setEnabled(intent.getBooleanExtra(EXTRA_ENABLED, true))
            }
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                if (gattServer == null) {
                    startBleStack()
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        activeInstance = null
        pairingTimeoutJob?.cancel()
        btRestartJob?.cancel()
        unregisterBluetoothStateReceiver()
        stopBleStack()
        notifyWorkerJob?.cancel()
        controlNotifyChannel.close()
        clipNotifyChannel.close()
        notifySignal.close()
        helperClient.unregisterStateListener()
        helperClient.unregisterClipListener()
        universalClipboard.stop()
        scope.cancel()
        BleStateBus.update {
            it.copy(
                serviceRunning = false,
                advertising = false,
                macConnected = false,
                pairingModeActive = false,
                awaitingCodeEntry = false,
            )
        }
        super.onDestroy()
    }

    private fun startForegroundSafely() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Instant Hotspot BLE",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Keeps Bluetooth LE ready for your paired Mac"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)

        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        val pendingIntent = if (launchIntent != null) {
            PendingIntent.getActivity(this, 0, launchIntent, PendingIntent.FLAG_IMMUTABLE)
        } else {
            null
        }

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Instant Hotspot BLE active")
            .setContentText("Ready for commands from your paired Mac")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun hasBlePermissions(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val adv = ContextCompat.checkSelfPermission(this, android.Manifest.permission.BLUETOOTH_ADVERTISE)
        val conn = ContextCompat.checkSelfPermission(this, android.Manifest.permission.BLUETOOTH_CONNECT)
        return adv == PackageManager.PERMISSION_GRANTED && conn == PackageManager.PERMISSION_GRANTED
    }

    private fun startBleStack() {
        if (!hasBlePermissions()) {
            BleStateBus.update { it.copy(lastBleError = "Missing Bluetooth permissions") }
            return
        }
        val bm = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothManager = bm
        val adapter: BluetoothAdapter = bm.adapter ?: run {
            BleStateBus.update { it.copy(lastBleError = "Bluetooth unavailable on this phone") }
            return
        }
        if (!adapter.isEnabled) {
            stopBleStack()
            BleStateBus.update {
                it.copy(
                    advertising = false,
                    macConnected = false,
                    lastBleMessage = "Bluetooth is turned off",
                    lastBleError = "None",
                )
            }
            return
        }

        stopBleStack()

        val server = bm.openGattServer(this, gattCallback) ?: run {
            BleStateBus.update { it.copy(lastBleError = "Failed to open GATT server") }
            return
        }
        gattServer = server

        val service = BluetoothGattService(
            BleConstants.SERVICE_UUID,
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        )

        val pairChar = BluetoothGattCharacteristic(
            BleConstants.CHAR_PAIR_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        ).apply { addDescriptor(createCccd()) }

        val cmdChar = BluetoothGattCharacteristic(
            BleConstants.CHAR_COMMAND_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )

        val rspChar = BluetoothGattCharacteristic(
            BleConstants.CHAR_RESPONSE_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            0,
        ).apply { addDescriptor(createCccd()) }

        service.addCharacteristic(pairChar)
        service.addCharacteristic(cmdChar)
        service.addCharacteristic(rspChar)

        charPair = pairChar
        charCommand = cmdChar
        charResponse = rspChar

        server.addService(service)
        startAdvertising(adapter)
    }

    private fun createCccd(): BluetoothGattDescriptor = BluetoothGattDescriptor(
        BleConstants.CCCD_UUID,
        BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
    )

    private fun registerBluetoothStateReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(
            this,
            bluetoothStateReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        receiverRegistered = true
    }

    private fun unregisterBluetoothStateReceiver() {
        if (!receiverRegistered) return
        runCatching { unregisterReceiver(bluetoothStateReceiver) }
        receiverRegistered = false
    }

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_USER_PRESENT) {
                scope.launch {
                    clipboardSync.onDeviceUnlocked(
                        deviceKeyProvider = { pairingStore.readDeviceKey() },
                        isConnected = { connectedDevice != null && charResponse != null },
                    )
                }
                return
            }
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            when (state) {
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    Log.i(TAG, "BT adapter state=$state -> stopping BLE stack")
                    btRestartJob?.cancel()
                    stopBleStack()
                    BleStateBus.update {
                        it.copy(
                            advertising = false,
                            macConnected = false,
                            lastBleMessage = "Bluetooth is turned off",
                            lastBleError = "None",
                        )
                    }
                }
                BluetoothAdapter.STATE_ON -> {
                    Log.i(TAG, "BT adapter state=ON -> restarting BLE stack")
                    btRestartJob?.cancel()
                    btRestartJob = scope.launch {
                        // Give Android's GATT/advertiser stack a moment after BT turns on.
                        delay(400)
                        startBleStack()
                    }
                }
            }
        }
    }

    private fun startAdvertising(adapter: BluetoothAdapter) {
        if (!adapter.isEnabled) {
            BleStateBus.update {
                it.copy(
                    advertising = false,
                    lastBleMessage = "Bluetooth is turned off",
                )
            }
            return
        }
        val adv = adapter.bluetoothLeAdvertiser ?: run {
            BleStateBus.update {
                it.copy(
                    advertising = false,
                    lastBleError = "BLE advertising not supported",
                )
            }
            return
        }
        advertiser = adv
        val params = AdvertisingSetParameters.Builder()
            .setLegacyMode(true)
            .setConnectable(true)
            .setScannable(true)
            .setInterval(AdvertisingSetParameters.INTERVAL_MEDIUM)
            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_MEDIUM)
            .build()

        // Keep device name out of the primary 31-byte packet so the 128-bit UUID always fits.
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(BleConstants.SERVICE_UUID))
            .build()

        // Keep a single clean advertise session; mark true ONLY when Android confirms it started.
        BleStateBus.update { it.copy(advertising = false, lastBleMessage = "Starting BLE advertising...") }
        runCatching { adv.stopAdvertisingSet(advertisingSetCallback) }
        activeAdvertisingSet = null
        try {
            adv.startAdvertisingSet(params, data, null, null, null, advertisingSetCallback)
        } catch (t: Throwable) {
            Log.w(TAG, "ADV startAdvertisingSet threw: ${t.message}")
            BleStateBus.update {
                it.copy(
                    advertising = false,
                    lastBleError = "BLE advertise failed: ${t.message}",
                )
            }
        }
    }

    private fun stopBleStack() {
        runCatching { advertiser?.stopAdvertisingSet(advertisingSetCallback) }
        activeAdvertisingSet = null
        advertiser = null
        runCatching { gattServer?.close() }
        gattServer = null
        connectedDevice = null
        activeChallenge = null
        pairReassembler.reset()
        cmdReassembler.reset()
        clearPendingNotifications()
        BleStateBus.update {
            it.copy(
                advertising = false,
                macConnected = false,
            )
        }
    }

    private fun clearPendingNotifications() {
        // Complete with -1 instead of cancelling so notifyWorkerJob's ack.await() never
        // throws CancellationException and permanently kills the BLE TX worker coroutine.
        pendingNotifyAck?.complete(-1)
        pendingNotifyAck = null
        while (controlNotifyChannel.tryReceive().isSuccess) {
            // Drain stale high-priority control frames for the closed connection.
        }
        while (clipNotifyChannel.tryReceive().isSuccess) {
            // Drain stale low-priority clipboard frames for the closed connection.
        }
    }

    private fun startNotifyWorker() {
        if (notifyWorkerJob?.isActive == true) return
        notifyWorkerJob = scope.launch {
            while (true) {
                try {
                    // Hotspot commands/responses/events ALWAYS take priority over clipboard frames.
                    val next = controlNotifyChannel.tryReceive().getOrNull()
                        ?: clipNotifyChannel.tryReceive().getOrNull()
                    if (next != null) {
                        sendSingleNotification(next)
                    } else {
                        notifySignal.receive()
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w(TAG, "TX notify worker error: ${t.message}")
                    delay(50)
                }
            }
        }
    }

    private suspend fun sendSingleNotification(next: QueuedNotify) {
        val server = gattServer ?: run {
            Log.w(TAG, "TX notify dropped: gattServer is null")
            return
        }
        val activeDevice = connectedDevice
        if (activeDevice == null || activeDevice.address != next.device.address) {
            Log.w(TAG, "TX notify dropped: device disconnected")
            return
        }

        val ack = CompletableDeferred<Int>()
        // Publish ack BEFORE calling notifyCharacteristicChanged so a fast binder callback never misses it.
        pendingNotifyAck = ack

        val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val rc = server.notifyCharacteristicChanged(next.device, next.characteristic, false, next.payload)
            Log.i(TAG, "TX notifyCharacteristicChanged type=0x${"%02x".format(next.msgType)} rc=$rc frameLen=${next.payload.size}")
            rc == android.bluetooth.BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            next.characteristic.value = next.payload
            @Suppress("DEPRECATION")
            val ok = server.notifyCharacteristicChanged(next.device, next.characteristic, false)
            Log.i(TAG, "TX legacy notifyCharacteristicChanged type=0x${"%02x".format(next.msgType)} ok=$ok frameLen=${next.payload.size}")
            ok
        }

        if (!started) {
            pendingNotifyAck = null
            Log.w(TAG, "TX notify failed to start type=0x${"%02x".format(next.msgType)}")
            return
        }

        val cbStatus = withTimeoutOrNull(NOTIFY_ACK_TIMEOUT_MS) { ack.await() }
        pendingNotifyAck = null
        if (cbStatus == null) {
            Log.w(TAG, "TX notify TIMEOUT waiting for onNotificationSent type=0x${"%02x".format(next.msgType)}")
        }
    }

    private fun observeHelperBinder() {
        scope.launch {
            helperClient.binderFlow.collect { binder ->
                if (binder != null) {
                    val reg = helperClient.registerStateListener(binder) { snap ->
                        pushLiveEventIfConnected(snap)
                    }
                    Log.i(TAG, "HELPER registerStateListener ok=${reg.isSuccess} err=${reg.exceptionOrNull()?.message}")
                    val clipReg = helperClient.registerClipListener(binder) { observedAtMs ->
                        scope.launch {
                            clipboardSync.onLocalClipChanged(
                                observedAtMs = observedAtMs,
                                deviceKeyProvider = { pairingStore.readDeviceKey() },
                                isConnected = { connectedDevice != null && charResponse != null },
                            )
                        }
                    }
                    Log.i(TAG, "HELPER registerClipListener ok=${clipReg.isSuccess} err=${clipReg.exceptionOrNull()?.message}")
                    clipboardSync.onHelperAvailabilityChanged(true)
                } else {
                    Log.w(TAG, "HELPER binder became null")
                    helperClient.unregisterStateListener()
                    helperClient.unregisterClipListener()
                    clipboardSync.onHelperAvailabilityChanged(false)
                    pushCustomEventIfConnected(BleConstants.STATE_HELPER_STOPPED, "Helper stopped on phone")
                }
            }
        }
    }

    private fun pushLiveEventIfConnected(snap: HelperStatusSnapshot) {
        val code = when (snap.hotspotState) {
            HotspotState.ON -> BleConstants.STATE_ON
            HotspotState.OFF -> BleConstants.STATE_OFF
            HotspotState.UNKNOWN -> BleConstants.STATE_UNKNOWN
        }
        val msg = snap.interfaces.joinToString(",")
        Log.i(TAG, "EVENT from helper state=${snap.hotspotState} code=$code ifaces=$msg")
        pushCustomEventIfConnected(code, msg)
    }

    private fun pushCustomEventIfConnected(stateCode: Byte, message: String) {
        val device = connectedDevice ?: run {
            Log.i(TAG, "EVENT skipped: no connected BLE device")
            return
        }
        val rspChar = charResponse ?: run {
            Log.w(TAG, "EVENT skipped: charResponse is null")
            return
        }
        val deviceKey = pairingStore.readDeviceKey() ?: run {
            Log.w(TAG, "EVENT skipped: not paired")
            return
        }
        val msgBytes = message.toByteArray(Charsets.UTF_8).take(120).toByteArray()
        val seq = eventSeq.getAndIncrement()
        val seqBe = BleCrypto.longToBytesBe(seq)
        val tag = BleCrypto.eventTag(deviceKey, stateCode, seqBe, msgBytes.size.toByte(), msgBytes)
        val payload = ByteArray(1 + 1 + 8 + 1 + msgBytes.size + tag.size)
        var o = 0
        payload[o++] = BleConstants.MSG_RSP_EVENT
        payload[o++] = stateCode
        System.arraycopy(seqBe, 0, payload, o, 8); o += 8
        payload[o++] = msgBytes.size.toByte()
        System.arraycopy(msgBytes, 0, payload, o, msgBytes.size); o += msgBytes.size
        System.arraycopy(tag, 0, payload, o, tag.size)
        Log.i(TAG, "EVENT enqueue 0x33 seq=$seq state=$stateCode payloadLen=${payload.size}")
        enqueueMessage(device, rspChar, payload)
    }

    private val advertisingSetCallback = object : AdvertisingSetCallback() {
        override fun onAdvertisingSetStarted(advertisingSet: AdvertisingSet?, txPower: Int, status: Int) {
            Log.i(TAG, "ADV set started status=$status txPower=$txPower")
            if (status == ADVERTISE_SUCCESS && advertisingSet != null) {
                activeAdvertisingSet = advertisingSet
                BleStateBus.update {
                    it.copy(
                        advertising = true,
                        lastBleError = "None",
                        lastBleMessage = "Advertising over BLE",
                    )
                }
            } else {
                activeAdvertisingSet = null
                BleStateBus.update {
                    it.copy(
                        advertising = false,
                        lastBleError = "BLE advertise failed (status=$status)",
                        lastBleMessage = "Not advertising",
                    )
                }
            }
        }

        override fun onAdvertisingEnabled(advertisingSet: AdvertisingSet?, enable: Boolean, status: Int) {
            Log.i(TAG, "ADV enabled=$enable status=$status")
            BleStateBus.update {
                it.copy(
                    advertising = enable && status == ADVERTISE_SUCCESS,
                    lastBleMessage = if (enable && status == ADVERTISE_SUCCESS) "Advertising over BLE" else "Not advertising",
                )
            }
        }

        override fun onAdvertisingSetStopped(advertisingSet: AdvertisingSet?) {
            Log.i(TAG, "ADV set stopped")
            if (activeAdvertisingSet == advertisingSet) {
                activeAdvertisingSet = null
            }
            BleStateBus.update {
                it.copy(
                    advertising = false,
                    lastBleMessage = if (bluetoothManager?.adapter?.isEnabled == true) "Not advertising" else "Bluetooth is turned off",
                )
            }
        }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            Log.i(TAG, "CONN state=$newState status=$status addr=${device.address}")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connectedDevice = device
                currentMtu = 23
                pairReassembler.reset()
                cmdReassembler.reset()
                BleStateBus.update {
                    it.copy(
                        macConnected = true,
                        lastBleMessage = "BLE device connected",
                    )
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (connectedDevice?.address == device.address) {
                    connectedDevice = null
                    activeChallenge = null
                    pairReassembler.reset()
                    cmdReassembler.reset()
                    clearPendingNotifications()
                    BleStateBus.update {
                        it.copy(
                            macConnected = false,
                            lastBleMessage = "BLE device disconnected",
                        )
                    }
                    // Restart advertising so the Mac can always reconnect cleanly.
                    val adapter = bluetoothManager?.adapter
                    if (adapter != null && adapter.isEnabled && hasBlePermissions()) {
                        startAdvertising(adapter)
                    } else {
                        BleStateBus.update {
                            it.copy(
                                advertising = false,
                                lastBleMessage = "Bluetooth is turned off",
                            )
                        }
                    }
                }
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            Log.i(TAG, "MTU changed mtu=$mtu addr=${device.address}")
            if (connectedDevice?.address == device.address) {
                currentMtu = mtu.coerceAtLeast(23)
            }
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor,
        ) {
            gattServer?.sendResponse(
                device,
                requestId,
                BluetoothGatt.GATT_SUCCESS,
                0,
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE,
            )
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            Log.i(TAG, "CCCD write char=${descriptor.characteristic.uuid} len=${value?.size ?: 0} responseNeeded=$responseNeeded")
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, value)
            }
            if (descriptor.characteristic.uuid == BleConstants.CHAR_RESPONSE_UUID &&
                value != null &&
                value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            ) {
                scope.launch {
                    delay(600)
                    clipboardSync.flushPendingIfConnected(pairingStore.readDeviceKey())
                }
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
            val bytes = value ?: return
            Log.i(TAG, "RX write char=${characteristic.uuid} len=${bytes.size}")
            when (characteristic.uuid) {
                BleConstants.CHAR_PAIR_UUID -> {
                    val full = pairReassembler.accept(bytes) ?: run {
                        Log.i(TAG, "PAIR waiting for more chunks")
                        return
                    }
                    Log.i(TAG, "PAIR full msg len=${full.size} type=0x${"%02x".format(full[0])}")
                    scope.launch { handlePairMessage(device, full) }
                }
                BleConstants.CHAR_COMMAND_UUID -> {
                    val full = cmdReassembler.accept(bytes) ?: run {
                        Log.i(TAG, "CMD waiting for more chunks")
                        return
                    }
                    Log.i(TAG, "CMD full msg len=${full.size} type=0x${"%02x".format(full[0])}")
                    scope.launch { handleCommandMessage(device, full) }
                }
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            Log.i(TAG, "TX notify sent cb status=$status")
            pendingNotifyAck?.complete(status)
        }
    }

    private fun enqueueMessage(
        device: BluetoothDevice,
        characteristic: BluetoothGattCharacteristic,
        payload: ByteArray,
    ) {
        enqueueWithPriority(device, characteristic, payload, highPriority = true)
    }

    private fun enqueueClipMessage(
        device: BluetoothDevice,
        characteristic: BluetoothGattCharacteristic,
        payload: ByteArray,
    ) {
        enqueueWithPriority(device, characteristic, payload, highPriority = false)
    }

    private fun enqueueWithPriority(
        device: BluetoothDevice,
        characteristic: BluetoothGattCharacteristic,
        payload: ByteArray,
        highPriority: Boolean,
    ) {
        val maxFrame = (currentMtu - 3).coerceIn(20, 180)
        val msgId = msgIdCounter.getAndIncrement()
        val msgType = payload[0]
        val frames = BleFraming.split(msgId, payload, maxFrame)
        val target = if (highPriority) controlNotifyChannel else clipNotifyChannel
        Log.i(TAG, "TX enqueue prio=${if (highPriority) "CTRL" else "CLIP"} type=0x${"%02x".format(msgType)} payloadLen=${payload.size} frames=${frames.size} mtu=$currentMtu maxFrame=$maxFrame")
        for (f in frames) {
            val res = target.trySend(QueuedNotify(device, characteristic, f, msgType))
            if (!res.isSuccess) {
                Log.w(TAG, "TX enqueue failed for type=0x${"%02x".format(msgType)}")
            }
        }
        startNotifyWorker()
        notifySignal.trySend(Unit)
    }

    // ---- Pairing (Commit-Then-Reveal P-256 ECDH) ----

    private fun enablePairingMode() {
        pairingTimeoutJob?.cancel()
        pairingModeActive = true
        pairingAttemptsLeft = BleConstants.MAX_PAIR_ATTEMPTS
        pairingExpiresAtMs = System.currentTimeMillis() + BleConstants.PAIRING_TIMEOUT_MS
        pendingPair = null
        BleStateBus.update {
            it.copy(
                pairingModeActive = true,
                awaitingCodeEntry = false,
                pairingExpiresAtMs = pairingExpiresAtMs,
                pairingAttemptsLeft = pairingAttemptsLeft,
                lastBleMessage = "Pairing mode ON for 2 minutes",
                lastBleError = "None",
            )
        }
        pairingTimeoutJob = scope.launch {
            delay(BleConstants.PAIRING_TIMEOUT_MS)
            if (pairingModeActive) {
                cancelPairingMode("Pairing timed out")
            }
        }
    }

    private fun cancelPairingMode(reason: String) {
        pairingTimeoutJob?.cancel()
        val dev = pendingPair?.device
        pairingModeActive = false
        pairingExpiresAtMs = 0L
        pendingPair = null
        pairingAttemptsLeft = BleConstants.MAX_PAIR_ATTEMPTS
        if (dev != null) {
            charPair?.let { sendPairFail(dev, it, reason) }
        }
        BleStateBus.update {
            it.copy(
                pairingModeActive = false,
                awaitingCodeEntry = false,
                pairingExpiresAtMs = 0L,
                pairingAttemptsLeft = BleConstants.MAX_PAIR_ATTEMPTS,
                lastBleMessage = reason,
            )
        }
    }

    private fun handlePairMessage(device: BluetoothDevice, msg: ByteArray) {
        val pairChar = charPair ?: return
        if (msg.isEmpty()) return
        if (!pairingModeActive || System.currentTimeMillis() > pairingExpiresAtMs) {
            sendPairFail(device, pairChar, "PAIRING_DISABLED")
            return
        }

        when (msg[0]) {
            BleConstants.MSG_PAIR_START -> {
                // Step 1: Phone commits to (pubPhone, noncePhone) BEFORE seeing Mac's values.
                val kp = BleCrypto.generateP256KeyPair()
                val pubPhone = BleCrypto.encodeUncompressedPoint(kp.public as ECPublicKey)
                val noncePhone = BleCrypto.randomBytes(BleConstants.NONCE_LEN)
                val commitPhone = BleCrypto.computeCommit(pubPhone, noncePhone)
                pendingPair = PendingPairSession(
                    keyPair = kp,
                    pubPhone = pubPhone,
                    noncePhone = noncePhone,
                    commitPhone = commitPhone,
                    device = device,
                )
                val out = ByteArray(1 + commitPhone.size)
                out[0] = BleConstants.MSG_PAIR_COMMIT
                System.arraycopy(commitPhone, 0, out, 1, commitPhone.size)
                enqueueMessage(device, pairChar, out)
                BleStateBus.update {
                    it.copy(
                        awaitingCodeEntry = false,
                        lastBleMessage = "Pairing handshake started — waiting for Mac",
                    )
                }
            }

            BleConstants.MSG_PAIR_MAC_HELLO -> {
                // Step 2: Mac sends (pubMac, nonceMac). Only NOW does phone reveal (pubPhone, noncePhone).
                val session = pendingPair ?: run {
                    sendPairFail(device, pairChar, "NO_SESSION")
                    return
                }
                if (session.device?.address != device.address) {
                    sendPairFail(device, pairChar, "WRONG_DEVICE")
                    return
                }
                val expectedLen = 1 + BleConstants.PUBKEY_X963_LEN + BleConstants.NONCE_LEN
                if (msg.size != expectedLen) {
                    sendPairFail(device, pairChar, "BAD_HELLO_LEN")
                    return
                }
                val pubMac = msg.copyOfRange(1, 1 + BleConstants.PUBKEY_X963_LEN)
                val nonceMac = msg.copyOfRange(1 + BleConstants.PUBKEY_X963_LEN, expectedLen)
                try {
                    val macKey = BleCrypto.decodeUncompressedPoint(pubMac)
                    val shared = BleCrypto.ecdhSharedSecret(session.keyPair.private, macKey)
                    val deviceKey = BleCrypto.deriveDeviceKey(shared, session.noncePhone, nonceMac)
                    val sasCode = BleCrypto.deriveSasCode(
                        session.pubPhone,
                        session.noncePhone,
                        pubMac,
                        nonceMac,
                        shared,
                    )
                    session.pubMac = pubMac
                    session.nonceMac = nonceMac
                    session.deviceKey = deviceKey
                    session.sasCode = sasCode

                    val reveal = ByteArray(1 + BleConstants.PUBKEY_X963_LEN + BleConstants.NONCE_LEN)
                    reveal[0] = BleConstants.MSG_PAIR_REVEAL
                    System.arraycopy(session.pubPhone, 0, reveal, 1, BleConstants.PUBKEY_X963_LEN)
                    System.arraycopy(session.noncePhone, 0, reveal, 1 + BleConstants.PUBKEY_X963_LEN, BleConstants.NONCE_LEN)
                    enqueueMessage(device, pairChar, reveal)

                    BleStateBus.update {
                        it.copy(
                            awaitingCodeEntry = true,
                            lastBleMessage = "Enter the 6-digit code shown on your Mac",
                            lastBleError = "None",
                        )
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Pairing crypto failed", t)
                    cancelPairingMode("Pairing failed: ${t.message}")
                }
            }

            else -> sendPairFail(device, pairChar, "BAD_PAIR_MSG")
        }
    }

    private fun submitPairingCode(rawCode: String) {
        val code = rawCode.trim()
        val session = pendingPair
        val expected = session?.sasCode
        val deviceKey = session?.deviceKey
        val pubMac = session?.pubMac
        val nonceMac = session?.nonceMac
        val device = session?.device
        val pairChar = charPair

        if (!pairingModeActive || session == null || expected == null || deviceKey == null ||
            pubMac == null || nonceMac == null || device == null || pairChar == null
        ) {
            BleStateBus.update { it.copy(lastBleError = "No active pairing session") }
            return
        }
        if (System.currentTimeMillis() > pairingExpiresAtMs) {
            cancelPairingMode("Pairing timed out")
            return
        }

        val matches = BleCrypto.constantTimeEquals(
            code.toByteArray(Charsets.UTF_8),
            expected.toByteArray(Charsets.UTF_8),
        )
        if (!matches) {
            pairingAttemptsLeft -= 1
            if (pairingAttemptsLeft <= 0) {
                cancelPairingMode("Too many wrong codes — pairing locked")
                BleStateBus.update { it.copy(lastBleError = "Too many wrong codes. Start pairing again.") }
            } else {
                BleStateBus.update {
                    it.copy(
                        pairingAttemptsLeft = pairingAttemptsLeft,
                        lastBleError = "Wrong code ($pairingAttemptsLeft attempts left)",
                    )
                }
            }
            return
        }

        // Code verified by user -> save key encrypted in Android Keystore and confirm to Mac.
        val confirmTag = BleCrypto.pairOkTag(deviceKey, session.pubPhone, session.noncePhone, pubMac, nonceMac)
        pairingStore.savePairedDeviceKey(deviceKey)
        activeChallenge = null
        pairingTimeoutJob?.cancel()
        pairingModeActive = false
        pairingExpiresAtMs = 0L
        pendingPair = null
        pairingAttemptsLeft = BleConstants.MAX_PAIR_ATTEMPTS

        val okMsg = ByteArray(1 + confirmTag.size)
        okMsg[0] = BleConstants.MSG_PAIR_OK
        System.arraycopy(confirmTag, 0, okMsg, 1, confirmTag.size)
        enqueueMessage(device, pairChar, okMsg)

        BleStateBus.update {
            it.copy(
                paired = true,
                pairingModeActive = false,
                awaitingCodeEntry = false,
                pairingExpiresAtMs = 0L,
                pairingAttemptsLeft = BleConstants.MAX_PAIR_ATTEMPTS,
                lastBleMessage = "Mac paired successfully",
                lastBleError = "None",
            )
        }
    }

    private fun unpairMac() {
        pairingStore.unpair()
        activeChallenge = null
        BleStateBus.update {
            it.copy(
                paired = false,
                lastBleMessage = "Mac unpaired",
                lastBleError = "None",
            )
        }
    }

    private fun sendPairFail(device: BluetoothDevice, pairChar: BluetoothGattCharacteristic, reason: String) {
        val bytes = reason.toByteArray(Charsets.UTF_8).take(64).toByteArray()
        val out = ByteArray(1 + bytes.size)
        out[0] = BleConstants.MSG_PAIR_FAIL
        System.arraycopy(bytes, 0, out, 1, bytes.size)
        enqueueMessage(device, pairChar, out)
    }

    // ---- Authenticated & Replay-Protected Commands ----

    private suspend fun handleCommandMessage(device: BluetoothDevice, msg: ByteArray) {
        val rspChar = charResponse ?: return
        if (msg.isEmpty()) return

        val deviceKey = pairingStore.readDeviceKey()
        if (deviceKey == null) {
            sendError(device, rspChar, "UNPAIRED")
            return
        }

        val cmd = msg[0]
        if (cmd == BleConstants.MSG_GET_CHALLENGE) {
            val nonce = BleCrypto.randomBytes(BleConstants.NONCE_LEN)
            activeChallenge = nonce
            activeChallengeExpiresAtMs = System.currentTimeMillis() + BleConstants.CHALLENGE_TIMEOUT_MS
            Log.i(TAG, "CHALLENGE issued len=${nonce.size}")
            val out = ByteArray(1 + nonce.size)
            out[0] = BleConstants.MSG_RSP_CHALLENGE
            System.arraycopy(nonce, 0, out, 1, nonce.size)
            enqueueMessage(device, rspChar, out)
            return
        }

        // Variable-length authenticated clipboard command (AES-256-GCM binds counter + challenge + ts).
        if (cmd == BleConstants.MSG_CMD_SET_CLIP) {
            handleSetClipCommand(device, rspChar, deviceKey, msg)
            return
        }

        // Variable-length authenticated Mac endpoint hint (auto-fills Trackpad & Keyboard IP).
        if (cmd == BleConstants.MSG_CMD_SET_MAC_ENDPOINT) {
            handleSetMacEndpointCommand(device, rspChar, deviceKey, msg)
            return
        }

        // Fixed command allowlist ONLY: STATUS, ON, OFF, GET_AP_CREDS, START/STOP MIRROR, START/STOP WEBCAM.
        if (cmd != BleConstants.MSG_CMD_STATUS &&
            cmd != BleConstants.MSG_CMD_ON &&
            cmd != BleConstants.MSG_CMD_OFF &&
            cmd != BleConstants.MSG_CMD_GET_AP_CREDS &&
            cmd != BleConstants.MSG_CMD_START_MIRROR &&
            cmd != BleConstants.MSG_CMD_STOP_MIRROR &&
            cmd != BleConstants.MSG_CMD_START_WEBCAM &&
            cmd != BleConstants.MSG_CMD_STOP_WEBCAM
        ) {
            Log.w(TAG, "CMD rejected unknown=0x${"%02x".format(cmd)}")
            sendError(device, rspChar, "UNKNOWN_CMD")
            return
        }

        val expectedLen = 1 + 8 + BleConstants.NONCE_LEN + BleConstants.HASH_LEN
        if (msg.size != expectedLen) {
            Log.w(TAG, "CMD rejected badLen=${msg.size} expected=$expectedLen")
            sendError(device, rspChar, "BAD_LEN")
            return
        }

        val counterBe = msg.copyOfRange(1, 9)
        val counter = BleCrypto.bytesBeToLong(counterBe)
        val challenge = msg.copyOfRange(9, 9 + BleConstants.NONCE_LEN)
        val providedTag = msg.copyOfRange(9 + BleConstants.NONCE_LEN, expectedLen)

        // Check active single-use challenge first, and consume it immediately.
        val expectedChallenge = activeChallenge
        val challengeValid = expectedChallenge != null &&
            System.currentTimeMillis() <= activeChallengeExpiresAtMs &&
            BleCrypto.constantTimeEquals(expectedChallenge, challenge)
        activeChallenge = null

        Log.i(TAG, "CMD check type=0x${"%02x".format(cmd)} counter=$counter challengeValid=$challengeValid")
        if (!challengeValid) {
            Log.w(TAG, "CMD rejected BAD_CHALLENGE (hadActive=${expectedChallenge != null})")
            sendError(device, rspChar, "BAD_CHALLENGE")
            BleStateBus.update { it.copy(lastBleError = "Rejected replayed or expired command") }
            return
        }

        val expectedTag = BleCrypto.commandTag(deviceKey, cmd, counterBe, challenge)
        val hmacOk = BleCrypto.constantTimeEquals(expectedTag, providedTag)
        Log.i(TAG, "CMD hmacOk=$hmacOk")
        if (!hmacOk) {
            sendError(device, rspChar, "BAD_AUTH")
            BleStateBus.update { it.copy(lastBleError = "Rejected command with bad signature") }
            return
        }

        val lastCounter = pairingStore.getLastCounter()
        Log.i(TAG, "CMD counterCheck new=$counter last=$lastCounter")
        if (counter <= lastCounter) {
            sendError(device, rspChar, "REPLAY_COUNTER")
            BleStateBus.update { it.copy(lastBleError = "Rejected replayed counter ($counter <= $lastCounter)") }
            return
        }
        pairingStore.saveLastCounter(counter)

        // Helper reachable?
        if (HelperBinderHolder.getAliveBinder() == null) {
            Log.w(TAG, "CMD helper binder is null -> HELPER_STOPPED")
            sendSignedResponse(device, rspChar, deviceKey, BleConstants.STATE_HELPER_STOPPED, -1, challenge, "Helper stopped on phone")
            BleStateBus.update { it.copy(lastBleMessage = "Mac command rejected: helper stopped") }
            return
        }

        Log.i(TAG, "CMD calling helper for 0x${"%02x".format(cmd)}")
        when (cmd) {
            BleConstants.MSG_CMD_STATUS -> {
                val res = helperClient.getState()
                Log.i(TAG, "CMD helper STATUS ok=${res.isSuccess} err=${res.exceptionOrNull()?.message}")
                res.fold(
                    onSuccess = { snap ->
                        val st = when (snap.hotspotState) {
                            HotspotState.ON -> BleConstants.STATE_ON
                            HotspotState.OFF -> BleConstants.STATE_OFF
                            HotspotState.UNKNOWN -> BleConstants.STATE_UNKNOWN
                        }
                        val info = snap.interfaces.joinToString(",")
                        sendSignedResponse(device, rspChar, deviceKey, st, snap.lastError, challenge, info)
                        BleStateBus.update { it.copy(lastBleMessage = "Mac requested STATUS → ${snap.hotspotState}") }
                    },
                    onFailure = { err ->
                        sendSignedResponse(device, rspChar, deviceKey, BleConstants.STATE_HELPER_STOPPED, -1, challenge, err.message ?: "Helper error")
                    },
                )
            }
            BleConstants.MSG_CMD_ON -> {
                BleStateBus.update { it.copy(lastBleMessage = "Mac requested ON") }
                val res = helperClient.startHotspot()
                Log.i(TAG, "CMD helper ON ok=${res.isSuccess} val=${res.getOrNull()} err=${res.exceptionOrNull()?.message}")
                res.fold(
                    onSuccess = { msgText ->
                        sendSignedResponse(device, rspChar, deviceKey, BleConstants.STATE_TURNING_ON, 0, challenge, msgText)
                    },
                    onFailure = { err ->
                        sendSignedResponse(device, rspChar, deviceKey, BleConstants.STATE_UNKNOWN, 5, challenge, err.message ?: "ON failed")
                    },
                )
            }
            BleConstants.MSG_CMD_OFF -> {
                BleStateBus.update { it.copy(lastBleMessage = "Mac requested OFF") }
                val res = helperClient.stopHotspot()
                Log.i(TAG, "CMD helper OFF ok=${res.isSuccess} val=${res.getOrNull()} err=${res.exceptionOrNull()?.message}")
                res.fold(
                    onSuccess = { msgText ->
                        sendSignedResponse(device, rspChar, deviceKey, BleConstants.STATE_TURNING_OFF, 0, challenge, msgText)
                    },
                    onFailure = { err ->
                        sendSignedResponse(device, rspChar, deviceKey, BleConstants.STATE_UNKNOWN, 5, challenge, err.message ?: "OFF failed")
                    },
                )
            }
            BleConstants.MSG_CMD_GET_AP_CREDS -> {
                val res = helperClient.getApConfig()
                Log.i(TAG, "CMD helper GET_AP_CREDS ok=${res.isSuccess} err=${res.exceptionOrNull()?.message}")
                res.fold(
                    onSuccess = { ap ->
                        val ssidBytes = ap.ssid.toByteArray(Charsets.UTF_8)
                        val passBytes = ap.passphrase.toByteArray(Charsets.UTF_8)
                        if (ssidBytes.size > 255 || passBytes.size > 255) {
                            sendError(device, rspChar, "AP_CREDS_TOO_LONG")
                            return@fold
                        }
                        val plaintext = ByteArray(1 + ssidBytes.size + 1 + passBytes.size + 1)
                        var p = 0
                        plaintext[p++] = ssidBytes.size.toByte()
                        System.arraycopy(ssidBytes, 0, plaintext, p, ssidBytes.size); p += ssidBytes.size
                        plaintext[p++] = passBytes.size.toByte()
                        System.arraycopy(passBytes, 0, plaintext, p, passBytes.size); p += passBytes.size
                        plaintext[p] = (ap.securityType and 0xFF).toByte()

                        val credsKey = BleCrypto.deriveApCredsKey(deviceKey)
                        val aad = "IH-AP-CREDS-V1".toByteArray(Charsets.UTF_8) + challenge
                        val (gcmNonce, ctAndTag) = BleCrypto.encryptAesGcm(credsKey, plaintext, aad)
                        // Zero sensitive plaintext buffer after encrypting.
                        plaintext.fill(0)
                        ssidBytes.fill(0)
                        passBytes.fill(0)

                        val out = ByteArray(1 + BleConstants.NONCE_LEN + gcmNonce.size + ctAndTag.size)
                        var o = 0
                        out[o++] = BleConstants.MSG_RSP_AP_CREDS
                        System.arraycopy(challenge, 0, out, o, BleConstants.NONCE_LEN); o += BleConstants.NONCE_LEN
                        System.arraycopy(gcmNonce, 0, out, o, gcmNonce.size); o += gcmNonce.size
                        System.arraycopy(ctAndTag, 0, out, o, ctAndTag.size)
                        Log.i(TAG, "TX AP_CREDS encrypted payloadLen=${out.size}")
                        enqueueMessage(device, rspChar, out)
                    },
                    onFailure = { err ->
                        sendError(device, rspChar, "AP_CREDS_ERR:${err.message?.take(32) ?: "fail"}")
                    },
                )
            }
            BleConstants.MSG_CMD_START_MIRROR -> {
                val mirrorPrefs = getSharedPreferences("ih_mirror", Context.MODE_PRIVATE)
                val remotePrefs = getSharedPreferences("ih_remote_input", Context.MODE_PRIVATE)
                val usbMode = mirrorPrefs.getBoolean("usb_mode_v1", false)
                val host = if (usbMode) {
                    "127.0.0.1"
                } else {
                    BleStateBus.state.value.macEndpointHost?.trim().orEmpty()
                        .ifEmpty { mirrorPrefs.getString("mac_host", "").orEmpty().trim() }
                        .ifEmpty { remotePrefs.getString("mac_host", "").orEmpty().trim() }
                }
                val port = mirrorPrefs.getInt("mac_port", 49560)
                val highQ = mirrorPrefs.getBoolean("high_quality_v2", true)
                val maxDim = if (highQ) 2400 else 1600
                val bitrate = if (usbMode) 16_000_000 else if (highQ) 8_000_000 else 5_000_000
                if (host.isEmpty()) {
                    sendSignedResponse(device, rspChar, deviceKey, BleConstants.STATE_OFF, -1, challenge, "No Mac IP")
                } else {
                    val derived = BleCrypto.hkdfSha256(
                        ikm = deviceKey,
                        salt = "IH-MIRROR-SALT-V1".toByteArray(Charsets.UTF_8),
                        info = "IH-MIRROR-KEY-V1".toByteArray(Charsets.UTF_8),
                    )
                    val res = helperClient.startMirror(
                        host = host,
                        port = port,
                        deviceName = android.os.Build.MODEL ?: "Android",
                        maxDim = maxDim,
                        bitrate = bitrate,
                        derivedKey = derived,
                    )
                    derived.fill(0)
                    res.fold(
                        onSuccess = { ok ->
                            val st = if (ok) BleConstants.STATE_ON else BleConstants.STATE_OFF
                            sendSignedResponse(device, rspChar, deviceKey, st, if (ok) 0 else -1, challenge, if (ok) "MIRROR_STARTED" else "MIRROR_REFUSED")
                            BleStateBus.update { it.copy(lastBleMessage = if (ok) "Mac started Screen Mirroring" else "Mirroring refused") }
                        },
                        onFailure = { err ->
                            sendSignedResponse(device, rspChar, deviceKey, BleConstants.STATE_OFF, -1, challenge, err.message ?: "MIRROR_ERR")
                        },
                    )
                }
            }
            BleConstants.MSG_CMD_STOP_MIRROR -> {
                helperClient.stopMirror()
                sendSignedResponse(device, rspChar, deviceKey, BleConstants.STATE_OFF, 0, challenge, "MIRROR_STOPPED")
                BleStateBus.update { it.copy(lastBleMessage = "Mac stopped Screen Mirroring") }
            }
            BleConstants.MSG_CMD_START_WEBCAM -> {
                val fg = BleStateBus.appInForeground
                BleStateBus.update {
                    it.copy(
                        remoteWebcamCommandSeq = it.remoteWebcamCommandSeq + 1L,
                        remoteWebcamStart = true,
                        lastBleMessage = if (fg) "Mac started Webcam" else "Open app on phone for Webcam",
                    )
                }
                sendSignedResponse(
                    device,
                    rspChar,
                    deviceKey,
                    if (fg) BleConstants.STATE_ON else BleConstants.STATE_OFF,
                    if (fg) 0 else -1,
                    challenge,
                    if (fg) "WEBCAM_STARTING" else "OPEN_APP_FOR_CAM",
                )
            }
            BleConstants.MSG_CMD_STOP_WEBCAM -> {
                BleStateBus.update {
                    it.copy(
                        remoteWebcamCommandSeq = it.remoteWebcamCommandSeq + 1L,
                        remoteWebcamStart = false,
                        lastBleMessage = "Mac stopped Webcam",
                    )
                }
                sendSignedResponse(device, rspChar, deviceKey, BleConstants.STATE_OFF, 0, challenge, "WEBCAM_STOPPED")
            }
        }
    }

    private fun sendError(device: BluetoothDevice, rspChar: BluetoothGattCharacteristic, code: String) {
        val bytes = code.toByteArray(Charsets.UTF_8).take(48).toByteArray()
        val out = ByteArray(1 + bytes.size)
        out[0] = BleConstants.MSG_RSP_ERROR
        System.arraycopy(bytes, 0, out, 1, bytes.size)
        enqueueMessage(device, rspChar, out)
    }

    private fun sendSignedResponse(
        device: BluetoothDevice,
        rspChar: BluetoothGattCharacteristic,
        deviceKey: ByteArray,
        state: Byte,
        errCode: Int,
        challenge: ByteArray,
        message: String,
    ) {
        val msgBytes = message.toByteArray(Charsets.UTF_8).take(90).toByteArray()
        val errBe = BleCrypto.intToBytesBe(errCode)
        val tag = BleCrypto.responseTag(deviceKey, state, errBe, challenge, msgBytes.size.toByte(), msgBytes)
        val out = ByteArray(1 + 1 + 4 + BleConstants.NONCE_LEN + 1 + msgBytes.size + tag.size)
        var o = 0
        out[o++] = BleConstants.MSG_RSP_RESULT
        out[o++] = state
        System.arraycopy(errBe, 0, out, o, 4); o += 4
        System.arraycopy(challenge, 0, out, o, BleConstants.NONCE_LEN); o += BleConstants.NONCE_LEN
        out[o++] = msgBytes.size.toByte()
        System.arraycopy(msgBytes, 0, out, o, msgBytes.size); o += msgBytes.size
        System.arraycopy(tag, 0, out, o, tag.size)
        enqueueMessage(device, rspChar, out)
    }

    private fun handleSetMacEndpointCommand(
        device: BluetoothDevice,
        rspChar: BluetoothGattCharacteristic,
        deviceKey: ByteArray,
        msg: ByteArray,
    ) {
        val headerLen = 1 + 8 + BleConstants.NONCE_LEN + 2 + 1
        if (msg.size < headerLen + BleConstants.HASH_LEN + 1) {
            sendError(device, rspChar, "MAC_EP_BAD_LEN")
            return
        }
        var o = 1
        val counterBe = msg.copyOfRange(o, o + 8); o += 8
        val counter = BleCrypto.bytesBeToLong(counterBe)
        val challenge = msg.copyOfRange(o, o + BleConstants.NONCE_LEN); o += BleConstants.NONCE_LEN
        val portBe = msg.copyOfRange(o, o + 2); o += 2
        val port = ((portBe[0].toInt() and 0xFF) shl 8) or (portBe[1].toInt() and 0xFF)
        val hostLenByte = msg[o]; o += 1
        val hostLen = hostLenByte.toInt() and 0xFF
        if (hostLen == 0 || hostLen > 64 || msg.size != o + hostLen + BleConstants.HASH_LEN) {
            sendError(device, rspChar, "MAC_EP_BAD_HOST")
            return
        }
        val hostBytes = msg.copyOfRange(o, o + hostLen); o += hostLen
        val providedTag = msg.copyOfRange(o, o + BleConstants.HASH_LEN)

        val expectedChallenge = activeChallenge
        val challengeValid = expectedChallenge != null &&
            System.currentTimeMillis() <= activeChallengeExpiresAtMs &&
            BleCrypto.constantTimeEquals(expectedChallenge, challenge)
        activeChallenge = null
        if (!challengeValid) {
            sendError(device, rspChar, "BAD_CHALLENGE")
            return
        }
        val expectedTag = BleCrypto.macEndpointTag(deviceKey, counterBe, challenge, portBe, hostLenByte, hostBytes)
        if (!BleCrypto.constantTimeEquals(expectedTag, providedTag)) {
            sendError(device, rspChar, "BAD_AUTH")
            return
        }
        val lastCounter = pairingStore.getLastCounter()
        if (counter <= lastCounter) {
            sendError(device, rspChar, "REPLAY_COUNTER")
            return
        }
        pairingStore.saveLastCounter(counter)

        val host = String(hostBytes, Charsets.UTF_8).trim()
        if (host.isEmpty() || port !in 1..65535) {
            sendError(device, rspChar, "MAC_EP_INVALID")
            return
        }
        getSharedPreferences("ih_remote_input", Context.MODE_PRIVATE)
            .edit()
            .putString("mac_host", host)
            .putInt("mac_port", port)
            .apply()
        BleStateBus.update { it.copy(macEndpointHost = host, macEndpointPort = port) }
        universalClipboard.updateMacHost(host)
        Log.i(TAG, "RX MAC_ENDPOINT ok -> $host:$port")
        sendSignedResponse(device, rspChar, deviceKey, BleConstants.STATE_UNKNOWN, 0, challenge, "$host:$port")
    }

    private suspend fun handleSetClipCommand(
        device: BluetoothDevice,
        rspChar: BluetoothGattCharacteristic,
        deviceKey: ByteArray,
        msg: ByteArray,
    ) {
        val minLen = 1 + 8 + BleConstants.NONCE_LEN + 8 + BleConstants.GCM_NONCE_LEN + BleConstants.GCM_TAG_LEN
        if (msg.size < minLen) {
            sendError(device, rspChar, "CLIP_BAD_LEN")
            return
        }
        var o = 1
        val counterBe = msg.copyOfRange(o, o + 8); o += 8
        val counter = BleCrypto.bytesBeToLong(counterBe)
        val challenge = msg.copyOfRange(o, o + BleConstants.NONCE_LEN); o += BleConstants.NONCE_LEN
        val createdAtMs = BleCrypto.bytesBeToLong(msg, o); o += 8
        val gcmNonce = msg.copyOfRange(o, o + BleConstants.GCM_NONCE_LEN); o += BleConstants.GCM_NONCE_LEN
        val ctAndTag = msg.copyOfRange(o, msg.size)

        val expectedChallenge = activeChallenge
        val challengeValid = expectedChallenge != null &&
            System.currentTimeMillis() <= activeChallengeExpiresAtMs &&
            BleCrypto.constantTimeEquals(expectedChallenge, challenge)
        activeChallenge = null
        if (!challengeValid) {
            sendError(device, rspChar, "BAD_CHALLENGE")
            return
        }
        val lastCounter = pairingStore.getLastCounter()
        if (counter <= lastCounter) {
            sendError(device, rspChar, "REPLAY_COUNTER")
            return
        }
        pairingStore.saveLastCounter(counter)

        val res = clipboardSync.handleIncomingFromMac(
            deviceKey = deviceKey,
            counterBe = counterBe,
            challenge = challenge,
            createdAtMs = createdAtMs,
            gcmNonce = gcmNonce,
            ctAndTag = ctAndTag,
        )
        res.fold(
            onSuccess = { status ->
                val statusBytes = status.toByteArray(Charsets.UTF_8).take(32).toByteArray()
                val out = ByteArray(1 + BleConstants.NONCE_LEN + 1 + 1 + statusBytes.size)
                var p = 0
                out[p++] = BleConstants.MSG_RSP_CLIP_ACK
                System.arraycopy(challenge, 0, out, p, BleConstants.NONCE_LEN); p += BleConstants.NONCE_LEN
                out[p++] = 1
                out[p++] = statusBytes.size.toByte()
                System.arraycopy(statusBytes, 0, out, p, statusBytes.size)
                enqueueClipMessage(device, rspChar, out)
            },
            onFailure = { err ->
                sendError(device, rspChar, err.message?.take(32) ?: "CLIP_ERR")
            },
        )
    }

    companion object {
        private const val TAG = "IH_BLE"
        private const val CHANNEL_ID = "ih_ble_service"
        private const val NOTIFICATION_ID = 2001
        private const val NOTIFY_ACK_TIMEOUT_MS = 3_000L

        const val ACTION_START = "com.instanthotspot.ble.START"
        const val ACTION_STOP = "com.instanthotspot.ble.STOP"
        const val ACTION_ENABLE_PAIRING = "com.instanthotspot.ble.ENABLE_PAIRING"
        const val ACTION_CANCEL_PAIRING = "com.instanthotspot.ble.CANCEL_PAIRING"
        const val ACTION_SUBMIT_CODE = "com.instanthotspot.ble.SUBMIT_CODE"
        const val ACTION_UNPAIR = "com.instanthotspot.ble.UNPAIR"
        const val ACTION_CONNECT_MAC_TO_HOTSPOT = "com.instanthotspot.ble.CONNECT_MAC_TO_HOTSPOT"
        const val ACTION_SET_CLIPBOARD_ENABLED = "com.instanthotspot.ble.SET_CLIPBOARD_ENABLED"
        const val EXTRA_CODE = "code"
        const val EXTRA_ENABLED = "enabled"

        @Volatile var activeInstance: BleHotspotService? = null

        fun start(context: Context) {
            val intent = Intent(context, BleHotspotService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun sendAction(context: Context, action: String, code: String? = null) {
            val intent = Intent(context, BleHotspotService::class.java).setAction(action)
            if (code != null) intent.putExtra(EXTRA_CODE, code)
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
