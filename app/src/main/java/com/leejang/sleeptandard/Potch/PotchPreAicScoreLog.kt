package com.leejang.sleeptandard.Potch

internal object PotchPreAicScoreLog : PotchAlarmCsvFormat(
    "preAIC_score", "pre_aic_score_file",
    "micromovement_score", "hr_score", "hrv_score", "rr_score", "rrv_score", "final_score"
) {
    fun encodeRow(phoneTimeMillis: Long, state: ArousalState): ByteArray = encodeValues(phoneTimeMillis, values(state))

    fun values(state: ArousalState): List<Double?> = listOf(
            state.microMovementScore, state.hrScore, state.hrvScore,
            state.rrScore, state.rrvScore, state.finalWakeScore
    )
}

internal object PotchDpScoreLog : PotchAlarmCsvFormat(
    "DP feature and score", "dp_feature_score_file",
    *(PotchDpFeatureLog.columns + PotchPreAicScoreLog.columns).toTypedArray()
) {
    fun encodeRow(phoneTimeMillis: Long, state: ArousalState, frame: V640DpFrame?, imuSampleCount: Int): ByteArray {
        val features = frame?.let { PotchDpFeatureLog.values(it, imuSampleCount) }
            ?: List(PotchDpFeatureLog.columns.size) { null }
        return encodeValues(phoneTimeMillis, features + PotchPreAicScoreLog.values(state))
    }
}
