package com.leejang.sleeptandard.Potch

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Synchronous small metadata commits keep receiver/service races from reopening finished files. */
class AlarmLogSessionStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("alarm_log_sessions", Context.MODE_PRIVATE)

    fun load(): List<AlarmLogSession> = synchronized(lock) { read() }

    fun schedule(alarmId: Int, target: Long, now: Long, connected: Boolean): AlarmLogSession =
        update {
            AlarmLogSessionPolicy.schedule(it, alarmId, target, now, UUID.randomUUID().toString(), connected, processId)
        }
            .last { it.phase == AlarmLogPhase.SCHEDULED }

    internal fun discardInterruptedRecordings(): Boolean = synchronized(lock) {
        val saved = read(includeInterrupted = true)
        val current = saved.filter(::belongsToCurrentProcess)
        if (current == saved) return@synchronized false
        update { current }
        true
    }

    fun bindServerSession(id: String, serverSessionId: String) = update { sessions ->
        sessions.map {
            if (it.id == id && it.phase != AlarmLogPhase.CLOSED && it.serverSessionId == null) {
                it.copy(serverSessionId = serverSessionId)
            } else it
        }
    }

    fun cancel(target: Long, connected: Boolean = false): AlarmLogSession? = synchronized(lock) {
        val id = read().lastOrNull { it.phase == AlarmLogPhase.SCHEDULED && it.targetTimeMillis == target }?.id
            ?: return@synchronized null
        update { AlarmLogSessionPolicy.cancel(it, target, System.currentTimeMillis(), connected) }.find { it.id == id }
    }

    fun ring(alarmId: Int, target: Long): String? = synchronized(lock) {
        val sessions = update { AlarmLogSessionPolicy.ring(it, alarmId, target) }
        sessions.lastOrNull { it.alarmId == alarmId && it.phase == AlarmLogPhase.RINGING &&
            (target == 0L || it.targetTimeMillis == target) }?.id
    }

    fun dismiss(id: String, connected: Boolean): AlarmLogSession? =
        update { AlarmLogSessionPolicy.dismiss(it, id, System.currentTimeMillis(), connected) }.find { it.id == id }

    fun finishAdditional(id: String, revision: Long, immediate: Boolean = false): Boolean = synchronized(lock) {
        val before = read()
        val after = AlarmLogSessionPolicy.finishAdditional(before, id, revision, System.currentTimeMillis(), immediate)
        if (before == after) return@synchronized false
        update { after }
        true
    }

    fun removeFinished(ids: Set<String>) {
        if (ids.isNotEmpty()) update { sessions ->
            sessions.filterNot { it.id in ids && it.phase == AlarmLogPhase.CLOSED }
        }
    }

    private fun update(transform: (List<AlarmLogSession>) -> List<AlarmLogSession>): List<AlarmLogSession> =
        synchronized(lock) {
            val next = transform(read())
            val array = JSONArray()
            next.forEach {
                array.put(JSONObject().put("id", it.id).put("alarmId", it.alarmId)
                    .put("target", it.targetTimeMillis).put("started", it.startedAtMillis)
                    .put("phase", it.phase.name).put("rawStop", it.rawStopAtMillis)
                    .put("stabilityStop", it.stabilityStopAtMillis).put("alarmSetAt", it.alarmSetAtMillis)
                    .put("revision", it.revision).put("serverId", it.serverSessionId ?: JSONObject.NULL)
                    .put("recordingProcess", it.recordingProcess ?: JSONObject.NULL))
            }
            check(preferences.edit().putString("sessions", array.toString()).commit())
            next
        }

    private fun read(includeInterrupted: Boolean = false): List<AlarmLogSession> {
        val array = JSONArray(preferences.getString("sessions", "[]") ?: "[]")
        return (0 until array.length()).map { index ->
            val row = array.getJSONObject(index)
            val id = row.getString("id")
            AlarmLogSession(id, row.getInt("alarmId"), row.getLong("target"),
                row.getLong("started"), AlarmLogPhase.valueOf(row.getString("phase")),
                row.optLong("rawStop"), row.optLong("stabilityStop"), row.optLong("alarmSetAt", row.getLong("started")),
                row.optLong("revision"), if (!row.has("serverId")) id else row.takeUnless { it.isNull("serverId") }?.getString("serverId"),
                row.takeUnless { it.isNull("recordingProcess") }?.getString("recordingProcess"))
        }.filter { includeInterrupted || belongsToCurrentProcess(it) }
    }

    private fun belongsToCurrentProcess(session: AlarmLogSession): Boolean =
        session.recordingProcess == null || session.recordingProcess == processId

    companion object {
        private val lock = Any()
        private val processId = UUID.randomUUID().toString()
    }
}
