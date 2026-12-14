package com.leejang.sleeptandard.Potch

import kotlin.math.*

/** The numerical conventions used by the iOS DP (CausalFilters.swift). */
internal object V640Dsp {
    fun percentile(values: List<Double>, q: Double): Double {
        if (values.isEmpty()) return Double.NaN
        val sorted = values.sorted()
        val pos = q / 100.0 * sorted.lastIndex
        val lo = pos.toInt()
        val hi = ceil(pos).toInt()
        return sorted[lo] + (pos - lo) * (sorted[hi] - sorted[lo])
    }

    fun median(values: List<Double>) = percentile(values, 50.0)

    fun std(values: List<Double>): Double {
        val mean = values.average()
        return sqrt(values.sumOf { (it - mean) * (it - mean) } / values.size)
    }

    fun hanning(n: Int) = DoubleArray(n) { 0.5 - 0.5 * cos(2.0 * PI * it / (n - 1)) }
    fun hamming(n: Int) = DoubleArray(n) { 0.54 - 0.46 * cos(2.0 * PI * it / (n - 1)) }
    fun nextPowerOfTwo(n: Int) = Integer.highestOneBit(maxOf(1, n - 1)) * 2

    fun fftPower(signal: DoubleArray, nFft: Int): DoubleArray {
        val real = signal.copyOf(nFft)
        val imag = DoubleArray(nFft)
        val shift = 32 - Integer.numberOfTrailingZeros(nFft)
        for (i in real.indices) {
            val j = Integer.reverse(i) ushr shift
            if (j > i) {
                val v = real[i]
                real[i] = real[j]
                real[j] = v
            }
        }
        var length = 2
        while (length <= nFft) {
            val half = length / 2
            for (k in 0 until half) {
                val angle = -2.0 * PI * k / length
                val wr = cos(angle)
                val wi = sin(angle)
                for (i in k until nFft step length) {
                    val j = i + half
                    val r = real[j] * wr - imag[j] * wi
                    val im = real[j] * wi + imag[j] * wr
                    real[j] = real[i] - r
                    imag[j] = imag[i] - im
                    real[i] += r
                    imag[i] += im
                }
            }
            length *= 2
        }
        return DoubleArray(nFft / 2 + 1) { real[it] * real[it] + imag[it] * imag[it] }
    }

    /** Unpadded DFT bins for the optical HR quality test. */
    fun exactBandPower(signal: DoubleArray, bins: IntRange): DoubleArray {
        if (Integer.bitCount(signal.size) == 1) {
            return fftPower(signal, signal.size).copyOfRange(bins.first, bins.last + 1)
        }
        return DoubleArray(bins.count()) { index ->
            val coefficient = 2.0 * cos(2.0 * PI * (bins.first + index) / signal.size)
            var previous = 0.0
            var older = 0.0
            for (value in signal) {
                val next = value + coefficient * previous - older
                older = previous
                previous = next
            }
            maxOf(0.0, previous * previous + older * older - coefficient * previous * older)
        }
    }

    fun sampleBound(times: DoubleArray, target: Double, afterEqual: Boolean = false): Int {
        var lo = 0
        var hi = times.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (times[mid] < target || (afterEqual && times[mid] == target)) lo = mid + 1 else hi = mid
        }
        return lo
    }

    fun firBandpass(fs: Double, low: Double, high: Double, taps: Int): DoubleArray {
        val window = hamming(taps)
        val kernel = DoubleArray(taps) { i ->
            val n = i - (taps - 1) / 2.0
            fun sinc(f: Double): Double {
                val x = 2.0 * f * n / fs
                return if (abs(x) < 1e-12) 1.0 else sin(PI * x) / (PI * x)
            }
            (2.0 * high / fs * sinc(high) - 2.0 * low / fs * sinc(low)) * window[i]
        }
        val center = 0.5 * (low + high)
        val real = kernel.indices.sumOf { kernel[it] * cos(-2.0 * PI * (center / fs) * it) }
        val imag = kernel.indices.sumOf { kernel[it] * sin(-2.0 * PI * (center / fs) * it) }
        val response = hypot(real, imag)
        if (response > 1e-9) kernel.indices.forEach { kernel[it] /= response }
        return kernel
    }
}

internal fun <T> ArrayDeque<T>.appendBounded(value: T, capacity: Int) {
    if (size == capacity) removeFirst()
    addLast(value)
}

internal class V640Fir(private val kernel: DoubleArray, private val removeInitialDc: Boolean = true) {
    private val tail = DoubleArray(kernel.size - 1)
    private var initialDc: Double? = null

    fun reset() {
        tail.fill(0.0)
        initialDc = null
    }

    fun process(input: DoubleArray): DoubleArray {
        if (input.isEmpty()) return input
        val offset = if (removeInitialDc) initialDc ?: input[0].also { initialDc = it } else 0.0
        val extended = tail + DoubleArray(input.size) { input[it] - offset }
        val output = DoubleArray(input.size) { i ->
            var value = 0.0
            for (k in kernel.indices) value += extended[i + tail.size - k] * kernel[k]
            value
        }
        extended.copyInto(tail, startIndex = input.size)
        return output
    }
}

internal class V640OnePoleBandpass(low: Double, high: Double, sampleRate: Double) {
    private val dt = 1.0 / sampleRate
    private val rcHp = 1.0 / (2.0 * PI * low)
    private val hpAlpha = rcHp / (rcHp + dt)
    private val lpAlpha = dt / (1.0 / (2.0 * PI * high) + dt)
    private var prevX: Double? = null
    private var prevHp = 0.0
    private var prevLp: Double? = null

    fun reset() {
        prevX = null
        prevHp = 0.0
        prevLp = null
    }

    fun process(value: Double): Double {
        val hp = prevX?.let { hpAlpha * (prevHp + value - it) } ?: 0.0
        val lp = prevLp?.let { it + lpAlpha * (hp - it) } ?: hp
        prevX = value
        prevHp = hp
        prevLp = lp
        return lp
    }
}

internal data class V640SosStage(
    val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double,
    val zi0: Double, val zi1: Double
)

internal class V640Sos(private val stages: List<V640SosStage>, private val removeInitialDc: Boolean) {
    private val z0 = DoubleArray(stages.size)
    private val z1 = DoubleArray(stages.size)
    private var initial: Double? = null

    fun reset() {
        initial = null
    }

    fun process(input: DoubleArray): DoubleArray {
        if (input.isEmpty()) return input
        if (initial == null) {
            initial = if (removeInitialDc) input[0] else 0.0
            val scale = input[0] - initial!!
            for ((s, stage) in stages.withIndex()) {
                z0[s] = stage.zi0 * scale
                z1[s] = stage.zi1 * scale
            }
        }
        val output = DoubleArray(input.size) { input[it] - initial!! }
        for ((s, stage) in stages.withIndex()) {
            for (i in output.indices) {
                val x = output[i]
                val y = stage.b0 * x + z0[s]
                z0[s] = stage.b1 * x - stage.a1 * y + z1[s]
                z1[s] = stage.b2 * x - stage.a2 * y
                output[i] = y
            }
        }
        return output
    }

    companion object {
        fun zeroPhase(stages: List<V640SosStage>, signal: DoubleArray): DoubleArray {
            if (signal.size < 6) return signal
            val padding = minOf(signal.lastIndex, 3 * (2 * stages.size + 1))
            val padded = DoubleArray(signal.size + 2 * padding) { i ->
                val sample = i - padding
                when {
                    sample < 0 -> 2.0 * signal.first() - signal[-sample]
                    sample > signal.lastIndex -> 2.0 * signal.last() - signal[2 * signal.lastIndex - sample]
                    else -> signal[sample]
                }
            }
            val forward = V640Sos(stages, false).process(padded)
            val reverse = V640Sos(stages, false).process(forward.reversedArray()).reversedArray()
            return reverse.copyOfRange(padding, padding + signal.size)
        }
    }
}
