package com.goldanalyzer

import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * XAU trading-session schedule in Tehran local time.
 *
 * Daily closure: 22:55 through 01:00 the following day.
 * Weekly closure: Friday 22:55 through Monday 01:00.
 */
object XauMarketSchedule {
    private val tehranZone = ZoneId.of("Asia/Tehran")
    private val dailyClose = LocalTime.of(22, 55)
    private val dailyOpen = LocalTime.of(1, 0)

    fun isOpen(nowMillis: Long = System.currentTimeMillis()): Boolean {
        val now = Instant.ofEpochMilli(nowMillis).atZone(tehranZone)
        val day = now.dayOfWeek
        val time = now.toLocalTime()

        val weeklyClosed =
            day == DayOfWeek.SATURDAY ||
            day == DayOfWeek.SUNDAY ||
            (day == DayOfWeek.FRIDAY && !time.isBefore(dailyClose))

        val dailyClosed =
            !time.isBefore(dailyClose) ||
            time.isBefore(dailyOpen)

        return !weeklyClosed && !dailyClosed
    }

    /**
     * Milliseconds until the next Monday 01:00 or next daily 01:00 opening.
     * Call only while the market is closed.
     */
    fun millisUntilNextOpen(nowMillis: Long = System.currentTimeMillis()): Long {
        val now = Instant.ofEpochMilli(nowMillis).atZone(tehranZone)
        val day = now.dayOfWeek
        val time = now.toLocalTime()

        val nextOpen: LocalDateTime = when {
            day == DayOfWeek.SATURDAY ||
            day == DayOfWeek.SUNDAY ||
            (day == DayOfWeek.FRIDAY && !time.isBefore(dailyClose)) -> {
                val daysUntilMonday =
                    (DayOfWeek.MONDAY.value - day.value + 7) % 7
                now.toLocalDate()
                    .plusDays(if (daysUntilMonday == 0) 7 else daysUntilMonday.toLong())
                    .atTime(dailyOpen)
            }

            !time.isBefore(dailyClose) -> {
                now.toLocalDate().plusDays(1).atTime(dailyOpen)
            }

            else -> {
                now.toLocalDate().atTime(dailyOpen)
            }
        }

        return Duration.between(
            now.toLocalDateTime(),
            nextOpen
        ).toMillis().coerceAtLeast(1_000L)
    }
}

/** Shared, testable gate for XAU network/analysis work and the automatic refresh loop. */
internal object XauMarketSession {
    /** Runs an operation only while the market is open; otherwise the operation is never invoked. */
    suspend fun <T> runIfOpen(
        isOpen: () -> Boolean,
        closedMessage: String,
        operation: suspend () -> T
    ): T {
        check(isOpen()) { closedMessage }
        return operation()
    }

    /** Waits for the next opening when closed; returns false so the caller starts a fresh cycle. */
    suspend fun runRefreshCycle(
        isOpen: () -> Boolean,
        waitUntilOpen: suspend () -> Unit,
        refresh: suspend () -> Unit
    ): Boolean {
        if (!isOpen()) {
            waitUntilOpen()
            return false
        }
        refresh()
        return true
    }
}
