package com.leejang.sleeptandard.Potch

/** Tracks one MTU, service discovery and CCCD setup sequence for a single GATT link. */
internal class PotchNotificationSetup {
    enum class Stage {
        MTU,
        DISCOVERING,
        PENDING,
        WAITING_FOR_BOND,
        WRITING,
        RETRY_PENDING,
        READY
    }

    enum class WriteAction { NONE, WAIT_FOR_BOND, WRITE }

    var stage = Stage.MTU
        private set
    private var writeAttempts = 0

    fun startDiscovery(): Boolean {
        if (stage != Stage.MTU) return false
        stage = Stage.DISCOVERING
        return true
    }

    fun characteristicDiscovered(): Boolean {
        if (stage != Stage.DISCOVERING) return false
        stage = Stage.PENDING
        return true
    }

    fun nextWrite(isBonding: Boolean): WriteAction {
        if (stage != Stage.PENDING && stage != Stage.WAITING_FOR_BOND) return WriteAction.NONE
        if (isBonding) {
            if (stage == Stage.WAITING_FOR_BOND) return WriteAction.NONE
            stage = Stage.WAITING_FOR_BOND
            return WriteAction.WAIT_FOR_BOND
        }
        writeAttempts++
        stage = Stage.WRITING
        return WriteAction.WRITE
    }

    fun queueRetry(): Boolean {
        if (stage != Stage.WRITING || writeAttempts >= MAX_WRITE_ATTEMPTS) return false
        stage = Stage.RETRY_PENDING
        return true
    }

    fun resumeRetry() {
        if (stage == Stage.RETRY_PENDING) stage = Stage.PENDING
    }

    fun subscribed(): Boolean {
        if (stage != Stage.WRITING) return false
        stage = Stage.READY
        return true
    }

    companion object {
        private const val MAX_WRITE_ATTEMPTS = 3
    }
}
