package com.instanthotspot.ble

import android.content.Context
import android.os.Build
import android.util.Log
import com.instanthotspot.adb.HelperClient
import com.instanthotspot.protocol.HelperProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong

/**
 * Encrypted TCP client connecting to the Mac Universal Clipboard hub (port 49556).
 * Relays BOTH text (<= 64 KB) and images (<= 8 MB: PNG/JPEG/WebP) across ALL paired
 * devices (Mac <-> S24 <-> SM-X115) with true origin labels.
 *
 * Security:
 * - Separate HKDF-SHA256 derived key ("IH-UCLIPS-KEY-V1").
 * - Fresh 12-byte AES-256-GCM nonce and strictly increasing seq per frame.
 * - NEVER logs text, image bytes, filenames, URLs, or keys.
 */
class UniversalClipboardClient(
    context: Context,
    private val helperClient: HelperClient,
    private val pairingStore: BlePairingStore,
    private val isEnabled: () -> Boolean,
    private val isHelperAlive: () -> Boolean,
    private val onStatusUpdate: (String) -> Unit,
) {
    private val appCtx = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val txSeq = AtomicLong(System.currentTimeMillis() and 0xFFFF_FFFFL)
    private val txLock = Any()

    @Volatile private var running = false
    @Volatile private var connected = false
    @Volatile private var targetHost: String? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var outStream: DataOutputStream? = null
    private var lastRxSeq = 0L
    private var connectJob: Job? = null

    private val lock = Any()
    private var lastKnownCreatedAtMs = 0L
    private var lastAppliedCreatedAtMs = 0L
    private var lastAppliedDigest: ByteArray? = null
    private var lastWrittenDigest: ByteArray? = null
    private var lastWrittenAtMs = 0L

    val displayName: String = Build.MODEL.takeIf { !it.isNullOrBlank() } ?: "Android"

    fun isConnected(): Boolean = connected

    fun start() {
        if (running) return
        running = true
        targetHost = loadSavedMacHost()
        startConnectorLoop()
    }

    fun updateMacHost(host: String?) {
        val clean = host?.trim().orEmpty()
        if (clean.isEmpty()) return
        if (clean != targetHost) {
            targetHost = clean
            Log.i(TAG, "UCLIP target Mac updated -> $clean:$TCP_PORT")
            closeSocketOnly()
        }
    }

    fun stop() {
        running = false
        connectJob?.cancel()
        connectJob = null
        closeSocketOnly()
        scope.cancel()
    }

    private fun loadSavedMacHost(): String? {
        val fromBus = BleStateBus.state.value.macEndpointHost?.trim()
        if (!fromBus.isNullOrEmpty() && !fromBus.contains(':')) return fromBus
        val prefs = appCtx.getSharedPreferences("ih_remote_input", Context.MODE_PRIVATE)
        val saved = prefs.getString("mac_host", null)?.trim()
        return saved?.takeIf { it.isNotEmpty() && !it.contains(':') }
    }

    private fun startConnectorLoop() {
        connectJob?.cancel()
        connectJob = scope.launch {
            var backoffMs = 1_500L
            while (running) {
                if (!isEnabled() || !pairingStore.isPaired()) {
                    delay(2_500L)
                    continue
                }
                val host = loadSavedMacHost() ?: targetHost
                if (host.isNullOrBlank()) {
                    delay(2_500L)
                    continue
                }
                targetHost = host
                val ok = runSession(host)
                backoffMs = if (ok) 1_500L else (backoffMs * 2).coerceAtMost(10_000L)
                delay(backoffMs)
            }
        }
    }

    private suspend fun runSession(host: String): Boolean {
        val deviceKey = pairingStore.readDeviceKey() ?: return false
        val hubKey = deriveHubKey(deviceKey)
        deviceKey.fill(0)
        var sock: Socket? = null
        try {
            sock = Socket().apply {
                tcpNoDelay = true
                connect(InetSocketAddress(host, TCP_PORT), 4_000)
                soTimeout = 0
            }
            val input = DataInputStream(sock.getInputStream())
            val output = DataOutputStream(sock.getOutputStream())
            socket = sock
            outStream = output
            lastRxSeq = 0L
            connected = true
            Log.i(TAG, "UCLIP connected to $host:$TCP_PORT as $displayName")

            // Send HELLO immediately so the hub authenticates & registers our device name.
            val nameBytes = displayName.toByteArray(Charsets.UTF_8).take(32).toByteArray()
            val hello = ByteArray(2 + nameBytes.size)
            hello[0] = OP_HELLO
            hello[1] = nameBytes.size.toByte()
            System.arraycopy(nameBytes, 0, hello, 2, nameBytes.size)
            sendFrame(output, hubKey, hello)

            while (running && !sock.isClosed) {
                val frameLen = input.readInt()
                if (frameLen <= 0 || frameLen > MAX_FRAME_BYTES) {
                    Log.w(TAG, "UCLIP bad frame len=$frameLen -> closing")
                    break
                }
                val packet = ByteArray(frameLen)
                input.readFully(packet)
                handleIncomingPacket(hubKey, packet)
            }
            return true
        } catch (t: Throwable) {
            Log.i(TAG, "UCLIP disconnected: ${t.javaClass.simpleName}")
            return false
        } finally {
            connected = false
            outStream = null
            runCatching { sock?.close() }
            if (socket === sock) socket = null
            hubKey.fill(0)
        }
    }

    private suspend fun handleIncomingPacket(hubKey: ByteArray, packet: ByteArray) {
        val headerLen = 1 + 8 + BleConstants.GCM_NONCE_LEN
        if (packet.size < headerLen + BleConstants.GCM_TAG_LEN + 1) return
        if (packet[0] != VERSION) return
        val seqBe = packet.copyOfRange(1, 9)
        val seq = BleCrypto.bytesBeToLong(seqBe)
        if (seq <= lastRxSeq) return
        val nonce = packet.copyOfRange(9, 9 + BleConstants.GCM_NONCE_LEN)
        val ctAndTag = packet.copyOfRange(9 + BleConstants.GCM_NONCE_LEN, packet.size)
        val aad = "IH-UCLIPS-V1".toByteArray(Charsets.UTF_8) + byteArrayOf(VERSION) + seqBe
        val pt = try {
            BleCrypto.decryptAesGcm(hubKey, nonce, ctAndTag, aad)
        } catch (t: Throwable) {
            Log.w(TAG, "UCLIP decrypt FAILED seq=$seq len=${packet.size}: ${t.javaClass.simpleName}")
            return
        }
        lastRxSeq = seq
        try {
            if (pt.isEmpty()) return
            when (pt[0]) {
                OP_CLIP_ITEM -> handleIncomingClipItem(pt)
                OP_PONG -> Unit
            }
        } finally {
            pt.fill(0)
        }
    }

    private suspend fun handleIncomingClipItem(data: ByteArray) {
        if (!isEnabled() || !isHelperAlive()) return
        if (data.size < 1 + 1 + 8 + 1) return
        var o = 1
        val kind = data[o++]
        val createdAtMs = BleCrypto.bytesBeToLong(data, o); o += 8
        val originLen = data[o++].toInt() and 0xFF
        if (o + originLen + 1 > data.size) return
        val origin = String(data, o, originLen, Charsets.UTF_8).ifBlank { "Device" }
        o += originLen
        val mimeLen = data[o++].toInt() and 0xFF
        if (o + mimeLen + 4 > data.size) return
        val mime = String(data, o, mimeLen, Charsets.UTF_8)
        o += mimeLen
        val payloadLen = ByteBuffer.wrap(data, o, 4).order(ByteOrder.BIG_ENDIAN).int; o += 4
        if (payloadLen <= 0 || o + payloadLen != data.size) return

        val now = System.currentTimeMillis()
        if (createdAtMs <= 0L || createdAtMs - now > BleConstants.MAX_FUTURE_SKEW_MS || now - createdAtMs > BleConstants.CLIP_TTL_MS) {
            Log.i(TAG, "UCLIP skipped stale/skewed clip ageMs=${now - createdAtMs}")
            return
        }
        val payload = data.copyOfRange(o, o + payloadLen)
        val digest = BleCrypto.sha256(payload)
        val skipReason = synchronized(lock) {
            when {
                lastAppliedDigest != null &&
                    BleCrypto.constantTimeEquals(lastAppliedDigest!!, digest) &&
                    createdAtMs == lastAppliedCreatedAtMs -> "dup_exact"
                createdAtMs < lastKnownCreatedAtMs -> "older($createdAtMs<$lastKnownCreatedAtMs)"
                else -> {
                    lastKnownCreatedAtMs = createdAtMs
                    lastAppliedCreatedAtMs = createdAtMs
                    lastAppliedDigest = digest
                    lastWrittenDigest = digest
                    lastWrittenAtMs = now
                    null
                }
            }
        }
        if (skipReason != null) {
            Log.i(TAG, "UCLIP RX dropped reason=$skipReason from=$origin len=${payload.size}")
            return
        }

        try {
            when (kind) {
                KIND_TEXT -> {
                    if (payload.size > HelperProtocol.MAX_CLIP_TEXT_BYTES_LAN) return
                    val text = String(payload, Charsets.UTF_8)
                    val res = helperClient.setClip(text)
                    res.onSuccess {
                        onStatusUpdate("Text from $origin (${payload.size} B)")
                        Log.i(TAG, "UCLIP RX text from=$origin len=${payload.size}")
                    }.onFailure { err ->
                        Log.w(TAG, "UCLIP text write failed: ${err.message}")
                    }
                }
                KIND_IMAGE -> {
                    if (payload.size > HelperProtocol.MAX_CLIP_IMAGE_BYTES) return
                    if (mime != "image/png" && mime != "image/jpeg" && mime != "image/webp") return
                    val res = helperClient.setClipImage(payload, mime, "InstantHotspot:$origin")
                    res.onSuccess {
                        onStatusUpdate("Image from $origin (${payload.size / 1024} KB)")
                        Log.i(TAG, "UCLIP RX image from=$origin mime=$mime len=${payload.size}")
                    }.onFailure { err ->
                        Log.w(TAG, "UCLIP image write failed: ${err.message}")
                        onStatusUpdate("Image sync failed (restart helper?)")
                    }
                }
            }
        } finally {
            payload.fill(0)
        }
    }

    /** Sends local text or image to the Mac hub (which relays to ALL other paired devices). */
    fun pushLocalClip(kind: Byte, mime: String, createdAtMs: Long, bytes: ByteArray): Boolean {
        if (!connected || !isEnabled()) return false
        val out = outStream ?: return false
        val deviceKey = pairingStore.readDeviceKey() ?: return false
        val digest = BleCrypto.sha256(bytes)
        val skipReason = synchronized(lock) {
            val now = System.currentTimeMillis()
            when {
                // Suppress immediate OS clipboard-change echo within 5s of a remote write.
                lastWrittenDigest != null &&
                    BleCrypto.constantTimeEquals(lastWrittenDigest!!, digest) &&
                    now - lastWrittenAtMs < 5_000L -> "echo"
                lastAppliedDigest != null &&
                    BleCrypto.constantTimeEquals(lastAppliedDigest!!, digest) &&
                    createdAtMs == lastAppliedCreatedAtMs -> "dup_exact"
                else -> {
                    lastKnownCreatedAtMs = createdAtMs
                    lastAppliedCreatedAtMs = createdAtMs
                    lastAppliedDigest = digest
                    null
                }
            }
        }
        if (skipReason != null) {
            Log.i(TAG, "UCLIP TX skipped reason=$skipReason len=${bytes.size} mime=$mime")
            deviceKey.fill(0)
            return true
        }
        val copy = bytes.copyOf()
        val hubKey = deriveHubKey(deviceKey)
        deviceKey.fill(0)
        scope.launch {
            try {
                val frame = encodeClipItem(kind, createdAtMs, displayName, mime, copy)
                sendFrame(out, hubKey, frame)
                val desc = if (kind == KIND_IMAGE) "image (${copy.size / 1024} KB)" else "text (${copy.size} B)"
                onStatusUpdate("Sent $desc to all")
                Log.i(TAG, "UCLIP TX $desc mime=$mime")
            } catch (t: Throwable) {
                Log.w(TAG, "UCLIP TX failed: ${t.javaClass.simpleName}")
                closeSocketOnly()
            } finally {
                copy.fill(0)
                hubKey.fill(0)
            }
        }
        return true
    }

    private fun sendFrame(out: DataOutputStream, hubKey: ByteArray, plaintext: ByteArray) {
        val seq = txSeq.incrementAndGet()
        val seqBe = BleCrypto.longToBytesBe(seq)
        val aad = "IH-UCLIPS-V1".toByteArray(Charsets.UTF_8) + byteArrayOf(VERSION) + seqBe
        val (nonce, ctAndTag) = BleCrypto.encryptAesGcm(hubKey, plaintext, aad)
        val packetLen = 1 + 8 + nonce.size + ctAndTag.size
        synchronized(txLock) {
            out.writeInt(packetLen)
            out.writeByte(VERSION.toInt())
            out.write(seqBe)
            out.write(nonce)
            out.write(ctAndTag)
            out.flush()
        }
    }

    private fun closeSocketOnly() {
        connected = false
        outStream = null
        runCatching { socket?.close() }
        socket = null
    }

    private fun encodeClipItem(
        kind: Byte,
        createdAtMs: Long,
        origin: String,
        mime: String,
        payload: ByteArray,
    ): ByteArray {
        val originBytes = origin.toByteArray(Charsets.UTF_8).take(32).toByteArray()
        val mimeBytes = mime.toByteArray(Charsets.UTF_8).take(32).toByteArray()
        val total = 1 + 1 + 8 + 1 + originBytes.size + 1 + mimeBytes.size + 4 + payload.size
        val buf = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN)
        buf.put(OP_CLIP_ITEM)
        buf.put(kind)
        buf.putLong(createdAtMs)
        buf.put(originBytes.size.toByte())
        buf.put(originBytes)
        buf.put(mimeBytes.size.toByte())
        buf.put(mimeBytes)
        buf.putInt(payload.size)
        buf.put(payload)
        return buf.array()
    }

    private fun deriveHubKey(deviceKey: ByteArray): ByteArray = BleCrypto.hkdfSha256(
        ikm = deviceKey,
        salt = "IH-UCLIPS-SALT-V1".toByteArray(Charsets.UTF_8),
        info = "IH-UCLIPS-KEY-V1".toByteArray(Charsets.UTF_8),
    )

    companion object {
        private const val TAG = "IH_UCLIP"
        const val TCP_PORT = 49556
        private const val VERSION: Byte = 0x01
        private const val MAX_FRAME_BYTES = HelperProtocol.MAX_CLIP_IMAGE_BYTES + 4096

        private const val OP_HELLO: Byte = 0x01
        private const val OP_CLIP_ITEM: Byte = 0x02
        private const val OP_PING: Byte = 0x03
        private const val OP_PONG: Byte = 0x04

        const val KIND_TEXT: Byte = 0x01
        const val KIND_IMAGE: Byte = 0x02
    }
}
