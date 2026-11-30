package com.leejang.sleeptandard.Potch

import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Potch V640 tagged raw log v1, shared with the iOS raw log reader. */
internal object PotchV640RawLog {
    const val FILE_PREFIX = "potch640_raw"
    const val HEADER_SIZE = 8
    private const val RECORD_HEADER_SIZE = Long.SIZE_BYTES + Short.SIZE_BYTES
    private val header = byteArrayOf(0x50, 0x36, 0x34, 0x30, 1, 0, 0, 0)

    fun encodeRecord(phoneTimeMillis: Long, packet: ByteArray): ByteArray? {
        if (!isActivePacket(packet)) return null
        return ByteBuffer.allocate(RECORD_HEADER_SIZE + packet.size)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putLong(phoneTimeMillis)
            .putShort(packet.size.toShort())
            .put(packet)
            .array()
    }

    /** Restore the header after an interrupted first write, or remove just the incomplete final record. */
    fun prepareForAppend(file: File) {
        val length = file.length()
        if (length < HEADER_SIZE) {
            val prefix = if (file.exists()) file.readBytes() else ByteArray(0)
            if (!prefix.contentEquals(header.copyOf(prefix.size))) {
                throw IOException("Invalid P640 file header")
            }
            file.writeBytes(header)
            return
        }

        val completeEnd = DataInputStream(file.inputStream().buffered()).use { input ->
            val fileHeader = ByteArray(HEADER_SIZE).also(input::readFully)
            if (!fileHeader.contentEquals(header)) throw IOException("Unsupported P640 file header")

            var end = HEADER_SIZE.toLong()
            val payload = ByteArray(190)
            while (length - end >= RECORD_HEADER_SIZE) {
                input.readLong() // Timestamp has a fixed width and is kept verbatim.
                val size = input.readUnsignedByte() or (input.readUnsignedByte() shl 8)
                if (size != 190 && size != 163) throw IOException("Invalid P640 payload size: $size")
                val next = end + RECORD_HEADER_SIZE + size
                if (next > length) break
                input.readFully(payload, 0, size)
                if (!isActivePacket(payload, size)) throw IOException("Invalid P640 packet header at $end")
                end = next
            }
            end
        }
        if (completeEnd != length) RandomAccessFile(file, "rw").use { it.setLength(completeEnd) }
    }

    private fun isActivePacket(packet: ByteArray, length: Int = packet.size): Boolean {
        if (length < 2 || PotchV640Packet.expectedSize(packet) != length) return false
        return when (packet[1].toInt() and 0xFF) {
            0x5A, 0x6E -> true
            else -> false
        }
    }
}
