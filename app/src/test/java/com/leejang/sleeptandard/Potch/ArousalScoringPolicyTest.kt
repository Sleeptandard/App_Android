package com.leejang.sleeptandard.Potch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class ArousalScoringPolicyTest {
    @Test
    fun rrExtractionDefaultsMatchPythonAnalyzer() {
        val config = ArousalConfig()

        assertEquals(4.0 / 60.0, config.respLowCutHz, 1e-12)
        assertEquals(4.0, config.rrMinBpm, 0.0)
        assertEquals(75.0, config.ppgRespMinPeakToPeakAmplitude, 0.0)
    }

    @Test
    fun rrRiseHillStartsAtOneAndReachesNinetyFiveAtOnePointFive() {
        fun score(rise: Double) = RrRiseHillScorePolicy.score(
            riseBpm = rise,
            startBpm = 1.0,
            ninetyFiveBpm = 1.5,
            exponent = 3.0
        )

        assertEquals(0.0, score(0.99), 0.0)
        assertEquals(0.0, score(1.0), 0.0)
        assertEquals(0.95, score(1.5), 1e-12)
        assertEquals(1.0, score(100.0), 1e-6)
    }

    @Test
    fun hrRiseHillMatchesPythonCalibrationPoints() {
        fun score(rise: Double) = HeartRateRiseHillScorePolicy.score(
            riseBpm = rise,
            firstRiseBpm = 1.5,
            firstScore = 0.40,
            secondRiseBpm = 3.0,
            secondScore = 0.85
        )

        assertEquals(0.0, score(0.0), 0.0)
        assertEquals(0.40, score(1.5), 1e-12)
        assertEquals(0.85, score(3.0), 1e-12)
    }

    @Test
    fun peakHoldKeepsAndExtendsOnlyWhenMaximumIncreases() {
        val hold = PeakScoreHold(durationMillis = 30_000L)

        assertEquals(0.60, hold.update(0.60, 1_000L)!!, 0.0)
        assertEquals(0.60, hold.update(0.20, 20_000L)!!, 0.0)
        assertEquals(0.80, hold.update(0.80, 25_000L)!!, 0.0)
        assertEquals(0.80, hold.update(null, 54_999L)!!, 0.0)
        assertEquals(null, hold.update(null, 55_000L))
    }

    @Test
    fun binaryHoldRefreshesWheneverThresholdIsDetectedAgain() {
        val hold = BinaryScoreHold(durationMillis = 60_000L)

        assertEquals(1.0, hold.update(true, 1_000L), 0.0)
        assertEquals(1.0, hold.update(false, 40_000L), 0.0)
        assertEquals(1.0, hold.update(true, 50_000L), 0.0)
        assertEquals(1.0, hold.update(false, 109_999L), 0.0)
        assertEquals(0.0, hold.update(false, 110_000L), 0.0)
    }

    @Test
    fun hrvScoreUsesTheFullLfHfScore() {
        val state = processV640Hrv(respiratoryRate = 12.0)

        assertTrue(state.hrvFrequencyRejectionReasons, state.hrvFrequencyUsable)
        assertTrue(requireNotNull(state.hrvRmssdMs) > 0.0)
        assertEquals(100.0, requireNotNull(state.hrvScore), 1e-12)
        assertEquals(25.0, state.finalWakeScore, 1e-12)
    }

    @Test
    fun validRmssdCannotSupplyAnHrvScoreWhenLfHfIsRejected() {
        val state = processV640Hrv(respiratoryRate = null)

        assertTrue(requireNotNull(state.hrvRmssdMs) > 0.0)
        assertTrue(requireNotNull(state.hrvLfHf) > 2.0)
        assertFalse(state.hrvFrequencyUsable)
        assertFalse(state.hrvEvidence.usable)
        assertEquals(MetricCalculationState.REJECTED, state.hrvCalculationStatus.state)
        assertNull(state.hrvScore)
        assertEquals(0.0, state.finalWakeScore, 1e-12)
    }

    private fun processV640Hrv(respiratoryRate: Double?): ArousalState {
        var elapsed = 0.0
        val intervals = List(120) {
            val duration = 1.0 + 0.15 * sin(2.0 * PI * 0.10 * elapsed) +
                    0.11 * sin(2.0 * PI * 0.21 * elapsed)
            elapsed += duration
            IbiInterval(duration, (elapsed * 250.0).toLong(), endSamplePosition = elapsed * 250.0)
        }
        return PotchArousalCalculator().processV640Burst(
            sensorData = SensorData(0L, 0, 0, 0, 0, 0, ByteArray(0), ByteArray(0)),
            heartRateEstimate = HeartRateEstimate(
                bpm = 60,
                ibiIntervals = intervals,
                peakCount = intervals.size + 1,
                intervalCount = intervals.size,
                averageIntervalSec = intervals.map { it.intervalSec }.average(),
                qualityScore = 1.0,
                source = HeartRateSource.ECG
            ),
            heartRateStatus = MetricCalculationStatus(state = MetricCalculationState.VALID),
            analysisSegmentId = 0L,
            respiration = V640RespirationInput(elapsed, respiratoryRate, 1.0, emptyList())
        )
    }

    @Test
    fun finalScoreUsesFixedWeightsAndTemperatureMultiplierOnly() {
        val withoutTemperature = FinalWakeScorePolicy.score(
            microScore = 0.5,
            hrScore = 0.5,
            hrvScore = 0.5,
            rrScore = 0.5,
            rrvScore = 0.5,
            temperatureActive = false
        )
        val withTemperature = FinalWakeScorePolicy.score(
            microScore = 0.5,
            hrScore = 0.5,
            hrvScore = 0.5,
            rrScore = 0.5,
            rrvScore = 0.5,
            temperatureActive = true
        )

        assertEquals(0.575, withoutTemperature, 1e-12)
        assertEquals(0.69, withTemperature, 1e-12)
    }

    @Test
    fun finalScoreKeepsPythonMaximumAboveOneHundred() {
        val maximum = FinalWakeScorePolicy.score(
            microScore = 1.0,
            hrScore = 1.0,
            hrvScore = 1.0,
            rrScore = 1.0,
            rrvScore = 1.0,
            temperatureActive = true
        )

        assertEquals(1.38, maximum, 1e-12)
    }
}
