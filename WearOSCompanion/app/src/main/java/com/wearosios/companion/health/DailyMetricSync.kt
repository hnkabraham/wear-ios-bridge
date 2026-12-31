package com.wearosios.companion.health

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** A running daily total and the local day it was measured on; [day] is null until the first sample. */
data class DailyReading(val value: Double = 0.0, val day: LocalDate? = null)

data class HeartRateReading(val bpm: Double = 0.0, val timestampMillis: Long = 0)

/** What Apple Health has already acknowledged for one metric. */
internal data class DailyBaseline(val day: String?, val value: Double, val timestampMillis: Long?)

internal data class DailyDelta(
    val startsNewDay: Boolean,
    val value: Double,
    val startTimestampMillis: Long,
    val endTimestampMillis: Long
)

/**
 * The part of [reading] that has not been acknowledged yet, or null if there is nothing to send.
 *
 * The day comes from the reading and not from the clock: after midnight the last known total is
 * still yesterday's until the watch reports a new one, and must not be counted again as today's.
 */
internal fun unsyncedDelta(
    reading: DailyReading,
    baseline: DailyBaseline,
    nowMillis: Long,
    zone: ZoneId
): DailyDelta? {
    val day = reading.day ?: return null
    if (reading.value <= 0) return null
    // ISO dates sort chronologically. Another metric already moved the baseline to a later day.
    if (baseline.day != null && day.toString() < baseline.day) return null

    val startsNewDay = day.toString() != baseline.day
    val previous = if (startsNewDay) 0.0 else baseline.value
    val delta = if (reading.value >= previous) reading.value - previous else reading.value
    if (delta <= 0) return null

    val dayStart = day.atStartOfDay(zone).toInstant().toEpochMilli()
    val dayEnd = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1
    val end = minOf(nowMillis, dayEnd)
    val start = if (startsNewDay) dayStart else baseline.timestampMillis ?: dayStart
    return DailyDelta(startsNewDay, delta, minOf(start, end), end)
}

/** Whether an event that started at [startTimestampMillis] counts towards the stored [baselineDay]. */
internal fun belongsToBaselineDay(startTimestampMillis: Long, baselineDay: String?, zone: ZoneId): Boolean =
    Instant.ofEpochMilli(startTimestampMillis).atZone(zone).toLocalDate().toString() == baselineDay
