package com.leejang.sleeptandard.Potch

import android.content.Context
import android.os.Build
import android.util.AtomicFile
import android.util.Log
import com.leejang.sleeptandard.BuildConfig
import com.leejang.sleeptandard.ClassFile.AlarmScheduler
import com.leejang.sleeptandard.Prefs.UserInfoPreferences
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.IDN
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.Normalizer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal const val POTCH_EVENT_HEADER =
    "timestamp_ms,time_iso,elapsed_s,record_type,event_code,model_id,aic_score,threshold_theta," +
        "sleep_stage,p_deep_n3,p_rem,p_light,p_arousal,is_deep_veto,deep_depth,concordance,hr_bpm,resp_rr," +
        "imu_act_10s_mg,sqi_ecg,sqi_ppg,ble_connected,lead_off,alarm_target_iso,window_progress_u,detail\n"

/** All v2 file writers and export snapshots share the same session lock. */
internal object PotchSessionBundles {
    const val MODEL = "android_pre_aic"
    const val ANDROID_AIC_MODEL = "androidAIC_v1.0"
    private const val MANIFEST = "manifest.json"
    private const val EVENTS = "events.csv"
    private const val RAW = "raw.bin"
    private const val FEATURES = "features_1hz.csv"
    private const val STABILITY = "stability_episodes.csv"
    private const val DEBUG = "debug.log"
    private const val TAG = "PotchSessionBundles"
    private val bundleName = Regex("""\d{8}_\d{6}_[a-z0-9-]+_and_[a-f0-9]{6}""")
    private val subjectSeparators = Regex("""[^\p{L}\p{N}-]+""")
    private val folderTime = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.US)
    private val eventTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val targetTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US)
    private val fileNames = mapOf("raw" to RAW, "events" to EVENTS, "features_1hz" to FEATURES,
        "stability_episodes" to STABILITY, "debug_log" to DEBUG)
    private val active = mutableMapOf<String, Bundle>()

    private class Bundle(
        val directory: File,
        val manifest: JSONObject,
        val research: Boolean = false,
        val diagnostics: Boolean = false
    ) {
        var raw: FileOutputStream? = null
        var rawPacketsSinceSync = 0
        var lastEventTimestamp = 0L
        var lastFeatureTimestamp = 0L
        var endEventTimestamp: Long? = null
        val status: String get() = manifest.getString("status")
        val timing: JSONObject get() = manifest.getJSONObject("timing")
        val files: JSONObject get() = manifest.getJSONObject("files")
        val outcome: JSONObject get() = manifest.getJSONObject("outcome")
        val sessionId: String get() = manifest.getString("session_id")
        val zone: ZoneId get() = ZoneId.of(timing.getString("timezone"))
        fun file(name: String) = File(directory, name)
    }

    fun settings(context: Context) =
        context.applicationContext.getSharedPreferences("potch_bundle_settings", Context.MODE_PRIVATE)

    fun subjectId(context: Context): String {
        val nickname = UserInfoPreferences(context.applicationContext).loadNickname()
        val subject = Normalizer.normalize(nickname, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT).replace(subjectSeparators, "-").trim('-')
        if (subject.isEmpty()) return "unassigned"
        return try {
            IDN.toASCII(subject, IDN.ALLOW_UNASSIGNED or IDN.USE_STD3_ASCII_RULES)
        } catch (_: IllegalArgumentException) {
            // Some mixed-script nicknames cannot be encoded as a single IDN label.
            subject.toByteArray().joinToString("", prefix = "u-") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
        }
    }

    private fun root(context: Context) = File(context.applicationContext.filesDir, "SleepSessions")

    private fun format(at: Long, formatter: DateTimeFormatter, zone: ZoneId): String =
        formatter.format(Instant.ofEpochMilli(at).atZone(zone))

    private fun Bundle.save() = replace(file(MANIFEST), (manifest.toString(2) + "\n").toByteArray())

    private fun replace(file: File, bytes: ByteArray) {
        val atomic = AtomicFile(file)
        val stream = atomic.startWrite()
        try {
            stream.write(bytes)
            stream.fd.sync()
            atomic.finishWrite(stream)
        } catch (failure: Exception) {
            atomic.failWrite(stream)
            throw failure
        }
    }

    private fun directories(context: Context): List<File> = root(context).listFiles()
        .orEmpty().filter { it.isDirectory && bundleName.matches(it.name) }

    private fun readBundle(directory: File): Bundle? = runCatching {
        Bundle(directory, JSONObject(AtomicFile(File(directory, MANIFEST)).readFully().toString(Charsets.UTF_8)))
    }.getOrNull()

    private fun find(context: Context, sessionId: String): Bundle? = active[sessionId]
        ?: directories(context).firstNotNullOfOrNull { readBundle(it)?.takeIf { b -> b.sessionId == sessionId } }

    private fun open(context: Context, session: AlarmLogSession): Bundle {
        check(session.usesBundle && session.phase != AlarmLogPhase.CLOSED)
        val zone = ZoneId.systemDefault().rules.getOffset(Instant.ofEpochMilli(session.startedAtMillis))
        val prefs = settings(context)
        val subject = subjectId(context)
        val stamp = format(session.startedAtMillis, folderTime, zone)
        val directory = File(root(context), "${stamp}_${subject}_and_${session.id.take(6)}")
        check(directory.mkdirs() || directory.isDirectory)
        check(readBundle(directory) == null)
        val none = JSONObject.NULL
        val manifest = JSONObject()
            .put("schema_version", "2.0")
            .put("session_id", session.id).put("status", "active").put("subject_id", subject)
            .put("session_type", "alarm").put("platform", "and")
            .put("os_version", Build.VERSION.RELEASE).put("device_model", Build.MODEL)
            .put("app_version", BuildConfig.VERSION_NAME).put("app_build", BuildConfig.VERSION_CODE.toString())
            .put("hardware", JSONObject().put("model", "none").put("fw_version", none).put("ble_name", none))
            .put("algorithm", JSONObject().put("dp_version", "none").put("model_id", MODEL)
                .put("smart_wake_window_min", AlarmScheduler.MONITORING_WINDOW_MILLIS / 60_000)
                .put("grace_duration_s", AlarmLogSession.POST_ALARM_MILLIS / 1000))
            .put("timing", JSONObject().put("start_ts_ms", session.startedAtMillis).put("end_ts_ms", none)
                .put("timezone", if (zone.totalSeconds == 0) "+00:00" else zone.id)
                .put("alarm_target_iso", format(session.targetTimeMillis, targetTime, zone)))
            .put("outcome", JSONObject().put("end_reason", none).put("trigger_code", none)
                .put("trigger_kind", none).put("trigger_ts_ms", none).put("wake_freshness_1to5", none)
                .put("ble_drops", 0).put("ble_down_s", 0.0))
            .put("files", JSONObject().apply { fileNames.forEach { (key, name) -> put(key, if (name == EVENTS) EVENTS else none) } })
        val bundle = Bundle(directory, manifest, prefs.getBoolean("research", false), prefs.getBoolean("debug", true))
        bundle.save()
        active[session.id] = bundle
        return bundle
    }

    @Synchronized
    fun event(
        context: Context, session: AlarmLogSession, code: String, at: Long, allowFinished: Boolean,
        start: (Long, ZoneId) -> String, row: (Long, ZoneId) -> String
    ): Boolean {
        val bundle = active[session.id] ?: if (allowFinished) {
            find(context, session.id)?.takeIf { it.status in setOf("completed", "recovered") } ?: return false
        } else {
            if (code != "ALARM_SET") return false
            open(context, session)
        }
        val file = bundle.file(EVENTS)
        if (file.length() == 0L) replace(file, (POTCH_EVENT_HEADER + start(session.startedAtMillis, bundle.zone)).toByteArray())
        if (bundle.lastEventTimestamp == 0L) bundle.lastEventTimestamp = lastLine(file).substringBefore(',').toLongOrNull() ?: 0L
        val ts = maxOf(at, bundle.lastEventTimestamp, session.startedAtMillis)
        FileOutputStream(file, true).use {
            it.write(row(ts, bundle.zone).toByteArray())
            if (code != "SNAPSHOT") it.fd.sync()
        }
        bundle.lastEventTimestamp = ts
        if (code == "SESSION_END") bundle.endEventTimestamp = ts
        if (code == "ALARM_SET") {
            bundle.timing.put("alarm_target_iso", format(session.targetTimeMillis, targetTime, bundle.zone))
            bundle.save()
        }
        return true
    }

    @Synchronized
    fun raw(sessionId: String, at: Long, packet: ByteArray, deviceName: String?): Boolean {
        val encoded = PotchV640RawLog.encodeRecord(at, packet) ?: return false
        val bundle = active[sessionId] ?: return false
        val file = bundle.file(RAW)
        val first = bundle.files.isNull("raw")
        val output = bundle.raw ?: run {
            PotchV640RawLog.prepareForAppend(file)
            FileOutputStream(file, true).also { bundle.raw = it }
        }
        try {
            output.write(encoded)
            if (first || ++bundle.rawPacketsSinceSync >= 180) {
                output.fd.sync()
                bundle.rawPacketsSinceSync = 0
            }
        } catch (failure: Exception) {
            runCatching { output.close() }
            bundle.raw = null
            throw failure
        }
        if (first) {
            identifyV640(bundle, deviceName)
            bundle.save()
        }
        return first
    }

    private fun identifyV640(bundle: Bundle, deviceName: String?) {
        bundle.manifest.getJSONObject("hardware").put("model", "v640")
            .put("ble_name", deviceName ?: JSONObject.NULL)
        bundle.manifest.getJSONObject("algorithm").put("dp_version", "android_dp_v1")
        bundle.files.put("raw", RAW)
    }

    @Synchronized
    fun features(sessionId: String, at: Long, frame: V640DpFrame, state: ArousalState) {
        val bundle = active[sessionId]?.takeIf { it.research } ?: return
        val ts = maxOf(at, bundle.lastFeatureTimestamp)
        val file = bundle.file(FEATURES)
        if (file.length() == 0L) replace(file, PotchBundleFeatures.header.toByteArray())
        file.appendText(PotchBundleFeatures.row(ts, frame, state))
        bundle.lastFeatureTimestamp = ts
        if (bundle.files.isNull("features_1hz")) {
            bundle.files.put("features_1hz", FEATURES)
            bundle.save()
        }
    }

    @Synchronized
    fun stability(sessionId: String, header: String, row: String, episodeId: String) {
        val bundle = active[sessionId] ?: return
        val file = bundle.file(STABILITY)
        val rows = if (file.isFile) file.readLines().drop(1).toMutableList() else mutableListOf()
        val index = rows.indexOfFirst { it.split(',', limit = 4).getOrNull(2) == episodeId }
        if (index >= 0) rows[index] = row else rows.add(row)
        replace(file, (header.trimStart('\uFEFF').trimEnd('\r', '\n') + "\n" + rows.joinToString("\n", postfix = "\n")).toByteArray())
        if (bundle.files.isNull("stability_episodes")) {
            bundle.files.put("stability_episodes", STABILITY)
            bundle.save()
        }
    }

    @Synchronized
    fun debug(context: Context, sessionId: String?, line: String) {
        val bundle = active[sessionId]
        if (bundle == null) {
            val file = File(File(context.applicationContext.filesDir, "diagnostics"), "ble_diagnostics.log")
            file.parentFile?.mkdirs()
            if (file.length() > 512 * 1024L) {
                Files.move(file.toPath(), File(file.parentFile, "ble_diagnostics.previous.log").toPath(),
                    StandardCopyOption.REPLACE_EXISTING)
            }
            file.appendText(line)
        } else if (bundle.diagnostics) {
            bundle.file(DEBUG).appendText(line)
            if (bundle.files.isNull("debug_log")) {
                bundle.files.put("debug_log", DEBUG)
                bundle.save()
            }
        }
    }

    @Synchronized
    fun workingFile(sessionId: String?, filename: String): File? = active[sessionId]?.file(filename)?.takeIf(File::isFile)

    @Synchronized
    fun outcome(context: Context, sessionId: String, androidAic: Boolean = false, update: (JSONObject) -> Unit) {
        val bundle = find(context, sessionId) ?: return
        runCatching {
            update(bundle.outcome)
            if (androidAic) bundle.manifest.getJSONObject("algorithm").put("model_id", ANDROID_AIC_MODEL)
            bundle.save()
            if (bundle.status in setOf("completed", "recovered")) PotchLogExporter.enqueueUpdated(context, "${bundle.directory.name}.zip")
        }.onFailure { Log.e(TAG, "Could not update outcome for $sessionId", it) }
    }

    @Synchronized
    fun finish(context: Context, session: AlarmLogSession): Boolean {
        val bundle = active[session.id] ?: return true
        return runCatching {
            bundle.raw?.let { it.fd.sync(); it.close() }
            bundle.raw = null
            val end = bundle.endEventTimestamp ?: return false
            complete(context, bundle, end, recovered = false)
            active.remove(session.id)
            true
        }.getOrElse {
            Log.e(TAG, "Could not finalize ${session.id}", it)
            false
        }
    }

    @Synchronized
    fun recoverInterrupted(context: Context) {
        for (directory in directories(context)) {
            val bundle = readBundle(directory) ?: continue
            if (bundle.status != "active" || active.containsKey(bundle.sessionId)) continue
            runCatching {
                val events = bundle.file(EVENTS)
                val raw = bundle.file(RAW)
                val rawTs = if (raw.isFile) PotchV640RawLog.prepareForAppend(raw) else null
                val eventTail = lastLine(events, repair = true)
                val featureTs = lastLine(bundle.file(FEATURES), repair = true).substringBefore(',').toLongOrNull()
                lastLine(bundle.file(DEBUG), repair = true)
                val eventTs = eventTail.substringBefore(',').toLongOrNull()
                val started = bundle.timing.getLong("start_ts_ms")
                val end = maxOf(started, eventTs ?: 0L, rawTs ?: 0L, featureTs ?: 0L)
                val terminalCode = eventTail.split(',', limit = 6).getOrNull(4)
                if (eventTs == null) {
                    replace(events, (POTCH_EVENT_HEADER + recoveryRow(bundle, started,
                        "SESSION_START", "mode=alarm;hw=none;paired_bin=none")).toByteArray())
                }
                if (rawTs != null && bundle.files.isNull("raw")) identifyV640(bundle, null)
                val recordedEnd = recoverEventOutcome(bundle, end, raw.takeIf { rawTs != null })
                if (recordedEnd == null) {
                    if (terminalCode != "SESSION_RECOVERED") {
                        FileOutputStream(events, true).use {
                            it.write(recoveryRow(bundle, end, "SESSION_RECOVERED", "note=recovered_on_launch").toByteArray())
                            it.fd.sync()
                        }
                    }
                    bundle.outcome.put("end_reason", "recovered_on_launch")
                }
                complete(context, bundle, recordedEnd ?: end, recovered = recordedEnd == null)
            }.onFailure { Log.e(TAG, "Could not recover ${directory.name}", it) }
        }
    }

    private fun recoverEventOutcome(bundle: Bundle, end: Long, raw: File?): Long? {
        var disconnectedAt: Long? = null
        var down = 0L
        var drops = 0
        var endAt: Long? = null
        var rawStarted = false
        val events = bundle.file(EVENTS)
        events.useLines { lines ->
            lines.forEach { line ->
                val fields = line.split(',', limit = 6)
                val at = fields.firstOrNull()?.toLongOrNull() ?: return@forEach
                when (fields.getOrNull(4)) {
                    "RAW_STARTED" -> rawStarted = true
                    "BLE_DISCONNECTED" -> if (disconnectedAt == null) {
                        disconnectedAt = at
                        drops++
                    }
                    "BLE_RECONNECTED" -> {
                        disconnectedAt?.let { down += (at - it).coerceAtLeast(0L) }
                        disconnectedAt = null
                    }
                    "SMART_WAKE_TRIGGERED", "DEADLINE_ALARM_TRIGGERED" -> {
                        val code = fields[4]
                        if (fields.getOrNull(5)?.substringBefore(',') == ANDROID_AIC_MODEL) {
                            bundle.manifest.getJSONObject("algorithm").put("model_id", ANDROID_AIC_MODEL)
                        }
                        bundle.outcome.put("trigger_code", code).put("trigger_ts_ms", at)
                            .put("trigger_kind", if (code == "SMART_WAKE_TRIGGERED") "Threshold" else "DeadlineFallback")
                    }
                    "WAKE_FEEDBACK" -> line.substringAfterLast("freshness=").toIntOrNull()?.let {
                        bundle.outcome.put("wake_freshness_1to5", it)
                    }
                    "SESSION_END" -> {
                        endAt = at
                        bundle.outcome.put("end_reason", line.substringAfter("reason=", "normal").substringBefore(';'))
                    }
                }
            }
        }
        disconnectedAt?.let { down += ((endAt ?: end) - it).coerceAtLeast(0L) }
        bundle.outcome.put("ble_drops", drops).put("ble_down_s", kotlin.math.round(down / 100.0) / 10.0)
        if (raw != null && !rawStarted && endAt == null) {
            val firstPacket = RandomAccessFile(raw, "r").use {
                it.seek(PotchV640RawLog.HEADER_SIZE.toLong())
                java.lang.Long.reverseBytes(it.readLong())
            }
            val delay = (firstPacket - bundle.timing.getLong("start_ts_ms")).coerceAtLeast(0L)
            FileOutputStream(events, true).use {
                it.write(recoveryRow(bundle, end, "RAW_STARTED", "paired_bin=raw.bin;first_pkt_delay_ms=$delay").toByteArray())
                it.fd.sync()
            }
        }
        return endAt
    }

    private fun complete(context: Context, bundle: Bundle, end: Long, recovered: Boolean) {
        val hasRaw = bundle.file(RAW).length() > PotchV640RawLog.HEADER_SIZE
        val aborted = !hasRaw && end - bundle.timing.getLong("start_ts_ms") < 10_000L
        if (!hasRaw) bundle.file(RAW).delete()
        for ((key, filename) in fileNames) {
            bundle.files.put(key, if (bundle.file(filename).length() > 0L) filename else JSONObject.NULL)
        }
        bundle.timing.put("end_ts_ms", end)
        bundle.manifest.put("status", if (aborted) "aborted" else if (recovered) "recovered" else "completed")
        try {
            bundle.save()
        } catch (error: Exception) {
            bundle.manifest.put("status", "active")
            throw error
        }
        if (aborted) {
            runCatching {
                val target = File(root(context), "aborted").apply { mkdirs() }
                Files.move(bundle.directory.toPath(), File(target, bundle.directory.name).toPath())
            }.onFailure { Log.e(TAG, "Aborted bundle could not be moved", it) }
        } else {
            runCatching { PotchLogExporter.enqueue(context, "${bundle.directory.name}.zip") }
                .onFailure { Log.e(TAG, "Could not queue bundle export", it) }
        }
    }

    private fun recoveryRow(bundle: Bundle, end: Long, code: String, detail: String): String {
        val elapsed = (end - bundle.timing.getLong("start_ts_ms")) / 1000.0
        val prefix = listOf(end.toString(), format(end, eventTime, bundle.zone),
            String.format(Locale.US, "%.3f", elapsed), "EVENT", code, if (code == "SESSION_RECOVERED") "none" else MODEL)
        return (prefix + List(15) { "" } + listOf("0", "0", bundle.timing.optString("alarm_target_iso"), "", detail))
            .joinToString(",", postfix = "\n")
    }

    private fun lastLine(file: File, repair: Boolean = false): String {
        if (!file.isFile) return ""
        return RandomAccessFile(file, if (repair) "rw" else "r").use {
            var end = it.length() - 1
            while (end >= 0) {
                it.seek(end)
                if (it.read() == '\n'.code) break
                end--
            }
            if (repair && end + 1 != it.length()) it.setLength(end + 1)
            if (end < 0) return@use ""
            var start = end - 1
            while (start >= 0) {
                it.seek(start)
                if (it.read() == '\n'.code) break
                start--
            }
            it.seek(start + 1)
            it.readLine().orEmpty().removeSuffix("\r")
        }
    }

    @Synchronized
    fun list(context: Context): List<InternalPotchLogFile> = directories(context).mapNotNull { directory ->
        val bundle = readBundle(directory)?.takeIf { it.status in setOf("completed", "recovered") } ?: return@mapNotNull null
        InternalPotchLogFile("${directory.name}.zip", directory.absolutePath,
            directory.listFiles().orEmpty().filter(File::isFile).sumOf(File::length), bundle.timing.optLong("end_ts_ms"))
    }

    @Synchronized
    fun delete(context: Context, name: String): Boolean =
        exportableBundle(context, name)?.directory?.deleteRecursively() == true

    private fun exportableBundle(context: Context, name: String): Bundle? {
        if (!name.endsWith(".zip") || !bundleName.matches(name.removeSuffix(".zip"))) return null
        return readBundle(File(root(context), name.removeSuffix(".zip")))?.takeIf { it.status in setOf("completed", "recovered") }
    }

    private data class ArchiveMember(val name: String, val input: FileInputStream, val length: Long)

    /** Capture file handles and lengths together so feedback and the manifest belong to one ZIP revision. */
    internal fun writeZip(context: Context, name: String, zip: File): Boolean {
        val snapshot = mutableListOf<ArchiveMember>()
        try {
            synchronized(this) {
                val bundle = exportableBundle(context, name) ?: return false
                val files = listOf(MANIFEST) + fileNames.filter { (key, filename) ->
                    bundle.files.optString(key) == filename
                }.values
                for (filename in files) {
                    val input = FileInputStream(bundle.file(filename))
                    val length = input.channel.size()
                    snapshot += ArchiveMember("${bundle.directory.name}/$filename", input, length)
                    check(length > 0L) { "Empty bundle file $filename" }
                }
            }
            ZipOutputStream(FileOutputStream(zip).buffered()).use { output ->
                val buffer = ByteArray(64 * 1024)
                for (member in snapshot) {
                    output.putNextEntry(ZipEntry(member.name))
                    var remaining = member.length
                    while (remaining > 0L) {
                        val read = member.input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                        check(read > 0) { "Incomplete bundle file ${member.name}" }
                        output.write(buffer, 0, read)
                        remaining -= read
                    }
                    output.closeEntry()
                }
            }
            return true
        } finally {
            snapshot.forEach { runCatching { it.input.close() } }
        }
    }

    fun export(context: Context, name: String, previous: String?): String? {
        val staging = Files.createTempDirectory(context.cacheDir.toPath(), "potch-export-").toFile()
        val zip = File(staging, name.substringAfterLast('/').substringAfterLast('\\'))
        try {
            if (!writeZip(context, name, zip)) return null
            return PotchDataLogger.exportFileToDownloads(context, zip, previous)
        } finally {
            zip.delete()
            staging.delete()
        }
    }
}
