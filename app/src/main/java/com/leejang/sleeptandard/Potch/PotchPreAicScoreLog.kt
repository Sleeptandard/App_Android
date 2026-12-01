package com.leejang.sleeptandard.Potch

internal object PotchPreAicScoreLog : PotchAlarmCsvFormat(
    "preAIC_score", "pre_aic_score_file",
    "micromovement_score", "hr_score", "hrv_score", "rr_score", "rrv_score", "final_score"
) {
    fun encodeRow(phoneTimeMillis: Long, state: ArousalState): ByteArray = encodeValues(
        phoneTimeMillis,
        listOf(
            state.microMovementScore, state.hrScore, state.hrvScore,
            state.rrScore, state.rrvScore, state.finalWakeScore
        )
    )
}
