package com.leejang.sleeptandard.Potch

import android.content.Context
import java.util.UUID

/** Holds independent baseline snapshots and candidate histories for the two signal sources. */
class PotchStabilitySessions(context: Context, dataLogger: PotchDataLogger? = null) {
    private val calculators = PotchBaselineSource.entries.associateWith { source ->
        PotchStabilityCalculator(
            stableCandidateTable = StableCandidateTable(context, source),
            personalBaselineTable = PersonalBaselineTable(context, source),
            dataLogger = dataLogger
        )
    }
    private val started = mutableSetOf<PotchBaselineSource>()
    private var sessionId: String? = null
    private var activeSource: PotchBaselineSource? = null
    private var connected = false

    @Synchronized
    fun startSession(id: String) {
        if (sessionId == null) sessionId = id
    }

    @Synchronized
    fun onBleConnectionState(isConnected: Boolean) {
        connected = isConnected
        if (!connected) {
            for (source in started) calculators.getValue(source).onBleConnectionState(false)
        }
    }

    @Synchronized
    fun onContinuityBreak(reason: String, newSegmentId: Long) {
        for (source in started) calculators.getValue(source).onContinuityBreak(reason, newSegmentId)
    }

    @Synchronized
    fun activeBaselinesSnapshot(source: PotchBaselineSource): Map<BaselineMetricType, PersonalBaselineRecord> =
        select(source).activeBaselinesSnapshot()

    @Synchronized
    fun processFrame(source: PotchBaselineSource, input: StabilityFrameInput): StabilityState =
        select(source).processFrame(input)

    @Synchronized
    fun currentState(): StabilityState =
        activeSource?.let { calculators.getValue(it).currentState() } ?: StabilityState()

    @Synchronized
    fun checkpointLogWindow(nowMillis: Long) {
        for (source in started) calculators.getValue(source).checkpointLogWindow(nowMillis)
    }

    @Synchronized
    fun endSession(nowMillis: Long = System.currentTimeMillis()) {
        for (source in started) calculators.getValue(source).endSession(nowMillis)
        started.clear()
        activeSource = null
        sessionId = null
    }

    private fun select(source: PotchBaselineSource): PotchStabilityCalculator {
        val id = sessionId ?: UUID.randomUUID().toString().also { sessionId = it }
        val calculator = calculators.getValue(source)
        if (source !in started) {
            calculator.startSession(id)
            started.add(source)
        }
        activeSource = source
        calculator.onBleConnectionState(connected)
        return calculator
    }
}
