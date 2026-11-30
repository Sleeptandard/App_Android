package com.leejang.sleeptandard.Potch

/** Potch 6.4.0 wire format. The ECG and optical streams have separate sequence counters. */
sealed interface PotchV640Packet {
    val sequence: Int
    val timestamp: Long?
    val active: Boolean

    data class Optical(
        override val sequence: Int,
        override val timestamp: Long?,
        val isCharging: Boolean,
        val batteryAdc: Int,
        val imu: ByteArray,
        val ppg: ByteArray,
        val green: IntArray,
        val red: IntArray,
        val ir: IntArray
    ) : PotchV640Packet {
        override val active: Boolean get() = timestamp != null
    }

    data class Electrical(
        override val sequence: Int,
        override val timestamp: Long,
        override val active: Boolean,
        val status: Int,
        val ecg: IntArray,
        val respiration: IntArray
    ) : PotchV640Packet {
        val rldOff: Boolean get() = status and (1 shl 19) != 0
        val raOff: Boolean get() = status and (1 shl 18) != 0
        val laOff: Boolean get() = status and (1 shl 17) != 0
        val leadOff: Boolean get() = rldOff || raOff || laOff
    }

    companion object {
        const val MIN_ACTIVE_MTU = 193
        const val IMU_LSB_PER_G = 1024.0

        internal fun matchesDeviceName(name: String?): Boolean =
            name?.startsWith("Potch Dev", ignoreCase = true) == true ||
                name?.startsWith("Potch640", ignoreCase = true) == true

        fun expectedSize(data: ByteArray): Int? {
            if (data.size < 2 || data[0].toInt() and 0xFF != 0xA5) return null
            return when (data[1].toInt() and 0xFF) {
                0x5A -> 190
                0x5B -> 54
                0x6E, 0x6F -> 163
                else -> null
            }
        }

        /** Call after validating the packet size and CRC. */
        fun decode(data: ByteArray): PotchV640Packet {
            val sequence = readU16(data, 2)
            val type = data[1].toInt() and 0xFF
            if (type == 0x6E || type == 0x6F) {
                return Electrical(
                    sequence, readU32(data, 4), type == 0x6E, readU24BE(data, 8),
                    IntArray(25) { readS24BE(data, 14 + it * 6) },
                    IntArray(25) { readS24BE(data, 11 + it * 6) }
                )
            }

            val active = type == 0x5A
            val battery = readU16(data, if (active) 8 else 4)
            val imuStart = if (active) 12 else 8
            val ppgStart = if (active) 60 else 20
            val ppg = data.copyOfRange(ppgStart, data.size - 2)
            val count = ppg.size / 8
            return Optical(
                sequence, if (active) readU32(data, 4) else null,
                battery and 0x8000 != 0, battery and 0x0FFF,
                data.copyOfRange(imuStart, ppgStart), ppg,
                IntArray(count) { ppgChannel(ppg, it * 8, 0) },
                IntArray(count) { ppgChannel(ppg, it * 8, 19) },
                IntArray(count) { ppgChannel(ppg, it * 8, 38) }
            )
        }

        private fun ppgChannel(data: ByteArray, sampleOffset: Int, bitOffset: Int): Int {
            var packed = 0L
            for (i in 0 until 8) {
                packed = packed or ((data[sampleOffset + i].toLong() and 0xFF) shl (8 * i))
            }
            return ((packed ushr bitOffset) and 0x7FFFF).toInt()
        }

        fun readU16(data: ByteArray, offset: Int): Int =
            (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)

        private fun readU32(data: ByteArray, offset: Int): Long =
            readU16(data, offset).toLong() or (readU16(data, offset + 2).toLong() shl 16)

        private fun readU24BE(data: ByteArray, offset: Int): Int =
            ((data[offset].toInt() and 0xFF) shl 16) or
                ((data[offset + 1].toInt() and 0xFF) shl 8) or (data[offset + 2].toInt() and 0xFF)

        private fun readS24BE(data: ByteArray, offset: Int): Int =
            (readU24BE(data, offset) shl 8) shr 8
    }
}
