package com.leejang.sleeptandard.Potch.aic

import com.leejang.sleeptandard.Potch.DataProcessorState
import com.leejang.sleeptandard.Potch.PotchBleState
import com.leejang.sleeptandard.Potch.PotchV640SensorMode
import com.leejang.sleeptandard.Potch.V640DpFrame
import kotlinx.coroutines.channels.Channel

internal val PotchBleState.canObserveAic: Boolean
    get() = isNotificationReady && v640SensorMode == PotchV640SensorMode.ACTIVE

internal enum class LiveAicStatus { IDLE, PREPARING, WARMING, READY, INTERRUPTED, ABSTAIN, NO_MODEL }

internal data class LiveAicState(
    val status: LiveAicStatus = LiveAicStatus.IDLE,
    val boundaryS: Int? = null,
    val readyMs: Long? = null,
    val route: String? = null,
    val stage: String? = null,
    val consecutive: Int = 0,
    val q: Double? = null
)

/** One producer at the DP tick and one serial consumer. No alarm is armed here. */
internal class LiveAic(
    private val monotonicMs: () -> Long,
    private val publish: (LiveAicState) -> Unit,
    private val wallMs: () -> Long = System::currentTimeMillis,
    private val onTrace: (LiveAicStatus, Observation?, Double?, Long) -> Unit = { _, _, _, _ -> },
    private val onObservation: (Observation, Double, Long) -> Unit = { _, _, _ -> }
) {
    val reception = AicReception()
    private data class Tick(
        val generation: Long,
        val serial: Long,
        val frame: V640DpFrame?,
        val streamsOk: Boolean,
        val readyMs: Long,
        val tickMs: Long
    )

    private val ticks = Channel<Tick>(Channel.CONFLATED)
    private var generation = 0L
    private var serial = 0L
    private var segment: Long? = null
    private var breaks = 0
    private var count = 0
    private var elapsed = 0.0
    private var closed = false
    private var lastStatus = LiveAicStatus.IDLE
    private fun trace(status: LiveAicStatus, obs: Observation?, threshold: Double?, tick: Long) {
        if (obs == null && lastStatus == status) return
        lastStatus = status
        runCatching { onTrace(status, obs, threshold, tick) }
    }
    private var lastProcessedMs: Long? = null
    private var currentObservation: Observation? = null

    /** Recheck identity after posting. The caller also checks age and reservation. */
    @Synchronized
    fun isCurrent(observation: Observation): Boolean =
        !closed && currentObservation === observation

    /** Independent of the DP and inference dispatchers. Expire a frozen display. */
    @Synchronized
    fun expireIfStalled() {
        val last = lastProcessedMs ?: return
        if (monotonicMs() - last !in 0L..MAX_GAP_MS) {
            reset()
            publish(LiveAicState(LiveAicStatus.INTERRUPTED))
            trace(LiveAicStatus.INTERRUPTED, null, null, monotonicMs())
        }
    }

    @Synchronized
    fun reset() {
        generation++
        currentObservation = null
        lastProcessedMs = null
        segment = null
        serial = 0
        reception.reset()
        if (!closed) {
            publish(LiveAicState())
            trace(LiveAicStatus.IDLE, null, null, monotonicMs())
        }
    }

    @Synchronized
    fun close() {
        reset()
        closed = true
        ticks.cancel()
    }

    /** Snapshot in the processor's monitor, without retaining waveforms or running inference. */
    @Synchronized
    fun afterTick(
        previousCount: Int,
        state: DataProcessorState,
        connected: Boolean,
        readyMs: Long = wallMs()
    ) {
        if (closed) return
        val frame = state.v640Frame
        if (!connected || frame == null) {
            if (segment != null || !connected) reset()
            return
        }
        val changed = segment != null && (segment != state.analysisSegmentId || previousCount < count)
        if (changed) reset()
        val tickMs = monotonicMs()
        val newFrame = state.parsedSuperFrameCount > previousCount &&
            (segment == null || state.parsedSuperFrameCount > count && frame.elapsedS > elapsed)
        val continuous = segment == null || (breaks == state.continuityBreakCount && previousCount == count)
        val streamsOk = reception.consume(tickMs) && continuous && frame.leadOffFlag == 0.0
        // Invalidate immediately, even if the inference worker is still queued.
        if (!newFrame || !streamsOk) currentObservation = null
        segment = state.analysisSegmentId
        breaks = state.continuityBreakCount
        count = state.parsedSuperFrameCount
        if (newFrame) elapsed = frame.elapsedS
        ticks.trySend(Tick(generation, ++serial, frame.takeIf { newFrame },
            streamsOk, readyMs, tickMs))
    }

    suspend fun run(model: AicModel?) {
        val engine = AndroidAic(model)
        var current = -1L
        var lastSerial = 0L
        var view = LiveAicState()
        for (tick in ticks) {
            if (current != tick.generation) {
                engine.resetStream()
                current = tick.generation
                lastSerial = 0L
                view = LiveAicState(LiveAicStatus.PREPARING)
            }
            // Conflation or a delayed worker invalidates the epoch instead of replaying a backlog.
            val ok = tick.streamsOk && tick.serial == lastSerial + 1 &&
                monotonicMs() - tick.tickMs in 0L..MAX_GAP_MS
            lastSerial = tick.serial
            val obs = engine.step(tick.frame?.let(AicFrame::fromDp), wallMs(), ok,
                tick.readyMs, tick.tickMs).observation
            view = when {
                model == null -> LiveAicState(LiveAicStatus.NO_MODEL)
                obs != null -> obs.toLiveState()
                !ok || tick.frame == null || engine.badEpoch -> LiveAicState(LiveAicStatus.INTERRUPTED)
                else -> view
            }
            synchronized(this) {
                if (!closed && tick.generation == generation) {
                    if (obs != null || view.status != LiveAicStatus.READY) currentObservation = null
                    if (tick.serial == serial) {
                        lastProcessedMs = tick.tickMs
                        publish(view)
                        trace(view.status, obs, model?.threshold, tick.tickMs)
                        // A READY display persists between boundaries. Post only the
                        // fresh engine output, never the retained state or its copy.
                        if (model != null && obs != null && obs.status == "ok" &&
                            obs.q?.isFinite() == true && !closed &&
                            tick.generation == generation && tick.serial == serial
                        ) {
                            currentObservation = obs
                            onObservation(obs, model.threshold, tick.tickMs)
                        }
                    }
                }
            }
        }
    }
}

private fun Observation.toLiveState(): LiveAicState {
    val status = when (status) {
        "ok" -> LiveAicStatus.READY
        "warming" -> LiveAicStatus.WARMING
        "gap" -> LiveAicStatus.INTERRUPTED
        else -> LiveAicStatus.ABSTAIN
    }
    return LiveAicState(status, boundaryS, readyMs, route.takeUnless { it == "-" },
        scores?.let { StageEstimate(route, it).stage }, consecutive, q)
}
