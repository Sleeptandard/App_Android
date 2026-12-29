package com.leejang.sleeptandard.Screen

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.LinkOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.innerShadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.core.content.ContextCompat
import com.leejang.sleeptandard.Component.neumorphicBackground
import com.leejang.sleeptandard.Potch.DiscoveredPotch
import com.leejang.sleeptandard.Potch.PotchBleViewModel
import com.leejang.sleeptandard.Potch.PotchRegistrationStage
import com.leejang.sleeptandard.Potch.PotchServiceStateHolder
import com.leejang.sleeptandard.Potch.PotchUnpairState
import com.leejang.sleeptandard.Potch.V640LiveWaveforms
import com.leejang.sleeptandard.Potch.V640Waveforms
import com.leejang.sleeptandard.ui.theme.AppIcons
import com.leejang.sleeptandard.ui.theme.Key
import com.leejang.sleeptandard.ui.theme.SkyBlue
import com.leejang.sleeptandard.ui.theme.White
import kotlinx.coroutines.awaitCancellation
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun PotchScreen(
    potchViewModel: PotchBleViewModel = viewModel(),
    openConnectionSheetInitially: Boolean = false,
) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val bleState by potchViewModel.bleState.collectAsState()
    val registration by potchViewModel.deviceRegistration.collectAsState()
    val connectedRssiDbm by PotchServiceStateHolder.connectedRssiDbm.collectAsState()
    val processorState by potchViewModel.processorState.collectAsState()
    val sensingState by PotchServiceStateHolder.sensingState.collectAsState()
    val unpairState by PotchServiceStateHolder.unpairState.collectAsState()
    val latestData = processorState.lastParsedData
    var showConnectionSheet by remember { mutableStateOf(openConnectionSheetInitially || registration != null) }
    var selectedAddress by remember { mutableStateOf(registration?.address) }
    var displayedDevices by remember { mutableStateOf(bleState.discoveredDevices) }
    var permissionDenied by remember { mutableStateOf(false) }
    var unpairAddress by rememberSaveable { mutableStateOf<String?>(null) }
    var showLogFiles by rememberSaveable { mutableStateOf(false) }
    var showAicLogs by rememberSaveable { mutableStateOf(false) }
    val isPotchConnected = bleState.isConnected || bleState.isNotificationReady
    val canShowWaveforms = bleState.isNotificationReady && bleState.v640SensorMode != null
    val canShowUnpair = bleState.isNotificationReady && bleState.v640SensorMode != null &&
        (bleState.supportsWrite || bleState.supportsWriteWithoutResponse)

    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            PotchServiceStateHolder.setLinkSignalVisible(true)
            try {
                awaitCancellation()
            } finally {
                PotchServiceStateHolder.setLinkSignalVisible(false)
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val allGranted = requiredPotchPermissions().all { permission ->
            ContextCompat.checkSelfPermission(context, permission) ==
                    PackageManager.PERMISSION_GRANTED
        }
        permissionDenied = !allGranted
        if (allGranted && showConnectionSheet) {
            potchViewModel.startDeviceDiscovery()
        }
    }

    var launchedApprovalFlow by rememberSaveable { mutableStateOf<String?>(null) }
    val companionApprovalLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            val flow = launchedApprovalFlow ?: return@rememberLauncherForActivityResult
            launchedApprovalFlow = null
            val outcome = when (result.resultCode) {
                Activity.RESULT_OK -> "approved"
                Activity.RESULT_CANCELED -> "cancelled"
                else -> "code_${result.resultCode}"
            }
            potchViewModel.onCompanionApprovalResult(flow, outcome, result.data)
        }
    LaunchedEffect(registration, showConnectionSheet, lifecycle) {
        val pending = registration ?: return@LaunchedEffect
        if (!showConnectionSheet) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            when (val stage = pending.stage) {
                is PotchRegistrationStage.ShowApproval -> {
                    if (potchViewModel.markApprovalLaunched(pending)) {
                        launchedApprovalFlow = pending.flow
                        runCatching { companionApprovalLauncher.launch(IntentSenderRequest.Builder(stage.sender).build()) }
                            .onFailure {
                                launchedApprovalFlow = null
                                potchViewModel.onCompanionApprovalResult(pending.flow, "launch_failed")
                            }
                    }
                }
                is PotchRegistrationStage.Connect -> {
                    potchViewModel.continuePotchRegistration(pending)
                    if (!stage.companionAvailable) {
                        Toast.makeText(context, "일반 Bluetooth 연결을 이어갑니다.", Toast.LENGTH_SHORT).show()
                    }
                }
                else -> Unit
            }
        }
    }

    LaunchedEffect(openConnectionSheetInitially) {
        if (!openConnectionSheetInitially || isPotchConnected || selectedAddress != null || registration != null) {
            return@LaunchedEffect
        }

        showConnectionSheet = true
        selectedAddress = null
        displayedDevices = emptyList()
        permissionDenied = false

        val missingPermissions = requiredPotchPermissions().filter { permission ->
            ContextCompat.checkSelfPermission(context, permission) !=
                    PackageManager.PERMISSION_GRANTED
        }
        if (missingPermissions.isEmpty()) {
            // Home에서 시작한 검색이 이미 진행 중이면 목록을 초기화하지 않고 이어받는다.
            if (!bleState.isDeviceSelectionRequired && !bleState.isScanning) {
                potchViewModel.startDeviceDiscovery()
            }
        } else {
            permissionLauncher.launch(missingPermissions.toTypedArray())
        }
    }

    LaunchedEffect(showConnectionSheet, selectedAddress, bleState.discoveredDevices) {
        if (showConnectionSheet && selectedAddress == null) {
            displayedDevices = bleState.discoveredDevices
        }
    }

    val cleanupConnectionOnDispose by rememberUpdatedState<() -> Unit> {
        if (activity?.isChangingConfigurations == true && registration != null) {
            potchViewModel.onCompanionActivityRecreated()
        } else if (
            showConnectionSheet && !potchViewModel.cancelPotchRegistration() && !bleState.isNotificationReady
        ) {
            if (selectedAddress != null || bleState.isConnecting ||
                bleState.isConnected || bleState.isReconnecting
            ) {
                potchViewModel.disconnect()
            } else {
                potchViewModel.cancelDeviceDiscovery()
            }
        }
    }

    DisposableEffect(potchViewModel) {
        onDispose {
            cleanupConnectionOnDispose()
        }
    }

    val heartRateText = processorState.heartRateBpm?.let { "$it bpm" } ?: "-- bpm"
    val temperatureText = latestData
        ?.ntcCelsius
        ?.takeIf { it.isFinite() }
        ?.let { String.format(Locale.getDefault(), "%.1f °C", it) }
        ?: "-- °C"
    val batteryText = latestData
        ?.batteryVoltage
        ?.takeIf { it.isFinite() }
        ?.let(::voltageToPotchBatteryPercent)
        ?.let { "$it%" }
        ?: "--%"

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
        ) {
            Spacer(Modifier.height(32.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "팟치",
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = 20.sp,
                        color = White
                    )
                )
                if (bleState.isNotificationReady) PotchLinkSignalIndicator(connectedRssiDbm)
            }

            Spacer(Modifier.height(24.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically
            ) {
                PotchShortcutButton("로그파일 목록", Modifier.weight(1f)) { showLogFiles = true }
                PotchShortcutButton("업데이트 하러가기", Modifier.weight(1f)) { }
            }

            Spacer(Modifier.height(12.dp))
            PotchShortcutButton("androidAIC 로그", Modifier.fillMaxWidth()) { showAicLogs = true }
            Spacer(Modifier.height(24.dp))

            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    PotchStatusCard(
                        modifier = Modifier.weight(1f),
                        iconRes = AppIcons.PotchHeartBeat,
                        label = "심박수",
                        value = heartRateText
                    )
                    PotchStatusCard(
                        modifier = Modifier.weight(1f),
                        iconRes = AppIcons.PotchTemp,
                        label = "체온",
                        value = temperatureText
                    )
                    PotchStatusCard(
                        modifier = Modifier.weight(1f),
                        iconRes = AppIcons.PotchBattery,
                        label = "배터리",
                        value = batteryText
                    )
                }
            }

            if (canShowWaveforms) {
                Spacer(Modifier.height(24.dp))
                PotchLiveWaveformSection(processorState.v640LiveWaveforms)
            }
        }
        Spacer(Modifier.height(12.dp))

        if (canShowUnpair) {
            val unpairEnabled = !sensingState.hasAlarmRecording && unpairState == PotchUnpairState.IDLE
            Column(
                modifier = Modifier.align(Alignment.CenterHorizontally),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                IconButton(
                    onClick = { unpairAddress = bleState.deviceAddress },
                    enabled = unpairEnabled,
                    modifier = Modifier
                        .size(48.dp)
                        .background(White.copy(alpha = 0.12f), CircleShape)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.LinkOff,
                        contentDescription = "연동 해제",
                        tint = if (unpairEnabled) White else White.copy(alpha = 0.4f)
                    )
                }
                Text(
                    text = if (unpairState == PotchUnpairState.IN_PROGRESS) "연동 해제 중" else "연동 해제",
                    color = White.copy(alpha = if (unpairEnabled) 0.9f else 0.55f),
                    style = MaterialTheme.typography.labelSmall
                )
            }
            Spacer(Modifier.height(10.dp))
        }

        val canChangeConnection = unpairState != PotchUnpairState.IN_PROGRESS &&
            (sensingState.isAdditional || !sensingState.hasAlarmRecording ||
                (!isPotchConnected && !bleState.isReconnecting))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(60.dp)
                .clip(RoundedCornerShape(30.dp))
                .background(SkyBlue)
                .clickable(enabled = canChangeConnection) {
                    if (isPotchConnected || bleState.isReconnecting) {
                        potchViewModel.disconnect()
                    } else {
                        showConnectionSheet = true
                        selectedAddress = null
                        displayedDevices = emptyList()
                        permissionDenied = false

                        val missingPermissions = requiredPotchPermissions().filter { permission ->
                            ContextCompat.checkSelfPermission(context, permission) !=
                                    PackageManager.PERMISSION_GRANTED
                        }
                        if (missingPermissions.isEmpty()) {
                            potchViewModel.startDeviceDiscovery()
                        } else {
                            permissionLauncher.launch(missingPermissions.toTypedArray())
                        }
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = when {
                    sensingState.isAdditional -> "지금 저장하고 종료"
                    sensingState.hasAlarmRecording && isPotchConnected -> "데이터 수신 중"
                    sensingState.hasAlarmRecording && bleState.isReconnecting -> "자동 재연결 대기 중"
                    bleState.isReconnecting -> "재연결 취소"
                    isPotchConnected -> "연결 해제"
                    else -> "연결하기"
                },
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontSize = 16.sp,
                    color = Key
                )
            )
        }

        Spacer(Modifier.height(20.dp))
    }

    if (showLogFiles) {
        PotchLogFilesDialog(potchViewModel) { showLogFiles = false }
    }
    if (showAicLogs) {
        Dialog(
            onDismissRequest = { showAicLogs = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
                    .background(Color(0xFF151E2C), RoundedCornerShape(20.dp))
                    .padding(16.dp)
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("androidAIC 로그", Modifier.weight(1f), color = Color.White, fontSize = 18.sp)
                    TextButton(onClick = { showAicLogs = false }) {
                        Text("닫기", color = Color(0xFF90C9FF))
                    }
                }
                Column(
                    modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    AicLogSection()
                }
            }
        }
    }

    unpairAddress?.let { address ->
        AlertDialog(
            onDismissRequest = { unpairAddress = null },
            title = { Text("팟치 연동 해제") },
            text = {
                Text("팟치의 페어링 정보와 앱에 저장된 기기 등록을 지웁니다. 다시 사용하려면 팟치를 새로 등록해 주세요.")
            },
            confirmButton = {
                TextButton(onClick = {
                    unpairAddress = null
                    potchViewModel.unpairPotch(address)
                }) {
                    Text("연동 해제", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { unpairAddress = null }) { Text("취소") }
            }
        )
    }

    val unpairMessage = when (unpairState) {
        PotchUnpairState.COMPLETE ->
            "팟치에 초기화 명령을 보내고 앱의 기기 등록을 지웠습니다. Android Bluetooth 목록에 팟치가 남아 있으면 기기 삭제를 선택해 주세요."
        PotchUnpairState.UNCONFIRMED ->
            "앱의 기기 등록을 지웠습니다. 팟치의 보라색 LED가 빠르게 깜박였다면 페어링 초기화가 완료된 것입니다. Android Bluetooth 목록에 팟치가 남아 있으면 기기 삭제를 선택해 주세요."
        PotchUnpairState.FAILED ->
            "팟치에 연동 해제 명령을 보내는 중 오류가 발생했습니다. 연결을 확인한 뒤 다시 시도해 주세요."
        PotchUnpairState.UNAVAILABLE ->
            "등록된 팟치가 연결되어 있고 수면 기록이 끝난 상태에서 연동을 해제할 수 있습니다."
        else -> null
    }
    if (unpairMessage != null) {
        val registrationCleared = unpairState == PotchUnpairState.COMPLETE ||
            unpairState == PotchUnpairState.UNCONFIRMED
        AlertDialog(
            onDismissRequest = potchViewModel::dismissUnpairResult,
            title = { Text("팟치 연동 해제") },
            text = { Text(unpairMessage) },
            confirmButton = {
                TextButton(onClick = potchViewModel::dismissUnpairResult) { Text("확인") }
            },
            dismissButton = if (registrationCleared) {
                {
                    TextButton(onClick = {
                        potchViewModel.dismissUnpairResult()
                        context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                    }) { Text("Bluetooth 설정") }
                }
            } else null
        )
    }

    if (showConnectionSheet) {
        val selectionStatus = when {
            selectedAddress == null -> null
            registration != null -> PotchSelectionStatus.APPROVING
            bleState.isNotificationReady -> PotchSelectionStatus.COMPLETED
            bleState.lastError != null && !bleState.isConnecting && !bleState.isReconnecting ->
                PotchSelectionStatus.FAILED
            else -> PotchSelectionStatus.CONNECTING
        }

        fun cancelConnectionAttempt() {
            showConnectionSheet = false
            if (potchViewModel.cancelPotchRegistration()) {
                selectedAddress = null
                displayedDevices = emptyList()
                return
            }
            if (bleState.isNotificationReady) {
                selectedAddress = null
                displayedDevices = emptyList()
                return
            }

            if (selectedAddress != null || bleState.isConnecting ||
                bleState.isConnected || bleState.isReconnecting
            ) {
                potchViewModel.disconnect()
            } else {
                potchViewModel.cancelDeviceDiscovery()
            }
        }

        PotchConnectionSheet(
            devices = displayedDevices,
            selectedAddress = selectedAddress,
            status = selectionStatus,
            isSearchFailed = permissionDenied ||
                    (bleState.lastError != null && !bleState.isScanning),
            onSelect = { address ->
                selectedAddress = address
                potchViewModel.beginPotchRegistration(address, activity)
            },
            onComplete = {
                showConnectionSheet = false
                selectedAddress = null
                displayedDevices = emptyList()
            },
            onDismiss = ::cancelConnectionAttempt
        )
    }
}

@Composable
private fun PotchLinkSignalIndicator(rssiDbm: Int?) {
    val (label, color) = when {
        rssiDbm == null -> "감도 측정 중" to Color(0xFF94A3B8)
        rssiDbm >= -60 -> "감도 좋음" to Color(0xFF54E2A0)
        rssiDbm >= -80 -> "감도 보통" to Color(0xFFFFD166)
        else -> "감도 나쁨" to Color(0xFFFF7777)
    }
    Row(
        modifier = Modifier
            .background(color.copy(alpha = 0.12f), CircleShape)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(6.dp).background(color, CircleShape))
        Text(
            text = if (rssiDbm == null) label else "$label · $rssiDbm dBm",
            color = color,
            style = MaterialTheme.typography.labelSmall
        )
    }
}

@Composable
private fun PotchLiveWaveformSection(waveforms: V640LiveWaveforms) {
    val electricalStatus = if (waveforms.leadOff) "전극 접촉을 확인해 주세요" else "신호 수집 대기 중"
    val respirationStatus = if (waveforms.respirationSaturated) "임피던스 호흡 입력 포화" else electricalStatus
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("실시간 파형", color = White, style = MaterialTheme.typography.titleMedium)
        PotchWaveformCard("Green PPG 원본", waveforms.greenRaw, V640LiveWaveforms.GREEN_RATE_HZ)
        PotchWaveformCard("Green PPG 심박 · 전처리", waveforms.greenHeart, V640LiveWaveforms.GREEN_RATE_HZ)
        PotchWaveformCard("Green PPG 호흡 · 전처리", waveforms.greenRespiration,
            V640LiveWaveforms.GREEN_RESPIRATION_RATE_HZ)
        PotchWaveformCard("ECG 심박 · 전처리", waveforms.electrical.ecg,
            V640Waveforms.ECG_RATE_HZ, electricalStatus)
        PotchWaveformCard("ECG 호흡 · 전처리", waveforms.electrical.respiration,
            V640Waveforms.RESPIRATION_RATE_HZ, respirationStatus)
        Spacer(Modifier.height(2.dp))
    }
}

@Composable
private fun PotchWaveformCard(
    title: String,
    samples: List<Double>,
    sampleRate: Int,
    emptyMessage: String = "신호 수집 대기 중"
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, color = White, style = MaterialTheme.typography.titleSmall)
        if (samples.size < 2) {
            Text(emptyMessage, color = White.copy(alpha = 0.68f), style = MaterialTheme.typography.bodySmall)
        } else {
            Text(
                "최근 %.1f초 · %d Hz".format(samples.size.toDouble() / sampleRate, sampleRate),
                color = White.copy(alpha = 0.68f),
                style = MaterialTheme.typography.bodySmall
            )
            SignalCanvas(
                samples = samples,
                detected = emptyList(),
                accepted = emptyList(),
                rejected = emptyList(),
                modifier = Modifier.fillMaxWidth().height(132.dp)
            )
        }
    }
}

@Composable
private fun PotchStatusCard(
    @DrawableRes iconRes: Int,
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .height(132.dp)
            .neumorphicBackground(
                highlightColor = Color(0xFFB9C8DF).copy(alpha = 0.1f)
            )
            .innerShadow(
                shape = RoundedCornerShape(30.dp),
                shadow = Shadow(
                    radius = 25.dp,
                    spread = (-12).dp,
                    color = Color(0xFF030E1E).copy(alpha = 0.8f),
                    offset = DpOffset(x = 5.dp, y = 6.dp)
                )
            ),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = label,
                tint = Color.Unspecified
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 12.sp,
                    color = White
                )
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 14.sp,
                    color = SkyBlue
                )
            )
        }
    }
}

@Composable
private fun PotchShortcutButton(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(30.dp)
    Row(
        modifier = modifier
            .heightIn(min = 48.dp)
            .neumorphicBackground(highlightColor = Color(0xFFB9C8DF).copy(alpha = 0.1f))
            .innerShadow(
                shape = shape,
                shadow = Shadow(
                    radius = 25.dp,
                    spread = (-12).dp,
                    color = Color(0xFF030E1E).copy(alpha = 0.8f),
                    offset = DpOffset(x = 5.dp, y = 6.dp)
                )
            )
            .clip(shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, fontSize = 14.sp, color = White)
        Icon(
            painter = painterResource(AppIcons.HomeArrowRight),
            contentDescription = null,
            modifier = Modifier.size(12.dp),
            tint = White
        )
    }
}

private enum class PotchSelectionStatus {
    APPROVING,
    CONNECTING,
    COMPLETED,
    FAILED
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PotchConnectionSheet(
    devices: List<DiscoveredPotch>,
    selectedAddress: String?,
    status: PotchSelectionStatus?,
    isSearchFailed: Boolean,
    onSelect: (String) -> Unit,
    onComplete: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val connectionCompleted = status == PotchSelectionStatus.COMPLETED
    val selectionLocked = status != null

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Color(0xFF07111E),
        scrimColor = Color.Black.copy(alpha = 0.6f),
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        contentWindowInsets = { WindowInsets(0, 0, 0, 100) }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.62f)
                .padding(horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "팟치 선택",
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = 16.sp,
                        color = White
                    )
                )

                status?.let {
                    Text(
                        text = when (it) {
                            PotchSelectionStatus.APPROVING -> "Android 승인 중"
                            PotchSelectionStatus.CONNECTING -> "연결 중..."
                            PotchSelectionStatus.COMPLETED -> "연결 완료!"
                            PotchSelectionStatus.FAILED -> "연결 실패"
                        },
                        modifier = Modifier.align(Alignment.CenterEnd),
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontSize = 11.sp,
                            color = when (it) {
                                PotchSelectionStatus.COMPLETED -> SkyBlue
                                PotchSelectionStatus.FAILED -> Color(0xFFE05A5A)
                                PotchSelectionStatus.APPROVING, PotchSelectionStatus.CONNECTING -> White
                            }
                        )
                    )
                }
            }

            Spacer(Modifier.height(28.dp))

            when {
                devices.isNotEmpty() -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 250.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        items(devices, key = { it.address }) { device ->
                            val isSelected = device.address == selectedAddress
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(
                                        if (isSelected) Color(0xFF9CB4BE).copy(alpha = 0.45f)
                                        else Color.Transparent
                                    )
                                    .clickable(enabled = !selectionLocked) {
                                        onSelect(device.address)
                                    }
                                    .padding(horizontal = 6.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = device.name,
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontSize = 13.sp,
                                        color = White
                                    )
                                )
                                Text(
                                    text = device.address.toPotchUniqueNumber(),
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontSize = 11.sp,
                                        color = White.copy(alpha = 0.75f)
                                    )
                                )
                            }
                            HorizontalDivider(color = White.copy(alpha = 0.04f))
                        }
                    }
                }

                isSearchFailed -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "연결 실패",
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = 14.sp,
                                color = Color(0xFFE05A5A)
                            )
                        )
                    }
                }

                else -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "기기를 찾는 중...",
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = 14.sp,
                                color = White
                            )
                        )
                    }
                }
            }

            Spacer(Modifier.weight(1f))

            Button(
                onClick = onComplete,
                enabled = connectionCompleted,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = RoundedCornerShape(26.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = SkyBlue,
                    contentColor = Key,
                    disabledContainerColor = Color(0xFF91AAB5),
                    disabledContentColor = Key.copy(alpha = 0.7f)
                )
            ) {
                Text(
                    text = "완료",
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp)
                )
            }

            Spacer(Modifier.height(20.dp))
        }
    }
}

private fun String.toPotchUniqueNumber(): String =
    replace(":", "").takeLast(8).uppercase(Locale.getDefault())

private fun requiredPotchPermissions(): Array<String> = buildList {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        add(Manifest.permission.BLUETOOTH_SCAN)
        add(Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        add(Manifest.permission.ACCESS_FINE_LOCATION)
    }
}.toTypedArray()

private fun voltageToPotchBatteryPercent(voltage: Double): Int =
    (((voltage - 3.2) / (4.2 - 3.2)) * 100.0).roundToInt().coerceIn(0, 100)
