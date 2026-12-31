package com.wearosios.companion.ancs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class AncsNotificationTest {
    private fun notification(date: String) = AncsNotification(
        uid = 1,
        event = NotificationEvent.ADDED,
        category = NotificationCategory.OTHER,
        flags = 0,
        appIdentifier = "com.example.app",
        title = "Title",
        message = "Message",
        date = date
    )

    @Test
    fun usesTheDateSentByTheIPhone() {
        val zone = ZoneId.of("America/New_York")
        val expected = Instant.parse("2026-09-14T13:05:09Z").toEpochMilli()
        assertEquals(expected, notification("20260914T090509").postedAtMillis(zone))
    }

    @Test
    fun missingOrMalformedDateIsIgnored() {
        assertNull(notification("").postedAtMillis())
        assertNull(notification("yesterday").postedAtMillis())
    }
}
