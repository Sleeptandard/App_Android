package com.leejang.sleeptandard.Potch

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.sqrt

/** iOS SwiftPPGEngine: ECG-synchronized optical features and motion-gated Green HR. */
internal class V640PpgEngine(private val psdInterval: Int) {
    data class Output(
        val pi: Double, val pwad: Double, val ptt: Double, val pttDrop: Double,
        val sqi: Double, val hr: Double, val gatedHr: Double, val hrQuality: Double
    )

    private data class Hr(val bpm: Double, val quality: Double)
    private val pwadStages = listOf(
        V640SosStage(0.008245939688693778, 0.016491879377387556, 0.008245939688693778,
            -1.7517647747882332, 0.7876228897888066, 0.9115949039877719, -0.716241763753538),
        V640SosStage(1.0, -2.0, 1.0, -1.9642886136014506, 0.9651579277416682,
            -0.9198408436764657, 0.9198408436764657)
    )
    companion object {
        private val hrStages = listOf(
            V640SosStage(0.004446527860461536, 0.008893055720923072, 0.004446527860461536,
                -1.8306989740174762, 0.852155944883413, 0.824473432602449, -0.7019225442805312),
            V640SosStage(1.0, -2.0, 1.0, -1.9615766832592911, 0.9628482189218145,
                -0.8289199604629105, 0.8289199604629105)
        )

        fun filterHeartWave(samples: DoubleArray, mean: Double): DoubleArray =
            V640Sos.zeroPhase(hrStages, DoubleArray(samples.size) { samples[it] - mean })
    }
    private val pwadFilter = V640Sos(pwadStages, true)
    private val acTimes = ArrayDeque<Double>()
    private val acValues = ArrayDeque<Double>()
    private val dcHistory = ArrayDeque<Double>()
    private val pulseAmplitude = ArrayDeque<Pair<Double, Double>>()
    private val transitTime = ArrayDeque<Pair<Double, Double>>()
    private val greenChunks = ArrayDeque<DoubleArray>()
    private var previousGreen: Double? = null
    private var lastAgc = -1e9
    private var lastMotion = -1e9
    private var seconds = 0
    private var lastHr: Hr? = null
    private var lastHrTime = -1e9
    private var negativeActive = false
    private var positiveFailures = 0
    private var positiveRecovery = 0
    private var pendingBpm: Double? = null
    private var pendingCount = 0

    fun reset() {
        resetPulseFilter()
        resetOpticalWindow()
        dcHistory.clear()
        pulseAmplitude.clear()
        transitTime.clear()
        lastAgc = -1e9
        lastMotion = -1e9
        seconds = 0
        lastHr = null
        lastHrTime = -1e9
    }

    private fun resetPulseFilter() {
        pwadFilter.reset()
        acTimes.clear()
        acValues.clear()
        previousGreen = null
    }

    private fun resetOpticalWindow() {
        greenChunks.clear()
        resetPolarity()
    }

    private fun resetPolarity() {
        negativeActive = false
        positiveFailures = 0
        positiveRecovery = 0
        pendingBpm = null
        pendingCount = 0
    }

    fun step(now: Double, times: DoubleArray, green: DoubleArray, pendingR: ArrayDeque<Double>,
             activity10: Double, strongMotion: Boolean, discontinuity: Boolean): Output {
        seconds++
        if (strongMotion) lastMotion = now
        if (discontinuity) {
            resetOpticalWindow()
            resetPulseFilter()
        } else if (green.isNotEmpty()) {
            if (green.average() < 100.0 || green.count { it >= 524287.0 }.toDouble() / green.size > 0.10) {
                resetOpticalWindow()
            } else {
                greenChunks.appendBounded(green, 12)
                if (seconds % psdInterval == 0 || seconds == 3 || seconds == 4) {
                    val samples = greenChunks.flatMap { it.asList() }.takeLast(1536).toDoubleArray()
                    val selected = opticalHr(samples, negativeActive || lastHrTime < now - 10.0)
                    if (selected != null) {
                        lastHr = selected
                        lastHrTime = now
                    }
                }
            }
        }
        val hr = lastHr.takeIf { now - lastHrTime <= 10.0 }
        val gated = hr?.bpm?.takeIf { now - lastMotion >= 12.0 } ?: Double.NaN

        if (green.isNotEmpty()) {
            val jump = previousGreen?.let { abs(green[0] - it) > 3000.0 } == true ||
                (1..green.lastIndex).any { abs(green[it] - green[it - 1]) > 3000.0 }
            if (jump) {
                lastAgc = now
                resetPulseFilter()
            } else {
                val ac = pwadFilter.process(green)
                dcHistory.appendBounded(V640Dsp.median(green.asList()), 30)
                for (i in times.indices) {
                    acTimes.addLast(times[i])
                    acValues.addLast(ac[i])
                }
            }
            previousGreen = green.last()
        }
        while (acTimes.firstOrNull()?.let { it < now - 3.0 } == true) {
            acTimes.removeFirst()
            acValues.removeFirst()
        }
        while (pendingR.firstOrNull()?.let { it + 0.42 < now - 3.0 } == true) pendingR.removeFirst()

        val agcQuiet = now - lastAgc >= 5.0
        if (pendingR.isNotEmpty() && acTimes.size >= 12) {
            while (pendingR.isNotEmpty()) {
                val r = pendingR.first()
                if (r + 0.42 > acTimes.last()) break
                pendingR.removeFirst()
                if (!agcQuiet) continue
                val start = acTimes.indexOfFirst { it >= r + 0.08 }
                val end = acTimes.indexOfLast { it <= r + 0.42 }
                if (start < 0 || end - start + 1 < 10) continue
                val wave = acValues.subList(start, end + 1)
                val p2p = wave.max() - wave.min()
                if (p2p <= 2.0 || p2p >= 25000.0) continue
                pulseAmplitude.addLast(now to p2p)
                val down = (start until end).minBy { acValues[it + 1] - acValues[it] }
                val ms = (acTimes[down] - r) * 1000.0
                if (ms in 80.0..420.0) transitTime.addLast(now to ms)
            }
        } else if (!agcQuiet) {
            while (pendingR.firstOrNull()?.let { it <= now - 0.5 } == true) pendingR.removeFirst()
        }
        while (pulseAmplitude.firstOrNull()?.let { it.first < now - 125.0 } == true) pulseAmplitude.removeFirst()
        while (transitTime.firstOrNull()?.let { it.first < now - 125.0 } == true) transitTime.removeFirst()
        val pwa15 = pulseAmplitude.filter { it.first >= now - 15.0 }.map { it.second }
        val ptt20 = transitTime.filter { it.first >= now - 20.0 }.map { it.second }
        var pi = Double.NaN
        var pwad = 0.0
        var pttDrop = 0.0
        val ptt = if (ptt20.size >= 5) V640Dsp.median(ptt20) else Double.NaN
        if (pwa15.size >= 4) {
            val pwa = V640Dsp.median(pwa15)
            val dc = V640Dsp.median(dcHistory)
            if (dc > 1000.0) pi = pwa / dc * 100.0
            if (pulseAmplitude.size >= 16 && activity10 < 22.0) {
                val base = V640Dsp.median(pulseAmplitude.map { it.second })
                if (base > 1.0) pwad = ((base - pwa) / base * 100.0).coerceIn(0.0, 80.0)
            }
        }
        if (ptt.isFinite() && transitTime.size >= 20 && activity10 < 22.0) {
            pttDrop = (V640Dsp.median(transitTime.map { it.second }) - ptt).coerceIn(-40.0, 80.0)
        }
        var sqi = (pwa15.size / 8.0).coerceIn(0.0, 1.0) * if (activity10 < 25.0) 1.0 else 0.3
        if (!pi.isFinite() && gated.isFinite()) sqi = maxOf(sqi, hr!!.quality)
        return Output(pi, pwad, ptt, pttDrop, sqi, hr?.bpm ?: Double.NaN, gated, hr?.quality ?: 0.0)
    }

    private fun opticalHr(x: DoubleArray, evaluateNegative: Boolean): Hr? {
        val n = x.size
        val mean = x.average()
        if (n < 384 || mean < 100.0 || x.count { it >= 524287.0 }.toDouble() / n > 0.10 ||
            (1 until n).any { abs(x[it] - x[it - 1]) > 4000.0 }
        ) {
            return selectPolarity(null, null)
        }
        val wave = filterHeartWave(x, mean)
        val amp = V640Dsp.percentile(wave.asList(), 95.0) - V640Dsp.percentile(wave.asList(), 5.0)
        if (amp < 10.0 || V640Dsp.percentile((1 until n).map { abs(wave[it] - wave[it - 1]) }, 99.0) / amp > 1.50) {
            return selectPolarity(null, null)
        }
        val waveMean = wave.average()
        val window = V640Dsp.hamming(n)
        val fftSize = V640Dsp.nextPowerOfTwo(n)
        val power = V640Dsp.fftPower(DoubleArray(n) { (wave[it] - waveMean) * window[it] }, fftSize)
        val low = maxOf(1, ceil((40.0 / 60.0) * fftSize / 128.0).toInt())
        val high = minOf(power.lastIndex, floor((180.0 / 60.0) * fftSize / 128.0).toInt())
        if (high <= low) return selectPolarity(null, null)
        val band = power.asList().subList(low, high + 1)
        val total = band.sum()
        if (total <= 0.0) return selectPolarity(null, null)
        val prob = band.map { it / total }
        val concentration = prob.max()
        val entropy = -prob.sumOf { it * ln(maxOf(it, 1e-300)) } / ln(band.size.toDouble())
        if (concentration < 0.12 || entropy > 0.82) return selectPolarity(null, null)
        val positive = fit(wave, 1.0, concentration)
        val negative = if (evaluateNegative) fit(wave, -1.0, concentration) else null
        return selectPolarity(positive, negative)
    }

    private fun selectPolarity(positive: Hr?, negative: Hr?): Hr? {
        if (!negativeActive) {
            if (positive != null) {
                resetPolarity()
                return positive
            }
            positiveFailures++
            if (negative == null) {
                pendingBpm = null
                pendingCount = 0
            }
            if (positiveFailures < 3 || negative == null) return null
            pendingCount = if (pendingBpm?.let { abs(it - negative.bpm) <= 8.0 } == true) pendingCount + 1 else 1
            pendingBpm = negative.bpm
            if (pendingCount < 3) return null
            negativeActive = true
            positiveRecovery = 0
            pendingBpm = null
            pendingCount = 0
            return negative
        }
        positiveRecovery = if (positive != null) positiveRecovery + 1 else 0
        if (positiveRecovery >= 3) {
            resetPolarity()
            return positive
        }
        return negative
    }

    private fun fit(wave: DoubleArray, polarity: Double, concentration: Double): Hr? {
        val signal = DoubleArray(wave.size) { maxOf(wave[it] * polarity, 0.0) }
        val cumulative = DoubleArray(signal.size + 1)
        for (i in signal.indices) cumulative[i + 1] = cumulative[i] + signal[i]
        val moving = DoubleArray(signal.size) { i ->
            val start = maxOf(0, i - 96)
            val end = minOf(signal.size, i + 96)
            (cumulative[end] - cumulative[start]) / (end - start)
        }
        val meanMoving = moving.average()
        if (meanMoving <= 0.0) return null
        var bestScore = Double.POSITIVE_INFINITY
        var best: Hr? = null
        for (percent in listOf(10, 20, 35, 50, 75, 100, 130, 160)) {
            val peaks = roiPeaks(signal, moving, meanMoving * (percent * 0.01))
            if (peaks.size < 5) continue
            val positions = peaks.map { i ->
                val l = signal[i - 1]
                val r = signal[i + 1]
                val den = l - 2.0 * signal[i] + r
                i + if (abs(den) < 1e-12) 0.0 else (0.5 * (l - r) / den).coerceIn(-0.5, 0.5)
            }
            val raw = positions.zipWithNext { a, b -> (b - a) / 128.0 }.filter { it > 0.0 }
            if (raw.size < 4 || 60.0 / raw.average() !in 40.0..180.0) continue
            val sdsd = V640Dsp.std(raw.zipWithNext { a, b -> b - a })
            if (sdsd > 0.200) continue
            val physical = raw.filter { it in (1.0 / 3.0)..1.5 }
            val physRatio = physical.size.toDouble() / raw.size
            if (physical.size < 4 || physRatio < 0.75) continue
            val median = V640Dsp.median(physical)
            val used = physical.filter { abs(it - median) / median < 0.40 }
            val accepted = used.size.toDouble() / raw.size
            if (used.size < 4 || accepted < 0.60) continue
            val cv = V640Dsp.std(raw) / raw.average()
            fun clip(x: Double) = x.coerceIn(0.0, 1.0)
            val quality = clip(1.0 - sdsd / 0.20) * 0.30 + clip(1.0 - cv / 0.30) * 0.20 +
                clip((accepted - 0.60) / 0.40) * 0.20 + clip((used.size - 4.0) / 4.0) * 0.15 +
                clip((physRatio - 0.75) / 0.25) * 0.15
            val score = sdsd + 0.020 / sqrt(raw.size.toDouble()) + (1.0 - accepted) * 0.050 + (1.0 - quality) * 0.100
            if (score < bestScore) {
                bestScore = score
                val mean = used.average()
                val usedCv = V640Dsp.std(used) / maxOf(mean, 1e-9)
                val amp = V640Dsp.percentile(signal.asList(), 95.0) - V640Dsp.percentile(signal.asList(), 5.0)
                val baseQuality = clip(1.0 - usedCv) * 0.60 + clip(used.size / 6.0) * 0.25 + clip(amp / 1500.0) * 0.15
                best = Hr(60.0 / mean, baseQuality * 0.35 + quality * 0.45 + clip((concentration - 0.12) / 0.48) * 0.20)
            }
        }
        return best
    }

    private fun roiPeaks(signal: DoubleArray, moving: DoubleArray, offset: Double): List<Int> {
        val peaks = mutableListOf<Int>()
        var i = 1
        while (i < signal.lastIndex) {
            if (signal[i] <= moving[i] + offset) {
                i++
                continue
            }
            var best = i++
            while (i < signal.lastIndex && signal[i] > moving[i] + offset) {
                if (signal[i] > signal[best]) best = i
                i++
            }
            val prior = peaks.lastOrNull()
            if (prior != null && best - prior < 43) {
                if (signal[best] > signal[prior]) peaks[peaks.lastIndex] = best
            } else {
                peaks.add(best)
            }
        }
        return peaks
    }
}
