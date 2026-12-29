package com.instanthotspot.ble

import android.content.Context
import android.util.Log
import com.instanthotspot.adb.HelperClient
import java.util.concurrent.atomic.AtomicLong

/**
 * Modular, transport-agnostic clipboard sync state machine (AES-256-GCM encrypted,
 * in-memory TTL = 2 min, last-write-wins using copy timestamp, loop suppression,
 * sensitive-clip skipping).
 *
 * Security rule: NEVER log clipboard contents anywhere. Log only metadata (length, age, status).
 */
class ClipboardSyncEngine(
    context: Context,
    private val helperClient: HelperClient,
    private val onSendEncryptedClip: (payload: ByteArray) -> Boolean,
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()
    private val clipEventSeq = AtomicLong(1)

    @Volatile private var enabled: Boolean = prefs.getBoolean(KEY_ENABLED, true)
    @Volatile private var helperAlive: Boolean = false

    /** Optional high-bandwidth LAN/Wi-Fi TCP hub sender for all-device text + image sync. */
    var onSendOverLan: ((kind: Byte, mime: String, createdAtMs: Long, bytes: ByteArray) -> Boolean)? = null

    // Pending outbound clip (RAM only — NEVER written to disk).
    private var pendingBytes: ByteArray? = null
    private var pendingCreatedAtMs: Long = 0L
    private var pendingDigest: ByteArray? = null

    // If a change callback arrived while locked, remember when it was copied
    // so reading after unlock preserves the copy time instead of the unlock time.
    private var pendingLockedObservedAtMs: Long = 0L

    // Latest clip timestamp seen locally or applied from Mac (for last-write-wins).
    private var lastKnownCreatedAtMs: Long = 0L
    private var lastKnownOrigin: Int = 0 // 1 = phone, 2 = mac

    // In-memory SHA-256 digest of the last clip written by sync (echo suppression).
    private var lastWrittenDigest: ByteArray? = null

    init {
        publishStatus("Idle")
    }

    fun isEnabled(): Boolean = enabled

    fun setEnabled(newEnabled: Boolean) {
        enabled = newEnabled
        prefs.edit().putBoolean(KEY_ENABLED, newEnabled).apply()
        if (!newEnabled) {
            clearPendingLocked()
            pendingLockedObservedAtMs = 0L
            publishStatus("Off")
        } else if (!helperAlive) {
            publishStatus("Paused (helper stopped)")
        } else {
            publishStatus("Ready")
        }
        Log.i(TAG, "Clipboard sync enabled=$newEnabled")
    }

    fun onHelperAvailabilityChanged(alive: Boolean) {
        helperAlive = alive
        if (!alive) {
            clearPendingLocked()
            pendingLockedObservedAtMs = 0L
            publishStatus("Paused (helper stopped)")
        } else if (!enabled) {
            publishStatus("Off")
        } else {
            publishStatus("Ready")
        }
    }

    /** Called when the helper's IOnPrimaryClipChangedListener fires (never passes text). */
    suspend fun onLocalClipChanged(observedAtMs: Long, deviceKeyProvider: () -> ByteArray?, isConnected: () -> Boolean) {
        if (!enabled) return
        if (!helperAlive) {
            publishStatus("Paused (helper stopped)")
            return
        }
        readAndMaybeQueueOrSend(fallbackCopyTimeMs = observedAtMs, deviceKeyProvider = deviceKeyProvider, isConnected = isConnected)
    }

    /** Called on ACTION_USER_PRESENT (unlock) to read a clip copied while the screen was locked. */
    suspend fun onDeviceUnlocked(deviceKeyProvider: () -> ByteArray?, isConnected: () -> Boolean) {
        if (!enabled || !helperAlive) return
        val lockedAt = synchronized(lock) { pendingLockedObservedAtMs }
        if (lockedAt <= 0L) return
        readAndMaybeQueueOrSend(fallbackCopyTimeMs = lockedAt, deviceKeyProvider = deviceKeyProvider, isConnected = isConnected)
    }

    /** Called when the Mac connects over BLE — sends pending clip only if still within 2-min TTL. */
    fun flushPendingIfConnected(deviceKey: ByteArray?) {
        if (!enabled || !helperAlive || deviceKey == null) return
        val snapshot = synchronized(lock) {
            val bytes = pendingBytes ?: return
            val createdAt = pendingCreatedAtMs
            val now = System.currentTimeMillis()
            if (now - createdAt > BleConstants.CLIP_TTL_MS) {
                Log.i(TAG, "Pending phone clip expired (ageMs=${now - createdAt}) -> dropped")
                clearPendingLocked()
                return
            }
            Pair(bytes.copyOf(), createdAt)
        }
        try {
            val seq = clipEventSeq.getAndIncrement()
            val payload = encryptPhoneToMac(deviceKey, seq, snapshot.second, snapshot.first)
            val sent = onSendEncryptedClip(payload)
            if (sent) {
                synchronized(lock) { clearPendingLocked() }
                publishStatus("Sent ${snapshot.first.size} B to Mac")
                Log.i(TAG, "TX CLIP seq=$seq len=${snapshot.first.size} ageMs=${System.currentTimeMillis() - snapshot.second}")
            }
        } finally {
            snapshot.first.fill(0)
        }
    }

    /**
     * Handles an authenticated MSG_CMD_SET_CLIP (0x25) packet from Mac.
     * Caller already validated challenge, HMAC/AES-GCM context, and replay counter.
     */
    suspend fun handleIncomingFromMac(
        deviceKey: ByteArray,
        counterBe: ByteArray,
        challenge: ByteArray,
        createdAtMs: Long,
        gcmNonce: ByteArray,
        ctAndTag: ByteArray,
    ): Result<String> {
        if (!enabled) {
            return Result.failure(IllegalStateException("CLIP_DISABLED"))
        }
        if (!helperAlive) {
            publishStatus("Paused (helper stopped)")
            return Result.failure(IllegalStateException("HELPER_STOPPED"))
        }
        val now = System.currentTimeMillis()
        if (createdAtMs <= 0L) {
            return Result.failure(IllegalArgumentException("BAD_CLIP_TIME"))
        }
        if (createdAtMs - now > BleConstants.MAX_FUTURE_SKEW_MS) {
            Log.w(TAG, "RX CLIP rejected: future clock skew (${createdAtMs - now} ms)")
            return Result.failure(IllegalArgumentException("CLIP_CLOCK_SKEW"))
        }
        if (now - createdAtMs > BleConstants.CLIP_TTL_MS) {
            Log.i(TAG, "RX CLIP dropped: expired (ageMs=${now - createdAtMs})")
            return Result.failure(IllegalArgumentException("CLIP_EXPIRED"))
        }

        val aad = buildMacToPhoneAad(createdAtMs, counterBe, challenge)
        val credsKey = BleCrypto.deriveClipKey(deviceKey)
        val plain = try {
            BleCrypto.decryptAesGcm(credsKey, gcmNonce, ctAndTag, aad)
        } catch (t: Throwable) {
            Log.w(TAG, "RX CLIP decrypt failed")
            return Result.failure(SecurityException("CLIP_BAD_AUTH"))
        } finally {
            credsKey.fill(0)
        }

        try {
            if (plain.size > BleConstants.MAX_CLIP_BYTES_BLE) {
                return Result.failure(IllegalArgumentException("CLIP_TOO_LARGE"))
            }
            // Last-write-wins check (deterministic tie-break: mac=2 > phone=1).
            val rejectAsOlder = synchronized(lock) {
                val older = createdAtMs < lastKnownCreatedAtMs ||
                    (createdAtMs == lastKnownCreatedAtMs && ORIGIN_MAC <= lastKnownOrigin)
                if (!older) {
                    lastKnownCreatedAtMs = createdAtMs
                    lastKnownOrigin = ORIGIN_MAC
                    // Discard any older pending phone clip.
                    if (pendingCreatedAtMs <= createdAtMs) {
                        clearPendingLocked()
                    }
                    lastWrittenDigest = BleCrypto.sha256(plain)
                }
                older
            }
            if (rejectAsOlder) {
                Log.i(TAG, "RX CLIP skipped (older than local clip)")
                return Result.success("SKIPPED_OLDER")
            }

            val text = String(plain, Charsets.UTF_8)
            val writeRes = helperClient.setClip(text)
            return writeRes.fold(
                onSuccess = {
                    publishStatus("Received ${plain.size} B from Mac")
                    Log.i(TAG, "RX CLIP applied len=${plain.size} ageMs=${now - createdAtMs}")
                    Result.success("OK")
                },
                onFailure = { err ->
                    Log.w(TAG, "RX CLIP write failed: ${err.message}")
                    Result.failure(err)
                },
            )
        } finally {
            plain.fill(0)
        }
    }

    private suspend fun readAndMaybeQueueOrSend(
        fallbackCopyTimeMs: Long,
        deviceKeyProvider: () -> ByteArray?,
        isConnected: () -> Boolean,
    ) {
        val snapRes = helperClient.getClip()
        val snap = snapRes.getOrElse { err ->
            Log.w(TAG, "CLIP read failed: ${err.message}")
            if (err.message?.contains("not connected", ignoreCase = true) == true) {
                onHelperAvailabilityChanged(false)
            }
            return
        }

        if (snap.lockedOrEmpty || (!snap.hasClip && fallbackCopyTimeMs > 0L)) {
            val isAlreadyUnlockRetry = synchronized(lock) { pendingLockedObservedAtMs > 0L && pendingLockedObservedAtMs == fallbackCopyTimeMs }
            if (!isAlreadyUnlockRetry) {
                synchronized(lock) {
                    // Keep the original copy time so reading after unlock cannot overwrite a newer Mac clip.
                    pendingLockedObservedAtMs = fallbackCopyTimeMs
                }
                Log.i(TAG, "CLIP unreadable/empty on callback (likely locked); will re-check on unlock (copyTs=$fallbackCopyTimeMs)")
                publishStatus("Waiting for unlock to read")
                return
            }
        }

        // Clear any locked-change marker now that we read successfully.
        synchronized(lock) { pendingLockedObservedAtMs = 0L }

        if (!snap.hasClip) return
        if (snap.sensitive) {
            Log.i(TAG, "CLIP skipped (sensitive)")
            publishStatus("Skipped sensitive clip")
            return
        }

        // Handle image clipboard sync via the encrypted TCP hub (images are too large for BLE).
        if (!snap.isText) {
            if (!snap.isImage) {
                Log.i(TAG, "CLIP copy detected non-text/non-image -> skipped")
                return
            }
            Log.i(TAG, "CLIP image copy detected mime=${snap.mime} ts=${snap.timestampMs} fallbackTs=$fallbackCopyTimeMs")
            val lanSender = onSendOverLan ?: return
            val copyTimeMs = if (snap.timestampMs > 0L) snap.timestampMs else fallbackCopyTimeMs
            val now = System.currentTimeMillis()
            if (now - copyTimeMs > BleConstants.CLIP_TTL_MS) {
                Log.i(TAG, "CLIP image dropped: expired ageMs=${now - copyTimeMs}")
                return
            }
            val imgRes = helperClient.getClipImage()
            val img = imgRes.getOrElse { err ->
                Log.w(TAG, "CLIP image read failed: ${err.message}")
                publishStatus("Image read failed (restart helper?)")
                return
            } ?: run {
                Log.i(TAG, "CLIP image read returned null")
                return
            }
            Log.i(TAG, "CLIP image bytes read=${img.bytes.size} mime=${img.mime}")
            try {
                val sent = lanSender(UniversalClipboardClient.KIND_IMAGE, img.mime, copyTimeMs, img.bytes)
                if (sent) {
                    synchronized(lock) {
                        lastKnownCreatedAtMs = copyTimeMs
                        lastKnownOrigin = ORIGIN_PHONE
                    }
                    publishStatus("Sent image (${img.bytes.size / 1024} KB) to all")
                    Log.i(TAG, "CLIP image handed to LAN mime=${img.mime} len=${img.bytes.size}")
                } else {
                    publishStatus("Image needs Wi-Fi/hotspot to sync")
                    Log.i(TAG, "CLIP image dropped: LAN hub not connected")
                }
            } finally {
                img.bytes.fill(0)
            }
            return
        }

        val bytes = snap.text.toByteArray(Charsets.UTF_8)
        try {
            if (bytes.isEmpty()) return
            // Use Android's real copy timestamp when present, otherwise the original callback time
            // (never the later unlock read time).
            val copyTimeMs = if (snap.timestampMs > 0L) snap.timestampMs else fallbackCopyTimeMs
            val now = System.currentTimeMillis()
            if (now - copyTimeMs > BleConstants.CLIP_TTL_MS) {
                Log.i(TAG, "CLIP skipped (expired before read, ageMs=${now - copyTimeMs})")
                return
            }

            // Prefer encrypted TCP hub for text too (reaches ALL paired devices simultaneously + supports up to 64 KB).
            if (bytes.size <= com.instanthotspot.protocol.HelperProtocol.MAX_CLIP_TEXT_BYTES_LAN) {
                val sentLan = onSendOverLan?.invoke(
                    UniversalClipboardClient.KIND_TEXT,
                    "text/plain",
                    copyTimeMs,
                    bytes,
                ) ?: false
                if (sentLan) {
                    synchronized(lock) {
                        lastKnownCreatedAtMs = copyTimeMs
                        lastKnownOrigin = ORIGIN_PHONE
                        clearPendingLocked()
                    }
                    Log.i(TAG, "CLIP text sent over LAN len=${bytes.size}")
                    return
                }
            }

            if (bytes.size > BleConstants.MAX_CLIP_BYTES_BLE) {
                Log.i(TAG, "CLIP skipped (too large for BLE: ${bytes.size} > ${BleConstants.MAX_CLIP_BYTES_BLE})")
                publishStatus("Skipped (>${BleConstants.MAX_CLIP_BYTES_BLE / 1024} KB)")
                return
            }

            val digest = BleCrypto.sha256(bytes)
            val shouldSkip = synchronized(lock) {
                if (lastWrittenDigest != null && BleCrypto.constantTimeEquals(lastWrittenDigest!!, digest)) {
                    true
                } else if (pendingDigest != null && BleCrypto.constantTimeEquals(pendingDigest!!, digest) && pendingCreatedAtMs == copyTimeMs) {
                    true
                } else if (copyTimeMs < lastKnownCreatedAtMs || (copyTimeMs == lastKnownCreatedAtMs && ORIGIN_PHONE < lastKnownOrigin)) {
                    // Older than the newest known clip (e.g. copied while locked before a newer Mac clip).
                    true
                } else {
                    lastKnownCreatedAtMs = copyTimeMs
                    lastKnownOrigin = ORIGIN_PHONE
                    clearPendingLocked()
                    pendingBytes = bytes.copyOf()
                    pendingCreatedAtMs = copyTimeMs
                    pendingDigest = digest
                    false
                }
            }
            if (shouldSkip) {
                Log.i(TAG, "CLIP ignored (loop/older/dup, len=${bytes.size})")
                return
            }

            if (isConnected()) {
                flushPendingIfConnected(deviceKeyProvider())
            } else {
                publishStatus("Queued ${bytes.size} B (2 min TTL)")
                Log.i(TAG, "CLIP queued offline len=${bytes.size}")
            }
        } finally {
            bytes.fill(0)
        }
    }

    private fun encryptPhoneToMac(deviceKey: ByteArray, seq: Long, createdAtMs: Long, plaintext: ByteArray): ByteArray {
        val seqBe = BleCrypto.longToBytesBe(seq)
        val tsBe = BleCrypto.longToBytesBe(createdAtMs)
        val aad = "IH-CLIP-V1".toByteArray(Charsets.UTF_8) +
            byteArrayOf(BleConstants.CLIP_DIR_PHONE_TO_MAC) +
            tsBe +
            seqBe
        val clipKey = BleCrypto.deriveClipKey(deviceKey)
        val (nonce, ctAndTag) = try {
            BleCrypto.encryptAesGcm(clipKey, plaintext, aad)
        } finally {
            clipKey.fill(0)
        }
        val out = ByteArray(1 + 8 + 8 + nonce.size + ctAndTag.size)
        var o = 0
        out[o++] = BleConstants.MSG_EVT_CLIP
        System.arraycopy(seqBe, 0, out, o, 8); o += 8
        System.arraycopy(tsBe, 0, out, o, 8); o += 8
        System.arraycopy(nonce, 0, out, o, nonce.size); o += nonce.size
        System.arraycopy(ctAndTag, 0, out, o, ctAndTag.size)
        return out
    }

    private fun buildMacToPhoneAad(createdAtMs: Long, counterBe: ByteArray, challenge: ByteArray): ByteArray =
        "IH-CLIP-V1".toByteArray(Charsets.UTF_8) +
            byteArrayOf(BleConstants.CLIP_DIR_MAC_TO_PHONE) +
            BleCrypto.longToBytesBe(createdAtMs) +
            counterBe +
            challenge

    private fun clearPendingLocked() {
        pendingBytes?.fill(0)
        pendingBytes = null
        pendingCreatedAtMs = 0L
        pendingDigest = null
    }

    private fun publishStatus(status: String) {
        BleStateBus.update {
            it.copy(
                clipboardEnabled = enabled,
                clipboardPaused = enabled && !helperAlive,
                clipboardStatus = status,
            )
        }
    }

    companion object {
        private const val TAG = "IH_CLIP"
        private const val PREFS_NAME = "ih_clipboard_sync"
        private const val KEY_ENABLED = "enabled"
        private const val ORIGIN_PHONE = 1
        private const val ORIGIN_MAC = 2
    }
}
