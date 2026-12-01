package com.leejang.sleeptandard.Potch

/** Tracks a factory unpair write after Android has accepted it for transmission. */
internal class PotchUnpairWrite(private val withResponse: Boolean) {
    private var acknowledged = false
    private var writeFailed = false

    fun onWriteResult(success: Boolean) {
        acknowledged = success && withResponse
        writeFailed = !success
    }

    // Potch can erase its bond and end the link before Android receives the write response.
    val resultOnDisconnect: PotchUnpairState
        get() = if (acknowledged) PotchUnpairState.COMPLETE else PotchUnpairState.UNCONFIRMED

    val resultOnTimeout: PotchUnpairState
        get() = if (writeFailed) PotchUnpairState.FAILED else resultOnDisconnect
}
