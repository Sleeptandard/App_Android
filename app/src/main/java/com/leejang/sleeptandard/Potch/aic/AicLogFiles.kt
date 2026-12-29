package com.leejang.sleeptandard.Potch.aic

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import com.leejang.sleeptandard.ClassFile.AlarmReservation
import com.leejang.sleeptandard.Prefs.AlarmPreferences
import java.io.File
import java.io.RandomAccessFile
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class AicLogEntry(
    val key: String, val targetMs: Long, val modifiedMs: Long, val size: Long, val active: Boolean
)

internal data class AicLogRow(
    val booking: AlarmReservation,
    val event: String,
    val reason: String,
    val at: Long,
    val mono: Long,
    val observation: Observation? = null,
    val threshold: Double? = null,
    val tick: Long? = null,
    val audio: Boolean? = null,
    val vibration: Boolean? = null,
    val audioMs: Long? = null,
    val vibrationMs: Long? = null,
    val zone: ZoneId = ZoneId.systemDefault()
) {
    fun csv(): String {
        val o = observation
        val scores = o?.scores
        val q = o?.q
        val stage = scores?.let { StageEstimate(o.route, it).stage }
        val target = booking.target
        val cells = listOf(
            "1", "androidAIC_v1.0", event, reason,
            DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(Instant.ofEpochMilli(at).atZone(zone)),
            at, mono, booking.armedAt, target, target - WINDOW_MS, at - target,
            at in (target - WINDOW_MS) until target, o?.boundaryS, o?.elapsedS, o?.readyMs,
            tick?.let { mono - it }, o?.status, o?.route, o?.consecutive, stage,
            *(Array(5) { scores?.get(it) }), q, threshold,
            if (q != null && threshold != null) q >= threshold else null,
            audio, vibration, audioMs, vibrationMs
        )
        // Only internal enum-like codes and numeric fields, never user text or reservation tokens.
        require(event.matches(CODE) && reason.matches(CODE))
        return cells.joinToString(",", postfix = "\n") { it?.toString().orEmpty() }
    }

    companion object {
        private val CODE = Regex("[a-zA-Z0-9_]*")
        const val HEADER = "schema,model,event,reason,local_time,at_ms,monotonic_ms,armed_ms,target_ms," +
            "window_start_ms,relative_ms,in_window,boundary_s,elapsed_s,ready_ms,processing_ms,status," +
            "route,consecutive,stage,score_w,score_n1,score_n2,score_n3,score_rem,q,theta,met_threshold," +
            "audio_started,vibration_requested,audio_started_ms,vibration_requested_ms\n"
    }
}

/** Accessed serially. A crash can leave an incomplete final line, never reuse it. */
internal class AicLogStore(private val root: File) {
    private val keyPattern = Regex("[0-9]+_[a-fA-F0-9-]{36}")
    private fun file(key: String): File {
        require(key.matches(keyPattern))
        return File(File(root, key), "androidAIC_v1_log.csv")
    }

    fun append(row: AicLogRow) {
        val dest = file("${row.booking.target}_${row.booking.token}")
        val line = row.csv()
        dest.parentFile!!.mkdirs()
        RandomAccessFile(dest, "rw").use { out ->
            var end = out.length()
            while (end > 0) {
                out.seek(end - 1)
                if (out.read() == 10) break
                end--
            }
            if (end != out.length()) out.setLength(end)
            out.seek(end)
            if (end == 0L) out.write(AicLogRow.HEADER.toByteArray())
            out.write(line.toByteArray())
            out.fd.sync()
        }
    }

    fun list(activeToken: String): List<AicLogEntry> = root.listFiles().orEmpty().mapNotNull { dir ->
        val key = dir.name
        if (!key.matches(keyPattern)) return@mapNotNull null
        val csv = file(key)
        if (!csv.isFile) return@mapNotNull null
        AicLogEntry(key, key.substringBefore('_').toLongOrNull() ?: return@mapNotNull null,
            csv.lastModified(), csv.length(), key.substringAfter('_') == activeToken)
    }.sortedByDescending { it.modifiedMs }

    fun delete(entry: AicLogEntry, activeToken: String): Boolean {
        if (entry.active || entry.key.substringAfter('_') == activeToken) return false
        val csv = file(entry.key)
        if (!csv.delete()) return false
        csv.parentFile?.delete() // Only if empty.
        return true
    }

    fun snapshot(entry: AicLogEntry): ByteArray {
        val bytes = file(entry.key).readBytes()
        val end = bytes.lastIndexOf(10.toByte()) + 1
        require(end > AicLogRow.HEADER.length)
        return if (end == bytes.size) bytes else bytes.copyOf(end)
    }
}

/** Private, excluded from backup, Potch bundles and automatic CSV uploads. */
internal object AicLogFiles {
    private val writer = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + writer)
    // Access only on writer. An in-flight early attempt may finish after the user deleted its log.
    private val deleted = mutableSetOf<String>()
    private fun store(context: Context) = AicLogStore(File(context.noBackupFilesDir, "androidAIC"))

    fun record(
        context: Context, booking: AlarmReservation, event: String, reason: String = "",
        observation: Observation? = null, threshold: Double? = null, tick: Long? = null,
        audio: Boolean? = null, vibration: Boolean? = null,
        audioMs: Long? = null, vibrationMs: Long? = null,
        at: Long = System.currentTimeMillis()
    ) {
        if (booking.token.isEmpty()) return
        runCatching {
            val app = context.applicationContext
            val row = AicLogRow(booking, event, reason, at, SystemClock.elapsedRealtime(),
                observation, threshold, tick, audio, vibration, audioMs, vibrationMs)
            scope.launch {
                if (booking.token in deleted) return@launch
                runCatching { store(app).append(row) }
                    .onFailure { Log.w("AicLog", "Could not append local event") }
            }
        }
    }

    fun afterWrites(done: () -> Unit) {
        scope.launch { done() }
    }

    suspend fun list(context: Context) = withContext(writer) {
        store(context).list(AlarmPreferences(context).token())
    }

    suspend fun delete(context: Context, entry: AicLogEntry) = withContext(writer) {
        store(context).delete(entry, AlarmPreferences(context).token()).also {
            if (it) deleted.add(entry.key.substringAfter('_'))
        }
    }

    suspend fun export(context: Context, entry: AicLogEntry, uri: Uri): Boolean = withContext(Dispatchers.IO) {
        // Snapshot before opening the user-selected provider. A slow destination cannot stall logging.
        val data = withContext(writer) { store(context).snapshot(entry) }
        context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(data) } != null
    }
}
