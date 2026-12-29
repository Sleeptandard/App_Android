package com.leejang.sleeptandard.Potch.aic

import com.leejang.sleeptandard.Potch.DataProcessorState
import com.leejang.sleeptandard.Potch.PotchServiceStateHolder
import com.leejang.sleeptandard.Potch.PotchBleState
import com.leejang.sleeptandard.Potch.PotchV640SensorMode
import com.leejang.sleeptandard.Potch.V640DpFrame
import com.leejang.sleeptandard.Potch.PotchDataProcessor
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class LiveAicTest {
    @Test fun onlyActiveSubscriptionIsEligible() {
        val active = PotchBleState(isNotificationReady = true, v640SensorMode = PotchV640SensorMode.ACTIVE)
        assertTrue(active.canObserveAic)
        assertFalse(active.copy(isNotificationReady = false).canObserveAic)
        assertFalse(active.copy(v640SensorMode = null).canObserveAic)
        assertFalse(active.copy(v640SensorMode = PotchV640SensorMode.READY_IDLE).canObserveAic)
        assertFalse(active.copy(v640SensorMode = PotchV640SensorMode.READY_STREAMING).canObserveAic)
    }

    private val dir by lazy {
        val path = System.getenv("ANDROID_AIC_REFERENCE_DIR")
        assumeTrue("Generate DEV-002 synthetic inputs first", !path.isNullOrBlank())
        File(checkNotNull(path))
    }
    private val cases by lazy {
        val lines = dir.resolve("frames.tsv").readLines()
        val header = lines.first().split('\t').drop(1)
        lines.drop(1).take(5).associate { line ->
            val fields = line.split('\t')
            fields.first() to buildFrame(header.zip(fields.drop(1).map(String::toDouble)).toMap())
        }
    }
    private val good get() = cases.getValue("case3")
    private val model by lazy {
        val asset = File("src/debug/assets/androidAIC_v1.0.json")
        checkNotNull(AicModel.load(asset.readBytes()))
    }

    private var now = 0L
    private var count = 0
    private var segment = 0L
    private var breaks = 0
    private val posted = mutableListOf<Triple<Observation, Double, Long>>()
    private val traces = mutableListOf<Pair<LiveAicStatus, Observation?>>()
    private val live = LiveAic({ now }, PotchServiceStateHolder::updateAndroidAic, { now },
        onTrace = { state, obs, _, _ -> traces.add(state to obs) }) { obs, cut, tick ->
        posted.add(Triple(obs, cut, tick))
    }
    private val view get() = PotchServiceStateHolder.androidAic.value

    private fun observing(block: () -> Unit) = runBlocking {
        // A checkout without the private fixtures can still run the independent tests.
        assumeTrue("Generate DEV-002 synthetic inputs first",
            !System.getenv("ANDROID_AIC_REFERENCE_DIR").isNullOrBlank())
        val worker = launch(Dispatchers.Unconfined) { live.run(model) }
        try {
            block()
        } finally {
            live.close()
            worker.join()
        }
    }

    private fun tick(
        t: Int, frame: V640DpFrame = good, optical: Boolean = true, ecg: Boolean = true,
        advance: Boolean = true, connected: Boolean = true, delayMs: Long = 0L
    ) {
        now += 1000L
        if (optical) live.reception.record(0x5A, now)
        if (ecg) live.reception.record(0x6E, now)
        val before = count
        if (advance) count++
        val state = DataProcessorState(parsedSuperFrameCount = count, v640Frame = frame.copy(elapsedS = t.toDouble()),
            analysisSegmentId = segment, continuityBreakCount = breaks)
        live.afterTick(before, state, connected, readyMs = now - delayMs)
    }

    private fun feed(range: IntRange) = range.forEach { tick(it) }

    @Test fun traceDistinguishesWarmupFromReadyAndNeverRepeatsRetainedViews() = observing {
        feed(1..719)
        assertEquals(9, traces.count { it.first == LiveAicStatus.WARMING })
        assertEquals(1, traces.count { it.first == LiveAicStatus.READY })
        assertEquals(10, traces.count { it.second != null })
        tick(720, advance = false)
        assertEquals(LiveAicStatus.INTERRUPTED, traces.last().first)
        live.reset()
        assertEquals(LiveAicStatus.IDLE, traces.last().first)
    }

    @Test fun postsOnlyNewValidObservationsAndRequiresOriginalReference() = observing {
        feed(1..689)
        assertTrue(posted.isEmpty())
        tick(690)
        val (first, cut, tickMs) = posted.single()
        assertEquals(model.threshold, cut, 0.0)
        assertEquals(now, tickMs)
        assertEquals(now, first.readyMs)
        assertEquals(690, first.boundaryS)
        assertEquals(view.q, first.q)
        assertTrue(live.isCurrent(first))
        assertFalse(live.isCurrent(first.copy()))
        feed(691..719)
        assertEquals(1, posted.size)
        assertTrue(live.isCurrent(first))
        tick(720, cases.getValue("case4"))
        assertEquals(2, posted.size)
        val second = posted.last().first
        assertEquals("C", second.route)
        assertFalse(live.isCurrent(first))
        assertTrue(live.isCurrent(second))
        feed(721..749)
        tick(750, good.copy(sqiResp = 0.0))
        assertEquals(LiveAicStatus.ABSTAIN, view.status)
        assertFalse(live.isCurrent(second))
        assertEquals(2, posted.size)
    }

    @Test fun postIsInvalidAfterResetDisconnectInterruptedTickOrClose() = observing {
        feed(420..690)
        val initial = posted.single().first
        live.reset()
        assertFalse(live.isCurrent(initial))
        feed(420..690)
        val second = posted.last().first
        assertTrue(live.isCurrent(second))
        tick(691, connected = false)
        assertFalse(live.isCurrent(second))
        feed(420..690)
        val third = posted.last().first
        assertTrue(live.isCurrent(third))
        tick(691, advance = false)
        assertFalse(live.isCurrent(third))
        live.reset()
        feed(420..690)
        val last = posted.last().first
        assertTrue(live.isCurrent(last))
        live.close()
        assertFalse(live.isCurrent(last))
        assertEquals(4, posted.size)
    }

    @Test fun usesCapturedReceiptAndRejectsDelayedFrames() = observing {
        feed(1..689)
        tick(690, delayMs = 2_000L)
        val (obs, _, tickMs) = posted.single()
        assertEquals(688_000L, obs.readyMs)
        assertEquals(690_000L, tickMs)
        assertTrue(live.isCurrent(obs))
        // A pre-window frame cannot trigger just because processing finished inside.
        val alarm = AlarmPolicy(0.4)
        alarm.arm(now + WINDOW_MS, now - 10_000L)
        assertNull(alarm.poll(now, obs.copy(q = 0.9)))
        feed(691..719)
        tick(720, delayMs = 2_001L)
        assertEquals(LiveAicStatus.INTERRUPTED, view.status)
        assertFalse(live.isCurrent(obs))
        assertEquals(1, posted.size)
    }

    @Test fun boundariesAndFallbackThroughServiceState() = observing {
        feed(1..419)
        assertEquals(LiveAicStatus.PREPARING, view.status)
        tick(420)
        assertEquals(1, view.consecutive)
        assertEquals(420, view.boundaryS)
        feed(421..689)
        assertEquals(9, view.consecutive)
        assertNull(view.q)
        tick(690)
        val stage = checkNotNull(model.estimate(AicFrame.fromDp(good)))
        assertEquals(stage.stage, view.stage)
        assertEquals("G", view.route)
        assertEquals(690000L, view.readyMs)
        assertEquals(model.alarmScore(stage.scores), checkNotNull(view.q), 0.0)
        val last = view
        feed(691..719)
        assertEquals(last, view)
        tick(720, cases.getValue("case4"))
        assertEquals("C", view.route)
        assertEquals(11, view.consecutive)
        assertNotNull(view.q)
        feed(721..749)
        tick(750, good.copy(sqiResp = 0.0))
        assertEquals(LiveAicStatus.ABSTAIN, view.status)
        assertNull(view.q)
    }

    @Test fun emptyTickAndTenFreshEpochs() = observing {
        feed(420..690)
        assertNotNull(view.q)
        tick(690, advance = false)
        assertNull(view.q)
        assertEquals(LiveAicStatus.INTERRUPTED, view.status)
        feed(692..720)
        assertEquals(0, view.consecutive)
        feed(721..1019)
        assertEquals(9, view.consecutive)
        assertNull(view.q)
        tick(1020)
        assertNotNull(view.q)
    }

    @Test fun bothStreamsMustRemainFresh() = observing {
        for (optical in listOf(false, true)) {
            live.reset()
            feed(420..690)
            for (s in 691..692) tick(s, optical = optical, ecg = !optical)
            assertNotNull(view.q)
            tick(693, optical = optical, ecg = !optical)
            assertNull(view.q)
            assertEquals(LiveAicStatus.INTERRUPTED, view.status)
        }
    }

    @Test fun noScoreSurvivesBreakLeadOffOrDuplicate() = observing {
        feed(420..690)
        breaks++
        tick(691)
        assertNull(view.q)
        live.reset()
        feed(420..690)
        tick(691, good.copy(leadOffFlag = 1.0))
        assertNull(view.q)
        live.reset()
        feed(420..690)
        tick(690)
        assertNull(view.q)
    }

    @Test fun disconnectSegmentChangeAndServiceShutdown() = observing {
        feed(420..690)
        tick(691, connected = false)
        assertEquals(LiveAicState(), view)
        feed(420..690)
        assertNotNull(view.q)
        segment++
        tick(1)
        assertNull(view.q)
        feed(2..690)
        assertNotNull(view.q)
        live.reset()
        assertEquals(LiveAicState(), view)
        feed(420..690)
        live.close()
        tick(691)
        assertEquals(LiveAicState(), view)
    }

    @Test fun queuedFrameCannotRepublishAfterReset() = runBlocking {
        tick(420)
        live.reset()
        val worker = launch(Dispatchers.Unconfined) { live.run(model) }
        assertEquals(LiveAicState(), view)
        assertTrue(posted.isEmpty())
        live.close()
        worker.join()
    }

    @Test fun lateOrConflatedTicksCannotWarmUp() = runBlocking {
        tick(419)
        tick(420)
        now += 2001L
        val worker = launch(Dispatchers.Unconfined) { live.run(model) }
        assertEquals(LiveAicStatus.INTERRUPTED, view.status)
        assertEquals(0, view.consecutive)
        live.close()
        worker.join()
    }

    @Test fun watchdogExpiresScoreEvenWhenTicksStopCompletely() = observing {
        feed(420..690)
        val obs = posted.single().first
        now += 2000
        live.expireIfStalled()
        assertNotNull(view.q)
        assertTrue(live.isCurrent(obs))
        now++
        live.expireIfStalled()
        assertEquals(LiveAicStatus.INTERRUPTED, view.status)
        assertNull(view.q)
        assertFalse(live.isCurrent(obs))
        tick(691)
        assertNull(view.q)
    }

    @Test fun syntheticV640PacketsThroughUnmodifiedDp() = observing {
        val processor = PotchDataProcessor(elapsedRealtime = { now })
        repeat(690) { second ->
            for (offset in 0 until 1000 step 25) {
                now = second * 1000L + offset
                for (period in listOf(100, 125)) {
                    if (offset % period != 0) continue
                    val packet = syntheticPacket(period, now.toInt())
                    processor.processIncomingData(packet)
                    // The Android logger is absent on the JVM. Supply the same valid header here.
                    live.reception.recordPacket(packet, now)
                }
            }
            now = (second + 1) * 1000L
            val before = processor.state.value.parsedSuperFrameCount
            processor.processV640Tick()
            live.afterTick(before, processor.state.value, true)
            if (second < 689) assertNull(view.q)
        }
        val state = processor.state.value
        assertEquals(690, state.parsedSuperFrameCount)
        assertEquals(0, state.crcErrorCount)
        assertEquals(0, state.missingSequenceErrors)
        assertEquals(690, view.boundaryS)
        assertEquals(10, view.consecutive)
        assertEquals(LiveAicStatus.READY, view.status)
        assertTrue(checkNotNull(view.q).isFinite())
    }

    private fun syntheticPacket(period: Int, ms: Int): ByteArray {
        val ecg = period == 100
        val data = ByteArray(if (ecg) 163 else 190)
        fun le(i: Int, v: Int, n: Int) {
            repeat(n) { data[i + it] = (v ushr (it * 8)).toByte() }
        }
        fun sample(i: Int, v: Double) {
            repeat(3) { data[i + it] = (v.roundToInt() ushr ((2 - it) * 8)).toByte() }
        }
        data[0] = 0xA5.toByte()
        data[1] = if (ecg) 0x6E else 0x5A
        le(2, ms / period, 2)
        le(4, ms, 4)
        if (ecg) {
            data[8] = 0xC0.toByte()
            repeat(25) { i ->
                val t = (ms + 4 * i) / 1000.0
                val phase = t % 1.0 - 0.35
                sample(11 + 6 * i, 10000 * sin(PI * t / 2))
                sample(14 + 6 * i, 20000 * exp(-phase * phase / 0.00045))
            }
        } else {
            le(8, 4095, 2)
            repeat(8) { le(16 + it * 6, 1024, 2) }
        }
        var crc = 0xFFFF
        for (i in 0 until data.size - 2) {
            crc = crc xor ((data[i].toInt() and 255) shl 8)
            repeat(8) { crc = ((crc shl 1) xor if (crc and 0x8000 != 0) 0x1021 else 0) and 0xFFFF }
        }
        le(data.size - 2, crc, 2)
        return data
    }

    @Test fun missingModelDoesNotPublishScore() = runBlocking {
        val worker = launch(Dispatchers.Unconfined) { live.run(null) }
        try {
            tick(420)
            assertEquals(LiveAicStatus.NO_MODEL, view.status)
            assertNull(view.q)
            assertTrue(posted.isEmpty())
        } finally {
            live.close()
            worker.join()
        }
    }
}
