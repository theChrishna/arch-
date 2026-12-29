package com.instanthotspot.app

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.instanthotspot.ble.BleCrypto
import com.instanthotspot.ble.BlePairingStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypted UDP client for sending touchpad & keyboard events from the phone to
 * the paired Mac over hotspot Wi-Fi / LAN / Tailscale.
 *
 * Security:
 * - Derives a separate AES-256-GCM key from the BLE pairing key (HKDF-SHA256).
 * - Fresh 12-byte nonce and strictly increasing seq per datagram.
 * - NEVER logs keystrokes or typed text.
 */
class RemoteInputClient(context: Context) {
    private val appCtx = context.applicationContext
    private val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val pairingStore = BlePairingStore(appCtx)
    private val nsdManager = appCtx.getSystemService(Context.NSD_SERVICE) as NsdManager
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    private val socketLock = Any()
    private val seq = AtomicLong(System.currentTimeMillis() and 0xFFFF_FFFFL)
    private var socket: DatagramSocket? = null
    private var cachedHost: String? = null
    private var cachedAddress: InetAddress? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    private val _discoveredEndpoint = MutableStateFlow<Pair<String, Int>?>(null)
    val discoveredEndpoint: StateFlow<Pair<String, Int>?> = _discoveredEndpoint.asStateFlow()

    private val _status = MutableStateFlow("Ready")
    val status: StateFlow<String> = _status.asStateFlow()

    private val _warning = MutableStateFlow<String?>(null)
    val warning: StateFlow<String?> = _warning.asStateFlow()

    @Volatile private var rxRunning = false

    // Session-cached derived AES-256-GCM key so touch events NEVER hit Keystore/HKDF per frame.
    // Zeroed immediately when the Trackpad screen closes.
    private val keyLock = Any()
    private var cachedInputKeyBytes: ByteArray? = null
    private var cachedInputKeySpec: SecretKeySpec? = null
    private var cachedCipher: Cipher? = null
    private val aadPrefix = "IH-INPUT-V1".toByteArray(Charsets.UTF_8)
    private val replyAadPrefix = "IH-INPUT-R-V1".toByteArray(Charsets.UTF_8)
    private val secureRandom = java.security.SecureRandom()

    // Coalesced MOVE deltas so rapid touch frames never build a lagging UDP backlog.
    private val moveLock = Any()
    private var pendingMoveDx = 0f
    private var pendingMoveDy = 0f
    private var moveScheduled = false
    private var pendingMoveHost = ""
    private var pendingMovePort = DEFAULT_PORT

    // Coalesced SCROLL deltas (same zero-backlog strategy).
    private val scrollLock = Any()
    private var pendingScrollDx = 0f
    private var pendingScrollDy = 0f
    private var scrollScheduled = false
    private var pendingScrollHost = ""
    private var pendingScrollPort = DEFAULT_PORT

    fun clearWarning() {
        _warning.value = null
    }

    /** Pre-derives the session AES key off the main thread when the Trackpad screen opens. */
    fun warmUp() {
        scope.launch {
            getOrDeriveInputKey()
        }
    }

    private fun getOrDeriveInputKey(): Pair<SecretKeySpec, ByteArray>? {
        synchronized(keyLock) {
            val spec = cachedInputKeySpec
            val bytes = cachedInputKeyBytes
            if (spec != null && bytes != null) {
                return spec to bytes
            }
            val deviceKey = pairingStore.readDeviceKey() ?: return null
            val inputKey = BleCrypto.hkdfSha256(
                ikm = deviceKey,
                salt = "IH-INPUT-SALT-V1".toByteArray(Charsets.UTF_8),
                info = "IH-INPUT-KEY-V1".toByteArray(Charsets.UTF_8),
            )
            deviceKey.fill(0)
            val newSpec = SecretKeySpec(inputKey, "AES")
            cachedInputKeyBytes = inputKey
            cachedInputKeySpec = newSpec
            return newSpec to inputKey
        }
    }

    private fun getCipher(): Cipher = cachedCipher ?: Cipher.getInstance("AES/GCM/NoPadding").also {
        cachedCipher = it
    }

    fun loadSavedHost(): String = prefs.getString(KEY_HOST, "").orEmpty()
    fun loadSavedPort(): Int = prefs.getInt(KEY_PORT, DEFAULT_PORT)
    fun loadSensitivity(): Float = prefs.getFloat(KEY_SENSITIVITY, DEFAULT_SENSITIVITY).coerceIn(MIN_SENSITIVITY, MAX_SENSITIVITY)

    fun saveSensitivity(value: Float) {
        prefs.edit().putFloat(KEY_SENSITIVITY, value.coerceIn(MIN_SENSITIVITY, MAX_SENSITIVITY)).apply()
    }

    fun saveEndpoint(host: String, port: Int) {
        prefs.edit()
            .putString(KEY_HOST, host.trim())
            .putInt(KEY_PORT, port)
            .apply()
        cachedHost = null
        cachedAddress = null
    }

    fun startDiscovery() {
        if (discoveryListener != null) return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType?.contains("_ihinput._udp") == true) {
                    @Suppress("DEPRECATION")
                    nsdManager.resolveService(
                        serviceInfo,
                        object : NsdManager.ResolveListener {
                            override fun onResolveFailed(si: NsdServiceInfo, err: Int) {}
                            override fun onServiceResolved(si: NsdServiceInfo) {
                                val chosen = if (android.os.Build.VERSION.SDK_INT >= 34) {
                                    val addrs = si.hostAddresses
                                    addrs.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                                        ?: addrs.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                                } else {
                                    @Suppress("DEPRECATION")
                                    si.host
                                } ?: return
                                val host = chosen.hostAddress?.substringBefore('%') ?: return
                                val isIpv4 = chosen is Inet4Address
                                val current = _discoveredEndpoint.value?.first
                                // Never overwrite a discovered IPv4 with an IPv6 address.
                                if (!isIpv4 && current != null && !current.contains(':')) {
                                    return
                                }
                                val port = if (si.port > 0) si.port else DEFAULT_PORT
                                _discoveredEndpoint.value = host to port
                                _status.value = if (isIpv4) "Ready" else "Found IPv6 (prefer IPv4)"
                                Log.i(TAG, "Discovered input server at $host:$port (ipv4=$isIpv4)")
                            }
                        },
                    )
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                stopDiscovery()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        discoveryListener = listener
        runCatching {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            discoveryListener = null
        }
    }

    fun stopDiscovery() {
        val listener = discoveryListener ?: return
        discoveryListener = null
        runCatching { nsdManager.stopServiceDiscovery(listener) }
    }

    fun sendMove(host: String, port: Int, dx: Float, dy: Float) {
        val shouldSchedule: Boolean
        synchronized(moveLock) {
            pendingMoveDx += dx
            pendingMoveDy += dy
            pendingMoveHost = host
            pendingMovePort = port
            shouldSchedule = !moveScheduled
            moveScheduled = true
        }
        if (shouldSchedule) {
            scope.launch {
                val h: String
                val p: Int
                val sdx: Float
                val sdy: Float
                synchronized(moveLock) {
                    h = pendingMoveHost
                    p = pendingMovePort
                    sdx = pendingMoveDx
                    sdy = pendingMoveDy
                    pendingMoveDx = 0f
                    pendingMoveDy = 0f
                    moveScheduled = false
                }
                if (sdx != 0f || sdy != 0f) {
                    val payload = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
                        .put(OP_MOVE)
                        .putFloat(sdx)
                        .putFloat(sdy)
                        .array()
                    sendEncryptedNow(h, p, payload)
                }
            }
        }
    }

    fun sendClick(host: String, port: Int, button: Int, action: Int = ACTION_TAP) {
        val payload = byteArrayOf(OP_CLICK, button.toByte(), action.toByte())
        sendEncrypted(host, port, payload)
    }

    fun sendScroll(host: String, port: Int, dx: Float, dy: Float) {
        val shouldSchedule: Boolean
        synchronized(scrollLock) {
            pendingScrollDx += dx
            pendingScrollDy += dy
            pendingScrollHost = host
            pendingScrollPort = port
            shouldSchedule = !scrollScheduled
            scrollScheduled = true
        }
        if (shouldSchedule) {
            scope.launch {
                val h: String
                val p: Int
                val sdx: Float
                val sdy: Float
                synchronized(scrollLock) {
                    h = pendingScrollHost
                    p = pendingScrollPort
                    sdx = pendingScrollDx
                    sdy = pendingScrollDy
                    pendingScrollDx = 0f
                    pendingScrollDy = 0f
                    scrollScheduled = false
                }
                if (sdx != 0f || sdy != 0f) {
                    val payload = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
                        .put(OP_SCROLL)
                        .putFloat(sdx)
                        .putFloat(sdy)
                        .array()
                    sendEncryptedNow(h, p, payload)
                }
            }
        }
    }

    fun sendKey(host: String, port: Int, macKeyCode: Int, flags: Int = 0) {
        val payload = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
            .put(OP_KEY)
            .putShort(macKeyCode.toShort())
            .put(flags.toByte())
            .array()
        sendEncrypted(host, port, payload)
    }

    /** Sends [count] backspace (Delete) key presses in order (used for live typing diffs & Clear). */
    fun sendBackspaces(host: String, port: Int, count: Int) {
        repeat(count.coerceIn(0, 512)) {
            sendKey(host, port, KEY_DELETE)
        }
    }

    /** Sends UTF-8 text (never logged!). */
    fun sendText(host: String, port: Int, text: String) {
        val utf8 = text.toByteArray(Charsets.UTF_8)
        if (utf8.isEmpty()) return
        val maxLen = 256
        var offset = 0
        while (offset < utf8.size) {
            var len = minOf(maxLen, utf8.size - offset)
            // Do not split a multi-byte UTF-8 sequence across packets.
            while (len > 1 && offset + len < utf8.size && (utf8[offset + len].toInt() and 0xC0) == 0x80) {
                len--
            }
            val payload = ByteBuffer.allocate(3 + len).order(ByteOrder.LITTLE_ENDIAN)
                .put(OP_TEXT)
                .putShort(len.toShort())
                .put(utf8, offset, len)
                .array()
            sendEncrypted(host, port, payload, zeroPlaintextAfterSend = true)
            offset += len
        }
        utf8.fill(0)
    }

    fun sendPing(host: String, port: Int) {
        sendEncrypted(host, port, byteArrayOf(OP_PING), isPing = true)
    }

    fun sendGesture(host: String, port: Int, gestureId: Int) {
        Log.i(TAG, "Sending gesture id=$gestureId")
        sendEncrypted(host, port, byteArrayOf(OP_GESTURE, gestureId.toByte()))
    }

    fun sendMultiGesture(host: String, port: Int, action: Int) {
        Log.i(TAG, "Sending multi-gesture action=$action")
        sendEncrypted(host, port, byteArrayOf(OP_MULTI_GESTURE, action.toByte()))
    }

    private fun sendEncrypted(
        host: String,
        port: Int,
        plaintext: ByteArray,
        zeroPlaintextAfterSend: Boolean = false,
        isPing: Boolean = false,
    ) {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty() || port !in 1..65535) {
            if (zeroPlaintextAfterSend) plaintext.fill(0)
            _status.value = "Enter Mac IP and port"
            return
        }
        scope.launch {
            sendEncryptedNow(cleanHost, port, plaintext, zeroPlaintextAfterSend, isPing)
        }
    }

    private fun sendEncryptedNow(
        rawHost: String,
        port: Int,
        plaintext: ByteArray,
        zeroPlaintextAfterSend: Boolean = false,
        isPing: Boolean = false,
    ) {
        val cleanHost = rawHost.trim()
        if (cleanHost.isEmpty() || port !in 1..65535) {
            if (zeroPlaintextAfterSend) plaintext.fill(0)
            _status.value = "Enter Mac IP and port"
            return
        }
        val keyPair = getOrDeriveInputKey() ?: run {
            if (zeroPlaintextAfterSend) plaintext.fill(0)
            _status.value = "Pair with your Mac first"
            return
        }
        try {
            val seqNum = seq.incrementAndGet()
            val seqBe = BleCrypto.longToBytesBe(seqNum)
            val aad = ByteArray(aadPrefix.size + 1 + 8)
            System.arraycopy(aadPrefix, 0, aad, 0, aadPrefix.size)
            aad[aadPrefix.size] = VERSION
            System.arraycopy(seqBe, 0, aad, aadPrefix.size + 1, 8)

            val nonce = ByteArray(12)
            secureRandom.nextBytes(nonce)
            val cipher = getCipher()
            cipher.init(Cipher.ENCRYPT_MODE, keyPair.first, GCMParameterSpec(128, nonce))
            cipher.updateAAD(aad)
            val ctAndTag = cipher.doFinal(plaintext)

            val packet = ByteArray(1 + 8 + nonce.size + ctAndTag.size)
            var o = 0
            packet[o++] = VERSION
            System.arraycopy(seqBe, 0, packet, o, 8); o += 8
            System.arraycopy(nonce, 0, packet, o, nonce.size); o += nonce.size
            System.arraycopy(ctAndTag, 0, packet, o, ctAndTag.size)

            synchronized(socketLock) {
                val addr = if (cachedHost == cleanHost && cachedAddress != null) {
                    cachedAddress!!
                } else {
                    InetAddress.getByName(cleanHost).also {
                        cachedHost = cleanHost
                        cachedAddress = it
                    }
                }
                val sock = socket ?: DatagramSocket().also {
                    runCatching { it.trafficClass = 0x10 } // IPTOS_LOWDELAY for snappy input
                    socket = it
                    startReplyListener(it)
                }
                sock.send(DatagramPacket(packet, packet.size, addr, port))
                if (isPing) {
                    Log.i(TAG, "Sent PING to ${addr.hostAddress}:$port")
                    _status.value = "Ping sent to ${addr.hostAddress}:$port"
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "UDP send failed: ${t.javaClass.simpleName}")
            _status.value = "Send failed: ${t.message ?: t.javaClass.simpleName}"
        } finally {
            if (zeroPlaintextAfterSend) plaintext.fill(0)
        }
    }

    private fun startReplyListener(sock: DatagramSocket) {
        if (rxRunning) return
        rxRunning = true
        Thread {
            val buf = ByteArray(128)
            while (rxRunning && !sock.isClosed) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    if (pkt.length >= 1 + 8 + 12 + 16 + 2) {
                        handleReplyPacket(buf.copyOf(pkt.length))
                    }
                } catch (_: Throwable) {
                    if (!rxRunning || sock.isClosed) break
                }
            }
        }.apply {
            isDaemon = true
            name = "ih-input-rx"
            start()
        }
    }

    private fun handleReplyPacket(packet: ByteArray) {
        if (packet[0] != VERSION) return
        val keyPair = getOrDeriveInputKey() ?: return
        try {
            val seqBe = packet.copyOfRange(1, 9)
            val nonce = packet.copyOfRange(9, 21)
            val ctAndTag = packet.copyOfRange(21, packet.size)
            val aad = replyAadPrefix + byteArrayOf(VERSION) + seqBe
            val pt = BleCrypto.decryptAesGcm(keyPair.second, nonce, ctAndTag, aad)
            if (pt.size == 2 && pt[0] == OP_WARNING) {
                when (pt[1].toInt() and 0xFF) {
                    WARN_NONE -> _warning.value = null
                    WARN_NO_TEXT_FIELD -> _warning.value = "No text field selected on Mac — click where you want to type."
                }
            }
        } catch (_: Throwable) {
            // Drop unauthenticated replies silently.
        }
    }

    fun close() {
        rxRunning = false
        stopDiscovery()
        synchronized(socketLock) {
            runCatching { socket?.close() }
            socket = null
            cachedHost = null
            cachedAddress = null
        }
        synchronized(keyLock) {
            cachedInputKeyBytes?.fill(0)
            cachedInputKeyBytes = null
            cachedInputKeySpec = null
            cachedCipher = null
        }
    }

    companion object {
        private const val TAG = "IH_INPUT"
        private const val PREFS_NAME = "ih_remote_input"
        private const val KEY_HOST = "mac_host"
        private const val KEY_PORT = "mac_port"
        private const val KEY_SENSITIVITY = "trackpad_sensitivity"
        private const val SERVICE_TYPE = "_ihinput._udp."
        const val DEFAULT_PORT = 49555
        const val DEFAULT_SENSITIVITY = 1.6f
        const val MIN_SENSITIVITY = 0.6f
        const val MAX_SENSITIVITY = 4.0f

        private const val VERSION: Byte = 0x01
        private const val OP_MOVE: Byte = 0x01
        private const val OP_CLICK: Byte = 0x02
        private const val OP_SCROLL: Byte = 0x03
        private const val OP_KEY: Byte = 0x04
        private const val OP_TEXT: Byte = 0x05
        private const val OP_PING: Byte = 0x06
        private const val OP_GESTURE: Byte = 0x07
        private const val OP_WARNING: Byte = 0x08
        private const val OP_MULTI_GESTURE: Byte = 0x09

        private const val WARN_NONE = 0x00
        private const val WARN_NO_TEXT_FIELD = 0x01

        const val BUTTON_LEFT = 0
        const val BUTTON_RIGHT = 1
        const val ACTION_TAP = 0
        const val ACTION_DOWN = 1
        const val ACTION_UP = 2

        const val GESTURE_SWIPE_UP = 0x01
        const val GESTURE_SWIPE_DOWN = 0x02
        const val GESTURE_SWIPE_LEFT = 0x03
        const val GESTURE_SWIPE_RIGHT = 0x04
        const val GESTURE_PINCH_OUT = 0x05
        const val GESTURE_PINCH_IN = 0x06

        const val MULTI_GESTURE_SPREAD = 0x01
        const val MULTI_GESTURE_PINCH = 0x02

        // Standard macOS virtual key codes (Carbon kVK_*)
        const val KEY_A = 0
        const val KEY_Z = 6
        const val KEY_X = 7
        const val KEY_C = 8
        const val KEY_V = 9
        const val KEY_RETURN = 36
        const val KEY_TAB = 48
        const val KEY_SPACE = 49
        const val KEY_DELETE = 51
        const val KEY_ESCAPE = 53
        const val KEY_LEFT = 123
        const val KEY_RIGHT = 124
        const val KEY_DOWN = 125
        const val KEY_UP = 126

        const val FLAG_CMD = 0x01
        const val FLAG_SHIFT = 0x02
        const val FLAG_ALT = 0x04
        const val FLAG_CTRL = 0x08
    }
}
