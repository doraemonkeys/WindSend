package com.doraemon.windsend.ui.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.doraemon.windsend.data.DeviceNameResolver
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.protocol.client.MatchOutcome
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

internal enum class PairingMode { AUTO, DIRECT, MANUAL }

internal sealed interface PairingAttempt {
    data object Idle : PairingAttempt
    data class Running(val targetAuthority: String?) : PairingAttempt
    data class Ready(val outcome: MatchOutcome) : PairingAttempt
    data class Failed(val error: Throwable, val diagnosticOpId: String) : PairingAttempt
}

// Keep credentials and any in-flight match only in memory across Activity recreation.
// The dialog owns this lifetime, so closing it cancels the request and drops the draft.
internal class PairingSession(dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate) {
    private val scope = CoroutineScope(dispatcher)

    var mode by mutableStateOf(PairingMode.AUTO)
        private set
    var attempt by mutableStateOf<PairingAttempt>(PairingAttempt.Idle)
        private set
    var deviceName by mutableStateOf("")
    var pairedDeviceName by mutableStateOf("")
    var updateExistingOnMatch by mutableStateOf(false)
    var host by mutableStateOf("")
        private set
    var portText by mutableStateOf(DeviceEndpoint.DEFAULT_PORT.toString())
        private set
    var secretKey by mutableStateOf("")
    var certPem by mutableStateOf("")
    var autoSelect by mutableStateOf(true)
    var validationError by mutableStateOf<String?>(null)

    fun selectMode(next: PairingMode) {
        if (mode == next || attempt is PairingAttempt.Running) return
        mode = next
        autoSelect = next == PairingMode.AUTO
        invalidateMatch()
    }

    fun changeHost(value: String) {
        if (attempt is PairingAttempt.Running) return
        host = value
        invalidateMatch()
    }

    fun changePort(value: String) {
        if (attempt is PairingAttempt.Running) return
        portText = value.filter(Char::isDigit)
        invalidateMatch()
    }

    private fun invalidateMatch() {
        validationError = null
        attempt = PairingAttempt.Idle
    }

    fun start(
        endpoint: DeviceEndpoint?,
        opId: String,
        existingNames: List<String>,
        match: suspend () -> MatchOutcome,
    ) {
        if (attempt is PairingAttempt.Running) return
        validationError = null
        attempt = PairingAttempt.Running(endpoint?.authority)
        scope.launch(DiagnosticOperationContext(opId)) {
            try {
                val outcome = match()
                pairedDeviceName = DeviceNameResolver.nextAvailableName(outcome.deviceName, existingNames)
                updateExistingOnMatch = false
                attempt = PairingAttempt.Ready(outcome)
            } catch (err: CancellationException) {
                attempt = PairingAttempt.Idle
                throw err
            } catch (err: Throwable) {
                attempt = PairingAttempt.Failed(err, opId)
            }
        }
    }

    fun close() = scope.cancel()
}
