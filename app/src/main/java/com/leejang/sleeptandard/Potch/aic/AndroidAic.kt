package com.leejang.sleeptandard.Potch.aic

private const val FIRST = 420
private const val EPOCH = 30
private const val MAX_GAP_S = MAX_GAP_MS / 1000.0

internal data class Observation(
    val boundaryS: Int,
    val elapsedS: Double,
    val readyMs: Long,
    val route: String,
    val scores: DoubleArray?,
    val consecutive: Int,
    val q: Double?,
    val status: String
)

internal data class Update(
    val observation: Observation? = null,
    val request: Request? = null
)

/**
 * Serial runtime for a single sensor session. Alarm times use wall time.
 * Frame boundaries use session elapsed time, independently of the alarm.
 * A null model disables early requests without disabling the deadline.
 */
internal class AndroidAic(val model: AicModel?) {
    val alarm = AlarmPolicy(model?.threshold)
    var lastS: Double? = null
        private set
    var lastTick: Double? = null
        private set
    var nextBoundary = FIRST
        private set
    var consecutive = 0
        private set
    var badEpoch = false
        private set

    fun resetStream() {
        lastS = null
        lastTick = null
        nextBoundary = FIRST
        consecutive = 0
        badEpoch = false
    }

    /** Also call from the independent deadline timer when frames stop. */
    fun poll(nowMs: Long): Request? = alarm.poll(nowMs)

    private fun invalidate() {
        badEpoch = true
        consecutive = 0
    }

    /**
     * Call for each new DP frame (~1 Hz). Check both streams outside DP.
     * readyMs is receipt time, nowMs is execution time. Supply a monotonic
     * receipt clock to detect stalls even when session elapsed time lags.
     */
    fun step(
        frame: AicFrame?,
        nowMs: Long,
        streamsOk: Boolean,
        readyMs: Long = nowMs,
        monotonicMs: Long? = null
    ): Update {
        val obs = model?.let { observe(it, frame, nowMs, readyMs, streamsOk, monotonicMs) }
        return Update(obs, alarm.poll(nowMs, obs))
    }

    private fun observe(
        model: AicModel,
        frame: AicFrame?,
        now: Long,
        ready: Long,
        streamsOk: Boolean,
        monotonicMs: Long?
    ): Observation? {
        if (frame == null || !streamsOk) invalidate()
        if (frame == null) return null
        val t = frame.elapsedS
        val tick = monotonicMs?.toDouble() ?: t * 1000.0
        if (!t.isFinite() || t < 0 || t > Int.MAX_VALUE - EPOCH || !tick.isFinite()) {
            invalidate()
            return null
        }
        val previous = lastS
        if (previous != null) {
            if (t == previous) return null
            val previousTick = checkNotNull(lastTick)
            if (t < previous || tick <= previousTick) {
                // Out-of-order arrivals never restart a sensor session.
                invalidate()
                return null
            }
            if (tick - previousTick > MAX_GAP_MS || t - previous > MAX_GAP_S) invalidate()
        }
        if (ready > now || now - ready !in 0L..MAX_GAP_MS) invalidate()
        lastS = t
        lastTick = tick
        if (t < FIRST - EPOCH) badEpoch = false
        if (t < nextBoundary) return null

        // Consume at most one boundary. Never backfill skipped observations.
        val boundary = t.toInt() / EPOCH * EPOCH
        if (boundary != nextBoundary || t - boundary > MAX_GAP_S) invalidate()
        nextBoundary = boundary + EPOCH
        if (badEpoch) {
            badEpoch = false
            return Observation(boundary, t, ready, "-", null, 0, null, "gap")
        }

        try {
            val stage = model.estimate(frame)
            if (stage != null) {
                consecutive++
                val q = if (consecutive >= NEED) model.alarmScore(stage.scores) else null
                return Observation(
                    boundary, t, ready, stage.route, stage.scores, consecutive, q,
                    if (q == null) "warming" else "ok"
                )
            }
        } catch (_: IllegalArgumentException) {
            // Invalid input or score: withhold the epoch.
        } catch (_: ArithmeticException) {
            // Numeric failure: keep the independently armed deadline.
        }
        consecutive = 0
        return Observation(boundary, t, ready, "-", null, 0, null, "unavailable")
    }
}
