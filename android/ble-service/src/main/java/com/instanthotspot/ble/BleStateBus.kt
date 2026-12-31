package com.instanthotspot.ble

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class BleUiState(
    val serviceRunning: Boolean = false,
    val advertising: Boolean = false,
    val macConnected: Boolean = false,
    val paired: Boolean = false,
    val pairingModeActive: Boolean = false,
    val awaitingCodeEntry: Boolean = false,
    val pairingExpiresAtMs: Long = 0L,
    val pairingAttemptsLeft: Int = BleConstants.MAX_PAIR_ATTEMPTS,
    val lastBleMessage: String = "—",
    val lastBleError: String = "None",
    val clipboardEnabled: Boolean = true,
    val clipboardPaused: Boolean = false,
    val clipboardStatus: String = "Idle",
    val macEndpointHost: String? = null,
    val macEndpointPort: Int = 49555,
    val remoteWebcamCommandSeq: Long = 0L,
    val remoteWebcamStart: Boolean = false,
)

object BleStateBus {
    private val _state = MutableStateFlow(BleUiState())
    val state: StateFlow<BleUiState> = _state.asStateFlow()
    @Volatile var appInForeground: Boolean = false

    fun update(transform: (BleUiState) -> BleUiState) {
        _state.update(transform)
    }
}
