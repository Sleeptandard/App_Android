package com.leejang.sleeptandard.Potch

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** Shared access to the active BLE TXT, including when the service has no BLE manager yet. */
internal class PotchDebugLog(
    context: Context,
    private val findExit: (Context, Int, Long) -> ProcessExit? = ::findHistoricalExit
) {
    internal data class ProcessExit(
        val timestamp: Long,
        val reason: Int,
        val status: Int,
        val importance: Int,
        val description: String?
    )

    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences("potch_log_files", Context.MODE_PRIVATE)

    fun start(legacyRecording: Boolean = false): Unit = synchronized(lock) {
        runCatching {
            val current = activeFile()
            if (current != null && preferences.getString(OWNER, null) == processToken) return@synchronized
            if (current == null && !legacyRecording && AlarmLogSessionStore(app).load().none {
                    !it.usesBundle && it.phase != AlarmLogPhase.CLOSED
                }) {
                log(TAG, "event=process_started pid=$pid")
                return@synchronized
            }

            val file = current ?: createFile()
            if (current != null) recordPreviousExit(file)
            append(file, TAG, "event=process_started pid=$pid resumedLog=${current != null}", "I")
            check(preferences.edit()
                .putString(FILE, file.name)
                .putString(OWNER, processToken)
                .putInt(PID, pid)
                .putLong(OWNER_SINCE, System.currentTimeMillis())
                .remove(REPORTED_OWNER)
                .apply { if (current == null) remove(SESSION) }
                .commit())
        }.onFailure(::reportFailure)
        Unit
    }

    fun recoverPreviousExit() = synchronized(lock) {
        runCatching { activeFile()?.let(::recoverExit) }.onFailure(::reportFailure)
        Unit
    }

    fun previousOwnerWasStoppedByUser(sessionId: String): Boolean = synchronized(lock) {
        val owner = preferences.getString(OWNER, null)
        if (owner == null || owner == processToken || preferences.getString(SESSION, null) != sessionId) {
            return@synchronized false
        }
        previousOwnerExit()?.reason == ApplicationExitInfo.REASON_USER_REQUESTED
    }

    fun associateSession(id: String?): Unit = synchronized(lock) {
        bundleSessionId = id?.takeIf { sessionId ->
            AlarmLogSessionStore(app).load().any { it.id == sessionId && it.usesBundle }
        }
        if (preferences.getString(OWNER, null) != processToken ||
            preferences.getString(SESSION, null) == id
        ) return@synchronized
        if (!preferences.edit().putString(SESSION, id).commit()) {
            Log.w(TAG, "Could not save the sleep session ID for debug recovery")
        }
    }

    fun log(tag: String, message: String, level: String = "I", timestamp: Long = System.currentTimeMillis()) =
        synchronized(lock) {
            write(tag, message, level, timestamp, bundleSessionId)
            Unit
        }

    private fun write(tag: String, message: String, level: String, at: Long, sessionId: String?) {
        runCatching {
            val legacy = activeFile()?.takeIf { sessionId == null }
            if (legacy != null) append(legacy, tag, message, level, at)
            else {
                val time = formatTime("yyyy-MM-dd HH:mm:ss.SSS", at)
                val clean = message.replace('\r', ' ').replace('\n', ' ')
                PotchSessionBundles.debug(app, sessionId, "$time $level/$tag: $clean\n")
            }
        }.onFailure(::reportFailure)
    }

    fun connectionEvent(
        event: String,
        detail: String = "",
        flow: String? = null,
        gatt: String? = null,
        session: AlarmLogSession? = null
    ) {
        val sessionId = session?.id ?: bundleSessionId ?: preferences.getString(SESSION, null)
        val message = buildString {
            append("event=$event pid=$pid session=${sessionId ?: "-"}")
            session?.let { append(" revision=${it.revision}") }
            flow?.let { append(" flow=$it") }
            gatt?.let { append(" gatt=$it") }
            if (detail.isNotEmpty()) append(" ").append(detail.replace('\r', ' ').replace('\n', ' '))
        }
        Log.i(CONNECTION_TAG, message)
        synchronized(lock) {
            val bundleId = if (session == null) bundleSessionId else session.id.takeIf { session.usesBundle }
            write(CONNECTION_TAG, message, "I", System.currentTimeMillis(), bundleId)
        }
    }

    fun finish(reason: String, export: (File) -> Unit): Unit = synchronized(lock) {
        if (!preferences.contains(FILE)) return@synchronized
        activeFile()?.let { file ->
            runCatching {
                recordPreviousExit(file)
                append(file, "PotchConnection", "event=finished, message=$reason", "I")
            }.onFailure(::reportFailure)
            export(file)
        }
        check(preferences.edit().remove(FILE).remove(OWNER).remove(PID).remove(OWNER_SINCE)
            .remove(SESSION).remove(REPORTED_OWNER).commit())
    }

    fun path(): String? = synchronized(lock) {
        PotchSessionBundles.workingFile(bundleSessionId, "debug.log")?.absolutePath ?: activeFile()?.absolutePath
    }

    private fun activeFile(): File? = preferences.getString(FILE, null)?.let { name ->
        File(File(app.filesDir, PotchDataLogger.INTERNAL_LOG_DIR_NAME), name)
            .takeIf { it.isFile && !PotchLogExporter.isClosed(app, name) }
    }

    private fun createFile(): File {
        val timestamp = formatTime("yyyyMMdd_HHmmss_SSS", System.currentTimeMillis())
        val directory = File(app.filesDir, PotchDataLogger.INTERNAL_LOG_DIR_NAME).apply { mkdirs() }
        return PotchDataLogger.uniqueTarget(directory, "potch_debug_log_$timestamp.txt").apply {
            writeText("Potch BLE debug log started at $timestamp\n")
        }
    }

    private fun recordPreviousExit(file: File) {
        if (!recoverExit(file)) {
            append(file, TAG, "event=process_exit_unavailable previousPid=${preferences.getInt(PID, 0)} " +
                "session=${preferences.getString(SESSION, null) ?: "-"}", "W")
        }
    }

    private fun recoverExit(file: File): Boolean {
        val owner = preferences.getString(OWNER, null) ?: return true
        if (owner == processToken || preferences.getString(REPORTED_OWNER, null) == owner) return true
        val previousPid = preferences.getInt(PID, 0)
        val exit = previousOwnerExit() ?: return false
        val session = preferences.getString(SESSION, null) ?: "-"
        val description = exit.description?.replace('\n', ' ')?.replace('\r', ' ')?.take(500)
        append(file, TAG, "event=process_exit previousPid=$previousPid session=$session " +
            "exitAt=${formatTime("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", exit.timestamp)} " +
            "exitAtMillis=${exit.timestamp} reason=${exit.reason} status=${exit.status} " +
            "importance=${exit.importance} reasonName=${exitReasonName(exit.reason)} " +
            "description=${description ?: "-"}", "W")
        check(preferences.edit().putString(REPORTED_OWNER, owner).commit())
        return true
    }

    private fun previousOwnerExit(): ProcessExit? {
        val previousPid = preferences.getInt(PID, 0)
        val since = preferences.getLong(OWNER_SINCE, 0L)
        if (previousPid <= 0 || since <= 0L) return null
        return runCatching { findExit(app, previousPid, since) }.onFailure(::reportFailure).getOrNull()
    }

    private fun append(file: File, tag: String, message: String, level: String, timestamp: Long = System.currentTimeMillis()) {
        val time = formatTime("yyyy-MM-dd HH:mm:ss.SSS", timestamp)
        file.appendText("$time $level/$tag: $message\n")
    }

    private companion object {
        const val TAG = "PotchDebugLog"
        const val CONNECTION_TAG = "PotchConnection"
        const val FILE = "ble_file"
        const val OWNER = "ble_owner"
        const val OWNER_SINCE = "ble_owner_since"
        const val PID = "ble_owner_pid"
        const val SESSION = "ble_owner_session"
        const val REPORTED_OWNER = "ble_reported_owner"
        val lock = Any()
        @Volatile var bundleSessionId: String? = null
        val processToken: String = UUID.randomUUID().toString()
        val pid: Int = Process.myPid()

        fun formatTime(pattern: String, millis: Long): String =
            SimpleDateFormat(pattern, Locale.US).format(Date(millis))

        fun exitReasonName(reason: Int): String = when (reason) {
            ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
            ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
            ApplicationExitInfo.REASON_CRASH -> "CRASH"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
            ApplicationExitInfo.REASON_ANR -> "ANR"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
            ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
            ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
            else -> "-"
        }

        fun findHistoricalExit(context: Context, pid: Int, since: Long): ProcessExit? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
            val manager = context.getSystemService(ActivityManager::class.java) ?: return null
            return manager.getHistoricalProcessExitReasons(context.packageName, pid, 8)
                .filter { it.timestamp >= since && it.processName == context.packageName }
                .minByOrNull { it.timestamp }
                ?.let { exit: ApplicationExitInfo ->
                    ProcessExit(exit.timestamp, exit.reason, exit.status, exit.importance, exit.description)
                }
        }

        fun reportFailure(error: Throwable) {
            Log.e(TAG, "Potch debug log write or recovery failed", error)
        }
    }
}

internal data class PotchRecoveryTrace(
    val source: String,
    val id: String = newPotchConnectionId(),
    val requestedAt: Long = System.currentTimeMillis()
)

internal fun newPotchConnectionId(): String = UUID.randomUUID().toString().substring(0, 12)
