package com.leejang.sleeptandard.Potch

enum class PotchV640SensorMode {
    READY_IDLE,
    READY_STREAMING,
    ACTIVE;

    internal fun transitionTo(target: PotchV640SensorMode): PotchV640ModeCommand? = when {
        this == target -> null
        this == ACTIVE -> PotchV640ModeCommand.STOP_ACTIVE
        target == ACTIVE -> PotchV640ModeCommand.START_ACTIVE
        target == READY_STREAMING -> PotchV640ModeCommand.START_READY_STREAM
        else -> PotchV640ModeCommand.STOP_READY_STREAM
    }

    companion object {
        internal fun target(allowReadyStreaming: Boolean, measuringSleep: Boolean): PotchV640SensorMode = when {
            measuringSleep -> ACTIVE
            allowReadyStreaming -> READY_STREAMING
            else -> READY_IDLE
        }
    }
}

internal enum class PotchV640ModeCommand(
    val opcode: Byte,
    val resultingMode: PotchV640SensorMode,
    val preferResponse: Boolean = true
) {
    START_READY_STREAM(0x11, PotchV640SensorMode.READY_STREAMING, preferResponse = false),
    STOP_READY_STREAM(0x12, PotchV640SensorMode.READY_IDLE),
    START_ACTIVE(0x20, PotchV640SensorMode.ACTIVE),
    STOP_ACTIVE(0x21, PotchV640SensorMode.READY_IDLE)
}
