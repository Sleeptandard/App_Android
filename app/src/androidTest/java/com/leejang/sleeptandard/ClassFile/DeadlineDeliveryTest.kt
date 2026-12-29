package com.leejang.sleeptandard.ClassFile

import android.app.NotificationManager
import android.net.Uri
import java.io.File
import com.leejang.sleeptandard.Potch.aic.AicLogFiles
import android.app.PendingIntent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import com.leejang.sleeptandard.Potch.V640DpFrame
import com.leejang.sleeptandard.Potch.aic.AicFrame
import com.leejang.sleeptandard.Potch.aic.AicModel
import com.leejang.sleeptandard.Potch.aic.AndroidAic
import com.leejang.sleeptandard.Potch.aic.Observation
import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.leejang.sleeptandard.Prefs.AlarmPreferences
import java.util.UUID
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt in only on the isolated, offline DEV-004 emulator. No physical output. */
@RunWith(AndroidJUnit4::class)
class DeadlineDeliveryTest {
    private fun readExport(booking: AlarmReservation): List<Map<String, String>> = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val entry = AicLogFiles.list(app).single { it.key.endsWith(booking.token) }
        assertTrue(entry.active)
        assertFalse(AicLogFiles.delete(app, entry))
        val file = File.createTempFile("aic_snapshot", ".csv", app.cacheDir)
        try {
            assertTrue(AicLogFiles.export(app, entry, Uri.fromFile(file)))
            val lines = file.readLines()
            val header = lines.first().split(',')
            lines.drop(1).map { line ->
                assertFalse(line.contains(booking.token))
                val values = line.split(',')
                assertEquals(header.size, values.size)
                header.zip(values).toMap()
            }
        } finally {
            file.delete()
        }
    }

    @Test fun modelCrossingStartsVirtualVibrationAndConsumesOnlyItsDeadline() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("dev004Sandbox") == "true")
        assumeTrue(Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish"))
        val runner = InstrumentationRegistry.getInstrumentation()
        val app = runner.targetContext
        val prefs = AlarmPreferences(app)
        check(!prefs.isAlarmSet() && !prefs.isAlarmRinging())
        val scheduler = AlarmScheduler(app)
        val alarm = Alarm(id = 83019, volume = 0, vibrationEnabled = true, ringtoneUri = "")
        val model = checkNotNull(AicModel.load(app.assets.open("androidAIC_v1.0.json").use { it.readBytes() }))
        val engine = AndroidAic(model)
        // DEV-002 synthetic C-route case. Only the selected features are populated.
        val dp = V640DpFrame(0.0, 0.0, 0.0, 0.0, 0.0, 0.75, 0.0, 0.0, 0.0, 0.0, 0.0,
            0.0, 0.0, 0.0, 0.0, 0.0, 14.0, 0.0, 1100.0, 0.3, 0.0, 0.0,
            0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
            0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
        val now = System.currentTimeMillis()
        val booking = AlarmReservation(alarm.id, now + 60000, UUID.randomUUID().toString(), now - 700000)
        fun lookup() = PendingIntent.getBroadcast(app, alarm.id, scheduler.intent(booking, false),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
        try {
            scheduler.scheduleDeadline(booking)
            assertNotNull(lookup())
            assertTrue(prefs.activate(alarm, booking))
            val end = System.currentTimeMillis()
            val tick = SystemClock.elapsedRealtime()
            var result: Observation? = null
            for (s in 420..690) {
                val frame = AicFrame.fromDp(dp.copy(elapsedS = s.toDouble()))
                result = engine.step(frame, end - (690 - s) * 1000L, true).observation
            }
            val obs = checkNotNull(result)
            assertEquals("C", obs.route)
            assertTrue(checkNotNull(obs.q) >= model.threshold)
            runBlocking(Dispatchers.Main) {
                val started = PotchAlarmTriggerPolicy.dispatch(booking, obs, model.threshold, tick,
                    System::currentTimeMillis, SystemClock::elapsedRealtime, { prefs.scheduled() == booking },
                    { prefs.markAttempt(booking) }, { reason ->
                        AicLogFiles.record(app, booking, "DECISION", reason, obs, model.threshold, tick)
                    }) { valid -> AlarmReceiver.tryEarly(app, booking, valid) }
                assertTrue(started)
                assertTrue(prefs.ownsRing(booking.token))
                assertNull(lookup())
                assertFalse(AlarmReceiver.tryEarly(app, booking) { true })
            }
            val rows = readExport(booking)
            val request = rows.single { it["event"] == "DECISION" }
            assertEquals("EARLY_REQUEST", request["reason"])
            assertEquals("C", request["route"])
            assertEquals(checkNotNull(obs.q), request.getValue("q").toDouble(), 0.0)
            val output = rows.single { it["event"] == "OUTPUT" }
            assertEquals("true", output["vibration_requested"])
            assertTrue(output.getValue("vibration_requested_ms").toLong() < booking.target)
            assertEquals("EARLY", rows.single { it["event"] == "RING_STATE" }["reason"])
        } finally {
            runBlocking(Dispatchers.Main) {
                AlarmPlayer.stop()
                scheduler.remove(booking)
                if (prefs.token() == booking.token) prefs.clearAlarm()
                app.getSystemService(NotificationManager::class.java).cancel(alarm.id)
            }
        }
    }

    @Test fun actualExactAlarmSurvivesEarlyFailure() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("dev004Sandbox") == "true")
        assumeTrue(Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish"))
        val runner = InstrumentationRegistry.getInstrumentation()
        val app = runner.targetContext
        val prefs = AlarmPreferences(app)
        check(!prefs.isAlarmSet() && !prefs.isAlarmRinging())
        val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val scheduler = AlarmScheduler(app)
        val alarm = Alarm(id = 83018, volume = 5, vibrationEnabled = false,
            ringtoneUri = "android.resource://com.leejang.sleeptandard/0")
        val now = System.currentTimeMillis()
        val booking = AlarmReservation(alarm.id, now + 5000, UUID.randomUUID().toString(), now)
        try {
            runBlocking(Dispatchers.Main) {
                scheduler.scheduleDeadline(booking)
                assertTrue(prefs.activate(alarm, booking))
                assertTrue(prefs.markAttempt(booking))
                assertFalse(AlarmReceiver.tryEarly(app, booking) { true })
                assertEquals(booking, prefs.scheduled())
                assertFalse(prefs.isAlarmRinging())
            }
            val limit = SystemClock.elapsedRealtime() + 15000
            while (!prefs.isAlarmRinging() && SystemClock.elapsedRealtime() < limit) SystemClock.sleep(50)
            assertTrue(prefs.ownsRing(booking.token))
            assertTrue(System.currentTimeMillis() >= booking.target)
            assertNull(prefs.scheduled())
            runner.waitForIdleSync()
            assertTrue(manager.activeNotifications.any { it.id == alarm.id })
            val rows = readExport(booking)
            val outputs = rows.filter { it["event"] == "OUTPUT" }
            assertEquals(listOf("EARLY", "DEADLINE"), outputs.map { it["reason"] })
            assertTrue(outputs.all { it["audio_started"] == "false" && it["vibration_requested"] == "false" })
            assertEquals("EARLY_INCOMPLETE", rows.single { it["event"] == "DEADLINE_RECEIVED" }["reason"])
            assertTrue(rows.single { it["event"] == "NOTIFICATION_REQUESTED" }.getValue("relative_ms").toLong() >= 0)
        } finally {
            runBlocking(Dispatchers.Main) {
                scheduler.remove(booking)
                if (prefs.token() == booking.token) prefs.clearAlarm()
                manager.cancel(alarm.id)
            }
        }
        runBlocking {
            val entry = AicLogFiles.list(app).single { it.key.endsWith(booking.token) }
            assertTrue(AicLogFiles.delete(app, entry))
            AicLogFiles.record(app, booking, "DECISION", "EARLY_NOT_COMPLETED")
            assertTrue(AicLogFiles.list(app).none { it.key == entry.key })
        }
    }
}
