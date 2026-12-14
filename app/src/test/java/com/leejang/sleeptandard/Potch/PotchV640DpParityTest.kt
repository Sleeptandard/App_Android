
package com.leejang.sleeptandard.Potch

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PotchV640DpParityTest {
    @Test
    fun ecgRecoversThePythonReferenceAfterAmplitudeJump() {
        val processor = V640DataProcessor()
        val rows = (0 until 55).map { second ->
            val scale = if (second < 12) 2500.0 else 11250.0
            val times = samples(second, 250)
            val ecg = DoubleArray(times.size) { index ->
                val t = times[index]
                val phase = (t + 0.45) % 1.20
                scale * (gaussian(phase - 0.45, 0.014) + 0.24 * gaussian(phase - 0.78, 0.04))
            }
            processor.step(chunk(second, ecgTimes = times, ecg = ecg))
        }
        val lateHr = rows.drop(25).map { it.hr30s }
        assertTrue(lateHr.all { it.isFinite() })
        assertEquals(50.0, V640Dsp.median(lateHr), 0.3)
        assertTrue(processor.ecg.continuity > 0)
    }

    @Test
    fun leadOffErasesRrTrendUntilEnoughNewHistoryAccumulates() {
        val processor = V640DataProcessor()
        val rows = (0..235).map { second ->
            val times = samples(second, 250)
            val respiration = DoubleArray(times.size) { 10000.0 * sin(2.0 * PI * 0.21 * times[it]) }
            processor.step(chunk(second, ecgTimes = times, ecg = DoubleArray(times.size),
                respiration = respiration, leadOff = second == 145))
        }
        assertTrue(rows[144].rrChange3m.isFinite())
        assertTrue(rows[145].respRr60s.isFinite())
        assertTrue(rows.subList(145, 205).all { it.rrChange3m.isNaN() })
        assertTrue(rows.last().rrChange3m.isFinite())
    }

    @Test
    fun redAndIrSupplyFallbackWhenGreenIsSaturatedAndMotionGateExpiresAfter12Seconds() {
        val processor = V640DataProcessor()
        val rows = (0..43).map { second ->
            val times = samples(second, 128)
            val red = DoubleArray(times.size) { 42000.0 + 1500.0 * sin(2.0 * PI * 1.2 * times[it]) }
            val ir = DoubleArray(times.size) { 43000.0 + 1400.0 * sin(2.0 * PI * 1.2 * times[it] + 0.2) }
            val imu = List(64) { doubleArrayOf(if (second == 30 && it % 2 == 0) 1.5 else 0.0, 0.0, 1.0) }
            processor.step(chunk(second, opticalTimes = times, green = DoubleArray(128) { 524287.0 },
                red = red, ir = ir, imu = imu, leadOff = true))
        }
        assertTrue(rows[29].ppgHrGreen.isNaN())
        assertEquals(72.0, rows[29].hr10s, 0.5)
        assertEquals(2.0, rows[29].hrSource, 0.0)
        assertTrue(rows.subList(30, 42).all { it.ppgHr3Ch.isFinite() && it.hrSource == 0.0 && it.hr10s.isNaN() })
        assertEquals(2.0, rows[42].hrSource, 0.0)
        assertEquals(rows[42].ppgHr3Ch, rows[42].hr10s, 0.0)
    }

    private fun samples(second: Int, rate: Int) = DoubleArray(rate) { second + it.toDouble() / rate }

    private fun gaussian(value: Double, width: Double): Double {
        val normalized = value / width
        return exp(-0.5 * normalized * normalized)
    }

    private fun chunk(
        second: Int, ecgTimes: DoubleArray = DoubleArray(0), ecg: DoubleArray = DoubleArray(0),
        respiration: DoubleArray = DoubleArray(0), opticalTimes: DoubleArray = DoubleArray(0),
        green: DoubleArray = DoubleArray(0), red: DoubleArray = DoubleArray(0), ir: DoubleArray = DoubleArray(0),
        imu: List<DoubleArray> = emptyList(), leadOff: Boolean = false
    ) = V640Chunk(second + 1.0, ecgTimes, ecg, respiration, emptyList(), opticalTimes,
        green, imu, leadOff, ecgDiscontinuity = false, ppgDiscontinuity = false, red = red, ir = ir)
}
