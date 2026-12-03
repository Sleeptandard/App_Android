package com.leejang.sleeptandard.Potch

import kotlin.math.abs
import kotlin.math.roundToInt

internal data class V640BeatInterval(val time: Double, val millis: Double, val continuity: Int)

internal fun v640QrsKernel(sampleRate: Double) = V640Dsp.firBandpass(sampleRate, 5.0, 25.0, 101)

/** Causal QRS detector and ECG-derived respiration amplitude from iOS SwiftECGEngine. */
internal class V640EcgEngine(private val sampleRate: Double = 250.0) {
    private val qrsKernel = v640QrsKernel(sampleRate)
    private val envTaps = maxOf(3, (0.10 * sampleRate).roundToInt()) or 1
    private val qrsFilter = V640Fir(qrsKernel)
    private val energyFilter = V640Fir(DoubleArray(envTaps) { 1.0 / envTaps }, false)
    private val delay = (qrsKernel.size - 1) / (2.0 * sampleRate)
    private val minDistance = maxOf(4, (0.28 * sampleRate).roundToInt())
    private val backWindow = maxOf(6, (0.11 * sampleRate).roundToInt())
    private var previousQrs: Double? = null
    private var tailTimes = DoubleArray(0)
    private var tailQrs = DoubleArray(0)
    private var tailEnergy = DoubleArray(0)
    private val medHistory = ArrayDeque<Double>()
    private val maxHistory = ArrayDeque<Double>()
    private val p99History = ArrayDeque<Double>()
    private var lastRTime: Double? = null
    private var lastAmplitude = 0.0
    var lastPeakToPeak = 0.0
        private set
    var continuity = 0
        private set
    val intervals = ArrayDeque<V640BeatInterval>()
    val rTimes = ArrayDeque<Double>()
    val pendingRTimes = ArrayDeque<Double>()

    fun reset() {
        resetSegment()
        continuity = 0
        lastPeakToPeak = 0.0
        p99History.clear()
        intervals.clear()
        rTimes.clear()
        pendingRTimes.clear()
    }

    private fun resetSegment() {
        qrsFilter.reset()
        energyFilter.reset()
        previousQrs = null
        tailTimes = DoubleArray(0)
        tailQrs = DoubleArray(0)
        tailEnergy = DoubleArray(0)
        medHistory.clear()
        maxHistory.clear()
        lastRTime = null
        lastAmplitude = 0.0
        continuity++
    }

    fun step(end: Double, times: DoubleArray, samples: DoubleArray, leadOff: Boolean, discontinuity: Boolean): DoubleArray {
        if (discontinuity || leadOff) resetSegment()
        val filtered = if (!discontinuity && !leadOff && samples.isNotEmpty()) {
            detectPeaks(times, samples)
        } else {
            DoubleArray(0)
        }
        while (intervals.firstOrNull()?.let { it.time < end - 185.0 } == true) intervals.removeFirst()
        while (rTimes.firstOrNull()?.let { it < end - 35.0 } == true) rTimes.removeFirst()
        return filtered
    }

    private fun detectPeaks(times: DoubleArray, samples: DoubleArray): DoubleArray {
        val qrs = qrsFilter.process(samples)
        var previous = previousQrs ?: qrs[0]
        val energy = energyFilter.process(DoubleArray(qrs.size) { i ->
            val diff = qrs[i] - previous
            previous = qrs[i]
            diff * diff
        })
        previousQrs = previous
        val curMed = V640Dsp.median(energy.asList())
        val curMax = energy.max()
        val noiseMed = if (medHistory.isEmpty()) curMed else V640Dsp.median(medHistory)
        val signalMax = if (medHistory.isEmpty()) curMax else V640Dsp.percentile(maxHistory, 75.0)
        val threshold = maxOf(100.0, 6.0 * noiseMed, 0.14 * signalMax)
        if (qrs.size >= 10) p99History.appendBounded(V640Dsp.percentile(qrs.map { abs(it) }, 99.0), 20)
        val p99 = if (p99History.isEmpty()) 0.0 else V640Dsp.median(p99History)
        val minAmplitude = maxOf(40.0, 0.12 * p99)

        val t = tailTimes + times
        val wave = tailQrs + qrs
        val e = tailEnergy + energy
        val absWave = wave.map { abs(it) }
        var lastEnergyIndex = -minDistance
        for (idx in maxOf(1, tailTimes.size - 1) until e.lastIndex) {
            val v = e[idx]
            if (v <= e[idx - 1] || v < e[idx + 1] || v <= threshold) continue
            if (idx - lastEnergyIndex < minDistance && v <= e[lastEnergyIndex]) continue
            lastEnergyIndex = idx
            val lo = maxOf(1, idx - backWindow)
            if (lo >= idx) continue
            var k = lo
            for (j in lo + 1 until idx) if (absWave[j] > absWave[k]) k = j
            val amplitude = absWave[k]
            if (amplitude < minAmplitude) continue
            val denom = absWave[k - 1] - 2.0 * amplitude + absWave[k + 1]
            var peak = t[k] - delay
            if (abs(denom) > 1e-6) {
                val delta = 0.5 * (absWave[k - 1] - absWave[k + 1]) / denom
                if (abs(delta) < 1.0) peak += delta / sampleRate
            }
            val prev = lastRTime
            if (prev != null && peak - prev < 0.25) {
                if (amplitude > lastAmplitude) {
                    lastRTime = peak
                    lastAmplitude = amplitude
                    if (rTimes.isNotEmpty()) rTimes[rTimes.lastIndex] = peak
                    if (pendingRTimes.isNotEmpty()) pendingRTimes[pendingRTimes.lastIndex] = peak
                }
                continue
            }

            val segment = wave.asList().subList(maxOf(0, k - 15), k + 1)
            lastPeakToPeak = segment.max() - segment.min()
            if (prev != null) {
                val millis = (peak - prev) * 1000.0
                if (millis in 300.0..2000.0) intervals.addLast(V640BeatInterval(peak, millis, continuity))
            }
            lastRTime = peak
            lastAmplitude = amplitude
            rTimes.addLast(peak)
            pendingRTimes.addLast(peak)
        }
        if ((curMax > 0 && (maxHistory.isEmpty() || curMax <= 12.0 * maxOf(V640Dsp.median(maxHistory), 1.0))) ||
            maxHistory.isEmpty()
        ) {
            medHistory.appendBounded(curMed, 8)
            maxHistory.appendBounded(curMax, 8)
        }
        val start = maxOf(0, e.size - maxOf(backWindow + 4, 32))
        tailTimes = t.copyOfRange(start, t.size)
        tailQrs = wave.copyOfRange(start, wave.size)
        tailEnergy = e.copyOfRange(start, e.size)
        return qrs
    }
}
