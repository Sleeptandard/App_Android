package com.leejang.sleeptandard.ClassFile

import com.leejang.sleeptandard.Potch.aic.AlarmPolicy
import com.leejang.sleeptandard.Potch.aic.MAX_GAP_MS
import com.leejang.sleeptandard.Potch.aic.Observation
import com.leejang.sleeptandard.Potch.aic.WINDOW_MS

/** The empty token identifies a deadline scheduled before DEV-004. */
internal data class AlarmReservation(val id: Int, val target: Long, val token: String, val armedAt: Long) {
    fun matches(id: Int, target: Long, token: String?) =
        this.id == id && this.target == target && this.token == token.orEmpty()

}

internal object PotchAlarmTriggerPolicy {
    /**
     * Main thread only. Persist one attempt per booking, not per BLE connection.
     * A failed attempt never removes the independent AlarmManager deadline.
     */
    suspend fun dispatch(
        booking: AlarmReservation, observation: Observation, threshold: Double, tickMs: Long,
        wall: () -> Long, monotonic: () -> Long,
        current: () -> Boolean, markAttempt: () -> Boolean,
        report: (String) -> Unit = {},
        deliver: suspend (stillValid: () -> Boolean) -> Boolean
    ): Boolean {
        fun reject(reason: String): Boolean {
            report(reason)
            return false
        }
        val now = wall()
        if (booking.token.isEmpty() || booking.armedAt !in 1L until booking.target ||
            now >= booking.target || !threshold.isFinite() || threshold !in 0.0..1.0 || threshold == 0.0
        ) return reject(if (now >= booking.target) "DEADLINE_DUE" else "INVALID_POLICY")
        val policy = AlarmPolicy(threshold)
        policy.arm(booking.target, booking.armedAt)
        val request = policy.poll(now, observation) ?: return reject(when {
            observation.readyMs < booking.target - WINDOW_MS -> "BEFORE_WINDOW"
            observation.readyMs < booking.armedAt -> "BEFORE_BOOKING"
            now - observation.readyMs !in 0L..MAX_GAP_MS -> "STALE"
            observation.q != null && observation.q < threshold -> "BELOW_THRESHOLD"
            else -> "INVALID_OBSERVATION"
        })
        fun stillValid(): Boolean {
            val at = wall()
            return current() && at >= now && at in (booking.target - WINDOW_MS) until booking.target &&
                at - observation.readyMs in 0L..MAX_GAP_MS && monotonic() - tickMs in 0L..MAX_GAP_MS
        }
        if (!stillValid()) return reject("STALE_OR_CHANGED")
        if (!markAttempt()) return reject("ATTEMPT_NOT_SAVED")
        if (!policy.claim(request, wall())) return reject("CLAIM_EXPIRED")
        var started = false
        try {
            if (!stillValid()) return reject("STALE_OR_CHANGED")
            report("EARLY_REQUEST")
            started = deliver(::stillValid)
            if (!started) report("EARLY_NOT_COMPLETED")
            return started
        } finally {
            policy.complete(request, started)
        }
    }

    /** Only a successful output can consume the deadline early. */
    fun shouldComplete(early: Boolean, audioStarted: Boolean, vibrationRequested: Boolean) =
        !early || audioStarted || vibrationRequested
}
