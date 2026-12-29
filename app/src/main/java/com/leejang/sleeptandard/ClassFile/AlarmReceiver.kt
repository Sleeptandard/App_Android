package com.leejang.sleeptandard.ClassFile


import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.content.BroadcastReceiver
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.leejang.sleeptandard.AlarmRingActivity
import com.leejang.sleeptandard.Potch.PotchDebugLog
import com.leejang.sleeptandard.Potch.aic.AicLogFiles
import com.leejang.sleeptandard.Potch.AlarmLogSessionStore
import com.leejang.sleeptandard.Prefs.AlarmPreferences
import com.leejang.sleeptandard.Potch.PotchSleepRecovery
import com.leejang.sleeptandard.Potch.PotchSessionEvents
import com.leejang.sleeptandard.R

private const val ALARM_CHANNEL_ID = "alarm_output_v2"
private const val WTF_TAG = "WTF"

internal val Alarm.hasAudio: Boolean get() = ringtoneUri.isNotBlank() && volume > 0

internal data class AlarmOutput(val audio: Boolean, val vibration: Boolean, val audioMs: Long?, val vibrationMs: Long?)

object AlarmPlayer {
    private var mediaPlayer: MediaPlayer? = null
    private var vibrator: Vibrator? = null

    private val attributes by lazy {
        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
    }

    internal fun prepare(context: Context, alarm: Alarm): MediaPlayer? {
        if (!alarm.hasAudio) return null
        var player: MediaPlayer? = null
        return try {
            player = MediaPlayer()
            player.setDataSource(context, Uri.parse(alarm.ringtoneUri))
            player.setAudioAttributes(attributes)
            player.isLooping = true
            val volume = alarm.volume.coerceIn(0, 15) / 15f
            player.setVolume(volume, volume)
            player.prepare()
            player
        } catch (failure: Exception) {
            player?.release()
            Log.w("AlarmPlayer", "Cannot prepare alarm sound", failure)
            null
        }
    }

    internal fun releaseUnused(player: MediaPlayer?) {
        if (mediaPlayer !== player) player?.release()
    }

    internal fun start(context: Context, alarm: Alarm, player: MediaPlayer?, allowed: () -> Boolean): AlarmOutput {
        var audioMs: Long? = null
        var vibrationMs: Long? = null
        val audio = player != null && runCatching {
            if (!allowed()) return@runCatching false
            // Preserve the app's alarm-stream level only for an enabled sound.
            val audioManager = context.getSystemService(AudioManager::class.java)
            val level = (audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM) * 0.7f).toInt()
            runCatching { audioManager.setStreamVolume(AudioManager.STREAM_ALARM, level, 0) }
            if (audioManager.getStreamVolume(AudioManager.STREAM_ALARM) <= 0 || !allowed()) {
                return@runCatching false
            }
            player.start()
            if (!player.isPlaying) return@runCatching false
            audioMs = System.currentTimeMillis()
            mediaPlayer = player
            true
        }.onFailure { Log.e("AlarmPlayer", "Audio output failed", it) }.getOrDefault(false)

        val vibration = alarm.vibrationEnabled && runCatching {
            val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(VibratorManager::class.java).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (!device.hasVibrator() || (!audio && !allowed())) return@runCatching false
            val effect = VibrationEffect.createWaveform(longArrayOf(0, 1000, 500, 1000),
                intArrayOf(0, 255, 0, 255), 0)
            device.vibrate(effect, attributes)
            vibrationMs = System.currentTimeMillis()
            vibrator = device
            true
        }.onFailure { Log.e("AlarmPlayer", "Vibration request failed", it) }.getOrDefault(false)
        return AlarmOutput(audio, vibration, audioMs, vibrationMs)
    }

    fun stop() {
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
        runCatching { vibrator?.cancel() }
        vibrator = null
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AlarmScheduler.ACTION_RING_ALARM) return
        val booking = AlarmPreferences(context).scheduled() ?: return
        if (!booking.matches(intent.getIntExtra(AlarmScheduler.EXTRA_ALARM_ID, 0),
                intent.getLongExtra(AlarmScheduler.EXTRA_TARGET_TIME_MILLIS, 0L),
                intent.getStringExtra(AlarmScheduler.EXTRA_RESERVATION))) return
        if (intent.getStringExtra("triggerSource") == "POTCH_EARLY") return
        if (System.currentTimeMillis() < booking.target) {
            // The wall clock may have moved back after the one-shot intent was sent.
            runCatching { AlarmScheduler(context).scheduleDeadline(booking) }
                .onFailure { Log.e(WTF_TAG, "Could not restore deadline after clock change", it) }
            return
        }
        AicLogFiles.record(context, booking, "DEADLINE_RECEIVED",
            if (AlarmPreferences(context).attempted(booking)) "EARLY_INCOMPLETE" else "NO_EARLY_REQUEST")
        val player = AlarmPlayer.prepare(context, AlarmPreferences(context).loadAlarm())
        try {
            deliver(context, booking, false, player) { true }
        } finally {
            AlarmPlayer.releaseUnused(player)
            // Keep the process alive until the queued deadline events are flushed.
            goAsync()?.let { pending ->
                val finished = AtomicBoolean()
                fun finishOnce() {
                    if (finished.compareAndSet(false, true)) pending.finish()
                }
                Handler(Looper.getMainLooper()).postDelayed({ finishOnce() }, 1_500L)
                AicLogFiles.afterWrites(::finishOnce)
            }
        }
    }

    companion object {
        // Direct main-thread handoff avoids relying on an asynchronous early broadcast.
        internal suspend fun tryEarly(context: Context, booking: AlarmReservation, valid: () -> Boolean): Boolean {
            val prefs = AlarmPreferences(context)
            if (prefs.scheduled() != booking || !valid()) return false
            val alarm = prefs.loadAlarm()
            var player: MediaPlayer? = null
            try {
                // A slow content provider must not block the exact alarm receiver on Main.
                if (alarm.hasAudio) withContext(Dispatchers.IO) {
                    player = AlarmPlayer.prepare(context, alarm)
                }
                return AlarmReceiver().deliver(context, booking, true, player, valid)
            } finally {
                AlarmPlayer.releaseUnused(player)
            }
        }
    }

    /** Both entry points run on Android's main thread. A stale broadcast cannot replace the owner. */
    private fun deliver(context: Context, booking: AlarmReservation, early: Boolean, player: MediaPlayer?, valid: () -> Boolean): Boolean {
        val prefs = AlarmPreferences(context)
        fun allowed() = prefs.scheduled() == booking && valid() &&
            (!early || (booking.token.isNotEmpty() && prefs.attempted(booking) &&
                System.currentTimeMillis() in (booking.target - AlarmScheduler.MONITORING_WINDOW_MILLIS) until booking.target))
        if (!allowed()) return false
        val alarm = prefs.loadAlarm()
        val mode = if (early) "EARLY" else "DEADLINE"
        val output = AlarmPlayer.start(context, alarm, player, ::allowed)
        AicLogFiles.record(context, booking, "OUTPUT", mode,
            audio = output.audio, vibration = output.vibration,
            audioMs = output.audioMs, vibrationMs = output.vibrationMs)
        if (!PotchAlarmTriggerPolicy.shouldComplete(early, output.audio, output.vibration)) {
            Log.w(WTF_TAG, "Early output failed. Exact alarm remains scheduled.")
            return false
        }
        val actualRingTimeMillis = System.currentTimeMillis()
        val alarmId = booking.id
        if (!prefs.startRinging(booking, early)) {
            AlarmPlayer.stop()
            AicLogFiles.record(context, booking, "RING_NOT_COMMITTED", mode)
            return false
        }
        AicLogFiles.record(context, booking, "RING_STATE", mode, at = actualRingTimeMillis)
        Log.i(WTF_TAG, "Alarm early=$early audio=${output.audio} vibration=${output.vibration}")
        runCatching { AlarmScheduler(context).remove(booking) }
            .onFailure { Log.w(WTF_TAG, "Alarm cleanup failed", it) }
        val logSessionId = runCatching {
            AlarmLogSessionStore(context).ring(alarmId, booking.target)
        }.getOrNull()
        runCatching {
            PotchSleepRecovery.syncObservation(context)
            record(context, logSessionId, early, booking.token.isNotEmpty(), actualRingTimeMillis)
        }.onFailure { Log.w(WTF_TAG, "Alarm log unavailable", it) }
        runCatching { notifyUser(context, booking, logSessionId) }
            .onSuccess { AicLogFiles.record(context, booking, "NOTIFICATION_REQUESTED", mode) }
            .onFailure {
                AicLogFiles.record(context, booking, "NOTIFICATION_FAILED", mode)
                Log.e(WTF_TAG, "Ring notification unavailable", it)
            }
        return true
    }

    private fun record(context: Context, logSessionId: String?, early: Boolean, androidAic: Boolean, actualRingTimeMillis: Long) {
        val alarmType = if (early) "각성 알람" else "정시 알람"
        val recorded = logSessionId?.let {
            val events = PotchSessionEvents(context)
            val saved = events.ring(it, early, actualRingTimeMillis, score = null, androidAic = androidAic)
            (context.applicationContext as? android.app.Application)?.let(events::observeActivityLifecycle)
            events.monitor()
            saved
        } == true
        if (!recorded) PotchDebugLog(context).log("PotchAlarm", "event=alarm_rung_without_session type=$alarmType", timestamp = actualRingTimeMillis)

    }

    private fun notifyUser(context: Context, booking: AlarmReservation, logSessionId: String?) {
        val alarmId = booking.id
        createAlarmChannel(context)

        // 3) 전체화면으로 띄울 Activity 인텐트
        val fullScreenIntent = Intent(context, AlarmRingActivity::class.java).apply {
            putExtra("alarmId", alarmId)
            putExtra(AlarmScheduler.EXTRA_RESERVATION, booking.token)
            data = Uri.parse("sleeptandard://ring/${booking.token}")
            putExtra("logSessionId", logSessionId)
            // putExtra("label", label)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        val fullScreenPendingIntent = PendingIntent.getActivity(
            context,
            alarmId,
            fullScreenIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        // 4) 사용자가 알림을 탭했을 때 열리는 contentIntent 도 같이 설정
        val contentPendingIntent = fullScreenPendingIntent

        // 5) Notification 빌드 (ALARM 카테고리 + HIGH / fullScreenIntent)
        val notification = NotificationCompat.Builder(context, ALARM_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_name)  // 프로젝트 아이콘으로 바꿔도 됨
            .setContentTitle("알람의 정석")
            .setContentText("알람이 울리고 있어요")
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(true) // 스와이프로 안 없애지게

            // ✅ 알림음 무음 및 기본 설정(소리) 제거
            .setSound(null)
            .setDefaults(0)

            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(contentPendingIntent)
            // 🔥 여기서 full-screen 요청 (USE_FULL_SCREEN_INTENT + 사용자 설정 ON일 때 동작)
            .setFullScreenIntent(fullScreenPendingIntent, true)
            .build()

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(alarmId, notification)
        Log.i(
            WTF_TAG,
            "알람 full-screen notification 게시: alarmId=$alarmId, " +
                "AlarmRingActivity intentFlags=${fullScreenIntent.flags}"
        )
    }

    private fun createAlarmChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                ALARM_CHANNEL_ID,
                "알람 채널",
                NotificationManager.IMPORTANCE_HIGH   // 🔥 HIGH 채널
            ).apply {
                description = "알람이 울릴 때 사용하는 채널입니다."
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC

                // ✅ 알림음 무음 처리
                setSound(null, null)

                enableVibration(false)

                // ✅ 방해 금지 모드 우회 설정
                setBypassDnd(true)
            }
            nm.createNotificationChannel(channel)
        }
    }
}
