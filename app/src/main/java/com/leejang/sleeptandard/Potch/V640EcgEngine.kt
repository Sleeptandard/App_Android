
package com.leejang.sleeptandard.Potch

import kotlin.math.abs
import kotlin.math.roundToInt

internal data class V640BeatInterval(val time: Double, val millis: Double, val continuity: Int)

internal fun v640QrsKernel(sampleRate: Double) = V640Dsp.firBandpass(sampleRate, 5.0, 25.0, 101)

/** Causal QRS detector matching RawdataAnalyzer's CausalPanTompkinsECG. */
internal class V640EcgEngine(private val sampleRate: Double = 250.0) {
    private data class RecoveryPeak(
        val time: Double, val energy: Double, val chunkMedian: Double, val chunkMax: Double, val chunk: Int
    )

    private val kernel = v640QrsKernel(sampleRate)
    private val envelopeTaps = maxOf(3, (0.10 * sampleRate).roundToInt()) or 1
    private val qrsFilter = V640Fir(kernel)
    private val energyFilter = V640Fir(DoubleArray(envelopeTaps) { 1.0 / envelopeTaps }, false)
    private val delay = (kernel.size - 1) / (2.0 * sampleRate)
    private val minDistance = maxOf(4, (0.28 * sampleRate).roundToInt())
    private val backWindow = maxOf(6, (0.11 * sampleRate).roundToInt())
    private val overlap = maxOf(32, backWindow + 4)
    private val warmupSamples = (kernel.size - 1) / 2 + (envelopeTaps - 1) / 2

    private var previousQrs: Double? = null
    private var tailTimes = DoubleArray(0)
    private var tailQrs = DoubleArray(0)
    private var tailEnergy = DoubleArray(0)
    private var warmup = warmupSamples
    private var lastValidTime: Double? = null
    private var lastRTime: Double? = null
    private var lastRAmplitude = 0.0
    private val medHistory = ArrayDeque<Double>()
    private val maxHistory = ArrayDeque<Double>()
    private val p99History = ArrayDeque<Double>()
    private var qrsP99 = 0.0
    private var bootstrapping = true
    private var bootSamples = 0
    private val bootMedians = mutableListOf<Double>()
    private val bootMaxima = mutableListOf<Double>()
    private var firstBootMax: Double? = null
    private var chunkSequence = 0
    private val recoveryPeaks = ArrayDeque<RecoveryPeak>()
    private var rejectionStart: Double? = null
    private var cleanChunks = 0

    var lastPeakToPeak = 0.0
        private set
    var continuity = 0
        private set
    var referenceRebuilt = false
        private set

    val intervals = mutableListOf<V640BeatInterval>()
    val rTimes = ArrayDeque<Double>()
    val pendingRTimes = ArrayDeque<Double>()

    fun reset() {
        resetSegment(clearThresholds = true)
        continuity = 0
        referenceRebuilt = false
        lastValidTime = null
        lastPeakToPeak = 0.0
        chunkSequence = 0
        intervals.clear()
        rTimes.clear()
        pendingRTimes.clear()
        p99History.clear()
        qrsP99 = 0.0
    }

    private fun resetSegment(clearThresholds: Boolean) {
        qrsFilter.reset()
        energyFilter.reset()
        previousQrs = null
        tailTimes = DoubleArray(0)
        tailQrs = DoubleArray(0)
        tailEnergy = DoubleArray(0)
        lastRTime = null
        lastRAmplitude = 0.0
        warmup = warmupSamples
        recoveryPeaks.clear()
        rejectionStart = null
        cleanChunks = 0
        continuity++
        if (clearThresholds) {
            medHistory.clear()
            maxHistory.clear()
            bootstrapping = true
            bootSamples = 0
            bootMedians.clear()
            bootMaxima.clear()
            firstBootMax = null
        }
    }

    fun step(
        end: Double, times: DoubleArray, samples: DoubleArray, leadOff: Boolean,
        discontinuity: Boolean, strongMotion: Boolean = false
    ): DoubleArray {
        referenceRebuilt = false
        val qrs = when {
            leadOff -> {
                lastValidTime = null
                resetSegment(clearThresholds = true)
                DoubleArray(0)
            }
            discontinuity -> {
                val gap = lastValidTime?.let { (times.firstOrNull() ?: end) - it } ?: Double.POSITIVE_INFINITY
                val clearThresholds = maxHistory.isEmpty() || gap > 10.0 || gap < 0.0
                if (clearThresholds) lastValidTime = null
                resetSegment(clearThresholds)
                DoubleArray(0)
            }
            samples.isEmpty() -> DoubleArray(0)
            else -> detectPeaks(end, times, samples, strongMotion)
        }
        while (intervals.firstOrNull()?.let { it.time < end - 185.0 } == true) intervals.removeAt(0)
        while (rTimes.firstOrNull()?.let { it < end - 35.0 } == true) rTimes.removeFirst()
        return qrs
    }

    private fun detectPeaks(end: Double, times: DoubleArray, samples: DoubleArray, strongMotion: Boolean): DoubleArray {
        chunkSequence++
        val qrs = qrsFilter.process(samples)
        val energy = energyFilter.process(DoubleArray(qrs.size) { i ->
            val delta = qrs[i] - if (i > 0) qrs[i - 1] else (previousQrs ?: qrs[0])
            delta * delta
        })
        previousQrs = qrs.last()
        lastValidTime = times.last()
        val start = minOf(energy.size, warmup)
        warmup -= start
        if (start == energy.size) return qrs

        val validTimes = times.copyOfRange(start, times.size)
        val validQrs = qrs.copyOfRange(start, qrs.size)
        val validEnergy = energy.copyOfRange(start, energy.size)
        val saturated = (start until samples.size).any { abs(samples[it]) >= 8_257_536.0 }
        val currentMedian = V640Dsp.median(validEnergy.asList())
        val currentMax = validEnergy.max()
        val (noiseMedian, signalMax) = when {
            medHistory.isNotEmpty() -> V640Dsp.median(medHistory) to V640Dsp.percentile(maxHistory, 75.0)
            bootMaxima.isNotEmpty() -> V640Dsp.median(bootMedians) to V640Dsp.percentile(bootMaxima, 75.0)
            else -> currentMedian to currentMax
        }
        if (bootstrapping && firstBootMax == null) firstBootMax = signalMax
        if (!saturated && validQrs.size >= 10) {
            p99History.appendBounded(V640Dsp.percentile(validQrs.map { abs(it) }, 99.0), 20)
            qrsP99 = V640Dsp.median(p99History)
        }

        val scanStart = maxOf(1, tailTimes.size - 1)
        val scanTimes = tailTimes + validTimes
        val scanQrs = tailQrs + validQrs
        val scanEnergy = tailEnergy + validEnergy
        scanPeaks(scanTimes, scanQrs, scanEnergy, scanStart, maxOf(100.0, 6.0 * noiseMedian, 0.14 * signalMax))
        updateReference(end, validTimes, validQrs, validEnergy, currentMedian, currentMax, saturated, strongMotion)

        val keep = maxOf(0, scanTimes.size - overlap)
        tailTimes = scanTimes.copyOfRange(keep, scanTimes.size)
        tailQrs = scanQrs.copyOfRange(keep, scanQrs.size)
        tailEnergy = scanEnergy.copyOfRange(keep, scanEnergy.size)
        return qrs
    }

    private fun scanPeaks(times: DoubleArray, qrs: DoubleArray, energy: DoubleArray, start: Int, threshold: Double) {
        var previous = -minDistance
        for (i in start until energy.lastIndex) {
            if (energy[i] <= energy[i - 1] || energy[i] < energy[i + 1] || energy[i] <= threshold) continue
            if (i - previous < minDistance && energy[i] <= energy[previous]) continue
            previous = i
            val lo = maxOf(1, i - backWindow)
            if (i <= lo) continue
            val k = (lo until i).maxBy { abs(qrs[it]) }
            val amplitude = abs(qrs[k])
            if (amplitude < maxOf(40.0, 0.12 * qrsP99)) continue

            var peak = times[k] - delay
            val left = abs(qrs[k - 1])
            val right = abs(qrs[k + 1])
            val denominator = left - 2.0 * amplitude + right
            if (abs(denominator) > 1e-6) {
                val offset = 0.5 * (left - right) / denominator
                if (abs(offset) < 1.0) peak += offset / sampleRate
            }
            val last = lastRTime
            if (last != null && peak - last < 0.30) {
                if (amplitude > lastRAmplitude) {
                    lastRTime = peak
                    lastRAmplitude = amplitude
                    if (rTimes.isNotEmpty()) rTimes[rTimes.lastIndex] = peak
                    if (pendingRTimes.isNotEmpty()) pendingRTimes[pendingRTimes.lastIndex] = peak
                }
                continue
            }
            if (last != null && peak - last < 0.36 && amplitude < 0.40 * lastRAmplitude) continue

            val segment = maxOf(0, k - 15)..k
            lastPeakToPeak = segment.maxOf { qrs[it] } - segment.minOf { qrs[it] }
            if (last != null) {
                val millis = (peak - last) * 1000.0
                if (millis in 300.0..2000.0) intervals.add(V640BeatInterval(peak, millis, continuity))
            }
            lastRTime = peak
            lastRAmplitude = amplitude
            rTimes.addLast(peak)
            pendingRTimes.addLast(peak)
        }
    }

    private fun updateReference(
        end: Double, times: DoubleArray, qrs: DoubleArray, energy: DoubleArray,
        median: Double, maximum: Double, saturated: Boolean, strongMotion: Boolean
    ) {
        if (bootstrapping) {
            if (!saturated && !strongMotion && maximum > 0.0) {
                bootMedians.add(median)
                bootMaxima.add(maximum)
            }
            bootSamples += energy.size
            if ((bootSamples >= (3.0 * sampleRate).roundToInt() && bootMaxima.size >= 3) ||
                (bootSamples >= (6.0 * sampleRate).roundToInt() && bootMaxima.isNotEmpty())
            ) finishBootstrap(times.first())
            return
        }

        val reference = if (maxHistory.isEmpty()) 1.0 else maxOf(1.0, V640Dsp.percentile(maxHistory, 75.0))
        if (maximum > 0.0 && !saturated && maximum <= 12.0 * reference) {
            medHistory.appendBounded(median, 8)
            maxHistory.appendBounded(maximum, 8)
            cleanChunks++
            if (cleanChunks >= 4) {
                rejectionStart = null
                recoveryPeaks.clear()
            }
        } else if (maximum > 12.0 * reference) {
            cleanChunks = 0
            if (rejectionStart == null) rejectionStart = times.first()
            if (saturated || strongMotion) {
                recoveryPeaks.clear()
            } else {
                findRecoveryPeaks(times, energy, median, maximum)
                while (recoveryPeaks.firstOrNull()?.let { it.time < end - 8.0 } == true) recoveryPeaks.removeFirst()
                if (recoveryPeaks.size >= 4) recover(end, qrs, recoveryPeaks.takeLast(4))
            }
        }
    }

    private fun finishBootstrap(start: Double) {
        if (bootMaxima.size >= 3) {
            val highest = bootMaxima.indices.maxBy { bootMaxima[it] }
            val second = bootMaxima.indices.filter { it != highest }.maxOf { bootMaxima[it] }
            if (bootMaxima[highest] > 12.0 * maxOf(1.0, second)) {
                bootMaxima.removeAt(highest)
                bootMedians.removeAt(highest)
            }
        }
        medHistory.clear()
        medHistory.addAll(bootMedians.takeLast(8))
        maxHistory.clear()
        maxHistory.addAll(bootMaxima.takeLast(8))
        bootstrapping = false
        val initialMax = firstBootMax ?: return
        if (maxHistory.isNotEmpty() && V640Dsp.percentile(maxHistory, 75.0) > 5.0 * maxOf(1.0, initialMax)) {
            intervals.removeAll { it.continuity == continuity }
            rTimes.removeAll { it >= start - 10.0 }
            pendingRTimes.removeAll { it >= start - 10.0 }
            advanceReferenceContinuity()
        }
    }

    private fun findRecoveryPeaks(times: DoubleArray, energy: DoubleArray, median: Double, maximum: Double) {
        val crest = maximum / maxOf(median, 1.0)
        val highFraction = energy.count { it >= 0.30 * maximum }.toDouble() / energy.size
        if (crest < 15.0 || highFraction > 0.40 || energy.size < 3) {
            recoveryPeaks.clear()
            return
        }
        val threshold = maxOf(100.0, 6.0 * median, 0.25 * maximum)
        val peaks = mutableListOf<Int>()
        for (i in 1 until energy.lastIndex) {
            if (energy[i] <= energy[i - 1] || energy[i] < energy[i + 1] || energy[i] <= threshold) continue
            val previous = peaks.lastOrNull()
            if (previous != null && i - previous < minDistance) {
                if (energy[i] > energy[previous]) peaks[peaks.lastIndex] = i
            } else {
                peaks.add(i)
            }
        }
        if (peaks.size in 1..3) {
            for (peak in peaks) recoveryPeaks.addLast(
                RecoveryPeak(times[peak] - delay, energy[peak], median, maximum, chunkSequence)
            )
        } else {
            recoveryPeaks.clear()
        }
    }

    private fun recover(end: Double, qrs: DoubleArray, peaks: List<RecoveryPeak>) {
        val chunks = peaks.distinctBy { it.chunk }
        val gaps = peaks.zipWithNext { a, b -> b.time - a.time }
        val medianGap = V640Dsp.median(gaps)
        if (chunks.size < 2 || medianGap <= 0.0 ||
            gaps.any { it !in 0.30..2.00 || abs(it - medianGap) / medianGap > 0.30 } ||
            peaks.maxOf { it.energy } / maxOf(1.0, peaks.minOf { it.energy }) > 3.5
        ) return

        medHistory.clear()
        medHistory.addAll(chunks.map { it.chunkMedian })
        maxHistory.clear()
        maxHistory.addAll(chunks.map { it.chunkMax })
        p99History.clear()
        qrsP99 = if (qrs.size >= 10) V640Dsp.percentile(qrs.map { abs(it) }, 99.0) else 0.0
        if (qrs.size >= 10) p99History.add(qrsP99)
        val cutoff = rejectionStart?.minus(1.0) ?: (end - 35.0)
        intervals.removeAll { it.time >= cutoff }
        rTimes.removeAll { it >= cutoff }
        pendingRTimes.removeAll { it >= cutoff }
        advanceReferenceContinuity()
        recoveryPeaks.clear()
        rejectionStart = null
        cleanChunks = 0
    }

    private fun advanceReferenceContinuity() {
        continuity++
        referenceRebuilt = true
        lastRTime = null
        lastRAmplitude = 0.0
    }
}
