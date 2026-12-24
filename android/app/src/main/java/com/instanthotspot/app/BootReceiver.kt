package com.instanthotspot.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.instanthotspot.ble.BleHotspotService

/**
 * Runs after boot AND first unlock (ACTION_BOOT_COMPLETED).
 * Starts the BLE foreground service (so the process stays alive while waiting for Wi-Fi)
 * and kicks off RebootRecoveryManager.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val appCtx = context.applicationContext
        runCatching { BleHotspotService.start(appCtx) }
            .onFailure { err ->
                android.util.Log.w("IH_BOOT", "Could not start BleHotspotService on boot: ${err.message}")
            }
        RebootRecoveryManager.onBootCompleted(appCtx)
    }
}
