
package com.leejang.sleeptandard.Potch

import kotlin.math.abs
import kotlin.math.pow

/** Three optical wavelengths with motion gating and ECG-synchronized Green pulse features. */
internal class V640PpgEngine(private val psdInterval: Int) {
    data class Output(
        val pi: Double, val pwad: Double, val ptt: Double, val pttDrop: Double, val sqi: Double,
        val greenHr: Double, val threeChannelHr: Double, val gatedHr: Double, val hrQuality: Double,
        val rmssd: Double, val lfHf: Double, val rr: Double, val rrv: Double
    )

    companion object {
        private val hrStages = listOf(
            V640SosStage(0.004446527860461536, 0.008893055720923072, 0.004446527860461536,
                -1.8306989740174762, 0.852155944883413, 0.824473432602449, -0.7019225442805312),
            V640SosStage(1.0, -2.0, 1.0, -1.9615766832592911, 0.9628482189218145,
                -0.8289199604629105, 0.8289199604629105)
        )
        private val pwadStages = listOf(
            V640SosStage(0.008245939688693776, 0.016491879377387553, 0.008245939688693776,
                -1.7517647747882332, 0.7876228897888066, 0.9115949039877719, -0.7162417637535378),
            V640SosStage(1.0, -2.0, 1.0, -1.9642886136014506, 0.9651579277416682,
                -0.9198408436764655, 0.9198408436764655)
        )
        private val rrStages = listOf(
            V640SosStage(0.05913792621113452, 0.11827585242226904, 0.05913792621113452,
                -1.2190775072523679, 0.5135181309487722, 0.7442556472532558, -0.35341924005055425),
            V640SosStage(1.0, -2.0, 1.0, -1.839701700667331, 0.8581900788379727,
                -0.8033935734643902, 0.8033935734643902)
        )
        private val hrPriors = doubleArrayOf(1.45, 0.85, 0.85)
        private val rrWindow = V640Dsp.hanning(240)
        private val rrBins = (0..512).filter { binBpm(it) in 9.0..24.0 }

        private fun binBpm(bin: Int) = bin * (4.0 * 60.0 / 1024.0)

        // The live waveform display keeps its existing filter, separate from DP.
        fun filterHeartWave(samples: DoubleArray, mean: Double): DoubleArray =
            V640Sos.zeroPhase(hrStages, DoubleArray(samples.size) { samples[it] - mean })

        fun filterDpHeartWave(samples: DoubleArray): DoubleArray {
            val mean = samples.average()
            return V640Sos.zeroPhase(hrStages, DoubleArray(samples.size) { samples[it] - mean })
        }
    }

    private val pwadFilter = V640Sos(pwadStages, true)
    private val acTimes = ArrayDeque<Double>()
    private val acValues = ArrayDeque<Double>()
    private val dcHistory = ArrayDeque<Double>()
    private val pulseAmplitude = ArrayDeque<Pair<Double, Double>>()
    private val transitTime = ArrayDeque<Pair<Double, Double>>()
    private var previousGreen: Double? = null
    private var lastAgc = -1e9
    private var lastMotion = -1e9
    private var frames = 0

    private var channels = Array(3) { V640OpticalChannel(psdInterval) }
    private val baseline = Array(3) { ArrayDeque<Double>() }
    private val modulation = Array(3) { ArrayDeque<Double>() }
    private val rotation = Array(3) { ArrayDeque<Double>() }
    private var fftRr = Double.NaN
    private var fftRrTime = -1e9

    fun reset() {
        resetPulseFilter()
        dcHistory.clear()
        pulseAmplitude.clear()
        transitTime.clear()
        previousGreen = null
        lastAgc = -1e9
        lastMotion = -1e9
        frames = 0
        channels = Array(3) { V640OpticalChannel(psdInterval) }
        resetRespiration()
    }

    private fun resetPulseFilter() {
        pwadFilter.reset()
        acTimes.clear()
        acValues.clear()
    }

    private fun resetRespiration() {
        for (axis in 0..2) {
            baseline[axis].clear()
            modulation[axis].clear()
            rotation[axis].clear()
        }
        fftRr = Double.NaN
        fftRrTime = -1e9
    }

    fun step(
        now: Double, times: DoubleArray, green: DoubleArray, red: DoubleArray, ir: DoubleArray,
        gyro: ShortArray, pendingR: ArrayDeque<Double>, activity10: Double, strongMotion: Boolean, discontinuity: Boolean
    ): Output {
        frames++
        if (strongMotion) lastMotion = now
        val gated = now - lastMotion < 12.0
        if (discontinuity) resetRespiration()

        val optical = arrayOf(green, red, ir)
        for (axis in optical.indices) channels[axis].step(now, times, optical[axis], discontinuity, strongMotion)
        appendRespiration(optical, gyro)
        val hrs = channels.map { it.hr }
        val quality = channels.filter { it.hr.isFinite() }.maxOfOrNull { it.hrQuality } ?: 0.0
        val hrWeights = channels.mapIndexed { index, channel ->
            if (quality >= 0.40 && channel.hrQuality < 0.25) 0.0 else channel.hrQuality * hrPriors[index]
        }
        val threeChannelHr = fuse(hrs, hrWeights, hrs, 8.0)
        val gatedHr = threeChannelHr.takeUnless { gated } ?: Double.NaN
        var rmssd = Double.NaN
        var lfHf = Double.NaN
        var rr = Double.NaN
        var rrv = Double.NaN
        if (!gated) {
            if (frames % psdInterval == 0 || frames == 60) updateFftRr(now)
            rmssd = fuse(hrs, hrWeights, channels.map { it.rmssd }, 8.0)
            val rates = channels.map { it.rr }
            val rrWeights = channels.map { it.rrQuality }
            rr = if (fftRr.isFinite() && now - fftRrTime <= 30.0) fftRr else fuse(rates, rrWeights, rates, 2.0)
            rrv = fuse(rates, rrWeights, channels.map { it.rrv }, 2.0)
            if (rr in 9.0..24.0) lfHf = fuse(hrs, hrWeights, channels.map { it.lfHf }, 8.0)
        }

        updatePulseFeatures(now, times, green, pendingR, discontinuity)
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
        if (!pi.isFinite() && gatedHr.isFinite()) sqi = maxOf(sqi, quality)
        return Output(pi, pwad, ptt, pttDrop, sqi, hrs[0], threeChannelHr, gatedHr, quality, rmssd, lfHf, rr, rrv)
    }

    private fun updatePulseFeatures(
        now: Double, times: DoubleArray, green: DoubleArray, pendingR: ArrayDeque<Double>, discontinuity: Boolean
    ) {
        if (discontinuity) {
            resetPulseFilter()
            previousGreen = null
        }
        if (green.isNotEmpty()) {
            val jump = previousGreen?.let { abs(green[0] - it) > 3000.0 } == true ||
                (1 until green.size).any { abs(green[it] - green[it - 1]) > 3000.0 }
            previousGreen = green.last()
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
        }
        while (acTimes.firstOrNull()?.let { it < now - 3.0 } == true) {
            acTimes.removeFirst()
            acValues.removeFirst()
        }
        // These beats cannot overlap the retained Green window, even if optical data resumes.
        while (pendingR.firstOrNull()?.let { it + 0.42 < now - 3.0 } == true) pendingR.removeFirst()

        val agcQuiet = now - lastAgc >= 5.0
        if (pendingR.isNotEmpty() && acTimes.size >= 12) {
            val t = acTimes.toDoubleArray()
            while (pendingR.isNotEmpty()) {
                val r = pendingR.first()
                if (r + 0.42 > t.last()) break
                pendingR.removeFirst()
                if (!agcQuiet) continue
                val start = V640Dsp.sampleBound(t, r + 0.08)
                val end = V640Dsp.sampleBound(t, r + 0.42, afterEqual = true)
                if (end - start < 10) continue
                val indices = start until end
                val p2p = indices.maxOf { acValues[it] } - indices.minOf { acValues[it] }
                if (p2p <= 2.0 || p2p >= 25000.0) continue
                pulseAmplitude.addLast(now to p2p)
                val down = (start until end - 1).minBy { acValues[it + 1] - acValues[it] }
                val ms = (t[down] - r) * 1000.0
                if (acValues[down + 1] - acValues[down] < -1e-6 && ms in 80.0..420.0) {
                    transitTime.addLast(now to ms)
                }
            }
        } else if (!agcQuiet) {
            while (pendingR.firstOrNull()?.let { it <= now - 0.5 } == true) pendingR.removeFirst()
        }
        while (pulseAmplitude.firstOrNull()?.let { it.first < now - 125.0 } == true) pulseAmplitude.removeFirst()
        while (transitTime.firstOrNull()?.let { it.first < now - 125.0 } == true) transitTime.removeFirst()
    }

    private fun appendRespiration(optical: Array<DoubleArray>, gyro: ShortArray) {
        for ((axis, samples) in optical.withIndex()) {
            forQuarterBlocks(samples.size, 128) { start, end ->
                val block = samples.asList().subList(start, end)
                baseline[axis].appendBounded(block.average(), 240)
                val amplitude = V640Dsp.percentile(block, 90.0) - V640Dsp.percentile(block, 10.0)
                modulation[axis].appendBounded(amplitude, 240)
            }
        }
        forQuarterBlocks(gyro.size / 3, 64) { start, end ->
            for (axis in 0..2) {
                val mean = (start until end).sumOf { gyro[it * 3 + axis].toDouble() } / (end - start)
                rotation[axis].appendBounded(mean, 240)
            }
        }
    }

    private inline fun forQuarterBlocks(size: Int, nominal: Int, block: (Int, Int) -> Unit) {
        if (size < 4) return
        val step = minOf(size, nominal) / 4
        for (i in 0..3) {
            val end = if (i == 3 && size < nominal) size else (i + 1) * step
            block(i * step, end)
        }
    }

    private fun updateFftRr(now: Double) {
        val combined = DoubleArray(rrBins.size)
        var bestSnr = 0.0
        for (axis in 0..2) bestSnr = maxOf(bestSnr, addSpectrum(combined, rotation[axis], 2.5, gyro = true))
        for (axis in 0..2) {
            bestSnr = maxOf(bestSnr, addSpectrum(combined, modulation[axis], 1.65, gyro = false))
            bestSnr = maxOf(bestSnr, addSpectrum(combined, baseline[axis], 0.55, gyro = false))
        }
        if (bestSnr < 3.5 || combined.sum() <= 0.0) return
        var peak = combined.indices.maxBy { combined[it] }
        val bpm = binBpm(rrBins[peak])
        val half = bpm * 0.5
        if (bpm >= 17.0 && half >= 9.0) {
            val center = rrBins.indices.minBy { abs(binBpm(rrBins[it]) - half) }
            val candidate = (maxOf(0, center - 2)..minOf(rrBins.lastIndex, center + 2)).maxBy { combined[it] }
            if (combined[candidate] >= 0.25 * combined[peak]) peak = candidate
        }
        fftRr = binBpm(rrBins[peak])
        fftRrTime = now
    }

    private fun addSpectrum(combined: DoubleArray, ring: List<Double>, weight: Double, gyro: Boolean): Double {
        if (ring.size < 240) return 0.0
        val maxJump = if (gyro) 1500.0 else 2500.0
        if ((1 until ring.size).any { abs(ring[it] - ring[it - 1]) > maxJump }) return 0.0
        val mean = ring.average()
        val center = ring.lastIndex * 0.5
        val slope = ring.indices.sumOf { (it - center) * (ring[it] - mean) } /
            ring.indices.sumOf { (it - center) * (it - center) }
        val detrended = DoubleArray(ring.size) { ring[it] - mean - slope * (it - center) }
        val filtered = if (gyro) detrended else V640Sos.zeroPhase(rrStages, detrended)
        val dc = if (gyro) 0.0 else filtered.average()
        val fft = V640Dsp.fftPower(DoubleArray(filtered.size) { (filtered[it] - dc) * rrWindow[it] }, 1024)
        val power = rrBins.map { fft[it] * if (gyro) 1.0 else (binBpm(it) / 12.0).pow(0.7) }
        val total = power.sum()
        if (total <= 1e-12) return 0.0
        val snr = power.max() / maxOf(1e-12, V640Dsp.median(power))
        if (snr < 3.0) return 0.0
        val scale = weight * minOf(snr, if (gyro) 40.0 else 30.0)
        for (i in combined.indices) combined[i] += scale * (power[i] / total)
        return snr
    }

    private fun fuse(references: List<Double>, weights: List<Double>, values: List<Double>, tolerance: Double): Double {
        val peers = references.map { reference -> references.indices.filter { abs(reference - references[it]) <= tolerance } }
        val best = peers.maxBy { group -> group.size * 4.0 + group.sumOf { weights[it] } }
        val usable = best.filter { values[it].isFinite() }
        val weight = usable.sumOf { weights[it] }
        return if (weight > 0.0) usable.sumOf { values[it] * weights[it] } / weight else Double.NaN
    }
}
