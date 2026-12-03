package com.leejang.sleeptandard.Potch

import android.content.Context
import android.util.Log
import java.io.File
import java.util.concurrent.Executors

/** Export survives service teardown; failed exports remain retryable. */
object PotchLogExporter {
    private val executor = Executors.newSingleThreadExecutor()
    private val lock = Any()

    fun isClosed(context: Context, name: String): Boolean = synchronized(lock) {
        val prefs = context.applicationContext.getSharedPreferences("potch_log_exports", Context.MODE_PRIVATE)
        name in prefs.getStringSet("pending", emptySet()).orEmpty() ||
            name in prefs.getStringSet("completed", emptySet()).orEmpty()
    }

    fun enqueue(context: Context, name: String) {
        val app = context.applicationContext
        synchronized(lock) {
            val prefs = app.getSharedPreferences("potch_log_exports", Context.MODE_PRIVATE)
            if (name in prefs.getStringSet("completed", emptySet()).orEmpty()) return
            val pending = prefs.getStringSet("pending", emptySet()).orEmpty() + name
            check(prefs.edit().putStringSet("pending", pending).commit())
        }
        retryPending(app)
    }

    /** Wake feedback can arrive after the session event file has already been exported. */
    fun enqueueUpdated(context: Context, name: String) {
        val app = context.applicationContext
        synchronized(lock) {
            val prefs = app.getSharedPreferences("potch_log_exports", Context.MODE_PRIVATE)
            val pending = prefs.getStringSet("pending", emptySet()).orEmpty() + name
            val generation = "update:$name"
            check(prefs.edit().putStringSet("pending", pending).putLong(generation, prefs.getLong(generation, 0L) + 1).commit())
        }
        retryPending(app)
    }

    fun retryPending(context: Context) {
        val app = context.applicationContext
        executor.execute {
            val prefs = app.getSharedPreferences("potch_log_exports", Context.MODE_PRIVATE)
            val names = synchronized(lock) { prefs.getStringSet("pending", emptySet()).orEmpty().toList() }
            names.forEach { name ->
                // File copies must not hold the lock used by BLE/main-thread enqueue calls.
                val generationKey = "update:$name"
                val targetKey = "download:$name"
                val (generation, destination) = synchronized(lock) {
                    prefs.getLong(generationKey, 0L) to prefs.getString(targetKey, null)
                }
                val export = runCatching {
                    val source = File(File(app.filesDir, PotchDataLogger.INTERNAL_LOG_DIR_NAME), name)
                    if (source.isFile) PotchDataLogger.exportFileToDownloads(app, source, destination) else null
                }.getOrNull()
                if (export != null) synchronized(lock) {
                    val editor = prefs.edit()
                    if (name.startsWith("potch640_events_") || name.startsWith("potch_events_")) {
                        editor.putString(targetKey, export)
                    }
                    if (generation == prefs.getLong(generationKey, 0L)) {
                        val pending = prefs.getStringSet("pending", emptySet()).orEmpty() - name
                        val completed = prefs.getStringSet("completed", emptySet()).orEmpty() + name
                        editor.putStringSet("pending", pending).putStringSet("completed", completed)
                    }
                    editor.commit()
                }
                else Log.e("PotchLogExporter", "Export pending; internal file retained: $name")
            }
        }
    }
}
