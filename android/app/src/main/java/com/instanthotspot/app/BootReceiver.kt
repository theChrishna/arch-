package com.instanthotspot.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.instanthotspot.ble.BleHotspotService

/**
 * Restarts the BLE foreground service after boot + first unlock (ACTION_BOOT_COMPLETED)
 * and after an app update (ACTION_MY_PACKAGE_REPLACED). On boot, also triggers
 * RebootRecoveryManager to bring the detached hotspot helper back up.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        val appCtx = context.applicationContext
        runCatching { BleHotspotService.start(appCtx) }
            .onFailure { err ->
                android.util.Log.w("IH_BOOT", "Could not start BleHotspotService on $action: ${err.message}")
            }
        if (action == Intent.ACTION_BOOT_COMPLETED) {
            RebootRecoveryManager.onBootCompleted(appCtx)
        }
    }
}
