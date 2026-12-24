package com.instanthotspot.adb

import android.os.IBinder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Holds the live Binder received from the detached shell-level helper process.
 * Automatically clears itself if the helper process dies (linkToDeath).
 */
object HelperBinderHolder {
    private val lock = Any()
    private val _binder = MutableStateFlow<IBinder?>(null)
    val binder: StateFlow<IBinder?> = _binder.asStateFlow()

    private var deathRecipient: IBinder.DeathRecipient? = null

    fun setBinder(newBinder: IBinder) {
        synchronized(lock) {
            val old = _binder.value
            val oldRecipient = deathRecipient
            if (old === newBinder && old.isBinderAlive) return
            if (old != null && oldRecipient != null) {
                runCatching { old.unlinkToDeath(oldRecipient, 0) }
            }
            val recipient = IBinder.DeathRecipient {
                synchronized(lock) {
                    if (_binder.value === newBinder) {
                        _binder.value = null
                        deathRecipient = null
                    }
                }
            }
            runCatching { newBinder.linkToDeath(recipient, 0) }
            deathRecipient = recipient
            _binder.value = newBinder
        }
    }

    fun getAliveBinder(): IBinder? {
        val current = _binder.value ?: return null
        return if (current.isBinderAlive) {
            current
        } else {
            synchronized(lock) {
                if (_binder.value === current) {
                    _binder.value = null
                    deathRecipient = null
                }
            }
            null
        }
    }
}
