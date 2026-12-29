package com.leejang.sleeptandard.Potch

import com.leejang.sleeptandard.Potch.aic.LiveAicState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

object PotchServiceStateHolder {
    private val _bleState = MutableStateFlow(PotchBleState())
    val bleState: StateFlow<PotchBleState> = _bleState

    private val _connectedRssiDbm = MutableStateFlow<Int?>(null)
    internal val connectedRssiDbm: StateFlow<Int?> = _connectedRssiDbm

    internal fun updateConnectedRssi(rssiDbm: Int?) {
        _connectedRssiDbm.value = rssiDbm
    }

    private val _linkSignalVisible = MutableStateFlow(false)
    internal val linkSignalVisible: StateFlow<Boolean> = _linkSignalVisible

    internal fun setLinkSignalVisible(visible: Boolean) {
        _linkSignalVisible.value = visible
    }

    private val _androidAic = MutableStateFlow(LiveAicState())
    internal val androidAic: StateFlow<LiveAicState> = _androidAic

    internal fun updateAndroidAic(state: LiveAicState) {
        _androidAic.value = state
    }

    private val _processorState = MutableStateFlow(DataProcessorState())
    val processorState: StateFlow<DataProcessorState> = _processorState

    private val _sensingState = MutableStateFlow(PotchSensingState())
    val sensingState: StateFlow<PotchSensingState> = _sensingState

    private val _unpairState = MutableStateFlow(PotchUnpairState.IDLE)
    val unpairState: StateFlow<PotchUnpairState> = _unpairState

    internal fun setUnpairState(state: PotchUnpairState) {
        _unpairState.value = state
    }

    internal fun setSensingState(hasAlarmRecording: Boolean, isAdditional: Boolean) {
        _sensingState.value = PotchSensingState(hasAlarmRecording, isAdditional)
    }

    private val _readyStreamingAllowed = MutableStateFlow(false)
    internal val readyStreamingAllowed: StateFlow<Boolean> = _readyStreamingAllowed

    internal fun setReadyStreamingAllowed(allowed: Boolean) {
        _readyStreamingAllowed.value = allowed
    }

    /** 가장 최근 수면 단계 추론 결과 */
    private val _sleepStage = MutableStateFlow(SleepStagePotch.UNKNOWN)
    val sleepStage: StateFlow<SleepStagePotch> = _sleepStage

    fun updateBleState(state: PotchBleState) {
        _bleState.value = state
    }

    fun updateProcessorState(state: DataProcessorState) {
        _processorState.value = state
    }

    fun updateSleepStage(stage: SleepStagePotch) {
        _sleepStage.value = stage
    }

    fun reset() {
        _androidAic.value = LiveAicState()
        _bleState.value = PotchBleState()
        _processorState.value = DataProcessorState()
        _sleepStage.value = SleepStagePotch.UNKNOWN
    }
}

data class PotchSensingState(val hasAlarmRecording: Boolean = false, val isAdditional: Boolean = false)

enum class PotchUnpairState { IDLE, IN_PROGRESS, COMPLETE, UNCONFIRMED, FAILED, UNAVAILABLE }
