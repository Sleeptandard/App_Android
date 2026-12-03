package com.leejang.sleeptandard.Potch

/** Recent traces for the device screen, refreshed on the processor's one-second tick. */
data class V640LiveWaveforms(
    val greenRaw: List<Double> = emptyList(),
    val greenHeart: List<Double> = emptyList(),
    val greenRespiration: List<Double> = emptyList(),
    val electrical: V640Waveforms = V640Waveforms(),
    val leadOff: Boolean = false,
    val respirationSaturated: Boolean = false
) {
    companion object {
        const val GREEN_RATE_HZ = 128
        const val GREEN_RESPIRATION_RATE_HZ = 8
    }
}

internal class V640LiveWaveformBuffer {
    private data class PacketPosition(val sequence: Int, val active: Boolean, val elapsedMillis: Long) {
        fun isCurrentMode(packet: PotchV640Packet, now: Long): Boolean =
            active == packet.active && now - elapsedMillis < SIGNAL_TIMEOUT_MILLIS

        fun isFollowedBy(packet: PotchV640Packet, now: Long): Boolean =
            isCurrentMode(packet, now) && packet.sequence == ((sequence + 1) and 0xFFFF)
    }

    private companion object {
        const val SIGNAL_TIMEOUT_MILLIS = 3_000L
        const val HEART_WINDOW_SECONDS = 8
        const val RESPIRATION_WINDOW_SECONDS = 30
        const val ADC_MIN = -0x800000
        const val ADC_MAX = 0x7FFFFF
        const val GREEN_RESPIRATION_BLOCK =
            V640LiveWaveforms.GREEN_RATE_HZ / V640LiveWaveforms.GREEN_RESPIRATION_RATE_HZ
    }

    private val greenRaw = ArrayDeque<Double>()
    private val greenRespiration = ArrayDeque<Double>()
    private val readyEcg = ArrayDeque<Double>()
    private val readyRespiration = ArrayDeque<Double>()
    private val greenRespirationFilter =
        V640OnePoleBandpass(0.08, 0.45, V640LiveWaveforms.GREEN_RESPIRATION_RATE_HZ.toDouble())
    private val readyEcgFilter = V640Fir(v640QrsKernel(V640Waveforms.ECG_RATE_HZ.toDouble()))
    private val readyRespirationFilter = V640Fir(v640RespirationKernel(V640Waveforms.RESPIRATION_RATE_HZ))
    private var greenRespirationSum = 0.0
    private var greenRespirationCount = 0
    private var lastOptical: PacketPosition? = null
    private var lastElectrical: PacketPosition? = null
    private var leadOff = false
    private var respirationSaturated = false
    private var changed = false

    fun append(packet: PotchV640Packet, now: Long) {
        val previous = when (packet) {
            is PotchV640Packet.Optical -> lastOptical
            is PotchV640Packet.Electrical -> lastElectrical
        }
        if (previous?.isCurrentMode(packet, now) == true && previous.sequence == packet.sequence) return
        val position = PacketPosition(packet.sequence, packet.active, now)
        when (packet) {
            is PotchV640Packet.Optical -> {
                if (previous?.isFollowedBy(packet, now) != true) resetOptical()
                lastOptical = position
                for (sample in packet.green) {
                    greenRaw.appendBounded(sample.toDouble(), HEART_WINDOW_SECONDS * V640LiveWaveforms.GREEN_RATE_HZ)
                    greenRespirationSum += sample
                    greenRespirationCount++
                    if (greenRespirationCount == GREEN_RESPIRATION_BLOCK) {
                        val average = greenRespirationSum / GREEN_RESPIRATION_BLOCK
                        val filtered = greenRespirationFilter.process(average)
                        greenRespiration.appendBounded(filtered,
                            RESPIRATION_WINDOW_SECONDS * V640LiveWaveforms.GREEN_RESPIRATION_RATE_HZ)
                        greenRespirationSum = 0.0
                        greenRespirationCount = 0
                    }
                }
            }
            is PotchV640Packet.Electrical -> {
                if (previous?.isFollowedBy(packet, now) != true || packet.leadOff) resetElectrical()
                lastElectrical = position
                leadOff = packet.leadOff
                val saturated = !leadOff && packet.respiration.all { it == ADC_MIN || it == ADC_MAX }
                if (saturated && !respirationSaturated) {
                    readyRespiration.clear()
                    readyRespirationFilter.reset()
                }
                respirationSaturated = saturated
                if (!packet.active && !leadOff) {
                    val samples = DoubleArray(packet.ecg.size) { packet.ecg[it].toDouble() }
                    readyEcgFilter.process(samples).forEach {
                        readyEcg.appendBounded(it, HEART_WINDOW_SECONDS * V640Waveforms.ECG_RATE_HZ)
                    }
                    if (!respirationSaturated) {
                        // A Ready electrical packet contains 100 ms of impedance samples.
                        val average = packet.respiration.average()
                        readyRespirationFilter.process(doubleArrayOf(average)).forEach {
                            readyRespiration.appendBounded(it,
                                RESPIRATION_WINDOW_SECONDS * V640Waveforms.RESPIRATION_RATE_HZ)
                        }
                    }
                }
            }
        }
        changed = true
    }

    fun snapshot(now: Long, activeElectrical: V640Waveforms): V640LiveWaveforms? {
        if (lastOptical?.let { now - it.elapsedMillis >= SIGNAL_TIMEOUT_MILLIS } == true) resetOptical()
        if (lastElectrical?.let { now - it.elapsedMillis >= SIGNAL_TIMEOUT_MILLIS } == true) resetElectrical()
        if (!changed) return null
        changed = false
        val raw = greenRaw.toList()
        val electrical = when {
            leadOff -> V640Waveforms()
            lastElectrical?.active == true -> activeElectrical
            else -> V640Waveforms(readyEcg.toList(), readyRespiration.toList())
        }
        return V640LiveWaveforms(
            greenRaw = raw,
            greenHeart = if (raw.size >= 6) V640PpgEngine.filterHeartWave(raw.toDoubleArray(), raw.average()).toList()
                else emptyList(),
            greenRespiration = greenRespiration.toList(),
            electrical = if (respirationSaturated) electrical.copy(respiration = emptyList()) else electrical,
            leadOff = leadOff,
            respirationSaturated = respirationSaturated
        )
    }

    fun reset() {
        resetOptical()
        resetElectrical()
        changed = false
    }

    private fun resetOptical() {
        lastOptical = null
        greenRaw.clear()
        greenRespiration.clear()
        greenRespirationFilter.reset()
        greenRespirationSum = 0.0
        greenRespirationCount = 0
        changed = true
    }

    private fun resetElectrical() {
        lastElectrical = null
        readyEcg.clear()
        readyRespiration.clear()
        readyEcgFilter.reset()
        readyRespirationFilter.reset()
        leadOff = false
        respirationSaturated = false
        changed = true
    }
}
