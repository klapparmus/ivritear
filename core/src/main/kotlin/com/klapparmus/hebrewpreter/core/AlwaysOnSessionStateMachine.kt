package com.klapparmus.hebrewpreter.core

data class AlwaysOnTransition(
    val mode: AlwaysOnMode,
    val sessionId: Long,
    val outputAllowed: Boolean,
    val shouldCapture: Boolean,
    val clearBuffers: Boolean,
)

/**
 * State machine enforcing "always listening until explicitly turned off" combined with
 * zero-speaker-leak Bluetooth route protection.
 *
 * - Turning ON with BT connected -> LISTENING (outputAllowed = true, shouldCapture = true).
 * - BT disconnects while ON -> EARBUD_STANDBY (outputAllowed = false, shouldCapture = false,
 *   clearBuffers = true, fresh sessionId invalidates stale callbacks).
 * - BT reconnects while still ON -> automatically resumes LISTENING with a fresh sessionId
 *   (no manual Resume tap needed, zero stale backlog replayed).
 * - Turning OFF -> OFF (stops everything and clears active buffers).
 */
class AlwaysOnSessionStateMachine {
    var mode: AlwaysOnMode = AlwaysOnMode.OFF
        private set

    var sessionId: Long = 0L
        private set

    fun turnOn(bluetoothConnected: Boolean): AlwaysOnTransition {
        sessionId++
        mode = if (bluetoothConnected) AlwaysOnMode.LISTENING else AlwaysOnMode.EARBUD_STANDBY
        return AlwaysOnTransition(
            mode = mode,
            sessionId = sessionId,
            outputAllowed = bluetoothConnected,
            shouldCapture = bluetoothConnected,
            clearBuffers = true,
        )
    }

    fun onBluetoothChanged(bluetoothConnected: Boolean): AlwaysOnTransition {
        return when (mode) {
            AlwaysOnMode.OFF -> AlwaysOnTransition(
                mode = AlwaysOnMode.OFF,
                sessionId = sessionId,
                outputAllowed = false,
                shouldCapture = false,
                clearBuffers = false,
            )

            AlwaysOnMode.LISTENING -> if (!bluetoothConnected) {
                sessionId++
                mode = AlwaysOnMode.EARBUD_STANDBY
                AlwaysOnTransition(
                    mode = AlwaysOnMode.EARBUD_STANDBY,
                    sessionId = sessionId,
                    outputAllowed = false,
                    shouldCapture = false,
                    clearBuffers = true,
                )
            } else {
                AlwaysOnTransition(
                    mode = AlwaysOnMode.LISTENING,
                    sessionId = sessionId,
                    outputAllowed = true,
                    shouldCapture = true,
                    clearBuffers = false,
                )
            }

            AlwaysOnMode.EARBUD_STANDBY -> if (bluetoothConnected) {
                sessionId++
                mode = AlwaysOnMode.LISTENING
                AlwaysOnTransition(
                    mode = AlwaysOnMode.LISTENING,
                    sessionId = sessionId,
                    outputAllowed = true,
                    shouldCapture = true,
                    clearBuffers = true,
                )
            } else {
                AlwaysOnTransition(
                    mode = AlwaysOnMode.EARBUD_STANDBY,
                    sessionId = sessionId,
                    outputAllowed = false,
                    shouldCapture = false,
                    clearBuffers = false,
                )
            }
        }
    }

    fun turnOff(): AlwaysOnTransition {
        sessionId++
        mode = AlwaysOnMode.OFF
        return AlwaysOnTransition(
            mode = AlwaysOnMode.OFF,
            sessionId = sessionId,
            outputAllowed = false,
            shouldCapture = false,
            clearBuffers = true,
        )
    }
}
