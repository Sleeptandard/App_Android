package com.leejang.sleeptandard.Potch.aic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AicReceptionTest {
    private val reception = AicReception()

    private fun both(t: Long) {
        reception.record(0x5A, t)
        reception.record(0x6E, t)
    }

    // The upstream processor owns CRC validation. Only header fields matter here.
    private fun packet(type: Int, sequence: Int, mcuMs: Long): ByteArray {
        val size = when (type) {
            0x5A -> 190
            0x5B -> 54
            0x5C -> 238
            0x5D -> 66
            else -> 163
        }
        return ByteArray(size).apply {
            this[0] = 0xA5.toByte()
            this[1] = type.toByte()
            this[2] = sequence.toByte()
            this[3] = (sequence ushr 8).toByte()
            for (i in 0..3) this[4 + i] = (mcuMs ushr (8 * i)).toByte()
        }
    }

    @Test
    fun onlyWellFormedActiveHeadersCount() {
        for (type in listOf(0x5B, 0x5D, 0x6F, 0xFF)) {
            reception.recordPacket(packet(type, 1, 100), 0)
        }
        reception.recordPacket(byteArrayOf(), 1)
        reception.recordPacket(packet(0x5A, 1, 100).copyOf(8), 1)
        reception.recordPacket(packet(0x5C, 1, 100).apply { this[0] = 0 }, 1)
        reception.recordPacket(packet(0x6E, 1, 100), 2)
        assertFalse(reception.consume(2))
        reception.recordPacket(packet(0x5C, 1, 100), 3)
        assertTrue(reception.consume(3))
        reception.reset()
        reception.recordPacket(packet(0x5A, 1, 100), 4)
        reception.recordPacket(packet(0x6F, 1, 100), 4)
        assertFalse(reception.consume(4))
    }

    @Test
    fun retriesCannotRefreshEitherStreamEvenAcrossOpticalTypes() {
        for (retry in listOf(0x5C, 0x6E)) {
            reception.reset()
            reception.recordPacket(packet(0x5A, 1, 100), 0)
            reception.recordPacket(packet(0x6E, 1, 100), 0)
            assertTrue(reception.consume(0))
            val live = if (retry == 0x5C) 0x6E else 0x5A
            reception.recordPacket(packet(live, 2, 200), 1_700)
            reception.recordPacket(packet(retry, 1, 100), 1_900)
            assertTrue(reception.consume(2_000))
            assertFalse(reception.consume(2_001))
            reception.recordPacket(packet(retry, 2, 200), 2_100)
            assertFalse(reception.consume(2_100))
            assertTrue(reception.consume(2_101))
        }
    }

    @Test
    fun changedSequenceOrTimestampIsNewAndInputBufferIsNotRetained() {
        val reusable = packet(0x6E, 1, 10)
        reception.recordPacket(reusable, 0)
        reception.recordPacket(packet(0x5A, 1, 0xFFFAL), 0)
        packet(0x6E, 257, 10).copyInto(reusable)
        reception.recordPacket(reusable, 1_500)
        reception.recordPacket(packet(0x5A, 1, 0x1000AL), 1_500)
        assertTrue(reception.consume(2_001))
    }

    @Test
    fun rollbackAndResetForgetPacketIdentities() {
        fun send(t: Long) {
            reception.recordPacket(packet(0x6E, 17, 21), t)
            reception.recordPacket(packet(0x5A, 17, 21), t)
        }
        send(8_000)
        assertTrue(reception.consume(8_000))
        send(1)
        assertFalse(reception.consume(1))
        assertTrue(reception.consume(2))
        reception.reset()
        send(3)
        assertTrue(reception.consume(3))
        assertFalse(reception.consume(0))
        send(1)
        assertTrue(reception.consume(1))
    }

    @Test
    fun mcuAndSequenceWrapAreForwardButMcuRollbackBreaksContinuity() {
        val types = listOf(0x6E, 0x5C)
        for (type in types) {
            reception.recordPacket(packet(type, 0xFFFF, 0xFFFF_FFF0L), 100)
        }
        for (type in types) {
            reception.recordPacket(packet(type, 0, 84), 200)
        }
        assertTrue(reception.consume(200))
        reception.recordPacket(packet(0x6E, 1, 70), 300)
        assertFalse(reception.consume(300))
        reception.recordPacket(packet(0x6E, 2, 170), 400)
        assertTrue(reception.consume(400))
    }

    @Test
    fun mcuGapCheckIsIndependentOfNormalReceiptTimesOnBothStreams() {
        for (type in listOf(0x5A, 0x5C, 0x6E)) {
            for (delta in listOf(-1L, 0L, 1_999L, 2_000L, 2_001L)) {
                reception.reset()
                val other = if (type == 0x6E) 0x5A else 0x6E
                reception.recordPacket(packet(other, 1, 10_000), 100)
                reception.recordPacket(packet(type, 1, 10_000), 100)
                assertTrue(reception.consume(100))
                reception.recordPacket(packet(type, 2, 10_000 + delta), 200)
                // Even a good follow-up packet cannot erase a gap before the next tick.
                reception.recordPacket(packet(type, 3, 10_100 + delta), 300)
                if (delta in 0L..2_000L) {
                    assertTrue(reception.consume(300))
                } else {
                    assertFalse(reception.consume(300))
                }
                assertTrue(reception.consume(400))
            }
        }
    }

    @Test
    fun mcuWrapStillEnforcesTheTwoSecondLimit() {
        for (delta in listOf(2_000L, 2_001L)) {
            reception.reset()
            reception.recordPacket(packet(0x6E, 5, 0xFFFF_FFF0L), 100)
            reception.recordPacket(packet(0x5A, 5, 0xFFFF_FFF0L), 100)
            reception.recordPacket(packet(0x5C, 6, delta - 16), 200)
            if (delta == 2_000L) assertTrue(reception.consume(200))
            else assertFalse(reception.consume(200))
        }
    }

    @Test
    fun requiresBothActiveStreams() {
        assertFalse(reception.consume(0))
        reception.record(0x5A, 10)
        reception.record(0x5C, 11)
        reception.record(0x6F, 12)
        reception.record(0xFF, 13)
        assertFalse(reception.consume(13))
        reception.record(0x6E, 14)
        assertTrue(reception.consume(15))
        reception.reset()
        reception.record(0x6E, 20)
        assertFalse(reception.consume(20))
        reception.record(0x5C, 21)
        assertTrue(reception.consume(21))
    }

    @Test
    fun twoSecondsIsInclusiveForAgeAndPacketSpacing() {
        both(0)
        assertTrue(reception.consume(2_000))
        reception.record(0x5C, 2_000)
        reception.record(0x6E, 2_000)
        assertTrue(reception.consume(4_000))
        assertFalse(reception.consume(4_001))
        assertFalse(reception.consume(4_002))
    }

    @Test
    fun eitherStreamCanStallAndRecoveryIsReportedOnce() {
        for (stalled in listOf(0x5A, 0x6E)) {
            reception.reset()
            both(0)
            assertTrue(reception.consume(0))
            val live = if (stalled == 0x5A) 0x6E else 0x5C
            reception.record(live, 1_500)
            assertFalse(reception.consume(2_001))
            reception.record(stalled, 2_100)
            reception.record(live, 2_200)
            assertFalse(reception.consume(2_200))
            assertTrue(reception.consume(3_200))
        }
    }

    @Test
    fun resumedPacketsBeforeTickCannotHideAnOpticalGap() {
        both(0)
        assertTrue(reception.consume(1_600))
        reception.record(0x6E, 1_900)
        reception.record(0x5C, 2_001)
        both(2_100)
        both(2_300)
        assertFalse(reception.consume(2_500))
        assertTrue(reception.consume(3_500))
    }

    @Test
    fun resumedPacketsBeforeTickCannotHideAnEcgGap() {
        both(0)
        reception.record(0x5C, 1_850)
        assertTrue(reception.consume(1_900))
        reception.record(0x6E, 2_001)
        reception.record(0x6E, 2_020)
        assertFalse(reception.consume(2_100))
        assertTrue(reception.consume(3_100))
    }

    @Test
    fun packetClockRollbackInvalidatesBothStreamsWithoutFreezingNewClock() {
        both(40_000)
        assertTrue(reception.consume(40_010))
        reception.record(0x6E, 10)
        assertFalse(reception.consume(15))
        assertFalse(reception.consume(20))
        reception.record(0x5C, 30)
        assertTrue(reception.consume(30))
        both(25)
        assertFalse(reception.consume(26))
        assertTrue(reception.consume(27))
    }

    @Test
    fun tickRollbackAndInvalidReceiptRequireNewSamples() {
        both(200)
        assertTrue(reception.consume(300))
        assertFalse(reception.consume(290))
        assertFalse(reception.consume(301))
        both(310)
        assertTrue(reception.consume(320))
        reception.record(0x6E, -1)
        assertFalse(reception.consume(330))
        reception.record(0x5A, 340)
        assertFalse(reception.consume(340))
        reception.record(0x6E, 350)
        assertTrue(reception.consume(350))
    }

    @Test
    fun resetClearsUnconsumedGapAndOldTimes() {
        both(10_000)
        both(13_000)
        reception.reset()
        assertFalse(reception.consume(0))
        both(1)
        assertTrue(reception.consume(1))
        both(3_001)
        reception.reset()
        both(0)
        assertTrue(reception.consume(0))
    }
}
