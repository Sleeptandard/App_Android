package com.leejang.sleeptandard.Prefs

import android.content.Context
import android.content.SharedPreferences
import android.media.RingtoneManager
import android.util.Log
import com.leejang.sleeptandard.ClassFile.Alarm
import com.leejang.sleeptandard.ClassFile.AlarmReservation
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

    internal fun scheduled(): AlarmReservation? {
        // The observation worker may read during a main-thread booking replacement.
        val saved = prefs.all
        val target = saved[KEY_TRIGGER_TIME_MILLIS] as? Long ?: return null
        if (saved[KEY_HAS_ALARM] != true || target <= 0L || saved[KEY_ALARM_RINGING] == true) return null
        return AlarmReservation(saved["alarmId"] as? Int ?: 1, target,
            saved["reservation"] as? String ?: "", saved["armedAt"] as? Long ?: 0L)
    }

    internal fun ringingBooking(): AlarmReservation? {
        if (!isAlarmRinging()) return null
        return AlarmReservation(prefs.getInt("alarmId", 1), prefs.getLong("ringTarget", 0L),
            token(), prefs.getLong("armedAt", 0L))
    }

    internal fun token() = prefs.getString("reservation", "").orEmpty()

    internal fun activate(alarm: Alarm, booking: AlarmReservation): Boolean {
        // SharedPreferences updates memory even on a failed disk commit. Restore the old booking then.
        val before = prefs.all
        val saved = prefs.edit()
            .putBoolean(KEY_HAS_ALARM, true).putBoolean(KEY_ALARM_RINGING, false)
            .putInt("alarmId", alarm.id).putInt("hour", alarm.hour).putInt("minute", alarm.minute)
            .putBoolean("isAm", alarm.isAm).putString("ringtoneUri", alarm.ringtoneUri)
            .putInt("volume", alarm.volume).putBoolean("vibrationEnabled", alarm.vibrationEnabled)
            .putLong(KEY_TRIGGER_TIME_MILLIS, booking.target).putLong("armedAt", booking.armedAt)
            .putString("reservation", booking.token).remove("earlyAttempt").commit()
        if (!saved) {
            val restore = prefs.edit()
            for (key in listOf(KEY_HAS_ALARM, KEY_ALARM_RINGING, "alarmId", "hour", "minute",
                "isAm", "ringtoneUri", "volume", "vibrationEnabled", KEY_TRIGGER_TIME_MILLIS,
                "armedAt", "reservation", "earlyAttempt")) {
                when (val value = before[key]) {
                    is Boolean -> restore.putBoolean(key, value)
                    is Int -> restore.putInt(key, value)
                    is Long -> restore.putLong(key, value)
                    is String -> restore.putString(key, value)
                    else -> restore.remove(key)
                }
            }
            restore.commit()
        }
        return saved
    }

    internal fun attempted(booking: AlarmReservation) =
        prefs.getString("earlyAttempt", null) == booking.token

    internal fun markAttempt(booking: AlarmReservation): Boolean =
        scheduled() == booking && !attempted(booking) &&
            prefs.edit().putString("earlyAttempt", booking.token).commit()

    internal fun startRinging(booking: AlarmReservation, early: Boolean = false): Boolean {
        if (scheduled() != booking) return false
        if (!prefs.edit().putBoolean(KEY_ALARM_RINGING, true).putLong("ringTarget", booking.target).remove(KEY_TRIGGER_TIME_MILLIS).commit()) {
            Log.e(WTF_TAG, "Failed to persist alarm output state")
            if (early) {
                prefs.edit().putBoolean(KEY_ALARM_RINGING, false)
                    .putLong(KEY_TRIGGER_TIME_MILLIS, booking.target).commit()
                return false
            }
        }
        return true
    }

    internal fun ownsRing(owner: String?): Boolean =
        isAlarmRinging() && token() == owner.orEmpty()

    fun loadAlarm(): Alarm {
        // 1. 시스템 기본 알람음 URI를 가져옵니다. (없을 경우를 대비해 null 체크)
        val defaultRingtoneUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)?.toString() ?: ""

        return Alarm(
            id = prefs.getInt("alarmId", 1),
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

    fun isAlarmRinging(): Boolean = prefs.getBoolean(KEY_ALARM_RINGING, false)

    internal fun clearAlarm() {
        val before = isAlarmSet()
        Log.i(WTF_TAG, "AlarmPreferences.clearAlarm 시작: hasAlarm=$before")
        prefs.edit(commit = true) {
            putBoolean(KEY_HAS_ALARM, false)
                .putBoolean(KEY_ALARM_RINGING, false)
                .putInt("hour", 8)
                .putInt("minute", 30)
                .putBoolean("isAm", true)
                .remove(KEY_TRIGGER_TIME_MILLIS)
                .remove("reservation").remove("earlyAttempt").remove("armedAt").remove("ringTarget")
        }
        Log.i(
            WTF_TAG,
            "AlarmPreferences.clearAlarm 완료: hasAlarm=${isAlarmSet()}, " +
                "triggerTimeMillis=${getScheduledTriggerTimeMillis()}"
        )
    }

    fun isAlarmSet(): Boolean {
        return prefs.getBoolean(KEY_HAS_ALARM, false)
    }

    internal fun observeAlarmSet() = observeFlag(KEY_HAS_ALARM)
    internal fun observeRinging() = observeFlag(KEY_ALARM_RINGING)

    private fun observeFlag(flag: String): Flow<Boolean> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == flag || key == null) trySend(prefs.getBoolean(flag, false))
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(prefs.getBoolean(flag, false))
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
