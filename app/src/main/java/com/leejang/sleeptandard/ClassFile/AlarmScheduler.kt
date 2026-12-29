package com.leejang.sleeptandard.ClassFile

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.widget.Toast
import java.util.UUID
import com.leejang.sleeptandard.Potch.aic.AicLogFiles
import com.leejang.sleeptandard.Potch.PotchBleForegroundService
import com.leejang.sleeptandard.Potch.AlarmLogSessionStore
import com.leejang.sleeptandard.Potch.PotchSessionEvents
import com.leejang.sleeptandard.Prefs.AlarmPreferences
import com.leejang.sleeptandard.backend.SleepSessionStartManager
import java.util.Calendar

/**
 * One user alarm is represented by two exact alarms:
 * 1. start Potch monitoring at the beginning of the wake window;
 * 2. ring at the requested time as a fail-safe.
 */
class AlarmScheduler(private val context: Context) {

    private val alarmManager =
        context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    private var triggerTime: Long = 0L

    fun getTriggerTime(): Long = triggerTime

    fun getAlarmManager(): AlarmManager = alarmManager

    fun schedule(alarm: Alarm): Boolean {
        val prefs = AlarmPreferences(context)
        if (prefs.isAlarmRinging()) return false
        val previous = prefs.scheduled()
        val target = calculateNextTriggerTime(alarm)
        val booking = AlarmReservation(alarm.id, target, UUID.randomUUID().toString(), System.currentTimeMillis())
        // Different Intent data keeps the old exact alarm intact during replacement.
        try {
            check(booking.target > booking.armedAt)
            scheduleDeadline(booking)
            check(prefs.activate(alarm, booking))
        } catch (failure: RuntimeException) {
            remove(booking)
            Log.e(WTF_TAG, "Could not register deadline", failure)
            val message = if (previous != null && previous == prefs.scheduled())
                "새 알람을 예약하지 못했습니다. 이전 예약을 유지합니다."
            else "알람 예약에 실패했습니다. 정확한 알람 권한을 확인해 주세요."
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            return false
        }
        previous?.let {
            AicLogFiles.record(context, it, "REPLACED")
            remove(it)
        }
        AicLogFiles.record(context, booking, "SCHEDULED", when {
            alarm.hasAudio && alarm.vibrationEnabled -> "AUDIO_AND_VIBRATION"
            alarm.hasAudio -> "AUDIO"
            alarm.vibrationEnabled -> "VIBRATION"
            else -> "SILENT"
        })
        if (!alarm.hasAudio && !alarm.vibrationEnabled) {
            Toast.makeText(context, "소리와 진동이 꺼져 있어 정시에만 알림을 표시합니다.", Toast.LENGTH_LONG).show()
        }

        // Logging and monitoring failures must not undo a successful exact alarm.
        runCatching {
            SleepSessionStartManager.createOrUpdate(
                context = context, alarmId = alarm.id, targetTimeMillis = target,
                alarmSetAtMillis = booking.armedAt, sound = alarm.ringtoneUri, vibration = alarm.vibrationEnabled
            )
        }.onFailure { Log.e(WTF_TAG, "Sleep session unavailable", it) }

        val opening = target - MONITORING_WINDOW_MILLIS
        runCatching {
            if (opening <= System.currentTimeMillis()) {
                PotchAlarmMonitorReceiver.startMonitoring(context, booking)
            } else {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, opening, pending(booking, true))
            }
        }.onFailure {
            AicLogFiles.record(context, booking, "MONITOR_FAILED")
            Log.w(WTF_TAG, "Monitoring unavailable, keeping exact alarm", it)
        }
        return true
    }

    fun calculateNextTriggerTime(alarm: Alarm): Long {
        val now = Calendar.getInstance()
        val target = Calendar.getInstance().apply {
            var hour24 = alarm.hour % 12
            if (!alarm.isAm) hour24 += 12
            set(Calendar.HOUR_OF_DAY, hour24)
            set(Calendar.MINUTE, alarm.minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }

        if (!target.after(now)) {
            target.add(Calendar.DAY_OF_MONTH, 1)
        }

        triggerTime = target.timeInMillis
        return triggerTime
    }

    internal fun cancel(booking: AlarmReservation): Boolean {
        val preferences = AlarmPreferences(context)
        if (preferences.scheduled() != booking) return false
        AicLogFiles.record(context, booking, "CANCELLED")
        preferences.clearAlarm()
        remove(booking)
        runCatching {
            val session = AlarmLogSessionStore(context).cancel(booking.target, PotchBleForegroundService.isSensingConnected())
            if (session != null) {
                PotchSessionEvents(context).cancelled(session, System.currentTimeMillis())
                PotchPostAlarmStopReceiver.onSensingChanged(context, session)
            } else PotchBleForegroundService.requestSyncAlarmLogging(context)
        }.onFailure { Log.w(WTF_TAG, "Alarm cancelled, session cleanup unavailable", it) }
        return true
    }

    internal fun scheduleDeadline(booking: AlarmReservation) {
        alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, booking.target, pending(booking, false))
    }

    /** Invalidate only the PendingIntents owned by this booking. */
    internal fun remove(booking: AlarmReservation) {
        for (monitor in listOf(false, true)) {
            runCatching {
                val request = if (monitor) monitoringRequestCode(booking.id) else booking.id
                val pi = PendingIntent.getBroadcast(context, request, intent(booking, monitor),
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE) ?: return@runCatching
                alarmManager.cancel(pi)
                pi.cancel()
            }.onFailure { Log.w(WTF_TAG, "Could not remove old alarm", it) }
        }
        runCatching { PotchBleForegroundService.requestStopAlarmMonitoring(context, booking.target, booking.token) }
            .onFailure { Log.w(WTF_TAG, "Could not stop old monitor", it) }
    }

    internal fun intent(booking: AlarmReservation, monitor: Boolean): Intent =
        Intent(context, if (monitor) PotchAlarmMonitorReceiver::class.java else AlarmReceiver::class.java).apply {
            action = if (monitor) ACTION_START_POTCH_MONITORING else ACTION_RING_ALARM
            if (booking.token.isNotEmpty()) data = Uri.parse("sleeptandard://alarm/${booking.token}")
            putExtra(EXTRA_RESERVATION, booking.token)
            putExtra(EXTRA_ALARM_ID, booking.id)
            putExtra(EXTRA_TARGET_TIME_MILLIS, booking.target)
        }

    private fun pending(booking: AlarmReservation, monitor: Boolean): PendingIntent =
        PendingIntent.getBroadcast(context, if (monitor) monitoringRequestCode(booking.id) else booking.id,
            intent(booking, monitor), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    companion object {
        const val MONITORING_WINDOW_MINUTES = 20
        const val EXTRA_RESERVATION = "alarmReservation"
        const val ACTION_RING_ALARM = "com.leejang.sleeptandard.action.RING_ALARM"
        const val ACTION_START_POTCH_MONITORING =
            "com.leejang.sleeptandard.action.START_POTCH_ALARM_MONITORING"
        const val EXTRA_ALARM_ID = "alarmId"
        const val EXTRA_TARGET_TIME_MILLIS = "targetTimeMillis"
        const val MONITORING_WINDOW_MILLIS = MONITORING_WINDOW_MINUTES * 60_000L
        private const val MONITOR_REQUEST_CODE_OFFSET = 100_000
        private const val WTF_TAG = "WTF"

        private fun monitoringRequestCode(alarmId: Int): Int =
            MONITOR_REQUEST_CODE_OFFSET + alarmId
    }
}
