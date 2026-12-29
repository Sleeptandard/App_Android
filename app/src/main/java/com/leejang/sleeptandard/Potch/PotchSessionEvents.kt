package com.leejang.sleeptandard.Potch

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.util.Log
import com.leejang.sleeptandard.ClassFile.AlarmScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/** Session-level events share the alarm store's identity and survive BLE/service restarts. */
internal class PotchSessionEvents(context: Context, private val publish: ((name: String, update: Boolean) -> Unit)? = null) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("potch_session_events", Context.MODE_PRIVATE)
    private val store = AlarmLogSessionStore(app)

    fun alarmSet(session: AlarmLogSession, sound: String, vibration: Boolean) {
        graceEnded(session, "alarm_rescheduled")
        record(session, "ALARM_SET", "target=${time(session.targetTimeMillis, targetTime)};" +
            "window_start=${time(session.targetTimeMillis - AlarmScheduler.MONITORING_WINDOW_MILLIS, targetTime)};" +
            "sound=${detailValue(sound).ifBlank { "default" }};vib=$vibration", at = System.currentTimeMillis())
        if (session.usesBundle) PotchDebugLog(app).associateSession(session.id)
    }

    fun ring(
        sessionId: String, early: Boolean, at: Long, score: Double?, androidAic: Boolean = false
    ): Boolean = synchronized(lock) {
        val session = store.load().find { it.id == sessionId } ?: return false
        if (prefs.contains("ring:$sessionId")) return true
        val code = if (early) "SMART_WAKE_TRIGGERED" else "DEADLINE_ALARM_TRIGGERED"
        // The legacy score and threshold columns have no v1.0 equivalent.
        val effectiveScore = if (androidAic) null else {
            score ?: latest?.takeIf { it.sessionId == sessionId && (at - it.at) in 0L..3_000L }?.score
        }
        val aic = decimal(effectiveScore, 2).ifEmpty { "none" }
        val kind = if (early) "Threshold" else "DeadlineFallback"
        val earlySeconds = decimal((session.targetTimeMillis - at).coerceAtLeast(0) / 1000.0, 1)
        val linked = if (PotchServiceStateHolder.bleState.value.isConnected) 1 else 0
        val detail = if (androidAic) {
            "kind=$kind;early_s=$earlySeconds;stage=none;ble=$linked;source=${PotchSessionBundles.ANDROID_AIC_MODEL}"
        } else if (early) {
            "kind=$kind;early_s=$earlySeconds;aic=$aic;theta=${decimal(LEGACY_PRE_AIC_THRESHOLD, 2)};stage=none;source=pre_aic_engine"
        } else {
            "early_s=0.0;aic=$aic;stage=none;ble=$linked;source=android_scheduler"
        }
        if (!record(session, code, detail, at, effectiveScore, androidAic = androidAic)) return false
        if (session.usesBundle) PotchSessionBundles.outcome(app, session.id, androidAic = androidAic) {
            it.put("trigger_code", code).put("trigger_kind", kind).put("trigger_ts_ms", at)
        }
        prefs.edit().putLong("ring:$sessionId", at)
            .putBoolean("early:$sessionId", early).commit()
        true
    }

    fun dismissed(session: AlarmLogSession, at: Long) {
        val rangAt = prefs.getLong("ring:${session.id}", 0L)
        val kind = when {
            rangAt == 0L -> "UNKNOWN"
            prefs.getBoolean("early:${session.id}", false) -> "SMART_WAKE"
            else -> "DEADLINE"
        }
        val duration = if (rangAt == 0L) "" else ";ring_s=${decimal((at - rangAt).coerceAtLeast(0) / 1000.0, 1)}"
        record(session, "ALARM_DISMISSED", "trigger_kind=$kind$duration", at)
        rememberFeedbackSession(session)
        if (session.isAdditionalSensing) graceStarted(session, "alarm_dismissed", at)
        else finish(session, "alarm_dismissed", at)
    }

    fun cancelled(session: AlarmLogSession, at: Long) {
        val remaining = (session.targetTimeMillis - at).coerceAtLeast(0) / 1000.0
        record(session, "ALARM_CANCELLED_EARLY", "remaining_s=${decimal(remaining, 1)}", at)
        if (session.isAdditionalSensing) graceStarted(session, "alarm_cancelled_early", at)
        else finish(session, "alarm_cancelled_early", at)
    }

    private fun graceStarted(session: AlarmLogSession, trigger: String, at: Long) {
        record(session, "GRACE_PERIOD_START", "duration_s=${AlarmLogSession.POST_ALARM_MILLIS / 1000};trigger=$trigger", at)
        prefs.edit().putLong("grace:${session.id}", session.revision).apply()
    }

    fun graceEnded(session: AlarmLogSession, reason: String, at: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            if (!prefs.contains("grace:${session.id}")) return
            record(session, "GRACE_PERIOD_END", "reason=$reason", at)
                prefs.edit().remove("grace:${session.id}").commit()
        }
    }

    fun finish(session: AlarmLogSession, reason: String, at: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            val file = if (session.usesBundle) PotchSessionBundles.workingFile(session.id, "events.csv") else file(session)
            if (file?.isFile != true) return
            if (finished(session.id)) {
                if (!session.usesBundle && !PotchLogExporter.isClosed(app, file.name)) export(file.name, update = false)
                return
            }
            graceEnded(session, reason, at)
            val id = session.id
            val downAt = prefs.getLong("down:$id", 0L)
            val downMs = prefs.getLong("down_ms:$id", 0L) + if (downAt == 0L) 0L else (at - downAt).coerceAtLeast(0)
            val drops = prefs.getInt("drops:$id", 0)
            val total = (at - session.startedAtMillis).coerceAtLeast(0) / 1000.0
            val endReason = if (session.usesBundle && reason in setOf("sensing_ended", "alarm_dismissed", "ble_disconnected", "service_stopped", "service_restarted")) "normal" else reason
            if (record(session, "SESSION_END", "reason=$endReason;total_s=${decimal(total, 1)};" +
                    "ble_drops=$drops;ble_down_s=${decimal(downMs / 1000.0, 1)}", at)) {
                if (session.usesBundle) PotchSessionBundles.outcome(app, id) {
                    it.put("end_reason", endReason).put("ble_drops", drops)
                        .put("ble_down_s", decimal(downMs / 1000.0, 1).toDouble())
                }
                prefs.edit().putBoolean("ended:$id", true).remove("owner:$id").remove("down:$id")
                    .remove("down_ms:$id").remove("drops:$id").remove("ring:$id").remove("early:$id")
                    .remove("window:$id").commit()
                if (!session.usesBundle) export(file.name, update = false)
            }
        }
    }

    fun windowOpened(session: AlarmLogSession, at: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            if (session.phase != AlarmLogPhase.SCHEDULED || at !in
                (session.targetTimeMillis - AlarmScheduler.MONITORING_WINDOW_MILLIS) until session.targetTimeMillis) return
            if (prefs.getLong("window:${session.id}", -1L) == session.revision) return
            val remaining = (session.targetTimeMillis - at) / 1000.0
            val stream = latest?.takeIf { it.sessionId == session.id && it.frame != null && (at - it.at) in 0L..3_000L }
            val detail = "remaining_s=${decimal(remaining, 0)}" + if (stream == null) ";note=no_aic_stream"
                else ";u=0.000"
            if (record(session, "WINDOW_OPENED", detail, at)) {
                prefs.edit().putLong("window:${session.id}", session.revision).apply()
            }
        }
    }

    fun linkChanged(wasConnected: Boolean, state: PotchBleState, rssi: Int?, bundleOnly: Boolean = false) {
        if (wasConnected == state.isConnected) return
        if (!state.isConnected) latest = null
        val session = liveSession() ?: return
        if (bundleOnly && !session.usesBundle) return
        if (session.usesBundle && state.isConnected && !state.isNotificationReady) return
        synchronized(lock) {
            val at = System.currentTimeMillis()
            val id = session.id
            val downAt = prefs.getLong("down:$id", 0L)
            if (!state.isConnected && downAt == 0L) {
                if (record(session, "BLE_DISCONNECTED", "reason=${detailValue(state.lastError ?: state.lastLog)};rssi=${rssi ?: ""}", at, connected = false)) {
                    prefs.edit().putLong("down:$id", at).putInt("drops:$id", prefs.getInt("drops:$id", 0) + 1).commit()
                }
            } else if (state.isConnected && downAt > 0L) {
                val duration = (at - downAt).coerceAtLeast(0)
                if (record(session, "BLE_RECONNECTED", "downtime_s=${decimal(duration / 1000.0, 2)}", at, connected = true)) {
                    prefs.edit().remove("down:$id").putLong("down_ms:$id", prefs.getLong("down_ms:$id", 0L) + duration).commit()
                }
            } else if (state.isConnected) {
                record(session, "BLE_CONNECTED", "", at, connected = true)
            }
        }
    }

    fun currentEvent(code: String, detail: String = "", leadOff: Boolean? = null) {
        liveSession()?.let { record(it, code, detail, leadOff = leadOff) }
    }

    fun measurements(sessionId: String, at: Long, frame: V640DpFrame?, score: Double, imuSampleCount: Int) {
        latest = SessionMeasurement(sessionId, at, frame, score, imuSampleCount)
        if (frame != null) firstDpSessionId = sessionId
    }

    fun rawStarted(session: AlarmLogSession, filename: String, at: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            val key = "paired:${session.id}"
            val delay = (at - session.startedAtMillis).coerceAtLeast(0)
            val detail = "paired_bin=$filename" + if (session.usesBundle) ";first_pkt_delay_ms=$delay" else ""
            if (prefs.getString(key, null) != filename && record(session, "RAW_STARTED", detail, at)) {
                prefs.edit().putString(key, filename).commit()
            }
        }
    }

    fun activeFilename(sessionId: String): String? = synchronized(lock) {
        prefs.getString("file:$sessionId", null)?.takeUnless { finished(sessionId) }
    }

    fun feedback(sessionId: String, freshness: Int) {
        synchronized(lock) {
            if (freshness !in 1..5 || prefs.getString("review_session", null) != sessionId) return
            val started = prefs.getLong("review_started", 0L)
            val target = prefs.getLong("review_target", 0L)
            val session = store.load().find { it.id == sessionId }
                ?: AlarmLogSession(sessionId, 0, target, started, AlarmLogPhase.CLOSED,
                    recordingProcess = "closed".takeIf { prefs.getBoolean("review_bundle", false) })
            if (record(session, "WAKE_FEEDBACK", "freshness=$freshness", allowFinished = true)) {
                prefs.edit().remove("review_session").remove("review_started").remove("review_target").remove("review_bundle").commit()
                if (session.usesBundle) PotchSessionBundles.outcome(app, sessionId) { it.put("wake_freshness_1to5", freshness) }
                else if (finished(sessionId)) file(session)?.let { export(it.name, update = true) }
            }
        }
    }

    private fun rememberFeedbackSession(session: AlarmLogSession) {
        prefs.edit().putString("review_session", session.id).putLong("review_started", session.startedAtMillis)
            .putLong("review_target", session.targetTimeMillis).putBoolean("review_bundle", session.usesBundle).commit()
    }

    private fun export(name: String, update: Boolean) {
        runCatching {
            if (publish != null) publish.invoke(name, update)
            else if (update) PotchLogExporter.enqueueUpdated(app, name)
            else PotchLogExporter.enqueue(app, name)
        }.onFailure { Log.w(TAG, "Could not queue export for $name", it) }
    }

    internal fun snapshot(session: AlarmLogSession, at: Long): Boolean {
        if (session.usesBundle && (at - session.startedAtMillis < 950L || firstDpSessionId != session.id)) return false
        return record(session, "SNAPSHOT", "", at)
    }

    fun monitor() {
        synchronized(lock) {
            if (ticker?.isActive == true) return
            ticker = scope.launch {
                var lastId: String? = null
                var lastTick = 0L
                while (isActive) {
                    val session = liveSession()
                    if (session == null) {
                        synchronized(lock) {
                            if (liveSession() == null) {
                                ticker = null
                                return@launch
                            }
                        }
                        continue
                    }
                    val now = System.currentTimeMillis()
                    windowOpened(session, now)
                    val highRate = session.phase != AlarmLogPhase.SCHEDULED ||
                        now >= session.targetTimeMillis - AlarmScheduler.MONITORING_WINDOW_MILLIS
                    if (session.id != lastId || now < lastTick || now - lastTick >= (if (highRate) 950L else 9_950L)) {
                        if (snapshot(session, now)) {
                            lastId = session.id
                            lastTick = now
                        }
                    }
                    delay(1_000L)
                }
            }
        }
    }

    fun observeActivityLifecycle(application: Application) {
        synchronized(lock) {
            if (observingActivities) return
            observingActivities = true
        }
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            private var started = 0
            override fun onActivityStarted(activity: Activity) {
                if (started++ == 0) currentEvent("APP_FOREGROUND")
            }
            override fun onActivityStopped(activity: Activity) {
                if (--started == 0 && !activity.isChangingConfigurations) currentEvent("APP_BACKGROUND")
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    private fun liveSession(): AlarmLogSession? = store.load().lastOrNull { it.phase != AlarmLogPhase.CLOSED }

    private fun finished(id: String) = prefs.getBoolean("ended:$id", false)

    private fun file(session: AlarmLogSession): File? = prefs.getString("file:${session.id}", null)?.let {
        File(File(app.filesDir, PotchDataLogger.INTERNAL_LOG_DIR_NAME), it)
    }

    private fun record(
        session: AlarmLogSession, code: String, detail: String, at: Long = System.currentTimeMillis(),
        score: Double? = null, connected: Boolean = PotchServiceStateHolder.bleState.value.isConnected,
        allowFinished: Boolean = false, leadOff: Boolean? = null, androidAic: Boolean = false
    ): Boolean = synchronized(lock) {
        runCatching {
            val id = session.id
            if (finished(id) && !allowFinished) return false
            if (session.usesBundle) {
                return PotchSessionBundles.event(app, session, code, at, allowFinished,
                    start = { ts, zone ->
                        row(session, "SESSION_START", "mode=alarm;hw=none;paired_bin=none", ts, null, connected, zone = zone)
                    },
                    row = { ts, zone -> row(session, code, detail, ts, score, connected, leadOff, zone, androidAic) })
            }
            var file = file(session)
            if (file == null) {
                val registeredName = app.getSharedPreferences("potch_service", Context.MODE_PRIVATE)
                    .getString("registered_potch_name", null)
                val ble = PotchServiceStateHolder.bleState.value
                val v640 = ble.v640SensorMode != null || PotchV640Packet.matchesDeviceName(registeredName)
                val prefix = if (v640) "potch640_events" else "potch_events"
                val directory = File(app.filesDir, PotchDataLogger.INTERNAL_LOG_DIR_NAME).apply { mkdirs() }
                file = File(directory, PotchDataLogger.alarmFileName(session, prefix, "csv"))
                if (!file.exists() || file.length() == 0L) {
                    val hardware = if (!connected) "none" else if (v640) "v640" else "v630"
                    FileOutputStream(file).use {
                        it.write((HEADER + row(session, "SESSION_START", "mode=alarm;hw=$hardware;paired_bin=none",
                            session.startedAtMillis, null, connected)).toByteArray(Charsets.UTF_8))
                        it.fd.sync()
                    }
                }
                check(prefs.edit().putString("file:$id", file.name).putString("owner:$id", owner).commit())
            } else if (!file.isFile) return false
            else if (prefs.getString("owner:$id", null) != owner && !finished(id)) {
                val lastCode = trimIncompleteRow(file)
                if (lastCode == "SESSION_END" && code == "SESSION_END") return true
                append(file, row(session, "SESSION_RECOVERED", "note=recovered_on_launch", at, null, connected), sync = true)
                check(prefs.edit().putString("owner:$id", owner).commit())
            }
            append(file, row(session, code, detail, at, score, connected, leadOff, androidAic = androidAic),
                sync = code != "SNAPSHOT")
            true
        }.getOrElse { error ->
            Log.w(TAG, "Could not log $code for ${session.id}", error)
            false
        }
    }

    private fun row(
        session: AlarmLogSession, code: String, detail: String, at: Long, triggerScore: Double?,
        connected: Boolean, leadOff: Boolean? = null, zone: ZoneId = ZoneId.systemDefault(),
        androidAic: Boolean = false
    ): String {
        val ble = PotchServiceStateHolder.bleState.value
        val processor = PotchServiceStateHolder.processorState.value
        val measurement = latest?.takeIf {
            code != "SESSION_START" && connected && ble.isNotificationReady &&
                it.sessionId == session.id && (at - it.at) in 0L..3_000L
        }
        val frame = measurement?.frame
        val legacyValues = !androidAic && code != "WINDOW_OPENED"
        val score = if (legacyValues) triggerScore ?: measurement?.score else null
        val start = session.targetTimeMillis - AlarmScheduler.MONITORING_WINDOW_MILLIS
        val windowRevision = prefs.getLong("window:${session.id}", -1L)
        val windowRecorded = code in setOf("WINDOW_OPENED", "SMART_WAKE_TRIGGERED", "DEADLINE_ALARM_TRIGGERED") ||
            windowRevision == session.revision || (windowRevision >= 0 &&
                (session.isAdditionalSensing || session.phase == AlarmLogPhase.CLOSED) && windowRevision == session.revision - 1)
        val windowEvent = windowRecorded && code !in setOf("WAKE_FEEDBACK", "SESSION_START", "ALARM_SET")
        val progress = when {
            session.usesBundle && code == "WINDOW_OPENED" -> 0.0
            at >= start && (!session.usesBundle || windowEvent) ->
                ((at - start).toDouble() / AlarmScheduler.MONITORING_WINDOW_MILLIS).coerceIn(0.0, 1.0)
            else -> null
        }
        val threshold = LEGACY_PRE_AIC_THRESHOLD.takeIf {
            if (!legacyValues) false
            else if (session.usesBundle) progress != null
            else at in start until session.targetTimeMillis && (session.phase == AlarmLogPhase.SCHEDULED || code == "SMART_WAKE_TRIGGERED")
        }
        return listOf(
            at.toString(), time(at, localTime, zone), decimal((at - session.startedAtMillis).coerceAtLeast(0) / 1000.0, 3),
            if (code == "SNAPSHOT") "SNAPSHOT" else "EVENT", code,
            if (androidAic) PotchSessionBundles.ANDROID_AIC_MODEL else PotchSessionBundles.MODEL,
            decimal(score, 2), decimal(threshold, 2),
            "", "", "", "", "", "", "", "",
            decimal(frame?.hr30s, 2), decimal(frame?.respRr60s, 2),
            decimal(frame?.accAct10sMg?.takeIf { measurement.imuSampleCount >= 4 }, 2),
            decimal(frame?.sqiEcg, 3), decimal(frame?.sqiPpg, 3), if (connected) "1" else "0",
            if (leadOff ?: (connected && processor.latestV640Ecg?.leadOff == true)) "1" else "0", time(session.targetTimeMillis, targetTime, zone),
            decimal(progress, 4), detail
        ).joinToString(",", postfix = if (session.usesBundle) "\n" else "\r\n", transform = ::csvField)
    }

    private fun append(file: File, row: String, sync: Boolean) = FileOutputStream(file, true).use {
        it.write(row.toByteArray(Charsets.UTF_8))
        if (sync) it.fd.sync()
    }

    private fun trimIncompleteRow(file: File): String? = RandomAccessFile(file, "rw").use {
        var last = it.length() - 1
        while (last >= 0) {
            it.seek(last)
            if (it.read() == '\n'.code) break
            last--
        }
        it.setLength(last + 1)
        if (last < 0) return null
        var previous = last - 1
        while (previous >= 0) {
            it.seek(previous)
            if (it.read() == '\n'.code) break
            previous--
        }
        it.seek(previous + 1)
        it.readLine()?.split(',', limit = 6)?.getOrNull(4)
    }

    private companion object {
        data class SessionMeasurement(val sessionId: String, val at: Long, val frame: V640DpFrame?, val score: Double, val imuSampleCount: Int)
        const val TAG = "PotchSessionEvents"
        private const val LEGACY_PRE_AIC_THRESHOLD = 80.0
        const val HEADER = "timestamp_ms,time_iso,elapsed_s,record_type,event_code,model_id,aic_score,threshold_theta," +
            "sleep_stage,p_deep_n3,p_rem,p_light,p_arousal,is_deep_veto,deep_depth,concordance,hr_bpm,resp_rr," +
            "imu_act_10s_mg,sqi_ecg,sqi_ppg,ble_connected,lead_off,alarm_target_iso,window_progress_u,detail\r\n"
        val lock = Any()
        val owner = UUID.randomUUID().toString()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var ticker: Job? = null
        var observingActivities = false
        @Volatile var latest: SessionMeasurement? = null
        @Volatile var firstDpSessionId: String? = null
        val localTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)
        val targetTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)

        fun time(at: Long, format: DateTimeFormatter, zone: ZoneId = ZoneId.systemDefault()): String =
            format.format(Instant.ofEpochMilli(at).atZone(zone))
        fun decimal(value: Double?, digits: Int): String = value?.takeIf { it.isFinite() }
            ?.let { String.format(Locale.ROOT, "%.${digits}f", it) }.orEmpty()
        fun detailValue(value: String): String = value.replace(';', ',').replace('\n', ' ').replace('\r', ' ')
        fun csvField(value: String): String = if (value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
            "\"${value.replace("\"", "\"\"")}\""
        } else value
    }
}
