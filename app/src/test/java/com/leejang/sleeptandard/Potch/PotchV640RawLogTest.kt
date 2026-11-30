package com.leejang.sleeptandard.Potch

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PotchV640RawLogTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun taggedFileMatchesV640ByteLayoutAndLegacyUploadContractRejectsIt() {
        val file = folder.newFile("potch640_raw_20261130_224200_000_test.bin")
        val ppg = packet(0x5A, 190)
        val ecg = packet(0x6E, 163)
        val timestamp = 0x0102030405060708L
        PotchV640RawLog.prepareForAppend(file)
        file.appendBytes(requireNotNull(PotchV640RawLog.encodeRecord(timestamp, ppg)))
        file.appendBytes(requireNotNull(PotchV640RawLog.encodeRecord(timestamp + 1, ecg)))
        val data = file.readBytes()
        assertEquals(381, data.size)
        assertArrayEquals(byteArrayOf(0x50, 0x36, 0x34, 0x30, 1, 0, 0, 0), data.copyOfRange(0, 8))
        assertArrayEquals(byteArrayOf(8, 7, 6, 5, 4, 3, 2, 1, 0xBE.toByte(), 0), data.copyOfRange(8, 18))
        assertArrayEquals(ppg, data.copyOfRange(18, 208))
        val second = ByteBuffer.wrap(data, 208, 10).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(timestamp + 1, second.long)
        assertEquals(163, second.short.toInt())
        assertArrayEquals(ecg, data.copyOfRange(218, 381))
        assertNotNull(com.leejang.sleeptandard.backend.PotchRawFileContract.validationError(file))
    }

    @Test fun readyPacketsAndMismatchedLengthsAreExcluded() {
        assertNull(PotchV640RawLog.encodeRecord(0, packet(0x5B, 54)))
        assertNull(PotchV640RawLog.encodeRecord(0, packet(0x5D, 66)))
        assertNull(PotchV640RawLog.encodeRecord(0, packet(0x6F, 163)))
        assertNull(PotchV640RawLog.encodeRecord(0, packet(0x5A, 163)))
        assertNull(PotchV640RawLog.encodeRecord(0, packet(0x6E, 190)))
        assertNull(PotchV640RawLog.encodeRecord(0, packet(0x5C, 190)))
    }

    @Test fun recoveryRetainsCompleteRecordsAndRepairsIncompleteWrites() {
        val file = folder.newFile("recovery.bin")
        file.writeBytes(byteArrayOf(0x50, 0x36, 0x34))
        PotchV640RawLog.prepareForAppend(file)
        assertEquals(8L, file.length())
        val ppg = requireNotNull(PotchV640RawLog.encodeRecord(1, packet(0x5A, 190)))
        val ecg = requireNotNull(PotchV640RawLog.encodeRecord(2, packet(0x6E, 163)))
        val gyroPacket = packet(0x5C, 238)
        val ppgWithGyro = requireNotNull(PotchV640RawLog.encodeRecord(3, gyroPacket))
        val record = ByteBuffer.wrap(ppgWithGyro).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(3L, record.long)
        assertEquals(238, record.short.toInt())
        assertArrayEquals(gyroPacket, ByteArray(238).also(record::get))
        file.appendBytes(ppg)
        file.appendBytes(ecg)
        file.appendBytes(ppgWithGyro)
        val complete = file.readBytes()
        for (truncatedSize in listOf(5, 9, 10, 100, 247)) {
            file.appendBytes(ppgWithGyro.copyOf(truncatedSize))
            PotchV640RawLog.prepareForAppend(file)
            assertArrayEquals(complete, file.readBytes())
        }
    }

    @Test fun recoveryLeavesUnsupportedHeadersIntact() {
        val file = folder.newFile("unknown.bin")
        val original = byteArrayOf(0x50, 0x36, 0x34, 0x30, 2, 0, 0, 0)
        file.writeBytes(original)
        assertThrows(IOException::class.java) { PotchV640RawLog.prepareForAppend(file) }
        assertArrayEquals(original, file.readBytes())
    }

    private fun packet(type: Int, size: Int): ByteArray = ByteArray(size) { it.toByte() }.apply {
        this[0] = 0xA5.toByte()
        this[1] = type.toByte()
    }
}
