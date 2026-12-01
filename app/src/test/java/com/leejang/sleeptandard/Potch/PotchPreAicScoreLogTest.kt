package com.leejang.sleeptandard.Potch

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class PotchPreAicScoreLogTest {
    @Test fun fileNameUsesLocalAlarmSetTime() {
        val alarmSetTime = Instant.parse("2026-12-01T14:52:13Z").toEpochMilli()
        assertEquals(
            "preAIC_score_261201_235213.csv",
            PotchPreAicScoreLog.fileName(alarmSetTime, ZoneId.of("Asia/Seoul"))
        )
    }

    @Test fun writesRequestedScoresInOrderWithoutClampingOrReplacingMissingValues() {
        val state = ArousalState(
            microMovementScore = 0.0,
            hrScore = 35.5,
            hrvScore = 67.0,
            rrScore = null,
            rrvScore = Double.NaN,
            finalWakeScore = 138.0
        )
        assertEquals(
            "timestamp,micromovement_score,hr_score,hrv_score,rr_score,rrv_score,final_score\n",
            PotchPreAicScoreLog.header
        )
        assertEquals("1000,0.0,35.5,67.0,,,138.0\n", PotchPreAicScoreLog.encodeRow(1000L, state).decodeToString())
    }
}
