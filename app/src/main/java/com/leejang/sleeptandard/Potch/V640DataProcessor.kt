package com.leejang.sleeptandard.Potch

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sqrt

internal data class V640Chunk(
    val end: Double,
    val ecgTimes: DoubleArray,
    val ecg: DoubleArray,
    val respiration: DoubleArray,
    val optical: List<PotchV640Packet.Optical>,
    val opticalTimes: DoubleArray,
    val green: DoubleArray,
    val imu: List<DoubleArray>,
    val leadOff: Boolean,
    val ecgDiscontinuity: Boolean,
    val ppgDiscontinuity: Boolean,
    val red: DoubleArray = DoubleArray(0),
    val ir: DoubleArray = DoubleArray(0),
    val gyro: ShortArray = ShortArray(0)
)

/** Active packet assembly on the common MCU clock, drained on the app's 1 Hz tick. */
internal class V640ChunkAssembler {
    data class Gap(val expected: Int, val missing: Int)

    private var previousEcg: PotchV640Packet.Electrical? = null
    private var previousPpg: PotchV640Packet.Optical? = null
    private var ecgDiscontinuity = false
    private var ppgDiscontinuity = false
    private var baseMcu: Long? = null
    private var baseElapsed = 0.0
    private var tick = 0
    private var hasGyro = false
    private val ecgTimes = mutableListOf<Double>()
    private val ecg = mutableListOf<Double>()
    private val respiration = mutableListOf<Double>()
    private val opticalTimes = mutableListOf<Double>()
    private val optical = mutableListOf<PotchV640Packet.Optical>()

    fun reset() {
        previousEcg = null
        previousPpg = null
        baseMcu = null
        baseElapsed = 0.0
        tick = 0
        hasGyro = false
        clearChunk()
    }

    private fun clearChunk() {
        ecgTimes.clear()
        ecg.clear()
        respiration.clear()
        opticalTimes.clear()
        optical.clear()
        ecgDiscontinuity = false
        ppgDiscontinuity = false
    }

    fun append(packet: PotchV640Packet, elapsed: Double): Gap? {
        val timestamp = requireNotNull(packet.timestamp)
        val previous = when (packet) {
            is PotchV640Packet.Electrical -> previousEcg
            is PotchV640Packet.Optical -> previousPpg
        }
        val distance = previous?.let { (packet.sequence - it.sequence) and 0xFFFF }
        val gap = if (previous != null && distance != null && distance != 1) {
            Gap((previous.sequence + 1) and 0xFFFF, if (distance in 2..0x7FFF) distance - 1 else 1)
        } else {
            null
        }
        // A retried notification must not add a second copy of the same samples.
        if (distance == 0 && timestamp == previous.timestamp) return null
        val intervalMs = if (packet is PotchV640Packet.Electrical) 100 else 125
        val clockJump = previous?.timestamp?.let {
            val delta = mcuDelta(timestamp, it)
            delta < 0 || abs(delta - intervalMs) > 500
        } == true
        if (clockJump) baseMcu = null
        val anchor = baseMcu ?: timestamp.also {
            baseMcu = it
            baseElapsed = elapsed.coerceAtLeast(0.0)
        }
        val start = baseElapsed + mcuDelta(timestamp, anchor) / 1000.0

        when (packet) {
            is PotchV640Packet.Electrical -> {
                ecgDiscontinuity = ecgDiscontinuity || gap != null || clockJump
                previousEcg = packet
                for (i in packet.ecg.indices) {
                    ecgTimes.add(start + i * 0.004)
                    ecg.add(packet.ecg[i].toDouble())
                    respiration.add(packet.respiration[i].toDouble())
                }
            }
            is PotchV640Packet.Optical -> {
                ppgDiscontinuity = ppgDiscontinuity || gap != null || clockJump
                previousPpg = packet
                for (i in packet.green.indices) opticalTimes.add(start + i / 128.0)
                optical.add(packet)
                if (packet.gyro.isNotEmpty()) hasGyro = true
            }
        }
        return gap
    }

    fun drain(): V640Chunk? {
        tick++
        if (ecg.isEmpty() && optical.isEmpty()) return null
        val end = maxOf(tick.toDouble(), ecgTimes.lastOrNull() ?: -1.0, opticalTimes.lastOrNull() ?: -1.0)
        val imu = optical.flatMap { packet ->
            (packet.imu.indices step 6).map { offset ->
                DoubleArray(3) { axis ->
                    PotchV640Packet.readU16(packet.imu, offset + axis * 2).toShort() / PotchV640Packet.IMU_LSB_PER_G
                }
            }
        }
        val green = DoubleArray(opticalTimes.size)
        val red = DoubleArray(opticalTimes.size)
        val ir = DoubleArray(opticalTimes.size)
        val gyro = ShortArray(if (hasGyro) 3 * imu.size else 0)
        var opticalOffset = 0
        var gyroOffset = 0
        for (packet in optical) {
            for (i in packet.green.indices) {
                green[opticalOffset] = packet.green[i].toDouble()
                red[opticalOffset] = packet.red[i].toDouble()
                ir[opticalOffset++] = packet.ir[i].toDouble()
            }
            if (packet.gyro.isNotEmpty()) packet.gyro.copyInto(gyro, gyroOffset)
            gyroOffset += packet.imu.size / PotchV640Packet.IMU_SAMPLE_BYTES * 3
        }
        val result = V640Chunk(
            end, ecgTimes.toDoubleArray(), ecg.toDoubleArray(), respiration.toDoubleArray(),
            optical.toList(), opticalTimes.toDoubleArray(), green, imu,
            previousEcg?.leadOff == true, ecgDiscontinuity, ppgDiscontinuity, red, ir, gyro
        )
        clearChunk()
        return result
    }

    private fun mcuDelta(current: Long, previous: Long): Long = (current - previous).toInt().toLong()
}

/** Fields of the iOS DPFrame, with durations and units kept in the property names. */
data class V640DpFrame(
    val elapsedS: Double,
    val validMask: Double,
    val leadOffFlag: Double,
    val sqiEcg: Double,
    val sqiPpg: Double,
    val sqiResp: Double,
    val hr10s: Double,
    val hr30s: Double,
    val hrBurstPct: Double,
    val hrvRmssd30s: Double,
    val hrvRmssd180s: Double,
    val hrvSdnn180s: Double,
    val hrvPnn50_180s: Double,
    val hrvLf180s: Double,
    val hrvHf180s: Double,
    val hrvLfHf180s: Double,
    val respRr60s: Double,
    val respRrvRmssd180s: Double,
    val respRrvSdbb180s: Double,
    val respEntropy60s: Double,
    val respAmpBurst: Double,
    val accX: Double,
    val accY: Double,
    val accZ: Double,
    val accAct1sMg: Double,
    val accAct10sMg: Double,
    val accAct30sMg: Double,
    val accTiltDeg: Double,
    val accSustainedS: Double,
    val ppgPiPct: Double,
    val ppgPwadDropPct: Double,
    val pttMs20s: Double,
    val pttDropMs: Double,
    val hrSource: Double,
    val hrvLfHfValid: Double,
    val hrChange3m: Double,
    val rrChange3m: Double,
    val accMicroVar: Double,
    val accMicroMaxDeltaG: Double,
    val accMicroEvent: Double,
    val accStrongMotion: Double,
    val ppgHrGreen: Double,
    val ppgHr3ChGated: Double,
    val ppgHrQuality: Double,
    val ppgHr3Ch: Double = Double.NaN,
    val ppgHrvRmssd3Ch: Double = Double.NaN,
    val ppgHrvLfHf3Ch: Double = Double.NaN,
    val ppgRr3Ch: Double = Double.NaN,
    val ppgRrvRmssd3Ch: Double = Double.NaN
)

data class V640Waveforms(
    val ecg: List<Double> = emptyList(),
    val respiration: List<Double> = emptyList()
) {
    companion object {
        const val ECG_RATE_HZ = 250
        const val RESPIRATION_RATE_HZ = 10
    }
}

/** Kotlin port of iOS SwiftDPProcessor for V640 hardware. */
internal class V640DataProcessor {
    private val psdInterval = 5
    val ecg = V640EcgEngine()
    val respiration = V640RespEngine(psdInterval)
    private val ppg = V640PpgEngine(psdInterval)
    private val ecgWave = ArrayDeque<Double>()
    private val respirationWave = ArrayDeque<Double>()
    private val microFilter = V640OnePoleBandpass(0.50, 5.0, 64.0)
    private val activity = ArrayDeque<Double>()
    private val acceleration = ArrayDeque<DoubleArray>()
    private val micro = ArrayDeque<Double>()
    private var prevImu: DoubleArray? = null
    private var previousGravity: DoubleArray? = null
    private var seconds = 0
    private var spectrum = V640Hrv.Spectrum()
    private val hrTrend = mutableListOf<Pair<Double, Double>>()
    private val rrTrend = mutableListOf<Pair<Double, Double>>()
    private val ppgFallback = mutableListOf<Pair<Double, Double>>()
    private var lastHrTrend = -1e9
    private var lastRrTrend = -1e9

    fun reset() {
        ecg.reset()
        respiration.reset()
        ppg.reset()
        ecgWave.clear()
        respirationWave.clear()
        microFilter.reset()
        activity.clear()
        acceleration.clear()
        micro.clear()
        prevImu = null
        previousGravity = null
        seconds = 0
        spectrum = V640Hrv.Spectrum()
        hrTrend.clear()
        rrTrend.clear()
        ppgFallback.clear()
        lastHrTrend = -1e9
        lastRrTrend = -1e9
    }

    fun waveforms(): V640Waveforms = V640Waveforms(ecgWave.toList(), respirationWave.toList())

    fun step(chunk: V640Chunk): V640DpFrame {
        seconds++
        val end = chunk.end
        val leadOff = chunk.leadOff
        if (chunk.ppgDiscontinuity) {
            microFilter.reset()
            micro.clear()
            prevImu = null
        }
        val imu = chunk.imu
        var microDelta = 0.0
        var strong = false
        if (imu.size >= 2) {
            val magnitude = imu.map { xyz -> sqrt(xyz.sumOf { it * it }) }
            val delta = magnitude.zipWithNext { a, b -> abs(b - a) }
            strong = delta.max() >= 0.40 || V640Dsp.percentile(delta, 95.0) >= 0.15 ||
                delta.count { it >= 0.15 }.toDouble() / delta.size >= 0.05
            magnitude.forEach { micro.appendBounded(microFilter.process(it), 320) }
            var previous = prevImu ?: imu.first()
            for (row in imu) {
                microDelta = maxOf(microDelta, row.indices.maxOf { abs(row[it] - previous[it]) })
                previous = row
            }
            prevImu = previous
        }
        val acc = if (imu.size >= 4) DoubleArray(3) { axis -> imu.map { it[axis] }.average() } else doubleArrayOf(0.0, 0.0, 1.0)
        val act1 = if (imu.size >= 4) {
            sqrt((0..2).sumOf { axis ->
                val std = V640Dsp.std(imu.map { it[axis] })
                std * std
            }) * 1000.0
        } else {
            0.0
        }
        activity.appendBounded(act1, 30)
        acceleration.appendBounded(acc, 30)
        val act10 = activity.takeLast(10).average()
        val gravity = DoubleArray(3) { axis -> acceleration.map { it[axis] }.average() }
        val norm = maxOf(sqrt(gravity.sumOf { it * it }), 1e-9)
        gravity.indices.forEach { gravity[it] /= norm }
        val tilt = previousGravity?.let { previous ->
            acos(gravity.indices.sumOf { gravity[it] * previous[it] }.coerceIn(-1.0, 1.0)) * 180.0 / Math.PI
        } ?: 0.0
        if (seconds % 30 == 0 || previousGravity == null) previousGravity = gravity
        val microStd = if (micro.size >= 192) {
            val mean = micro.average()
            micro.sumOf { (it - mean) * (it - mean) } / micro.size
        } else {
            Double.NaN
        }

        val filteredEcg = ecg.step(end, chunk.ecgTimes, chunk.ecg, leadOff, chunk.ecgDiscontinuity, strong)
        val filteredResp = respiration.step(end, chunk.respiration, ecg.lastPeakToPeak, leadOff, chunk.ecgDiscontinuity)
        if (filteredEcg.isEmpty()) {
            ecgWave.clear()
            respirationWave.clear()
        } else {
            filteredEcg.forEach { ecgWave.appendBounded(it, 8 * V640Waveforms.ECG_RATE_HZ) }
            filteredResp.forEach { respirationWave.appendBounded(it, 30 * V640Waveforms.RESPIRATION_RATE_HZ) }
        }
        val optical = ppg.step(
            end, chunk.opticalTimes, chunk.green, chunk.red, chunk.ir, chunk.gyro,
            ecg.pendingRTimes, act10, strong, chunk.ppgDiscontinuity
        )
        val nn = if (!leadOff) V640Hrv.windows(ecg.intervals, end) else V640Hrv.Windows()
        if (optical.gatedHr.isFinite()) ppgFallback.add(end to optical.gatedHr)
        ppgFallback.removeAll { it.first < end - 30.0 }

        val source = when {
            !leadOff && (nn.hr10.isFinite() || nn.hr30.isFinite()) -> 1.0
            optical.gatedHr.isFinite() -> 2.0
            else -> 0.0
        }
        val hr10 = if (source == 2.0) optical.gatedHr else nn.hr10
        val hr30 = if (source == 2.0) ppgFallback.map { it.second }.average() else nn.hr30
        val hrBurst = if (hr10.isFinite() && nn.hr60.isFinite()) (hr10 - nn.hr60) / maxOf(nn.hr60, 30.0) * 100.0 else 0.0

        if (leadOff || chunk.ecgDiscontinuity) {
            spectrum = V640Hrv.Spectrum()
        } else if (seconds % psdInterval == 0 || seconds == 100) {
            spectrum = V640Hrv.spectrum(ecg.intervals, end, respiration.rr)
        }
        val ratio = spectrum.ratio.takeIf { respiration.rr in 9.0..24.0 } ?: Double.NaN
        val peaks = ecg.rTimes.count { it >= end - 30.0 }
        val sqiEcg = if (leadOff || peaks < 2) 0.0 else (nn.valid30.toDouble() / (peaks - 1)).coerceIn(0.0, 1.0)
        val sqiResp = if (leadOff) 0.0 else respiration.sqi

        if (chunk.ecgDiscontinuity || end - lastHrTrend > 10.0) hrTrend.clear()
        if (hr10.isFinite()) {
            hrTrend.add(end to hr10)
            lastHrTrend = end
        }
        hrTrend.removeAll { it.first < end - 185.0 }
        if (chunk.ecgDiscontinuity || leadOff || end - lastRrTrend > 30.0) rrTrend.clear()
        if (respiration.rr.isFinite() && sqiResp >= 0.35) {
            rrTrend.add(end to respiration.rr)
            lastRrTrend = end
        }
        rrTrend.removeAll { it.first < end - 600.0 }

        return V640DpFrame(
            elapsedS = end,
            validMask = flag(!leadOff && hr30.isFinite() && seconds >= 30),
            leadOffFlag = flag(leadOff),
            sqiEcg = sqiEcg, sqiPpg = optical.sqi, sqiResp = sqiResp,
            hr10s = hr10, hr30s = hr30, hrBurstPct = hrBurst,
            hrvRmssd30s = nn.rmssd30, hrvRmssd180s = nn.rmssd180, hrvSdnn180s = nn.sdnn180,
            hrvPnn50_180s = nn.pnn50, hrvLf180s = spectrum.lf, hrvHf180s = spectrum.hf, hrvLfHf180s = ratio,
            respRr60s = respiration.rr, respRrvRmssd180s = respiration.rmssd, respRrvSdbb180s = respiration.sdbb,
            respEntropy60s = respiration.entropy, respAmpBurst = respiration.ampBurst,
            accX = acc[0], accY = acc[1], accZ = acc[2], accAct1sMg = act1, accAct10sMg = act10,
            accAct30sMg = activity.average(), accTiltDeg = tilt, accSustainedS = activity.count { it > 12.0 }.toDouble(),
            ppgPiPct = optical.pi, ppgPwadDropPct = optical.pwad, pttMs20s = optical.ptt, pttDropMs = optical.pttDrop,
            hrSource = source, hrvLfHfValid = flag(ratio.isFinite()),
            hrChange3m = V640Hrv.trend(hrTrend, end, false),
            rrChange3m = if (respiration.rr.isFinite()) V640Hrv.trend(rrTrend, end, true) else Double.NaN,
            accMicroVar = microStd, accMicroMaxDeltaG = microDelta,
            accMicroEvent = flag(microDelta >= 0.05), accStrongMotion = flag(strong),
            ppgHrGreen = optical.greenHr, ppgHr3Ch = optical.threeChannelHr,
            ppgHr3ChGated = optical.gatedHr, ppgHrQuality = optical.hrQuality,
            ppgHrvRmssd3Ch = optical.rmssd, ppgHrvLfHf3Ch = optical.lfHf,
            ppgRr3Ch = optical.rr, ppgRrvRmssd3Ch = optical.rrv
        )
    }

    private fun flag(value: Boolean) = if (value) 1.0 else 0.0
}
