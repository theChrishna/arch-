package com.instanthotspot.protocol

/**
 * Shared fixed-command Binder contract between the Android app and the detached
 * shell-level hotspot helper. No arbitrary shell commands are allowed.
 */
object HelperProtocol {
    const val BINDER_DESCRIPTOR = "com.instanthotspot.helper.IHotspotHelper"
    const val LISTENER_DESCRIPTOR = "com.instanthotspot.helper.IHotspotStateListener"
    const val CLIP_LISTENER_DESCRIPTOR = "com.instanthotspot.helper.IClipboardListener"
    const val PROVIDER_AUTHORITY = "com.instanthotspot.app.helperprovider"
    const val PROVIDER_METHOD_SEND_BINDER = "sendBinder"
    const val EXTRA_BINDER = "binder"

    const val REMOTE_HELPER_JAR = "/data/local/tmp/ih_helper.jar"
    const val REMOTE_LOG_FILE = "/data/local/tmp/ih_helper.log"
    const val HELPER_MAIN_CLASS = "com.instanthotspot.helper.HotspotHelperMain"

    const val TX_PING = 1
    const val TX_GET_STATE = 2
    const val TX_START_HOTSPOT = 3
    const val TX_STOP_HOTSPOT = 4
    const val TX_STOP_HELPER = 5
    const val TX_REGISTER_LISTENER = 6
    const val TX_UNREGISTER_LISTENER = 7
    const val TX_GET_AP_CONFIG = 8
    const val TX_GET_CLIP = 9
    const val TX_SET_CLIP = 10
    const val TX_REGISTER_CLIP_LISTENER = 11
    const val TX_UNREGISTER_CLIP_LISTENER = 12
    const val TX_GET_CLIP_IMAGE = 13
    const val TX_SET_CLIP_IMAGE = 14
    const val TX_START_MIRROR = 15
    const val TX_STOP_MIRROR = 16
    const val TX_MIRROR_STATUS = 17
    const val MAX_CLIP_IMAGE_BYTES = 8 * 1024 * 1024
    const val MAX_CLIP_TEXT_BYTES_LAN = 64 * 1024

    const val TX_ON_STATE_CHANGED = 1
    const val TX_ON_CLIP_CHANGED = 1

    const val SHELL_UID = 2000
}

enum class HotspotState {
    ON,
    OFF,
    UNKNOWN,
}

enum class HotspotTransition {
    NONE,
    TURNING_ON,
    TURNING_OFF,
}

data class HelperPing(
    val pid: Int,
    val uid: Int,
    val startedAtMs: Long,
)

data class HelperStatusSnapshot(
    val hotspotState: HotspotState,
    val interfaces: List<String>,
    val lastError: Int,
    val pid: Int,
    val startedAtMs: Long,
    val raw: String,
)
