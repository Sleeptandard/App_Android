package com.leejang.sleeptandard.Potch

import com.leejang.sleeptandard.backend.PotchRawFileContract
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AlarmLogSessionPolicyTest {
    private val start = 1_000L
    private fun scheduled() = AlarmLogSessionPolicy.schedule(emptyList(), 7, 900_000L, start, "a")

    @Test fun alarmSettingOpensRawAndStabilityWithoutConnectionState() {
        val session = scheduled().single()
        assertTrue(session.recordsRaw(start))
        assertTrue(session.recordsStability)
        assertFalse(session.recordsRaw(start - 1))
    }

    @Test fun alarmEditPreservesFileIdentityAndStartTime() {
        val edited = AlarmLogSessionPolicy.schedule(scheduled(), 7, 1_800_000L, 2_000L, "unused").single()
        assertEquals("a", edited.id)
        assertEquals(start, edited.startedAtMillis)
        assertEquals(1_800_000L, edited.targetTimeMillis)
    }

    @Test fun cancelStopsBothAndStaleCancelCannotStopEditedAlarm() {
        val edited = AlarmLogSessionPolicy.schedule(scheduled(), 7, 1_800_000L, 2_000L, "unused")
        assertEquals(edited, AlarmLogSessionPolicy.cancel(edited, 900_000L, 3_000L))
        val canceled = AlarmLogSessionPolicy.cancel(edited, 1_800_000L, 3_000L).single()
        assertFalse(canceled.recordsRaw(3_000L))
        assertFalse(canceled.recordsStability)
    }

    @Test fun ringingIsNotCancellation() {
        val ringing = AlarmLogSessionPolicy.ring(scheduled(), 7, 900_000L).single()
        assertEquals(AlarmLogPhase.RINGING, ringing.phase)
        assertTrue(ringing.recordsRaw(901_000L))
        assertTrue(ringing.recordsStability)
    }

    @Test fun recoverySurvivesLongBleGapOnlyForTheCurrentReservation() {
        val session = scheduled().single()
        val afterSevenMinutes = start + 7 * 60_000
        assertTrue(AlarmLogSessionPolicy.canRecover(session, afterSevenMinutes, 900_000, false))
        assertFalse(AlarmLogSessionPolicy.canRecover(session, afterSevenMinutes, 950_000, false))
        assertFalse(AlarmLogSessionPolicy.canRecover(session, 900_000, 900_000, false))
    }

    @Test fun recoveryStopsAtCancellationOrDismissalEvenIfAdditionalSensingCanStillRecord() {
        val tail = AlarmLogSessionPolicy.cancel(scheduled(), 900_000, 2_000, connected = true).single()
        assertTrue(tail.recordsRaw(3_000))
        assertFalse(AlarmLogSessionPolicy.canRecover(tail, 3_000, 900_000, false))
        val ringing = AlarmLogSessionPolicy.ring(scheduled(), 7, 900_000).single()
        assertTrue(AlarmLogSessionPolicy.canRecover(ringing, 900_100, null, true))
        assertFalse(AlarmLogSessionPolicy.canRecover(ringing, 900_100, null, false))
        val dismissed = ringing.dismiss(900_200)
        assertTrue(dismissed.recordsRaw(900_300))
        assertFalse(AlarmLogSessionPolicy.canRecover(dismissed, 900_300, null, false))
        assertFalse(AlarmLogSessionPolicy.canRecover(dismissed.close(900_300), 900_400, null, false))
    }

    @Test fun dismissalStopsStabilityNowAndRawExactlyFiveMinutesLater() {
        val ringing = AlarmLogSessionPolicy.ring(scheduled(), 7, 900_000L)
        val stopped = AlarmLogSessionPolicy.dismiss(ringing, "a", 910_000L).single()
        assertFalse(stopped.recordsStability)
        assertEquals(910_000L, stopped.stabilityStopAtMillis)
        assertTrue(stopped.recordsRaw(1_209_999L))
        assertFalse(stopped.recordsRaw(1_210_000L))
    }

    @Test fun duplicateDismissDoesNotExtendFiveMinuteDeadline() {
        val ringing = AlarmLogSessionPolicy.ring(scheduled(), 7, 900_000L)
        val stopped = AlarmLogSessionPolicy.dismiss(ringing, "a", 910_000L)
        assertEquals(stopped, AlarmLogSessionPolicy.dismiss(stopped, "a", 950_000L))
    }

    @Test fun rearmingAfterDismissalStartsDistinctFilesAndClosesOldTail() {
        val tail = AlarmLogSessionPolicy.dismiss(AlarmLogSessionPolicy.ring(scheduled(), 7, 900_000L), "a", 910_000L)
        val next = AlarmLogSessionPolicy.schedule(tail, 7, 2_000_000L, 920_000L, "b", connected = true)
        assertEquals("b", next.single { it.recordsRaw(930_000L) }.id)
        assertEquals(AlarmLogPhase.CLOSED, next.first().phase)
        assertEquals(next, AlarmLogSessionPolicy.finishAdditional(next, "a", tail.single().revision, 1_210_000L, false))
    }

    @Test fun newAlarmAfterCancellationCreatesNewFiles() {
        val canceled = AlarmLogSessionPolicy.cancel(scheduled(), 900_000L, 2_000L)
        val next = AlarmLogSessionPolicy.schedule(canceled, 7, 950_000L, 3_000L, "b")
        assertEquals("b", next.single { it.recordsStability }.id)
    }

    @Test fun serverSessionIdBecomesRawUploadPathIdentity() {
        val serverSessionId = "550e8400-e29b-41d4-a716-446655440000"
        val session = AlarmLogSessionPolicy.schedule(
            emptyList(),
            7,
            900_000L,
            start,
            serverSessionId
        ).single()
        val rawFile = File(
            "potch_packet_raw_data_20261001_220000_000_${session.id}.bin"
        )

        assertEquals(serverSessionId, session.id)
        assertEquals(serverSessionId, PotchRawFileContract.sessionId(rawFile))
    }

    @Test fun staleRingAndDismissAreIgnored() {
        assertEquals(scheduled(), AlarmLogSessionPolicy.ring(scheduled(), 7, 123L))
        assertEquals(scheduled(), AlarmLogSessionPolicy.dismiss(scheduled(), "a", 123L))
        assertEquals(scheduled(), AlarmLogSessionPolicy.finishAdditional(scheduled(), "a", 0, Long.MAX_VALUE, true))
    }

    @Test fun rearmingWithinFiveMinutesResumesSameFilesAndIgnoresPreviousDeadline() {
        val firstTail = AlarmLogSessionPolicy.cancel(scheduled(), 900_000L, 2_000L, connected = true).single()
        assertTrue(firstTail.recordsStability)
        assertTrue(firstTail.recordsRaw(301_999L))
        val resumed = AlarmLogSessionPolicy.schedule(listOf(firstTail), 7, 950_000L, 301_999L, "b", connected = true)
        assertEquals("a", resumed.single().id)
        assertEquals(start, resumed.single().alarmSetAtMillis)
        assertEquals(AlarmLogPhase.SCHEDULED, resumed.single().phase)
        val nextTail = AlarmLogSessionPolicy.cancel(resumed, 950_000L, 302_100L, connected = true)
        assertEquals(nextTail, AlarmLogSessionPolicy.finishAdditional(nextTail, "a", firstTail.revision, 302_200L, true))
        val revision = nextTail.single().revision
        assertEquals(nextTail, AlarmLogSessionPolicy.finishAdditional(nextTail, "a", revision, 602_099L, false))
        assertEquals(AlarmLogPhase.CLOSED,
            AlarmLogSessionPolicy.finishAdditional(nextTail, "a", revision, 602_100L, false).single().phase)
    }

    @Test fun deadlineOrImmediateStopOrMissingConnectionPreventsResume() {
        val tail = AlarmLogSessionPolicy.cancel(scheduled(), 900_000L, 2_000L, connected = true)
        val ended = AlarmLogSessionPolicy.finishAdditional(tail, "a", tail.single().revision, 3_000L, true)
        assertEquals(3_000L, ended.single().rawStopAtMillis)
        assertEquals("b", AlarmLogSessionPolicy.schedule(ended, 7, 950_000L, 4_000L, "b", connected = true).last().id)
        assertEquals("b", AlarmLogSessionPolicy.schedule(tail, 7, 950_000L, 4_000L, "b").last().id)
        assertEquals("b", AlarmLogSessionPolicy.schedule(tail, 7, 950_000L, 302_000L, "b", connected = true).last().id)
    }
}
