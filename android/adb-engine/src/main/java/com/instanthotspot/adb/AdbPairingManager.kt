package com.instanthotspot.adb

import android.content.Context
import android.util.Log
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.cert.KadbCert
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Manages the app's persistent ADB identity (encrypted via Android Keystore)
 * and one-time Wireless Debugging pairing.
 */
class AdbPairingManager(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("instanthotspot_state", Context.MODE_PRIVATE)
    private val keyStore = KeystorePrivateKeyStore(appContext)

    init {
        KadbCert.configure(keyStore)
    }

    /** Returns (paired, errorReasonIfAny) without crashing if Keystore decryption fails after reboot. */
    fun checkPairingState(): Pair<Boolean, String?> {
        val flag = prefs.getBoolean(KEY_PAIRED, false)
        if (!flag) return false to null
        return runCatching {
            val bytes = keyStore.readPrivateKeyPem()
            if (bytes != null && bytes.isNotEmpty()) {
                true to null
            } else {
                false to "Pairing flag was set, but saved ADB key file is missing"
            }
        }.getOrElse { err ->
            val msg = "Saved ADB key could not be read: ${err.javaClass.simpleName}: ${err.message}"
            Log.w(TAG, msg, err)
            false to msg
        }
    }

    fun isPaired(): Boolean = checkPairingState().first

    suspend fun pair(host: String, port: Int, pairingCode: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val cleanHost = host.trim().ifEmpty { "127.0.0.1" }
                val cleanCode = pairingCode.trim()
                require(cleanCode.length == 6 && cleanCode.all { it.isDigit() }) {
                    "Pairing code must be 6 digits"
                }
                require(port in 1..65535) { "Invalid pairing port: $port" }
                Kadb.pair(cleanHost, port, cleanCode, "InstantHotspot")
                prefs.edit().putBoolean(KEY_PAIRED, true).commit()
                Unit
            }
        }

    fun clearPairing() {
        keyStore.clear()
        KadbCert.clear()
        prefs.edit().putBoolean(KEY_PAIRED, false).commit()
    }

    companion object {
        private const val TAG = "IH_PAIR"
        private const val KEY_PAIRED = "adb_paired"
    }
}
