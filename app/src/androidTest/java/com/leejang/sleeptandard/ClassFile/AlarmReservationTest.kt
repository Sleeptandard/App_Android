package com.leejang.sleeptandard.ClassFile

import android.app.PendingIntent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.leejang.sleeptandard.Prefs.AlarmPreferences
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Isolated emulator only. Never schedule, send a broadcast, or start the alarm service. */
@RunWith(AndroidJUnit4::class)
class AlarmReservationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val base = instrumentation.targetContext
    private val name = "reservation_test_${UUID.randomUUID()}"
    private val store = base.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val context = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            check(name == "alarm_prefs" && mode == Context.MODE_PRIVATE)
            return store
        }

        override fun getSystemService(name: String): Any? {
            check(name == Context.ALARM_SERVICE)
            return super.getSystemService(name)
        }

        override fun startService(service: Intent): Nothing = error("Unexpected service")
        override fun startForegroundService(service: Intent): Nothing = error("Unexpected foreground service")
    }
    private val prefs = AlarmPreferences(context)
    private val scheduler = AlarmScheduler(context)
    private val alarm = Alarm(id = 83_017, ringtoneUri = "", vibrationEnabled = false, volume = 0)
    private val pending = mutableListOf<PendingIntent>()

    @After
    fun cleanUp() {
        pending.forEach { it.cancel() }
        base.deleteSharedPreferences(name)
    }

    private fun activate(due: Boolean): AlarmReservation {
        val now = System.currentTimeMillis()
        val target = if (due) now - 60_000L else now + 600_000L
        val booking = AlarmReservation(alarm.id, target, UUID.randomUUID().toString(), now - 1_200_000L)
        assertTrue(prefs.activate(alarm, booking))
        assertEquals(booking, AlarmPreferences(context).scheduled())
        return booking
    }

    private fun lookup(booking: AlarmReservation): PendingIntent? =
        PendingIntent.getBroadcast(context, booking.id, scheduler.intent(booking, false),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)

    private fun createDeadline(booking: AlarmReservation): PendingIntent {
        assertNull(lookup(booking))
        return PendingIntent.getBroadcast(context, booking.id, scheduler.intent(booking, false),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT).also { pending.add(it) }
    }

    // Sending a PendingIntent would bypass the wrapper. Deliver only obsolete intents directly.
    private fun assertIgnored(intent: Intent) {
        val before = store.all
        runBlocking(Dispatchers.Main) { AlarmReceiver().onReceive(context, intent) }
        assertEquals(before, store.all)
    }

    @Test
    fun sameDeadlineReplacementRejectsOldTokenAndLegacyBroadcast() {
        // Already due, so an elapsed-time guard alone cannot make this test pass.
        val old = activate(due = true)
        val oldPi = createDeadline(old)
        assertTrue(prefs.markAttempt(old))
        val current = old.copy(token = UUID.randomUUID().toString())
        assertTrue(prefs.activate(alarm, current))
        val currentPi = createDeadline(current)
        assertFalse(oldPi == currentPi)
        assertIgnored(scheduler.intent(old, false))
        assertIgnored(scheduler.intent(old.copy(token = ""), false).apply {
            removeExtra(AlarmScheduler.EXTRA_RESERVATION)
        })
        assertFalse(prefs.markAttempt(old))
        assertFalse(prefs.startRinging(old))
        assertFalse(prefs.attempted(current))
        assertEquals(current, AlarmPreferences(context).scheduled())
        oldPi.cancel()
        assertNull(lookup(old))
        assertEquals(currentPi, lookup(current))
    }

    @Test
    fun cancelledBookingRejectsDelayedBroadcastAndStaleWrites() {
        val booking = activate(due = true)
        val stale = scheduler.intent(booking, false)
        prefs.clearAlarm()
        assertIgnored(stale)
        assertFalse(prefs.markAttempt(booking))
        assertFalse(prefs.startRinging(booking))
        assertNull(AlarmPreferences(context).scheduled())
        assertFalse(prefs.isAlarmSet())
        assertFalse(prefs.isAlarmRinging())
    }

    @Test
    fun consumedBookingCannotRingAgainOrChangeOwner() {
        val booking = activate(due = true)
        assertTrue(prefs.startRinging(booking))
        assertIgnored(scheduler.intent(booking, false))
        assertFalse(prefs.markAttempt(booking))
        assertFalse(prefs.startRinging(booking))
        assertNull(prefs.scheduled())
        assertTrue(AlarmPreferences(context).ownsRing(booking.token))
        assertFalse(prefs.ownsRing(UUID.randomUUID().toString()))
    }

    @Test
    fun obsoleteEarlyHandoffsStopBeforeOutputValidation() {
        val old = activate(due = false)
        val current = old.copy(token = UUID.randomUUID().toString())
        assertTrue(prefs.activate(alarm, current))
        var validations = 0
        fun reject(stale: AlarmReservation) {
            var delivered = true
            runBlocking(Dispatchers.Main) {
                delivered = AlarmReceiver.tryEarly(context, stale) { validations++; true }
            }
            assertFalse(delivered)
            assertEquals(0, validations)
        }
        reject(old)
        assertTrue(prefs.startRinging(current))
        reject(current)
        prefs.clearAlarm()
        reject(current)
    }

    @Test
    fun silentEarlyFailurePreservesExactDeadlineButConsumesAttempt() {
        val booking = activate(due = false)
        val deadline = createDeadline(booking)
        assertTrue(prefs.markAttempt(booking))
        var validChecked = false
        var delivered = true
        runBlocking(Dispatchers.Main) {
            delivered = AlarmReceiver.tryEarly(context, booking) {
                validChecked = true
                true
            }
        }
        assertTrue(validChecked)
        assertFalse(delivered)
        val reopened = AlarmPreferences(context)
        assertEquals(booking, reopened.scheduled())
        assertFalse(reopened.isAlarmRinging())
        assertTrue(reopened.attempted(booking))
        assertFalse(reopened.markAttempt(booking))
        assertEquals(deadline, lookup(booking))
    }
}
