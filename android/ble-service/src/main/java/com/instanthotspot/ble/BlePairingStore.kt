package com.instanthotspot.ble

import android.content.Context
import android.util.Base64
import com.instanthotspot.adb.KeystoreSecretBox

/**
 * Persists the paired Mac's 256-bit device key (encrypted via Android Keystore)
 * and the strictly increasing anti-replay counter.
 */
class BlePairingStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(
        "instanthotspot_ble_state",
        Context.MODE_PRIVATE,
    )

    fun isPaired(): Boolean = readDeviceKey() != null

    fun readDeviceKey(): ByteArray? {
        val enc = prefs.getString(KEY_DEVICE_KEY_ENC, null) ?: return null
        return runCatching {
            KeystoreSecretBox.decrypt(Base64.decode(enc, Base64.NO_WRAP))
                .takeIf { it.size == BleConstants.KEY_LEN }
        }.getOrNull()
    }

    fun savePairedDeviceKey(deviceKey: ByteArray) {
        require(deviceKey.size == BleConstants.KEY_LEN)
        val enc = Base64.encodeToString(KeystoreSecretBox.encrypt(deviceKey), Base64.NO_WRAP)
        prefs.edit()
            .putString(KEY_DEVICE_KEY_ENC, enc)
            .putLong(KEY_LAST_COUNTER, 0L)
            .commit()
    }

    fun getLastCounter(): Long = prefs.getLong(KEY_LAST_COUNTER, 0L)

    fun saveLastCounter(counter: Long) {
        prefs.edit().putLong(KEY_LAST_COUNTER, counter).commit()
    }

    fun unpair() {
        prefs.edit()
            .remove(KEY_DEVICE_KEY_ENC)
            .putLong(KEY_LAST_COUNTER, 0L)
            .commit()
    }

    companion object {
        private const val KEY_DEVICE_KEY_ENC = "mac_device_key_enc"
        private const val KEY_LAST_COUNTER = "mac_last_counter"
    }
}
