package com.leejang.sleeptandard.Potch

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.leejang.sleeptandard.Potch.PotchBleForegroundService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface PotchRegistrationStage {
    data object FindingApproval : PotchRegistrationStage
    data class ShowApproval(val sender: IntentSender) : PotchRegistrationStage
    data object AwaitingApproval : PotchRegistrationStage
    data class Connect(val companionAvailable: Boolean) : PotchRegistrationStage
}

internal data class PotchDeviceRegistration(
    val address: String,
    val stage: PotchRegistrationStage,
    val flow: String
)

class PotchBleViewModel(
    application: Application
) : AndroidViewModel(application) {
    fun updateMicroMovementBandPass(
        lowCutHz: Double,
        highCutHz: Double
    ) {
        val context = getApplication<Application>().applicationContext

        val intent = Intent(context, PotchBleForegroundService::class.java).apply {
            action = PotchBleForegroundService.ACTION_UPDATE_MICRO_BPF
            putExtra(PotchBleForegroundService.EXTRA_MICRO_LOW_CUT, lowCutHz)
            putExtra(PotchBleForegroundService.EXTRA_MICRO_HIGH_CUT, highCutHz)
        }

        ContextCompat.startForegroundService(context, intent)
    }

    val bleState = PotchServiceStateHolder.bleState
    val processorState = PotchServiceStateHolder.processorState

    /** 가장 최근 수면 단계 추론 결과 — UI에서 collectAsState()로 관찰 */
    val sleepStage = PotchServiceStateHolder.sleepStage

    /**
     * ble(3).c 및 iOS 구현과 동일하게 0x01 명령을 Write Without Response로 전송한다.
     * 펌웨어에서는 이 Write를 받으면 trigger_led_flash()를 실행한다.
     */
    fun triggerLedFlash() {
        val context = getApplication<Application>().applicationContext
        val intent = Intent(context, PotchBleForegroundService::class.java).apply {
            action = PotchBleForegroundService.ACTION_TRIGGER_LED_FLASH
        }
        ContextCompat.startForegroundService(context, intent)
    }

    /**
     * Potch510 Data Characteristic으로 raw command payload를 보낸다.
     * 실제 opcode/payload 규칙은 최신 펌웨어 명령 명세가 확정된 뒤 호출부에서 구성한다.
     */
    fun writePotchCommand(
        payload: ByteArray,
        withoutResponse: Boolean = true
    ) {
        require(payload.isNotEmpty()) { "Potch command payload must not be empty" }

        val context = getApplication<Application>().applicationContext
        val intent = Intent(context, PotchBleForegroundService::class.java).apply {
            action = PotchBleForegroundService.ACTION_WRITE_COMMAND
            putExtra(PotchBleForegroundService.EXTRA_COMMAND_PAYLOAD, payload)
            putExtra(
                PotchBleForegroundService.EXTRA_COMMAND_WITHOUT_RESPONSE,
                withoutResponse
            )
        }
        ContextCompat.startForegroundService(context, intent)
    }

    fun startScan() {
        val context = getApplication<Application>().applicationContext

        val intent = Intent(context, PotchBleForegroundService::class.java).apply {
            action = PotchBleForegroundService.ACTION_START
        }

        ContextCompat.startForegroundService(context, intent)
    }

    fun startRegisteredConnection() {
        val context = getApplication<Application>().applicationContext
        val intent = Intent(context, PotchBleForegroundService::class.java).apply {
            action = PotchBleForegroundService.ACTION_START_HOME_CONNECTION
        }
        ContextCompat.startForegroundService(context, intent)
    }

    fun startDeviceDiscovery() {
        val context = getApplication<Application>().applicationContext
        val intent = Intent(context, PotchBleForegroundService::class.java).apply {
            action = PotchBleForegroundService.ACTION_START_DEVICE_DISCOVERY
        }
        ContextCompat.startForegroundService(context, intent)
    }

    private val _deviceRegistration = MutableStateFlow<PotchDeviceRegistration?>(null)
    internal val deviceRegistration: StateFlow<PotchDeviceRegistration?> = _deviceRegistration
    private var registrationAttempt = 0

    internal fun beginPotchRegistration(address: String) {
        if (_deviceRegistration.value != null) return
        val context = getApplication<Application>().applicationContext
        val flow = newPotchConnectionId()
        val debug = PotchDebugLog(context)
        val approval = when {
            !PotchCompanionDevice.isSupported(context) -> "unsupported"
            PotchCompanionDevice.isAssociated(context, address) -> "already_associated"
            !PotchBleForegroundService.pauseDiscoveryForApproval(address) -> "selection_unavailable"
            else -> "requested"
        }
        debug.connectionEvent("potch_selected", "approval=$approval", flow)
        if (approval != "requested") {
            selectPotch(address, flow)
            return
        }
        val attempt = ++registrationAttempt
        val registration = PotchDeviceRegistration(address, PotchRegistrationStage.FindingApproval, flow)
        _deviceRegistration.value = registration
        PotchCompanionDevice.associate(
            context,
            address,
            flow,
            onConfirmation = { sender ->
                if (registrationAttempt == attempt &&
                    _deviceRegistration.value?.stage == PotchRegistrationStage.FindingApproval
                ) {
                    debug.connectionEvent("companion_approval_ready", flow = flow)
                    _deviceRegistration.value = registration.copy(stage = PotchRegistrationStage.ShowApproval(sender))
                }
            },
            onComplete = { success ->
                if (registrationAttempt == attempt &&
                    _deviceRegistration.value?.stage == PotchRegistrationStage.FindingApproval
                ) {
                    debug.connectionEvent("companion_approval_result", "source=callback associated=$success", flow)
                    _deviceRegistration.value = registration.copy(stage = PotchRegistrationStage.Connect(success))
                }
            }
        )
    }

    internal fun markApprovalLaunched(registration: PotchDeviceRegistration): Boolean {
        if (_deviceRegistration.value != registration || registration.stage !is PotchRegistrationStage.ShowApproval) {
            return false
        }
        _deviceRegistration.value = registration.copy(stage = PotchRegistrationStage.AwaitingApproval)
        PotchDebugLog(getApplication()).connectionEvent("companion_approval_launch", flow = registration.flow)
        return true
    }

    internal fun onCompanionApprovalResult(result: String) {
        val registration = _deviceRegistration.value ?: return
        if (registration.stage != PotchRegistrationStage.AwaitingApproval) return
        val context = getApplication<Application>().applicationContext
        val associated = PotchCompanionDevice.isAssociated(context, registration.address)
        PotchDebugLog(context).connectionEvent(
            "companion_approval_result", "source=chooser result=$result associated=$associated", registration.flow
        )
        _deviceRegistration.value = registration.copy(stage = PotchRegistrationStage.Connect(associated))
    }

    internal fun continuePotchRegistration(registration: PotchDeviceRegistration) {
        if (_deviceRegistration.value != registration || registration.stage !is PotchRegistrationStage.Connect) return
        _deviceRegistration.value = null
        selectPotch(registration.address, registration.flow)
    }

    internal fun cancelPotchRegistration(): Boolean {
        val registration = _deviceRegistration.value ?: return false
        registrationAttempt++
        _deviceRegistration.value = null
        PotchDebugLog(getApplication()).connectionEvent("potch_registration_cancelled", flow = registration.flow)
        cancelDeviceDiscovery()
        return true
    }

    private fun selectPotch(address: String, flow: String) {
        val context = getApplication<Application>().applicationContext
        val intent = Intent(context, PotchBleForegroundService::class.java).apply {
            action = PotchBleForegroundService.ACTION_SELECT_DEVICE
            putExtra(PotchBleForegroundService.EXTRA_DEVICE_ADDRESS, address)
            putExtra(PotchBleForegroundService.EXTRA_CONNECTION_FLOW, flow)
        }
        ContextCompat.startForegroundService(context, intent)
    }

    fun cancelDeviceDiscovery() {
        PotchBleForegroundService.requestCancelDeviceDiscovery()
    }

    fun unpairPotch(address: String) {
        PotchBleForegroundService.requestUnpair(address)
    }

    fun dismissUnpairResult() {
        PotchServiceStateHolder.setUnpairState(PotchUnpairState.IDLE)
    }

    fun removeRegisteredPotch() {
        val context = getApplication<Application>().applicationContext
        val intent = Intent(context, PotchBleForegroundService::class.java).apply {
            action = PotchBleForegroundService.ACTION_REMOVE_REGISTERED_DEVICE
        }
        ContextCompat.startForegroundService(context, intent)
    }

    fun disconnect() {
        stopReconnectAndSaveLog()
    }

    fun stopReconnectAndSaveLog() {
        PotchBleForegroundService.requestStopFromScreen()
    }

    fun resetProcessor() {
        PotchServiceStateHolder.reset()
    }

    fun debugTestLengthError() {
        // 서비스 구조에서는 일단 비워둠.
        // 디버그 테스트는 나중에 Service에 action으로 전달하는 방식으로 확장 가능.
    }

    fun debugTestMiniHeaderError() {}

    fun debugTestSequenceLoss() {}

    fun debugTestSuperHeaderError() {}

    fun debugTestCrcError() {}

    fun debugTestCounterWrapAround() {}

    private val _internalLogFiles = MutableStateFlow<List<InternalPotchLogFile>>(emptyList())
    val internalLogFiles: StateFlow<List<InternalPotchLogFile>> = _internalLogFiles

    private val _lastExportMessage = MutableStateFlow<String?>(null)
    val lastExportMessage: StateFlow<String?> = _lastExportMessage

    private val _internalLogFilesBusy = MutableStateFlow(false)
    val internalLogFilesBusy: StateFlow<Boolean> = _internalLogFilesBusy

    fun refreshInternalLogFiles() = runLogFileTask()

    fun exportSelectedInternalLogFiles(fileNames: List<String>) {
        if (fileNames.isEmpty()) return
        runLogFileTask("파일을 내려받는 중입니다.") { context ->
            val count = PotchDataLogger.exportInternalLogFilesToDownloads(context, fileNames).size
            if (count == 0) "내려받은 파일이 없습니다."
            else "${fileNames.size}개 중 ${count}개를 Download/PotchLogs에 저장했습니다."
        }
    }

    fun deleteInternalLogFiles(fileNames: List<String>) {
        if (fileNames.isEmpty()) return
        runLogFileTask("파일을 삭제하는 중입니다.") { context ->
            val result = PotchDataLogger.deleteSelectedInternalLogFiles(context, fileNames)
            val status = "${fileNames.size}개 중 ${result.deleted}개를 앱 저장소에서 삭제했습니다."
            if (result.recording > 0) "$status 기록 중인 ${result.recording}개는 삭제하지 않았습니다."
            else status
        }
    }

    private fun runLogFileTask(progress: String? = null, action: ((Context) -> String)? = null) {
        if (_internalLogFilesBusy.value) return
        _internalLogFilesBusy.value = true
        if (progress != null) _lastExportMessage.value = progress
        val context = getApplication<Application>().applicationContext
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val status = action?.invoke(context)
                    PotchDataLogger.listInternalLogFiles(context) to status
                }
                _internalLogFiles.value = result.first
                result.second?.let { _lastExportMessage.value = it }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _lastExportMessage.value = "로그파일을 처리하지 못했습니다. 다시 시도해 주세요."
            } finally {
                _internalLogFilesBusy.value = false
            }
        }
    }
}
