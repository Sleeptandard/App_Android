package com.leejang.sleeptandard.Potch

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class PotchV640ProcessorTest {
    @Test
    fun readyAndActivePacketLayoutsKeepAllChannelsAndSignedSamples() {
        for (active in listOf(false, true)) {
            val ppg = PotchV640Packet.decode(opticalPacket(active, 65535, 0xFEDC_BA98L)) as PotchV640Packet.Optical
            assertEquals(active, ppg.active)
            assertEquals(if (active) 16 else 4, ppg.green.size)
            assertEquals(if (active) 48 else 12, ppg.imu.size)
            assertEquals(0x7FFFE, ppg.green.first())
            assertEquals(0x40123, ppg.red.first())
            assertEquals(0x725AB, ppg.ir.first())
            assertEquals(0xFFF, ppg.batteryAdc)
            assertTrue(ppg.isCharging)
            assertTrue(ppg.gyro.isEmpty())
            assertEquals(if (active) 0xFEDC_BA98L else null, ppg.timestamp)

            val electrical = ecgPacket(active, 60001, 0xFEDC_BA98L, status = 0xCA0000)
            put24be(electrical, 11, -8_388_608)
            put24be(electrical, 14, 8_388_607)
            put24be(electrical, 17, -1)
            finishCrc(electrical)
            val ecg = PotchV640Packet.decode(electrical) as PotchV640Packet.Electrical
            assertEquals(active, ecg.active)
            assertEquals(60001, ecg.sequence)
            assertEquals(0xFEDC_BA98L, ecg.timestamp)
            assertEquals(8_388_607, ecg.ecg[0])
            assertEquals(-8_388_608, ecg.respiration[0])
            assertEquals(-1, ecg.respiration[1])
            assertTrue(ecg.laOff)
            assertTrue(ecg.rldOff)
            assertFalse(ecg.raOff)
        }
    }

    @Test
    fun readyAndActiveGyroPacketsPublishBatteryPpgAndAccelerometerWithElectrodesOff() {
        for (active in listOf(false, true)) {
            val processor = PotchDataProcessor(elapsedRealtime = { 0L })
            val optical = opticalPacket(active, 12, 100L, withGyro = true)
            assertEquals(optical.size, PotchV640Packet.expectedSize(optical))
            processor.processIncomingData(ecgPacket(active, 73, 100L, status = 0xC40000))
            processor.processIncomingData(optical)
            processor.processV640Tick()

            val state = processor.state.value
            assertEquals(2, state.validMiniPackets)
            assertEquals(0, state.crcErrorCount)
            assertTrue(state.latestV640Ecg?.leadOff == true)
            val sensor = requireNotNull(state.lastParsedData)
            val opticalSamples = sensor.v640Optical.single()
            assertEquals(active, opticalSamples.active)
            assertEquals(if (active) 100L else null, opticalSamples.timestamp)
            assertTrue(sensor.batteryVoltage.isFinite())
            assertEquals(0xFFF, sensor.batteryRaw)
            assertTrue(opticalSamples.isCharging)
            val sampleCount = if (active) 16 else 4
            assertArrayEquals(IntArray(sampleCount) { 0x7FFFE }, opticalSamples.green)
            assertArrayEquals(IntArray(sampleCount) { 0x40123 }, opticalSamples.red)
            assertArrayEquals(IntArray(sampleCount) { 0x725AB }, opticalSamples.ir)
            val imuCount = if (active) 8 else 2
            assertEquals(imuCount * 6, sensor.imuData.size)
            assertArrayEquals(opticalSamples.imu, sensor.imuData)
            assertEquals(1024, PotchV640Packet.readU16(sensor.imuData, sensor.imuData.size - 2))
            assertEquals(imuCount * 3, opticalSamples.gyro.size)
            assertArrayEquals(shortArrayOf(-32768, 1234, -1), opticalSamples.gyro.copyOf(3))
        }
    }

    @Test
    fun assemblerKeepsIndependentSequencesAndCommonWrappedClock() {
        val assembler = V640ChunkAssembler()
        fun feed(packet: ByteArray) = assembler.append(PotchV640Packet.decode(packet), 0.0)
        assertNull(feed(opticalPacket(true, 100, 0xFFFF_FFE0L)))
        assertNull(feed(ecgPacket(true, 65535, 0xFFFF_FFE0L)))
        assertNull(feed(ecgPacket(true, 0, 68L)))
        assertNull(feed(ecgPacket(true, 0, 68L))) // duplicate notification
        assertNull(feed(opticalPacket(true, 101, 93L)))
        val first = requireNotNull(assembler.drain())
        assertEquals(50, first.ecg.size)
        assertEquals(32, first.green.size)
        assertEquals(0.100, first.ecgTimes[25], 1e-9)
        assertEquals(0.125, first.opticalTimes[16], 1e-9)
        assertFalse(first.ecgDiscontinuity)
        assertFalse(first.ppgDiscontinuity)

        assertEquals(1, feed(ecgPacket(true, 2, 268L))?.missing)
        assertNull(feed(opticalPacket(true, 102, 218L)))
        val second = requireNotNull(assembler.drain())
        assertTrue(second.ecgDiscontinuity)
        assertFalse(second.ppgDiscontinuity)
    }

    @Test
    fun readyNotificationsPublishSamplesWithoutSteppingDp() {
        val processor = PotchDataProcessor(elapsedRealtime = { 0L })
        processor.processIncomingData(opticalPacket(false, 12, 0L))
        processor.processIncomingData(ecgPacket(false, 73, 100L))
        processor.processV640Tick()

        val state = processor.state.value
        assertEquals(2, state.validMiniPackets)
        assertEquals(0x725AB, state.lastParsedData?.v640Optical?.single()?.ir?.first())
        assertEquals(73, state.latestV640Ecg?.sequence)
        assertNull(state.v640Frame)
    }

    @Test
    fun readyStreamingPublishesFiveLiveWaveformsAndClearsExpiredSamples() {
        var uptime = 0L
        val processor = PotchDataProcessor(elapsedRealtime = { uptime })
        for (second in 0 until 12) {
            uptime = second * 1_000L
            for (i in 0 until 32) {
                val seq = second * 32 + i
                processor.processIncomingData(opticalPacket(false, seq, seq * 1_000L / 32,
                    generateSignal = true))
            }
            for (i in 0 until 10) {
                val seq = second * 10 + i
                processor.processIncomingData(ecgPacket(false, seq, seq * 100L, generateSignal = true))
            }
            processor.processV640Tick()
        }

        val state = processor.state.value
        val waveforms = state.v640LiveWaveforms
        assertEquals(8 * V640LiveWaveforms.GREEN_RATE_HZ, waveforms.greenRaw.size)
        assertEquals(waveforms.greenRaw.size, waveforms.greenHeart.size)
        assertEquals(12 * V640LiveWaveforms.GREEN_RESPIRATION_RATE_HZ, waveforms.greenRespiration.size)
        assertEquals(8 * V640Waveforms.ECG_RATE_HZ, waveforms.electrical.ecg.size)
        assertEquals(12 * V640Waveforms.RESPIRATION_RATE_HZ, waveforms.electrical.respiration.size)
        for (samples in listOf(waveforms.greenHeart, waveforms.greenRespiration,
            waveforms.electrical.ecg, waveforms.electrical.respiration)) {
            assertTrue(samples.all { it.isFinite() } && samples.max() > samples.min())
        }
        assertNull(state.v640Frame)
        assertNull(state.arousalState.hrBpm)
        assertEquals(0, state.parsedSuperFrameCount)

        processor.processIncomingData(ecgPacket(false, 120, 12_000L, status = 0xC40000))
        processor.processV640Tick()
        assertTrue(processor.state.value.v640LiveWaveforms.leadOff)
        assertEquals(V640Waveforms(), processor.state.value.v640LiveWaveforms.electrical)
        assertEquals(waveforms.greenRaw, processor.state.value.v640LiveWaveforms.greenRaw)

        uptime += 3_000L
        processor.processV640Tick()
        assertEquals(V640LiveWaveforms(), processor.state.value.v640LiveWaveforms)
    }

    @Test
    fun saturatedImpedanceHidesTheRespirationTraceOnlyUntilSamplesRecover() {
        for (active in listOf(false, true)) {
            for (rail in listOf(-0x800000, 0x7FFFFF)) {
                var uptime = 0L
                val processor = PotchDataProcessor(elapsedRealtime = { uptime })
                for (seq in 0 until 10) {
                    uptime = seq * 100L
                    val packet = ecgPacket(active, seq, uptime, generateSignal = true)
                    for (sample in 0 until 25) put24be(packet, 11 + 6 * sample, rail)
                    finishCrc(packet)
                    processor.processIncomingData(packet)
                }
                processor.processV640Tick()

                val saturated = processor.state.value.v640LiveWaveforms
                assertTrue(saturated.respirationSaturated)
                assertFalse(saturated.leadOff)
                assertTrue(saturated.electrical.ecg.isNotEmpty())
                assertTrue(saturated.electrical.respiration.isEmpty())

                for (seq in 10 until 20) {
                    uptime = seq * 100L
                    processor.processIncomingData(ecgPacket(active, seq, uptime, generateSignal = true))
                }
                processor.processV640Tick()
                val recovered = processor.state.value.v640LiveWaveforms
                assertFalse(recovered.respirationSaturated)
                assertTrue(recovered.electrical.respiration.isNotEmpty())
            }
        }
    }

    @Test
    fun activeDualStreamFeedsEcgHeartRateAndImpedanceRespirationToAndroidScoring() {
        var uptime = 0L
        val processor = PotchDataProcessor(elapsedRealtime = { uptime })
        for (second in 0 until 75) {
            for (i in 0 until 10) {
                val packetIndex = second * 10 + i
                uptime = packetIndex * 100L
                processor.processIncomingData(ecgPacket(true, packetIndex, uptime, generateSignal = true))
            }
            for (i in 0 until 8) {
                val packetIndex = second * 8 + i
                processor.processIncomingData(opticalPacket(true, packetIndex, packetIndex * 125L, generateSignal = true))
            }
            processor.processV640Tick()
        }
        val state = processor.state.value
        val frame = requireNotNull(state.v640Frame)
        assertEquals(75, state.parsedSuperFrameCount)
        assertEquals(0, state.missingSequenceErrors)
        assertEquals(1.0, frame.validMask, 0.0)
        assertEquals(1.0, frame.hrSource, 0.0)
        assertEquals(60.0, frame.hr10s, 0.4)
        assertEquals(15.0, frame.respRr60s, 0.4)
        assertTrue(frame.hrvRmssd30s.isFinite())
        assertTrue(frame.respRrvRmssd180s.isFinite())
        assertEquals(HeartRateSource.ECG, state.heartRateDiagnostics.source)
        assertEquals(60, state.arousalState.hrBpm)
        assertEquals(RrFusionSource.ECG_RESP, state.arousalState.rrFusionSource)
        assertEquals(RrvSource.ECG_RESP, state.arousalState.rrvSource)
        assertNull(state.arousalState.rrFromPpg)
        val waveforms = state.v640Waveforms
        assertEquals(2_000, waveforms.ecg.size)
        assertEquals(300, waveforms.respiration.size)
        assertTrue(waveforms.ecg.all { it.isFinite() } && waveforms.ecg.max() > waveforms.ecg.min())
        assertTrue(waveforms.respiration.all { it.isFinite() } && waveforms.respiration.max() > waveforms.respiration.min())
        assertEquals(waveforms, state.v640LiveWaveforms.electrical)
        assertTrue(state.v640LiveWaveforms.greenHeart.isNotEmpty())

        processor.processIncomingData(ecgPacket(true, 750, 75_000L, status = 0xC40000))
        processor.processV640Tick()
        assertEquals(1.0, processor.state.value.v640Frame?.leadOffFlag)
        assertFalse(processor.state.value.heartRateFresh)
        assertNull(processor.state.value.arousalState.rrFinal)
        assertNull(processor.state.value.arousalState.rrvRmssd)
        assertEquals(V640Waveforms(), processor.state.value.v640Waveforms)

        processor.processIncomingData(opticalPacket(false, 0, 0L))
        processor.processV640Tick()
        assertNull(processor.state.value.v640Frame)
        assertNull(processor.state.value.arousalState.hrBpm)
        assertEquals(1, processor.state.value.lastParsedData?.packetCount)
    }

    @Test
    fun opticalFallbackRemainsAvailableInDpDuringLeadOffWithoutFeedingAndroidArousal() {
        val processor = PotchDataProcessor(elapsedRealtime = { 0L })
        for (second in 0 until 15) {
            for (i in 0 until 10) {
                val seq = second * 10 + i
                processor.processIncomingData(ecgPacket(true, seq, seq * 100L, status = 0xC40000))
            }
            for (i in 0 until 8) {
                val seq = second * 8 + i
                processor.processIncomingData(opticalPacket(true, seq, seq * 125L, generateSignal = true))
            }
            processor.processV640Tick()
        }
        val state = processor.state.value
        val dp = requireNotNull(state.v640Frame)
        assertEquals(2.0, dp.hrSource, 0.0)
        assertTrue(dp.hr10s.isFinite())
        assertNull(state.arousalState.hrBpm)
        assertNull(state.arousalState.hrvRmssdMs)
        assertNull(state.arousalState.rrFinal)
        assertNull(state.arousalState.rrvRmssdMs)
    }

    private fun opticalPacket(
        active: Boolean,
        seq: Int,
        timestamp: Long,
        generateSignal: Boolean = false,
        withGyro: Boolean = false
    ): ByteArray {
        val baseSize = if (active) 190 else 54
        val gyroBytes = if (withGyro) (if (active) 48 else 12) else 0
        val data = ByteArray(baseSize + gyroBytes)
        data[0] = 0xA5.toByte()
        data[1] = ((if (active) 0x5A else 0x5B) + (if (withGyro) 2 else 0)).toByte()
        putLe(data, 2, seq.toLong(), 2)
        if (active) putLe(data, 4, timestamp, 4)
        putLe(data, if (active) 8 else 4, if (generateSignal) 0x0FFF else 0x8FFF, 2)
        val imu = if (active) 12 else 8
        val ppg = if (active) 60 else 20
        for (offset in imu until ppg step 6) putLe(data, offset + 4, 1024, 2)
        for (i in 0 until (baseSize - 2 - ppg) / 8) {
            val t = timestamp / 1000.0 + i / 128.0
            val green = if (generateSignal) (70_000 + 900 * sin(2 * PI * (t - 0.2))).roundToInt() else 0x7FFFE
            val packed = green.toLong() or (0x40123L shl 19) or (0x725ABL shl 38)
            putLe(data, ppg + i * 8, packed, 8)
        }
        for (offset in baseSize - 2 until data.size - 2 step 6) {
            putLe(data, offset, -32768, 2)
            putLe(data, offset + 2, 1234, 2)
            putLe(data, offset + 4, -1, 2)
        }
        finishCrc(data)
        return data
    }

    private fun ecgPacket(active: Boolean, seq: Int, timestamp: Long, status: Int = 0xC00000,
                          generateSignal: Boolean = false): ByteArray {
        val data = ByteArray(163)
        data[0] = 0xA5.toByte()
        data[1] = (if (active) 0x6E else 0x6F).toByte()
        putLe(data, 2, seq.toLong(), 2)
        putLe(data, 4, timestamp, 4)
        put24be(data, 8, status)
        if (generateSignal) {
            for (i in 0 until 25) {
                val t = timestamp / 1000.0 + i * 0.004
                val phase = (t % 1.0) - 0.35
                val qrs = (20_000 * exp(-(phase * phase) / (2 * 0.015 * 0.015))).roundToInt()
                put24be(data, 11 + 6 * i, (10_000 * sin(2 * PI * t / 4.0)).roundToInt())
                put24be(data, 14 + 6 * i, qrs)
            }
        }
        finishCrc(data)
        return data
    }

    private fun putLe(data: ByteArray, offset: Int, value: Long, bytes: Int) {
        repeat(bytes) { i -> data[offset + i] = (value ushr (8 * i)).toByte() }
    }

    private fun put24be(data: ByteArray, offset: Int, value: Int) {
        repeat(3) { i -> data[offset + i] = (value ushr (8 * (2 - i))).toByte() }
    }

    private fun finishCrc(data: ByteArray) {
        var crc = 0xFFFF
        for (i in 0 until data.size - 2) {
            for (bit in 7 downTo 0) {
                val feedback = (crc ushr 15) xor ((data[i].toInt() ushr bit) and 1)
                crc = ((crc shl 1) and 0xFFFF) xor (feedback * 0x1021)
            }
        }
        putLe(data, data.size - 2, crc.toLong(), 2)
    }
}
