package com.leejang.sleeptandard.ClassFile

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.leejang.sleeptandard.Potch.PotchBleForegroundService
import com.leejang.sleeptandard.Prefs.AlarmPreferences
import com.leejang.sleeptandard.Potch.aic.AicLogFiles

/** Starts Potch monitoring when the smart-alarm wake window opens. */
class PotchAlarmMonitorReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val alarmId = intent.getIntExtra(AlarmScheduler.EXTRA_ALARM_ID, 0)
        val targetTimeMillis =
            intent.getLongExtra(AlarmScheduler.EXTRA_TARGET_TIME_MILLIS, 0L)

        val booking = AlarmPreferences(context).scheduled() ?: return
        if (!booking.matches(alarmId, targetTimeMillis, intent.getStringExtra(AlarmScheduler.EXTRA_RESERVATION))) return
        runCatching { startMonitoring(context, booking) }
            .onFailure {
                AicLogFiles.record(context, booking, "MONITOR_FAILED")
                Log.w("PotchMonitor", "Monitoring unavailable, keeping exact alarm", it)
            }
    }

    companion object {
        internal fun startMonitoring(context: Context, booking: AlarmReservation) {
            val alarmId = booking.id
            val targetTimeMillis = booking.target
            val serviceIntent = Intent(context, PotchBleForegroundService::class.java).apply {
                action = PotchBleForegroundService.ACTION_START_ALARM_MONITORING
                putExtra(AlarmScheduler.EXTRA_RESERVATION, booking.token)
                putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
                putExtra(AlarmScheduler.EXTRA_TARGET_TIME_MILLIS, targetTimeMillis)
            }
            ContextCompat.startForegroundService(context, serviceIntent)
            Log.i(
                "WTF",
                "Potch 모니터링 ForegroundService 시작 요청: " +
                    "alarmId=$alarmId, targetTimeMillis=$targetTimeMillis"
            )
        }
    }
}
