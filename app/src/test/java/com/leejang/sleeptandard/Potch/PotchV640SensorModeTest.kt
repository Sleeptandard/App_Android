package com.leejang.sleeptandard.Potch

import com.leejang.sleeptandard.Potch.PotchV640SensorMode.ACTIVE
import com.leejang.sleeptandard.Potch.PotchV640SensorMode.READY_IDLE
import com.leejang.sleeptandard.Potch.PotchV640SensorMode.READY_STREAMING
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PotchV640SensorModeTest {
    @Test
    fun leavingReadyScreenStopsStreamingAndReturningStartsIt() {
        val backgroundOrOtherScreen = PotchV640SensorMode.target(allowReadyStreaming = false, measuringSleep = false)
        val homeOrPotch = PotchV640SensorMode.target(allowReadyStreaming = true, measuringSleep = false)
        val stop = requireNotNull(READY_STREAMING.transitionTo(backgroundOrOtherScreen))

        assertEquals(0x12, stop.opcode.toInt())
        assertTrue(stop.preferResponse)
        assertEquals(READY_IDLE, stop.resultingMode)
        assertNull(stop.resultingMode.transitionTo(backgroundOrOtherScreen))
        assertEquals(0x11, stop.resultingMode.transitionTo(homeOrPotch)?.opcode?.toInt())
    }

    @Test
    fun sleepMeasurementTakesPriorityOverForegroundScreen() {
        for (allowReadyStreaming in listOf(false, true)) {
            val target = PotchV640SensorMode.target(allowReadyStreaming, measuringSleep = true)
            assertEquals(ACTIVE, target)
            assertEquals(0x20, READY_IDLE.transitionTo(target)?.opcode?.toInt())
            assertEquals(0x20, READY_STREAMING.transitionTo(target)?.opcode?.toInt())
            assertNull(ACTIVE.transitionTo(target))
        }
    }

    @Test
    fun endingSleepStopsActiveBeforeEvaluatingReadyStreaming() {
        val stop = requireNotNull(ACTIVE.transitionTo(READY_STREAMING))

        assertEquals(0x21, stop.opcode.toInt())
        assertTrue(stop.preferResponse)
        assertEquals(READY_IDLE, stop.resultingMode)
        assertEquals(stop, ACTIVE.transitionTo(READY_IDLE))
        assertEquals(0x11, stop.resultingMode.transitionTo(READY_STREAMING)?.opcode?.toInt())
    }
}
