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
        val ir: IntArray,
        val gyro: ShortArray = ShortArray(0)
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
        private const val ACTIVE_OPTICAL_SIZE = 190
        private const val ACTIVE_ELECTRICAL_SIZE = 163
        internal const val MAX_ACTIVE_PACKET_SIZE = 238
        const val MIN_ACTIVE_MTU = ACTIVE_OPTICAL_SIZE + 3
        const val IMU_SAMPLE_BYTES = 6
        const val IMU_LSB_PER_G = 1024.0

        internal fun matchesDeviceName(name: String?): Boolean =
            name?.startsWith("Potch Dev", ignoreCase = true) == true ||
                name?.startsWith("Potch640", ignoreCase = true) == true

        fun expectedSize(data: ByteArray): Int? {
            if (data.size < 2 || data[0].toInt() and 0xFF != 0xA5) return null
            return when (data[1].toInt() and 0xFF) {
                0x5A -> ACTIVE_OPTICAL_SIZE
                0x5B -> 54
                0x5C -> MAX_ACTIVE_PACKET_SIZE
                0x5D -> 66
                0x6E, 0x6F -> ACTIVE_ELECTRICAL_SIZE
                else -> null
            }
        }

        internal fun isActivePacketSize(size: Int): Boolean =
            size == ACTIVE_OPTICAL_SIZE || size == ACTIVE_ELECTRICAL_SIZE || size == MAX_ACTIVE_PACKET_SIZE

        internal fun isActivePacket(data: ByteArray, length: Int = data.size): Boolean =
            isActivePacketSize(length) && expectedSize(data) == length && isActiveType(data[1].toInt() and 0xFF)

        private fun isActiveType(type: Int): Boolean = type == 0x5A || type == 0x5C || type == 0x6E

        /** Call after validating the packet size and CRC. */
        fun decode(data: ByteArray): PotchV640Packet {
            val sequence = readU16(data, 2)
            val type = data[1].toInt() and 0xFF
            if (type == 0x6E || type == 0x6F) {
                return Electrical(
                    sequence, readU32(data, 4), isActiveType(type), readU24BE(data, 8),
                    IntArray(25) { readS24BE(data, 14 + it * 6) },
                    IntArray(25) { readS24BE(data, 11 + it * 6) }
                )
            }

            val active = isActiveType(type)
            val battery = readU16(data, if (active) 8 else 4)
            val imuStart = if (active) 12 else 8
            val ppgStart = if (active) 60 else 20
            val count = if (active) 16 else 4
            val ppgEnd = ppgStart + count * 8
            val ppg = data.copyOfRange(ppgStart, ppgEnd)
            // Gyro follows the fixed-width PPG samples and precedes the CRC.
            val gyro = ShortArray((data.size - 2 - ppgEnd) / 2) { index ->
                readU16(data, ppgEnd + index * 2).toShort()
            }
            return Optical(
                sequence, if (active) readU32(data, 4) else null,
                battery and 0x8000 != 0, battery and 0x0FFF,
                data.copyOfRange(imuStart, ppgStart), ppg,
                IntArray(count) { ppgChannel(ppg, it * 8, 0) },
                IntArray(count) { ppgChannel(ppg, it * 8, 19) },
                IntArray(count) { ppgChannel(ppg, it * 8, 38) },
                gyro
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
