package com.leejang.sleeptandard.Potch

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal sealed class PotchAlarmCsvFormat(
    val filePrefix: String,
    private val preferenceKeyPrefix: String,
    vararg columns: String
) {
    val columns = columns.toList()
    val header = columns.joinToString(",", prefix = "timestamp,", postfix = "\n")
    private val headerBytes = header.toByteArray(Charsets.UTF_8)

    fun preferenceKey(sessionId: String): String = "${preferenceKeyPrefix}_$sessionId"

    fun fileName(alarmSetAtMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val stamp = nameFormat.format(Instant.ofEpochMilli(alarmSetAtMillis).atZone(zone))
        return "${filePrefix}_$stamp.csv"
    }

    protected fun encodeValues(phoneTimeMillis: Long, values: List<Double?>): ByteArray =
        values.joinToString(",", prefix = "$phoneTimeMillis,", postfix = "\n") { value ->
            value?.takeIf { it.isFinite() }?.toString().orEmpty()
        }.toByteArray(Charsets.UTF_8)

    /** Keep complete rows after process death or a partial write. */
    fun prepareForAppend(file: File) {
        RandomAccessFile(file, "rw").use { log ->
            val existingPrefix = ByteArray(minOf(log.length(), headerBytes.size.toLong()).toInt())
            log.readFully(existingPrefix)
            if (!existingPrefix.contentEquals(headerBytes.copyOf(existingPrefix.size))) {
                throw IOException("Unexpected $filePrefix CSV header")
            }
            if (existingPrefix.size < headerBytes.size) {
                log.write(headerBytes, existingPrefix.size, headerBytes.size - existingPrefix.size)
                return
            }
            var lastByte = log.length() - 1
            while (lastByte >= headerBytes.lastIndex) {
                log.seek(lastByte)
                if (log.readByte().toInt() == '\n'.code) break
                lastByte--
            }
            log.setLength(lastByte + 1)
        }
    }

    private companion object {
        val nameFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("yyMMdd_HHmmss", Locale.ROOT)
    }
}
