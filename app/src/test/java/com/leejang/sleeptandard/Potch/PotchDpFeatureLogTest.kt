package com.leejang.sleeptandard.Potch

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PotchDpFeatureLogTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun fileNameUsesLocalAlarmSetTime() {
        val settingTime = Instant.parse("2026-12-01T14:52:13Z").toEpochMilli()
        assertEquals("DP feature_261201_235213.csv", PotchDpFeatureLog.fileName(settingTime, ZoneId.of("Asia/Seoul")))
    }

    @Test fun rowsKeepColumnOrderAndShowInvalidOrUndefinedValuesAsEmpty() {
        val frame = frame().copy(
            hrSource = 1.0, hr30s = 62.0, hr10s = 65.0, hrBurstPct = 6.0,
            hrvRmssd180s = 42.0, hrvSdnn180s = 57.0, hrvLfHf180s = 1.4,
            respRr60s = 16.0, respRrvRmssd180s = 221.0, respRrvSdbb180s = 281.0,
            respEntropy60s = 0.5, respAmpBurst = 1.2, ppgPwadDropPct = 4.0, pttMs20s = 210.0,
            accAct1sMg = 5.0, accTiltDeg = 12.0, sqiEcg = 0.9, sqiPpg = 0.8, sqiResp = 0.7,
            hrChange3m = 4.0, rrChange3m = 2.0, accMicroVar = 0.002, accMicroMaxDeltaG = 0.06, accMicroEvent = 1.0
        )
        val names = PotchDpFeatureLog.header.trimEnd().split(',')
        val cells = PotchDpFeatureLog.encodeRow(1_000L, frame, 64).decodeToString().removeSuffix("\n").split(',')
        assertEquals(names.size, cells.size)
        val values = names.zip(cells).toMap()
        assertEquals("1000", values["timestamp"])
        assertEquals("62.0", values["ecg_hr_30s_bpm"])
        assertEquals("65.0", values["ecg_hr_10s_bpm"])
        assertEquals("6.0", values["ecg_hr_burst_10s_pct"])
        assertEquals("", values["ecg_hrv_rmssd_30s_ms"])
        assertEquals("42.0", values["ecg_hrv_rmssd_180s_ms"])
        assertEquals("281.0", values["resp_rrv_sdbb_180s_ms"])
        assertEquals("1.2", values["resp_amplitude_burst_ratio"])
        assertEquals("210.0", values["ecg_ppg_ptt_20s_ms"])
        assertEquals("12.0", values["imu_posture_tilt_deg"])
        assertEquals("0.9", values["dp_sqi_ecg"])
        assertEquals("", values["ppg_3ch_lower_envelope_rr_brpm"])
        assertEquals("", values["ppg_3ch_lower_envelope_rrv_rmssd_ms"])
        assertEquals("2.0", values["dp_rr_delta_3min_brpm"])
        assertEquals("1.0", values["imu_micro_event_ge_0_05g"])

        val fallback = PotchDpFeatureLog.encodeRow(2_000L, frame.copy(hrSource = 2.0, leadOffFlag = 1.0), 0)
        val missing = names.zip(fallback.decodeToString().removeSuffix("\n").split(',')).toMap()
        assertEquals("", missing["ecg_hr_30s_bpm"])
        assertEquals("", missing["ecg_hr_10s_bpm"])
        assertEquals("", missing["resp_rr_60s_brpm"])
        assertEquals("", missing["imu_micro_event_ge_0_05g"])
    }

    @Test fun recoveryFinishesPartialHeaderAndRemovesOnlyIncompleteFinalRow() {
        val file = folder.newFile()
        file.writeText(PotchDpFeatureLog.header.take(12))
        PotchDpFeatureLog.prepareForAppend(file)
        assertEquals(PotchDpFeatureLog.header, file.readText())
        val row = PotchDpFeatureLog.encodeRow(1_000L, frame(), 0).decodeToString()
        file.appendText(row + "2000,unfinished")
        PotchDpFeatureLog.prepareForAppend(file)
        assertEquals(PotchDpFeatureLog.header + row, file.readText())
    }

    private fun frame(): V640DpFrame = V640DataProcessor().step(
        V640Chunk(1.0, doubleArrayOf(), doubleArrayOf(), doubleArrayOf(), emptyList(), doubleArrayOf(),
            doubleArrayOf(), emptyList(), leadOff = false, ecgDiscontinuity = false, ppgDiscontinuity = false)
    )
}
