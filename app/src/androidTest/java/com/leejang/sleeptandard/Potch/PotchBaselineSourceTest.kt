package com.leejang.sleeptandard.Potch

import android.content.Context
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class PotchBaselineSourceTest {
    @Test
    fun v640StartsWithoutPpgBaselinesAndLearnsIntoItsOwnHistory() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(base.cacheDir, "potch-baseline-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getDatabasePath(name: String): File = File(directory, name)
        }
        try {
            val legacy = PersonalBaselineTable(context, PotchBaselineSource.PPG)
            val v640 = PersonalBaselineTable(context, PotchBaselineSource.ECG_RESP)
            val now = System.currentTimeMillis()
            legacy.upsert(
                PersonalBaselineRecord(
                    metricType = BaselineMetricType.RRV,
                    center = 0.8,
                    spread = 0.1,
                    candidateCount = 30,
                    lifecycleState = BaselineLifecycleState.PROVISIONAL,
                    confidence = 0.6,
                    lastCandidateId = null,
                    updatedAt = now,
                    distributionVersion = 1,
                    algorithmVersion = StabilityConfig().lowerTailBaselineAlgorithmVersion
                )
            )

            val sessions = PotchStabilitySessions(context)
            sessions.startSession("mixed-logical-session")
            val processor = PotchDataProcessor(stabilityCalculator = sessions, elapsedRealtime = { 0L })
            processor.processIncomingData(activeEcgPacket())
            processor.processV640Tick()
            assertTrue(processor.state.value.stabilityState.activeBaselines.isEmpty())

            assertTrue(sessions.activeBaselinesSnapshot(PotchBaselineSource.ECG_RESP).isEmpty())

            repeat(150) { index ->
                sessions.processFrame(
                    PotchBaselineSource.ECG_RESP,
                    StabilityFrameInput(
                        phoneTimeMillis = now + index * 1_000L,
                        sensorTimestamp = index * 1_000L,
                        arousalState = ArousalState(
                            microMovementLevel = MicroMovementLevel.STABLE,
                            microMovementScore = 0.0,
                            rrvRmssd = 0.18,
                            rrvQuality = 1.0,
                            rrvSource = RrvSource.ECG_RESP
                        ),
                        heartRateDiagnostics = HeartRateDiagnostics(source = HeartRateSource.ECG),
                        analysisSegmentId = processor.state.value.analysisSegmentId,
                        continuityBreakCount = 0,
                        crcErrorCount = 0,
                        sequenceLossCount = 0,
                        estimatedLostPacketCount = 0
                    )
                )
            }
            sessions.endSession(now + 150_000L)

            val version = StabilityConfig().lowerTailBaselineAlgorithmVersion
            val learned = requireNotNull(v640.load(BaselineMetricType.RRV, version))
            assertEquals(0.18, requireNotNull(learned.center), 1e-9)
            assertEquals(0.8, requireNotNull(legacy.load(BaselineMetricType.RRV, version)?.center), 0.0)
            sessions.startSession("next-session")
            assertEquals(learned, sessions.activeBaselinesSnapshot(PotchBaselineSource.ECG_RESP)[BaselineMetricType.RRV])
            val legacySnapshot = sessions.activeBaselinesSnapshot(PotchBaselineSource.PPG)
            assertEquals(0.8, requireNotNull(legacySnapshot[BaselineMetricType.RRV]?.center), 0.0)
        } finally {
            for (source in PotchBaselineSource.entries) PotchStabilityDatabaseProvider.get(context, source).close()
            directory.deleteRecursively()
        }
    }

    private fun activeEcgPacket(): ByteArray {
        val data = ByteArray(163)
        data[0] = 0xA5.toByte()
        data[1] = 0x6E
        var crc = 0xFFFF
        for (i in 0 until data.size - 2) {
            for (bit in 7 downTo 0) {
                val feedback = (crc ushr 15) xor ((data[i].toInt() ushr bit) and 1)
                crc = ((crc shl 1) and 0xFFFF) xor (feedback * 0x1021)
            }
        }
        data[data.size - 2] = crc.toByte()
        data[data.size - 1] = (crc ushr 8).toByte()
        return data
    }
}
