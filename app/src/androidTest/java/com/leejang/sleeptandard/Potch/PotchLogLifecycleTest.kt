package com.leejang.sleeptandard.Potch

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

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
        assertNotNull(logger.getWorkingDebugLogPath())
        assertNull(logger.getWorkingLogPath())
        assertNull(logger.getWorkingStabilityEpisodeLogPath())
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
        first.startBleLogging()
        val path = first.getWorkingDebugLogPath()
        first.closeHandlesForRecovery()
        val restored = logger()
        restored.startBleLogging()
        assertEquals(path, restored.getWorkingDebugLogPath())
        assertTrue(exported.isEmpty())
    }

    @Test fun sessionMetadataAndStabilityIdentitySurviveRecreation() {
        val store = AlarmLogSessionStore(context)
        val now = System.currentTimeMillis()
        val active = store.bindServerSession(1, now + 3_600_000L, UUID.randomUUID().toString(), now).last()
        val first = logger()
        first.syncAlarmFiles(listOf(active))
        val path = first.getWorkingStabilityEpisodeLogPath()
        first.logRawPacket(active.startedAtMillis, packet)
        val rawPath = first.getWorkingLogPath()
        first.closeHandlesForRecovery()
        store.ring(active.alarmId, active.targetTimeMillis)
        val dismissed = store.dismiss(active.id)!!
        assertEquals(dismissed, AlarmLogSessionStore(context).load().last())
        val restored = logger()
        assertEquals(path, restored.getWorkingStabilityEpisodeLogPath())
        restored.syncAlarmFiles(listOf(dismissed))
        assertNull(restored.getWorkingStabilityEpisodeLogPath())
        assertTrue(File(path!!).name in exported)
        restored.logRawPacket(dismissed.stabilityStopAtMillis, packet)
        assertEquals(rawPath, restored.getWorkingLogPath())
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

    @Test fun dpTicksWriteFeatureAndScoreCsvsAndResumeUntilTheAlarmTailEnds() {
        val timedSession = session.copy(alarmSetAtMillis = 5_000L)
        val first = logger()
        val processor = PotchDataProcessor(dataLogger = first, elapsedRealtime = { 0L })
        processor.processIncomingData(sensorPacket(0x5A, 190))
        processor.processV640Tick()
        val name = PotchDpFeatureLog.fileName(timedSession.alarmSetAtMillis)
        val scoreName = PotchPreAicScoreLog.fileName(timedSession.alarmSetAtMillis)
        fun internalLog(name: String) = PotchDataLogger.listInternalLogFiles(context).find { it.name == name }
        assertNull(internalLog(name))
        assertNull(internalLog(scoreName))

        first.syncAlarmFiles(listOf(timedSession), 1_000L)
        processor.processIncomingData(sensorPacket(0x6E, 163))
        processor.processV640Tick()
        val file = File(requireNotNull(internalLog(name)).absolutePath)
        val scoreFile = File(requireNotNull(internalLog(scoreName)).absolutePath)
        assertEquals(2, file.readLines().size)
        val firstScoreRow = scoreFile.readLines().last()
        val arousal = processor.state.value.arousalState
        val firstTimestamp = firstScoreRow.substringBefore(',').toLong()
        assertEquals(PotchPreAicScoreLog.encodeRow(firstTimestamp, arousal).decodeToString().trimEnd(), firstScoreRow)
        first.closeHandlesForRecovery()
        file.appendText("partial")
        scoreFile.appendText("partial")

        val second = logger()
        val now = System.currentTimeMillis()
        val tail = timedSession.copy(phase = AlarmLogPhase.RINGING).dismiss(now)
        second.syncAlarmFiles(listOf(tail), now)
        val frame = requireNotNull(processor.state.value.v640Frame)
        second.logV640DpFrame(tail.rawStopAtMillis - 1L, frame, 64)
        second.logV640DpFrame(tail.rawStopAtMillis, frame, 64)
        second.logPreAicScores(tail.rawStopAtMillis - 1L, arousal)
        second.logPreAicScores(tail.rawStopAtMillis, arousal)
        second.syncAlarmFiles(listOf(tail), tail.rawStopAtMillis)

        val rows = file.readLines()
        assertEquals(3, rows.size)
        assertEquals(PotchDpFeatureLog.header.trimEnd(), rows.first())
        assertEquals((tail.rawStopAtMillis - 1L).toString(), rows.last().substringBefore(','))
        assertTrue(rows[1].substringBefore(',').toLong() < rows.last().substringBefore(',').toLong())
        assertTrue(name in exported)
        assertEquals(
            listOf(PotchPreAicScoreLog.header.trimEnd(), firstScoreRow,
                PotchPreAicScoreLog.encodeRow(tail.rawStopAtMillis - 1L, arousal).decodeToString().trimEnd()),
            scoreFile.readLines()
        )
        assertTrue(scoreName in exported)
    }

    @Test fun legacyBurstAlsoWritesThePublishedArousalScores() {
        val logger = logger()
        logger.syncAlarmFiles(listOf(session), 1_000L)
        val processor = PotchDataProcessor(dataLogger = logger)
        repeat(8) { sequence -> processor.processIncomingData(sensorPacket(0x5A, 142, sequence)) }
        val featureName = PotchPreAicScoreLog.fileName(session.alarmSetAtMillis)
        val file = PotchDataLogger.listInternalLogFiles(context).single { it.name == featureName }
        val rows = File(file.absolutePath).readLines()
        assertEquals(2, rows.size)
        val arousal = processor.state.value.arousalState
        val timestamp = rows.last().substringBefore(',').toLong()
        assertEquals(PotchPreAicScoreLog.encodeRow(timestamp, arousal).decodeToString().trimEnd(), rows.last())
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
