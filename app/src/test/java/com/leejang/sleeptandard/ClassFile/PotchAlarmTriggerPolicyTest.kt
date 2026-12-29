package com.leejang.sleeptandard.ClassFile

import com.leejang.sleeptandard.Potch.aic.Observation
import org.junit.Assert.*
import org.junit.Test

class PotchAlarmTriggerPolicyTest {
    private val target = 2_000_000L
    private val opening = target - 20 * 60_000L
    private val theta = 0.14444355186802432
    private val booking = AlarmReservation(1, target, "A", 123L)
    private val atOpen = Observation(690, 690.0, opening, "G", null, 10, theta, "ok")
    private var active: AlarmReservation? = booking
    private var now = opening
    private var mono = 1000L
    private var attempts = 0
    private var starts = 0

    private fun runEarly(
        observation: Observation = atOpen, expected: AlarmReservation = booking,
        start: (() -> Boolean) -> Boolean = { valid -> valid() }
    ) = kotlinx.coroutines.runBlocking {
        PotchAlarmTriggerPolicy.dispatch(
            expected, observation, theta, 1000L, { now }, { mono }, { active == expected },
            { if (attempts > 0) false else { attempts++; true } }
        ) { valid ->
            start(valid).also { if (it) { starts++; active = null } }
        }

    }

    @Test fun onlyNewValidScoresAtOrAboveThreshold() {
        for (q in listOf(null, Double.NaN, Double.POSITIVE_INFINITY, 80.01, Math.nextDown(theta))) {
            assertFalse(runEarly(atOpen.copy(q = q)))
        }
        assertFalse(runEarly(atOpen.copy(consecutive = 9)))
        assertFalse(runEarly(atOpen.copy(status = "gap")))
        assertTrue(runEarly())
        assertEquals(1, starts)
        assertFalse(runEarly())
    }

    @Test fun beforeWindowOrBeforeBookingIsNotReplayed() {
        assertFalse(runEarly(atOpen.copy(readyMs = opening - 1)))
        assertFalse(runEarly(atOpen.copy(readyMs = opening + 1)))
        now += 1
        val late = booking.copy(armedAt = now)
        active = late
        assertFalse(runEarly(atOpen, late))
        assertTrue(runEarly(atOpen.copy(readyMs = now), late))
    }

    @Test fun deadlineOwnsTargetInstant() {
        now = target
        assertFalse(runEarly(atOpen.copy(readyMs = now)))
        assertEquals(0, attempts)
        now--
        assertTrue(runEarly(atOpen.copy(readyMs = now, q = Math.nextUp(theta))))
    }

    @Test fun audioPreparationCrossingDeadlineCannotConsumeIt() {
        now = target - 1
        assertFalse(runEarly(atOpen.copy(readyMs = now)) { valid -> now++; valid() })
        assertEquals(booking, active)
        assertEquals(0, starts)
    }

    @Test fun staleMonotonicAndWallTimesFailIndependently() {
        mono += 2001
        assertFalse(runEarly())
        mono--
        now += 2001
        assertFalse(runEarly())
        now--
        assertTrue(runEarly())
    }

    @Test fun failureRetainsDeadlineAndBlocksRepeatEvenAfterRearming() {
        assertFalse(runEarly { false })
        assertEquals(booking, active)
        assertFalse(runEarly())
        assertEquals(1, attempts)
        assertEquals(0, starts)
    }

    @Test fun cancellationAndSameTargetReplacementFenceOldWork() {
        val replacement = booking.copy(token = "B")
        assertFalse(runEarly { valid -> active = replacement; valid() })
        assertFalse(runEarly())
        assertFalse(replacement.matches(1, target, "A"))
        assertFalse(replacement.matches(1, target, null))
        assertTrue(replacement.matches(1, target, "B"))
        active = null
        assertFalse(runEarly())
    }

    @Test fun previousVersionGetsDeadlineOnly() {
        val legacy = booking.copy(token = "")
        active = legacy
        assertTrue(legacy.matches(1, target, null))
        assertFalse(runEarly(expected = legacy))
    }

    @Test fun eitherOutputIsSufficientButSilentEarlyNeverConsumesDeadline() {
        for (audio in listOf(false, true)) for (vibration in listOf(false, true)) {
            assertEquals(audio || vibration, PotchAlarmTriggerPolicy.shouldComplete(true, audio, vibration))
            assertTrue(PotchAlarmTriggerPolicy.shouldComplete(false, audio, vibration))
        }
    }
}
