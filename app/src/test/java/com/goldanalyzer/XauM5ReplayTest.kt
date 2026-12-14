package com.goldanalyzer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.zip.GZIPInputStream

class XauM5ReplayTest {
    private data class Trade(val entryTime: Long, val r: Double, val direction: SignalType)
    private data class Position(
        val direction: SignalType,
        val entry: Double,
        val stop: Double,
        val target: Double,
        val risk: Double,
        val entryIndex: Int
    )
    private data class Metrics(
        val count: Int,
        val totalR: Double,
        val profitFactor: Double,
        val winRate: Double
    )

    private val utcFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val newYork = ZoneId.of("America/New_York")

    @Test
    fun replayActualSignalEngineAcrossOpeningFilters() {
        val candles = loadM5Seed()
        assertEquals("Expected the six-month M5 source rows", 36_132, candles.size)
        assertEquals("2026-06-12 00:00:00", LocalDateTime.ofInstant(
            Instant.ofEpochMilli(candles.first().openTime), ZoneOffset.UTC
        ).format(utcFormatter))
        assertEquals("2026-12-11 21:55:00", LocalDateTime.ofInstant(
            Instant.ofEpochMilli(candles.last().openTime), ZoneOffset.UTC
        ).format(utcFormatter))

        val scenarios = listOf(
            "No opening exclusion" to 0,
            "Exclude first 30m after NY reopen" to 30,
            "Exclude first 60m after NY reopen" to 60
        )
        val report = StringBuilder()
        report.appendLine("XAU M5 Kotlin SignalEngine replay")
        report.appendLine("Candles: ${candles.size}; interval: 5m; entry: next candle open")
        report.appendLine("Exit: TP1/SL (1.5 ATR); conservative SL-first on same-candle collision")
        report.appendLine("Warm-up: 1200 most recent candles supplied to the production SignalEngine")
        report.appendLine("Costs/slippage: not included")
        report.appendLine()

        for ((label, exclusionMinutes) in scenarios) {
            val filtered = candles.filterNot { isOpeningBar(it, exclusionMinutes) }
            val trades = replay(filtered)
            val all = metrics(trades)
            val train = metrics(trades.filter {
                it.entryTime < LocalDateTime.of(2026, 10, 1, 0, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
            })
            val outOfSample = metrics(trades.filter {
                it.entryTime >= LocalDateTime.of(2026, 10, 1, 0, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
            })
            report.appendLine(label)
            report.appendLine("  inputCandles=${filtered.size}")
            report.appendLine("  all: trades=${all.count}, totalR=${fmt(all.totalR)}, PF=${fmt(all.profitFactor)}, winRate=${fmt(all.winRate)}%")
            report.appendLine("  train(to 2026-09-30): trades=${train.count}, totalR=${fmt(train.totalR)}, PF=${fmt(train.profitFactor)}, winRate=${fmt(train.winRate)}%")
            report.appendLine("  OOS(from 2026-10-01): trades=${outOfSample.count}, totalR=${fmt(outOfSample.totalR)}, PF=${fmt(outOfSample.profitFactor)}, winRate=${fmt(outOfSample.winRate)}%")
            report.appendLine()
            assertTrue("No trades generated for scenario: $label", all.count > 0)
        }

        val output = File("build/reports/xau-m5-replay.txt")
        output.parentFile.mkdirs()
        output.writeText(report.toString())
        println(report.toString())
    }

    private fun loadM5Seed(): List<Candle> {
        val file = File("src/main/assets/xau_history_seed.csv.gz")
        check(file.isFile) { "Seed asset not found at ${file.absolutePath}" }
        val result = mutableListOf<Candle>()
        GZIPInputStream(file.inputStream()).bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { line ->
                val fields = line.split(',')
                if (fields.size != 7 || fields[0] != "M5") return@forEach
                val openTime = LocalDateTime.parse(fields[1], utcFormatter)
                    .toInstant(ZoneOffset.UTC).toEpochMilli()
                val open = fields[2].toDouble()
                val high = fields[3].toDouble()
                val low = fields[4].toDouble()
                val close = fields[5].toDouble()
                val volume = fields[6].toDouble()
                result.add(Candle(
                    openTime = openTime,
                    open = open,
                    high = high,
                    low = low,
                    close = close,
                    volume = volume,
                    closeTime = openTime + 5L * 60_000L - 1L
                ))
            }
        }
        return result.sortedBy { it.openTime }
    }

    private fun isOpeningBar(candle: Candle, exclusionMinutes: Int): Boolean {
        if (exclusionMinutes == 0) return false
        val local = Instant.ofEpochMilli(candle.openTime).atZone(newYork)
        val minuteOfDay = local.hour * 60 + local.minute
        return minuteOfDay >= 18 * 60 && minuteOfDay < 18 * 60 + exclusionMinutes
    }

    private fun replay(candles: List<Candle>): List<Trade> {
        val trades = mutableListOf<Trade>()
        var position: Position? = null
        val warmup = 199
        val windowSize = 1_200

        for (i in warmup until candles.size) {
            val current = candles[i]
            val active = position
            if (active != null && i >= active.entryIndex) {
                val hitStop = if (active.direction == SignalType.BUY) {
                    current.low <= active.stop
                } else {
                    current.high >= active.stop
                }
                val hitTarget = if (active.direction == SignalType.BUY) {
                    current.high >= active.target
                } else {
                    current.low <= active.target
                }
                if (hitStop || hitTarget) {
                    val exitPrice = if (hitStop) active.stop else active.target
                    val direction = if (active.direction == SignalType.BUY) 1.0 else -1.0
                    trades.add(Trade(
                        entryTime = candles[active.entryIndex].openTime,
                        r = (exitPrice - active.entry) * direction / active.risk,
                        direction = active.direction
                    ))
                    position = null
                }
            }

            if (position == null && i < candles.lastIndex) {
                val from = maxOf(0, i - windowSize + 1)
                val history = candles.subList(from, i + 1)
                val signal = SignalEngine.analyze(
                    candles = history,
                    nowMillis = current.closeTime,
                    minimumCandles = 200,
                    longEmaPeriod = 200,
                    minimumBuyScore = 40,
                    minimumSellScore = 40,
                    minimumAdx = null
                ) ?: continue

                if (signal.type == SignalType.BUY || signal.type == SignalType.SELL) {
                    val entryIndex = i + 1
                    val entry = candles[entryIndex].open
                    val risk = kotlin.math.abs(entry - signal.stopLoss)
                    if (risk > 0.0 && risk.isFinite()) {
                        position = Position(
                            direction = signal.type,
                            entry = entry,
                            stop = signal.stopLoss,
                            target = signal.takeProfit1,
                            risk = risk,
                            entryIndex = entryIndex
                        )
                    }
                }
            }
        }

        position?.let { active ->
            val last = candles.last()
            val direction = if (active.direction == SignalType.BUY) 1.0 else -1.0
            trades.add(Trade(
                entryTime = candles[active.entryIndex].openTime,
                r = (last.close - active.entry) * direction / active.risk,
                direction = active.direction
            ))
        }
        return trades
    }

    private fun metrics(trades: List<Trade>): Metrics {
        if (trades.isEmpty()) return Metrics(0, 0.0, 0.0, 0.0)
        val wins = trades.filter { it.r > 0.0 }
        val losses = trades.filter { it.r < 0.0 }
        val grossProfit = wins.sumOf { it.r }
        val grossLoss = -losses.sumOf { it.r }
        val pf = if (grossLoss > 0.0) grossProfit / grossLoss else Double.POSITIVE_INFINITY
        return Metrics(
            count = trades.size,
            totalR = trades.sumOf { it.r },
            profitFactor = pf,
            winRate = wins.size.toDouble() / trades.size * 100.0
        )
    }

    private fun fmt(value: Double): String =
        if (value.isFinite()) "%.3f".format(java.util.Locale.US, value) else "Inf"
}
