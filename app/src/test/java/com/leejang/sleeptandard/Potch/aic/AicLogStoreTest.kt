package com.leejang.sleeptandard.Potch.aic

import com.leejang.sleeptandard.ClassFile.AlarmReservation
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.ZoneOffset
import java.util.UUID

class AicLogStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val booking = AlarmReservation(1, 2000000L, UUID.randomUUID().toString(), 1L)
    private val obs = Observation(690, 690.2, 850000L, "G", doubleArrayOf(.5,.1,.1,.1,.2), 10,
        0.14444355186802432, "ok")
    private val row = AicLogRow(booking, "DECISION", "EARLY_REQUEST", 850120, 5000, obs, obs.q,
        4880, zone = ZoneOffset.ofHours(9))

    @Test fun fullPrecisionAndClockAlignment() {
        val header = AicLogRow.HEADER.trim().split(',')
        val fields = row.csv().trim().split(',')
        assertEquals(header.size, fields.size)
        val cells = header.zip(fields).toMap()
        assertEquals("true", cells["met_threshold"])
        assertEquals("true", cells["in_window"])
        assertEquals("-1149880", cells["relative_ms"])
        assertEquals("120", cells["processing_ms"])
        assertEquals("W", cells["stage"])
        assertEquals("0.2", cells["score_rem"])
        assertEquals(obs.q, cells.getValue("q").toDouble())
        assertTrue(cells.getValue("local_time").endsWith("+09:00"))
        assertFalse(row.csv().contains(booking.token))
        assertEquals(header.size, row.copy(observation = null, threshold = null).csv().trim().split(',').size)
    }

    @Test fun resumeRecoversOnlyCompleteRowsAndDoesNotRepeatHeader() {
        val dir = temp.newFolder()
        val store = AicLogStore(dir)
        store.append(row)
        val entry = store.list(booking.token).single()
        val file = File(dir, "${entry.key}/androidAIC_v1_log.csv")
        file.appendText("partial")
        assertEquals(AicLogRow.HEADER + row.csv(), store.snapshot(entry).decodeToString())
        val next = row.copy(event = "OUTPUT", reason = "EARLY", audio = true, audioMs = 850130)
        AicLogStore(dir).append(next)
        assertEquals(AicLogRow.HEADER + row.csv() + next.csv(), file.readText())
    }

    @Test fun sameTargetHasIsolatedFilesAndLiveBookingCannotBeDeleted() {
        val store = AicLogStore(temp.newFolder())
        store.append(row)
        val old = store.list("").single()
        val other = booking.copy(token = UUID.randomUUID().toString())
        store.append(row.copy(booking = other))
        assertEquals(2, store.list(other.token).size)
        assertFalse(store.delete(old, booking.token))
        assertTrue(store.delete(old, other.token))
        assertTrue(store.list(other.token).single().active)
    }

    @Test fun pathTraversalIsRejected() {
        val store = AicLogStore(temp.newFolder())
        assertTrue(runCatching { store.append(row.copy(booking = booking.copy(token = "../bad"))) }.isFailure)
        assertTrue(store.list("").isEmpty())
    }
}
