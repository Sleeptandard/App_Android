package com.leejang.sleeptandard.Potch

internal object PotchBundleFeatures {
    val header = "timestamp_ms,elapsed_s,valid_mask,lead_off_flag,sqi_ecg,sqi_ppg,sqi_resp," +
        "hr_10s,hr_30s,hr_burst_pct,hrv_rmssd_30s,hrv_rmssd_180s,hrv_sdnn_180s,hrv_pnn50_180s," +
        "hrv_lf_180s,hrv_hf_180s,hrv_lf_hf_180s,resp_rr_60s,resp_rrv_rmssd_180s,resp_rrv_sdbb_180s," +
        "resp_entropy_60s,resp_amp_burst,acc_x,acc_y,acc_z,acc_act_1s_mg,acc_act_10s_mg,acc_act_30s_mg," +
        "acc_tilt_deg,acc_sustained_s,ppg_pi_pct,ppg_pwad_drop_pct,ptt_ms_20s,ptt_drop_ms,hr_source,hrv_lf_hf_valid," +
        "hr_change_3m,rr_change_3m,acc_micro_var,acc_micro_max_delta_g,acc_micro_event,acc_strong_motion," +
        "ppg_hr_green,ppg_hr_3ch,ppg_hr_3ch_gated,ppg_hrv_rmssd_3ch,ppg_hrv_lf_hf_3ch,ppg_rr_3ch," +
        "ppg_rrv_rmssd_3ch,ppg_hr_quality,model_id,aic_score,sleep_stage,p_deep_n3,p_rem,p_light,p_arousal," +
        "is_deep_veto,deep_depth,concordance,pre_aic_micromovement,pre_aic_hr,pre_aic_hrv,pre_aic_rr,pre_aic_rrv\n"

    fun row(at: Long, frame: V640DpFrame, state: ArousalState): String {
        val dp = with(frame) {
            listOf(
                elapsedS, validMask, leadOffFlag, sqiEcg, sqiPpg, sqiResp,
                hr10s, hr30s, hrBurstPct, hrvRmssd30s, hrvRmssd180s, hrvSdnn180s, hrvPnn50_180s,
                hrvLf180s, hrvHf180s, hrvLfHf180s, respRr60s, respRrvRmssd180s, respRrvSdbb180s,
                respEntropy60s, respAmpBurst, accX, accY, accZ, accAct1sMg, accAct10sMg, accAct30sMg,
                accTiltDeg, accSustainedS, ppgPiPct, ppgPwadDropPct, pttMs20s, pttDropMs, hrSource, hrvLfHfValid,
                hrChange3m, rrChange3m, accMicroVar, accMicroMaxDeltaG, accMicroEvent, accStrongMotion,
                ppgHrGreen, ppgHr3Ch, ppgHr3ChGated, ppgHrvRmssd3Ch, ppgHrvLfHf3Ch, ppgRr3Ch,
                ppgRrvRmssd3Ch, ppgHrQuality
            )
        }
        val preAic = PotchPreAicScoreLog.values(state).take(5).map(::number)
        return (listOf(at.toString()) + dp.map(::number) +
            listOf(PotchSessionBundles.MODEL, number(state.finalWakeScore)) + List(8) { "" } + preAic)
            .joinToString(",", postfix = "\n")
    }

    private fun number(value: Double?): String = value?.takeIf(Double::isFinite)?.toString().orEmpty()
}
