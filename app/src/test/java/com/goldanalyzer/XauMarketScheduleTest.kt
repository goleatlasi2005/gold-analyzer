package com.goldanalyzer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

class XauMarketScheduleTest {
    private val tehran = ZoneId.of("Asia/Tehran")

    private fun millis(day: DayOfWeek, date: String, time: String): Long {
        val dateTime = LocalDateTime.parse("$date" + "T$time")
        require(dateTime.dayOfWeek == day)
        return dateTime.atZone(tehran).toInstant().toEpochMilli()
    }

    @Test
    fun marketOpenAndCloseBoundariesAreCorrect() {
        assertTrue(XauMarketSchedule.isOpen(millis(DayOfWeek.FRIDAY, "2026-12-18", "22:54")))
        assertFalse(XauMarketSchedule.isOpen(millis(DayOfWeek.FRIDAY, "2026-12-18", "22:55")))
        assertFalse(XauMarketSchedule.isOpen(millis(DayOfWeek.SATURDAY, "2026-12-19", "12:00")))
        assertFalse(XauMarketSchedule.isOpen(millis(DayOfWeek.SUNDAY, "2026-12-20", "23:00")))
        assertFalse(XauMarketSchedule.isOpen(millis(DayOfWeek.MONDAY, "2026-12-21", "00:59")))
        assertTrue(XauMarketSchedule.isOpen(millis(DayOfWeek.MONDAY, "2026-12-21", "01:00")))
        assertFalse(XauMarketSchedule.isOpen(millis(DayOfWeek.TUESDAY, "2026-12-22", "22:55")))
        assertTrue(XauMarketSchedule.isOpen(millis(DayOfWeek.WEDNESDAY, "2026-12-23", "01:00")))
    }

    @Test
    fun dailyClosureResumesAtOneAmNextDay() {
        val closedAt = millis(DayOfWeek.TUESDAY, "2026-12-22", "22:55")
        val expectedOpen = LocalDateTime.parse("2026-12-23T01:00")
            .atZone(tehran).toInstant()
        val actualOpen = Instant.ofEpochMilli(
            closedAt + XauMarketSchedule.millisUntilNextOpen(closedAt)
        ).atZone(tehran).toLocalDateTime()

        assertEquals(expectedOpen.atZone(tehran).toLocalDateTime(), actualOpen)
    }

    @Test
    fun weekendClosureResumesMondayAtOneAm() {
        val closedAt = millis(DayOfWeek.SATURDAY, "2026-12-19", "12:00")
        val actualOpen = Instant.ofEpochMilli(
            closedAt + XauMarketSchedule.millisUntilNextOpen(closedAt)
        ).atZone(tehran).toLocalDateTime()

        assertEquals(LocalDateTime.parse("2026-12-21T01:00"), actualOpen)
    }

    @Test
    fun fridayNightClosureResumesMondayAtOneAm() {
        val closedAt = millis(DayOfWeek.FRIDAY, "2026-12-18", "22:55")
        val actualOpen = Instant.ofEpochMilli(
            closedAt + XauMarketSchedule.millisUntilNextOpen(closedAt)
        ).atZone(tehran).toLocalDateTime()

        assertEquals(LocalDateTime.parse("2026-12-21T01:00"), actualOpen)
    }
    @Test
    fun closedMarketBlocksNetworkAndAnalysisOperations() = runBlocking {
        var marketOpen = false
        var networkRequests = 0
        var analysisRuns = 0

        try {
            XauMarketSession.runIfOpen(
                isOpen = { marketOpen },
                closedMessage = "closed"
            ) { networkRequests++ }
        } catch (_: IllegalStateException) {
        }

        try {
            XauMarketSession.runIfOpen(
                isOpen = { marketOpen },
                closedMessage = "closed"
            ) { analysisRuns++ }
        } catch (_: IllegalStateException) {
        }

        assertEquals(0, networkRequests)
        assertEquals(0, analysisRuns)

        marketOpen = true
        XauMarketSession.runIfOpen(
            isOpen = { marketOpen },
            closedMessage = "closed"
        ) { networkRequests++ }
        XauMarketSession.runIfOpen(
            isOpen = { marketOpen },
            closedMessage = "closed"
        ) { analysisRuns++ }

        assertEquals(1, networkRequests)
        assertEquals(1, analysisRuns)
    }

    @Test
    fun refreshLoopWaitsWhenClosedAndAutomaticallyRunsAfterOpening() = runBlocking {
        var marketOpen = false
        var waitCalls = 0
        var refreshCalls = 0

        val closedCycleRan = XauMarketSession.runRefreshCycle(
            isOpen = { marketOpen },
            waitUntilOpen = {
                waitCalls++
                marketOpen = true
            },
            refresh = { refreshCalls++ }
        )

        assertFalse(closedCycleRan)
        assertEquals(1, waitCalls)
        assertEquals(0, refreshCalls)

        val reopenedCycleRan = XauMarketSession.runRefreshCycle(
            isOpen = { marketOpen },
            waitUntilOpen = { waitCalls++ },
            refresh = { refreshCalls++ }
        )

        assertTrue(reopenedCycleRan)
        assertEquals(1, waitCalls)
        assertEquals(1, refreshCalls)
    }

}
