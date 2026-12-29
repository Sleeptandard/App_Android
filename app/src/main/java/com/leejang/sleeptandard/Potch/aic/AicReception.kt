package com.leejang.sleeptandard.Potch.aic

import com.leejang.sleeptandard.Potch.PotchV640Packet

/**
 * Monotonic receipt times of CRC-checked, active V640 packets.
 * BLE callbacks and the DP tick share the same clock and lock. No DP state
 * is read here. A gap remains visible even if the stream resumes before a tick.
 */
internal class AicReception {
    private data class Stamp(val sequence: Int, val mcuMs: Long)

    private var opticalMs: Long? = null
    private var ecgMs: Long? = null
    private var opticalStamp: Stamp? = null
    private var ecgStamp: Stamp? = null
    private var lastClockMs: Long? = null
    private var gap = false

    /** Called after CRC validation. Read only the active packet header. */
    @Synchronized
    fun recordPacket(packet: ByteArray, monotonicMs: Long) {
        if (!PotchV640Packet.isActivePacket(packet)) return
        val type = packet[1].toInt() and 0xFF
        val sequence = PotchV640Packet.readU16(packet, 2)
        val mcuMs = PotchV640Packet.readU16(packet, 4).toLong() or
            (PotchV640Packet.readU16(packet, 6).toLong() shl 16)
        record(type, monotonicMs, Stamp(sequence, mcuMs))
    }

    @Synchronized
    fun record(type: Int, monotonicMs: Long) {
        record(type, monotonicMs, null)
    }

    private fun record(type: Int, monotonicMs: Long, stamp: Stamp?) {
        val optical = when (type) {
            0x5A, 0x5C -> true
            0x6E -> false
            else -> return
        }
        if (!advanceClock(monotonicMs)) return
        val previousStamp = if (optical) opticalStamp else ecgStamp
        if (stamp != null && previousStamp != null) {
            // As in V640ChunkAssembler.append, only the immediately preceding
            // packet on this stream with both fields equal is a duplicate.
            if (stamp == previousStamp) return
            // Signed modular delta preserves wraparound of the 32-bit MCU clock.
            val mcuDelta = (stamp.mcuMs - previousStamp.mcuMs).toInt().toLong()
            if (mcuDelta !in 0L..MAX_GAP_MS) gap = true
        }
        val previous = if (optical) opticalMs else ecgMs
        if (previous != null && monotonicMs - previous > MAX_GAP_MS) gap = true
        if (optical) {
            opticalMs = monotonicMs
            opticalStamp = stamp
        } else {
            ecgMs = monotonicMs
            ecgStamp = stamp
        }
    }

    /** Consume the gap flag once, retaining the latest time of each stream. */
    @Synchronized
    fun consume(monotonicMs: Long): Boolean {
        val valid = advanceClock(monotonicMs) && !gap &&
            fresh(opticalMs, monotonicMs) && fresh(ecgMs, monotonicMs)
        gap = false
        return valid
    }

    @Synchronized
    fun reset() {
        opticalMs = null
        ecgMs = null
        opticalStamp = null
        ecgStamp = null
        lastClockMs = null
        gap = false
    }

    private fun advanceClock(now: Long): Boolean {
        val previous = lastClockMs
        if (now < 0L || (previous != null && now < previous)) {
            // Never pair a packet from the old clock origin with a new one.
            reset()
            gap = true
            if (now < 0L) return false
        }
        lastClockMs = now
        return true
    }

    private fun fresh(last: Long?, now: Long): Boolean =
        last != null && now - last in 0L..MAX_GAP_MS
}
