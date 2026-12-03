package com.leejang.sleeptandard.Potch

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

internal data class V640BreathInterval(
    val start: Double, val end: Double, val seconds: Double, val continuity: Int, val quality: Double
)

internal fun v640RespirationKernel(sampleRate: Int) =
    V640Dsp.firBandpass(sampleRate.toDouble(), 0.08, 0.45, 12 * sampleRate + 1)

/** iOS SwiftRespEngine: 10 Hz impedance/EDR spectra and continuity-aware impedance breath intervals. */
internal class V640RespEngine(private val psdInterval: Int) {
    private data class Estimate(val bpm: Double, val quality: Double, val intervals: List<V640BreathInterval>)

    private val kernel = v640RespirationKernel(V640Waveforms.RESPIRATION_RATE_HZ)
    private val impedanceFilter = V640Fir(kernel)
    private val edrFilter = V640Fir(kernel)
    private val hann = V640Dsp.hanning(600)
    private val nFft = 2048
    private val bpmPerBin = (10.0 / nFft) * 60.0
    private val bins = (0..nFft / 2).filter { it * bpmPerBin in 8.0..24.0 }
    private val impedance = ArrayDeque<Double>()
    private val edr = ArrayDeque<Double>()
    private val times = ArrayDeque<Double>()
    private val groups = ArrayDeque<Int>()
    var continuity = 0
        private set
    private var seconds = 0
    private var lastRaw = 0.0
    private var lastEnd: Double? = null
    private var lastValid = -1e9
    val intervals = ArrayDeque<V640BreathInterval>()
    var rr = Double.NaN
        private set
    var entropy = Double.NaN
        private set
    var ampBurst = 1.0
        private set
    var rmssd = Double.NaN
        private set
    var sdbb = Double.NaN
        private set
    var sqi = 0.0
        private set

    private var active = 0
    private var activeSince = 0.0
    private var failures = 0
    private var recoveryCount = 0
    private var recoveryRr: Double? = null
    private var pendingPath: Int? = null
    private var pendingCount = 0
    private var pendingRr: Double? = null

    fun reset() {
        resetFilters()
        continuity = 0
        seconds = 0
        lastRaw = 0.0
        lastEnd = null
        lastValid = -1e9
        impedance.clear()
        edr.clear()
        times.clear()
        groups.clear()
        intervals.clear()
        rr = Double.NaN
        entropy = Double.NaN
        ampBurst = 1.0
        rmssd = Double.NaN
        sdbb = Double.NaN
        sqi = 0.0
    }

    private fun clearPending() {
        pendingPath = null
        pendingCount = 0
        pendingRr = null
    }

    private fun resetFilters() {
        impedanceFilter.reset()
        edrFilter.reset()
        active = 0
        activeSince = 0.0
        failures = 0
        recoveryCount = 0
        recoveryRr = null
        clearPending()
        continuity++
    }

    fun step(end: Double, samples: DoubleArray, peakToPeak: Double, leadOff: Boolean, discontinuity: Boolean): DoubleArray {
        seconds++
        if (discontinuity || leadOff) resetFilters()
        if (leadOff) {
            sqi = 0.0
            rmssd = Double.NaN
            sdbb = Double.NaN
            return DoubleArray(0)
        }

        val raw = when {
            samples.size >= 10 -> {
                val q = samples.size / 10
                DoubleArray(10) { b ->
                    val start = b * q
                    val stop = if (b == 9) samples.size else (b + 1) * q
                    var sum = 0.0
                    for (i in start until stop) sum += samples[i]
                    sum / (stop - start)
                }
            }
            samples.isNotEmpty() -> DoubleArray(10) { samples.average() }
            else -> DoubleArray(10) { lastRaw }
        }
        lastRaw = raw[9]
        val filteredImpedance = impedanceFilter.process(raw)
        val filteredEdr = edrFilter.process(DoubleArray(10) { peakToPeak })
        for (i in 0..9) {
            impedance.appendBounded(filteredImpedance[i], 1800)
            edr.appendBounded(filteredEdr[i], 1800)
            times.appendBounded(end - 0.95 + i * 0.1, 1800)
            groups.appendBounded(continuity, 1800)
        }

        ampBurst = 1.0
        if (impedance.size >= 900) {
            val blockCount = impedance.size / 150
            val start = impedance.size - blockCount * 150
            val blocks = (0 until blockCount).map { b ->
                V640Dsp.std(impedance.subList(start + b * 150, start + (b + 1) * 150))
            }
            val baseline = V640Dsp.median(blocks)
            if (baseline > 1e-6) ampBurst = minOf(5.0, blocks.last() / baseline)
        }

        if (impedance.size >= 600 && (seconds % psdInterval == 0 || seconds == 60)) updateSpectrum()
        if (seconds % 2 == 0 || seconds == 25) updateBreathIntervals(end)
        return filteredImpedance
    }

    private fun updateSpectrum() {
        fun spectrum(buffer: ArrayDeque<Double>): List<Double> {
            val tail = buffer.takeLast(600)
            val mean = tail.average()
            val power = V640Dsp.fftPower(DoubleArray(600) { (tail[it] - mean) * hann[it] }, nFft)
            return bins.map { power[it] }
        }

        val pc = spectrum(impedance)
        val pe = spectrum(edr)
        val snrC = pc.max() / maxOf(V640Dsp.median(pc), 1e-12)
        val snrE = pe.max() / maxOf(V640Dsp.median(pe), 1e-12)
        val sumC = maxOf(pc.sum(), 1e-12)
        val sumE = maxOf(pe.sum(), 1e-12)
        val combined = pc.indices.map { snrC * (pc[it] / sumC) + snrE * (pe[it] / sumE) }
        val den = maxOf(combined.sum(), 1e-12)
        val best = combined.indices.maxBy { combined[it] }
        rr = bins[best] * bpmPerBin
        entropy = -combined.sumOf {
            val p = it / den
            p * ln(p + 1e-12)
        } / ln(combined.size.toDouble())
        sqi = ((maxOf(snrC, snrE) - 1.5) / 6.5).coerceIn(0.0, 1.0)
    }

    private fun estimate(values: List<Double>, t: List<Double>, polarity: Double, low: Double, high: Double): Estimate? {
        val range = high - low
        if (!range.isFinite() || range < 1.0) return null
        val prominence = maxOf(1.0, 0.12 * range)
        val wave = values.map { it * polarity }
        val threshold = (if (polarity > 0) low else -high) + 0.55 * range
        val peaks = mutableListOf<Int>()
        for (i in 1 until wave.lastIndex) {
            val v = wave[i]
            if (v <= wave[i - 1] || v < wave[i + 1] || v <= threshold) continue
            var left = i
            var right = i
            while (left > 0 && wave[left - 1] <= v) left--
            while (right < wave.lastIndex && wave[right + 1] <= v) right++
            val base = maxOf(wave.subList(left, i + 1).min(), wave.subList(i, right + 1).min())
            if (v - base < prominence) continue
            val last = peaks.lastOrNull()
            if (last != null && i - last < 20) {
                if (v > wave[last]) peaks[peaks.lastIndex] = i
            } else {
                peaks.add(i)
            }
        }
        val physical = peaks.zipWithNext().map { (a, b) -> t[a] to t[b] }.filter { (a, b) -> b - a in 2.0..15.0 }
        if (physical.size < 2) return null
        val ref = physical.map { it.second - it.first }.sorted()[physical.size / 2]
        val used = physical.filter { (a, b) -> abs(b - a - ref) / ref <= 0.40 }
        if (used.size < 2) return null
        val lengths = used.map { it.second - it.first }
        val mean = lengths.average()
        val bpm = 60.0 / mean
        if (bpm !in 4.0..30.0) return null
        val regularity = (1.0 - V640Dsp.std(lengths) / maxOf(mean, 1e-9)).coerceIn(0.0, 1.0)
        val quality = 0.75 * regularity + 0.25 * (minOf(3.0, range / prominence) / 3.0)
        return Estimate(bpm, quality, used.map { (a, b) -> V640BreathInterval(a, b, b - a, continuity, quality) })
    }

    private fun select(candidates: List<Estimate?>, now: Double): Estimate? {
        val primary = candidates[0]
        val canSwitch = activeSince <= 0.0 || now - activeSince >= 10.0
        if (active != 0) {
            if (primary == null) {
                recoveryCount = 0
                recoveryRr = null
            } else {
                recoveryCount = if (recoveryRr?.let { abs(it - primary.bpm) <= 2.0 } != false) recoveryCount + 1 else 1
                recoveryRr = primary.bpm
                if (recoveryCount >= 5 && canSwitch) {
                    active = 0
                    activeSince = now
                    failures = 0
                    recoveryCount = 0
                    recoveryRr = null
                    clearPending()
                    return primary
                }
            }
        }
        candidates[active]?.let {
            failures = 0
            clearPending()
            return it
        }
        failures++
        if (failures < 5) return null
        val fallback = 1 - active
        val candidate = candidates[fallback] ?: run {
            clearPending()
            return null
        }
        pendingCount = if (pendingPath == fallback && pendingRr?.let { abs(it - candidate.bpm) <= 2.0 } != false) {
            pendingCount + 1
        } else {
            1
        }
        pendingPath = fallback
        pendingRr = candidate.bpm
        if (pendingCount < 5 || !canSwitch) return null
        active = fallback
        activeSince = now
        failures = 0
        recoveryCount = 0
        recoveryRr = null
        clearPending()
        return candidate
    }

    private fun updateBreathIntervals(now: Double) {
        if (intervals.isNotEmpty() && now - lastValid > 30.0) {
            intervals.clear()
            lastEnd = null
        }
        while (intervals.firstOrNull()?.let { it.end < now - 180.0 } == true) intervals.removeFirst()

        if (groups.size >= 250) {
            val start = maxOf(groups.size - 450, groups.indexOfLast { it != continuity } + 1)
            if (groups.size - start >= 250) {
                val wave = impedance.subList(start, impedance.size)
                val t = times.subList(start, times.size)
                val low = V640Dsp.percentile(wave, 5.0)
                val high = V640Dsp.percentile(wave, 95.0)
                val selected = select(listOf(estimate(wave, t, 1.0, low, high), estimate(wave, t, -1.0, low, high)), now)
                if (selected != null && selected.quality >= 0.35) {
                    lastValid = now
                    for (interval in selected.intervals) {
                        if (lastEnd?.let { interval.end - it < 1.0 || interval.start < it - 0.25 } == true) continue
                        intervals.addLast(interval)
                        lastEnd = interval.end
                    }
                }
            }
        }

        rmssd = Double.NaN
        sdbb = Double.NaN
        if (intervals.size < 6) return
        val median = intervals.map { it.seconds }.sorted()[intervals.size / 2]
        val cleaned = intervals.filter { abs(it.seconds - median) / median <= 0.40 }
        if (cleaned.size < 6) return
        sdbb = V640Dsp.std(cleaned.map { it.seconds * 1000.0 })
        val diffs = cleaned.zipWithNext().mapNotNull { (a, b) ->
            if (a.continuity == b.continuity && abs(b.start - a.end) <= 0.5) (b.seconds - a.seconds) * 1000.0 else null
        }
        if (diffs.size >= 4) rmssd = sqrt(diffs.sumOf { it * it } / diffs.size)
    }
}
