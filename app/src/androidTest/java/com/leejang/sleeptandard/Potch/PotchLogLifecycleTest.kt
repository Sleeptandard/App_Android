package com.leejang.sleeptandard.Potch

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.leejang.sleeptandard.ClassFile.PotchAlarmMonitorReceiver
import com.leejang.sleeptandard.ClassFile.PotchPostAlarmStopReceiver
import com.leejang.sleeptandard.ClassFile.User
import com.leejang.sleeptandard.Prefs.AlarmPreferences
import com.leejang.sleeptandard.Prefs.UserInfoPreferences
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.IDN
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.ZipFile

class PotchLogLifecycleTest {
    private lateinit var context: Context
    private lateinit var directory: File
    private val loggers = mutableListOf<PotchDataLogger>()
    private val exported = mutableSetOf<String>()
    private val preferences = mutableListOf<SharedPreferences>()
    private val session = AlarmLogSession("alarm-test", 1, 900_000L, 1_000L)
    private val packet = ByteArray(142) { it.toByte() }

    @Before fun setUp() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val prefix = "log-test-${UUID.randomUUID()}"
        directory = File(base.cacheDir, prefix).apply { mkdirs() }
        context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = directory
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                base.getSharedPreferences("$prefix-$name", mode).also { preferences.add(it) }
        }
    }

    private fun logger() = PotchDataLogger(context) { exported.add(it.name) }.also(loggers::add)

    // Files created by the previous app version remain readable and can still finish recording.
    private fun legacyScheduled(now: Long, target: Long): AlarmLogSession {
        val row = JSONObject().put("id", "local-test-${UUID.randomUUID()}").put("alarmId", 1)
            .put("target", target).put("started", now).put("phase", "SCHEDULED").put("serverId", JSONObject.NULL)
        check(context.getSharedPreferences("alarm_log_sessions", Context.MODE_PRIVATE).edit()
            .putString("sessions", JSONArray().put(row).toString()).commit())
        return AlarmLogSessionStore(context).load().single()
    }

    @After fun cleanUp() {
        loggers.forEach { it.closeHandlesForRecovery() }
        preferences.forEach { it.edit().clear().commit() }
        // Only the unique test-owned cache directory is removed.
        directory.deleteRecursively()
    }

    @Test fun bleOnlyDoesNotCreateAlarmFiles() {
        val logger = logger()
        logger.startBleLogging()
        logger.logRawPacket(2_000L, packet)
        assertNull(logger.getWorkingDebugLogPath())
        assertTrue(File(directory, "diagnostics/ble_diagnostics.log").isFile)
        assertNull(logger.getWorkingLogPath())
        assertNull(logger.getWorkingStabilityEpisodeLogPath())
    }

    @Test fun deletingSelectedLogsPreservesActiveFilesAndUnselectedLogs() {
        val now = System.currentTimeMillis()
        val active = legacyScheduled(now, now + 60_000L)
        val logger = logger()
        logger.syncAlarmFiles(listOf(active), now)
        logger.startBleLogging()
        logger.logRawPacket(now, packet)
        logger.logDpAndScores(now, ArousalState())
        val logDirectory = File(directory, PotchDataLogger.INTERNAL_LOG_DIR_NAME)
        val recording = PotchDataLogger.listInternalLogFiles(context).map { it.name }
        assertEquals(4, recording.size)
        val selected = File(logDirectory, "finished.csv").apply { writeText("selected") }
        val unselected = File(logDirectory, "keep.txt").apply { writeText("unselected") }

        assertEquals(0, PotchDataLogger.deleteSelectedInternalLogFiles(context, emptyList()).deleted)
        val result = PotchDataLogger.deleteSelectedInternalLogFiles(context, recording + selected.name)

        assertEquals(1, result.deleted)
        assertEquals(recording.size, result.recording)
        assertFalse(selected.exists())
        assertTrue(unselected.exists())
        assertTrue(recording.all { File(logDirectory, it).exists() })
    }

    @Test fun alarmFilesResumeAtSamePathAndKeepTimestampGapAfterRecovery() {
        val first = logger()
        first.syncAlarmFiles(listOf(session), 1_000L)
        first.logRawPacket(2_000L, packet)
        val path = first.getWorkingLogPath()!!
        first.closeHandlesForRecovery()
        val restored = logger()
        restored.syncAlarmFiles(listOf(session), 10_000L)
        restored.logRawPacket(10_000L, packet)
        assertEquals(path, restored.getWorkingLogPath())
        val bytes = File(path).readBytes()
        assertEquals(300, bytes.size)
        assertEquals(2_000L, ByteBuffer.wrap(bytes, 0, 8).order(ByteOrder.LITTLE_ENDIAN).long)
        assertEquals(10_000L, ByteBuffer.wrap(bytes, 150, 8).order(ByteOrder.LITTLE_ENDIAN).long)
        assertArrayEquals(packet, bytes.copyOfRange(8, 150))
        assertArrayEquals(packet, bytes.copyOfRange(158, 300))
    }

    @Test fun manualBleStopDoesNotCloseRawOrStability() {
        val logger = logger()
        logger.syncAlarmFiles(listOf(session), 1_000L)
        logger.startBleLogging()
        logger.logRawPacket(1_100L, packet)
        val raw = logger.getWorkingLogPath()
        val stability = logger.getWorkingStabilityEpisodeLogPath()
        logger.stopBleAndSave("test manual stop")
        assertNull(logger.getWorkingDebugLogPath())
        assertEquals(raw, logger.getWorkingLogPath())
        assertEquals(stability, logger.getWorkingStabilityEpisodeLogPath())
        assertEquals(1, exported.size)
    }

    @Test fun cancellationClosesAlarmFilesButKeepsBle() {
        val logger = logger()
        logger.syncAlarmFiles(listOf(session), 1_000L)
        logger.startBleLogging()
        logger.logRawPacket(1_100L, packet)
        val canceled = session.copy(phase = AlarmLogPhase.CLOSED)
        logger.syncAlarmFiles(listOf(canceled), 2_000L)
        assertNull(logger.getWorkingLogPath())
        assertNull(logger.getWorkingStabilityEpisodeLogPath())
        assertNotNull(logger.getWorkingDebugLogPath())
        assertEquals(2, exported.size)
    }

    @Test fun bleIdentitySurvivesLoggerRecreation() {
        val first = logger()
        first.syncAlarmFiles(listOf(session), session.startedAtMillis)
        first.startBleLogging()
        val path = first.getWorkingDebugLogPath()
        first.closeHandlesForRecovery()
        val restored = logger()
        restored.startBleLogging()
        assertEquals(path, restored.getWorkingDebugLogPath())
        assertTrue(exported.isEmpty())
    }

    @Test fun processExitIsWrittenOnceToThePreviousDebugLogBeforeResuming() {
        val original = logger()
        original.syncAlarmFiles(listOf(session), session.startedAtMillis)
        original.startBleLogging()
        val file = File(requireNotNull(original.getWorkingDebugLogPath()))
        val previousPid = 5123
        val startedAt = 10_000L
        assertTrue(context.getSharedPreferences("potch_log_files", Context.MODE_PRIVATE).edit()
            .putString("ble_owner", "previous-process")
            .putInt("ble_owner_pid", previousPid)
            .putLong("ble_owner_since", startedAt)
            .putString("ble_owner_session", session.id)
            .commit())

        var exitLookups = 0
        val recovery = PotchDebugLog(context) { _, pid, since ->
            assertEquals(previousPid, pid)
            assertEquals(startedAt, since)
            exitLookups++
            PotchDebugLog.ProcessExit(12_000L, 2, 9, 125, "system exit\ndescription")
        }
        recovery.recoverPreviousExit()
        recovery.recoverPreviousExit()
        recovery.start()
        val resumed = logger()
        assertEquals(file.absolutePath, resumed.getWorkingDebugLogPath())
        resumed.stopBleAndSave("test normal shutdown")
        recovery.recoverPreviousExit()

        val lines = file.readLines()
        val exit = lines.single { "event=process_exit " in it }
        assertEquals(1, exitLookups)
        assertTrue("previousPid=$previousPid session=${session.id}" in exit)
        assertTrue("exitAtMillis=12000 reason=2 status=9 importance=125 reasonName=SIGNALED" in exit)
        assertTrue("description=system exit description" in exit)
        assertTrue(lines.indexOf(exit) < lines.indexOfFirst { "resumedLog=true" in it })
        assertTrue("message=test normal shutdown" in lines.last())
        assertEquals(setOf(file.name), exported)
        assertNull(resumed.getWorkingDebugLogPath())
    }

    @Test fun onlyAUserStopOfThePreviousSleepOwnerBlocksAutomaticRecovery() {
        val original = logger()
        original.syncAlarmFiles(listOf(session), session.startedAtMillis)
        original.startBleLogging()
        val prefs = context.getSharedPreferences("potch_log_files", Context.MODE_PRIVATE)
        assertTrue(prefs.edit()
            .putString("ble_owner", "previous-process")
            .putInt("ble_owner_pid", 5123)
            .putLong("ble_owner_since", 10_000L)
            .putString("ble_owner_session", session.id)
            .commit())
        var reason = ApplicationExitInfo.REASON_USER_REQUESTED
        val recovery = PotchDebugLog(context) { _, pid, since ->
            assertEquals(5123, pid)
            assertEquals(10_000L, since)
            PotchDebugLog.ProcessExit(12_000L, reason, 9, 125, null)
        }
        assertFalse(recovery.previousOwnerWasStoppedByUser("different-sleep"))
        assertTrue(recovery.previousOwnerWasStoppedByUser(session.id))
        reason = ApplicationExitInfo.REASON_SIGNALED
        assertFalse(recovery.previousOwnerWasStoppedByUser(session.id))
    }

    @Test fun connectionEventsKeepRecoveryAndGattIdsInTheActiveDebugTxt() {
        val debug = PotchDebugLog(context)
        debug.connectionEvent("companion_presence", "state=appeared", "early", session = session)
        assertNull(debug.path())

        debug.start(legacyRecording = true)
        debug.associateSession(session.id)
        val flow = "recovery-1"
        val firstGatt = "gatt-1"
        val secondGatt = "gatt-2"
        debug.connectionEvent("companion_presence", "state=appeared", flow, session = session.copy(revision = 2))
        debug.connectionEvent("companion_gatt_reregistered", "waitMs=185000", flow, firstGatt)
        debug.connectionEvent("notify_subscribed", "autoConnect=true", flow, secondGatt)
        debug.connectionEvent("companion_recovery_scan", "error=old\ncallback", flow, secondGatt)

        val lines = File(requireNotNull(debug.path())).readLines().filter { "flow=$flow" in it }
        assertEquals(4, lines.size)
        assertTrue(lines.all { "pid=${android.os.Process.myPid()} session=${session.id} " in it })
        assertTrue("event=companion_presence " in lines[0] && "revision=2 " in lines[0])
        assertTrue("event=companion_gatt_reregistered " in lines[1] && "gatt=$firstGatt " in lines[1])
        assertTrue("event=notify_subscribed " in lines[2] && "gatt=$secondGatt " in lines[2])
        assertTrue(lines[3].endsWith("error=old callback"))
    }

    @Test fun sessionMetadataAndStabilityIdentitySurviveRecreation() {
        val store = AlarmLogSessionStore(context)
        val now = System.currentTimeMillis()
        val local = legacyScheduled(now, now + 3_600_000L)
        val serverId = UUID.randomUUID().toString()
        val active = store.bindServerSession(local.id, serverId).single()
        assertEquals(local.id, active.id)
        assertEquals(serverId, active.serverSessionId)
        val first = logger()
        first.syncAlarmFiles(listOf(active))
        val path = first.getWorkingStabilityEpisodeLogPath()
        first.logRawPacket(active.startedAtMillis, packet)
        val rawPath = first.getWorkingLogPath()
        first.closeHandlesForRecovery()
        store.ring(active.alarmId, active.targetTimeMillis)
        val dismissed = store.dismiss(active.id, connected = true)!!
        assertEquals(dismissed, AlarmLogSessionStore(context).load().last())
        val restored = logger()
        assertEquals(path, restored.getWorkingStabilityEpisodeLogPath())
        restored.syncAlarmFiles(listOf(dismissed))
        assertNull(restored.getWorkingStabilityEpisodeLogPath())
        assertTrue(File(path!!).name in exported)
        restored.logRawPacket(dismissed.stabilityStopAtMillis, packet)
        assertEquals(rawPath, restored.getWorkingLogPath())
    }

    @Test fun cancelAndRearmAppendV640AndCombinedCsvToTheOriginalFiles() {
        val logger = logger()
        val processor = PotchDataProcessor(dataLogger = logger)
        val now = System.currentTimeMillis()
        val original = session.copy(startedAtMillis = now, alarmSetAtMillis = now)
        logger.syncAlarmFiles(listOf(original), now)
        processor.processIncomingData(sensorPacket(0x6E, 163))
        processor.processV640Tick()
        val frame = requireNotNull(processor.state.value.v640Frame)
        val score = processor.state.value.arousalState
        val raw = File(requireNotNull(logger.getWorkingLogPath()))
        val initialBytes = raw.length()
        val firstFiles = PotchDataLogger.listInternalLogFiles(context).map { it.name }.toSet()

        val tail = AlarmLogSessionPolicy.cancel(listOf(original), original.targetTimeMillis,
            now + 1_000L, connected = true).single()
        logger.syncAlarmFiles(listOf(tail), now + 1_000L)
        logger.logV640RawPacket(now + 1_500L, sensorPacket(0x6E, 163))
        logger.logDpAndScores(now + 1_500L, score, frame, 64)
        val resumed = AlarmLogSessionPolicy.schedule(listOf(tail), 1, now + 60_000L,
            now + 2_000L, "new-id", connected = true)
        logger.syncAlarmFiles(resumed, now + 2_000L)
        logger.logV640RawPacket(now + 2_500L, sensorPacket(0x6E, 163))
        logger.logDpAndScores(now + 2_500L, score, frame, 64)

        assertEquals(raw.absolutePath, logger.getWorkingLogPath())
        assertEquals(initialBytes + 2 * (163 + 10), raw.length())
        assertEquals(firstFiles, PotchDataLogger.listInternalLogFiles(context).map { it.name }.toSet())
        val csv = raw.resolveSibling(PotchDpScoreLog.fileName(now))
        assertEquals(4, csv.readLines().size)
        assertEquals((now + 2_500L).toString(), csv.readLines().last().substringBefore(','))
        assertTrue(exported.isEmpty())
    }

    @Test fun bindingServerIdKeepsWorkingFileAndUsesUploadNameAtClosure() {
        val logger = logger()
        val local = session.copy(id = "local-${UUID.randomUUID()}", serverSessionId = null)
        logger.syncAlarmFiles(listOf(local), 1_000L)
        logger.logRawPacket(2_000L, packet)
        val raw = File(requireNotNull(logger.getWorkingLogPath()))
        val bound = local.copy(serverSessionId = UUID.randomUUID().toString())
        logger.syncAlarmFiles(listOf(bound), 3_000L)
        assertEquals(raw.absolutePath, logger.getWorkingLogPath())
        logger.syncAlarmFiles(listOf(bound.close(4_000L)), 4_000L)
        val uploaded = raw.resolveSibling(raw.name.replace(local.id, requireNotNull(bound.serverSessionId)))
        assertFalse(raw.exists())
        assertTrue(uploaded.name in exported)
        assertArrayEquals(packet, uploaded.readBytes().copyOfRange(8, 150))
    }

    @Test fun notificationSaveStopsServiceAndStaleRequestsCannotPostItAgain() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val manager = app.getSystemService(NotificationManager::class.java)
        val activityManager = app.getSystemService(ActivityManager::class.java)
        val alarmPrefs = AlarmPreferences(app)
        val store = AlarmLogSessionStore(app)
        assertFalse(alarmPrefs.isAlarmSet())
        assertTrue(store.load().isEmpty())
        val alarm = alarmPrefs.loadAlarm()
        val now = System.currentTimeMillis()
        val target = now + 600_000L
        val booking = com.leejang.sleeptandard.ClassFile.AlarmReservation(alarm.id, target,
            java.util.UUID.randomUUID().toString(), now)
        fun notification() = manager.activeNotifications.find { it.id == 3001 }?.notification
        @Suppress("DEPRECATION")
        fun serviceIsRunning() = activityManager.getRunningServices(Int.MAX_VALUE).any {
            it.service.className == PotchBleForegroundService::class.java.name
        }
        fun await(message: String, condition: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 30_000L
            do {
                if (condition()) return
                SystemClock.sleep(25)
            } while (SystemClock.elapsedRealtime() < deadline)
            fail(message)
        }

        try {
            instrumentation.runOnMainSync {
                assertTrue(alarmPrefs.activate(alarm, booking))
                // Model a running alarm so the no-packet bundle survives the short-session quarantine.
                val scheduled = store.schedule(alarm.id, target, now - 15_000L, connected = false)
                PotchSessionEvents(app).alarmSet(scheduled, "", false)
                PotchAlarmMonitorReceiver.startMonitoring(app, booking)
            }
            await("Scheduled alarm service should post a foreground notification") { notification() != null }
            assertTrue(notification()?.actions.isNullOrEmpty())
            val sessionId = store.load().single().id
            await("Scheduled alarm service should open its debug log") {
                PotchSessionBundles.workingFile(sessionId, "debug.log") != null
            }
            val debugFile = requireNotNull(PotchSessionBundles.workingFile(sessionId, "debug.log"))
            instrumentation.runOnMainSync {
                PotchBleForegroundService.requestStopAlarmMonitoring(app, target, booking.token)
                alarmPrefs.clearAlarm()
                // The emulator has no Potch. Feed the service a persisted additional-sensing transition.
                val tail = requireNotNull(store.cancel(target, connected = true))
                PotchPostAlarmStopReceiver.onSensingChanged(app, tail)
            }
            await("Additional sensing should offer immediate save") {
                notification()?.extras?.getCharSequence(Notification.EXTRA_TEXT) == "추가 센싱 중" &&
                    notification()?.actions?.singleOrNull() != null
            }
            val save = requireNotNull(notification()?.actions?.singleOrNull()?.actionIntent)
            save.send()
            await("Saving should remove the notification and close the recording") {
                notification() == null && store.load().isEmpty() && !serviceIsRunning()
            }
            val serviceEvents = debugFile.readLines().filter { "session=$sessionId " in it }
            assertTrue(serviceEvents.any { "event=foreground_started " in it })
            assertTrue(serviceEvents.any { "event=service_stop_requested " in it })

            save.send()
            instrumentation.runOnMainSync { PotchBleForegroundService.requestSyncAlarmLogging(app) }
            val observeUntil = SystemClock.elapsedRealtime() + 750L
            while (SystemClock.elapsedRealtime() < observeUntil) {
                assertNull("A stale request reposted the notification", notification())
                assertFalse("A stale request restarted the service", serviceIsRunning())
                SystemClock.sleep(25L)
            }
        } finally {
            instrumentation.runOnMainSync {
                app.stopService(Intent(app, PotchBleForegroundService::class.java))
                PotchBleForegroundService.requestStopAlarmMonitoring(app, target, booking.token)
                store.cancel(target)
                store.load().filter { it.isAdditionalSensing }.forEach {
                    PotchBleForegroundService.finishAdditionalSensing(app, it.id, it.revision, immediate = true)
                }
                PotchBleForegroundService.requestSyncAlarmLogging(app)
                alarmPrefs.clearAlarm()
            }
        }
    }

    @Test fun recoveryDropsOnlyIncompleteTrailingRecord() {
        val first = logger()
        first.syncAlarmFiles(listOf(session), 1_000L)
        first.logRawPacket(2_000L, packet)
        val raw = File(first.getWorkingLogPath()!!)
        first.closeHandlesForRecovery()
        raw.appendBytes(byteArrayOf(1, 2, 3))
        val restored = logger()
        restored.syncAlarmFiles(listOf(session), 3_000L)
        restored.logRawPacket(3_000L, packet)
        assertEquals(300L, raw.length())
        assertArrayEquals(packet, raw.readBytes().copyOfRange(158, 300))
    }

    @Test fun dismissClosesStabilityAndOldDeadlineDoesNotCloseNewRawFile() {
        val logger = logger()
        logger.syncAlarmFiles(listOf(session), 1_000L)
        logger.logRawPacket(1_100L, packet)
        val originalRaw = File(logger.getWorkingLogPath()!!)
        val tail = session.copy(phase = AlarmLogPhase.RINGING).dismiss(2_000L)
        logger.syncAlarmFiles(listOf(tail), 2_000L)
        assertNull(logger.getWorkingStabilityEpisodeLogPath())
        assertEquals(1, exported.size)
        val next = AlarmLogSession("next-test", 1, 1_500_000L, 3_000L)
        logger.syncAlarmFiles(listOf(tail, next), 3_000L)
        logger.logRawPacket(4_000L, packet)
        assertEquals(300L, originalRaw.length())
        logger.logRawPacket(tail.rawStopAtMillis, packet)
        assertEquals(300L, originalRaw.length())
        logger.syncAlarmFiles(listOf(tail, next), tail.rawStopAtMillis)
        assertTrue(originalRaw.name in exported)
        assertEquals(300L, File(logger.getWorkingLogPath()!!).length())
        assertNotNull(logger.getWorkingStabilityEpisodeLogPath())
    }

    @Test fun v640PacketsShareOneTaggedFileAndFollowTheAlarmTail() {
        val logger = logger()
        logger.syncAlarmFiles(listOf(session), 1_000L)
        assertNull(logger.getWorkingLogPath())
        val processor = PotchDataProcessor(dataLogger = logger, elapsedRealtime = { 0L })
        processor.processIncomingData(sensorPacket(0x5B, 54))
        processor.processIncomingData(sensorPacket(0x6F, 163))
        processor.processIncomingData(sensorPacket(0x5A, 190).apply { this[10] = 1 })
        assertNull(logger.getWorkingLogPath())

        val ppg = sensorPacket(0x5A, 190)
        val ecg = sensorPacket(0x6E, 163)
        processor.processIncomingData(ppg)
        val raw = File(requireNotNull(logger.getWorkingLogPath()))
        assertTrue(raw.name.startsWith("potch640_raw_"))

        val now = System.currentTimeMillis()
        val tail = session.copy(phase = AlarmLogPhase.RINGING).dismiss(now)
        logger.syncAlarmFiles(listOf(tail), now)
        assertFalse(raw.name in exported)
        logger.logV640RawPacket(tail.rawStopAtMillis - 1L, ecg)
        logger.logV640RawPacket(tail.rawStopAtMillis, ecg)
        logger.syncAlarmFiles(listOf(tail), tail.rawStopAtMillis)
        assertTrue(raw.name in exported)
        assertFalse(raw.parentFile!!.listFiles().orEmpty().any { it.name.startsWith("potch_packet_raw_data_") })

        val contents = ByteBuffer.wrap(raw.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        assertArrayEquals(byteArrayOf(0x50, 0x36, 0x34, 0x30, 1, 0, 0, 0), ByteArray(8).also(contents::get))
        assertTrue(contents.long in session.startedAtMillis..now)
        assertEquals(190, contents.short.toInt())
        assertArrayEquals(ppg, ByteArray(190).also(contents::get))
        assertEquals(tail.rawStopAtMillis - 1L, contents.long)
        assertEquals(163, contents.short.toInt())
        assertArrayEquals(ecg, ByteArray(163).also(contents::get))
        assertFalse(contents.hasRemaining())
    }

    @Test fun mixedHardwareSeparatesLegacyAndV640FilesAcrossRecovery() {
        val first = logger()
        first.syncAlarmFiles(listOf(session), 1_000L)
        first.logRawPacket(2_000L, packet)
        val raw510 = File(requireNotNull(first.getWorkingLogPath()))
        val ecg = sensorPacket(0x6E, 163)
        first.logV640RawPacket(2_100L, ecg)
        val raw640 = File(requireNotNull(first.getWorkingLogPath()))
        first.closeHandlesForRecovery()
        val ppg = sensorPacket(0x5A, 190)
        val record = requireNotNull(PotchV640RawLog.encodeRecord(3_000L, ppg))
        raw640.appendBytes(record.copyOf(50))

        val second = logger()
        second.syncAlarmFiles(listOf(session), 3_000L)
        second.logRawPacket(3_000L, packet)
        second.logV640RawPacket(3_000L, ppg)
        assertEquals(raw640.absolutePath, second.getWorkingLogPath())
        assertEquals(300L, raw510.length())
        assertEquals(381L, raw640.length())
        assertArrayEquals(record, raw640.readBytes().takeLast(record.size).toByteArray())
        second.syncAlarmFiles(listOf(session.copy(phase = AlarmLogPhase.CLOSED)), 4_000L)
        assertTrue(raw510.name in exported)
        assertTrue(raw640.name in exported)
    }

    @Test fun dpTicksWriteCombinedFeatureAndScoreCsvUntilTheAlarmTailEnds() {
        val timedSession = session.copy(alarmSetAtMillis = 5_000L)
        val first = logger()
        val processor = PotchDataProcessor(dataLogger = first, elapsedRealtime = { 0L })
        processor.processIncomingData(sensorPacket(0x5A, 190))
        processor.processV640Tick()
        val name = PotchDpScoreLog.fileName(timedSession.alarmSetAtMillis)
        fun internalLog(name: String) = PotchDataLogger.listInternalLogFiles(context).find { it.name == name }
        assertNull(internalLog(name))

        first.syncAlarmFiles(listOf(timedSession), 1_000L)
        processor.processIncomingData(sensorPacket(0x6E, 163))
        processor.processV640Tick()
        val file = File(requireNotNull(internalLog(name)).absolutePath)
        assertEquals(2, file.readLines().size)
        val firstRow = file.readLines().last()
        val arousal = processor.state.value.arousalState
        val firstTimestamp = firstRow.substringBefore(',').toLong()
        val expectedScores = PotchPreAicScoreLog.encodeRow(firstTimestamp, arousal).decodeToString().trimEnd().substringAfter(',')
        assertTrue(firstRow.endsWith(",$expectedScores"))
        assertEquals(PotchDpScoreLog.columns.size + 1, firstRow.split(',').size)
        first.closeHandlesForRecovery()
        file.appendText("partial")

        val second = logger()
        val now = System.currentTimeMillis()
        val tail = timedSession.copy(phase = AlarmLogPhase.RINGING).dismiss(now)
        second.syncAlarmFiles(listOf(tail), now)
        val frame = requireNotNull(processor.state.value.v640Frame)
        second.logDpAndScores(tail.rawStopAtMillis - 1L, arousal, frame, 64)
        second.logDpAndScores(tail.rawStopAtMillis, arousal, frame, 64)
        second.syncAlarmFiles(listOf(tail), tail.rawStopAtMillis)

        val rows = file.readLines()
        assertEquals(3, rows.size)
        assertEquals(PotchDpScoreLog.header.trimEnd(), rows.first())
        assertEquals((tail.rawStopAtMillis - 1L).toString(), rows.last().substringBefore(','))
        assertTrue(rows[1].substringBefore(',').toLong() < rows.last().substringBefore(',').toLong())
        assertTrue(name in exported)
        assertTrue(rows.last().endsWith(",$expectedScores"))
        assertTrue(PotchDataLogger.listInternalLogFiles(context).none { it.name.startsWith("preAIC_score_") })
    }

    @Test fun legacyBurstAlsoWritesThePublishedArousalScores() {
        val logger = logger()
        logger.syncAlarmFiles(listOf(session), 1_000L)
        val processor = PotchDataProcessor(dataLogger = logger)
        repeat(8) { sequence -> processor.processIncomingData(sensorPacket(0x5A, 142, sequence)) }
        val featureName = PotchDpScoreLog.fileName(session.alarmSetAtMillis)
        val file = PotchDataLogger.listInternalLogFiles(context).single { it.name == featureName }
        val rows = File(file.absolutePath).readLines()
        assertEquals(2, rows.size)
        val arousal = processor.state.value.arousalState
        val timestamp = rows.last().substringBefore(',').toLong()
        assertEquals(PotchDpScoreLog.encodeRow(timestamp, arousal, null, 0).decodeToString().trimEnd(), rows.last())
    }

    @Test fun eventCsvKeepsTheAndroidScoreAndAppendsFeedbackAfterClosing() {
        val exports = mutableListOf<Pair<String, Boolean>>()
        val events = PotchSessionEvents(context) { name, update -> exports.add(name to update) }
        val store = AlarmLogSessionStore(context)
        val now = System.currentTimeMillis()
        val scheduled = legacyScheduled(now, now + 60_000)
        events.alarmSet(scheduled, "sound,\"name\"", true)
        events.windowOpened(scheduled, now + 1_000)
        events.windowOpened(scheduled, now + 1_100)
        events.snapshot(scheduled, now + 2_000)
        val file = File(File(directory, "PotchLogs"), requireNotNull(events.activeFilename(scheduled.id)))
        val sessionLogger = logger()
        sessionLogger.syncAlarmFiles(listOf(scheduled), now)
        sessionLogger.logV640RawPacket(now + 2_500, sensorPacket(0x6E, 163))
        val rawName = File(requireNotNull(sessionLogger.getWorkingLogPath())).name
        assertEquals(scheduled.id, store.ring(1, scheduled.targetTimeMillis))
        assertTrue(events.ring(scheduled.id, true, now + 3_000, 84.25))
        val ended = requireNotNull(store.dismiss(scheduled.id, connected = false))
        events.dismissed(ended, now + 4_000)
        store.removeFinished(setOf(scheduled.id))
        events.feedback(scheduled.id, 4)
        events.feedback(scheduled.id, 5)

        val rows = file.readLines()
        assertEquals(26, rows.first().split(',').size)
        assertTrue(rows[2].endsWith("vib=true\""))
        assertTrue(rows.any { it.contains("paired_bin=$rawName") })
        assertEquals(1, rows.count { ",WINDOW_OPENED," in it })
        val trigger = rows.single { ",SMART_WAKE_TRIGGERED," in it }.split(',')
        assertEquals("android_pre_aic", trigger[5])
        assertEquals("84.25", trigger[6])
        assertEquals("80.00", trigger[7])
        assertEquals("", trigger[13])
        assertTrue(rows.last().contains(",WAKE_FEEDBACK,") && rows.last().endsWith("freshness=4"))
        assertEquals(listOf(file.name to false, file.name to true), exports)
        assertNull(events.activeFilename(scheduled.id))
    }

    @Test fun eventCsvResumesAfterATruncatedRowAndDoesNotDuplicateItsTerminalEvent() {
        val events = PotchSessionEvents(context) { _, _ -> }
        val now = System.currentTimeMillis()
        val session = legacyScheduled(now, now + 60_000)
        events.alarmSet(session, "", false)
        val csv = File(File(directory, "PotchLogs"), requireNotNull(events.activeFilename(session.id)))
        val prefs = context.getSharedPreferences("potch_session_events", Context.MODE_PRIVATE)
        val ownerKey = "owner:${session.id}"

        csv.appendText("interrupted row")
        assertTrue(prefs.edit().putString(ownerKey, "previous-process").commit())
        assertTrue(events.snapshot(session, now + 1_000))
        assertTrue(events.snapshot(session, now + 2_000))
        val closed = session.close(now + 3_000)
        events.finish(closed, "manual_stop", now + 3_000)
        assertTrue(prefs.edit().remove("ended:${session.id}").putString(ownerKey, "previous-process").commit())
        events.finish(closed, "manual_stop", now + 4_000)

        val rows = csv.readLines()
        assertEquals(1, rows.count { ",SESSION_RECOVERED," in it })
        assertEquals(1, rows.count { ",SESSION_END," in it })
        assertFalse(rows.any { "interrupted row" in it })
    }

    @Test fun v2SessionPackagesOneZipWithPreciseScoreAndFeedback() {
        check(PotchSessionBundles.settings(context).edit()
            .putBoolean("research", true).putString("subject", "old-code").commit())
        val userPrefs = UserInfoPreferences(context)
        userPrefs.saveUserInfo(User(nickname = "수면 연구"))
        val now = System.currentTimeMillis()
        val store = AlarmLogSessionStore(context)
        val events = PotchSessionEvents(context)
        val session = store.schedule(1, now + 60_000L, now, connected = true)
        events.alarmSet(session, "", true)
        userPrefs.saveUserInfo(User(nickname = "New Name"))
        assertFalse(events.snapshot(session, now + 900L))
        val logger = logger()
        logger.syncAlarmFiles(listOf(session), now)
        val processor = PotchDataProcessor(dataLogger = logger, elapsedRealtime = { 0L })
        processor.processIncomingData(sensorPacket(0x6E, 163))
        processor.processV640Tick()
        val frame = requireNotNull(processor.state.value.v640Frame)
        logger.logDpAndScores(now + 1_000L, ArousalState(finalWakeScore = 138.0), frame)
        events.windowOpened(session, now + 1_000L)
        assertTrue(events.snapshot(session, now + 1_000L))
        assertEquals(session.id, store.ring(1, session.targetTimeMillis))
        assertTrue(events.ring(session.id, true, now + 2_000L, 138.0))
        val closed = requireNotNull(store.dismiss(session.id, connected = false))
        events.dismissed(closed, now + 3_000L)
        logger.syncAlarmFiles(listOf(closed), now + 3_000L)
        assertTrue(PotchSessionBundles.finish(context, closed))
        store.removeFinished(setOf(session.id))
        events.feedback(session.id, 4)

        val entry = PotchSessionBundles.list(context).single()
        val zip = File(directory, "test.zip")
        assertTrue(PotchSessionBundles.writeZip(context, entry.name, zip))
        ZipFile(zip).use { archive ->
            val folder = entry.name.removeSuffix(".zip")
            val entries = archive.entries().toList().map { it.name }
            assertEquals(setOf("manifest.json", "events.csv", "raw.bin", "features_1hz.csv").map { "$folder/$it" }.toSet(),
                entries.filterNot { it.endsWith("/debug.log") }.toSet())
            fun read(name: String) = archive.getInputStream(archive.getEntry("$folder/$name")).bufferedReader().use { it.readText() }
            val manifest = JSONObject(read("manifest.json"))
            val subject = manifest.getString("subject_id")
            assertEquals("수면-연구", IDN.toUnicode(subject))
            assertTrue(folder.endsWith("_${subject}_and_${session.id.take(6)}"))
            assertEquals(session.id, manifest.getString("session_id"))
            assertEquals(60, manifest.getJSONObject("algorithm").getInt("grace_duration_s"))
            assertEquals(4, manifest.getJSONObject("outcome").getInt("wake_freshness_1to5"))
            val csv = read("events.csv")
            assertFalse(csv.contains('\r'))
            assertEquals(1, csv.lineSequence().count { ",RAW_STARTED," in it })
            val window = csv.lineSequence().single { ",WINDOW_OPENED," in it }.split(',')
            assertEquals("80.00", window[7])
            assertEquals("0.0000", window[24])
            val trigger = csv.lineSequence().single { ",SMART_WAKE_TRIGGERED," in it }.split(',')
            assertEquals("138.00", trigger[6])
            assertTrue(trigger.subList(8, 16).all(String::isEmpty))
            val features = read("features_1hz.csv").trimEnd().lineSequence().last().split(',')
            assertEquals(65, features.size)
            assertEquals("android_pre_aic", features[50])
            assertEquals("138.0", features[51])
            assertTrue(features.subList(52, 60).all(String::isEmpty))
        }
    }

    @Test fun v2SubjectUsesTheSavedNicknameAndFallsBackAfterLogout() {
        val userPrefs = UserInfoPreferences(context)
        userPrefs.saveUserInfo(User(nickname = "  Sleep Lab 2 "))
        assertEquals("sleep-lab-2", PotchSessionBundles.subjectId(context))
        userPrefs.clearUserInfo()
        assertEquals("unassigned", PotchSessionBundles.subjectId(context))
    }

    @Test fun interruptedV2SessionUsesLastCompletePacketAndClosesOnce() {
        val id = UUID.randomUUID().toString()
        val folder = File(directory, "SleepSessions/20261216_010000_test_and_${id.take(6)}").apply { mkdirs() }
        val start = 1_800_000_000_000L
        val lastPacket = start + 20_500
        val events = File(folder, "events.csv").apply {
            writeText(POTCH_EVENT_HEADER + "$start,2026-12-16 01:00:00.000,0.000,EVENT,SESSION_START,android_pre_aic\n" +
                "${start + 9_000},2026-12-16 01:00:09.000,9.000,EVENT,BLE_DISCONNECTED,android_pre_aic\npartial")
        }
        val raw = File(folder, "raw.bin")
        PotchV640RawLog.prepareForAppend(raw)
        raw.appendBytes(requireNotNull(PotchV640RawLog.encodeRecord(lastPacket, sensorPacket(0x6E, 163))))
        raw.appendBytes(ByteArray(3))
        val manifestFile = File(folder, "manifest.json")
        manifestFile.writeText(JSONObject().put("session_id", id).put("status", "active")
            .put("files", JSONObject().put("raw", "raw.bin"))
            .put("timing", JSONObject().put("start_ts_ms", start).put("timezone", "+09:00"))
            .put("outcome", JSONObject()).toString())

        PotchSessionBundles.recoverInterrupted(context)
        PotchSessionBundles.recoverInterrupted(context)
        val manifest = JSONObject(manifestFile.readText())
        assertEquals("recovered", manifest.getString("status"))
        assertEquals(lastPacket, manifest.getJSONObject("timing").getLong("end_ts_ms"))
        assertEquals(1, manifest.getJSONObject("outcome").getInt("ble_drops"))
        assertEquals(181L, raw.length())
        assertFalse(events.readText().contains("partial"))
        val firstPacket = events.readLines().single { ",RAW_STARTED," in it }
        assertTrue(firstPacket.endsWith("paired_bin=raw.bin;first_pkt_delay_ms=20500"))
        assertEquals(1, events.readLines().count { ",SESSION_RECOVERED," in it })
    }

    private fun sensorPacket(type: Int, size: Int, sequence: Int = 0): ByteArray {
        val data = ByteArray(size)
        data[0] = 0xA5.toByte()
        data[1] = type.toByte()
        data[2] = sequence.toByte()
        data[3] = (sequence ushr 8).toByte()
        var crc = 0xFFFF
        for (i in 0 until size - 2) {
            for (bit in 7 downTo 0) {
                val feedback = (crc ushr 15) xor ((data[i].toInt() ushr bit) and 1)
                crc = ((crc shl 1) and 0xFFFF) xor (feedback * 0x1021)
            }
        }
        data[size - 2] = crc.toByte()
        data[size - 1] = (crc ushr 8).toByte()
        return data
    }
}
