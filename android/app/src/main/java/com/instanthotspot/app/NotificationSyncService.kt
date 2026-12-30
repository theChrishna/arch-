package com.instanthotspot.app

import android.app.Notification
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.instanthotspot.ble.BleCrypto
import com.instanthotspot.ble.BlePairingStore
import com.instanthotspot.ble.BleStateBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypted NotificationListenerService (v1: mirror + two-way dismiss, room for v2 quick reply).
 *
 * Guarantees:
 * - Off by default; never backfills existing notifications when turned on.
 * - Never sends notifications received or dismissed while sync is off.
 * - Allowlist-only: ignores any package not explicitly enabled by the user.
 * - Hard-drops VISIBILITY_SECRET notifications before reading any text.
 * - Does NOT mask VISIBILITY_PRIVATE (honors per-app "Hide message text" toggle instead).
 * - Runs as a system-bound listener so it keeps working when the screen is locked or the app
 *   is swiped away.
 * - NEVER logs notification titles, sender names, message bodies, or keys.
 */
class NotificationSyncService : NotificationListenerService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val txExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ih-notif-tx").apply { isDaemon = true }
    }
    private val secureRandom = SecureRandom()
    private val aadPrefix = "IH-NOTIF-V1".toByteArray(Charsets.UTF_8)

    private val connLock = Any()
    private var socket: Socket? = null
    private var dataOut: DataOutputStream? = null
    private var activeKeySpec: SecretKeySpec? = null
    private var activeKeyBytes: ByteArray? = null
    private val txSeq = AtomicLong(0L)
    private val rxRunning = AtomicBoolean(false)
    private var rxThread: Thread? = null
    private val connectInFlight = AtomicBoolean(false)

    // Ephemeral RAM-only maps cleared whenever sync turns off or disconnects.
    private val idToKey = ConcurrentHashMap<String, String>()
    private val keyToId = ConcurrentHashMap<String, String>()
    private val lastFingerprintById = ConcurrentHashMap<String, String>()
    private val appLabelCache = ConcurrentHashMap<String, String>()

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        serviceScope.launch {
            BleStateBus.state.collectLatest { st ->
                val h = st.macEndpointHost?.trim().orEmpty()
                if (h.isNotEmpty() && h != NotificationSyncStore.loadHost(applicationContext).trim()) {
                    Log.i(TAG, "NOTIF updated Mac IP from BLE")
                    NotificationSyncStore.saveEndpoint(
                        applicationContext,
                        h,
                        NotificationSyncStore.loadPort(applicationContext),
                    )
                }
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        activeInstance = this
        Log.i(TAG, "NOTIF listener connected")
        if (NotificationSyncStore.isEnabled(applicationContext)) {
            txExecutor.execute { ensureConnected() }
        } else {
            NotificationSyncStore.updateStatus("Off", false)
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        Log.i(TAG, "NOTIF listener disconnected")
        clearSessionState()
        closeSocket()
        NotificationSyncStore.updateStatus("Listener disconnected", false)
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        clearSessionState()
        closeSocket()
        serviceScope.cancel()
        txExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val ctx = applicationContext
        if (!NotificationSyncStore.isEnabled(ctx)) return

        val pkg = sbn.packageName ?: return
        if (pkg == ctx.packageName) return

        val allowlist = NotificationSyncStore.loadAllowlist(ctx)
        if (!allowlist.contains(pkg)) return

        val notif = sbn.notification ?: return

        // Hard-drop VISIBILITY_SECRET before reading any content.
        if (notif.visibility == Notification.VISIBILITY_SECRET) {
            Log.i(TAG, "NOTIF dropped reason=secret")
            return
        }

        // Skip persistent/ongoing alerts and group summaries.
        if (sbn.isOngoing ||
            (notif.flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
            (notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0
        ) {
            return
        }

        val hideText = NotificationSyncStore.loadHideTextSet(ctx).contains(pkg)
        val extras = notif.extras
        val rawTitle = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val rawText = if (hideText) {
            ""
        } else {
            extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        }

        if (rawTitle.isEmpty() && rawText.isEmpty() && !hideText) {
            return
        }

        val title = rawTitle.take(MAX_TITLE_CHARS)
        val text = rawText.take(MAX_TEXT_CHARS)
        val id = hashKey(sbn.key)
        val fingerprint = sha256Short("$title\u0000$text\u0000$hideText")
        if (lastFingerprintById[id] == fingerprint) {
            return
        }

        val appLabel = resolveAppLabel(pkg)
        val hasReplyAction = hasRemoteInputAction(notif)
        val payloadObj = JSONObject().apply {
            put("id", id)
            put("pkg", pkg)
            put("app", appLabel)
            put("title", title)
            put("text", text)
            put("ts", sbn.postTime)
            put("flags", 0)
            put("canReply", hasReplyAction) // Reserved for v2 inline quick reply
            put("textHidden", hideText)
        }
        val payloadBytes = payloadObj.toString().toByteArray(Charsets.UTF_8)

        txExecutor.execute {
            if (!NotificationSyncStore.isEnabled(ctx)) return@execute
            if (!ensureConnected()) {
                Log.i(TAG, "NOTIF post dropped reason=disconnected len=${payloadBytes.size}")
                return@execute
            }
            val ok = sendFrame(OP_POST, payloadBytes)
            if (ok) {
                idToKey[id] = sbn.key
                keyToId[sbn.key] = id
                lastFingerprintById[id] = fingerprint
                Log.i(TAG, "NOTIF TX post id=$id textHidden=$hideText titleLen=${title.length} textLen=${text.length}")
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val ctx = applicationContext
        if (!NotificationSyncStore.isEnabled(ctx)) return

        // Only forward dismissals for notifications actually sent while sync was ON.
        val id = keyToId.remove(sbn.key) ?: return
        idToKey.remove(id)
        lastFingerprintById.remove(id)

        val payloadBytes = JSONObject().apply {
            put("id", id)
            put("reason", "phone")
        }.toString().toByteArray(Charsets.UTF_8)

        txExecutor.execute {
            if (!NotificationSyncStore.isEnabled(ctx)) return@execute
            if (!isSocketReady()) {
                Log.i(TAG, "NOTIF dismiss skipped reason=disconnected id=$id")
                return@execute
            }
            val ok = sendFrame(OP_DISMISS, payloadBytes)
            if (ok) {
                Log.i(TAG, "NOTIF TX dismiss id=$id")
            }
        }
    }

    private fun handleMacDismiss(id: String) {
        if (!NotificationSyncStore.isEnabled(applicationContext)) return
        val realKey = idToKey.remove(id) ?: return
        keyToId.remove(realKey)
        lastFingerprintById.remove(id)
        runCatching { cancelNotification(realKey) }
            .onSuccess { Log.i(TAG, "NOTIF RX dismiss applied id=$id") }
            .onFailure { Log.w(TAG, "NOTIF RX dismiss failed: ${it.javaClass.simpleName}") }
    }

    private fun clearSessionState() {
        idToKey.clear()
        keyToId.clear()
        lastFingerprintById.clear()
    }

    private fun isSocketReady(): Boolean = synchronized(connLock) {
        val s = socket
        s != null && !s.isClosed && s.isConnected && dataOut != null && activeKeySpec != null
    }

    private fun ensureConnected(): Boolean {
        if (!NotificationSyncStore.isEnabled(applicationContext)) return false
        if (isSocketReady()) return true
        if (!connectInFlight.compareAndSet(false, true)) return false

        try {
            val bleHost = BleStateBus.state.value.macEndpointHost?.trim().orEmpty()
            val savedHost = NotificationSyncStore.loadHost(applicationContext).trim()
            val host = bleHost.ifEmpty { savedHost }
            val port = NotificationSyncStore.loadPort(applicationContext)
            if (host.isEmpty() || port !in 1..65535) {
                NotificationSyncStore.updateStatus("Enter Mac IP", false)
                return false
            }

            val deviceKey = BlePairingStore(applicationContext).readDeviceKey()
            if (deviceKey == null) {
                NotificationSyncStore.updateStatus("Pair with Mac first", false)
                return false
            }

            val derived = BleCrypto.hkdfSha256(
                ikm = deviceKey,
                salt = "IH-NOTIF-SALT-V1".toByteArray(Charsets.UTF_8),
                info = "IH-NOTIF-KEY-V1".toByteArray(Charsets.UTF_8),
            )
            deviceKey.fill(0)

            closeSocket()
            val sock = Socket()
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress(host, port), 3000)
            sock.soTimeout = 0 // Long-lived bidirectional control channel (dismisses from Mac)
            val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream(), 16384))
            val inp = DataInputStream(BufferedInputStream(sock.getInputStream(), 16384))

            synchronized(connLock) {
                socket = sock
                dataOut = out
                activeKeyBytes = derived
                activeKeySpec = SecretKeySpec(derived, "AES")
                txSeq.set(0L)
            }

            val helloBytes = JSONObject().apply {
                put("name", Build.MODEL ?: "Android")
                put("proto", 1)
            }.toString().toByteArray(Charsets.UTF_8)

            if (!sendFrame(OP_HELLO, helloBytes)) {
                closeSocket()
                return false
            }

            startRxLoop(sock, inp, derived.copyOf())
            NotificationSyncStore.updateStatus("Connected ($host)", true)
            Log.i(TAG, "NOTIF connected to $host:$port")
            return true
        } catch (t: Throwable) {
            Log.w(TAG, "NOTIF connect failed: ${t.javaClass.simpleName}")
            NotificationSyncStore.updateStatus("Disconnected", false)
            closeSocket()
            return false
        } finally {
            connectInFlight.set(false)
        }
    }

    private fun startRxLoop(sock: Socket, inp: DataInputStream, keyBytes: ByteArray) {
        rxRunning.set(true)
        var lastRxSeq = 0L
        val t = Thread({
            try {
                while (rxRunning.get() && !sock.isClosed) {
                    val frameLen = inp.readInt()
                    if (frameLen < 1 + 8 + 12 + 16 + 1 || frameLen > MAX_FRAME_BYTES) {
                        break
                    }
                    val frame = ByteArray(frameLen)
                    inp.readFully(frame)
                    val version = frame[0]
                    if (version != VERSION) break

                    val seqBe = frame.copyOfRange(1, 9)
                    val seq = seqBe.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFFL) }
                    if (seq <= lastRxSeq) break

                    val nonce = frame.copyOfRange(9, 21)
                    val ctAndTag = frame.copyOfRange(21, frame.size)
                    val aad = aadPrefix + byteArrayOf(version) + seqBe
                    val plaintext = BleCrypto.decryptAesGcm(keyBytes, nonce, ctAndTag, aad)
                    lastRxSeq = seq
                    handleIncomingPlaintext(plaintext)
                }
            } catch (_: Throwable) {
                // Socket closed or Mac disconnected.
            } finally {
                keyBytes.fill(0)
                if (rxRunning.get()) {
                    closeSocket()
                    clearSessionState()
                    if (NotificationSyncStore.isEnabled(applicationContext)) {
                        NotificationSyncStore.updateStatus("Waiting for Mac", false)
                    }
                }
            }
        }, "ih-notif-rx").apply {
            isDaemon = true
            start()
        }
        rxThread = t
    }

    private fun handleIncomingPlaintext(pt: ByteArray) {
        if (pt.isEmpty()) return
        val op = pt[0]
        when (op) {
            OP_DISMISS -> {
                val jsonStr = String(pt, 1, pt.size - 1, Charsets.UTF_8)
                runCatching { JSONObject(jsonStr).optString("id") }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { handleMacDismiss(it) }
            }
            OP_PING -> {
                txExecutor.execute { sendFrame(OP_PONG, "{}".toByteArray(Charsets.UTF_8)) }
            }
            OP_REPLY -> {
                // Reserved for v2 quick reply; ignored safely in v1.
                Log.i(TAG, "NOTIF RX reply ignored (v1)")
            }
            else -> Unit
        }
    }

    private fun sendFrame(op: Byte, jsonBytes: ByteArray): Boolean {
        synchronized(connLock) {
            val out = dataOut ?: return false
            val spec = activeKeySpec ?: return false
            return try {
                val plaintext = ByteArray(1 + jsonBytes.size)
                plaintext[0] = op
                System.arraycopy(jsonBytes, 0, plaintext, 1, jsonBytes.size)

                val seqNum = txSeq.incrementAndGet()
                val seqBe = BleCrypto.longToBytesBe(seqNum)
                val aad = aadPrefix + byteArrayOf(VERSION) + seqBe
                val nonce = ByteArray(12)
                secureRandom.nextBytes(nonce)

                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, spec, GCMParameterSpec(128, nonce))
                cipher.updateAAD(aad)
                val ctAndTag = cipher.doFinal(plaintext)
                plaintext.fill(0)

                val frameLen = 1 + 8 + nonce.size + ctAndTag.size
                out.writeInt(frameLen)
                out.writeByte(VERSION.toInt())
                out.write(seqBe)
                out.write(nonce)
                out.write(ctAndTag)
                out.flush()
                true
            } catch (t: Throwable) {
                Log.w(TAG, "NOTIF send failed: ${t.javaClass.simpleName}")
                closeSocketLocked()
                clearSessionState()
                if (NotificationSyncStore.isEnabled(applicationContext)) {
                    NotificationSyncStore.updateStatus("Disconnected", false)
                }
                false
            }
        }
    }

    private fun closeSocket() {
        synchronized(connLock) {
            closeSocketLocked()
        }
    }

    private fun closeSocketLocked() {
        rxRunning.set(false)
        runCatching { dataOut?.close() }
        runCatching { socket?.close() }
        dataOut = null
        socket = null
        activeKeySpec = null
        activeKeyBytes?.fill(0)
        activeKeyBytes = null
        rxThread = null
    }

    private fun resolveAppLabel(pkg: String): String {
        appLabelCache[pkg]?.let { return it }
        val label = runCatching {
            val ai = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(ai).toString()
        }.getOrDefault(pkg)
        appLabelCache[pkg] = label
        return label
    }

    private fun hasRemoteInputAction(notif: Notification): Boolean {
        val actions = notif.actions ?: return false
        return actions.any { action ->
            val inputs = action.remoteInputs
            inputs != null && inputs.isNotEmpty()
        }
    }

    private fun hashKey(key: String): String = sha256Short(key)

    private fun sha256Short(value: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest(value.toByteArray(Charsets.UTF_8))
        return buildString(16) {
            for (i in 0 until 8) {
                append("%02x".format(bytes[i]))
            }
        }
    }

    companion object {
        private const val TAG = "IH_NOTIF"
        private const val VERSION: Byte = 0x01
        private const val MAX_FRAME_BYTES = 64 * 1024
        private const val MAX_TITLE_CHARS = 180
        private const val MAX_TEXT_CHARS = 600

        private const val OP_HELLO: Byte = 0x01
        private const val OP_POST: Byte = 0x02
        private const val OP_DISMISS: Byte = 0x03
        private const val OP_PING: Byte = 0x04
        private const val OP_REPLY: Byte = 0x05 // Reserved for v2 quick reply
        private const val OP_PONG: Byte = 0x06

        @Volatile private var activeInstance: NotificationSyncService? = null

        fun onSettingsChanged(enabled: Boolean) {
            val svc = activeInstance ?: return
            svc.clearSessionState()
            if (!enabled) {
                svc.closeSocket()
                NotificationSyncStore.updateStatus("Off", false)
            } else {
                // Deliberately do NOT backfill existing status-bar notifications.
                svc.txExecutor.execute { svc.ensureConnected() }
            }
        }

        fun onEndpointChanged() {
            val svc = activeInstance ?: return
            svc.closeSocket()
            svc.clearSessionState()
            if (NotificationSyncStore.isEnabled(svc.applicationContext)) {
                svc.txExecutor.execute { svc.ensureConnected() }
            }
        }
    }
}
