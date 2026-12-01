package com.leejang.sleeptandard.Potch

import org.junit.Assert.assertEquals
import org.junit.Test

class PotchUnpairWriteTest {
    @Test
    fun writeErrorFollowedByDisconnectCanBeAnUnpair() {
        val write = PotchUnpairWrite(withResponse = true)
        write.onWriteResult(success = false)

        assertEquals(PotchUnpairState.UNCONFIRMED, write.resultOnDisconnect)
    }

    @Test
    fun writeErrorWithoutDisconnectFailsOnTimeout() {
        val write = PotchUnpairWrite(withResponse = true)
        write.onWriteResult(success = false)

        assertEquals(PotchUnpairState.FAILED, write.resultOnTimeout)
    }

    @Test
    fun reliableWriteResponseConfirmsTheCommand() {
        val write = PotchUnpairWrite(withResponse = true)
        write.onWriteResult(success = true)

        assertEquals(PotchUnpairState.COMPLETE, write.resultOnDisconnect)
    }
}
