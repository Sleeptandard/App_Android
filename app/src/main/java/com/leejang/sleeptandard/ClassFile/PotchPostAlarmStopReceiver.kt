package com.leejang.sleeptandard.ClassFile

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import com.leejang.sleeptandard.Potch.AlarmLogPhase
import com.leejang.sleeptandard.Potch.AlarmLogSession
import com.leejang.sleeptandard.Potch.AlarmLogSessionStore
import com.leejang.sleeptandard.Potch.PotchBleForegroundService
import com.leejang.sleeptandard.Potch.PotchSessionEvents

/** A deadline owns one additional-sensing window, even when a session is resumed and canceled again. */
class PotchPostAlarmStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(EXTRA_LOG_SESSION_ID) ?: return
        val session = AlarmLogSessionStore(context).load().find { it.id == id } ?: return
        val revision = intent.getLongExtra(EXTRA_REVISION, 0L)
        if (!session.isAdditionalSensing || session.revision != revision) return
        if (intent.action == ACTION_SAVE_NOW) {
            PotchBleForegroundService.finishAdditionalSensing(context, id, revision, immediate = true)
            return
        }
        if (System.currentTimeMillis() < session.rawStopAtMillis) {
            arm(context, session)
            return
        }
        PotchBleForegroundService.finishAdditionalSensing(context, id, revision)
    }

    companion object {
        const val EXTRA_LOG_SESSION_ID = "extra_log_session_id"
        const val EXTRA_REVISION = "extra_sensing_revision"
        private const val ACTION_SAVE_NOW = "com.leejang.sleeptandard.action.SAVE_POTCH_NOW"

        fun saveNowIntent(context: Context, session: AlarmLogSession): PendingIntent =
            PendingIntent.getBroadcast(context, 200_002, deadlineIntent(context, session).apply {
                action = ACTION_SAVE_NOW
            }, PendingIntent.FLAG_IMMUTABLE)

        fun schedule(context: Context, alarmId: Int, sessionId: String?): String? {
            val store = AlarmLogSessionStore(context)
            val id = store.load().lastOrNull {
                it.phase == AlarmLogPhase.RINGING && (if (sessionId == null) it.alarmId == alarmId else it.id == sessionId)
            }?.id ?: return null
            val session = store.dismiss(id, PotchBleForegroundService.isSensingConnected()) ?: return null
            PotchSessionEvents(context).dismissed(session, System.currentTimeMillis())
            onSensingChanged(context, session)
            return id
        }

        fun onSensingChanged(context: Context, session: AlarmLogSession) {
            if (session.isAdditionalSensing) arm(context, session)
            PotchBleForegroundService.requestSyncAlarmLogging(context)
        }

        fun arm(context: Context, session: AlarmLogSession) {
            val manager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pending = PendingIntent.getBroadcast(context, 200_001, deadlineIntent(context, session),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val trigger = SystemClock.elapsedRealtime() +
                (session.rawStopAtMillis - System.currentTimeMillis()).coerceAtLeast(0L)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || manager.canScheduleExactAlarms()) {
                manager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, pending)
            } else {
                manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, pending)
            }
        }

        fun cancel(context: Context, session: AlarmLogSession) {
            val pending = PendingIntent.getBroadcast(context, 200_001, deadlineIntent(context, session),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE) ?: return
            (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pending)
            pending.cancel()
        }

        private fun deadlineIntent(context: Context, session: AlarmLogSession) =
            Intent(context, PotchPostAlarmStopReceiver::class.java).apply {
                action = "com.leejang.sleeptandard.action.STOP_POTCH_AFTER_ALARM"
                data = Uri.parse("potch-log://post-alarm/${session.id}/${session.revision}")
                putExtra(EXTRA_LOG_SESSION_ID, session.id)
                putExtra(EXTRA_REVISION, session.revision)
            }
    }
}
