package com.leejang.sleeptandard.Potch

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object PotchDpFeatureLog {
    private val nameFormat = DateTimeFormatter.ofPattern("yyMMdd_HHmmss", Locale.ROOT)
    val header = listOf(
        "timestamp",
        "ecg_hr_30s_bpm", "ecg_hr_10s_bpm", "ecg_hr_burst_10s_pct",
        "ecg_hrv_rmssd_30s_ms", "ecg_hrv_rmssd_180s_ms", "ecg_hrv_sdnn_180s_ms", "ecg_hrv_lf_hf_180s_ratio",
        "resp_rr_60s_brpm", "resp_rrv_rmssd_180s_ms", "resp_rrv_sdbb_180s_ms",
        "resp_spectral_entropy_60s", "resp_amplitude_burst_ratio",
        "ppg_pulse_wave_amplitude_drop_pct", "ecg_ppg_ptt_20s_ms",
        "imu_activity_1s_mg", "imu_activity_10s_mg", "imu_activity_30s_mg", "imu_posture_tilt_deg",
        "dp_sqi_ecg", "dp_sqi_ppg", "dp_sqi_resp",
        "ppg_3ch_lower_envelope_rr_brpm", "ppg_3ch_lower_envelope_rrv_rmssd_ms",
        "dp_hr_delta_3min_bpm", "dp_rr_delta_3min_brpm",
        "imu_micro_0_5_to_5hz_var_g2", "imu_micro_max_axis_delta_g", "imu_micro_event_ge_0_05g"
    ).joinToString(",") + "\n"
    private val headerBytes = header.toByteArray(Charsets.UTF_8)

    fun fileName(alarmSetAtMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val stamp = nameFormat.format(Instant.ofEpochMilli(alarmSetAtMillis).atZone(zone))
        return "DP feature_$stamp.csv"
    }

    fun encodeRow(phoneTimeMillis: Long, frame: V640DpFrame, imuSampleCount: Int): ByteArray {
        // DP can display PPG-derived HR when ECG is unavailable. The ECG columns require ECG HR.
        val ecgHr = frame.hrSource == 1.0
        val respirationAvailable = frame.leadOffFlag == 0.0
        val activityAvailable = imuSampleCount >= 4
        val microMovementAvailable = imuSampleCount >= 2
        val features = listOf(
            frame.hr30s.takeIf { ecgHr }, frame.hr10s.takeIf { ecgHr }, frame.hrBurstPct.takeIf { ecgHr && frame.hr10s.isFinite() },
            frame.hrvRmssd30s, frame.hrvRmssd180s, frame.hrvSdnn180s, frame.hrvLfHf180s,
            frame.respRr60s.takeIf { respirationAvailable }, frame.respRrvRmssd180s, frame.respRrvSdbb180s,
            frame.respEntropy60s.takeIf { respirationAvailable }, frame.respAmpBurst.takeIf { respirationAvailable },
            frame.ppgPwadDropPct, frame.pttMs20s,
            frame.accAct1sMg.takeIf { activityAvailable }, frame.accAct10sMg.takeIf { activityAvailable },
            frame.accAct30sMg.takeIf { activityAvailable }, frame.accTiltDeg.takeIf { activityAvailable },
            frame.sqiEcg, frame.sqiPpg, frame.sqiResp,
            // The current iOS/Android DP has no three-channel lower-envelope respiration output.
            null, null,
            frame.hrChange3m, frame.rrChange3m.takeIf { respirationAvailable },
            frame.accMicroVar.takeIf { microMovementAvailable }, frame.accMicroMaxDeltaG.takeIf { microMovementAvailable },
            frame.accMicroEvent.takeIf { microMovementAvailable }
        )
        return features.joinToString(",", prefix = "$phoneTimeMillis,", postfix = "\n") { value ->
            value?.takeIf { it.isFinite() }?.toString().orEmpty()
        }.toByteArray(Charsets.UTF_8)
    }

    /** Keep complete rows after process death or a partial write. */
    fun prepareForAppend(file: File) {
        RandomAccessFile(file, "rw").use { log ->
            val existingPrefix = ByteArray(minOf(log.length(), headerBytes.size.toLong()).toInt())
            log.readFully(existingPrefix)
            if (!existingPrefix.contentEquals(headerBytes.copyOf(existingPrefix.size))) {
                throw IOException("Unexpected DP feature CSV header")
            }
            if (existingPrefix.size < headerBytes.size) {
                log.write(headerBytes, existingPrefix.size, headerBytes.size - existingPrefix.size)
                return
            }
            var lastByte = log.length() - 1
            while (lastByte >= headerBytes.lastIndex) {
                log.seek(lastByte)
                if (log.readByte().toInt() == '\n'.code) break
                lastByte--
            }
            log.setLength(lastByte + 1)
        }
    }
}
