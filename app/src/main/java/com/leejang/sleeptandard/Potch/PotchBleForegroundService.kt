package com.leejang.sleeptandard.Potch

import com.leejang.sleeptandard.Potch.aic.AicModel
import com.leejang.sleeptandard.Potch.aic.LiveAic
import com.leejang.sleeptandard.Potch.aic.canObserveAic
import java.io.IOException
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.leejang.sleeptandard.ClassFile.AlarmScheduler
import com.leejang.sleeptandard.ClassFile.PotchPostAlarmStopReceiver
import com.leejang.sleeptandard.ClassFile.PotchAlarmTriggerPolicy
import com.leejang.sleeptandard.ClassFile.AlarmReceiver
import com.leejang.sleeptandard.Potch.aic.Observation
import com.leejang.sleeptandard.Potch.aic.AicLogFiles
import com.leejang.sleeptandard.MainActivity
import com.leejang.sleeptandard.Prefs.AlarmPreferences
import com.leejang.sleeptandard.Potch.PotchBleManager
import com.leejang.sleeptandard.Potch.PotchDataLogger
import com.leejang.sleeptandard.Potch.PotchDataProcessor
import com.leejang.sleeptandard.Potch.PotchEpochAccumulator
import com.leejang.sleeptandard.Potch.PotchInferenceManager
import com.leejang.sleeptandard.Potch.PotchServiceStateHolder
import com.leejang.sleeptandard.Potch.PotchWindowBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import androidx.core.content.edit
import java.util.UUID

/**
 * Potch BLE 수신을 백그라운드에서도 유지하기 위한 ForegroundService.
 *
 * 이 Service의 핵심 역할:
 * 1. Potch BLE 수신 작업을 화면 생명주기와 분리한다.
 * 2. 앱이 백그라운드에 있어도 BLE 연결/수신을 유지하려고 한다.
 * 3. Foreground notification을 표시해서 Android가 장시간 작업으로 인식하게 한다.
 * 4. PotchBleManager, PotchDataProcessor, PotchDataLogger를 생성하고 연결한다.
 * 5. 알림 또는 ExperimentScreen에서 종료 요청이 오면 로그를 저장하고 Service를 종료한다.
 *
 * 전체 흐름:
 * ExperimentScreen
 * → PotchBleViewModel.startScan()
 * → PotchBleForegroundService ACTION_START
 * → PotchBleManager.startScan()
 * → Potch 연결 및 데이터 수신
 * → PotchDataProcessor 파싱
 * → PotchDataLogger 파일 저장
 */
class PotchBleForegroundService : Service() {

    companion object {
        const val ACTION_UPDATE_MICRO_BPF =
            "com.leejang.sleeptandard.Potch.ACTION_UPDATE_MICRO_BPF"

        const val EXTRA_MICRO_LOW_CUT = "extra_micro_low_cut"
        const val EXTRA_MICRO_HIGH_CUT = "extra_micro_high_cut"

        /** Potch510 Data Characteristic에 raw command payload를 전달한다. */
        const val ACTION_WRITE_COMMAND =
            "com.leejang.sleeptandard.Potch.ACTION_WRITE_COMMAND"
        const val EXTRA_COMMAND_PAYLOAD = "extra_command_payload"
        const val EXTRA_COMMAND_WITHOUT_RESPONSE = "extra_command_without_response"

        /**
         * 구버전 펌웨어 호환용 action.
         * 최신 펌웨어는 0x01 write를 수신해도 LED/Vibe를 실행하지 않으므로 전송하지 않는다.
         */
        const val ACTION_TRIGGER_LED_FLASH =
            "com.leejang.sleeptandard.Potch.ACTION_TRIGGER_LED_FLASH"
        /**
         * Potch 수신 시작 명령.
         *
         * ViewModel에서 startForegroundService()로 이 action을 담아 보내면,
         * Service가 BLE 스캔/연결을 시작한다.
         */
        const val ACTION_START = "com.leejang.sleeptandard.Potch.ACTION_START"

        const val ACTION_START_HOME_CONNECTION =
            "com.leejang.sleeptandard.Potch.ACTION_START_HOME_CONNECTION"
        const val ACTION_START_DEVICE_DISCOVERY =
            "com.leejang.sleeptandard.Potch.ACTION_START_DEVICE_DISCOVERY"
        const val ACTION_SELECT_DEVICE =
            "com.leejang.sleeptandard.Potch.ACTION_SELECT_DEVICE"
        const val ACTION_CANCEL_DEVICE_DISCOVERY =
            "com.leejang.sleeptandard.Potch.ACTION_CANCEL_DEVICE_DISCOVERY"
        const val ACTION_REMOVE_REGISTERED_DEVICE =
            "com.leejang.sleeptandard.Potch.ACTION_REMOVE_REGISTERED_DEVICE"
        const val EXTRA_DEVICE_ADDRESS = "extra_device_address"
        internal const val EXTRA_CONNECTION_FLOW = "extra_connection_flow"

        /** Fixed-window alarm monitoring commands sent by AlarmScheduler. */
        const val ACTION_START_ALARM_MONITORING =
            "com.leejang.sleeptandard.Potch.ACTION_START_ALARM_MONITORING"
        private const val ACTION_START_ALARM_RECORDING =
            "com.leejang.sleeptandard.Potch.ACTION_START_ALARM_RECORDING"
        private const val ACTION_COMPANION_RECOVERY =
            "com.leejang.sleeptandard.Potch.ACTION_COMPANION_RECOVERY"
        private const val EXTRA_RECOVERY_REVISION = "extra_recovery_revision"
        private const val EXTRA_RECOVERY_REQUESTED_AT = "extra_recovery_requested_at"

        @Volatile private var activeService: PotchBleForegroundService? = null

        fun isSensingConnected(): Boolean = activeService?.let {
            !it.isStoppingService && it.bleManager?.state?.value?.isNotificationReady == true
        } ?: false

        fun requestSyncAlarmLogging(context: Context) {
            val service = activeService?.takeUnless { it.isStoppingService }
            if (service != null) service.refreshSensing()
            else {
                PotchSleepRecovery.syncObservation(context)
                finishClosedFiles(context)
            }
        }

        internal fun requestCompanionRecovery(context: Context, address: String) {
            val trace = PotchRecoveryTrace("companion_presence")
            val debug = PotchDebugLog(context)
            val registered = PotchSleepRecovery.registeredAddress(context)
            val session = PotchSleepRecovery.currentSession(context)
            debug.connectionEvent("companion_presence", "state=appeared", trace.id, session = session)
            fun decision(result: String) =
                debug.connectionEvent("companion_recovery_dispatch", "result=$result", trace.id, session = session)
            if (!address.equals(registered, true) || !PotchCompanionDevice.isAssociated(context, address)) {
                decision("device_not_registered")
                return
            }
            if (session == null || !PotchSleepRecovery.allowsAutomaticRecovery(context, session)) {
                decision(if (session == null) "no_active_sleep" else "user_stop")
                PotchCompanionDevice.observe(context, null)
                return
            }
            if (!PotchSleepRecovery.hasBluetoothPermissions(context) ||
                !PotchSleepRecovery.hasNotificationPermission(context)
            ) {
                decision("missing_permissions")
                return
            }
            val service = activeService
            if (service != null) {
                decision("existing_service")
                service.resumeSleepConnection(session, trace, address)
                return
            }
            val intent = Intent(context, PotchBleForegroundService::class.java).apply {
                action = ACTION_COMPANION_RECOVERY
                putExtra(PotchPostAlarmStopReceiver.EXTRA_LOG_SESSION_ID, session.id)
                putExtra(EXTRA_RECOVERY_REVISION, session.revision)
                putExtra(EXTRA_DEVICE_ADDRESS, address)
                putExtra(EXTRA_CONNECTION_FLOW, trace.id)
                putExtra(EXTRA_RECOVERY_REQUESTED_AT, trace.requestedAt)
            }
            try {
                ContextCompat.startForegroundService(context, intent)
                decision("foreground_service_requested")
            } catch (error: IllegalStateException) {
                decision("foreground_start_deferred")
                Log.w(TAG, "Android deferred companion recovery for session ${session.id}", error)
            } catch (error: SecurityException) {
                decision("foreground_start_denied")
                Log.w(TAG, "Companion recovery permissions changed before service start", error)
            }
        }

        fun requestStartAlarmRecording(context: Context, session: AlarmLogSession) {
            val service = activeService?.takeUnless { it.isStoppingService }
            if (service != null) {
                service.startAlarmRecording(session.id)
                return
            }
            finishClosedFiles(context)
            if (context.getSharedPreferences(SERVICE_PREFS, MODE_PRIVATE)
                    .getString("registered_potch_address", null).isNullOrBlank()) return
            val intent = Intent(context, PotchBleForegroundService::class.java).apply {
                action = ACTION_START_ALARM_RECORDING
                putExtra(PotchPostAlarmStopReceiver.EXTRA_LOG_SESSION_ID, session.id)
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (error: IllegalStateException) {
                Log.w(TAG, "Android deferred the Potch connection for session ${session.id}", error)
            }
        }

        fun finishAdditionalSensing(
            context: Context, id: String, revision: Long, immediate: Boolean = false,
            reason: String = if (immediate) "manual_stop" else "grace_timer_elapsed"
        ) {
            val store = AlarmLogSessionStore(context)
            if (!store.finishAdditional(id, revision, immediate)) return
            store.load().find { it.id == id }?.let { PotchSessionEvents(context).finish(it, reason) }
            requestSyncAlarmLogging(context)
        }

        fun requestStopFromScreen() {
            if (PotchServiceStateHolder.unpairState.value == PotchUnpairState.IN_PROGRESS) return
            val service = activeService?.takeUnless { it.isStoppingService } ?: return
            val tail = service.additionalSensing
            if (tail != null) finishAdditionalSensing(service, tail.id, tail.revision, immediate = true)
            else if (!service.hasAlarmRecording()) service.stopPotchReceivingAndSave()
        }

        fun requestCancelDeviceDiscovery() {
            activeService?.takeUnless { it.isStoppingService }?.cancelDeviceDiscovery()
        }

        internal fun pauseDiscoveryForApproval(address: String): Boolean =
            activeService?.takeUnless { it.isStoppingService }?.bleManager?.pauseDiscoveryForApproval(address) == true

        fun requestUnpair(address: String) {
            if (PotchServiceStateHolder.unpairState.value == PotchUnpairState.IN_PROGRESS) return
            val service = activeService?.takeUnless { it.isStoppingService }
            if (service == null) {
                PotchServiceStateHolder.setUnpairState(PotchUnpairState.UNAVAILABLE)
            } else {
                service.unpairPotch(address)
            }
        }

        private fun finishClosedFiles(context: Context) {
            val store = AlarmLogSessionStore(context)
            val sessions = store.load()
            val closed = sessions.filter { it.phase == AlarmLogPhase.CLOSED }
            if (closed.isEmpty()) return
            val finishedSensing = closed.size == sessions.size
            if (finishedSensing) {
                context.getSharedPreferences(SERVICE_PREFS, MODE_PRIVATE).edit(commit = true) {
                    putBoolean("session_running", false)
                    remove("stability_session_id")
                }
            }
            closed.forEach {
                PotchSessionEvents(context).finish(it, "sensing_ended")
                PotchPostAlarmStopReceiver.cancel(context, it)
            }
            val logger = PotchDataLogger(context)
            logger.finishClosedAlarmFiles(closed)
            if (finishedSensing) logger.stopBleAndSave("Potch sensing ended without a live connection")
            store.removeFinished(closed.filter { !it.usesBundle || PotchSessionBundles.finish(context, it) }.map { it.id }.toSet())
        }

        /**
         * Android NotificationChannel ID.
         *
         * Android 8.0 이상에서는 알림을 띄우려면 반드시 NotificationChannel이 필요하다.
         */
        private const val CHANNEL_ID = "potch_ble_channel"

        /**
         * ForegroundService 알림 ID.
         *
         * 같은 ID로 notify를 호출하면 기존 알림 내용이 갱신된다.
         */
        private const val NOTIFICATION_ID = 3001
        private const val RSSI_POLL_INTERVAL_MS = 1_500L
        private const val SLEEP_DIAGNOSTICS_INTERVAL_MS = 20_000L

        /**
         * 로그 확인용 태그
         */
        private const val TAG = "PotchBleFgService"

        private const val SERVICE_PREFS = "potch_service"
        private const val KEY_ALARM_MONITORING_ACTIVE = "alarm_monitoring_active"
        private const val KEY_MONITORED_TOKEN = "monitored_token"
        private const val KEY_MONITORED_ALARM_ID = "monitored_alarm_id"
        private const val KEY_MONITORED_TARGET_TIME = "monitored_target_time"
        private const val KEY_ALARM_MONITOR_OWNS_SESSION = "alarm_monitor_owns_session"

        /** Avoid starting a stopped service merely to deliver a no-op stop command. */
        fun requestStopAlarmMonitoring(context: android.content.Context, targetTimeMillis: Long, token: String) {
            val service = activeService?.takeUnless { it.isStoppingService }
            if (service != null) {
                service.stopAlarmMonitoring(targetTimeMillis, token)
                return
            }
            val preferences = context.getSharedPreferences(SERVICE_PREFS, MODE_PRIVATE)
            if (!preferences.getBoolean(KEY_ALARM_MONITORING_ACTIVE, false) ||
                preferences.getString(KEY_MONITORED_TOKEN, "").orEmpty() != token) return

            val monitoredTarget = preferences.getLong(KEY_MONITORED_TARGET_TIME, 0L)
            if (targetTimeMillis > 0L && monitoredTarget != targetTimeMillis) return

            preferences.edit {
                remove(KEY_ALARM_MONITORING_ACTIVE)
                remove(KEY_MONITORED_ALARM_ID)
                remove(KEY_MONITORED_TOKEN)
                remove(KEY_MONITORED_TARGET_TIME)
                remove(KEY_ALARM_MONITOR_OWNS_SESSION)
            }
        }

    }

    /**
     * Service 내부에서 사용할 CoroutineScope.
     *
     * SupervisorJob:
     * - 하나의 coroutine이 실패해도 전체 scope가 같이 취소되지 않게 한다.
     *
     * Dispatchers.Main:
     * - BLE 상태 collect, 알림 업데이트 등 기본 작업은 메인 스레드에서 시작한다.
     * - 대용량 파일 저장 같은 작업은 별도로 Dispatchers.IO로 넘긴다.
     */
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val liveAic = LiveAic(SystemClock::elapsedRealtime, { state ->
        if (activeService === this) PotchServiceStateHolder.updateAndroidAic(state)
    }, onTrace = { status, obs, threshold, tick ->
        val booking = alarmPrefs.scheduled()
        if (booking != null && (obs == null || obs.readyMs >= booking.armedAt)) {
            AicLogFiles.record(this, booking, if (obs == null) "STREAM" else "OBSERVATION",
                status.name, obs, threshold, tick)
        }
    }, onObservation = { observation, threshold, tick ->
        // Never prepare audio under the DP or live observation monitor.
        serviceScope.launch(Dispatchers.Main) { evaluateAndroidAic(observation, threshold, tick) }
    })
    private val alarmPrefs by lazy { AlarmPreferences(this) }
    private val debugLog by lazy { PotchDebugLog(this) }
    private val serviceInstance = UUID.randomUUID().toString()
    private var startAction: String? = null
    private var diagnosticSessionId: String? = null
    private var stopRequested = false

    /**
     * Potch 수신 데이터를 CSV 파일로 저장하는 객체.
     *
     * 완성된 1초 Burst가 들어올 때마다 내부 저장소 파일에 append한다.
     */
    private var dataLogger: PotchDataLogger? = null

    /**
     * BLE로 들어온 raw byte packet을 실제 SensorData로 파싱하는 객체.
     *
     * 142B 서브 패킷 8개를 모아 1초 Burst로 만들고,
     * CRC-16 CCITT-FALSE / uint16 sequence / header 검사를 수행한다.
     */
    private var dataProcessor: PotchDataProcessor? = null

    /** 안정점수, 안정 episode, 개인 기준선 생명주기를 관리한다. */
    private var stabilityCalculator: PotchStabilitySessions? = null

    /**
     * 실제 BLE 스캔, 연결, GATT, notify 구독, 재연결을 담당하는 객체.
     */
    private var bleManager: PotchBleManager? = null

    private var isStoppingService = false
    private var isForeground = false
    private var additionalSensing: AlarmLogSession? = null
    private var additionalDeadline: Job? = null
    private var trackedAlarmSessionId: String? = null
    private var lastRecoveryScanWait: Long? = null
    private var recoveryScan: Job? = null
    private var registerDeviceWhenReady = false

    // ── 추론 파이프라인 ────────────────────────────────────────────────
    // SSE 수면 단계 추론 파이프라인은 Potch510 데이터 포맷에 맞게 수정할 때까지 비활성화한다.
    // private var inferenceManager: PotchInferenceManager? = null
    // private var windowBuffer: PotchWindowBuffer? = null
    // private var epochAccumulator: PotchEpochAccumulator? = null
    // ──────────────────────────────────────────────────────────────────

    /**
     * Service가 처음 생성될 때 호출된다.
     *
     * 실제 BLE 시작 또는 유효한 기상 윈도우 명령에서 포그라운드 상태로 전환한다.
     */
    override fun onCreate() {
        super.onCreate()
        activeService = this

        Log.i(TAG, "onCreate() - ForegroundService created")
        dataLogger?.logDebug(TAG, "onCreate() - ForegroundService created", "I")

        // ForegroundService 알림을 표시하기 위한 채널 생성
        createNotificationChannel()

        // A newly created service has no surviving GATT link for a previous sensing tail.
        val store = AlarmLogSessionStore(this)
        val previousTails = store.load().filter { it.isAdditionalSensing }
        val events = PotchSessionEvents(this)
        previousTails.forEach {
            if (store.finishAdditional(it.id, it.revision, immediate = true)) events.finish(it, "service_restarted")
        }
        events.observeActivityLifecycle(application)
        events.monitor()
        PotchSleepRecovery.syncObservation(this)
        finishClosedFiles(this)

    }

    /**
     * startForegroundService()로 Service에 명령이 들어올 때 호출된다.
     *
     * intent.action에 따라:
     * - ACTION_START: Potch 수신 시작
     * - null: Android가 START_STICKY Service를 복구한 상황일 수 있음
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAction = intent?.action

        Log.i(
            TAG,
            "onStartCommand() action=${intent?.action}, flags=$flags, startId=$startId, sessionRunning=${isSessionRunning()}"
        )
        dataLogger?.logDebug(TAG, "onStartCommand() action=${intent?.action}, flags=$flags, startId=$startId, sessionRunning=${isSessionRunning()}", "I")

        when (intent?.action) {
            ACTION_START_ALARM_RECORDING ->
                startAlarmRecording(intent.getStringExtra(PotchPostAlarmStopReceiver.EXTRA_LOG_SESSION_ID))
            ACTION_COMPANION_RECOVERY -> {
                val address = intent.getStringExtra(EXTRA_DEVICE_ADDRESS)
                val session = PotchSleepRecovery.currentSession(this)
                val trace = PotchRecoveryTrace(
                    "companion_presence",
                    intent.getStringExtra(EXTRA_CONNECTION_FLOW) ?: newPotchConnectionId(),
                    intent.getLongExtra(EXTRA_RECOVERY_REQUESTED_AT, System.currentTimeMillis())
                )
                if (address != null && session != null &&
                    session.id == intent.getStringExtra(PotchPostAlarmStopReceiver.EXTRA_LOG_SESSION_ID) &&
                    session.revision == intent.getLongExtra(EXTRA_RECOVERY_REVISION, -1L)
                ) {
                    resumeSleepConnection(session, trace, address)
                } else {
                    debugLog.connectionEvent("sleep_recovery_decision", "source=${trace.source} result=stale_request", trace.id)
                }
            }
            ACTION_UPDATE_MICRO_BPF -> {
                val low = intent.getDoubleExtra(EXTRA_MICRO_LOW_CUT, 0.5)
                val high = intent.getDoubleExtra(EXTRA_MICRO_HIGH_CUT, 5.0)

                dataProcessor?.updateMicroMovementBandPass(
                    lowCutHz = low,
                    highCutHz = high
                )

                dataLogger?.logDebug(
                    TAG,
                    "ACTION_UPDATE_MICRO_BPF low=$low high=$high",
                    "I"
                )
            }
            ACTION_TRIGGER_LED_FLASH -> {
                // 최신 펌웨어의 rx_write_cb에서 trigger_led_flash() 호출이 제거되었다.
                // 의미 없는 0x01 write를 보내지 않고 명확한 호환성 로그만 남긴다.
                val started = bleManager?.triggerLedFlash() ?: false
                dataLogger?.logDebug(
                    TAG,
                    "ACTION_TRIGGER_LED_FLASH unsupported_by_firmware=true, started=$started",
                    "W"
                )
            }

            ACTION_WRITE_COMMAND -> {
                val payload = intent.getByteArrayExtra(EXTRA_COMMAND_PAYLOAD)
                val withoutResponse = intent.getBooleanExtra(
                    EXTRA_COMMAND_WITHOUT_RESPONSE,
                    true
                )

                if (payload == null || payload.isEmpty()) {
                    dataLogger?.logDebug(
                        TAG,
                        "ACTION_WRITE_COMMAND ignored: payload is null or empty",
                        "W"
                    )
                } else {
                    // 위 null/empty 검사 이후 payload는 ByteArray로 smart cast된다.
                    val started = bleManager?.writeCommand(
                        payload = payload,
                        withoutResponse = withoutResponse
                    ) ?: false
                    dataLogger?.logDebug(
                        TAG,
                        "ACTION_WRITE_COMMAND bytes=${payload.size}, " +
                                "requestedWithoutResponse=$withoutResponse, started=$started",
                        if (started) "I" else "E"
                    )
                }
            }
            ACTION_START -> {
                isStoppingService = false
                PotchSleepRecovery.allowManualRecovery(this)

                Log.i(TAG, "ACTION_START received")
                dataLogger?.logDebug(TAG, "ACTION_START received", "I")
                // "현재 Potch 수신 세션이 진행 중"이라는 표시를 저장한다.
                // Service가 죽었다가 재시작될 때 복구 판단에 사용한다.
                markSessionRunning(true)

                // BLE 스캔/연결 시작
                startPotchReceiving()
            }

            ACTION_START_HOME_CONNECTION -> {
                if (bleManager?.hasConnectionAttempt == true) return START_STICKY
                isStoppingService = false
                PotchSleepRecovery.allowManualRecovery(this)
                registerDeviceWhenReady = false
                markSessionRunning(true)
                startPotchReceiving(useRegisteredDevice = true)
            }

            ACTION_START_DEVICE_DISCOVERY -> {
                if (bleManager?.hasConnectionAttempt == true) return START_STICKY
                isStoppingService = false
                registerDeviceWhenReady = false
                markSessionRunning(true)
                startPotchReceiving(forceDeviceDiscovery = true)
            }

            ACTION_SELECT_DEVICE -> {
                val address = intent.getStringExtra(EXTRA_DEVICE_ADDRESS)
                if (address.isNullOrBlank()) {
                    dataLogger?.logDebug(TAG, "ACTION_SELECT_DEVICE ignored: missing address", "E")
                } else {
                    registerDeviceWhenReady = true
                    val flow = intent.getStringExtra(EXTRA_CONNECTION_FLOW)
                    val started = bleManager?.selectDiscoveredDevice(address, flow) ?: false
                    if (!started) debugLog.connectionEvent("potch_selection_failed", "reason=selection_unavailable", flow)
                    if (!started) registerDeviceWhenReady = false
                }
            }

            ACTION_CANCEL_DEVICE_DISCOVERY -> cancelDeviceDiscovery()

            ACTION_REMOVE_REGISTERED_DEVICE -> {
                registerDeviceWhenReady = false
                clearRegisteredPotch()
                if (bleManager?.state?.value?.isReconnecting == true && !hasAlarmRecording()) {
                    stopPotchReceivingAndSave()
                }
                bleManager?.reportRegisteredDeviceRemoved()

                stopServiceIfIdle()
            }

            ACTION_START_ALARM_MONITORING -> {
                val alarmId = intent.getIntExtra(AlarmScheduler.EXTRA_ALARM_ID, 0)
                val targetTimeMillis =
                    intent.getLongExtra(AlarmScheduler.EXTRA_TARGET_TIME_MILLIS, 0L)
                startAlarmMonitoring(alarmId, targetTimeMillis, intent.getStringExtra(AlarmScheduler.EXTRA_RESERVATION).orEmpty())
            }

            null -> {
                Log.w(TAG, "onStartCommand() intent is null. START_STICKY restart suspected.")
                dataLogger?.logDebug(TAG, "onStartCommand() intent is null. START_STICKY restart suspected.", "W")
                /**
                 * START_STICKY Service가 Android에 의해 재생성되면
                 * intent가 null로 들어올 수 있다.
                 *
                 * 이때 SharedPreferences에 session_running=true가 남아 있으면
                 * "이전에는 수신 중이었다"고 보고 다시 Potch 수신을 시작한다.
                 */
                val session = PotchSleepRecovery.currentSession(this)
                if (session != null) {
                    resumeSleepConnection(session, PotchRecoveryTrace("START_STICKY"))
                } else if (isSessionRunning() && !hasAlarmRecording()) {
                    val hasRegisteredDevice = !getRegisteredPotchAddress().isNullOrBlank()
                    startPotchReceiving(
                        useRegisteredDevice = hasRegisteredDevice,
                        autoConnectRegisteredDevice = hasRegisteredDevice
                    )
                    Log.w(TAG, "session_running=true. Restarting Potch receiving.")
                    dataLogger?.logDebug(TAG, "session_running=true. Restarting Potch receiving.", "W")
                }else {
                    Log.w(TAG, "session_running=false. Service will not restart receiving.")
                    dataLogger?.logDebug(TAG, "session_running=false. Service will not restart receiving.", "W")
                    stopWithoutNotification()
                }
            }
        }

        /**
         * START_STICKY:
         * Service가 시스템에 의해 죽은 경우,
         * Android가 여건이 되면 Service를 다시 생성하려고 한다.
         *
         * 단, 죽어 있던 동안의 BLE 데이터는 복구할 수 없다.
         */
        if (!isForeground) {
            stopWithoutNotification()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    /**
     * Potch BLE 수신에 필요한 핵심 객체들을 초기화한다.
     *
     * 생성되는 객체:
     * - PotchDataLogger: CSV 로그 저장
     * - PotchDataProcessor: raw packet 파싱
     * - PotchBleManager: BLE 연결/수신 담당
     *
     * 이미 생성되어 있다면 중복 생성하지 않는다.
     */
    private fun initializePotchObjects() {
        if (
            dataLogger != null &&
            dataProcessor != null &&
            stabilityCalculator != null &&
            bleManager != null
        ) {
            Log.d(TAG, "initializePotchObjects() skipped - objects already initialized")
            dataLogger?.logDebug(TAG, "initializePotchObjects() skipped - objects already initialized")
            return
        }

        Log.i(TAG, "initializePotchObjects() - creating Logger, Processor, BleManager")
        dataLogger?.logDebug(TAG, "initializePotchObjects() - creating Logger, Processor, BleManager", "I")

        // CSV 로그 저장 담당
        val logger = PotchDataLogger(applicationContext)
        logger.aicReception = liveAic.reception

        // 안정 episode 후보와 개인 기준선을 앱 내부 SQLite에 저장한다.
        val stability = PotchStabilitySessions(applicationContext, logger)

        // BLE raw byte를 SensorData로 파싱하고 안정점수 계산기로 전달한다.
        val processor = PotchDataProcessor(
            dataLogger = logger,
            stabilityCalculator = stability,
            onChargerConnected = {
                serviceScope.launch {
                    additionalSensing?.let {
                        finishAdditionalSensing(this@PotchBleForegroundService, it.id, it.revision,
                            immediate = true, reason = "charger_connected")
                    }
                }
            }
        )

        // BLE 스캔/연결/notify 수신 담당
        val manager = PotchBleManager(
            context = applicationContext,
            dataProcessor = processor,
            dataLogger = logger,
            onConnectedRssi = PotchServiceStateHolder::updateConnectedRssi,
            mayReconnect = { additionalSensing == null },
            onConnectionSessionEnded = {
                liveAic.reset()
                val tail = additionalSensing
                serviceScope.launch(Dispatchers.Main.immediate) {
                    if (tail != null) {
                        finishAdditionalSensing(this@PotchBleForegroundService, tail.id, tail.revision,
                            immediate = true, reason = "ble_disconnected")
                    } else if (!isStoppingService && bleManager?.hasConnectionAttempt != true) {
                        markSessionRunning(false)
                        stopServiceIfIdle()
                    }
                }
            }
        )

        dataLogger = logger
        dataProcessor = processor
        stabilityCalculator = stability
        bleManager = manager
        serviceScope.launch(Dispatchers.Default) {
            val bytes = try {
                assets.open("androidAIC_v1.0.json").use { it.readBytes() }
            } catch (_: IOException) {
                null
            }
            liveAic.run(AicModel.load(bytes))
        }
        serviceScope.launch {
            while (isActive) {
                delay(1_000L)
                liveAic.expireIfStalled()
            }
        }
        serviceScope.launch(Dispatchers.Default) {
            var nextTick = SystemClock.elapsedRealtime() + 1_000L
            while (isActive) {
                delay((nextTick - SystemClock.elapsedRealtime()).coerceAtLeast(1L))
                synchronized(processor) {
                    val previousCount = processor.state.value.parsedSuperFrameCount
                    val readyMs = System.currentTimeMillis()
                    processor.processV640Tick()
                    liveAic.afterTick(previousCount, processor.state.value, manager.state.value.canObserveAic, readyMs)
                }
                if (PotchServiceStateHolder.sensingState.value.hasAlarmRecording) manager.checkActiveStreaming()
                val now = SystemClock.elapsedRealtime()
                nextTick += 1_000L
                if (nextTick <= now) nextTick = now + 1_000L
            }
        }
        syncAlarmLogging()
        manager.setV640SensorMode(desiredV640SensorMode())
        serviceScope.launch {
            combine(
                PotchServiceStateHolder.readyStreamingAllowed,
                alarmPrefs.observeAlarmSet(),
                ::desiredV640SensorMode
            ).collect(manager::setV640SensorMode)
        }
        serviceScope.launch {
            val alarmRecording = PotchServiceStateHolder.sensingState.map { it.hasAlarmRecording }
                .distinctUntilChanged()
            combine(
                PotchServiceStateHolder.linkSignalVisible,
                manager.state.map { it.isNotificationReady }.distinctUntilChanged(),
                alarmRecording
            ) { visible, ready, recording ->
                when {
                    !ready -> null
                    visible -> RSSI_POLL_INTERVAL_MS
                    recording -> SLEEP_DIAGNOSTICS_INTERVAL_MS
                    else -> null
                }
            }
                .distinctUntilChanged()
                .collectLatest { interval ->
                    if (interval == null) return@collectLatest
                    try {
                        while (isActive) {
                            manager.readConnectedRssi()
                            delay(interval)
                        }
                    } finally {
                        manager.clearConnectedRssi()
                    }
                }
        }
        serviceScope.launch {
            PotchServiceStateHolder.sensingState.map { it.hasAlarmRecording }.distinctUntilChanged()
                .collectLatest { recording ->
                    if (!recording) return@collectLatest
                    while (isActive) {
                        delay(SLEEP_DIAGNOSTICS_INTERVAL_MS)
                        if (isStoppingService) continue
                        val ble = manager.state.value
                        val packets = processor.state.value
                        debugLog.associateSession(diagnosticSessionId)
                        logServiceEvent("sleep_heartbeat", "connected=${ble.isConnected} " +
                            "ready=${ble.isNotificationReady} reconnecting=${ble.isReconnecting} " +
                            "mode=${ble.v640SensorMode} ${manager.linkDiagnostics()} " +
                            "validPackets=${packets.validMiniPackets} crcErrors=${packets.crcErrorCount} " +
                            "sequenceErrors=${packets.missingSequenceErrors} estimatedLostPackets=${packets.estimatedLostPacketCount}")
                        checkForLongReconnectWait(manager)
                    }
                }
        }

        Log.i(TAG, "Potch objects initialized")
        dataLogger?.logDebug(TAG, "Potch objects initialized", "I")


        // ── 추론 파이프라인 초기화 ─────────────────────────────────────
        /*
        val inference = PotchInferenceManager(applicationContext)

        val window = PotchWindowBuffer(windowSize = 5) { epochWindow ->
            // 5 에포크 완성 → 추론 실행 (백그라운드 스레드)
            serviceScope.launch(Dispatchers.Default) {
                val stage = inference.predict(epochWindow)
                PotchServiceStateHolder.updateSleepStage(stage)
            }
        }

        val accumulator = PotchEpochAccumulator { epoch ->
            window.addEpoch(epoch)
        }

        inferenceManager = inference
        windowBuffer = window
        epochAccumulator = accumulator
        */
        // ──────────────────────────────────────────────────────────────

        /**
         * BLE 상태를 계속 관찰한다.
         *
         * manager.state:
         * - isScanning
         * - isConnected
         * - isReconnecting
         * - lastError
         * - lastLog
         *
         * 이 상태를 PotchServiceStateHolder에 전달하면
         * ExperimentScreen이 collectAsState()로 화면에 표시할 수 있다.
         */
        serviceScope.launch {
            manager.state.collect { state ->
                if (isStoppingService) return@collect

                Log.d(
                    TAG,
                    "BLE state: connected=${state.isConnected}, connecting=${state.isConnecting}, scanning=${state.isScanning}, reconnecting=${state.isReconnecting}, device=${state.deviceName}, log=${state.lastLog}, error=${state.lastError}"
                )
                dataLogger?.logDebug(TAG, "BLE state: connected=${state.isConnected}, connecting=${state.isConnecting}, scanning=${state.isScanning}, reconnecting=${state.isReconnecting}, device=${state.deviceName}, log=${state.lastLog}, error=${state.lastError}")

                // Service 내부 상태를 UI에서 볼 수 있게 공용 StateHolder에 전달
                if (!state.canObserveAic) {
                    liveAic.reset()
                }
                PotchServiceStateHolder.updateBleState(state)
                stabilityCalculator?.onBleConnectionState(state.isConnected)

                if (state.isNotificationReady && registerDeviceWhenReady) {
                    val address = state.deviceAddress
                    if (!address.isNullOrBlank()) {
                        saveRegisteredPotch(address, state.deviceName)
                        manager.markTargetRegistered(address)
                        registerDeviceWhenReady = false
                    }
                }

                // BLE 상태에 따라 foreground notification 문구 변경
                updateNotification(connectionText(state))
            }
        }

        /**
         * 데이터 파서 상태를 계속 관찰한다.
         *
         * processor.state:
         * - 마지막 SensorData
         * - CRC 오류 수
         * - sequence 누락 수
         * - parsed super frame 수
         * - 최근 packet error 목록
         *
         * 이 상태 역시 UI에서 확인할 수 있도록 StateHolder에 전달한다.
         */
        var lastLoggedParsedCount = -1
        var lastLoggedSeqErr = 0
        var lastLoggedCrcErr = 0

        serviceScope.launch {
            processor.state.collect { state ->
                if (isStoppingService) return@collect
                PotchServiceStateHolder.updateProcessorState(state)

                // 새 SensorData가 파싱될 때마다 accumulator에 전달
                /*
                state.lastParsedData?.let { sensorData ->
                    serviceScope.launch(Dispatchers.Default) {
                        accumulator.process(sensorData)
                    }
                }
                */

                val hasNewError =
                    state.missingSequenceErrors != lastLoggedSeqErr ||
                            state.crcErrorCount != lastLoggedCrcErr

                val shouldLogPeriodic =
                    state.parsedSuperFrameCount > 0 &&
                            state.parsedSuperFrameCount != lastLoggedParsedCount &&
                            state.parsedSuperFrameCount % 10 == 0

                if (hasNewError || shouldLogPeriodic) {
                    val msg =
                        "Processor state: parsed=${state.parsedSuperFrameCount}, " +
                                "totalMini=${state.totalMiniPackets}, " +
                                "validMini=${state.validMiniPackets}, " +
                                "crcErr=${state.crcErrorCount}, " +
                                "seqErr=${state.missingSequenceErrors}, " +
                                "lastLog=${state.lastLog}"

                    Log.d(TAG, msg)
                    dataLogger?.logDebug(
                        TAG,
                        msg,
                        if (hasNewError) "E" else "D"
                    )

                    lastLoggedParsedCount = state.parsedSuperFrameCount
                    lastLoggedSeqErr = state.missingSequenceErrors
                    lastLoggedCrcErr = state.crcErrorCount
                }
            }
        }
    }

    /**
     * Potch BLE 수신 시작.
     *
     * 실제로는:
     * 1. 권한 확인
     * 2. 객체 초기화 확인
     * 3. bleManager.startScan() 호출
     *
     * startScan() 이후 Potch가 발견되면 BLE 연결과 notify 구독이 이어진다.
     */
    private fun startPotchReceiving(
        useRegisteredDevice: Boolean = false,
        forceDeviceDiscovery: Boolean = false,
        autoConnectRegisteredDevice: Boolean = false,
        recovery: PotchRecoveryTrace? = null
    ) {
        Log.i(TAG, "startPotchReceiving() called")

        if (!hasRequiredPermissions()) {
            Log.e(TAG, "startPotchReceiving() blocked - missing permissions")
            dataLogger?.logDebug(TAG, "startPotchReceiving() blocked - missing permissions", "E")
            dataLogger?.stopBleAndSave("Potch receiving blocked by missing permissions")
            markSessionRunning(false)
            updateNotification("Potch 권한이 부족합니다")
            stopServiceIfIdle()
            return
        }
        promoteToForeground("Potch 수신 준비 중")
        recovery?.let {
            debugLog.connectionEvent(
                "sleep_connection_recovery",
                "source=${it.source} action=register requestedAtMillis=${it.requestedAt}",
                it.id
            )
        }
        initializePotchObjects()

        Log.i(TAG, "Permissions OK. Starting BLE scan.")
        dataLogger?.logDebug(TAG, "Permissions OK. Starting BLE scan.", "I")

        // 앱 프로세스가 START_STICKY로 재생성되어도 동일 수면 session id를 재사용한다.
        stabilityCalculator?.startSession(getOrCreateStabilitySessionId())
        dataProcessor?.refreshStabilityState()
        if (forceDeviceDiscovery) {
            bleManager?.startDeviceDiscovery()
        } else if (useRegisteredDevice) {
            val registeredAddress = getRegisteredPotchAddress()
            if (!registeredAddress.isNullOrBlank()) {
                val registeredName = getSharedPreferences("potch_service", MODE_PRIVATE)
                    .getString("registered_potch_name", null)
                val started = bleManager?.connectToAddress(
                    registeredAddress,
                    registeredName,
                    autoConnect = autoConnectRegisteredDevice,
                    flow = recovery?.id
                ) ?: false
                if (started) return
                recovery?.let {
                    val error = bleManager?.state?.value?.lastError ?: "-"
                    debugLog.connectionEvent(
                        "sleep_recovery_decision", "source=${it.source} result=gatt_not_started error=$error", it.id
                    )
                }
                if (autoConnectRegisteredDevice) {
                    markSessionRunning(false)
                    stopServiceIfIdle()
                    return
                }
                clearRegisteredPotch()
            }
            bleManager?.startDeviceDiscovery()
        } else {
            bleManager?.startScan()
        }
    }

    /**
     * Potch 수신 종료 및 로그 저장.
     *
     * 중요한 점:
     * - BLE 연결/스캔/재연결 중단은 먼저 처리한다.
     * - CSV 파일 내보내기는 파일 크기가 클 수 있으므로 Dispatchers.IO에서 수행한다.
     * - 저장 완료 후 foreground 알림을 내리고 Service를 종료한다.
     */
    private fun stopPotchReceivingAndSave() {
        recordStopRequest("sensing_ended")
        isStoppingService = true
        markSessionRunning(false)
        bleManager?.stopReconnectOnly()
        stabilityCalculator?.endSession()
        clearStabilitySessionId()
        val savedPath = dataLogger?.stopBleAndSave("Potch sensing session ended")
        bleManager?.updateLogSavedState(savedPath)
        bleManager?.state?.value?.let(PotchServiceStateHolder::updateBleState)
        dataProcessor?.state?.value?.let(PotchServiceStateHolder::updateProcessorState)
        stopWithoutNotification()
    }

    private fun cancelDeviceDiscovery() {
        val state = bleManager?.state?.value ?: return
        if (!state.isDeviceSelectionRequired || bleManager?.hasConnectionAttempt == true) return
        registerDeviceWhenReady = false
        markSessionRunning(false)
        bleManager?.cancelDeviceDiscovery()
        clearStabilitySessionId()
        stopServiceIfIdle()
    }

    private fun startAlarmRecording(id: String?) {
        val session = AlarmLogSessionStore(this).load().find {
            it.id == id && it.phase == AlarmLogPhase.SCHEDULED
        } ?: return
        refreshSensing()
        if (bleManager?.hasConnectionAttempt == true || bleManager?.state?.value?.isScanning == true ||
            bleManager?.isWaitingForCompanionApproval == true
        ) return
        if (getRegisteredPotchAddress().isNullOrBlank()) return
        Log.i(TAG, "Starting Potch sensing for session ${session.id}")
        markSessionRunning(true)
        startPotchReceiving(useRegisteredDevice = true, autoConnectRegisteredDevice = true)
        // This action comes from a new user reservation. Promotion has transferred log ownership.
        if (bleManager?.hasConnectionAttempt == true) {
            PotchSleepRecovery.allowManualRecovery(this)
            PotchSleepRecovery.syncObservation(this)
        }
    }

    private fun resumeSleepConnection(
        expected: AlarmLogSession,
        trace: PotchRecoveryTrace,
        nearbyAddress: String? = null
    ) {
        fun decision(result: String) = debugLog.connectionEvent(
            "sleep_recovery_decision", "source=${trace.source} result=$result", trace.id, session = expected
        )
        if (isStoppingService) return decision("service_stopping")
        val session = PotchSleepRecovery.currentSession(this) ?: return decision("no_active_sleep")
        if (session.id != expected.id || session.revision != expected.revision) return decision("stale_session")
        if (!PotchSleepRecovery.allowsAutomaticRecovery(this, session)) return decision("user_stop")
        val address = getRegisteredPotchAddress()?.takeIf { it.isNotBlank() } ?: return decision("device_not_registered")
        if (nearbyAddress != null && (!address.equals(nearbyAddress, true) ||
                !PotchCompanionDevice.isAssociated(this, address))
        ) return decision("device_mismatch")
        val manager = bleManager
        if (manager?.hasConnectionAttempt == true) {
            if (nearbyAddress != null && manager.retryRegisteredGattAfterPresence(address, trace.id)) {
                lastRecoveryScanWait = manager.reconnectWaitStartedAt
                decision("gatt_reregistered")
            } else {
                decision(if (manager.state.value.isNotificationReady) "already_subscribed" else "existing_gatt")
            }
            return
        }
        if (manager?.state?.value?.isScanning == true || manager?.isWaitingForCompanionApproval == true) {
            return decision("device_selection_in_progress")
        }
        if (!hasRequiredPermissions()) return decision("missing_permissions")
        markSessionRunning(true)
        startPotchReceiving(useRegisteredDevice = true, autoConnectRegisteredDevice = true, recovery = trace)
    }

    private fun checkForLongReconnectWait(manager: PotchBleManager) {
        val waitStart = manager.reconnectWaitStartedAt ?: return
        if (waitStart == lastRecoveryScanWait ||
            SystemClock.elapsedRealtime() - waitStart < PotchBleManager.COMPANION_RECONNECT_WAIT_MS
        ) return
        val session = PotchSleepRecovery.currentSession(this) ?: return
        val address = getRegisteredPotchAddress() ?: return
        if (!PotchCompanionDevice.isAssociated(this, address) ||
            !PotchSleepRecovery.allowsAutomaticRecovery(this, session)
        ) return
        lastRecoveryScanWait = waitStart
        recoveryScan?.cancel()
        recoveryScan = serviceScope.launch {
            val trace = PotchRecoveryTrace("recovery_scan")
            debugLog.connectionEvent(
                "companion_recovery_scan", "state=started waitMs=${SystemClock.elapsedRealtime() - waitStart}",
                trace.id, session = session
            )
            if (manager.confirmRegisteredAdvertisement(address, trace.id)) {
                if (manager.reconnectWaitStartedAt == waitStart) resumeSleepConnection(session, trace, address)
                else debugLog.connectionEvent(
                    "sleep_recovery_decision", "source=${trace.source} result=connection_changed", trace.id,
                    session = session
                )
            }
        }
    }

    private fun hasAlarmRecording(): Boolean =
        AlarmLogSessionStore(this).load().any { it.phase != AlarmLogPhase.CLOSED }

    private fun unpairPotch(address: String) {
        val manager = bleManager
        if (manager == null || getRegisteredPotchAddress() != address || alarmPrefs.isAlarmSet() ||
            hasAlarmRecording()
        ) {
            PotchServiceStateHolder.setUnpairState(PotchUnpairState.UNAVAILABLE)
            return
        }
        PotchServiceStateHolder.setUnpairState(PotchUnpairState.IN_PROGRESS)
        manager.unpairV640(address) { result ->
            if (result == PotchUnpairState.COMPLETE || result == PotchUnpairState.UNCONFIRMED) {
                registerDeviceWhenReady = false
                clearRegisteredPotch()
                manager.reportRegisteredDeviceRemoved()
                stopPotchReceivingAndSave()
            }
            PotchServiceStateHolder.setUnpairState(result)
        }
    }

    private fun refreshSensing() {
        val store = AlarmLogSessionStore(this)
        val sessions = store.load()
        val tail = sessions.lastOrNull { it.isAdditionalSensing }
        if (tail != null && dataProcessor?.isV640Charging() == true) {
            finishAdditionalSensing(this, tail.id, tail.revision, immediate = true, reason = "charger_connected")
            return
        }
        if (tail?.id != additionalSensing?.id || tail?.revision != additionalSensing?.revision) {
            additionalDeadline?.cancel()
            additionalSensing?.let { PotchPostAlarmStopReceiver.cancel(this, it) }
            additionalSensing = tail
            additionalDeadline = tail?.let {
                serviceScope.launch {
                    var remaining = it.rawStopAtMillis - System.currentTimeMillis()
                    while (remaining > 0L) {
                        delay(remaining)
                        remaining = it.rawStopAtMillis - System.currentTimeMillis()
                    }
                    finishAdditionalSensing(this@PotchBleForegroundService, it.id, it.revision)
                }
            }
        }
        val hasRecording = sessions.any { it.phase != AlarmLogPhase.CLOSED }
        val shouldEnd = !hasRecording && sessions.any { it.phase == AlarmLogPhase.CLOSED }
        PotchServiceStateHolder.setSensingState(hasRecording, tail != null)
        if (shouldEnd) {
            recordStopRequest("sensing_ended")
            isStoppingService = true
            markSessionRunning(false)
        }
        syncAlarmLogging()
        if (shouldEnd) {
            stopPotchReceivingAndSave()
            return
        }
        bleManager?.setV640SensorMode(desiredV640SensorMode())
        updateNotification(bleManager?.state?.value?.let(::connectionText) ?: "Potch 대기 중")
        if (!hasRecording) stopServiceIfIdle()
    }

    private fun desiredV640SensorMode(
        allowReadyStreaming: Boolean = PotchServiceStateHolder.readyStreamingAllowed.value,
        alarmSet: Boolean = alarmPrefs.isAlarmSet()
    ): PotchV640SensorMode {
        // Allow measurement before the server session is available and during the post-alarm recording tail.
        val now = System.currentTimeMillis()
        val measuringSleep = alarmSet || AlarmLogSessionStore(this).load().any { it.recordsRaw(now) }
        return PotchV640SensorMode.target(allowReadyStreaming, measuringSleep)
    }

    private fun syncAlarmLogging() {
        val store = AlarmLogSessionStore(this)
        val sessions = store.load()
        PotchSleepRecovery.syncObservation(this)
        if (sessions.none { it.phase == AlarmLogPhase.SCHEDULED || it.phase == AlarmLogPhase.RINGING }) {
            recoveryScan?.cancel()
        }
        val recordingId = sessions.lastOrNull { it.phase != AlarmLogPhase.CLOSED }?.id
        if (recordingId != null) {
            diagnosticSessionId = recordingId
            debugLog.associateSession(recordingId)
        }
        PotchServiceStateHolder.setSensingState(recordingId != null, additionalSensing != null)
        val logger = dataLogger
        if (logger == null) {
            finishClosedFiles(this)
            return
        }
        val desired = sessions.lastOrNull { it.recordsStability }
        val currentId = logger.stabilitySessionId
        val startsDistinctSleep = recordingId != null && recordingId != trackedAlarmSessionId
        if (startsDistinctSleep || currentId != desired?.id) {
            val ending = sessions.find { it.id == currentId }
            val boundary = ending?.stabilityStopAtMillis?.takeIf { it > 0L }
                ?: desired?.startedAtMillis ?: System.currentTimeMillis()
            if (recordingId != null && startsDistinctSleep) {
                stabilityCalculator?.endSession(boundary)
                stabilityCalculator?.startSession(recordingId)
                dataProcessor?.reset(keepHardware = true)
            } else {
                stabilityCalculator?.checkpointLogWindow(boundary)
            }
        }
        if (recordingId != trackedAlarmSessionId) liveAic.reset()
        trackedAlarmSessionId = recordingId
        logger.syncAlarmFiles(sessions)
        val closed = sessions.filter { it.phase == AlarmLogPhase.CLOSED }
        closed.forEach {
            PotchSessionEvents(this).finish(it, "sensing_ended")
            PotchPostAlarmStopReceiver.cancel(this, it)
        }
        store.removeFinished(closed.filter { !it.usesBundle || PotchSessionBundles.finish(this, it) }.map { it.id }.toSet())
    }

    private fun promoteToForeground(text: String) {
        val wasForeground = isForeground
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val hasBluetoothPermission = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            // Do not start a connected-device FGS without its permission for a file-only alarm session.
            val type = if (hasBluetoothPermission) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            startForeground(NOTIFICATION_ID, notification, type)
        } else startForeground(NOTIFICATION_ID, notification)
        isForeground = true
        stopRequested = false
        debugLog.start()
        diagnosticSessionId = AlarmLogSessionStore(this).load().lastOrNull { it.phase != AlarmLogPhase.CLOSED }?.id
        debugLog.associateSession(diagnosticSessionId)
        logServiceEvent(
            if (wasForeground) "foreground_updated" else "foreground_started",
            "action=${startAction ?: "START_STICKY"} sessionRunning=${isSessionRunning()} notification=$text"
        )
    }

    private fun logServiceEvent(event: String, detail: String) {
        debugLog.log(TAG, "event=$event pid=${Process.myPid()} service=$serviceInstance " +
            "session=${diagnosticSessionId ?: "-"} $detail")
    }

    private fun recordStopRequest(reason: String) {
        if (stopRequested) return
        stopRequested = true
        logServiceEvent("service_stop_requested", "reason=$reason foreground=$isForeground " +
            (bleManager?.linkDiagnostics() ?: ""))
    }

    private fun stopServiceIfIdle() {
        if (!isSessionRunning() && !isAlarmMonitoringActive() && additionalSensing == null) stopWithoutNotification()
    }

    private fun stopWithoutNotification() {
        recordStopRequest("stop_self")
        isStoppingService = true
        isForeground = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        stopSelf()
    }

    /**
     * Service가 종료될 때 호출된다.
     *
     * 여기서 BLE 연결과 coroutine을 정리한다.
     *
     * 주의:
     * 정상 종료뿐만 아니라 시스템에 의해 Service가 종료될 때도 호출될 수 있다.
     */
    override fun onDestroy() {
        logServiceEvent(
            "service_destroyed",
            "stopRequested=$stopRequested foreground=$isForeground sessionRunning=${isSessionRunning()}"
        )
        isStoppingService = true
        dataLogger?.aicReception = null
        liveAic.close()
        serviceScope.cancel()
        additionalSensing?.let {
            val store = AlarmLogSessionStore(this)
            if (store.finishAdditional(it.id, it.revision, immediate = true)) {
                PotchSessionEvents(this).finish(it, "service_stopped")
                markSessionRunning(false)
                syncAlarmLogging()
                dataLogger?.stopBleAndSave("Potch service ended during additional sensing")
            }
        }
        if (activeService === this) {
            activeService = null
            PotchServiceStateHolder.setSensingState(false, false)
            if (PotchServiceStateHolder.unpairState.value == PotchUnpairState.IN_PROGRESS) {
                PotchServiceStateHolder.setUnpairState(PotchUnpairState.FAILED)
            }
        }
        Log.w(TAG, "onDestroy() - ForegroundService destroyed")
        dataLogger?.logDebug(TAG, "onDestroy() - ForegroundService destroyed", "W")
        // 정상 종료 경로에서 이미 호출됐다면 endSession()은 no-op summary를 반환한다.
        // 시스템 종료 경로에서는 현재까지 완성된 안정 episode를 가능한 범위에서 보존한다.
        runCatching { stabilityCalculator?.endSession() }

        // BLE 스캔/연결/GATT 자원 정리
        bleManager?.close()
        dataLogger?.closeHandlesForRecovery()
        if (stopRequested && !isSessionRunning() && !hasAlarmRecording()) {
            runCatching {
                debugLog.finish("Potch foreground service stopped") { PotchLogExporter.enqueue(this, it.name) }
            }.onFailure { Log.w(TAG, "Unable to finish Potch debug log", it) }
        }

        super.onDestroy()
    }

    /**
     * Bound Service를 사용하지 않으므로 null 반환.
     *
     * 현재 구조는 bindService가 아니라 startForegroundService 방식이다.
     */
    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * ForegroundService에 표시할 notification 생성.
     *
     * 기능:
     * 알림 본문은 MainActivity에서 눌렀을 당시의 알람 상태에 맞는 화면을 연다.
     * 추가 센싱 중에는 "지금 저장하고 종료" 버튼을 제공한다.
     */
    private fun buildNotification(contentText: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            action = MainActivity.ACTION_OPEN_POTCH_NOTIFICATION
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

        val openAppPendingIntent = PendingIntent.getActivity(
            this,
            3001,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("알람의 정석")
            .setContentText(contentText)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

            // 알림 클릭 시 앱 열기
            .setContentIntent(openAppPendingIntent)

            // 사용자가 직접 종료하기 전까지 계속 떠 있는 알림
            .setOngoing(true)

            // 알림 내용 갱신 시 매번 소리/진동이 나지 않게 함
            .setOnlyAlertOnce(true)

        additionalSensing?.let {
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "지금 저장하고 종료",
                PotchPostAlarmStopReceiver.saveNowIntent(this, it)
            )
        }
        return builder.build()
    }

    /**
     * foreground notification의 문구를 갱신한다.
     *
     * 같은 NOTIFICATION_ID로 notify하면 기존 알림이 새 내용으로 업데이트된다.
     */
    private fun updateNotification(contentText: String) {
        if (isStoppingService || !isForeground) return
        val manager = getSystemService(NotificationManager::class.java)
        val text = if (additionalSensing != null) "추가 센싱 중" else contentText
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun connectionText(state: PotchBleState): String = when {
        state.isNotificationReady && state.v640SensorMode == PotchV640SensorMode.READY_IDLE ->
            "Potch 연결됨 · 센서 대기 중"
        state.isNotificationReady -> "Potch 연결됨 · 데이터 수신 중"
        state.isReconnecting -> "Potch 자동 재연결 대기 중"
        state.isScanning -> "Potch 검색 중"
        state.isConnecting || state.isConnected -> "Potch 연결 중"
        else -> "Potch 대기 중"
    }

    /**
     * NotificationChannel 생성.
     *
     * Android 8.0 이상에서는 NotificationChannel이 없으면 알림이 표시되지 않는다.
     *
     * IMPORTANCE_LOW:
     * - 지속 알림은 표시하되, 너무 방해되지 않게 낮은 중요도로 설정한다.
     */
    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Potch BLE 수신",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Potch 수면 데이터 수신 상태"
        }

        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    /**
     * Potch BLE 수신에 필요한 권한이 모두 허용되었는지 확인한다.
     *
     * Android 12 이상:
     * - BLUETOOTH_SCAN
     * - BLUETOOTH_CONNECT
     *
     * Android 11 이하:
     * - ACCESS_FINE_LOCATION
     *
     * Android 13 이상:
     * - POST_NOTIFICATIONS
     *
     * 이 권한들은 Manifest에 선언하는 것뿐 아니라,
     * 런타임에서 사용자가 허용해야 실제로 granted 상태가 된다.
     */
    private fun hasRequiredPermissions(): Boolean {
        val hasBluetoothPermissions = PotchSleepRecovery.hasBluetoothPermissions(this)
        val hasNotificationPermission = PotchSleepRecovery.hasNotificationPermission(this)

        Log.d(
            TAG,
            "Permission check: bluetooth=$hasBluetoothPermissions, notification=$hasNotificationPermission"
        )
        dataLogger?.logDebug(TAG, "Permission check: bluetooth=$hasBluetoothPermissions, notification=$hasNotificationPermission")

        return hasBluetoothPermissions && hasNotificationPermission
    }

    private fun getOrCreateStabilitySessionId(): String {
        val preferences = getSharedPreferences("potch_service", MODE_PRIVATE)
        val existing = preferences.getString("stability_session_id", null)
        if (!existing.isNullOrBlank()) return existing

        val created = UUID.randomUUID().toString()
        preferences.edit { putString("stability_session_id", created) }
        return created
    }

    private fun clearStabilitySessionId() {
        getSharedPreferences("potch_service", MODE_PRIVATE)
            .edit { remove("stability_session_id") }
    }

    private fun getRegisteredPotchAddress(): String? = PotchSleepRecovery.registeredAddress(this)

    private fun saveRegisteredPotch(address: String, name: String?) {
        val previous = getRegisteredPotchAddress()
        getSharedPreferences("potch_service", MODE_PRIVATE)
            .edit(commit = true) {
                putString("registered_potch_address", address)
                putString("registered_potch_name", name)
            }
        if (previous != null && !previous.equals(address, true)) {
            PotchCompanionDevice.removeAssociation(this, previous)
        }
        PotchSleepRecovery.syncObservation(this)
        dataLogger?.logConnectionEvent(
            event = "device_registered",
            message = "Registered Potch name=${name ?: "Potch"}, address=$address"
        )
    }

    private fun clearRegisteredPotch() {
        val previous = getRegisteredPotchAddress()
        getSharedPreferences("potch_service", MODE_PRIVATE)
            .edit(commit = true) {
                remove("registered_potch_address")
                remove("registered_potch_name")
            }
        previous?.let { PotchCompanionDevice.removeAssociation(this, it) }
    }

    /**
     * 현재 Potch 수신 세션이 진행 중인지 SharedPreferences에 저장한다.
     *
     * 이 값은 Service가 시스템에 의해 죽었다가 START_STICKY로 재시작될 때 사용한다.
     *
     * running = true:
     * - 사용자가 Potch 연결을 시작한 상태
     *
     * running = false:
     * - 사용자가 종료 및 저장을 누른 상태
     */
    private fun markSessionRunning(running: Boolean) {
        getSharedPreferences("potch_service", MODE_PRIVATE)
            .edit(commit = !running) {
                putBoolean("session_running", running)
            }
    }

    /**
     * 이전에 Potch 수신 세션이 진행 중이었는지 확인한다.
     *
     * onStartCommand(intent = null) 상황에서 이 값이 true이면,
     * Android가 Service를 복구한 것으로 보고 다시 Potch 수신을 시작한다.
     */
    private fun isSessionRunning(): Boolean {
        return getSharedPreferences(SERVICE_PREFS, MODE_PRIVATE)
            .getBoolean("session_running", false)
    }

    private fun startAlarmMonitoring(alarmId: Int, targetTimeMillis: Long, token: String) {
        val alarmPreferences = AlarmPreferences(this)
        val now = System.currentTimeMillis()
        val isCurrentReservation =
            targetTimeMillis > now &&
                alarmPreferences.scheduled()?.matches(alarmId, targetTimeMillis, token) == true

        if (!isCurrentReservation) {
            Log.w(
                "WTF",
                "Potch 모니터링 요청 거부: alarmId=$alarmId, target=$targetTimeMillis, " +
                    "now=$now, hasAlarm=${alarmPreferences.isAlarmSet()}, " +
                    "savedTarget=${alarmPreferences.getScheduledTriggerTimeMillis()}"
            )
            Log.w(TAG, "Ignoring stale Potch alarm monitor request: target=$targetTimeMillis")
            dataLogger?.logDebug(
                TAG,
                "Ignoring stale Potch alarm monitor request: target=$targetTimeMillis",
                "W"
            )
            if (!isSessionRunning() && !isAlarmMonitoringActive()) {
                recordStopRequest("stale_alarm_monitor_request")
                stopSelf()
            }
            return
        }

        val preferences = getSharedPreferences(SERVICE_PREFS, MODE_PRIVATE)
        val isSameMonitor =
            preferences.getBoolean(KEY_ALARM_MONITORING_ACTIVE, false) &&
                preferences.getString(KEY_MONITORED_TOKEN, "").orEmpty() == token &&
                preferences.getInt(KEY_MONITORED_ALARM_ID, 0) == alarmId &&
                preferences.getLong(KEY_MONITORED_TARGET_TIME, 0L) == targetTimeMillis

        if (!isSameMonitor) {
            preferences.edit {
                putBoolean(KEY_ALARM_MONITORING_ACTIVE, true)
                putString(KEY_MONITORED_TOKEN, token)
                putInt(KEY_MONITORED_ALARM_ID, alarmId)
                putLong(KEY_MONITORED_TARGET_TIME, targetTimeMillis)
                putBoolean(KEY_ALARM_MONITOR_OWNS_SESSION, false)
            }
        }

        isStoppingService = false
        // Wait for a newly completed observation. Never replay the UI state.
        if (isForeground) updateNotification("Potch 각성점수 모니터링 중")
        else promoteToForeground("Potch 각성점수 모니터링 중")
        PotchServiceStateHolder.setSensingState(hasAlarmRecording(), additionalSensing != null)
        PotchSleepRecovery.currentSession(this)?.let { resumeSleepConnection(it, PotchRecoveryTrace("wake_window")) }
        alarmPreferences.scheduled()?.let {
            AicLogFiles.record(this, it, "MONITOR_STARTED", PotchServiceStateHolder.androidAic.value.status.name)
        }
        Log.i(TAG, "Potch alarm monitoring armed: alarmId=$alarmId target=$targetTimeMillis")
        Log.i(
            "WTF",
            "Potch 각성점수 모니터링 시작: alarmId=$alarmId, " +
                "targetTimeMillis=$targetTimeMillis, ownsSession=${preferences.getBoolean(KEY_ALARM_MONITOR_OWNS_SESSION, false)}"
        )
    }

    private fun stopAlarmMonitoring(expectedTargetTimeMillis: Long, token: String) {
        val preferences = getSharedPreferences(SERVICE_PREFS, MODE_PRIVATE)
        if (!preferences.getBoolean(KEY_ALARM_MONITORING_ACTIVE, false) ||
                preferences.getString(KEY_MONITORED_TOKEN, "").orEmpty() != token) return

        val monitoredTarget = preferences.getLong(KEY_MONITORED_TARGET_TIME, 0L)
        if (expectedTargetTimeMillis > 0L && expectedTargetTimeMillis != monitoredTarget) return

        val ownsSession = preferences.getBoolean(KEY_ALARM_MONITOR_OWNS_SESSION, false)
        Log.i(
            "WTF",
            "Potch 각성점수 모니터링 종료: monitoredTarget=$monitoredTarget, " +
                "expectedTarget=$expectedTargetTimeMillis, ownsSession=$ownsSession"
        )
        preferences.edit {
            remove(KEY_ALARM_MONITORING_ACTIVE)
            remove(KEY_MONITORED_ALARM_ID)
            remove(KEY_MONITORED_TOKEN)
            remove(KEY_MONITORED_TARGET_TIME)
            remove(KEY_ALARM_MONITOR_OWNS_SESSION)
        }

        updateNotification("Potch 데이터 수신 중")
    }

    private suspend fun evaluateAndroidAic(observation: Observation, threshold: Double, tickMs: Long) {
        val booking = alarmPrefs.scheduled() ?: return
        if (booking.token.isEmpty() || observation.readyMs < booking.armedAt) return
        fun decision(reason: String) = AicLogFiles.record(
            this, booking, "DECISION", reason, observation, threshold, tickMs)
        if (alarmPrefs.attempted(booking)) return decision("ALREADY_ATTEMPTED")
        val monitor = getSharedPreferences(SERVICE_PREFS, MODE_PRIVATE)
        fun current() = activeService === this && !isStoppingService &&
            bleManager?.state?.value?.canObserveAic == true && liveAic.isCurrent(observation) &&
            alarmPrefs.scheduled() == booking && isAlarmMonitoringActive() &&
            monitor.getString(KEY_MONITORED_TOKEN, null) == booking.token &&
            monitor.getInt(KEY_MONITORED_ALARM_ID, 0) == booking.id &&
            monitor.getLong(KEY_MONITORED_TARGET_TIME, 0L) == booking.target
        if (!current()) return decision(when {
            observation.readyMs < booking.target - AlarmScheduler.MONITORING_WINDOW_MILLIS -> "BEFORE_WINDOW"
            System.currentTimeMillis() >= booking.target -> "DEADLINE_DUE"
            !liveAic.isCurrent(observation) -> "OBSERVATION_EXPIRED"
            bleManager?.state?.value?.canObserveAic != true -> "INACTIVE_STREAM"
            else -> "MONITOR_NOT_ACTIVE"
        })
        val alarm = alarmPrefs.loadAlarm()
        if (!alarm.vibrationEnabled && (alarm.volume <= 0 || alarm.ringtoneUri.isBlank())) return decision("OUTPUT_DISABLED")
        runCatching {
            PotchAlarmTriggerPolicy.dispatch(
                booking, observation, threshold, tickMs, System::currentTimeMillis,
                SystemClock::elapsedRealtime, ::current, { alarmPrefs.markAttempt(booking) }, ::decision
            ) { valid ->
                AlarmReceiver.tryEarly(this, booking, valid)
            }
        }.onFailure {
            decision("EARLY_ERROR")
            Log.e(TAG, "androidAIC early delivery failed", it)
        }
    }

    private fun isAlarmMonitoringActive(): Boolean =
        getSharedPreferences(SERVICE_PREFS, MODE_PRIVATE)
            .getBoolean(KEY_ALARM_MONITORING_ACTIVE, false)
}
