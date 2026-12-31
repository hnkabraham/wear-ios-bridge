package com.wearosios.companion.health

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class DailyMetricSyncTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val monday = LocalDate.of(2026, 9, 14)
    private val tuesday = monday.plusDays(1)

    private fun millis(day: LocalDate, hour: Int, minute: Int = 0): Long =
        LocalDateTime.of(day.year, day.month, day.dayOfMonth, hour, minute).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun sendsOnlyTheUnacknowledgedPartOfTheDay() {
        val baseline = DailyBaseline(monday.toString(), 5_000.0, millis(monday, 12))
        val delta = unsyncedDelta(DailyReading(5_600.0, monday), baseline, millis(monday, 13), zone)
        assertEquals(DailyDelta(false, 600.0, millis(monday, 12), millis(monday, 13)), delta)
    }

    @Test
    fun yesterdaysTotalIsNotSentAgainAfterMidnight() {
        val baseline = DailyBaseline(monday.toString(), 8_000.0, millis(monday, 22))
        assertNull(unsyncedDelta(DailyReading(8_000.0, monday), baseline, millis(tuesday, 0, 30), zone))
    }

    @Test
    fun stepsTakenBeforeMidnightStayOnTheirOwnDay() {
        val baseline = DailyBaseline(monday.toString(), 8_000.0, millis(monday, 22))
        val delta = unsyncedDelta(DailyReading(8_300.0, monday), baseline, millis(tuesday, 0, 30), zone)
        assertEquals(DailyDelta(false, 300.0, millis(monday, 22), millis(tuesday, 0) - 1), delta)
    }

    @Test
    fun firstReadingOfANewDayStartsAtMidnight() {
        val baseline = DailyBaseline(monday.toString(), 8_000.0, millis(monday, 22))
        val delta = unsyncedDelta(DailyReading(9_000.0, tuesday), baseline, millis(tuesday, 18), zone)
        assertEquals(DailyDelta(true, 9_000.0, millis(tuesday, 0), millis(tuesday, 18)), delta)
    }

    @Test
    fun ignoresAnOlderDayOnceTheBaselineHasMovedOn() {
        val baseline = DailyBaseline(tuesday.toString(), 0.0, null)
        assertNull(unsyncedDelta(DailyReading(8_000.0, monday), baseline, millis(tuesday, 1), zone))
        assertNull(unsyncedDelta(DailyReading(), baseline, millis(tuesday, 1), zone))
    }

    @Test
    fun lateAcknowledgementFromYesterdayIsNotTodaysBaseline() {
        assertFalse(belongsToBaselineDay(millis(monday, 20), tuesday.toString(), zone))
        assertTrue(belongsToBaselineDay(millis(tuesday, 0), tuesday.toString(), zone))
    }
}
