package com.instanthotspot.app

import android.content.Context
import com.instanthotspot.adb.AdbEndpoint
import com.instanthotspot.adb.AdbMdnsDiscovery
import com.instanthotspot.adb.AdbPairingManager
import com.instanthotspot.adb.HelperClient
import com.instanthotspot.adb.HelperLauncher
import com.instanthotspot.protocol.HelperStatusSnapshot
import com.instanthotspot.protocol.HotspotState
import com.instanthotspot.protocol.HotspotTransition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class UiState(
    val paired: Boolean = false,
    val helperRunning: Boolean = false,
    val helperWasRunning: Boolean = false,
    val autoStartGranted: Boolean = false,
    val helperPid: Int? = null,
    val helperStartedAt: String? = null,
    val hotspotState: HotspotState = HotspotState.UNKNOWN,
    val transition: HotspotTransition = HotspotTransition.NONE,
    val interfaces: List<String> = emptyList(),
    val lastResult: String = "—",
    val lastCheckedAt: String = "—",
    val lastError: String = "None",
    val lastAdbEndpoint: String = "—",
    val busy: Boolean = false,
) {
    val isReady: Boolean get() = paired && helperRunning
    val isTransitioning: Boolean get() = transition != HotspotTransition.NONE
    val controlsEnabled: Boolean get() = helperRunning && !busy && !isTransitioning
}

class HotspotController(context: Context) {
    private val appContext = context.applicationContext
    private val pairingManager = AdbPairingManager(appContext)
    private val helperClient = HelperClient()
    private val helperLauncher = HelperLauncher(appContext, helperClient)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val discovery = AdbMdnsDiscovery(appContext)

    val pairingEndpoint: StateFlow<AdbEndpoint?> = discovery.pairingEndpoint
    val connectEndpoint: StateFlow<AdbEndpoint?> = discovery.connectEndpoint

    private val _uiState = MutableStateFlow(
        pairingManager.checkPairingState().let { (paired, pairErr) ->
            UiState(
                paired = paired,
                autoStartGranted = RebootRecoveryManager.hasWriteSecureSettings(appContext),
                lastError = pairErr ?: "None",
            )
        },
    )
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private var transitionTimeoutJob: Job? = null

    init {
        // React immediately when the detached helper delivers or loses its Binder.
        scope.launch {
            helperClient.binderFlow.collect { binder ->
                if (binder != null) {
                    val reg = helperClient.registerStateListener(binder) { snapshot ->
                        applySnapshot(snapshot)
                    }
                    if (reg.isFailure) {
                        _uiState.update {
                            it.copy(
                                lastError = "Could not subscribe to helper updates (restart helper): " +
                                    (reg.exceptionOrNull()?.message ?: "unknown"),
                            )
                        }
                    }
                    refreshStatus()
                } else {
                    transitionTimeoutJob?.cancel()
                    helperClient.unregisterStateListener()
                    _uiState.update {
                        val stopped = it.helperRunning || it.helperWasRunning
                        it.copy(
                            helperRunning = false,
                            helperWasRunning = stopped,
                            helperPid = null,
                            helperStartedAt = null,
                            hotspotState = HotspotState.UNKNOWN,
                            transition = HotspotTransition.NONE,
                            interfaces = emptyList(),
                            lastError = if (stopped) {
                                "Helper stopped. Turn on Wireless debugging and tap Start Helper."
                            } else {
                                it.lastError
                            },
                        )
                    }
                }
            }
        }
    }

    private fun formatTime(ms: Long): String =
        if (ms <= 0L) "—" else timeFmt.format(Date(ms))

    private fun applySnapshot(snap: HelperStatusSnapshot) {
        val now = formatTime(System.currentTimeMillis())
        _uiState.update { current ->
            val finishedTransition = when (current.transition) {
                HotspotTransition.TURNING_ON -> snap.hotspotState == HotspotState.ON
                HotspotTransition.TURNING_OFF -> snap.hotspotState == HotspotState.OFF
                HotspotTransition.NONE -> false
            }
            if (finishedTransition) {
                transitionTimeoutJob?.cancel()
            }
            current.copy(
                paired = pairingManager.isPaired(),
                helperRunning = true,
                helperWasRunning = true,
                helperPid = snap.pid,
                helperStartedAt = formatTime(snap.startedAtMs),
                hotspotState = snap.hotspotState,
                transition = if (finishedTransition) HotspotTransition.NONE else current.transition,
                interfaces = snap.interfaces,
                lastCheckedAt = now,
                lastError = if (snap.lastError != 0) "Tether error ${snap.lastError}" else current.lastError.let {
                    if (it.startsWith("Helper ") || it.startsWith("Tether error")) "None" else it
                },
            )
        }
    }

    private fun startTransitionTimeout(target: HotspotTransition) {
        transitionTimeoutJob?.cancel()
        transitionTimeoutJob = scope.launch {
            delay(12_000)
            _uiState.update {
                if (it.transition == target) {
                    it.copy(
                        transition = HotspotTransition.NONE,
                        lastError = "Timed out waiting for hotspot state update. Tap Status to check.",
                    )
                } else {
                    it
                }
            }
        }
    }

    suspend fun pair(host: String, portText: String, code: String) {
        val port = portText.trim().toIntOrNull()
        if (port == null) {
            _uiState.update { it.copy(lastError = "Enter a valid pairing port") }
            return
        }
        _uiState.update { it.copy(busy = true, lastError = "None", lastResult = "Pairing...") }
        val result = pairingManager.pair(host, port, code)
        result.fold(
            onSuccess = {
                _uiState.update {
                    it.copy(
                        busy = false,
                        paired = true,
                        lastResult = "Paired successfully",
                        lastError = "None",
                    )
                }
            },
            onFailure = { err ->
                _uiState.update {
                    it.copy(
                        busy = false,
                        paired = pairingManager.isPaired(),
                        lastResult = "Pairing failed",
                        lastError = "${err.javaClass.simpleName}: ${err.message ?: "(no message)"}",
                    )
                }
            },
        )
    }

    suspend fun startHelper(host: String, portText: String) {
        val port = portText.trim().toIntOrNull()
        if (port == null) {
            _uiState.update { it.copy(lastError = "Enter a valid connect port") }
            return
        }
        val endpoint = "${host.trim().ifEmpty { "127.0.0.1" }}:$port"
        _uiState.update {
            it.copy(
                busy = true,
                lastError = "None",
                lastAdbEndpoint = endpoint,
                lastResult = "Starting detached helper via $endpoint...",
            )
        }
        val result = helperLauncher.startDetached(host, port)
        result.fold(
            onSuccess = { ping ->
                _uiState.update {
                    it.copy(
                        busy = false,
                        helperRunning = true,
                        helperWasRunning = true,
                        autoStartGranted = RebootRecoveryManager.hasWriteSecureSettings(appContext),
                        helperPid = ping.pid,
                        helperStartedAt = formatTime(ping.startedAtMs),
                        lastResult = "Helper started (PID ${ping.pid}); ADB closed",
                        lastError = "None",
                    )
                }
                refreshStatus()
            },
            onFailure = { err ->
                _uiState.update {
                    it.copy(
                        busy = false,
                        lastResult = "Helper start failed (via $endpoint)",
                        lastError = "${err.javaClass.simpleName}: ${err.message ?: "(no message)"}",
                    )
                }
            },
        )
    }

    /**
     * Checks live status WITHOUT overwriting lastResult.
     */
    suspend fun refreshStatus() {
        val result = helperClient.getState()
        result.fold(
            onSuccess = { snap -> applySnapshot(snap) },
            onFailure = { err ->
                val (paired, pairErr) = pairingManager.checkPairingState()
                _uiState.update {
                    val stopped = it.helperRunning || it.helperWasRunning
                    it.copy(
                        paired = paired,
                        autoStartGranted = RebootRecoveryManager.hasWriteSecureSettings(appContext),
                        helperRunning = false,
                        helperWasRunning = stopped,
                        helperPid = null,
                        helperStartedAt = null,
                        hotspotState = HotspotState.UNKNOWN,
                        transition = HotspotTransition.NONE,
                        interfaces = emptyList(),
                        lastCheckedAt = formatTime(System.currentTimeMillis()),
                        lastError = pairErr ?: if (stopped) {
                            "Helper stopped. Turn on Wireless debugging and tap Start Helper."
                        } else {
                            "Helper unreachable: ${err.javaClass.simpleName}: ${err.message ?: "(no message)"}"
                        },
                    )
                }
            },
        )
    }

    suspend fun setHotspot(on: Boolean) {
        val target = if (on) HotspotTransition.TURNING_ON else HotspotTransition.TURNING_OFF
        val desiredState = if (on) HotspotState.ON else HotspotState.OFF
        _uiState.update {
            it.copy(
                busy = true,
                transition = target,
                lastError = "None",
                lastResult = if (on) "Turning on..." else "Turning off...",
            )
        }
        startTransitionTimeout(target)
        val result = if (on) helperClient.startHotspot() else helperClient.stopHotspot()
        result.fold(
            onSuccess = { msg ->
                _uiState.update { current ->
                    // If the live callback already arrived with the desired state, clear transition now.
                    val alreadyDone = current.hotspotState == desiredState
                    if (alreadyDone) transitionTimeoutJob?.cancel()
                    current.copy(
                        busy = false,
                        transition = if (alreadyDone) HotspotTransition.NONE else current.transition,
                        lastResult = msg,
                        lastError = "None",
                    )
                }
            },
            onFailure = { err ->
                transitionTimeoutJob?.cancel()
                _uiState.update {
                    it.copy(
                        busy = false,
                        transition = HotspotTransition.NONE,
                        lastResult = if (on) "Hotspot ON failed" else "Hotspot OFF failed",
                        lastError = "${err.javaClass.simpleName}: ${err.message ?: "(no message)"}",
                    )
                }
            },
        )
    }
}
