package com.leejang.sleeptandard.Potch

import com.leejang.sleeptandard.Potch.PotchNotificationSetup.Stage
import com.leejang.sleeptandard.Potch.PotchNotificationSetup.WriteAction
import org.junit.Assert.*
import org.junit.Test

class PotchNotificationSetupTest {
    @Test
    fun discoveryDuringPairingWaitsAndBondCompletionStartsExactlyOneWrite() {
        val setup = PotchNotificationSetup()
        assertEquals(WriteAction.NONE, setup.nextWrite(isBonding = true))
        assertTrue(setup.startDiscovery())
        assertFalse(setup.startDiscovery())
        assertTrue(setup.characteristicDiscovered())
        assertFalse(setup.characteristicDiscovered())

        assertEquals(WriteAction.WAIT_FOR_BOND, setup.nextWrite(isBonding = true))
        assertEquals(Stage.WAITING_FOR_BOND, setup.stage)
        assertEquals(WriteAction.NONE, setup.nextWrite(isBonding = true))

        assertEquals(WriteAction.WRITE, setup.nextWrite(isBonding = false))
        assertEquals(WriteAction.NONE, setup.nextWrite(isBonding = false))
        assertTrue(setup.subscribed())
        assertEquals(Stage.READY, setup.stage)
        assertFalse(setup.subscribed())
    }

    @Test
    fun pairingCompletedBeforeDiscoveryStillSubscribes() {
        val setup = PotchNotificationSetup()
        assertTrue(setup.startDiscovery())
        assertEquals(WriteAction.NONE, setup.nextWrite(isBonding = false))
        assertTrue(setup.characteristicDiscovered())
        assertEquals(WriteAction.WRITE, setup.nextWrite(isBonding = false))
        assertTrue(setup.subscribed())
    }

    @Test
    fun failedWriteCanRetryAfterPairingButAttemptsAreBounded() {
        val setup = PotchNotificationSetup()
        assertTrue(setup.startDiscovery())
        assertTrue(setup.characteristicDiscovered())
        assertEquals(WriteAction.WRITE, setup.nextWrite(isBonding = false))
        assertTrue(setup.queueRetry())
        assertEquals(WriteAction.NONE, setup.nextWrite(isBonding = false))

        setup.resumeRetry()
        assertEquals(WriteAction.WAIT_FOR_BOND, setup.nextWrite(isBonding = true))
        assertEquals(WriteAction.WRITE, setup.nextWrite(isBonding = false))
        assertTrue(setup.queueRetry())

        setup.resumeRetry()
        assertEquals(WriteAction.WRITE, setup.nextWrite(isBonding = false))
        assertFalse(setup.queueRetry())
    }
}
