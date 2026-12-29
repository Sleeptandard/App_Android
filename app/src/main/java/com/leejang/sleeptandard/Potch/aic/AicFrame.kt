package com.leejang.sleeptandard.Potch.aic

import com.leejang.sleeptandard.Potch.V640DpFrame

/** Read-only adapter. Positional order is part of the frozen SSE.jund contract. */
internal class AicFrame private constructor(
    val elapsedS: Double,
    private val values: DoubleArray,
    private val leadOffFlag: Double,
    private val sqiResp: Double,
    private val hrSource: Double,
    private val validMask: Double,
    private val hrvLfHfValid: Double
) {
    /** Null means abstain. C is SSE's respiratory fallback, not a second alarm head. */
    fun screened(): DoubleArray? {
        if (leadOffFlag != 0.0 || !sqiResp.isFinite() || sqiResp <= 0.0 ||
            !values[RR].isFinite()
        ) return null
        if (hrSource == 1.0 && hrvLfHfValid == 1.0 && sqiResp >= 0.35 &&
            validMask == 1.0 && values.all { it.isFinite() }
        ) return values.copyOf()
        if (!values[ENTROPY].isFinite() || !values[SDBB].isFinite()) return null
        return doubleArrayOf(values[ENTROPY], values[SDBB])
    }

    companion object {
        private const val RR = 6
        private const val ENTROPY = 8
        private const val SDBB = 15
        val features = listOf(
            "hr_30s", "hr_10s", "hr_burst_pct", "hrv_rmssd_30s", "hrv_rmssd_180s",
            "hrv_sdnn_180s", "resp_rr_60s", "resp_rrv_rmssd_180s", "resp_entropy_60s",
            "hrv_pnn50_180s", "hr_change_3m", "hrv_lf_180s", "hrv_hf_180s",
            "hrv_lf_hf_180s", "rr_change_3m", "resp_rrv_sdbb_180s", "resp_amp_burst"
        )
        val respiratoryFeatures = listOf(features[ENTROPY], features[SDBB])

        fun fromDp(frame: V640DpFrame): AicFrame = with(frame) {
            AicFrame(
                elapsedS,
                doubleArrayOf(
                    hr30s, hr10s, hrBurstPct, hrvRmssd30s, hrvRmssd180s,
                    hrvSdnn180s, respRr60s, respRrvRmssd180s, respEntropy60s,
                    hrvPnn50_180s, hrChange3m, hrvLf180s, hrvHf180s,
                    hrvLfHf180s, rrChange3m, respRrvSdbb180s, respAmpBurst
                ),
                leadOffFlag, sqiResp, hrSource, validMask, hrvLfHfValid
            )
        }
    }
}
