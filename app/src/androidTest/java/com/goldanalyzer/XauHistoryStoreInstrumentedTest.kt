package com.goldanalyzer

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class XauHistoryStoreInstrumentedTest {

    @Test
    fun importsAllSixTimeframesAndKeepsThemAfterDatabaseReopen() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase("xau_history.db")

        val expectedCounts = mapOf(
            5 to 36_132,
            15 to 12_044,
            30 to 6_022,
            60 to 3_011,
            240 to 769,
            0 to 250
        )

        val firstStore = XauHistoryStore(context)
        try {
            expectedCounts.forEach { (interval, expectedCount) ->
                val stored = firstStore.readSeries(interval)
                assertNotNull("Missing timeframe $interval", stored)
                val candles = stored!!.series.candles
                assertEquals("Wrong candle count for $interval", expectedCount, candles.size)
                assertTrue(
                    "Candles are not sorted for timeframe $interval",
                    candles.zipWithNext().all { (a, b) -> a.openTime < b.openTime }
                )
            }

            val m5 = firstStore.readSeries(5)!!.series.candles
            val last = m5.last()
            val nextOpen = last.openTime + 5L * 60_000L
            val appended = Candle(
                openTime = nextOpen,
                open = last.close,
                high = last.close + 1.0,
                low = last.close - 1.0,
                close = last.close + 0.5,
                volume = 0.0,
                closeTime = nextOpen + 5L * 60_000L - 1L
            )
            firstStore.upsert(5, listOf(appended), System.currentTimeMillis())
        } finally {
            firstStore.close()
        }

        val reopenedStore = XauHistoryStore(context)
        try {
            val persisted = reopenedStore.readSeries(5)!!.series.candles
            assertEquals(36_133, persisted.size)
            assertEquals(
                persisted.last().openTime,
                persisted.lastOrNull()?.openTime
            )
            assertEquals(
                persisted.last().openTime,
                persisted.maxOf { it.openTime }
            )
            assertEquals(
                persisted.last().close,
                persisted.lastOrNull()?.close ?: Double.NaN,
                0.0
            )
        } finally {
            reopenedStore.close()
            context.deleteDatabase("xau_history.db")
        }
    }
}
