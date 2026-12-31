package com.instanthotspot.adb

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import com.instanthotspot.protocol.HelperPing
import com.instanthotspot.protocol.HelperProtocol
import com.instanthotspot.protocol.HelperStatusSnapshot
import com.instanthotspot.protocol.HotspotState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

data class ApConfig(
    val ssid: String,
    val passphrase: String,
    val securityType: Int,
)

data class ClipSnapshot(
    val hasClip: Boolean,
    val isText: Boolean,
    val isImage: Boolean = false,
    val mime: String? = null,
    val sensitive: Boolean,
    val lockedOrEmpty: Boolean,
    val timestampMs: Long,
    val text: String,
)

data class ClipImageData(
    val mime: String,
    val timestampMs: Long,
    val bytes: ByteArray,
)

/**
 * Sends fixed commands directly over Binder to the detached shell-level helper
 * and receives live tethering state updates over a Binder listener.
 * Completely independent of ADB once the helper has delivered its Binder.
 */
class HelperClient {
    val binderFlow: StateFlow<IBinder?> = HelperBinderHolder.binder

    private var activeListener: Binder? = null
    private var activeBinder: IBinder? = null
    private var activeClipListener: Binder? = null
    private var activeClipBinder: IBinder? = null

    private suspend fun transact(txCode: Int): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val binder = HelperBinderHolder.getAliveBinder()
                ?: error("Helper Binder not connected")
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(HelperProtocol.BINDER_DESCRIPTOR)
                val ok = binder.transact(txCode, data, reply, 0)
                if (!ok) error("Binder transact returned false for code=$txCode")
                reply.readException()
                reply.readString() ?: error("Empty reply from helper")
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    fun registerStateListener(
        binder: IBinder,
        onState: (HelperStatusSnapshot) -> Unit,
    ): Result<Unit> = runCatching {
        unregisterStateListener()
        val listener = object : Binder() {
            init {
                attachInterface(null, HelperProtocol.LISTENER_DESCRIPTOR)
            }

            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == INTERFACE_TRANSACTION) {
                    reply?.writeString(HelperProtocol.LISTENER_DESCRIPTOR)
                    return true
                }
                if (code == HelperProtocol.TX_ON_STATE_CHANGED) {
                    data.enforceInterface(HelperProtocol.LISTENER_DESCRIPTOR)
                    val callerUid = getCallingUid()
                    if (callerUid != HelperProtocol.SHELL_UID) {
                        throw SecurityException("Rejected non-shell state listener caller: $callerUid")
                    }
                    val line = data.readString() ?: return true
                    runCatching { parseStateLine(line) }.getOrNull()?.let(onState)
                    return true
                }
                return super.onTransact(code, data, reply, flags)
            }
        }
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(HelperProtocol.BINDER_DESCRIPTOR)
            data.writeStrongBinder(listener)
            val ok = binder.transact(HelperProtocol.TX_REGISTER_LISTENER, data, reply, 0)
            if (!ok) error("Failed to register state listener")
            reply.readException()
            activeListener = listener
            activeBinder = binder
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun unregisterStateListener() {
        val listener = activeListener ?: return
        val binder = activeBinder
        activeListener = null
        activeBinder = null
        if (binder == null || !binder.isBinderAlive) return
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(HelperProtocol.BINDER_DESCRIPTOR)
            data.writeStrongBinder(listener)
            binder.transact(HelperProtocol.TX_UNREGISTER_LISTENER, data, reply, 0)
            reply.readException()
        } catch (_: Throwable) {
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    suspend fun ping(): Result<HelperPing> = transact(HelperProtocol.TX_PING).mapCatching { line ->
        if (!line.startsWith("OK PONG ")) error(line)
        val kv = parseKv(line.removePrefix("OK PONG "))
        HelperPing(
            pid = kv["pid"]?.toIntOrNull() ?: -1,
            uid = kv["uid"]?.toIntOrNull() ?: -1,
            startedAtMs = kv["startedAt"]?.toLongOrNull() ?: 0L,
        )
    }

    suspend fun getState(): Result<HelperStatusSnapshot> =
        transact(HelperProtocol.TX_GET_STATE).mapCatching { line -> parseStateLine(line) }

    suspend fun startHotspot(): Result<String> =
        transact(HelperProtocol.TX_START_HOTSPOT).mapCatching { line ->
            if (line.startsWith("OK ")) line else error(line)
        }

    suspend fun stopHotspot(): Result<String> =
        transact(HelperProtocol.TX_STOP_HOTSPOT).mapCatching { line ->
            if (line.startsWith("OK ")) line else error(line)
        }

    suspend fun stopHelper(): Result<String> =
        transact(HelperProtocol.TX_STOP_HELPER)

    /** Reads current hotspot SSID/passphrase from the helper. Never log the returned values. */
    suspend fun getApConfig(): Result<ApConfig> = withContext(Dispatchers.IO) {
        runCatching {
            val binder = HelperBinderHolder.getAliveBinder()
                ?: error("Helper Binder not connected")
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(HelperProtocol.BINDER_DESCRIPTOR)
                val ok = binder.transact(HelperProtocol.TX_GET_AP_CONFIG, data, reply, 0)
                if (!ok) error("Helper does not support AP config read (restart helper)")
                reply.readException()
                val bundle = reply.readBundle(javaClass.classLoader)
                    ?: error("Empty AP config bundle")
                if (!bundle.getBoolean("ok", false)) {
                    error(bundle.getString("error") ?: "Failed to read AP config")
                }
                val ssid = bundle.getString("ssid").orEmpty()
                if (ssid.isEmpty()) error("Empty hotspot SSID")
                ApConfig(
                    ssid = ssid,
                    passphrase = bundle.getString("passphrase").orEmpty(),
                    securityType = bundle.getInt("securityType", 0),
                )
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    /** Registers for clipboard change notifications (passes only observedAtMs, never text). */
    fun registerClipListener(
        binder: IBinder,
        onChanged: (observedAtMs: Long) -> Unit,
    ): Result<Unit> = runCatching {
        unregisterClipListener()
        val listener = object : Binder() {
            init {
                attachInterface(null, HelperProtocol.CLIP_LISTENER_DESCRIPTOR)
            }

            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == INTERFACE_TRANSACTION) {
                    reply?.writeString(HelperProtocol.CLIP_LISTENER_DESCRIPTOR)
                    return true
                }
                if (code == HelperProtocol.TX_ON_CLIP_CHANGED) {
                    data.enforceInterface(HelperProtocol.CLIP_LISTENER_DESCRIPTOR)
                    val callerUid = getCallingUid()
                    if (callerUid != HelperProtocol.SHELL_UID) {
                        throw SecurityException("Rejected non-shell clip listener caller: $callerUid")
                    }
                    val observedAtMs = data.readLong()
                    onChanged(observedAtMs)
                    return true
                }
                return super.onTransact(code, data, reply, flags)
            }
        }
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(HelperProtocol.BINDER_DESCRIPTOR)
            data.writeStrongBinder(listener)
            val ok = binder.transact(HelperProtocol.TX_REGISTER_CLIP_LISTENER, data, reply, 0)
            if (!ok) error("Failed to register clipboard listener (restart helper)")
            reply.readException()
            activeClipListener = listener
            activeClipBinder = binder
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun unregisterClipListener() {
        val listener = activeClipListener ?: return
        val binder = activeClipBinder
        activeClipListener = null
        activeClipBinder = null
        if (binder == null || !binder.isBinderAlive) return
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(HelperProtocol.BINDER_DESCRIPTOR)
            data.writeStrongBinder(listener)
            binder.transact(HelperProtocol.TX_UNREGISTER_CLIP_LISTENER, data, reply, 0)
            reply.readException()
        } catch (_: Throwable) {
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    /** Reads clipboard metadata and text via the helper. Never log the returned text. */
    suspend fun getClip(): Result<ClipSnapshot> = withContext(Dispatchers.IO) {
        runCatching {
            val binder = HelperBinderHolder.getAliveBinder()
                ?: error("Helper Binder not connected")
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(HelperProtocol.BINDER_DESCRIPTOR)
                val ok = binder.transact(HelperProtocol.TX_GET_CLIP, data, reply, 0)
                if (!ok) error("Helper does not support clipboard read (restart helper)")
                reply.readException()
                val bundle = reply.readBundle(javaClass.classLoader)
                    ?: error("Empty clipboard bundle")
                if (!bundle.getBoolean("ok", false)) {
                    error(bundle.getString("error") ?: "Failed to read clipboard")
                }
                ClipSnapshot(
                    hasClip = bundle.getBoolean("hasClip", false),
                    isText = bundle.getBoolean("isText", false),
                    isImage = bundle.getBoolean("isImage", false),
                    mime = bundle.getString("mime"),
                    sensitive = bundle.getBoolean("sensitive", false),
                    lockedOrEmpty = bundle.getBoolean("lockedOrEmpty", false),
                    timestampMs = bundle.getLong("timestampMs", 0L),
                    text = bundle.getString("text").orEmpty(),
                )
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    /** Writes plain text to the clipboard via the helper. Never log the text. */
    suspend fun setClip(text: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val binder = HelperBinderHolder.getAliveBinder()
                ?: error("Helper Binder not connected")
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(HelperProtocol.BINDER_DESCRIPTOR)
                data.writeString(text)
                val ok = binder.transact(HelperProtocol.TX_SET_CLIP, data, reply, 0)
                if (!ok) error("Helper does not support clipboard write (restart helper)")
                reply.readException()
                val bundle = reply.readBundle(javaClass.classLoader)
                    ?: error("Empty clipboard write bundle")
                if (!bundle.getBoolean("ok", false)) {
                    error(bundle.getString("error") ?: "Failed to write clipboard")
                }
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    /** Reads current clipboard image via helper pipe FD (no 1 MB Binder cap). Never logs contents. */
    suspend fun getClipImage(): Result<ClipImageData?> = withContext(Dispatchers.IO) {
        runCatching {
            val binder = HelperBinderHolder.getAliveBinder()
                ?: error("Helper Binder not connected")
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(HelperProtocol.BINDER_DESCRIPTOR)
                val ok = binder.transact(HelperProtocol.TX_GET_CLIP_IMAGE, data, reply, 0)
                if (!ok) error("Helper does not support image clipboard read (restart helper)")
                reply.readException()
                val bundle = reply.readBundle(javaClass.classLoader)
                    ?: error("Empty image clipboard bundle")
                if (!bundle.getBoolean("ok", false)) {
                    error(bundle.getString("error") ?: "Failed to read clipboard image")
                }
                if (!bundle.getBoolean("hasImage", false)) return@runCatching null
                val mime = bundle.getString("mime") ?: "image/png"
                val ts = bundle.getLong("timestampMs", 0L)
                @Suppress("DEPRECATION")
                val pfd = bundle.getParcelable<android.os.ParcelFileDescriptor>("fd")
                    ?: error("Missing image pipe fd")
                val out = java.io.ByteArrayOutputStream()
                android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                    val buf = ByteArray(32768)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (out.size() + n > HelperProtocol.MAX_CLIP_IMAGE_BYTES) {
                            error("Clipboard image exceeds 8 MB limit")
                        }
                        out.write(buf, 0, n)
                    }
                }
                val bytes = out.toByteArray()
                if (bytes.isEmpty()) null else ClipImageData(mime, ts, bytes)
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    /** Writes an image to MediaStore and sets it on the clipboard via helper pipe FD. */
    suspend fun setClipImage(bytes: ByteArray, mime: String, label: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            require(bytes.isNotEmpty() && bytes.size <= HelperProtocol.MAX_CLIP_IMAGE_BYTES) {
                "Invalid image size"
            }
            val binder = HelperBinderHolder.getAliveBinder()
                ?: error("Helper Binder not connected")
            val pipe = android.os.ParcelFileDescriptor.createPipe()
            val readEnd = pipe[0]
            val writeEnd = pipe[1]
            val writer = Thread {
                try {
                    android.os.ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { out ->
                        out.write(bytes)
                        out.flush()
                    }
                } catch (_: Throwable) {}
            }.apply {
                isDaemon = true
                name = "ih-clip-img-in"
                start()
            }
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(HelperProtocol.BINDER_DESCRIPTOR)
                data.writeString(mime)
                data.writeString(label)
                data.writeFileDescriptor(readEnd.fileDescriptor)
                val ok = binder.transact(HelperProtocol.TX_SET_CLIP_IMAGE, data, reply, 0)
                if (!ok) error("Helper does not support image clipboard write (restart helper)")
                reply.readException()
                val bundle = reply.readBundle(javaClass.classLoader)
                    ?: error("Empty image write bundle")
                if (!bundle.getBoolean("ok", false)) {
                    error(bundle.getString("error") ?: "Failed to write clipboard image")
                }
            } finally {
                runCatching { readEnd.close() }
                runCatching { writer.join(2_000L) }
                data.recycle()
                reply.recycle()
            }
        }
    }

    data class MirrorStatusSnapshot(
        val running: Boolean,
        val status: String,
        val error: String,
        val width: Int,
        val height: Int,
    )

    suspend fun startMirror(
        host: String,
        port: Int,
        deviceName: String,
        maxDim: Int,
        bitrate: Int,
        derivedKey: ByteArray,
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        runCatching {
            val binder = HelperBinderHolder.getAliveBinder()
                ?: error("Helper Binder not connected")
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(HelperProtocol.BINDER_DESCRIPTOR)
                data.writeString(host)
                data.writeInt(port)
                data.writeString(deviceName)
                data.writeInt(maxDim)
                data.writeInt(bitrate)
                data.writeByteArray(derivedKey)
                val ok = binder.transact(HelperProtocol.TX_START_MIRROR, data, reply, 0)
                if (!ok) error("Helper does not support screen mirroring (restart helper)")
                reply.readException()
                reply.readInt() == 1
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    suspend fun stopMirror(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val binder = HelperBinderHolder.getAliveBinder() ?: return@runCatching
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(HelperProtocol.BINDER_DESCRIPTOR)
                binder.transact(HelperProtocol.TX_STOP_MIRROR, data, reply, 0)
                reply.readException()
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    suspend fun getMirrorStatus(): Result<MirrorStatusSnapshot> = withContext(Dispatchers.IO) {
        runCatching {
            val binder = HelperBinderHolder.getAliveBinder()
                ?: error("Helper Binder not connected")
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(HelperProtocol.BINDER_DESCRIPTOR)
                val ok = binder.transact(HelperProtocol.TX_MIRROR_STATUS, data, reply, 0)
                if (!ok) error("Helper does not support mirror status (restart helper)")
                reply.readException()
                val bundle = reply.readBundle(javaClass.classLoader)
                    ?: error("Empty mirror status bundle")
                MirrorStatusSnapshot(
                    running = bundle.getBoolean("running", false),
                    status = bundle.getString("status").orEmpty(),
                    error = bundle.getString("error").orEmpty(),
                    width = bundle.getInt("width", 0),
                    height = bundle.getInt("height", 0),
                )
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    private fun parseStateLine(line: String): HelperStatusSnapshot {
        if (!line.startsWith("OK ")) error(line)
        val kv = parseKv(line.removePrefix("OK "))
        val state = when (kv["HOTSPOT"]) {
            "ON" -> HotspotState.ON
            "OFF" -> HotspotState.OFF
            else -> HotspotState.UNKNOWN
        }
        val ifaces = kv["IFACES"]
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()
        return HelperStatusSnapshot(
            hotspotState = state,
            interfaces = ifaces,
            lastError = kv["LAST_ERR"]?.toIntOrNull() ?: 0,
            pid = kv["PID"]?.toIntOrNull() ?: -1,
            startedAtMs = kv["STARTED_AT"]?.toLongOrNull() ?: 0L,
            raw = line,
        )
    }

    private fun parseKv(text: String): Map<String, String> =
        text.trim()
            .split(' ')
            .mapNotNull { part ->
                val idx = part.indexOf('=')
                if (idx <= 0) null else part.substring(0, idx) to part.substring(idx + 1)
            }
            .toMap()
}
