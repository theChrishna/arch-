package com.instanthotspot.ble

import java.util.UUID

/**
 * Shared BLE UUIDs and message types matching the Mac SwiftUI app verbatim.
 */
object BleConstants {
    val SERVICE_UUID: UUID = UUID.fromString("8E5A0001-4C2B-4D7E-9A11-6F3B2C1D0000")
    val CHAR_PAIR_UUID: UUID = UUID.fromString("8E5A0002-4C2B-4D7E-9A11-6F3B2C1D0000")
    val CHAR_COMMAND_UUID: UUID = UUID.fromString("8E5A0003-4C2B-4D7E-9A11-6F3B2C1D0000")
    val CHAR_RESPONSE_UUID: UUID = UUID.fromString("8E5A0004-4C2B-4D7E-9A11-6F3B2C1D0000")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

    // Pairing messages
    const val MSG_PAIR_START: Byte = 0x10
    const val MSG_PAIR_COMMIT: Byte = 0x11
    const val MSG_PAIR_MAC_HELLO: Byte = 0x12
    const val MSG_PAIR_REVEAL: Byte = 0x13
    const val MSG_PAIR_OK: Byte = 0x14
    const val MSG_PAIR_FAIL: Byte = 0x15

    // Authenticated command messages
    const val MSG_GET_CHALLENGE: Byte = 0x20
    const val MSG_CMD_STATUS: Byte = 0x21
    const val MSG_CMD_ON: Byte = 0x22
    const val MSG_CMD_OFF: Byte = 0x23
    const val MSG_CMD_GET_AP_CREDS: Byte = 0x24
    const val MSG_CMD_SET_CLIP: Byte = 0x25
    const val MSG_CMD_SET_MAC_ENDPOINT: Byte = 0x26
    const val MSG_CMD_START_MIRROR: Byte = 0x27
    const val MSG_CMD_STOP_MIRROR: Byte = 0x28
    const val MSG_CMD_START_WEBCAM: Byte = 0x29
    const val MSG_CMD_STOP_WEBCAM: Byte = 0x2A

    // Response messages
    const val MSG_RSP_CHALLENGE: Byte = 0x30
    const val MSG_RSP_RESULT: Byte = 0x31
    const val MSG_RSP_ERROR: Byte = 0x32
    const val MSG_RSP_EVENT: Byte = 0x33
    const val MSG_RSP_AP_CREDS: Byte = 0x34
    const val MSG_EVT_CLIP: Byte = 0x35
    const val MSG_RSP_CLIP_ACK: Byte = 0x36

    // Clipboard sync constants
    const val CLIP_DIR_PHONE_TO_MAC: Byte = 0x01
    const val CLIP_DIR_MAC_TO_PHONE: Byte = 0x02
    const val CLIP_TTL_MS = 120_000L
    const val MAX_CLIP_BYTES_BLE = 4096
    const val MAX_FUTURE_SKEW_MS = 30_000L
    const val GCM_NONCE_LEN = 12
    const val GCM_TAG_LEN = 16

    // Wire hotspot states
    const val STATE_UNKNOWN: Byte = 0
    const val STATE_OFF: Byte = 1
    const val STATE_ON: Byte = 2
    const val STATE_TURNING_ON: Byte = 3
    const val STATE_TURNING_OFF: Byte = 4
    const val STATE_HELPER_STOPPED: Byte = 5
    const val STATE_JOIN_MAC: Byte = 6

    // Limits
    const val PAIRING_TIMEOUT_MS = 120_000L
    const val MAX_PAIR_ATTEMPTS = 3
    const val CHALLENGE_TIMEOUT_MS = 30_000L
    const val NONCE_LEN = 16
    const val PUBKEY_X963_LEN = 65
    const val HASH_LEN = 32
    const val KEY_LEN = 32
}
