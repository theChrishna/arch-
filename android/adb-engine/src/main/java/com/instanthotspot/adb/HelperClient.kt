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

/**
 * Sends fixed commands directly over Binder to the detached shell-level helper
 * and receives live tethering state updates over a Binder listener.
 * Completely independent of ADB once the helper has delivered its Binder.
 */
class HelperClient {
    val binderFlow: StateFlow<IBinder?> = HelperBinderHolder.binder

    private var activeListener: Binder? = null
    private var activeBinder: IBinder? = null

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
