package com.leejang.sleeptandard.Potch

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Potch BLE 연결 상태를 UI에 전달하기 위한 상태 데이터 클래스.
 *
 * Compose 화면에서는 이 값을 collectAsState()로 관찰해서
 * "스캔 중", "연결됨", "오류 메시지", "MTU 값" 등을 표시할 수 있다.
 */
data class DiscoveredPotch(
    val address: String,
    val name: String,
    val rssi: Int
)

data class PotchBleState(
    // 현재 BLE 스캔을 진행 중인지 여부
    val isScanning: Boolean = false,

    // Potch 기기와 GATT 연결이 완료되었는지 여부
    val isConnected: Boolean = false,

    // 스캔으로 기기를 찾은 뒤 GATT 연결 결과를 기다리는 중인지 여부
    val isConnecting: Boolean = false,

    val isReconnecting: Boolean = false,

    // 연결된 BLE 기기의 이름
    val deviceName: String? = null,

    // 현재 연결을 시도하거나 연결된 기기의 BLE 주소
    val deviceAddress: String? = null,

    // 홈 화면에서 최초 등록을 위해 사용자가 기기를 선택해야 하는 상태
    val isDeviceSelectionRequired: Boolean = false,
    val discoveredDevices: List<DiscoveredPotch> = emptyList(),

    // 스마트폰 블루투스가 켜져 있는지 여부
    val bluetoothEnabled: Boolean = false,

    // 현재 BLE 통신에서 사용 중인 MTU 크기
    // 기본값은 Android BLE 기본 MTU인 23
    val mtu: Int = 23,

    // ble.c 펌웨어가 peripheral-initiated L2 보안을 요청하므로 bond 상태를 UI/로그에 노출한다.
    val bondState: Int = BluetoothDevice.BOND_NONE,

    // 일반 CCCD write까지 성공하여 실제 센서 notify를 받을 준비가 끝났는지 여부.
    val isNotificationReady: Boolean = false,

    // 연결 협상 후 선택된 PHY. Android 8.0 미만 또는 미보고 상태면 null.
    val txPhy: Int? = null,
    val rxPhy: Int? = null,

    // 최신 펌웨어의 rx_write_cb는 0x01을 수신해도 LED/Vibe를 실행하지 않는다.
    val supportsLedTrigger: Boolean = false,

    // 마지막으로 발생한 오류 메시지
    val lastError: String? = null,

    // BLE 동작 상황을 표시하기 위한 마지막 로그 메시지
    val lastLog: String = "BLE idle",

    // 마지막으로 저장된 로그 파일 경로
    val lastSavedLogPath: String? = null,

    // 발견된 Data Characteristic의 Write 지원 여부
    val supportsWrite: Boolean = false,
    val supportsWriteWithoutResponse: Boolean = false,
    val v640SensorMode: PotchV640SensorMode? = null
)

/**
 * Potch 전용 BLE 통신을 담당하는 클래스.
 *
 * 주요 역할:
 * 1. Potch 기기 스캔
 * 2. Potch 기기 연결
 * 3. Service / Characteristic 탐색
 * 4. Notify 구독
 * 5. 수신된 ByteArray 데이터를 PotchDataProcessor로 전달
 */
class PotchBleManager(
    context: Context,

    // BLE characteristic으로 들어온 raw byte 데이터를 실제 센서 데이터로 파싱하는 클래스
    private val dataProcessor: PotchDataProcessor,
    private val dataLogger: PotchDataLogger,
    private val onConnectionSessionEnded: () -> Unit = {},
    private val mayReconnect: () -> Boolean = { true },
    private val onConnectedRssi: (Int?) -> Unit = {}
) {
    private val TAG = "PotchBleManager"

    companion object {
        /**
         * Potch 펌웨어에 정의된 BLE Service UUID.
         *
         * Android 앱은 연결 후 이 UUID를 가진 Service를 찾아야 한다.
         */
        val SERVICE_UUID: UUID =
            UUID.fromString("12345678-1234-5678-1234-56789abcdef0")

        /**
         * Potch 펌웨어에 정의된 BLE Characteristic UUID.
         *
         * 실제 센서 데이터가 notify로 들어오는 통로다.
         */
        val CHAR_UUID: UUID =
            UUID.fromString("12345678-1234-5678-1234-56789abcdef1")

        /**
         * CCCD(Client Characteristic Configuration Descriptor) UUID.
         *
         * BLE에서 notify/indicate를 활성화할 때 거의 고정적으로 사용하는 descriptor.
         * 이 descriptor에 ENABLE_NOTIFICATION_VALUE를 써야 실제 알림 수신이 시작된다.
         */
        private val CCCD_UUID: UUID =
            UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

        /**
         * 찾고 싶은 BLE 기기의 이름.
         *
         * 스캔 결과에서 device name 또는 advertised name에 "Potch"가 포함되어 있으면
         * 타겟 기기로 판단한다.
         */
        private const val TARGET_NAME = "Potch"
        /**
         * 요청할 MTU 크기.
         *
         * Potch510은 142 bytes notification을 보내므로 Android 기본 MTU 23으로는 부족하다.
         * ATT notification payload는 MTU-3이므로 최소 MTU 145가 필요하다.
         * 최신 펌웨어의 확장 여유까지 고려해 247을 요청한다.
         */
        // 142B notification에는 최소 MTU 145가 필요하다.
        // 펌웨어가 향후 204B notification까지 고려하므로 Android에서는 247을 요청한다.
        private const val TARGET_MTU = 247
        private const val MIN_REQUIRED_MTU = 145
        private const val SCAN_TIMEOUT_MS = 15_000L
        private const val DIRECT_CONNECTION_TIMEOUT_MS = 15_000L
        private const val GATT_SETUP_TIMEOUT_MS = 15_000L
        private const val MAX_GATT_SETUP_ATTEMPTS = 3
        private const val BOND_TIMEOUT_MS = 60_000L
        private const val NOTIFICATION_RETRY_DELAY_MS = 350L
        private const val MODE_COMMAND_RETRY_DELAY_MS = 500L
        private const val MAX_MODE_COMMAND_ATTEMPTS = 3
        private const val RSSI_READ_TIMEOUT_MS = 3_000L
        internal const val COMPANION_RECONNECT_WAIT_MS = 3 * 60_000L
        private const val RECOVERY_SCAN_TIMEOUT_MS = 6_000L
        private const val FACTORY_UNPAIR_OPCODE = 0xFF
        private const val UNPAIR_WRITE_TIMEOUT_MS = 3_000L
        private const val UNPAIR_DISCONNECT_DELAY_MS = 150L
    }

    // 메인 스레드에서 스캔과 연결 준비 타임아웃을 관리한다.
    private val reconnectHandler = Handler(Looper.getMainLooper())
    private val gattControlHandler = Handler(Looper.getMainLooper())
    private var rssiReadStartedAt: Long? = null
    private data class RssiSample(val dbm: Int, val atMillis: Long, val elapsedMillis: Long)
    private var lastRssiSample: RssiSample? = null
    @Volatile private var lastNotificationElapsedMillis: Long? = null
    private data class GattLog(val flow: String, val id: String = newPotchConnectionId())
    private class NotificationLog(val gatt: GattLog, val subscribedAt: Long) {
        val first = AtomicBoolean()
        val firstActive = AtomicBoolean()
        @Volatile var lastActiveAt = subscribedAt
        var activeRetryCount = 0
        var lastActiveRetryAt = subscribedAt
    }
    private var gattLog: GattLog? = null
    @Volatile private var notificationLog: NotificationLog? = null
    private var targetV640Mode = PotchV640SensorMode.READY_IDLE
    private var commandWriteInFlight = false
    private var pendingV640Command: PotchV640ModeCommand? = null
    private var modeCommandFailures = 0
    private val retryV640ModeCommand = Runnable { syncV640SensorMode() }
    private class UnpairRequest(val onResult: (PotchUnpairState) -> Unit) {
        var write: PotchUnpairWrite? = null
    }
    private var unpairRequest: UnpairRequest? = null
    private val unpairTimeout = Runnable {
        val request = unpairRequest ?: return@Runnable
        finishUnpair(request.write?.resultOnTimeout ?: PotchUnpairState.FAILED)
    }
    private val unpairGracePeriod = Runnable {
        val write = unpairRequest?.write ?: return@Runnable
        finishUnpair(write.resultOnDisconnect)
    }

    // 사용자가 직접 연결 해제를 눌렀는지 구분하는 플래그
    private var manualDisconnect = false

    private var isAutoConnectGatt = false
    private var autoConnectWaitStartedAt: Long? = null
    private var lastCompanionRegistrationAt: Long? = null
    private var registeredTargetAddress: String? = null
    private var gattSetupFailures = 0

    /**
     * Activity context 대신 applicationContext를 저장한다.
     *
     * BLE 연결은 화면 수명보다 오래 유지될 수 있으므로,
     * Activity context를 잡고 있으면 메모리 누수 위험이 있다.
     */
    private val appContext = context.applicationContext
    private val connectionLog = PotchDebugLog(appContext)
    private val sessionEvents = PotchSessionEvents(appContext)

    private fun logGattEvent(event: String, message: String, trace: GattLog? = gattLog) =
        connectionLog.connectionEvent(event, message, flow = trace?.flow, gatt = trace?.id)

    private var notificationSetup: PotchNotificationSetup? = null
    private var setupTimeout: Runnable? = null

    private var bondReceiverRegistered = false

    /**
     * ble.c 펌웨어가 peripheral 쪽에서 BT_SECURITY_L2를 요청하므로
     * GATT 탐색은 바로 진행하고, 진행 중인 본딩이 끝난 뒤 CCCD를 쓴다.
     */
    private val bondStateReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return

            val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            } ?: return

            val activeDevice = gatt?.device ?: targetDevice ?: return
            if (device.address != activeDevice.address) return
            val connection = gatt

            val newBondState = intent.getIntExtra(
                BluetoothDevice.EXTRA_BOND_STATE,
                BluetoothDevice.BOND_NONE
            )
            val previousBondState = intent.getIntExtra(
                BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE,
                BluetoothDevice.BOND_NONE
            )

            _state.update {
                it.copy(
                    bondState = newBondState,
                    lastLog = "Bond state changed: ${bondStateLabel(previousBondState)} -> ${bondStateLabel(newBondState)}"
                )
            }

            dataLogger.logConnectionEvent(
                event = "bond_state_changed",
                message = "device=${getDeviceName(device) ?: TARGET_NAME}, " +
                        "previous=${bondStateLabel(previousBondState)}, " +
                        "current=${bondStateLabel(newBondState)}"
            )

            when (newBondState) {
                BluetoothDevice.BOND_BONDED -> {
                    dataLogger.logConnectionEvent(
                        event = "bond_completed",
                        message = "Peripheral-initiated L2 pairing/bonding completed"
                    )
                    if (connection != null && _state.value.isConnected && !_state.value.isNotificationReady) {
                        armSetupTimeout(connection, GATT_SETUP_TIMEOUT_MS)
                        subscribeWhenReady(connection, isBonding = false)
                    }
                }

                BluetoothDevice.BOND_BONDING -> {
                    if (connection != null && _state.value.isConnected && !_state.value.isNotificationReady) {
                        armSetupTimeout(connection, BOND_TIMEOUT_MS)
                    }
                }

                BluetoothDevice.BOND_NONE -> {
                    if (previousBondState == BluetoothDevice.BOND_BONDING) {
                        val msg = "팟치 페어링이 취소되었거나 실패했습니다."
                        dataLogger.logConnectionEvent("bond_failed_or_canceled", msg)
                        if (connection != null && !_state.value.isNotificationReady) {
                            failGattSetup(connection, msg, retry = false)
                        } else {
                            _state.update { it.copy(lastError = msg, lastLog = msg) }
                        }
                    }
                }
            }
        }
    }

    init {
        registerBondStateReceiver()
    }

    /**
     * Android 시스템의 BluetoothManager.
     *
     * BluetoothAdapter를 얻기 위한 진입점이다.
     */
    private val bluetoothManager: BluetoothManager? =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager

    /**
     * 스마트폰의 BluetoothAdapter.
     *
     * 블루투스가 지원되는지, 켜져 있는지 확인하고
     * BLE scanner를 얻기 위해 사용한다.
     */
    private val bluetoothAdapter: BluetoothAdapter?
        get() = bluetoothManager?.adapter

    /**
     * BLE 스캔을 실행하는 객체.
     *
     * bluetoothAdapter가 null이거나 블루투스가 꺼져 있으면 scanner도 사용할 수 없다.
     */
    private val scanner
        get() = bluetoothAdapter?.bluetoothLeScanner

    /**
     * 현재 연결 중인 BluetoothGatt 객체.
     *
     * BLE 연결 이후 Service 탐색, Characteristic 구독,
     * 연결 해제 등에 사용된다.
     */
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var v640DeviceAddress: String? = null
    internal val hasConnectionAttempt: Boolean get() = gatt != null
    internal val reconnectWaitStartedAt: Long?
        get() = autoConnectWaitStartedAt.takeIf {
            gatt != null && isAutoConnectGatt && _state.value.isReconnecting && !_state.value.isConnected
        }

    /**
     * 스캔으로 발견한 Potch 기기.
     *
     * connect()를 호출할 때 이 기기에 연결한다.
     */
    private var targetDevice: BluetoothDevice? = null

    private val discoveredDeviceObjects = linkedMapOf<String, BluetoothDevice>()
    private var isSelectionScan = false
    internal var isWaitingForCompanionApproval = false
        private set

    /**
     * notify를 구독할 Characteristic.
     *
     * Service 탐색 후 CHAR_UUID에 해당하는 characteristic을 저장한다.
     */
    private var notifyCharacteristic: BluetoothGattCharacteristic? = null

    /**
     * 내부에서 변경 가능한 BLE 상태.
     *
     * UI에는 아래의 state만 공개하고,
     * 이 _state는 PotchBleManager 내부에서만 수정한다.
     */
    private val _state = MutableStateFlow(PotchBleState())

    /**
     * UI에서 관찰할 BLE 상태.
     *
     * Compose 화면에서 collectAsState()로 받아서 사용할 수 있다.
     */
    val state: StateFlow<PotchBleState> = _state

    /**
     * BLE 스캔 결과를 처리하는 콜백.
     *
     * startScan()을 호출하면 Android 시스템이 주변 BLE 기기를 찾고,
     * 발견된 기기마다 onScanResult()가 호출된다.
     */
    private val scanCallback: ScanCallback = object : ScanCallback() {

        /**
         * BLE 기기가 하나 발견될 때마다 호출된다.
         */
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (manualDisconnect || !_state.value.isScanning) return
            // 발견된 BLE 기기 객체
            val device = result.device

            // 광고 패킷에 포함된 기기 이름
            val advertisedName = result.scanRecord?.deviceName

            // BluetoothDevice에서 얻는 기기 이름
            // 권한이 없으면 SecurityException이 날 수 있어서 try-catch 처리
            val deviceName = try {
                device.name
            } catch (_: SecurityException) {
                null
            }

            // device.name이 있으면 우선 사용하고,
            // 없으면 advertisement name,
            // 그것도 없으면 "Unknown"으로 처리한다.
            val name = deviceName ?: advertisedName ?: "Unknown"
            val v640Name = listOf(advertisedName, deviceName).firstOrNull(PotchV640Packet::matchesDeviceName)

            val advertisedServices = result.scanRecord?.serviceUuids.orEmpty()
            val hasTargetService = advertisedServices.any { it.uuid == SERVICE_UUID }
            val nameMatches = name.contains(TARGET_NAME, ignoreCase = true)

            Log.d(
                TAG,
                "Scan result: name=$name, targetService=$hasTargetService, rssi=${result.rssi}"
            )

            // 최신 펌웨어는 Service UUID를 광고하고, 일부 빌드는 기기 이름을 Scan Response에 둔다.
            // 따라서 UUID를 1순위로 사용하고 이름은 구형/캐시 호환 fallback으로만 사용한다.
            if (hasTargetService || nameMatches) {
                if (v640Name != null) v640DeviceAddress = device.address
                if (isSelectionScan) {
                    val address = device.address
                    discoveredDeviceObjects[address] = device

                    val updatedDevice = DiscoveredPotch(
                        address = address,
                        name = v640Name ?: name,
                        rssi = result.rssi
                    )
                    _state.update { current ->
                        val updatedList = current.discoveredDevices
                            .filterNot { it.address == address }
                            .plus(updatedDevice)
                            .sortedByDescending { it.rssi }
                        current.copy(discoveredDevices = updatedList)
                    }
                    return
                }

                val foundMsg = "Found target peripheral: name=$name, rssi=${result.rssi}"

                log(foundMsg)

                dataLogger.logConnectionEvent(
                    event = "device_found",
                    message = foundMsg
                )

                targetDevice = device
                stopScan()
                connect(device)
            }
        }

        /**
         * BLE 스캔 자체가 실패했을 때 호출된다.
         */
        override fun onScanFailed(errorCode: Int) {
            if (manualDisconnect || !_state.value.isScanning) return
            reconnectHandler.removeCallbacks(scanTimeoutRunnable)
            val message = "Scan failed: $errorCode"
            finishBleLogging(message)
            _state.update {
                it.copy(
                    isScanning = false,
                    isConnecting = false,
                    isReconnecting = false,
                    lastError = message,
                    lastLog = message
                )
            }
        }
    }

    private val scanTimeoutRunnable: Runnable = Runnable {
        if (!_state.value.isScanning) return@Runnable

        if (hasBlePermissions()) {
            scanner?.stopScan(scanCallback)
        }

        val message = "Potch를 찾지 못했습니다. 다시 시도해 주세요."
        dataLogger.logConnectionEvent(
            event = "scan_timeout",
            message = "BLE scan timed out after ${SCAN_TIMEOUT_MS}ms"
        )
        finishBleLogging("BLE scan timed out after ${SCAN_TIMEOUT_MS}ms")
        _state.update {
            it.copy(
                isScanning = false,
                isConnecting = false,
                isReconnecting = false,
                lastError = message,
                lastLog = message
            )
        }
    }

    /**
     * GATT 연결 이후 발생하는 이벤트들을 처리하는 콜백.
     *
     * 연결 성공/실패, MTU 변경, 서비스 발견,
     * characteristic notify 수신 등을 담당한다.
     */
    private fun onActiveGatt(connection: BluetoothGatt, action: () -> Unit) {
        // Bond broadcasts, setup callbacks and UI actions update the same link on the main thread.
        gattControlHandler.post {
            if (gatt === connection && !manualDisconnect) action()
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) = onActiveGatt(gatt) {
            if (rssiReadStartedAt == null) return@onActiveGatt
            rssiReadStartedAt = null
            val validRssi = rssi.takeIf { status == BluetoothGatt.GATT_SUCCESS && it in -127..20 }
            if (validRssi != null) {
                lastRssiSample = RssiSample(validRssi, System.currentTimeMillis(), SystemClock.elapsedRealtime())
            }
            onConnectedRssi(validRssi)
        }

        /**
         * BLE 기기와의 연결 상태가 바뀔 때 호출된다.
         *
         * 예:
         * - 연결 성공
         * - 연결 해제
         * - 연결 오류
         */
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(
            gatt: BluetoothGatt,
            status: Int,
            newState: Int
        ) = onActiveGatt(gatt) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                val reason = "Potch GATT disconnected: status=$status, state=$newState, autoConnect=$isAutoConnectGatt"
                logGattEvent("disconnected", "$reason, ${linkDiagnostics()}")
                val previous = _state.value
                sessionEvents.linkChanged(previous.isConnected, previous.copy(isConnected = false, lastError = reason), lastRssiSample?.dbm)
                val registrationFailed = isAutoConnectGatt && !_state.value.isConnected &&
                    status == BluetoothGatt.GATT_FAILURE
                // Android keeps an autoConnect client registered across ordinary link loss.
                val keepAutoConnect = isAutoConnectGatt && newState == BluetoothProfile.STATE_DISCONNECTED &&
                    !registrationFailed
                recoverConnection(reason, keepAutoConnect, retry = !registrationFailed)
                return@onActiveGatt
            }
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    if (notificationSetup != null) return@onActiveGatt
                    val wasConnected = _state.value.isConnected
                    autoConnectWaitStartedAt = null
                    lastCompanionRegistrationAt = null
                    // 새 GATT 연결(최초 연결/재연결)마다 분석 session을 완전히 초기화한다.
                    // 이전 연결의 partial frame, PPG window, HRV IBI가 새 연결과 섞이지 않게 한다.
                    dataProcessor.reset()

                    // 연결된 기기 이름을 가져온다.
                    val name = getDeviceName(gatt.device)
                    if (PotchV640Packet.matchesDeviceName(name)) v640DeviceAddress = gatt.device.address
                    val isV640 = v640DeviceAddress == gatt.device.address
                    if (isV640) dataProcessor.setV640Hardware()

                    manualDisconnect = false
                    reconnectHandler.removeCallbacksAndMessages(null)
                    notificationSetup = PotchNotificationSetup()

                    // A reconnect can open a new debug log after a prior link session was saved.
                    dataLogger.startBleLogging()
                    logGattEvent(
                        "connected",
                        "Connected to ${name ?: TARGET_NAME}, autoConnect=$isAutoConnectGatt, status=$status"
                    )

                    // UI 상태를 "연결됨"으로 갱신한다.
                    _state.update {
                        it.copy(
                            isConnected = true,
                            isConnecting = false,
                            isScanning = false,
                            isReconnecting = false,
                            deviceName = if (isV640 && !PotchV640Packet.matchesDeviceName(name)) "Potch Dev" else name,
                            deviceAddress = gatt.device.address,
                            isDeviceSelectionRequired = false,
                            discoveredDevices = emptyList(),
                            lastError = null,
                            lastLog = "Connected to ${name ?: TARGET_NAME}"
                        )
                    }

                    _state.update {
                        it.copy(
                            bondState = gatt.device.bondState,
                            isNotificationReady = false,
                            mtu = 23,
                            txPhy = null,
                            rxPhy = null
                        )
                    }

                    sessionEvents.linkChanged(wasConnected, _state.value, null)
                    beginGattSetup(gatt)
                }

            }
        }

        /**
         * requestMtu() 요청 결과가 도착했을 때 호출된다.
         *
         * 충분한 MTU를 확인한 뒤 서비스 탐색을 시작한다.
         */
        @SuppressLint("MissingPermission")
        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) = onActiveGatt(gatt) {
            if (notificationSetup?.stage != PotchNotificationSetup.Stage.MTU) return@onActiveGatt

            val msg = "MTU changed: mtu=$mtu, status=$status"

            Log.i(TAG, msg)
            dataLogger.logDebug(TAG, msg, "I")

            dataLogger.logConnectionEvent(
                event = "mtu_changed",
                message = msg
            )

            // 현재 MTU 값을 상태에 저장해서 UI에서 확인할 수 있게 한다.
            _state.update {
                it.copy(
                    mtu = mtu,
                    lastLog = msg
                )
            }

            val requiredMtu = if (v640DeviceAddress == gatt.device.address) PotchV640Packet.MIN_ACTIVE_MTU else MIN_REQUIRED_MTU
            if (status != BluetoothGatt.GATT_SUCCESS || mtu < requiredMtu) {
                val failure =
                    "Usable MTU negotiation failed: mtu=$mtu, status=$status, required>=$requiredMtu"
                dataLogger.logConnectionEvent("mtu_too_small", failure)
                failGattSetup(gatt, failure)
                return@onActiveGatt
            }

            // MTU 설정 후 Potch Service를 찾기 위해 서비스 탐색 시작
            discoverGattServices(gatt)
        }


        @SuppressLint("MissingPermission")
        override fun onPhyUpdate(
            gatt: BluetoothGatt,
            txPhy: Int,
            rxPhy: Int,
            status: Int
        ) = onActiveGatt(gatt) {
            val msg = "PHY updated: tx=${phyLabel(txPhy)}, rx=${phyLabel(rxPhy)}, status=$status"
            Log.i(TAG, msg)
            dataLogger.logConnectionEvent("phy_updated", msg)
            _state.update {
                it.copy(
                    txPhy = txPhy,
                    rxPhy = rxPhy,
                    lastLog = msg
                )
            }
        }

        /**
         * BLE 기기의 Service 탐색이 끝났을 때 호출된다.
         */
        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) = onActiveGatt(gatt) {
            if (notificationSetup?.stage != PotchNotificationSetup.Stage.DISCOVERING) return@onActiveGatt
            // 서비스 탐색 실패 처리
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.d(TAG,"onServicesDiscovered: GATT Fail")
                dataLogger.logDebug(TAG, "onServicesDiscovered: GATT Fail")
                failGattSetup(gatt, "Service discovery failed: $status")
                return@onActiveGatt
            }

            // Potch 펌웨어에 정의된 Service UUID를 찾는다.
            val service = gatt.getService(SERVICE_UUID)
            if (service == null) {
                failGattSetup(gatt, "Service not found: $SERVICE_UUID")
                return@onActiveGatt
            }

            // 해당 Service 안에서 센서 데이터 notify용 Characteristic을 찾는다.
            val characteristic = service.getCharacteristic(CHAR_UUID)
            if (characteristic == null) {
                failGattSetup(gatt, "Characteristic not found: $CHAR_UUID")
                return@onActiveGatt
            }

            val supportsNotify =
                characteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
            val supportsWrite =
                characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0
            val supportsWriteWithoutResponse =
                characteristic.properties and
                        BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0

            if (!supportsNotify) {
                failGattSetup(gatt, "Data characteristic does not support Notify: $CHAR_UUID")
                return@onActiveGatt
            }

            val propertyMsg =
                "Characteristic properties: notify=$supportsNotify, " +
                        "write=$supportsWrite, writeNoResponse=$supportsWriteWithoutResponse"
            Log.i(TAG, propertyMsg)
            dataLogger.logDebug(TAG, propertyMsg, "I")

            if (!supportsWrite || !supportsWriteWithoutResponse) {
                val mismatch =
                    "Characteristic properties differ from ble.c protocol: expected Notify + Write + WriteWithoutResponse"
                dataLogger.logConnectionEvent("characteristic_property_mismatch", mismatch)
                Log.w(TAG, mismatch)
            }

            // 나중에 명령 Write와 Notify 구독에 사용할 수 있도록 저장한다.
            notifyCharacteristic = characteristic
            _state.update {
                it.copy(
                    supportsWrite = supportsWrite,
                    supportsWriteWithoutResponse = supportsWriteWithoutResponse,
                    supportsLedTrigger = false,
                    isNotificationReady = false
                )
            }

            notificationSetup?.characteristicDiscovered()
            subscribeWhenReady(gatt)
        }

        /**
         * CCCD descriptor write 결과가 도착했을 때 호출된다.
         *
         * notify 활성화를 위해 descriptor에 값을 쓰면 이 함수가 호출된다.
         */
        @SuppressLint("MissingPermission")
        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) = onActiveGatt(gatt) {
            if (descriptor.uuid != CCCD_UUID || descriptor.characteristic.uuid != CHAR_UUID) return@onActiveGatt
            val setup = notificationSetup ?: return@onActiveGatt
            if (setup.stage != PotchNotificationSetup.Stage.WRITING) return@onActiveGatt
            if (status != BluetoothGatt.GATT_SUCCESS) {
                retryNotification(gatt, "CCCD write failed: status=$status, bond=${bondStateLabel(gatt.device.bondState)}")
                return@onActiveGatt
            }
            setup.subscribed()
            clearSetupTimeout()
            gattSetupFailures = 0

            val msg = "Subscribed to characteristic: $CHAR_UUID"
            Log.i(TAG, msg)
            notificationLog = gattLog?.let { NotificationLog(it, SystemClock.elapsedRealtime()) }
            logGattEvent("notify_subscribed", "$msg, autoConnect=$isAutoConnectGatt")
            _state.update {
                it.copy(
                    isNotificationReady = true,
                    v640SensorMode = PotchV640SensorMode.READY_IDLE.takeIf {
                        v640DeviceAddress == gatt.device.address
                    },
                    bondState = gatt.device.bondState,
                    lastError = null,
                    lastLog = msg
                )
            }
            sessionEvents.linkChanged(false, _state.value, null, bundleOnly = true)
            syncV640SensorMode()
        }

        /**
         * Android 12 이하 방식의 characteristic notify 수신 콜백.
         *
         * Android 13부터는 아래의 value 파라미터가 있는 오버로드가 권장된다.
         */
        @Deprecated("Deprecated in Android 13, kept for lower API levels")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            // 우리가 구독한 Potch characteristic에서 온 데이터인지 확인
            if (gatt === this@PotchBleManager.gatt && _state.value.isNotificationReady && characteristic.uuid == CHAR_UUID) {
                // 수신된 raw byte 데이터
                val value = characteristic.value ?: return
                recordNotification(gatt, value)

                // 실제 파싱은 PotchDataProcessor에게 맡긴다.
                dataProcessor.processIncomingData(value)
            }
        }

        /**
         * Android 13 이상 방식의 characteristic notify 수신 콜백.
         *
         * Potch 기기에서 센서 데이터가 notify로 들어올 때마다 호출된다.
         */
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            // 우리가 구독한 Potch characteristic에서 온 데이터인지 확인
            if (gatt === this@PotchBleManager.gatt && _state.value.isNotificationReady && characteristic.uuid == CHAR_UUID) {
                recordNotification(gatt, value)

                // 수신된 raw byte 데이터를 파서로 전달
                dataProcessor.processIncomingData(value)
            }
        }


        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) = onActiveGatt(gatt) {
            if (characteristic.uuid != CHAR_UUID || !commandWriteInFlight) return@onActiveGatt

            val modeCommand = pendingV640Command
            pendingV640Command = null
            commandWriteInFlight = false
            val success = status == BluetoothGatt.GATT_SUCCESS
            val unpair = unpairRequest
            val unpairWrite = unpair?.write
            if (unpairWrite != null) {
                unpairWrite.onWriteResult(success)
                dataLogger.logConnectionEvent("unpair_write_result", "status=$status")
                gattControlHandler.removeCallbacks(unpairGracePeriod)
                if (success) {
                    gattControlHandler.removeCallbacks(unpairTimeout)
                    gattControlHandler.postDelayed(unpairGracePeriod, UNPAIR_DISCONNECT_DELAY_MS)
                }
                return@onActiveGatt
            }
            val message = if (success) {
                "Potch command write completed"
            } else {
                "Potch command write failed: status=$status"
            }
            logGattEvent(
                event = if (success) {
                    "command_write_success"
                } else {
                    "command_write_failed"
                },
                message = if (modeCommand == null) message else "$message (${modeCommand.name})"
            )
            if (success) {
                if (modeCommand != null) {
                    modeCommandFailures = 0
                    if (modeCommand.resultingMode == PotchV640SensorMode.READY_IDLE) {
                        dataProcessor.clearV640LiveWaveforms()
                    }
                    _state.update { it.copy(v640SensorMode = modeCommand.resultingMode) }
                }
                log(message)
            } else {
                error(message)
                if (unpair == null && modeCommand != null &&
                    modeCommand == _state.value.v640SensorMode?.transitionTo(targetV640Mode)) {
                    scheduleV640ModeRetry()
                    return@onActiveGatt
                }
            }
            if (unpair != null) sendUnpairWhenReady() else syncV640SensorMode()
        }
    }

    /**
     * Potch 기기를 찾기 위해 BLE 스캔을 시작한다.
     *
     * 진행 순서:
     * 1. BluetoothAdapter 존재 확인
     * 2. 블루투스 ON 여부 확인
     * 3. BLE 권한 확인
     * 4. 상태 업데이트
     * 5. scanner.startScan()
     */
    @SuppressLint("MissingPermission")
    fun startScan() {
        startScanInternal(selectionRequired = false)
    }

    fun startDeviceDiscovery() {
        startScanInternal(selectionRequired = true)
    }

    private fun startScanInternal(selectionRequired: Boolean) {
        if (hasConnectionAttempt) return

        Log.d(TAG, "startScan() called")
        dataLogger.logDebug(TAG, "startScan() called")

        manualDisconnect = false
        isSelectionScan = selectionRequired
        isWaitingForCompanionApproval = false
        gattSetupFailures = 0
        discoveredDeviceObjects.clear()

        val adapter = bluetoothAdapter

        // 블루투스 기능이 없는 기기이거나 adapter를 얻지 못한 경우
        if (adapter == null) {
            error("Bluetooth adapter not available")
            finishBleLogging("Bluetooth adapter unavailable; connection stopped")
            return
        }

        // 스마트폰 블루투스가 꺼져 있는 경우
        if (!adapter.isEnabled) {
            finishBleLogging("Bluetooth is off; connection stopped")
            _state.update {
                it.copy(
                    bluetoothEnabled = false,
                    lastError = "Bluetooth is off",
                    lastLog = "Bluetooth is off"
                )
            }
            return
        }

        // Android 버전에 맞는 BLE 권한이 없는 경우
        if (!hasBlePermissions()) {
            Log.e(TAG, "startScan blocked: missing BLE permissions")
            dataLogger.logDebug(TAG, "startScan blocked: missing BLE permissions","E")
            error("Missing Bluetooth permissions")
            finishBleLogging("Missing Bluetooth permissions; connection stopped")
            return
        }

        Log.d(TAG, "BLE scan started")
        dataLogger.logDebug(TAG, "BLE scan started")

        // UI 상태를 스캔 중으로 변경
        _state.update {
            it.copy(
                bluetoothEnabled = true,
                isScanning = true,
                isConnecting = false,
                isDeviceSelectionRequired = selectionRequired,
                discoveredDevices = emptyList(),
                lastError = null,
                lastLog = "Started scanning for Potch..."
            )
        }

        // 최신 펌웨어는 기기 이름보다 Service UUID 광고를 통신 식별자로 사용한다.
        scanner?.startScan(
            listOf(
                ScanFilter.Builder()
                    .setServiceUuid(ParcelUuid(SERVICE_UUID))
                    .build()
            ),
            ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build(),
            scanCallback
        )
        reconnectHandler.removeCallbacks(scanTimeoutRunnable)
        reconnectHandler.postDelayed(scanTimeoutRunnable, SCAN_TIMEOUT_MS)
    }

    /**
     * 현재 진행 중인 BLE 스캔을 중단한다.
     */
    @SuppressLint("MissingPermission")
    fun stopScan() {
        // 권한이 없으면 stopScan 호출도 보안 예외가 날 수 있으므로 중단
        reconnectHandler.removeCallbacks(scanTimeoutRunnable)
        if (!hasBlePermissions()) return

        Log.d(TAG, "stopScan() Called.")
        dataLogger.logDebug(TAG, "stopScan() Called.")
        // 실제 스캔 중지
        scanner?.stopScan(scanCallback)

        // UI 상태를 스캔 중 아님으로 변경
        _state.update {
            it.copy(isScanning = false)
        }
    }

    /**
     * 이전에 발견해둔 targetDevice에 연결한다.
     *
     * startScan()으로 Potch를 발견하면 targetDevice가 저장된다.
     * 아직 발견된 기기가 없다면 연결할 수 없다.
     */
    @SuppressLint("MissingPermission")
    fun connect() {
        val device = targetDevice

        // 스캔으로 발견한 Potch 기기가 아직 없는 경우
        if (device == null) {
            error("No target device. Start scan first.")
            return
        }

        // 실제 연결 함수 호출
        connect(device)
    }

    internal fun pauseDiscoveryForApproval(address: String): Boolean {
        if (!isSelectionScan || hasConnectionAttempt || address !in discoveredDeviceObjects) return false
        stopScan()
        isWaitingForCompanionApproval = true
        return true
    }

    @SuppressLint("MissingPermission")
    fun selectDiscoveredDevice(address: String, flow: String? = null): Boolean {
        isWaitingForCompanionApproval = false
        gatt?.let { return it.device.address == address }
        if (!isSelectionScan) return false
        val device = discoveredDeviceObjects[address]
        if (device == null) {
            error("선택한 Potch를 더 이상 찾을 수 없습니다. 다시 검색해 주세요.")
            return false
        }

        manualDisconnect = false
        autoConnectWaitStartedAt = null
        lastCompanionRegistrationAt = null
        gattSetupFailures = 0
        if (_state.value.discoveredDevices.any { it.address == address && PotchV640Packet.matchesDeviceName(it.name) }) {
            v640DeviceAddress = address
        }
        targetDevice = device
        isSelectionScan = false
        stopScan()
        connect(device, flow = flow)
        return true
    }

    @SuppressLint("MissingPermission")
    fun connectToAddress(
        address: String,
        registeredName: String? = null,
        autoConnect: Boolean = false,
        flow: String? = null
    ): Boolean {
        if (hasConnectionAttempt) return true
        val adapter = bluetoothAdapter
        if (adapter == null) {
            error("Bluetooth adapter not available")
            return false
        }
        if (!adapter.isEnabled) {
            error("Bluetooth is off")
            return false
        }
        if (!hasBlePermissions()) {
            error("Missing Bluetooth permissions")
            return false
        }

        val device = try {
            adapter.getRemoteDevice(address)
        } catch (_: IllegalArgumentException) {
            error("저장된 Potch 식별자가 올바르지 않습니다.")
            return false
        }
        if (PotchV640Packet.matchesDeviceName(registeredName)) v640DeviceAddress = device.address

        manualDisconnect = false
        autoConnectWaitStartedAt = null
        lastCompanionRegistrationAt = null
        gattSetupFailures = 0
        isSelectionScan = false
        isWaitingForCompanionApproval = false
        stopScan()
        targetDevice = device
        registeredTargetAddress = device.address
        connect(device, autoConnect, flow)
        return true
    }

    fun cancelDeviceDiscovery() {
        isWaitingForCompanionApproval = false
        if (!isSelectionScan) return

        isSelectionScan = false
        stopScan()
        discoveredDeviceObjects.clear()
        _state.update {
            it.copy(
                isDeviceSelectionRequired = false,
                discoveredDevices = emptyList(),
                lastError = null,
                lastLog = "Potch 선택을 취소했습니다."
            )
        }
    }

    internal fun markTargetRegistered(address: String) {
        if (targetDevice?.address == address) registeredTargetAddress = address
    }

    fun reportRegisteredDeviceRemoved() {
        registeredTargetAddress = null
        _state.update {
            it.copy(lastLog = "저장된 Potch를 제거했습니다.")
        }
    }

    internal fun unpairV640(address: String, onResult: (PotchUnpairState) -> Unit) {
        val state = _state.value
        if (unpairRequest != null || !state.isNotificationReady || state.deviceAddress != address ||
            v640DeviceAddress != address || (!state.supportsWrite && !state.supportsWriteWithoutResponse)
        ) {
            onResult(PotchUnpairState.UNAVAILABLE)
            return
        }
        unpairRequest = UnpairRequest(onResult)
        gattControlHandler.postDelayed(unpairTimeout, UNPAIR_WRITE_TIMEOUT_MS)
        sendUnpairWhenReady()
    }

    private fun sendUnpairWhenReady() {
        val request = unpairRequest ?: return
        if (request.write != null || commandWriteInFlight) return
        val withoutResponse = !_state.value.supportsWrite
        if (!writeGattCommand(byteArrayOf(FACTORY_UNPAIR_OPCODE.toByte()), withoutResponse)) {
            finishUnpair(PotchUnpairState.FAILED)
            return
        }
        request.write = PotchUnpairWrite(withResponse = !withoutResponse)
        gattControlHandler.removeCallbacks(unpairTimeout)
        gattControlHandler.postDelayed(unpairTimeout, UNPAIR_WRITE_TIMEOUT_MS)
        if (withoutResponse) {
            gattControlHandler.postDelayed(unpairGracePeriod, UNPAIR_DISCONNECT_DELAY_MS)
        }
    }

    private fun finishUnpair(result: PotchUnpairState) {
        val request = unpairRequest ?: return
        unpairRequest = null
        gattControlHandler.removeCallbacks(unpairTimeout)
        gattControlHandler.removeCallbacks(unpairGracePeriod)
        dataLogger.logConnectionEvent("unpair_finished", "result=$result")
        request.onResult(result)
        if (result == PotchUnpairState.FAILED) syncV640SensorMode()
    }

    /**
     * 특정 BluetoothDevice에 GATT 연결을 시작한다.
     *
     * private 함수인 이유:
     * 외부에서는 connect()만 호출하게 하고,
     * 실제 device 객체를 이용한 연결은 내부에서만 처리하기 위함.
     */
    @SuppressLint("MissingPermission")
    private fun connect(device: BluetoothDevice, autoConnect: Boolean = false, flow: String? = null) {
        if (gatt != null) return
        // 연결에도 BLUETOOTH_CONNECT 권한이 필요하다.
        if (!hasBlePermissions()) {
            finishBleLogging("Missing Bluetooth permissions")
            return
        }

        val deviceName = getDeviceName(device) ?: TARGET_NAME
        val msg = if (autoConnect) "팟치 자동 재연결 대기 중" else "Connecting to $deviceName..."

        _state.update {
            it.copy(
                isConnected = false,
                isConnecting = !autoConnect,
                isReconnecting = autoConnect,
                deviceName = deviceName,
                deviceAddress = device.address,
                isDeviceSelectionRequired = false,
                discoveredDevices = emptyList(),
                lastError = null,
                lastLog = msg
            )
        }

        gattLog = GattLog(flow ?: newPotchConnectionId())
        logGattEvent("gatt_connect_requested", "autoConnect=$autoConnect device=$deviceName")

        // Android M 이상에서는 TRANSPORT_LE를 명시해 BLE 연결임을 알려준다.
        isAutoConnectGatt = autoConnect
        if (autoConnect && autoConnectWaitStartedAt == null) {
            autoConnectWaitStartedAt = SystemClock.elapsedRealtime()
        }
        val connection = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                device.connectGatt(appContext, autoConnect, gattCallback, BluetoothDevice.TRANSPORT_LE)
            } else {
                device.connectGatt(appContext, autoConnect, gattCallback)
            }
        } catch (error: SecurityException) {
            logGattEvent("gatt_connect_denied", error.message.orEmpty())
            null
        }
        if (connection == null) {
            logGattEvent("gatt_connect_failed", "reason=no_gatt_client")
            finishBleLogging("Android에서 팟치 연결을 시작하지 못했습니다.")
            return
        }
        gatt = connection
        logGattEvent(if (autoConnect) "auto_connect_registered" else "connecting", msg)
        if (!autoConnect) scheduleConnectionTimeout(connection)
    }

    @SuppressLint("MissingPermission")
    internal fun retryRegisteredGattAfterPresence(address: String, flow: String): Boolean {
        fun skipped(reason: String): Boolean {
            connectionLog.connectionEvent("companion_gatt_skipped", reason, flow, gattLog?.id)
            return false
        }
        val since = reconnectWaitStartedAt ?: return skipped("reason=not_waiting_for_auto_connect")
        val now = SystemClock.elapsedRealtime()
        val lastAttempt = lastCompanionRegistrationAt ?: since
        if (now - lastAttempt < COMPANION_RECONNECT_WAIT_MS) {
            return skipped("reason=wait_or_cooldown waitMs=${now - since} remainingMs=${COMPANION_RECONNECT_WAIT_MS - (now - lastAttempt)}")
        }
        if (manualDisconnect || !mayReconnect() || unpairRequest != null) return skipped("reason=recovery_not_allowed")
        if (!hasBlePermissions() || bluetoothAdapter?.isEnabled != true) return skipped("reason=bluetooth_unavailable")
        val device = targetDevice?.takeIf {
            it.address.equals(address, true) && it.address.equals(registeredTargetAddress, true)
        } ?: return skipped("reason=device_mismatch")

        lastCompanionRegistrationAt = now
        connectionLog.connectionEvent("companion_gatt_reregistered", "waitMs=${now - since}", flow, gattLog?.id)
        closeGatt()
        connect(device, autoConnect = true, flow = flow)
        return true
    }

    @SuppressLint("MissingPermission")
    internal suspend fun confirmRegisteredAdvertisement(address: String, flow: String): Boolean {
        val scannedGatt = gattLog?.id
        fun trace(result: String) = connectionLog.connectionEvent(
            "companion_recovery_scan", "result=$result", flow, scannedGatt
        )
        if (!hasBlePermissions() || !address.equals(registeredTargetAddress, true)) {
            trace("blocked")
            return false
        }
        val scanner = scanner
        if (scanner == null) {
            trace("scanner_unavailable")
            return false
        }
        var callback: ScanCallback? = null
        return try {
            val result = withTimeoutOrNull(RECOVERY_SCAN_TIMEOUT_MS) {
                suspendCancellableCoroutine { result ->
                    val listener = object : ScanCallback() {
                        override fun onScanResult(callbackType: Int, scanResult: ScanResult) {
                            gattControlHandler.post {
                                if (result.isActive && scanResult.device.address.equals(address, true)) {
                                    result.resume("detected")
                                }
                            }
                        }

                        override fun onScanFailed(errorCode: Int) {
                            gattControlHandler.post { if (result.isActive) result.resume("scan_error code=$errorCode") }
                        }
                    }
                    callback = listener
                    scanner.startScan(
                        listOf(ScanFilter.Builder().setDeviceAddress(address).build()),
                        ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build(),
                        listener
                    )
                }
            } ?: "timeout"
            trace(result)
            result == "detected"
        } catch (cancelled: CancellationException) {
            trace("cancelled")
            throw cancelled
        } catch (error: RuntimeException) {
            trace("failed error=${error.javaClass.simpleName}")
            false
        } finally {
            callback?.let { runCatching { scanner.stopScan(it) } }
        }
    }

    private fun recordNotification(connection: BluetoothGatt, value: ByteArray) {
        if (value.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        lastNotificationElapsedMillis = now
        val trace = notificationLog ?: return
        val first = !trace.first.get() && trace.first.compareAndSet(false, true)
        val active = PotchV640Packet.isActivePacket(value)
        if (active) trace.lastActiveAt = now
        val firstActive = active && trace.firstActive.compareAndSet(false, true)
        if (first || firstActive) {
            val type = value.getOrNull(1)?.let { (it.toInt() and 0xff).toString(16) } ?: "-"
            val detail = "bytes=${value.size} type=$type afterSubscribeMs=${now - trace.subscribedAt}"
            gattControlHandler.post {
                if (gatt === connection && notificationLog === trace) {
                    if (first) logGattEvent("first_notification", detail, trace.gatt)
                    if (firstActive) logGattEvent("first_active_notification", detail, trace.gatt)
                }
            }
        }
    }

    /**
     * 현재 연결된 Potch 기기와 연결을 해제한다.
     */
    @SuppressLint("MissingPermission")
    fun disconnect() {
        manualDisconnect = true
        reconnectHandler.removeCallbacksAndMessages(null)
        gattSetupFailures = 0

        dataProcessor.reset()
        runCatching { gatt?.disconnect() }
        closeGatt()

        Log.d(TAG,"disconnec() Called.")
        dataLogger.logDebug(TAG, "disconnec() Called.")
        val savedPath = dataLogger.stopBleAndSave("User disconnected Potch")

        _state.update {
            it.copy(
                isConnected = false,
                isConnecting = false,
                isScanning = false,
                isReconnecting = false,
                deviceName = null,
                deviceAddress = null,
                isDeviceSelectionRequired = false,
                discoveredDevices = emptyList(),
                isNotificationReady = false,
                lastSavedLogPath = savedPath,
                lastLog = if (savedPath != null) {
                    "Disconnected. Super frame log saved: $savedPath"
                } else {
                    "Disconnected. No super frame log data to save."
                }
            )
        }
    }

    internal fun setV640SensorMode(mode: PotchV640SensorMode) {
        if (targetV640Mode == mode) return
        targetV640Mode = mode
        modeCommandFailures = 0
        gattControlHandler.removeCallbacks(retryV640ModeCommand)
        syncV640SensorMode()
    }

    @SuppressLint("MissingPermission")
    internal fun readConnectedRssi() {
        val connection = gatt ?: return
        if (!_state.value.isNotificationReady || manualDisconnect || unpairRequest != null) return
        val now = SystemClock.elapsedRealtime()
        rssiReadStartedAt?.let {
            if (now - it < RSSI_READ_TIMEOUT_MS) return
            clearConnectedRssi()
        }
        if (commandWriteInFlight) return
        if (runCatching { connection.readRemoteRssi() }.getOrDefault(false)) {
            rssiReadStartedAt = now
        } else {
            clearConnectedRssi()
        }
    }

    internal fun clearConnectedRssi() {
        rssiReadStartedAt = null
        onConnectedRssi(null)
    }

    internal fun linkDiagnostics(): String {
        val now = SystemClock.elapsedRealtime()
        val rssi = lastRssiSample
        val packetAge = lastNotificationElapsedMillis?.let { now - it }
        return "rssiDbm=${rssi?.dbm ?: "-"} rssiAtMillis=${rssi?.atMillis ?: "-"} " +
            "rssiAgeMs=${rssi?.let { now - it.elapsedMillis } ?: "-"} packetAgeMs=${packetAge ?: "-"}"
    }

    internal fun checkActiveStreaming() {
        gattControlHandler.post {
            val state = _state.value
            val trace = notificationLog ?: return@post
            if (!state.isNotificationReady || state.v640SensorMode != PotchV640SensorMode.ACTIVE ||
                targetV640Mode != PotchV640SensorMode.ACTIVE || dataProcessor.isV640Charging() ||
                manualDisconnect || commandWriteInFlight || unpairRequest != null
            ) return@post
            if (trace.lastActiveAt > trace.lastActiveRetryAt) trace.activeRetryCount = 0
            val now = SystemClock.elapsedRealtime()
            val silent = now - trace.lastActiveAt
            if (silent < 4_000L || now - trace.lastActiveRetryAt < 4_000L || trace.activeRetryCount >= 5) return@post
            trace.lastActiveRetryAt = now
            trace.activeRetryCount++
            val command = PotchV640ModeCommand.START_ACTIVE
            if (writeCommand(byteArrayOf(command.opcode), withoutResponse = !state.supportsWrite)) {
                pendingV640Command = command
                val detail = String.format(java.util.Locale.US, "retry=%d;silent_s=%.1f", trace.activeRetryCount, silent / 1000.0)
                dataLogger.logSessionEvent("ACTIVE_MODE_RESYNC", detail)
                dataLogger.logDebug("PotchGatt", "event=active_mode_resync $detail")
            }
        }
    }

    private fun syncV640SensorMode() {
        val state = _state.value
        if (!state.isNotificationReady || manualDisconnect || commandWriteInFlight || unpairRequest != null ||
            modeCommandFailures >= MAX_MODE_COMMAND_ATTEMPTS
        ) return
        val command = state.v640SensorMode?.transitionTo(targetV640Mode) ?: return
        val withoutResponse = !state.supportsWrite ||
            (!command.preferResponse && state.supportsWriteWithoutResponse)
        if (writeCommand(byteArrayOf(command.opcode), withoutResponse)) {
            pendingV640Command = command
            logGattEvent("sensor_mode_requested", "${state.v640SensorMode} -> ${command.resultingMode} (${command.name})")
        } else {
            scheduleV640ModeRetry()
        }
    }

    private fun scheduleV640ModeRetry() {
        modeCommandFailures++
        if (modeCommandFailures < MAX_MODE_COMMAND_ATTEMPTS) {
            gattControlHandler.removeCallbacks(retryV640ModeCommand)
            gattControlHandler.postDelayed(retryV640ModeCommand, MODE_COMMAND_RETRY_DELAY_MS)
        }
    }

    fun writeCommand(
        payload: ByteArray,
        withoutResponse: Boolean = true
    ): Boolean = unpairRequest == null && writeGattCommand(payload, withoutResponse)

    /** Potch 640의 Ready 스트리밍 종료 명령은 특성이 지원하면 Write With Response로 전송한다. */
    @SuppressLint("MissingPermission")
    private fun writeGattCommand(
        payload: ByteArray,
        withoutResponse: Boolean
    ): Boolean {
        if (payload.isEmpty()) {
            error("Potch command payload is empty")
            return false
        }
        if (commandWriteInFlight) {
            error("A Potch command write is already in progress")
            return false
        }

        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            error("Missing BLUETOOTH_CONNECT permission")
            return false
        }

        val activeGatt = gatt ?: run {
            error("Cannot write Potch command: GATT is not connected")
            return false
        }
        val characteristic = notifyCharacteristic ?: run {
            error("Cannot write Potch command: data characteristic is unavailable")
            return false
        }

        val isV640StopReadyStream = v640DeviceAddress == activeGatt.device.address &&
                payload.size == 1 && payload[0] == PotchV640ModeCommand.STOP_READY_STREAM.opcode
        val useWithoutResponse = if (isV640StopReadyStream) {
            characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE == 0
        } else {
            withoutResponse
        }
        val writeType = if (useWithoutResponse) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        val requiredProperty = if (useWithoutResponse) {
            BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.PROPERTY_WRITE
        }

        if (characteristic.properties and requiredProperty == 0) {
            error(
                if (useWithoutResponse) {
                    "Potch characteristic does not support Write Without Response"
                } else {
                    "Potch characteristic does not support Write"
                }
            )
            return false
        }

        val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activeGatt.writeCharacteristic(
                characteristic,
                payload,
                writeType
            ) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            characteristic.writeType = writeType
            @Suppress("DEPRECATION")
            characteristic.value = payload.copyOf()
            @Suppress("DEPRECATION")
            activeGatt.writeCharacteristic(characteristic)
        }

        if (started) {
            commandWriteInFlight = true
            dataLogger.logDebug(
                TAG,
                "Potch command write started: bytes=${payload.size}, withoutResponse=$useWithoutResponse",
                "I"
            )
        } else {
            error("Potch command write could not be started")
        }
        return started
    }

    /**
     * 최신 펌웨어에서는 rx_write_cb가 payload를 기록만 하고 trigger_led_flash()를 호출하지 않는다.
     * 0x01을 보내도 LED/Vibe가 실행되지 않으므로 기존 UI 명령을 명시적으로 차단한다.
     * raw write 자체가 필요한 경우 writeCommand()를 직접 사용한다.
     */
    fun triggerLedFlash(): Boolean {
        val msg =
            "LED/Vibe command 0x01 is unsupported by the current firmware; command was not sent."
        dataLogger.logConnectionEvent("led_trigger_unsupported", msg)
        error(msg)
        return false
    }

    /**
     * PotchBleManager를 더 이상 사용하지 않을 때 호출한다.
     *
     * ViewModel의 onCleared() 같은 곳에서 호출하면 좋다.
     * 스캔 중지 + 연결 해제를 모두 수행한다.
     */
    @SuppressLint("MissingPermission")
    fun close() {
        manualDisconnect = true
        unpairRequest = null
        gattControlHandler.removeCallbacks(unpairTimeout)
        gattControlHandler.removeCallbacks(unpairGracePeriod)
        reconnectHandler.removeCallbacksAndMessages(null)
        stopScan()
        // Service teardown is not a user-requested end of the persistent log sessions.
        runCatching { gatt?.disconnect() }
        closeGatt()
        unregisterBondStateReceiver()
    }

    @SuppressLint("MissingPermission")
    private fun beginGattSetup(gatt: BluetoothGatt) {
        // ble.c는 peripheral 쪽에서 L2 security를 요청한다.
        // Android는 createBond()로 선행 강제하지 않고 GATT 협상을 바로 진행한다.
        gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val preferredMask =
                BluetoothDevice.PHY_LE_1M_MASK or BluetoothDevice.PHY_LE_CODED_MASK
            gatt.setPreferredPhy(
                preferredMask,
                preferredMask,
                BluetoothDevice.PHY_OPTION_S8
            )
        }

        val bondState = gatt.device.bondState
        _state.update {
            it.copy(
                bondState = bondState,
                lastLog =
                    "Starting GATT setup immediately; peripheral may request L2 security. bond=${bondStateLabel(bondState)}"
            )
        }

        dataLogger.logConnectionEvent(
            event = "gatt_setup_started",
            message = "bond=${bondStateLabel(bondState)}, forcedCreateBond=false"
        )

        armSetupTimeout(gatt, if (bondState == BluetoothDevice.BOND_BONDING) BOND_TIMEOUT_MS else GATT_SETUP_TIMEOUT_MS)
        val requested = gatt.requestMtu(TARGET_MTU)
        dataLogger.logConnectionEvent(
            event = "mtu_requested",
            message = "requested=$TARGET_MTU, started=$requested"
        )

        if (!requested) {
            if (v640DeviceAddress == gatt.device.address) {
                failGattSetup(gatt, "V640 MTU 협상 요청을 시작하지 못했습니다.")
            } else {
                log("MTU request could not start. Discovering services with current MTU.")
                discoverGattServices(gatt)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun discoverGattServices(connection: BluetoothGatt) {
        if (notificationSetup?.startDiscovery() != true) return
        if (!connection.discoverServices()) {
            failGattSetup(connection, "Potch 서비스 탐색 요청을 시작하지 못했습니다.")
        }
    }

    private fun registerBondStateReceiver() {
        if (bondReceiverRegistered) return

        val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(
                bondStateReceiver,
                filter,
                Context.RECEIVER_NOT_EXPORTED
            )
        } else {
            @Suppress("DEPRECATION")
            appContext.registerReceiver(bondStateReceiver, filter)
        }
        bondReceiverRegistered = true
    }

    private fun unregisterBondStateReceiver() {
        if (!bondReceiverRegistered) return
        runCatching { appContext.unregisterReceiver(bondStateReceiver) }
        bondReceiverRegistered = false
    }

    private fun bondStateLabel(state: Int): String = when (state) {
        BluetoothDevice.BOND_NONE -> "NONE"
        BluetoothDevice.BOND_BONDING -> "BONDING"
        BluetoothDevice.BOND_BONDED -> "BONDED"
        else -> "UNKNOWN($state)"
    }

    private fun phyLabel(phy: Int): String = when (phy) {
        BluetoothDevice.PHY_LE_1M -> "1M"
        BluetoothDevice.PHY_LE_2M -> "2M"
        BluetoothDevice.PHY_LE_CODED -> "CODED"
        else -> "UNKNOWN($phy)"
    }

    /**
     * Potch characteristic의 notify를 활성화한다.
     *
     * Android BLE에서 notify를 받으려면 두 단계가 필요하다:
     * 1. gatt.setCharacteristicNotification(characteristic, true)
     * 2. CCCD descriptor에 ENABLE_NOTIFICATION_VALUE 쓰기
     */
    @SuppressLint("MissingPermission")
    private fun subscribeWhenReady(
        connection: BluetoothGatt,
        isBonding: Boolean = connection.device.bondState == BluetoothDevice.BOND_BONDING
    ) {
        val characteristic = notifyCharacteristic ?: return
        when (notificationSetup?.nextWrite(isBonding)) {
            PotchNotificationSetup.WriteAction.WAIT_FOR_BOND -> {
                dataLogger.logConnectionEvent("notify_waiting_for_bond", "CCCD deferred while pairing")
                log("팟치 페어링 완료 대기 중")
                armSetupTimeout(connection, BOND_TIMEOUT_MS)
                return
            }
            PotchNotificationSetup.WriteAction.WRITE -> Unit
            else -> return
        }

        val descriptor = characteristic.getDescriptor(CCCD_UUID)
        if (descriptor == null) {
            failGattSetup(connection, "CCCD descriptor not found")
            return
        }
        if (!connection.setCharacteristicNotification(characteristic, true)) {
            retryNotification(connection, "setCharacteristicNotification failed")
            return
        }
        val accepted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            connection.writeDescriptor(
                descriptor,
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            ) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            connection.writeDescriptor(descriptor)
        }
        logGattEvent("notify_requested", "CCCD accepted=$accepted, bond=${bondStateLabel(connection.device.bondState)}")
        if (!accepted) retryNotification(connection, "Android가 CCCD 쓰기 요청을 거절했습니다.")
    }

    private fun retryNotification(connection: BluetoothGatt, reason: String) {
        logGattEvent("notify_subscribe_failed", reason)
        val setup = notificationSetup ?: return
        if (!setup.queueRetry()) {
            failGattSetup(connection, reason)
            return
        }
        reconnectHandler.postDelayed({
            if (gatt === connection && !manualDisconnect && notificationSetup === setup) {
                setup.resumeRetry()
                subscribeWhenReady(connection)
            }
        }, NOTIFICATION_RETRY_DELAY_MS)
    }

    private fun armSetupTimeout(connection: BluetoothGatt, delayMillis: Long) {
        clearSetupTimeout()
        val timeout = Runnable {
            if (gatt === connection && !manualDisconnect && !_state.value.isNotificationReady) {
                val stage = notificationSetup?.stage
                failGattSetup(connection, "팟치 연결 준비 시간 초과 ($stage)")
            }
        }
        setupTimeout = timeout
        reconnectHandler.postDelayed(timeout, delayMillis)
    }

    private fun clearSetupTimeout() {
        setupTimeout?.let(reconnectHandler::removeCallbacks)
        setupTimeout = null
    }

    @SuppressLint("MissingPermission")
    private fun failGattSetup(connection: BluetoothGatt, reason: String, retry: Boolean = true) {
        if (gatt !== connection || manualDisconnect) return
        logGattEvent("gatt_setup_failed", reason)
        gattSetupFailures++
        runCatching { connection.disconnect() }
        recoverConnection(reason, retry = retry && gattSetupFailures < MAX_GATT_SETUP_ATTEMPTS)
    }

    /**
     * 현재 GATT 연결 객체를 닫고 관련 참조를 정리한다.
     *
     * disconnect만 호출하면 내부 자원이 남을 수 있으므로,
     * close까지 호출해서 정리하는 것이 좋다.
     */
    @SuppressLint("MissingPermission")
    private fun closeGatt() {
        try {
            gatt?.close()
            Log.d(TAG,"close GATT")
            dataLogger.logDebug(TAG, "close GATT")
        } catch (_: Exception) {
            // close 중 예외가 나도 앱이 죽지 않게 무시
        } finally {
            gatt = null
            gattLog = null
            isAutoConnectGatt = false
            clearGattSetup()
        }
    }

    private fun clearGattSetup() {
        clearConnectedRssi()
        lastRssiSample = null
        lastNotificationElapsedMillis = null
        notificationLog = null
        notifyCharacteristic = null
        notificationSetup = null
        commandWriteInFlight = false
        pendingV640Command = null
        modeCommandFailures = 0
        gattControlHandler.removeCallbacks(retryV640ModeCommand)
        clearSetupTimeout()
        _state.update {
            it.copy(
                supportsWrite = false,
                supportsWriteWithoutResponse = false,
                supportsLedTrigger = false,
                isNotificationReady = false,
                v640SensorMode = null,
                txPhy = null,
                rxPhy = null
            )
        }
    }

    /**
     * 현재 Android 버전에 맞는 BLE 권한이 있는지 확인한다.
     *
     * Android 12 이상:
     * - BLUETOOTH_SCAN
     * - BLUETOOTH_CONNECT
     *
     * Android 11 이하:
     * - ACCESS_FINE_LOCATION
     * - ACCESS_COARSE_LOCATION
     *
     * Android 11 이하에서는 BLE 스캔이 위치 권한과 연결되어 있다.
     */
    private fun hasBlePermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) ==
                    PackageManager.PERMISSION_GRANTED &&
                    appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                    PackageManager.PERMISSION_GRANTED
        } else {
            appContext.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED &&
                    appContext.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED
        }
    }

    /**
     * BluetoothDevice의 이름을 안전하게 가져온다.
     *
     * Android 12 이상에서는 기기 이름 접근에도 BLUETOOTH_CONNECT 권한이 필요할 수 있어서
     * SecurityException을 방지한다.
     */
    @SuppressLint("MissingPermission")
    private fun getDeviceName(device: BluetoothDevice): String? {
        return try {
            device.name
        } catch (_: SecurityException) {
            null
        }
    }

    /**
     * 일반 로그 메시지를 상태에 반영한다.
     *
     * lastError는 null로 초기화해서
     * 이전 오류가 계속 표시되지 않게 한다.
     */
    private fun log(message: String) {
        Log.d(TAG,"log: $message")
        dataLogger.logDebug(TAG, "log: $message")
        _state.update {
            it.copy(lastLog = message, lastError = null)
        }
    }

    /**
     * 오류 메시지를 상태에 반영한다.
     *
     * UI에서는 lastError를 보고 오류 색상으로 표시할 수 있다.
     */
    private fun error(message: String) {
        Log.d(TAG,"error: $message")
        dataLogger.logDebug(TAG, "error: $message", "E")
        _state.update {
            it.copy(lastError = message, lastLog = message)
        }
    }


    @SuppressLint("MissingPermission")
    private fun recoverConnection(reason: String, keepAutoConnect: Boolean = false, retry: Boolean = true) {
        val unpair = unpairRequest
        val unpairWrite = unpair?.write
        if (unpairWrite != null) {
            dataLogger.logConnectionEvent("reconnect_decision", "decision=unpair reason=$reason")
            finishUnpair(unpairWrite.resultOnDisconnect)
            return
        }
        val device = targetDevice
        val canAutoConnect = retry && !manualDisconnect && device != null && mayReconnect() &&
            device.address == registeredTargetAddress && hasBlePermissions() && bluetoothAdapter?.isEnabled == true
        val decision = when {
            !canAutoConnect -> "finished"
            keepAutoConnect -> "wait_registered_gatt"
            else -> "register_new_gatt"
        }
        logGattEvent("reconnect_decision", "decision=$decision retry=$retry reason=$reason")
        if (keepAutoConnect && canAutoConnect) {
            if (autoConnectWaitStartedAt == null) autoConnectWaitStartedAt = SystemClock.elapsedRealtime()
            _state.update {
                it.copy(
                    isConnected = false,
                    isConnecting = false,
                    isReconnecting = true,
                    isNotificationReady = false,
                    lastError = null,
                    lastLog = "팟치 자동 재연결 대기 중"
                )
            }
            clearGattSetup()
            dataProcessor.reset()
        } else if (canAutoConnect) {
            val flow = gattLog?.flow
            closeGatt()
            dataProcessor.reset()
            connect(device, autoConnect = true, flow = flow)
        } else {
            dataProcessor.reset()
            finishBleLogging(reason)
        }
        if (unpair != null) finishUnpair(PotchUnpairState.FAILED)
    }

    @SuppressLint("MissingPermission")
    fun stopReconnectAndSaveLog() {
        manualDisconnect = true

        reconnectHandler.removeCallbacksAndMessages(null)
        gattSetupFailures = 0

        stopScan()
        dataProcessor.reset()
        runCatching { gatt?.disconnect() }
        closeGatt()

        dataLogger.logConnectionEvent(
            event = "finished",
            message = "User stopped reconnect. Saving log."
        )

        val savedPath = dataLogger.stopBleAndSave("User stopped reconnect")

        _state.update {
            it.copy(
                isConnected = false,
                isConnecting = false,
                isScanning = false,
                isReconnecting = false,
                deviceName = null,
                isNotificationReady = false,
                lastSavedLogPath = savedPath,
                lastLog = if (savedPath != null) {
                    "Reconnect stopped. Log saved: $savedPath"
                } else {
                    "Reconnect stopped. No log data to save."
                }
            )
        }
    }
    @SuppressLint("MissingPermission")
    fun stopReconnectOnly() {
        manualDisconnect = true

        reconnectHandler.removeCallbacksAndMessages(null)
        gattSetupFailures = 0

        Log.d(TAG,"stopReconnectOnly() Called")
        dataLogger.logDebug(TAG, "stopReconnectOnly() Called")

        stopScan()
        dataProcessor.reset()
        runCatching { gatt?.disconnect() }
        closeGatt()

        dataLogger.logConnectionEvent(
            event = "finished",
            message = "User stopped reconnect. Saving log."
        )

        _state.update {
            it.copy(
                isConnected = false,
                isConnecting = false,
                isScanning = false,
                isReconnecting = false,
                deviceName = null,
                isNotificationReady = false,
                lastLog = "Reconnect stopped. Saving log..."
            )
        }
    }
    fun saveCurrentLog(): String? {
        return dataLogger.stopBleAndSave("BLE session finished")
    }

    private fun scheduleConnectionTimeout(pendingGatt: BluetoothGatt) {
        reconnectHandler.postDelayed({
            if (!manualDisconnect && gatt === pendingGatt && !_state.value.isConnected) {
                val reason = "Direct GATT connection timed out after ${DIRECT_CONNECTION_TIMEOUT_MS}ms"
                logGattEvent("connect_timeout", reason)
                recoverConnection(reason)
            }
        }, DIRECT_CONNECTION_TIMEOUT_MS)
    }

    private fun finishBleLogging(reason: String) {
        manualDisconnect = true
        gattSetupFailures = 0
        reconnectHandler.removeCallbacksAndMessages(null)
        closeGatt()
        val savedPath = dataLogger.stopBleAndSave(reason)
        _state.update { it.copy(isConnected = false, isConnecting = false, isScanning = false,
            isReconnecting = false, isNotificationReady = false, lastError = reason,
            lastLog = reason, lastSavedLogPath = savedPath) }
        onConnectionSessionEnded()
    }
    fun updateLogSavedState(savedPath: String?) {
        _state.update {
            it.copy(
                isConnected = false,
                isConnecting = false,
                isScanning = false,
                isReconnecting = false,
                deviceName = null,
                isNotificationReady = false,
                lastSavedLogPath = savedPath,
                lastLog = if (savedPath != null) {
                    "Log saved: $savedPath"
                } else {
                    "No log data to save."
                }
            )
        }
    }
}
