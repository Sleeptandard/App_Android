
package com.leejang.sleeptandard.Potch

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.sqrt

/** Per-wavelength optical HR, beat intervals, and lower-envelope respiration. */
internal class V640OpticalChannel(private val evaluationInterval: Int) {
    private data class Samples(val times: DoubleArray, val values: DoubleArray)
    private data class OpticalBeat(val start: Double, val end: Double, val millis: Double)
    private data class Estimate(val bpm: Double, val quality: Double, val beats: List<OpticalBeat>)
    private data class Repair(val samples: DoubleArray, val excluded: BooleanArray, val longest: Int, val longCount: Int)
    private data class Breath(val start: Double, val end: Double, val duration: Double, val continuity: Int)

    private val chunks = ArrayDeque<Samples>()
    private val intervals = ArrayDeque<V640BeatInterval>()
    private val breaths = ArrayDeque<Breath>()
    private val troughHistory = ArrayDeque<Double>()
    private val envelopeFilter = V640Fir(V640Dsp.firBandpass(4.0, 0.08, 0.45, 49))
    private val envelope = ArrayDeque<Double>()
    private val envelopeTimes = ArrayDeque<Double>()
    private var continuousChunks = 0
    private var frame = 0
    private var continuity = 0
    private var envelopeContinuity = 0
    private var lastUsedPeak = -10.0
    private var lastHrv = -1e9
    private var lastHr = Double.NaN
    private var lastHrQuality = 0.0
    private var lastHrTime = -1e9
    private var lastRr = Double.NaN
    private var lastRrQuality = 0.0
    private var lastRrTime = -1e9
    private var lastRrv = Double.NaN
    private var lastBreathTime = -1e9
    private var lastBreathEnd: Double? = null
    private var lastTroughTime: Double? = null
    private var lastTroughValue = 0.0
    private var nextGridTime = 0.0
    private var negativeActive = false
    private var positiveFailures = 0
    private var positiveRecovery = 0
    private var pendingBpm: Double? = null
    private var pendingCount = 0

    var hr = Double.NaN
        private set
    var hrQuality = 0.0
        private set
    var rmssd = Double.NaN
        private set
    var lfHf = Double.NaN
        private set
    var rr = Double.NaN
        private set
    var rrQuality = 0.0
        private set
    var rrv = Double.NaN
        private set

    fun step(now: Double, times: DoubleArray, samples: DoubleArray, discontinuity: Boolean, strongMotion: Boolean) {
        frame++
        if (discontinuity || (samples.isNotEmpty() && !validSignal(samples))) {
            // Historical raw chunks remain available to the trough search, as in Python.
            continuousChunks = 0
            resetPolarity()
            resetEnvelope()
            lastTroughTime = null
            continuity++
        } else if (samples.isNotEmpty()) {
            chunks.appendBounded(Samples(times, samples), 14)
            continuousChunks = minOf(12, continuousChunks + 1)
            if (frame % evaluationInterval == 0 || frame == 3 || frame == 4) evaluate(now, strongMotion)
        }
        applyHolds(now)
    }

    private fun resetEnvelope() {
        envelopeFilter.reset()
        envelope.clear()
        envelopeTimes.clear()
        envelopeContinuity++
    }

    private fun evaluate(now: Double, strongMotion: Boolean) {
        val recent = chunks.takeLast(continuousChunks)
        val size = minOf(1536, recent.sumOf { it.values.size })
        val window = flatten(recent, size)
        val selected = estimate(window)
        if (selected != null) {
            lastHr = selected.bpm
            lastHrQuality = selected.quality
            lastHrTime = now
            if (!strongMotion) {
                val raw = flatten(chunks, chunks.sumOf { it.values.size })
                for (beat in selected.beats) {
                    if (beat.end <= lastUsedPeak) continue
                    lastUsedPeak = beat.end
                    if (selected.quality >= 0.35) {
                        intervals.addLast(V640BeatInterval(beat.end, beat.millis, continuity))
                        lastHrv = now
                    }
                    pushTrough(raw, beat)
                }
            }
        }
        while (intervals.firstOrNull()?.let { it.time < now - 125.0 } == true) intervals.removeFirst()
        rmssd = if (now - lastHrv <= 10.0) opticalRmssd(now) else Double.NaN
        updateBreaths(now)
        lfHf = if (now - lastHrv <= 10.0 && selected != null && selected.quality >= 0.60 && lastRr in 9.0..24.0) {
            V640Hrv.spectrum(intervals, now, lastRr, windowSeconds = 120.0).ratio
        } else {
            Double.NaN
        }
    }

    private fun flatten(blocks: Collection<Samples>, size: Int): Samples {
        val values = DoubleArray(size)
        val times = DoubleArray(size)
        var skip = blocks.sumOf { it.values.size } - size
        var offset = 0
        for (block in blocks) {
            val start = minOf(skip, block.values.size)
            val count = block.values.size - start
            block.values.copyInto(values, offset, start)
            block.times.copyInto(times, offset, start)
            offset += count
            skip -= start
        }
        return Samples(times, values)
    }

    private fun applyHolds(now: Double) {
        if (now - lastHrTime <= 10.0) {
            hr = lastHr
            hrQuality = lastHrQuality
        } else {
            hr = Double.NaN
            hrQuality = 0.0
            rmssd = Double.NaN
            lfHf = Double.NaN
        }
        if (now - lastRrTime <= 30.0) {
            rr = lastRr
            rrQuality = lastRrQuality
            rrv = lastRrv
        } else {
            rr = Double.NaN
            rrQuality = 0.0
            rrv = Double.NaN
        }
    }

    private fun opticalRmssd(now: Double): Double {
        val reference = intervals.filter { it.time >= now - 120.0 }
        val median = V640Dsp.median(reference.map { it.millis })
        if (!median.isFinite() || median <= 0.0) return Double.NaN
        val recent = reference.filter { it.time >= now - 60.0 }
        fun valid(beat: V640BeatInterval) = beat.millis in 300.0..2000.0 && abs(beat.millis - median) / median <= 0.30
        val differences = recent.zipWithNext().mapNotNull { (a, b) ->
            (b.millis - a.millis).takeIf {
                a.continuity == b.continuity && b.time - a.time <= 2.2 && valid(a) && valid(b)
            }
        }
        return if (differences.size >= 7) sqrt(differences.sumOf { it * it } / differences.size) else Double.NaN
    }

    private fun pushTrough(raw: Samples, beat: OpticalBeat) {
        if (beat.end - beat.start < 0.30) return
        val first = V640Dsp.sampleBound(raw.times, beat.start + 0.02, afterEqual = true)
        val end = V640Dsp.sampleBound(raw.times, beat.end - 0.02)
        if (end - first < 3) return
        val bottom = (first until end).minBy { raw.values[it] }
        val time = raw.times[bottom]
        val rawValue = raw.values[bottom]
        troughHistory.appendBounded(rawValue, 9)
        val value = if (troughHistory.size >= 5) {
            val median = V640Dsp.median(troughHistory)
            val mad = V640Dsp.median(troughHistory.map { abs(it - median) })
            if ((mad > 0.0 && abs(rawValue - median) > 4.5 * 1.4826 * mad) ||
                (median > 0.0 && (rawValue < 0.25 * median || rawValue > 4.0 * median))
            ) median else rawValue
        } else {
            rawValue
        }
        val previous = lastTroughTime
        if (previous == null || time - previous > 2.5) {
            resetEnvelope()
            nextGridTime = ceil(time * 4.0) / 4.0
        } else {
            if (time <= previous) return
            val gridTimes = mutableListOf<Double>()
            val grid = mutableListOf<Double>()
            while (nextGridTime <= time + 1e-9) {
                grid.add(lastTroughValue + (value - lastTroughValue) * ((nextGridTime - previous) / (time - previous)))
                gridTimes.add(nextGridTime)
                nextGridTime += 0.25
            }
            val filtered = envelopeFilter.process(grid.toDoubleArray())
            for (i in filtered.indices) {
                envelope.appendBounded(filtered[i], 180)
                envelopeTimes.appendBounded(gridTimes[i], 180)
            }
        }
        lastTroughTime = time
        lastTroughValue = value
    }

    private fun updateBreaths(now: Double) {
        if (breaths.isNotEmpty() && now - lastBreathTime > 30.0) {
            breaths.clear()
            lastBreathEnd = null
        }
        while (breaths.firstOrNull()?.let { it.end < now - 180.0 } == true) breaths.removeFirst()
        if (envelope.size >= 100 && now - envelopeTimes.last() <= 3.5) estimateBreaths(now)

        val sorted = breaths.map { it.duration }.sorted()
        val median = sorted.getOrNull(sorted.size / 2)
        val clean = if (median == null) emptyList() else breaths.filter { abs(it.duration - median) / median <= 0.40 }
        val differences = if (clean.size < 6) emptyList() else clean.zipWithNext().mapNotNull { (a, b) ->
            ((b.duration - a.duration) * 1000.0).takeIf { a.continuity == b.continuity && abs(b.start - a.end) <= 0.5 }
        }
        lastRrv = if (differences.size >= 4) sqrt(differences.sumOf { it * it } / differences.size) else Double.NaN
    }

    private fun estimateBreaths(now: Double) {
        val low = V640Dsp.percentile(envelope, 5.0)
        val range = V640Dsp.percentile(envelope, 95.0) - low
        if (!range.isFinite() || range < 10.0) return
        val height = low + 0.55 * range
        val prominence = maxOf(75.0, 0.12 * range)
        val peaks = mutableListOf<Int>()
        for (i in 1 until envelope.lastIndex) {
            val wave = envelope[i]
            if (wave <= envelope[i - 1] || wave < envelope[i + 1] || wave <= height) continue
            var left = i
            while (left > 0 && envelope[left - 1] <= wave) left--
            var right = i
            while (right < envelope.lastIndex && envelope[right + 1] <= wave) right++
            val base = maxOf((left..i).minOf { envelope[it] }, (i..right).minOf { envelope[it] })
            if (wave - base < prominence) continue
            val previous = peaks.lastOrNull()
            if (previous != null && i - previous < 8) {
                if (wave > envelope[previous]) peaks[peaks.lastIndex] = i
            } else {
                peaks.add(i)
            }
        }

        val intervals = peaks.map { envelopeTimes[it] }.zipWithNext { a, b ->
            Breath(a, b, b - a, envelopeContinuity)
        }.filter { it.duration in 2.0..15.0 }
        if (intervals.size < 2) return
        val median = intervals.map { it.duration }.sorted()[intervals.size / 2]
        val used = if (intervals.size < 3) intervals else intervals.filter { abs(it.duration - median) / median <= 0.40 }
        if (used.size < 2) return
        val durations = used.map { it.duration }
        val mean = durations.average()
        val bpm = 60.0 / mean
        if (bpm !in 4.0..30.0) return
        val quality = (1.0 - V640Dsp.std(durations) / maxOf(mean, 1e-9)).coerceIn(0.0, 1.0) * 0.70 +
            (minOf(3.0, range / prominence) / 3.0) * 0.30
        lastRr = bpm
        lastRrQuality = quality
        lastRrTime = now
        if (quality >= 0.35) {
            lastBreathTime = now
            for (interval in used) {
                if (lastBreathEnd?.let { interval.end - it < 1.0 || interval.start < it - 0.25 } == true) continue
                breaths.addLast(interval)
                lastBreathEnd = interval.end
            }
        }
    }

    private fun estimate(window: Samples): Estimate? {
        val samples = window.values
        val n = samples.size
        if (n < 384 || !validSignal(samples) || (1 until n).any { abs(samples[it] - samples[it - 1]) > 4000.0 }) {
            return selectPolarity(null, null)
        }

        val repair = hampel(samples)
        val excludedFraction = repair.excluded.count { it }.toDouble() / n
        if (repair.longest > 20 || repair.longCount.toDouble() / n > 0.10 || excludedFraction > 0.40) {
            return selectPolarity(null, null)
        }
        val wave = V640PpgEngine.filterDpHeartWave(repair.samples)
        val span = amplitude(wave.asList())
        val steepness = V640Dsp.percentile((1 until n).map { abs(wave[it] - wave[it - 1]) }, 99.0)
        if (span < 10.0 || steepness / span > 1.50) return selectPolarity(null, null)
        val amplitudes = (0 until n / 128).map { block -> amplitude(wave.asList().subList(block * 128, (block + 1) * 128)) }
        val meanAmplitude = amplitudes.average()
        if (amplitudes.size >= 3 && meanAmplitude > 0.0 && V640Dsp.std(amplitudes) / meanAmplitude > 0.55) {
            return selectPolarity(null, null)
        }

        val mean = wave.average()
        val hamming = V640Dsp.hamming(n)
        val low = maxOf(1, ceil((40.0 / 60.0) * n / 128.0).toInt())
        val high = minOf(n / 2, floor((180.0 / 60.0) * n / 128.0).toInt())
        val band = V640Dsp.exactBandPower(DoubleArray(n) { (wave[it] - mean) * hamming[it] }, low..high)
        val total = band.sum()
        if (total <= 0.0 || band.size <= 1) return selectPolarity(null, null)
        val concentration = band.max() / total
        val entropy = -band.sumOf {
            val probability = it / total
            probability * ln(maxOf(probability, 1e-300))
        } / ln(band.size.toDouble())
        if (concentration < 0.12 || entropy > 0.82) return selectPolarity(null, null)

        val positive = fit(wave, window.times, repair.excluded, 1.0, concentration, excludedFraction)
        val negative = if (negativeActive || positiveFailures >= 2) {
            fit(wave, window.times, repair.excluded, -1.0, concentration, excludedFraction)
        } else {
            null
        }
        return selectPolarity(positive, negative)
    }

    private fun validSignal(samples: DoubleArray) =
        samples.average() >= 100.0 && samples.count { it >= 524287.0 }.toDouble() / samples.size <= 0.10

    private fun amplitude(signal: List<Double>) = V640Dsp.percentile(signal, 95.0) - V640Dsp.percentile(signal, 5.0)

    private fun hampel(samples: DoubleArray): Repair {
        val local = DoubleArray(7)
        val deviations = DoubleArray(7)
        val outlier = BooleanArray(samples.size) { i ->
            for (k in local.indices) local[k] = samples[(i + k - 3).coerceIn(0, samples.lastIndex)]
            local.sort()
            val median = local[3]
            for (k in deviations.indices) deviations[k] = abs(local[k] - median)
            deviations.sort()
            val mad = deviations[3]
            mad > 0.0 && abs(samples[i] - median) > 4.4478 * mad
        }
        if (outlier.none { it }) return Repair(samples, outlier, 0, 0)
        val repaired = samples.copyOf()
        val excluded = BooleanArray(samples.size)
        var longest = 0
        var longCount = 0
        var start = 0
        while (start < samples.size) {
            if (!outlier[start]) {
                start++
                continue
            }
            var end = start + 1
            while (end < samples.size && outlier[end]) end++
            val length = end - start
            longest = maxOf(longest, length)
            if (length > 10) longCount += length
            val left = samples.getOrNull(start - 1)
            val right = samples.getOrNull(end)
            for (i in start until end) {
                repaired[i] = when {
                    left != null && right != null -> left + (right - left) * ((i - start + 1).toDouble() / (length + 1))
                    else -> left ?: right ?: samples[i]
                }
            }
            excluded.fill(true, maxOf(0, start - 2), minOf(samples.size, end + 2))
            start = end
        }
        return Repair(repaired, excluded, longest, longCount)
    }

    private fun resetPolarity() {
        negativeActive = false
        positiveFailures = 0
        positiveRecovery = 0
        pendingBpm = null
        pendingCount = 0
    }

    private fun selectPolarity(positive: Estimate?, negative: Estimate?): Estimate? {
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

    private fun fit(
        wave: DoubleArray, times: DoubleArray, excluded: BooleanArray,
        polarity: Double, concentration: Double, excludedFraction: Double
    ): Estimate? {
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
        var best: Estimate? = null
        for (percent in intArrayOf(10, 20, 35, 50, 75, 100, 130, 160)) {
            val peaks = roiPeaks(signal, moving, excluded, meanMoving * (percent * 0.01))
            if (peaks.size < 5) continue
            val positions = peaks.map { i ->
                val l = signal[i - 1]
                val r = signal[i + 1]
                val denominator = l - 2.0 * signal[i] + r
                i + if (abs(denominator) < 1e-12) 0.0 else (0.5 * (l - r) / denominator).coerceIn(-0.5, 0.5)
            }
            val raw = positions.zipWithNext { a, b -> Pair((b - a) / 128.0, b) }.filter { it.first > 0.0 }
            val rawDurations = raw.map { it.first }
            if (raw.size < 4 || 60.0 / rawDurations.average() !in 40.0..180.0) continue
            val sdsd = V640Dsp.std(rawDurations.zipWithNext { a, b -> b - a })
            if (sdsd > 0.200) continue
            val physical = raw.filter { it.first in (1.0 / 3.0)..1.5 }
            val physicalRatio = physical.size.toDouble() / raw.size
            if (physical.size < 4 || physicalRatio < 0.75) continue
            val median = V640Dsp.median(physical.map { it.first })
            val used = physical.filter { abs(it.first - median) / median < 0.40 }
            val accepted = used.size.toDouble() / raw.size
            if (used.size < 4 || accepted < 0.60) continue
            val cv = V640Dsp.std(rawDurations) / rawDurations.average()
            val quality = clip(1.0 - sdsd / 0.20) * 0.30 + clip(1.0 - cv / 0.30) * 0.20 +
                clip((accepted - 0.60) / 0.40) * 0.20 + clip((used.size - 4.0) / 4.0) * 0.15 +
                clip((physicalRatio - 0.75) / 0.25) * 0.15
            val score = sdsd + 0.020 / sqrt(raw.size.toDouble()) + (1.0 - accepted) * 0.050 + (1.0 - quality) * 0.100
            if (score < bestScore) {
                bestScore = score
                val durations = used.map { it.first }
                val mean = durations.average()
                val usedCv = V640Dsp.std(durations) / maxOf(mean, 1e-9)
                val baseQuality = clip(1.0 - usedCv) * 0.60 + clip(used.size / 6.0) * 0.25 +
                    clip(amplitude(signal.asList()) / 1500.0) * 0.15
                val finalQuality = (baseQuality * 0.35 + quality * 0.45 + clip((concentration - 0.12) / 0.48) * 0.20) *
                    (0.70 + clip(1.0 - excludedFraction / 0.40) * 0.30)
                val beats = used.map { (seconds, position) ->
                    val left = position.toInt().coerceIn(0, times.lastIndex - 1)
                    val end = times[left] + (times[left + 1] - times[left]) * (position - left)
                    OpticalBeat(end - seconds, end, seconds * 1000.0)
                }
                best = Estimate(60.0 / mean, finalQuality, beats)
            }
        }
        return best
    }

    private fun roiPeaks(signal: DoubleArray, moving: DoubleArray, excluded: BooleanArray, offset: Double): List<Int> {
        val peaks = mutableListOf<Int>()
        fun active(i: Int) = !excluded[i] && signal[i] > moving[i] + offset
        var i = 0
        var activeSamples = 0
        while (i < signal.size) {
            if (!active(i)) {
                i++
                continue
            }
            var best = i++
            activeSamples++
            while (i < signal.size && active(i)) {
                if (signal[i] > signal[best]) best = i
                i++
                activeSamples++
            }
            if (best == 0 || best == signal.lastIndex) continue
            val previous = peaks.lastOrNull()
            if (previous != null && best - previous < 43) {
                if (signal[best] > signal[previous]) peaks[peaks.lastIndex] = best
            } else {
                peaks.add(best)
            }
        }
        return if (activeSamples >= 5) peaks else emptyList()
    }

    private fun clip(value: Double) = value.coerceIn(0.0, 1.0)
}
