package com.leejang.sleeptandard.Potch.aic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AlarmPolicyTest {
    private val open = 1_800_000_000_000L
    private val target = open + 1_200_000L
    private val policy = AlarmPolicy(0.4)
    private val reservation = policy.arm(target, nowMs = open - 1_000)
    private val obs = Observation(690, 690.0, open, "G", DoubleArray(5) { 0.2 }, 10, 0.4, "ok")

    @Test
    fun openingAndThresholdAreInclusive() {
        assertNull(policy.poll(open - 1, obs.copy(readyMs = open - 1)))
        assertNull(policy.poll(open, obs.copy(readyMs = open - 1)))
        for (q in listOf(null, Math.nextDown(0.4), Double.NaN, Double.POSITIVE_INFINITY, 1.01)) {
            assertNull(policy.poll(open, obs.copy(q = q)))
        }
        assertNull(policy.poll(open, obs.copy(consecutive = 9)))
        assertNull(policy.poll(open, obs.copy(status = "warming")))
        val request = requireNotNull(policy.poll(open, obs))
        assertEquals("early", request.kind)
        assertEquals(reservation, request.reservation)
        assertEquals(target, request.targetMs)
        assertEquals(open, request.requestedMs)
        assertEquals(0.4, requireNotNull(request.q), 0.0)
        assertFalse(policy.complete(request, started = true))
        assertTrue(policy.claim(request, open + 1))
        assertNull(policy.poll(open + 1, obs))
        assertTrue(policy.complete(request, started = true))
        assertNull(policy.poll(target))
    }

    @Test
    fun staleAndFutureReceiptsAreRejectedAndDeadlineHasPriority() {
        assertNull(policy.poll(open + 2_001, obs))
        assertNull(policy.poll(open, obs.copy(readyMs = open + 1)))
        val request = requireNotNull(policy.poll(target, obs.copy(readyMs = target)))
        assertEquals("deadline", request.kind)
        assertNull(request.q)
        assertNull(policy.poll(target + 1))
    }

    @Test
    fun observationAndDispatchAgesIncludeExactlyTwoSeconds() {
        val request = requireNotNull(policy.poll(open + 2_000, obs.copy(route = "C")))
        assertFalse(policy.claim(request, open + 1_999))
        assertTrue(policy.dispatch(request, open + 4_000) { true })
        assertFalse(policy.dispatch(request, open + 4_000) { true })
    }

    @Test
    fun sameTimeRebookingInvalidatesOldRequestAndObservations() {
        val old = requireNotNull(policy.poll(open, obs))
        val newId = policy.arm(target, nowMs = open + 10)
        assertNotEquals(reservation, newId)
        assertFalse(policy.cancel(reservation))
        assertFalse(policy.complete(old, started = true))
        assertFalse(policy.claim(old, open + 20))
        assertNull(policy.poll(open + 20, obs))
        assertTrue(policy.cancel(newId))
        assertNull(policy.poll(target))
    }

    @Test
    fun failedEarlyOutputAllowsOnlyDeadline() {
        val request = requireNotNull(policy.poll(open, obs.copy(q = Math.nextUp(0.4))))
        assertFalse(policy.dispatch(request, open) { false })
        assertNull(policy.poll(open + 10, obs))
        val deadline = requireNotNull(policy.poll(target))
        assertEquals("deadline", deadline.kind)
        assertTrue(policy.claim(deadline, target))
        assertTrue(policy.complete(deadline, started = true))
        assertNull(policy.poll(target + 1_000))
    }

    @Test
    fun earlyClaimSuppressesConcurrentDeadlineUntilCompletion() {
        val request = requireNotNull(policy.poll(target - 1, obs.copy(readyMs = target - 1)))
        assertTrue(policy.claim(request, target - 1))
        assertFalse(policy.claim(request, target - 1))
        assertNull(policy.poll(target))
        assertTrue(policy.complete(request, started = true))
        assertNull(policy.poll(target + 1))
    }

    @Test
    fun deadlineStaysDueAfterClockRollbackAndRetryHasNewIdentity() {
        val first = requireNotNull(policy.poll(target))
        assertNull(policy.poll(target - 500, obs.copy(readyMs = target - 500)))
        assertTrue(policy.claim(first, target))
        assertTrue(policy.complete(first, started = false))
        val second = requireNotNull(policy.poll(target))
        assertNotEquals(first.requestId, second.requestId)
        assertFalse(policy.complete(first, started = false))
        assertTrue(policy.dispatch(second, target) { true })
    }

    @Test
    fun expiredEarlyAndThrowingDeadlineCanRecover() {
        val first = requireNotNull(policy.poll(open, obs))
        assertFalse(policy.claim(first, open + 2_001))
        val deadline = requireNotNull(policy.poll(target))
        try {
            policy.dispatch(deadline, target) { throw IllegalStateException("No output") }
            fail("Output failure must propagate")
        } catch (e: IllegalStateException) {
            assertEquals("No output", e.message)
        }
        assertEquals("deadline", policy.poll(target + 1)?.kind)
    }

    @Test
    fun lostEarlyBroadcastCannotConsumeDeadline() {
        val lost = requireNotNull(policy.poll(target - 1, obs.copy(readyMs = target - 1)))
        assertFalse(policy.claim(lost, target))
        val deadline = requireNotNull(policy.poll(target))
        assertFalse(policy.complete(lost, started = true))
        assertTrue(policy.claim(deadline, target))
    }

    @Test
    fun noModelAndStreamResetKeepDeadlineArmed() {
        val engine = AndroidAic(null)
        val id = engine.alarm.arm(target, open)
        assertNull(engine.alarm.poll(open, obs))
        assertEquals(Update(), engine.step(null, open, streamsOk = false))
        engine.resetStream()
        val request = requireNotNull(engine.poll(target))
        assertEquals(id, request.reservation)
        assertEquals("deadline", request.kind)
        assertNull(engine.poll(target + 1))
    }

    @Test
    fun invalidThresholdAndExpiredBookingsAreRejected() {
        for (v in listOf(0.0, 1.0, Double.NaN, Double.NEGATIVE_INFINITY)) {
            assertTrue(runCatching { AlarmPolicy(v) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertTrue(runCatching { policy.arm(target, target) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(reservation, policy.reservation)
    }
}
