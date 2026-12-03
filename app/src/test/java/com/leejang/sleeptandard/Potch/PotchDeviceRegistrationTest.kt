package com.leejang.sleeptandard.Potch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PotchDeviceRegistrationTest {
    private val awaiting = PotchDeviceRegistration("device", PotchRegistrationStage.AwaitingApproval, "current")

    @Test fun onlyTheFirstApprovalResultCanStartTheConnection() {
        val completed = requireNotNull(awaiting.complete("current", companionAvailable = true))
        assertEquals(PotchRegistrationStage.Connect(true), completed.stage)
        assertNull(completed.complete("current", companionAvailable = false))
    }

    @Test fun aLateResultCannotCompleteANewRegistration() {
        assertNull(awaiting.complete("previous", companionAvailable = true))
    }

    @Test fun aCancelledApprovalCanContinueWithBluetoothOnly() {
        val completed = requireNotNull(awaiting.complete("current", companionAvailable = false))
        assertEquals(PotchRegistrationStage.Connect(false), completed.stage)
    }
}
