package com.leejang.sleeptandard.Prefs

import android.content.Context
import android.content.SharedPreferences
import android.media.RingtoneManager
import android.util.Log
import com.leejang.sleeptandard.ClassFile.Alarm
import androidx.core.content.edit
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

class AlarmPreferences(private val context: Context) {

    private val prefs = context.getSharedPreferences("alarm_prefs", Context.MODE_PRIVATE)

    // 앱이 처음 실행되었는지 확인 (기본값 true)
    fun isFirstRun(): Boolean = prefs.getBoolean("is_first_run", true)

    // 튜토리얼을 완료했을 때 호출하여 플래그를 false로 변경
    fun setFirstRunCompleted() {
        prefs.edit { putBoolean("is_first_run", false) }
    }

    fun saveAlarm(alarm: Alarm, triggerTimeMillis: Long? = null) {
        val before = isAlarmSet()
        prefs.edit {
            putBoolean(KEY_HAS_ALARM, true)
                .putInt("hour", alarm.hour)
                .putInt("minute", alarm.minute)
                .putBoolean("isAm", alarm.isAm)
                .putString("ringtoneUri", alarm.ringtoneUri)
                .putInt("volume", alarm.volume) // ✅ 저장 추가
                .putBoolean("vibrationEnabled", alarm.vibrationEnabled)
            if (triggerTimeMillis != null) {
                putLong(KEY_TRIGGER_TIME_MILLIS, triggerTimeMillis)
            }
        }
        Log.i(
            WTF_TAG,
            "AlarmPreferences.saveAlarm: hasAlarm $before -> ${isAlarmSet()}, " +
                "alarmId=${alarm.id}, time=${alarm.hour}:${alarm.minute}, " +
                "isAm=${alarm.isAm}, triggerTimeMillis=$triggerTimeMillis"
        )
    }

    fun loadAlarm(): Alarm {
        // 1. 시스템 기본 알람음 URI를 가져옵니다. (없을 경우를 대비해 null 체크)
        val defaultRingtoneUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)?.toString() ?: ""

        return Alarm(
            id = 1,
            hour = prefs.getInt("hour", 8),
            minute = prefs.getInt("minute", 30),
            isAm = prefs.getBoolean("isAm", true),
            ringtoneUri = prefs.getString("ringtoneUri", defaultRingtoneUri) ?: defaultRingtoneUri,
            volume = prefs.getInt("volume", 5), // ✅ 불러오기 추가
            vibrationEnabled = prefs.getBoolean("vibrationEnabled", true)
        )
    }

    fun getScheduledTriggerTimeMillis(): Long =
        prefs.getLong(KEY_TRIGGER_TIME_MILLIS, 0L)

    fun clearScheduledTriggerTime() {
        val previous = getScheduledTriggerTimeMillis()
        prefs.edit { remove(KEY_TRIGGER_TIME_MILLIS) }
        Log.i(WTF_TAG, "AlarmPreferences.clearScheduledTriggerTime: $previous -> ${getScheduledTriggerTimeMillis()}")
    }

    fun setAlarmRinging(ringing: Boolean) {
        prefs.edit { putBoolean(KEY_ALARM_RINGING, ringing) }
        Log.i(WTF_TAG, "AlarmPreferences.setAlarmRinging: ringing=$ringing")
    }

    fun isAlarmRinging(): Boolean = prefs.getBoolean(KEY_ALARM_RINGING, false)

    fun clearAlarm(){
        val before = isAlarmSet()
        Log.i(WTF_TAG, "AlarmPreferences.clearAlarm 시작: hasAlarm=$before")
        prefs.edit {
            putBoolean(KEY_HAS_ALARM, false)
                .putBoolean(KEY_ALARM_RINGING, false)
                .putInt("hour", 8)
                .putInt("minute", 30)
                .putBoolean("isAm", true)
                .remove(KEY_TRIGGER_TIME_MILLIS)
        }
        Log.i(
            WTF_TAG,
            "AlarmPreferences.clearAlarm 완료: hasAlarm=${isAlarmSet()}, " +
                "triggerTimeMillis=${getScheduledTriggerTimeMillis()}"
        )
    }

    /** 알람 설정 기억해놓기 위해서 위에거로 바꿈  10.23 **/
    /*
    fun clearAlarm() {
        prefs.edit()
            .clear()
            .apply()
    }
     */

    fun isAlarmSet(): Boolean {
        return prefs.getBoolean(KEY_HAS_ALARM, false)
    }

    internal fun observeAlarmSet(): Flow<Boolean> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY_HAS_ALARM || key == null) trySend(isAlarmSet())
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(isAlarmSet())
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()
    /** * 기상 윈도우 튜토리얼 노출 여부를 가져옵니다.
     * 기본값은 true로 설정하여 처음에는 무조건 보이게 합니다.
     */
    fun getShowWindowTutorial(): Boolean {
        return prefs.getBoolean("show_window_tutorial", true)
    }

    /**
     * 기상 윈도우 튜토리얼 노출 여부를 저장합니다.
     * 체크박스 선택 여부에 따라 true 또는 false를 저장합니다.
     */
    fun setShowWindowTutorial(show: Boolean) {
        prefs.edit {
            putBoolean("show_window_tutorial", show)
        }
    }

    companion object {
        private const val KEY_TRIGGER_TIME_MILLIS = "triggerTimeMillis"
        private const val KEY_HAS_ALARM = "hasAlarm"
        private const val KEY_ALARM_RINGING = "alarmRinging"
        private const val WTF_TAG = "WTF"
    }
}
