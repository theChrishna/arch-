package com.instanthotspot.app

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

data class BackgroundHealth(
    val ignoringBatteryOptimizations: Boolean,
    val backgroundRestricted: Boolean,
    val isSamsung: Boolean,
    val samsungNeverSleepingConfirmed: Boolean,
) {
    val allGood: Boolean
        get() = ignoringBatteryOptimizations &&
            !backgroundRestricted &&
            (!isSamsung || samsungNeverSleepingConfirmed)
}

/**
 * Checks battery optimisation & Samsung background-sleep guidance.
 * Android does not expose a public API to read Samsung's "Never sleeping apps" list,
 * so that item uses an explicit user confirmation stored locally.
 */
object BackgroundReliability {
    private const val PREFS_NAME = "ih_background_reliability"
    private const val KEY_NEVER_SLEEPING_CONFIRMED = "samsung_never_sleeping_confirmed"

    fun isSamsungDevice(): Boolean =
        Build.MANUFACTURER.equals("samsung", ignoreCase = true) ||
            Build.BRAND.equals("samsung", ignoreCase = true)

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun isBackgroundRestricted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return am.isBackgroundRestricted
    }

    fun isNeverSleepingConfirmed(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_NEVER_SLEEPING_CONFIRMED, false)

    fun setNeverSleepingConfirmed(context: Context, confirmed: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_NEVER_SLEEPING_CONFIRMED, confirmed)
            .apply()
    }

    fun readHealth(context: Context): BackgroundHealth = BackgroundHealth(
        ignoringBatteryOptimizations = isIgnoringBatteryOptimizations(context),
        backgroundRestricted = isBackgroundRestricted(context),
        isSamsung = isSamsungDevice(),
        samsungNeverSleepingConfirmed = isNeverSleepingConfirmed(context),
    )

    @SuppressLint("BatteryLife")
    fun requestIgnoreBatteryOptimizations(context: Context) {
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        val chosen = if (direct.resolveActivity(context.packageManager) != null) direct else fallback
        runCatching { context.startActivity(chosen) }
    }

    fun openAppBatterySettings(context: Context) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        runCatching { context.startActivity(intent) }
    }

    fun openSamsungDeviceCare(context: Context) {
        val pm = context.packageManager
        val launch = pm.getLaunchIntentForPackage("com.samsung.android.lool")
            ?: pm.getLaunchIntentForPackage("com.samsung.android.sm")
            ?: Intent(Settings.ACTION_SETTINGS)
        runCatching { context.startActivity(launch) }
    }
}
