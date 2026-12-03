package com.leejang.sleeptandard.backend

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.leejang.sleeptandard.Potch.AlarmLogPhase
import com.leejang.sleeptandard.Potch.AlarmLogSessionStore
import com.leejang.sleeptandard.Potch.PotchBleForegroundService
import com.leejang.sleeptandard.Potch.PotchSessionEvents
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

/** 알람 예약과 서버 수면 세션 생성을 연결한다. */
object SleepSessionStartManager {
    private const val UNIQUE_WORK_PREFIX = "sleep_session_start_"

    fun createOrUpdate(
        context: Context, alarmId: Int, targetTimeMillis: Long, alarmSetAtMillis: Long,
        sound: String, vibration: Boolean
    ) {
        val appContext = context.applicationContext
        val store = AlarmLogSessionStore(appContext)
        val session = store.schedule(alarmId, targetTimeMillis, alarmSetAtMillis,
            connected = PotchBleForegroundService.isSensingConnected())
        PotchSessionEvents(appContext).apply {
            alarmSet(session, sound, vibration)
            monitor()
        }
        PotchBleForegroundService.requestStartAlarmRecording(appContext, session)
        if (session.serverSessionId != null) return

        val request = OneTimeWorkRequestBuilder<SleepSessionStartWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .setInputData(
                workDataOf(
                    SleepSessionStartWorker.KEY_LOCAL_SESSION_ID to session.id
                )
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()

        WorkManager.getInstance(appContext).enqueueUniqueWork(
            UNIQUE_WORK_PREFIX + session.id,
            ExistingWorkPolicy.KEEP,
            request
        )
    }

}

class SleepSessionStartWorker(
    private val appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    companion object {
        const val KEY_LOCAL_SESSION_ID = "local_session_id"
        private const val MAX_ATTEMPTS = 5
        private const val TAG = "SleepSessionStart"
    }

    override suspend fun doWork(): Result {
        val id = inputData.getString(KEY_LOCAL_SESSION_ID) ?: return Result.success()
        val store = AlarmLogSessionStore(appContext)
        val recording = store.load().find { it.id == id } ?: return Result.success()
        if (recording.phase == AlarmLogPhase.CLOSED || recording.serverSessionId != null) return Result.success()

        val token = SleepServerAuthProvider.bearerToken(appContext)
            ?: return Result.failure(
                workDataOf("auth_required" to true, "error" to "로그인이 필요합니다.")
            )

        return try {
            val session = SleepSessionClient.start(
                accessToken = token,
                deviceCode = registeredDeviceCode(),
                startedAtMillis = recording.startedAtMillis
            )

            store.bindServerSession(id, session.sessionId)
            Log.i(TAG, "Sleep session ready: sessionId=${session.sessionId}")
            Result.success(workDataOf("session_id" to session.sessionId))
        } catch (error: SleepSessionApiException) {
            Log.e(TAG, "Sleep session API failed: ${error.httpStatus} ${error.code}", error)
            if (error.httpStatus == 401) {
                SleepServerAuthProvider.clear(appContext)
                Result.failure(
                    workDataOf(
                        "auth_required" to true,
                        "http_status" to error.httpStatus,
                        "error" to (error.message ?: "로그인이 만료되었습니다.")
                    )
                )
            } else if (error.isRetryable && runAttemptCount + 1 < MAX_ATTEMPTS) {
                Result.retry()
            } else {
                Result.failure(
                    workDataOf(
                        "http_status" to error.httpStatus,
                        "error" to (error.message ?: "수면 세션을 만들 수 없습니다.")
                    )
                )
            }
        } catch (error: IOException) {
            Log.e(TAG, "Sleep session network failure", error)
            if (runAttemptCount + 1 < MAX_ATTEMPTS) Result.retry()
            else Result.failure(workDataOf("error" to (error.message ?: "네트워크 오류")))
        } catch (error: Exception) {
            Log.e(TAG, "Sleep session creation failure", error)
            Result.failure(workDataOf("error" to (error.message ?: "수면 세션 생성 오류")))
        }
    }

    private fun registeredDeviceCode(): String {
        val address = appContext.getSharedPreferences("potch_service", Context.MODE_PRIVATE)
            .getString("registered_potch_address", null)
            ?.replace(":", "")
            ?.uppercase(Locale.US)
        if (!address.isNullOrBlank()) return "potch-$address"

        val androidId = Settings.Secure.getString(
            appContext.contentResolver,
            Settings.Secure.ANDROID_ID
        ).orEmpty().ifBlank { "unknown" }
        return "android-${Build.MODEL}-$androidId".take(50)
    }
}
