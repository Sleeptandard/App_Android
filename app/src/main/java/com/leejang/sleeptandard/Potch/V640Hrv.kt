package com.leejang.sleeptandard.Potch

import kotlin.math.abs
import kotlin.math.sqrt

/** Time-domain windows and LF/HF from iOS SwiftHRVSpectral. */
internal object V640Hrv {
    data class Windows(
        val hr10: Double = Double.NaN, val hr30: Double = Double.NaN, val hr60: Double = Double.NaN,
        val rmssd30: Double = Double.NaN, val sdnn180: Double = Double.NaN,
        val rmssd180: Double = Double.NaN, val pnn50: Double = Double.NaN, val valid30: Int = 0
    )

    data class Spectrum(val lf: Double = Double.NaN, val hf: Double = Double.NaN, val ratio: Double = Double.NaN)

    fun windows(intervals: List<V640BeatInterval>, now: Double): Windows {
        fun validWindow(seconds: Double, tolerance: Double, minimum: Int): List<V640BeatInterval> {
            val selected = intervals.filter { it.time >= now - seconds && it.millis in 300.0..2000.0 }
            if (selected.size < minimum) return emptyList()
            val median = V640Dsp.median(selected.map { it.millis })
            return selected.filter { abs(it.millis - median) / median <= tolerance }
        }

        fun bpm(values: List<V640BeatInterval>, minimum: Int): Double =
            if (values.size >= minimum) 60000.0 / V640Dsp.median(values.map { it.millis }) else Double.NaN

        val w10 = validWindow(10.0, 0.35, 4)
        val w30 = validWindow(30.0, 0.30, 8)
        val w60 = validWindow(60.0, 0.30, 15)
        val all180 = intervals.filter { it.time >= now - 180.0 }
        val med180 = V640Dsp.median(all180.map { it.millis })
        val w180 = all180.filter { it.millis in 300.0..2000.0 && abs(it.millis - med180) / med180 <= 0.30 }

        fun differences(valid: List<V640BeatInterval>): List<Double> {
            val accepted = valid.toHashSet()
            return intervals.zipWithNext().mapNotNull { (a, b) ->
                if (a in accepted && b in accepted && a.continuity == b.continuity && b.time - a.time <= 2.2) {
                    b.millis - a.millis
                } else {
                    null
                }
            }
        }
        val d30 = if (w30.size >= 8) differences(w30) else emptyList()
        val d180 = if (w180.size >= 16) differences(w180) else emptyList()
        return Windows(
            hr10 = bpm(w10, 4),
            hr30 = bpm(w30, 8),
            hr60 = bpm(w60, 15),
            rmssd30 = if (d30.size >= 4) sqrt(d30.sumOf { it * it } / d30.size) else Double.NaN,
            sdnn180 = if (w180.size >= 30) V640Dsp.std(w180.map { it.millis }) else Double.NaN,
            rmssd180 = if (d180.size >= 15) sqrt(d180.sumOf { it * it } / d180.size) else Double.NaN,
            pnn50 = if (d180.size >= 15) d180.count { abs(it) > 50.0 } * 100.0 / d180.size else Double.NaN,
            valid30 = w30.size
        )
    }

    fun spectrum(
        intervals: List<V640BeatInterval>, now: Double, respirationBpm: Double, windowSeconds: Double = 180.0
    ): Spectrum {
        val group = intervals.lastOrNull()?.continuity ?: return Spectrum()
        val recent = intervals.filter { it.time >= now - windowSeconds && it.continuity == group }
        if (recent.size < 60) return Spectrum()
        val median = V640Dsp.median(recent.map { it.millis })
        val selected = mutableListOf<V640BeatInterval>()
        for (interval in recent) {
            if (interval.millis in 300.0..2000.0 && abs(interval.millis - median) / median <= 0.30 &&
                selected.lastOrNull()?.let { interval.time > it.time } != false
            ) {
                selected.add(interval)
            }
        }
        if (selected.size < 60) return Spectrum()
        val span = selected.last().time - selected.first().time
        if (span < 100.0 || selected.zipWithNext().any { (a, b) -> b.time - a.time > 3.0 }) return Spectrum()
        val fs = 4.0
        var j = 0
        val signal = DoubleArray((span * fs).toInt() + 1) { i ->
            val t = selected.first().time + i / fs
            while (j + 1 < selected.lastIndex && selected[j + 1].time < t) j++
            val a = selected[j]
            val b = selected[j + 1]
            val fraction = ((t - a.time) / (b.time - a.time)).coerceIn(0.0, 1.0)
            a.millis + fraction * (b.millis - a.millis)
        }
        val center = (signal.size - 1) * 0.5
        val mean = signal.average()
        val slope = signal.indices.sumOf { (it - center) * (signal[it] - mean) } /
            signal.indices.sumOf { (it - center) * (it - center) }
        val window = V640Dsp.hanning(signal.size)
        val nFft = maxOf(1024, V640Dsp.nextPowerOfTwo(signal.size))
        val power = V640Dsp.fftPower(DoubleArray(signal.size) { (signal[it] - mean - slope * (it - center)) * window[it] }, nFft)
        val df = fs / nFft
        val scale = 1.0 / (fs * window.sumOf { it * it })
        var lf = 0.0
        var hf = 0.0
        for (k in power.indices) {
            val f = k * df
            if (f >= 0.04 && f < 0.15) lf += power[k] * scale * df
            if (f in 0.15..0.40) hf += power[k] * scale * df
        }
        if (!lf.isFinite() || !hf.isFinite() || lf < 1e-6 || hf < 1e-6) return Spectrum()
        val ratio = lf / hf
        return Spectrum(lf, hf, ratio.takeIf { it > 0 && it <= 20.0 && respirationBpm in 9.0..24.0 } ?: Double.NaN)
    }

    fun trend(history: List<Pair<Double, Double>>, now: Double, respiratory: Boolean): Double {
        val reference = if (respiratory) history.lastOrNull()?.first ?: return Double.NaN else now
        val recent = history.filter { (t, value) -> reference - t <= 180.0 && value.isFinite() }
        if (recent.size < 5 || recent.last().first - recent.first().first < 60.0) return Double.NaN
        val median = V640Dsp.median(recent.map { it.second })
        val valid = recent.filter { abs(it.second - median) <= if (respiratory) 5.0 else 25.0 }
        if (valid.size < 5) return Double.NaN
        val baseline: List<Pair<Double, Double>>
        val trailing: List<Pair<Double, Double>>
        if (respiratory) {
            val third = maxOf(1, valid.size / 3)
            baseline = valid.take(third)
            trailing = valid.takeLast(third)
        } else {
            baseline = valid.filter { it.first <= valid.first().first + 60.0 }
            trailing = valid.filter { it.first >= now - 30.0 }
        }
        return trailing.map { it.second }.average() - baseline.map { it.second }.average()
    }
}
