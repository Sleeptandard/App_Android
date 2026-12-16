package com.leejang.sleeptandard.Potch

/** File lifetime is independent of BLE connectivity and the wake window. */
enum class AlarmLogPhase { SCHEDULED, RINGING, AFTER_CANCEL, POST_ALARM, CLOSED }

data class AlarmLogSession(
    val id: String,
    val alarmId: Int,
    val targetTimeMillis: Long,
    val startedAtMillis: Long,
    val phase: AlarmLogPhase = AlarmLogPhase.SCHEDULED,
    val rawStopAtMillis: Long = 0L,
    val stabilityStopAtMillis: Long = 0L,
    val alarmSetAtMillis: Long = startedAtMillis,
    val revision: Long = 0L,
    val serverSessionId: String? = id,
    val recordingProcess: String? = null
) {
    val usesBundle: Boolean get() = recordingProcess != null
    val isAdditionalSensing: Boolean
        get() = phase == AlarmLogPhase.AFTER_CANCEL || phase == AlarmLogPhase.POST_ALARM

    fun recordsRaw(nowMillis: Long): Boolean = nowMillis >= startedAtMillis && phase != AlarmLogPhase.CLOSED &&
        (!isAdditionalSensing || nowMillis < rawStopAtMillis)

    val recordsStability: Boolean
        get() = phase == AlarmLogPhase.SCHEDULED || phase == AlarmLogPhase.RINGING ||
            phase == AlarmLogPhase.AFTER_CANCEL

    fun dismiss(now: Long, connected: Boolean = true): AlarmLogSession = when {
        phase != AlarmLogPhase.RINGING -> this
        !connected -> close(now)
        else -> copy(
            phase = AlarmLogPhase.POST_ALARM, rawStopAtMillis = now + POST_ALARM_MILLIS,
            stabilityStopAtMillis = now, revision = revision + 1
        )
    }

    fun close(now: Long) = copy(
        phase = AlarmLogPhase.CLOSED,
        rawStopAtMillis = if (isAdditionalSensing) minOf(now, rawStopAtMillis) else now,
        stabilityStopAtMillis = stabilityStopAtMillis.takeIf { it > 0L }
            ?: if (isAdditionalSensing) minOf(now, rawStopAtMillis) else now
    )

    companion object {
        const val POST_ALARM_MILLIS = 60_000L
    }
}

object AlarmLogSessionPolicy {
    internal fun canRecover(
        session: AlarmLogSession,
        now: Long,
        scheduledTarget: Long?,
        ringing: Boolean
    ): Boolean = session.recordsRaw(now) && when (session.phase) {
        AlarmLogPhase.SCHEDULED -> session.targetTimeMillis == scheduledTarget && now < session.targetTimeMillis
        AlarmLogPhase.RINGING -> ringing
        else -> false
    }

    fun schedule(
        sessions: List<AlarmLogSession>, alarmId: Int, target: Long, now: Long, newId: String,
        connected: Boolean = false,
        recordingProcess: String? = null
    ): List<AlarmLogSession> {
        val previous = sessions.lastOrNull {
            it.phase == AlarmLogPhase.SCHEDULED ||
                (connected && it.phase == AlarmLogPhase.AFTER_CANCEL && it.recordsRaw(now))
        }
        val updated = sessions.map {
            when {
                it.id == previous?.id -> it.copy(
                    alarmId = alarmId, targetTimeMillis = target, phase = AlarmLogPhase.SCHEDULED,
                    rawStopAtMillis = 0L, stabilityStopAtMillis = 0L, revision = it.revision + 1
                )
                it.isAdditionalSensing || it.phase == AlarmLogPhase.RINGING -> it.close(now)
                else -> it
            }
        }
        return if (previous != null) updated else
            updated + AlarmLogSession(newId, alarmId, target, now, serverSessionId = null, recordingProcess = recordingProcess)
    }

    fun cancel(sessions: List<AlarmLogSession>, target: Long, now: Long, connected: Boolean = false) = sessions.map {
        if (it.phase == AlarmLogPhase.SCHEDULED && it.targetTimeMillis == target) {
            if (connected) it.copy(
                phase = AlarmLogPhase.AFTER_CANCEL, rawStopAtMillis = now + AlarmLogSession.POST_ALARM_MILLIS,
                revision = it.revision + 1
            ) else it.close(now)
        } else it
    }

    fun ring(sessions: List<AlarmLogSession>, alarmId: Int, target: Long) = sessions.map {
        if (it.phase == AlarmLogPhase.SCHEDULED && it.alarmId == alarmId &&
            (target == it.targetTimeMillis || target == 0L)) it.copy(phase = AlarmLogPhase.RINGING) else it
    }

    fun dismiss(sessions: List<AlarmLogSession>, id: String, now: Long, connected: Boolean = true) = sessions.map {
        if (it.id == id) it.dismiss(now, connected) else it
    }

    fun finishAdditional(sessions: List<AlarmLogSession>, id: String, revision: Long, now: Long, immediate: Boolean) =
        sessions.map {
            if (it.id == id && it.revision == revision && it.isAdditionalSensing &&
                (immediate || now >= it.rawStopAtMillis)) it.close(now) else it
        }
}
