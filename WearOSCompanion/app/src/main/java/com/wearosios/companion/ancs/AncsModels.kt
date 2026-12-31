package com.wearosios.companion.ancs

import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val ANCS_DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")

data class AncsNotification(
    val uid: Int,
    val event: NotificationEvent,
    val category: NotificationCategory,
    val flags: Int,
    val appIdentifier: String,
    val title: String,
    val message: String,
    val date: String = "",
    val positiveActionLabel: String = "",
    val negativeActionLabel: String = ""
) {
    /** When the iPhone posted the notification, or null if it did not send a usable date. */
    fun postedAtMillis(zone: ZoneId = ZoneId.systemDefault()): Long? = try {
        LocalDateTime.parse(date, ANCS_DATE_FORMAT).atZone(zone).toInstant().toEpochMilli()
    } catch (e: DateTimeException) {
        null
    }
}

enum class NotificationEvent {
    ADDED,
    MODIFIED,
    REMOVED;

    companion object {
        fun fromANCS(value: Int): NotificationEvent? = when (value) {
            0 -> ADDED
            1 -> MODIFIED
            2 -> REMOVED
            else -> null
        }
    }
}

enum class NotificationCategory {
    OTHER,
    INCOMING_CALL,
    MISSED_CALL,
    VOICEMAIL,
    SOCIAL,
    SCHEDULE,
    EMAIL,
    NEWS,
    HEALTH_FITNESS,
    BUSINESS_FINANCE,
    LOCATION,
    ENTERTAINMENT,
    MESSAGE;

    companion object {
        fun fromANCS(value: Int): NotificationCategory = entries.getOrNull(value) ?: OTHER
    }
}
