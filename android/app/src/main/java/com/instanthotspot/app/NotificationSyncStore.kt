package com.instanthotspot.app

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Preferences and live status bus for Notification Sync (v1: mirror + two-way dismiss).
 *
 * Security & privacy defaults:
 * - Disabled by default.
 * - Allowlist-only: empty until the user explicitly enables specific apps.
 * - Per-app "Hide message text" toggle (applied on-device before encryption/send).
 * - Never stores notification contents on disk.
 */
object NotificationSyncStore {
    private const val PREFS_NAME = "ih_notif_sync"
    private const val KEY_ENABLED = "enabled_v1"
    private const val KEY_HOST = "mac_host"
    private const val KEY_PORT = "mac_port"
    private const val KEY_ALLOWLIST = "allowlist_pkgs_v1"
    private const val KEY_HIDE_TEXT = "hide_text_pkgs_v1"
    const val DEFAULT_PORT = 49559

    private val _status = MutableStateFlow("Off")
    val status: StateFlow<String> = _status.asStateFlow()

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    internal fun updateStatus(text: String, isConnected: Boolean) {
        _status.value = text
        _connected.value = isConnected
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (!enabled) {
            updateStatus("Off", false)
        }
        NotificationSyncService.onSettingsChanged(enabled)
    }

    fun loadHost(context: Context): String {
        val saved = prefs(context).getString(KEY_HOST, "").orEmpty()
        if (saved.isNotBlank()) return saved
        return context.applicationContext
            .getSharedPreferences("ih_remote_input", Context.MODE_PRIVATE)
            .getString("mac_host", "").orEmpty()
    }

    fun loadPort(context: Context): Int =
        prefs(context).getInt(KEY_PORT, DEFAULT_PORT)

    fun saveEndpoint(context: Context, host: String, port: Int) {
        prefs(context).edit()
            .putString(KEY_HOST, host.trim())
            .putInt(KEY_PORT, port)
            .apply()
        NotificationSyncService.onEndpointChanged()
    }

    fun loadAllowlist(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_ALLOWLIST, emptySet())?.toSet() ?: emptySet()

    fun setAppAllowed(context: Context, pkg: String, allowed: Boolean) {
        val current = loadAllowlist(context).toMutableSet()
        if (allowed) current.add(pkg) else current.remove(pkg)
        prefs(context).edit().putStringSet(KEY_ALLOWLIST, current).apply()
    }

    fun loadHideTextSet(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_HIDE_TEXT, emptySet())?.toSet() ?: emptySet()

    fun setHideTextForApp(context: Context, pkg: String, hideText: Boolean) {
        val current = loadHideTextSet(context).toMutableSet()
        if (hideText) current.add(pkg) else current.remove(pkg)
        prefs(context).edit().putStringSet(KEY_HIDE_TEXT, current).apply()
    }

    fun isNotificationAccessGranted(context: Context): Boolean {
        val flat = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners",
        ) ?: return false
        val target = ComponentName(context.applicationContext, NotificationSyncService::class.java)
            .flattenToString()
        return flat.split(':').any { entry ->
            entry.equals(target, ignoreCase = true) ||
                ComponentName.unflattenFromString(entry) == ComponentName(
                    context.applicationContext,
                    NotificationSyncService::class.java,
                )
        }
    }
}
