package com.leejang.sleeptandard.Potch.aic

import java.util.UUID

internal const val WINDOW_MS = 1_200_000L
internal const val MAX_GAP_MS = 2_000L
internal const val NEED = 10

private fun newId() = UUID.randomUUID().toString().replace("-", "")

internal data class Request(
    val reservation: String,
    val targetMs: Long,
    val kind: String,
    val requestedMs: Long,
    val q: Double? = null,
    val requestId: String = newId()
)

/**
 * One reservation, called serially. Keep the independent deadline timer
 * armed until actual output start is acknowledged by complete().
 */
internal class AlarmPolicy(val threshold: Double?) {
    init {
        require(threshold == null || (threshold > 0.0 && threshold < 1.0)) {
            "Invalid A threshold"
        }
    }

    var reservation: String? = null
        private set
    var pending: Request? = null
        private set
    var target: Long? = null
        private set
    var armedAt: Long? = null
        private set
    var attempted = false
        private set
    var due = false
        private set
    var starting = false
        private set

    fun arm(targetMs: Long, nowMs: Long): String {
        require(targetMs > nowMs) { "A future target in Unix milliseconds is required" }
        val id = newId()
        reservation = id
        target = targetMs
        armedAt = nowMs
        pending = null
        attempted = false
        due = false
        starting = false
        return id
    }

    fun cancel(reservation: String?): Boolean {
        if (reservation == null || reservation != this.reservation) return false
        this.reservation = null
        target = null
        pending = null
        armedAt = null
        due = false
        starting = false
        return true
    }

    fun poll(nowMs: Long, observation: Observation? = null): Request? {
        val id = reservation ?: return null
        val deadline = target ?: return null
        due = due || nowMs >= deadline
        if (starting) return null
        if (due) {
            if (pending?.kind == "deadline") return null
            return Request(id, deadline, "deadline", nowMs).also { pending = it }
        }
        if (attempted || observation == null || threshold == null) return null
        val q = observation.q ?: return null
        val opening = maxOf(armedAt ?: return null, deadline - WINDOW_MS)
        if (observation.status != "ok" || observation.consecutive < NEED ||
            !q.isFinite() || q < threshold || q > 1.0 ||
            observation.readyMs !in opening..nowMs || nowMs - observation.readyMs > MAX_GAP_MS
        ) return null
        attempted = true
        return Request(id, deadline, "early", nowMs, q).also { pending = it }
    }

    /** Claim immediately before starting output, then complete synchronously. */
    fun claim(request: Request?, nowMs: Long): Boolean {
        if (request == null || request != pending || starting) return false
        due = due || nowMs >= request.targetMs
        if (request.kind == "early" &&
            (due || nowMs < request.requestedMs || nowMs - request.requestedMs > MAX_GAP_MS)
        ) return false
        starting = true
        return true
    }

    fun complete(request: Request?, started: Boolean): Boolean {
        if (request == null || request != pending || (started && !starting)) return false
        if (started) return cancel(request.reservation)
        // An early failure keeps T. A failed deadline request can be retried.
        pending = null
        starting = false
        return true
    }

    fun dispatch(request: Request?, nowMs: Long, start: (Request) -> Boolean): Boolean {
        if (request == null || !claim(request, nowMs)) return false
        var started = false
        try {
            started = start(request)
            return started
        } finally {
            complete(request, started)
        }
    }
}
