package com.goldanalyzer

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Replays the production SignalEngine against the exact CSV datasets committed
 * at the repository root. This is a research replay, not a broker execution model.
 */
class XauCsvSignalReplayTest {

    private data class Row(
        val candle: Candle,
        val date: LocalDate,
        val open: Double,
        val high: Double,
        val low: Double,
        val close: Double
    )

    private data class Trade(val entryDate: LocalDate, val r: Double, val exit: String, val riskDistance: Double, val isBuy: Boolean)

    private val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val dailyZone = ZoneId.of("Australia/Sydney")

    @Test
    fun replayAllUploadedXauTimeframesWithProductionSignalEngine() {
        val configs = listOf(
            Config("M5", 5, 200, 200),
            Config("M15", 15, 200, 200),
            Config("M30", 30, 160, 160),
            Config("H1", 60, 130, 100),
            Config("H4", 240, 130, 100),
            Config("D1", null, 200, 200)
        )

        val reports = mutableListOf<String>()
        for (config in configs) {
            val rows = loadRows(config)
            val trades = replay(rows, config)
            reports += formatReport(config, rows, trades)
            assertTrue("${config.name}: no invalid candles should reach replay", rows.all {
                TimeframeAnalysisStore.isValidCandle(it.candle)
            })
        }
        reports.forEach { println(it) }
    }

    private data class Config(
        val name: String,
        val intervalMinutes: Int?,
        val minimumCandles: Int,
        val longEmaPeriod: Int
    )

    private fun loadRows(config: Config): List<Row> {
        val file = File("../${config.name}_filtered_6m.csv")
        require(file.isFile) { "CSV not found from app module working directory: ${file.absolutePath}" }
        val lines = file.readLines()
        require(lines.isNotEmpty()) { "Empty CSV: ${file.name}" }
        val expectedHeader = "datetime,open,high,low,close"
        require(lines.first().removePrefix("\uFEFF").trim().startsWith(expectedHeader)) { "Unexpected CSV header in ${file.name}: ${lines.first()}" }

        val intervalMillis = (config.intervalMinutes?.toLong() ?: 1440L) * 60_000L
        return lines.drop(1).filter { it.isNotBlank() }.map { line ->
            val cells = line.split(',')
            require(cells.size >= 5) { "Malformed CSV row in ${file.name}: $line" }
            val stamp = cells[0]
            val open = cells[1].toDouble()
            val high = cells[2].toDouble()
            val low = cells[3].toDouble()
            val close = cells[4].toDouble()

            val openMillis: Long
            val closeMillis: Long
            val date: LocalDate
            if (config.intervalMinutes == null) {
                val localDate = LocalDate.parse(stamp.substring(0, 10))
                openMillis = localDate.atStartOfDay(dailyZone).toInstant().toEpochMilli()
                closeMillis = localDate.plusDays(1).atStartOfDay(dailyZone).toInstant().toEpochMilli()
                date = localDate
            } else {
                val localDateTime = LocalDateTime.parse(stamp, formatter)
                openMillis = localDateTime.toInstant(ZoneOffset.UTC).toEpochMilli()
                closeMillis = openMillis + intervalMillis
                date = localDateTime.toLocalDate()
            }

            Row(
                candle = Candle(openMillis, open, high, low, close, 0.0, closeMillis),
                date = date,
                open = open,
                high = high,
                low = low,
                close = close
            )
        }
    }

    private fun replay(rows: List<Row>, config: Config): List<Trade> {
        val policy = XauSignalPolicy.forInterval(config.intervalMinutes, true)
        val trades = mutableListOf<Trade>()
        val warmup = maxOf(config.minimumCandles, config.longEmaPeriod)
        var i = warmup - 1

        while (i < rows.lastIndex) {
            val historyStart = maxOf(0, i - 1999)
            val history = rows.subList(historyStart, i + 1).map { it.candle }
            val signalBar = rows[i]
            val signal = SignalEngine.analyze(
                candles = history,
                nowMillis = signalBar.candle.closeTime,
                minimumCandles = config.minimumCandles,
                longEmaPeriod = config.longEmaPeriod,
                minimumBuyScore = policy.minimumBuyScore,
                minimumSellScore = policy.minimumSellScore,
                minimumAdx = policy.minimumAdx
            )

            if (signal == null || signal.type == SignalType.HOLD || signal.atr <= 0.0) {
                i++
                continue
            }

            val entryIndex = i + 1
            val entry = rows[entryIndex].open
            val riskDistance = signal.atr * 1.5
            if (!riskDistance.isFinite() || riskDistance <= 0.0) {
                i++
                continue
            }

            val isBuy = signal.type == SignalType.BUY
            val stop = if (isBuy) entry - riskDistance else entry + riskDistance
            val target = if (isBuy) entry + riskDistance * 3.0 else entry - riskDistance * 3.0

            var exitPrice: Double? = null
            var exitIndex = entryIndex
            var exitReason = "DATA_END"

            for (j in entryIndex..rows.lastIndex) {
                val bar = rows[j]
                val stopHit = if (isBuy) bar.low <= stop else bar.high >= stop
                val targetHit = if (isBuy) bar.high >= target else bar.low <= target

                // Conservative same-candle rule: assume stop is hit first.
                if (stopHit) {
                    exitPrice = stop
                    exitIndex = j
                    exitReason = "SL"
                    break
                }
                if (targetHit) {
                    exitPrice = target
                    exitIndex = j
                    exitReason = "TP3"
                    break
                }
            }

            val finalExit = exitPrice ?: rows.last().close
            val signedMove = if (isBuy) finalExit - entry else entry - finalExit
            trades.add(Trade(rows[entryIndex].date, signedMove / riskDistance, exitReason, riskDistance, isBuy))
            i = maxOf(entryIndex, exitIndex) + 1
        }
        return trades
    }

    private fun formatReport(config: Config, rows: List<Row>, trades: List<Trade>): String {
        val cutoff = LocalDate.parse("2026-10-01")
        val train = trades.filter { it.entryDate < cutoff }
        val test = trades.filter { !it.entryDate.isBefore(cutoff) }
        return buildString {
            appendLine("XAU_REPLAY ${config.name}: candles=${rows.size}, first=${rows.first().date}, last=${rows.last().date}, min=${config.minimumCandles}, ema=${config.longEmaPeriod}")
            appendLine(tradeStats("ALL", trades))
            appendLine(tradeStats("TRAIN", train))
            appendLine(tradeStats("OOS", test))
            for (cost in listOf(0.0, 0.5, 1.0, 1.5, 2.0)) {
                appendLine(costStats("OOS_COST_$cost", test, cost))
            }
            test.groupBy { it.entryDate.withDayOfMonth(1) }.toSortedMap().forEach { (month, monthly) ->
                appendLine("XAU_MONTH ${config.name} ${month}: ${tradeStats("OOS_MONTH", monthly)}")
            }
        }
    }

    private fun tradeStats(label: String, trades: List<Trade>): String {
        val wins = trades.filter { it.r > 0.0 }
        val losses = trades.filter { it.r < 0.0 }
        val grossProfit = wins.sumOf { it.r }
        val grossLoss = -losses.sumOf { it.r }
        val net = trades.sumOf { it.r }
        val pf = if (grossLoss > 0.0) grossProfit / grossLoss else Double.POSITIVE_INFINITY
        return "XAU_REPLAY_$label trades=${trades.size}, wins=${wins.size}, losses=${losses.size}, winRate=${if (trades.isEmpty()) 0.0 else wins.size * 100.0 / trades.size}, netR=$net, PF=$pf, SL=${trades.count { it.exit == "SL" }}, TP3=${trades.count { it.exit == "TP3" }}, DATA_END=${trades.count { it.exit == "DATA_END" }}"
    }

    // costUsd is an illustrative all-in round-trip cost per ounce, not a quoted broker spread.
    private fun costStats(label: String, trades: List<Trade>, costUsd: Double): String {
        val adjusted = trades.map { it.r - costUsd / it.riskDistance }
        val wins = adjusted.filter { it > 0.0 }
        val losses = adjusted.filter { it < 0.0 }
        val grossProfit = wins.sum()
        val grossLoss = -losses.sum()
        val net = adjusted.sum()
        val pf = if (grossLoss > 0.0) grossProfit / grossLoss else Double.POSITIVE_INFINITY
        return "${label} costUsdPerOz=$costUsd trades=${trades.size}, winRate=${if (adjusted.isEmpty()) 0.0 else wins.size * 100.0 / adjusted.size}, netR=$net, PF=$pf, negativeTrades=${losses.size}"
    }

    private fun printTradeStats(label: String, trades: List<Trade>) {
        val wins = trades.filter { it.r > 0.0 }
        val losses = trades.filter { it.r < 0.0 }
        val grossProfit = wins.sumOf { it.r }
        val grossLoss = -losses.sumOf { it.r }
        val net = trades.sumOf { it.r }
        val pf = if (grossLoss > 0.0) grossProfit / grossLoss else Double.POSITIVE_INFINITY
        println("XAU_REPLAY_$label trades=${trades.size}, wins=${wins.size}, losses=${losses.size}, winRate=${if (trades.isEmpty()) 0.0 else wins.size * 100.0 / trades.size}, netR=$net, PF=$pf, SL=${trades.count { it.exit == "SL" }}, TP3=${trades.count { it.exit == "TP3" }}, DATA_END=${trades.count { it.exit == "DATA_END" }}")
    }
}
