package com.goldanalyzer

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.io.FileInputStream
import java.util.zip.GZIPInputStream

/**
 * Research replay of production SignalEngine using uploaded CSV candles.
 * Candles are treated as mid prices; executable Bid/Ask is approximated using
 * the observed 0.15 USD/oz spread. This is not a full broker execution model.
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

    private data class Trade(
        val entryDate: LocalDate,
        val r: Double,
        val exit: String,
        val riskDistance: Double,
        val isBuy: Boolean,
        val signalScore: Int,
        val adx: Double?,
        val entryHourTehran: Int,
        val regimeAtSignal: String,
        val rangePosition: Double
    )

    private data class ReplayResult(
        val closed: List<Trade>,
        val openAtDataEnd: Int,
        val skippedInvalidEntry: Int
    )

    private val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val dailyZone = ZoneId.of("Australia/Sydney")
    private val spreadUsdPerOz = 0.15
    private val halfSpread = spreadUsdPerOz / 2.0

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
            val replay = replay(rows, config)
            reports += formatReport(config, rows, replay)
            reports += rangeStrategyStats(config.name, replayPivotRange(rows, config))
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
        if (config.intervalMinutes == null) return loadDailySeedRows()
        val file = File("../${config.name}_filtered_6m.csv")
        require(file.isFile) { "CSV not found from app module working directory: ${file.absolutePath}" }
        val lines = file.readLines()
        require(lines.isNotEmpty()) { "Empty CSV: ${file.name}" }
        val expectedHeader = "datetime,open,high,low,close"
        require(lines.first().removePrefix("\uFEFF").trim().startsWith(expectedHeader)) {
            "Unexpected CSV header in ${file.name}: ${lines.first()}"
        }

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

    /** Load the full 250-candle D1 archive bundled with the app, not the shorter 148-row CSV. */
    private fun loadDailySeedRows(): List<Row> {
        val file = File("src/main/assets/xau_history_seed.csv.gz")
        require(file.isFile) { "Daily seed not found: ${file.absolutePath}" }
        val rows = mutableListOf<Row>()
        GZIPInputStream(FileInputStream(file)).bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { line ->
                val cells = line.split(',')
                if (cells.size != 7 || cells[0] != "D1") return@forEach
                val date = LocalDate.parse(cells[1])
                val open = cells[2].toDouble()
                val high = cells[3].toDouble()
                val low = cells[4].toDouble()
                val close = cells[5].toDouble()
                val volume = cells[6].toDoubleOrNull() ?: 0.0
                val openMillis = date.atStartOfDay(dailyZone).toInstant().toEpochMilli()
                val closeMillis = date.plusDays(1).atStartOfDay(dailyZone)
                    .toInstant().toEpochMilli() - 1L
                rows += Row(
                    candle = Candle(openMillis, open, high, low, close, volume, closeMillis),
                    date = date,
                    open = open,
                    high = high,
                    low = low,
                    close = close
                )
            }
        }
        require(rows.size == 250) { "Expected 250 D1 seed candles, found ${rows.size}" }
        return rows.sortedBy { it.candle.openTime }
    }

    /**
     * Entry is next candle open. Longs enter at Ask and exit at Bid;
     * shorts enter at Bid and exit at Ask. SL/TP triggers use executable-side
     * candle extremes. DATA_END positions are kept open and excluded from P/L.
     */
    private fun replay(rows: List<Row>, config: Config): ReplayResult {
        val policy = XauSignalPolicy.forInterval(config.intervalMinutes, true)
        val closed = mutableListOf<Trade>()
        var openAtDataEnd = 0
        var skippedInvalidEntry = 0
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
            val entryBar = rows[entryIndex]
            val isBuy = signal.type == SignalType.BUY
            val closesForRegime = history.map { it.close }
            val ema20Now = TechnicalIndicators.ema(closesForRegime, 20).last()
            val ema50Now = TechnicalIndicators.ema(closesForRegime, 50).last()
            val emaLongNow = TechnicalIndicators.ema(closesForRegime, config.longEmaPeriod).last()
            val atrNow = signal.atr
            val regime = when {
                signal.adx != null && signal.adx >= 20.0 &&
                    ema20Now != null && ema50Now != null && emaLongNow != null &&
                    ema20Now > ema50Now && ema50Now > emaLongNow -> "UP_TREND"
                signal.adx != null && signal.adx >= 20.0 &&
                    ema20Now != null && ema50Now != null && emaLongNow != null &&
                    ema20Now < ema50Now && ema50Now < emaLongNow -> "DOWN_TREND"
                signal.adx != null && signal.adx < 20.0 &&
                    ema20Now != null && ema50Now != null && atrNow > 0.0 &&
                    kotlin.math.abs(ema20Now - ema50Now) <= atrNow * 0.5 -> "RANGE"
                else -> "MIXED"
            }
            val srWindow = history.takeLast(40)
            val srLow = srWindow.minOf { it.low }
            val srHigh = srWindow.maxOf { it.high }
            val rangePosition = if (srHigh > srLow) {
                ((signalBar.close - srLow) / (srHigh - srLow)).coerceIn(0.0, 1.0)
            } else 0.5
            // Keep production SL/TP levels anchored to the signal candle close.
            // Do not recalculate them from the fill price: Bid/Ask must be a real cost.
            val entry = if (isBuy) entryBar.open + halfSpread else entryBar.open - halfSpread
            val stop = signal.stopLoss
            val target = signal.takeProfit3
            val riskDistance = if (isBuy) entry - stop else stop - entry
            if (!riskDistance.isFinite() || riskDistance <= 0.0 ||
                (isBuy && target <= entry) || (!isBuy && target >= entry)) {
                skippedInvalidEntry++
                i++
                continue
            }

            var exitPrice: Double? = null
            var exitIndex = entryIndex
            var exitReason = "DATA_END"

            for (j in entryIndex..rows.lastIndex) {
                val bar = rows[j]
                // Longs liquidate at Bid; shorts cover at Ask.
                val executableHigh = if (isBuy) bar.high - halfSpread else bar.high + halfSpread
                val executableLow = if (isBuy) bar.low - halfSpread else bar.low + halfSpread
                val stopHit = if (isBuy) executableLow <= stop else executableHigh >= stop
                val targetHit = if (isBuy) executableHigh >= target else executableLow <= target
                // Conservative same-candle rule: stop wins if both levels are touched.
                if (stopHit) { exitPrice = stop; exitIndex = j; exitReason = "SL"; break }
                if (targetHit) { exitPrice = target; exitIndex = j; exitReason = "TP3"; break }
            }

            if (exitPrice == null) {
                openAtDataEnd++
                break
            }

            val signedMove = if (isBuy) exitPrice - entry else entry - exitPrice
            val tehranHour = java.time.Instant.ofEpochMilli(entryBar.candle.openTime)
                .atZone(ZoneId.of("Asia/Tehran")).hour
            closed.add(
                Trade(
                    entryDate = entryBar.date,
                    r = signedMove / riskDistance,
                    exit = exitReason,
                    riskDistance = riskDistance,
                    isBuy = isBuy,
                    signalScore = signal.score,
                    adx = signal.adx,
                    entryHourTehran = tehranHour,
                    regimeAtSignal = regime,
                    rangePosition = rangePosition
                )
            )
            i = maxOf(entryIndex, exitIndex) + 1
        }
        return ReplayResult(closed, openAtDataEnd, skippedInvalidEntry)
    }

    private fun formatReport(config: Config, rows: List<Row>, replay: ReplayResult): String {
        val cutoff = LocalDate.parse("2026-10-01")
        val train = replay.closed.filter { it.entryDate < cutoff }
        val test = replay.closed.filter { !it.entryDate.isBefore(cutoff) }
        return buildString {
            appendLine(
                "XAU_REPLAY ${config.name}: candles=${rows.size}, first=${rows.first().date}, " +
                    "last=${rows.last().date}, min=${config.minimumCandles}, ema=${config.longEmaPeriod}, " +
                    "spreadUsdPerOz=$spreadUsdPerOz, openAtDataEnd=${replay.openAtDataEnd}"
            )
            appendLine(tradeStats("ALL_CLOSED", replay.closed))
            appendLine(tradeStats("TRAIN_CLOSED", train))
            appendLine(tradeStats("OOS_CLOSED", test))
            appendLine(regimeDirectionStats(config.name, test))
            appendLine(rangeLocationStats(config.name, test))
            if (config.name == "M5") {
                appendLine(tradeStats("OOS_BUY_ONLY", test.filter { it.isBuy }))
                appendLine(tradeStats("OOS_SELL_ONLY", test.filter { !it.isBuy }))
                appendLine(m5Diagnostics(test))
                appendLine(m5ScoreBuckets(test))
                appendLine(m5AdxBuckets(test))
                appendLine(m5TehranHourBuckets(test))
                test.groupBy { it.entryDate.withDayOfMonth(1) }.toSortedMap().forEach { (month, monthly) ->
                    appendLine("XAU_M5_MONTH_DIRECTION " + month + " BUY: " + tradeStats("BUY", monthly.filter { it.isBuy }))
                    appendLine("XAU_M5_MONTH_DIRECTION " + month + " SELL: " + tradeStats("SELL", monthly.filter { !it.isBuy }))
                }
            }
            for (slippage in listOf(0.0, 0.02, 0.05)) {
                appendLine(costStats("OOS_SLIPPAGE_PER_SIDE_$slippage", test, slippage))
            }
            test.groupBy { it.entryDate.withDayOfMonth(1) }.toSortedMap().forEach { (month, monthly) ->
                appendLine("XAU_MONTH ${config.name} ${month}: ${tradeStats("OOS_MONTH_CLOSED", monthly)}")
            }
        }
    }



    private data class RangeTrade(
        val entryDate: LocalDate,
        val isBuy: Boolean,
        val r: Double,
        val exit: String,
        val rangeWidthAtr: Double,
        val supportTouches: Int,
        val resistanceTouches: Int
    )

    /**
     * Independent range-only strategy research.
     * Pivot points are confirmed only after three candles to their right have closed.
     * Support/resistance use past confirmed pivots only; no future candle is consulted.
     */
    private fun replayPivotRange(rows: List<Row>, config: Config): List<RangeTrade> {
        val trades = mutableListOf<RangeTrade>()
        val atrPeriod = 14
        val pivotSide = 3
        val lookback = 120
        var i = maxOf(config.minimumCandles, 160)

        while (i < rows.lastIndex) {
            val historyStart = maxOf(0, i - 999)
            val history = rows.subList(historyStart, i + 1)
            val candles = history.map { it.candle }
            val atr = TechnicalIndicators.atr(candles, atrPeriod).lastOrNull()
            if (atr == null || atr <= 0.0 || !atr.isFinite()) { i++; continue }

            // A pivot at p is usable at i only when its three right-side candles are closed.
            val firstPivot = maxOf(historyStart + pivotSide, i - lookback + pivotSide)
            val lastPivot = i - pivotSide
            val pivotHighs = mutableListOf<Double>()
            val pivotLows = mutableListOf<Double>()
            for (p in firstPivot..lastPivot) {
                val local = rows.subList(p - pivotSide, p + pivotSide + 1)
                val bar = rows[p]
                if (bar.high >= local.maxOf { it.high } &&
                    local.count { it.high == bar.high } == 1) pivotHighs += bar.high
                if (bar.low <= local.minOf { it.low } &&
                    local.count { it.low == bar.low } == 1) pivotLows += bar.low
            }
            if (pivotHighs.size < 2 || pivotLows.size < 2) { i++; continue }

            val resistance = pivotHighs.maxOrNull()
            val support = pivotLows.minOrNull()
            if (resistance == null || support == null) { i++; continue }
            val width = resistance - support
            val widthAtr = width / atr
            if (width <= 0.0 || widthAtr !in 2.5..12.0) { i++; continue }

            val tolerance = atr * 0.45
            val resistanceTouches = pivotHighs.count { resistance - it <= tolerance }
            val supportTouches = pivotLows.count { it - support <= tolerance }
            if (resistanceTouches < 2 || supportTouches < 2) { i++; continue }

            // Avoid calling a strong directional move a range: 20-bar EMA slope must be modest.
            val closes = candles.map { it.close }
            val ema20 = TechnicalIndicators.ema(closes, 20)
            val nowEma = ema20.lastOrNull()
            val priorEma = ema20.getOrNull((ema20.size - 1 - 10).coerceAtLeast(0))
            if (nowEma == null || priorEma == null) { i++; continue }
            if (kotlin.math.abs(nowEma - priorEma) > atr * 0.9) { i++; continue }

            val signalBar = rows[i]
            val lowerZone = support + width * 0.25
            val upperZone = resistance - width * 0.25
            val buy = signalBar.low <= support + tolerance &&
                signalBar.close > signalBar.open &&
                signalBar.close <= lowerZone
            val sell = signalBar.high >= resistance - tolerance &&
                signalBar.close < signalBar.open &&
                signalBar.close >= upperZone
            if (!buy && !sell) { i++; continue }

            val entryIndex = i + 1
            val entryBar = rows[entryIndex]
            val isBuy = buy
            val entry = if (isBuy) entryBar.open + halfSpread else entryBar.open - halfSpread
            val stop = if (isBuy) support - atr * 0.35 else resistance + atr * 0.35
            val target = if (isBuy) resistance - tolerance else support + tolerance
            val risk = if (isBuy) entry - stop else stop - entry
            val reward = if (isBuy) target - entry else entry - target
            if (risk <= 0.0 || reward <= 0.0 || !risk.isFinite() || !reward.isFinite()) {
                i++; continue
            }
            // Require at least 1.2R potential to the opposite range boundary.
            if (reward / risk < 1.2) { i++; continue }

            var exitPrice: Double? = null
            var exitIndex = entryIndex
            var exitReason = "DATA_END"
            for (j in entryIndex..rows.lastIndex) {
                val bar = rows[j]
                val executableHigh = if (isBuy) bar.high - halfSpread else bar.high + halfSpread
                val executableLow = if (isBuy) bar.low - halfSpread else bar.low + halfSpread
                val stopHit = if (isBuy) executableLow <= stop else executableHigh >= stop
                val targetHit = if (isBuy) executableHigh >= target else executableLow <= target
                if (stopHit) { exitPrice = stop; exitIndex = j; exitReason = "SL"; break }
                if (targetHit) { exitPrice = target; exitIndex = j; exitReason = "RANGE_TARGET"; break }
            }
            if (exitPrice != null) {
                val move = if (isBuy) exitPrice - entry else entry - exitPrice
                trades += RangeTrade(
                    entryDate = entryBar.date,
                    isBuy = isBuy,
                    r = move / risk,
                    exit = exitReason,
                    rangeWidthAtr = widthAtr,
                    supportTouches = supportTouches,
                    resistanceTouches = resistanceTouches
                )
            } else {
                break
            }
            i = maxOf(entryIndex, exitIndex) + 1
        }
        return trades
    }

    private fun rangeStrategyStats(name: String, trades: List<RangeTrade>): String {
        val cutoff = LocalDate.parse("2026-10-01")
        val oos = trades.filter { !it.entryDate.isBefore(cutoff) }
        fun stats(label: String, group: List<RangeTrade>): String {
            val wins = group.filter { it.r > 0.0 }
            val losses = group.filter { it.r < 0.0 }
            val grossWin = wins.sumOf { it.r }
            val grossLoss = -losses.sumOf { it.r }
            val pf = if (grossLoss == 0.0) Double.POSITIVE_INFINITY else grossWin / grossLoss
            val net = group.sumOf { it.r }
            return "$label n=${group.size}, wins=${wins.size}, netR=$net, PF=$pf, winPct=${if (group.isEmpty()) 0.0 else wins.size * 100.0 / group.size}"
        }
        val monthly = oos.groupBy { it.entryDate.withDayOfMonth(1) }.toSortedMap()
            .entries.joinToString(" | ") { (month, group) -> stats(month.toString(), group) }
        return "XAU_PIVOT_RANGE $name " + stats("ALL", trades) + " | " +
            stats("OOS", oos) + " | BUY " + stats("BUY", oos.filter { it.isBuy }) +
            " | SELL " + stats("SELL", oos.filter { !it.isBuy }) + " | MONTHS " + monthly
    }

    private fun regimeDirectionStats(name: String, trades: List<Trade>): String {
        val parts = mutableListOf<String>()
        for (regime in listOf("UP_TREND", "DOWN_TREND", "RANGE", "MIXED")) {
            val group = trades.filter { it.regimeAtSignal == regime }
            parts += "$regime ALL " + compactStats(group)
            parts += "$regime BUY " + compactStats(group.filter { it.isBuy })
            parts += "$regime SELL " + compactStats(group.filter { !it.isBuy })
        }
        return "XAU_REGIME_DIRECTION $name " + parts.joinToString(" | ")
    }

    private fun rangeLocationStats(name: String, trades: List<Trade>): String {
        val rangeTrades = trades.filter { it.regimeAtSignal == "RANGE" }
        val parts = listOf(
            "LOWER_THIRD_BUY" to rangeTrades.filter { it.isBuy && it.rangePosition <= 0.3333 },
            "LOWER_THIRD_SELL" to rangeTrades.filter { !it.isBuy && it.rangePosition <= 0.3333 },
            "MIDDLE_BUY" to rangeTrades.filter { it.isBuy && it.rangePosition > 0.3333 && it.rangePosition < 0.6667 },
            "MIDDLE_SELL" to rangeTrades.filter { !it.isBuy && it.rangePosition > 0.3333 && it.rangePosition < 0.6667 },
            "UPPER_THIRD_BUY" to rangeTrades.filter { it.isBuy && it.rangePosition >= 0.6667 },
            "UPPER_THIRD_SELL" to rangeTrades.filter { !it.isBuy && it.rangePosition >= 0.6667 }
        )
        return "XAU_RANGE_LOCATION $name " + parts.joinToString(" | ") {
            it.first + " " + compactStats(it.second)
        }
    }

    private fun m5Diagnostics(trades: List<Trade>): String {
        var equity = 0.0
        var peak = 0.0
        var maxDrawdown = 0.0
        var losingStreak = 0
        var maxLosingStreak = 0
        for (trade in trades) {
            equity += trade.r
            peak = maxOf(peak, equity)
            maxDrawdown = maxOf(maxDrawdown, peak - equity)
            if (trade.r < 0.0) {
                losingStreak++
                maxLosingStreak = maxOf(maxLosingStreak, losingStreak)
            } else {
                losingStreak = 0
            }
        }
        val avgR = if (trades.isEmpty()) 0.0 else trades.sumOf { it.r } / trades.size
        val activeDays = trades.map { it.entryDate }.distinct().size
        return "XAU_M5_DIAGNOSTICS maxDrawdownR=$maxDrawdown, " +
            "maxConsecutiveLosses=$maxLosingStreak, averageRPerTrade=$avgR, " +
            "activeEntryDays=$activeDays, tradesPerActiveDay=${if (activeDays == 0) 0.0 else trades.size.toDouble() / activeDays}"
    }

    private fun m5ScoreBuckets(trades: List<Trade>): String {
        val parts = mutableListOf<String>()
        for (buy in listOf(true, false)) {
            val side = if (buy) "BUY" else "SELL"
            val selected = trades.filter { it.isBuy == buy }
            val ranges = if (buy) listOf(40..49, 50..59, 60..100) else listOf(-49..-40, -59..-50, -100..-60)
            for (range in ranges) {
                val bucket = selected.filter { it.signalScore in range }
                parts += side + " score=" + range + " " + compactStats(bucket)
            }
        }
        return "XAU_M5_SCORE_BUCKETS " + parts.joinToString(" | ")
    }

    private fun m5AdxBuckets(trades: List<Trade>): String {
        val parts = mutableListOf<String>()
        val ranges = listOf(
            "lt15" to { v: Double -> v < 15.0 },
            "15to20" to { v: Double -> v >= 15.0 && v < 20.0 },
            "20to25" to { v: Double -> v >= 20.0 && v < 25.0 },
            "25to35" to { v: Double -> v >= 25.0 && v < 35.0 },
            "ge35" to { v: Double -> v >= 35.0 }
        )
        for ((label, accepts) in ranges) {
            val bucket = trades.filter { it.adx?.let(accepts) == true }
            parts += label + " " + compactStats(bucket)
        }
        parts += "adxNull " + compactStats(trades.filter { it.adx == null })
        return "XAU_M5_ADX_BUCKETS " + parts.joinToString(" | ")
    }

    private fun m5TehranHourBuckets(trades: List<Trade>): String {
        val parts = trades.groupBy { it.entryHourTehran / 4 * 4 }
            .toSortedMap()
            .map { (start, bucket) ->
                val end = (start + 3).coerceAtMost(23)
                start.toString() + "-" + end + " " + compactStats(bucket)
            }
        return "XAU_M5_TEHRAN_HOURS " + parts.joinToString(" | ")
    }

    private fun compactStats(trades: List<Trade>): String {
        val wins = trades.filter { it.r > 0.0 }
        val losses = trades.filter { it.r < 0.0 }
        val grossProfit = wins.sumOf { it.r }
        val grossLoss = -losses.sumOf { it.r }
        val net = trades.sumOf { it.r }
        val pf = if (grossLoss > 0.0) grossProfit / grossLoss else Double.POSITIVE_INFINITY
        val winPct = if (trades.isEmpty()) 0.0 else wins.size * 100.0 / trades.size
        return "n=" + trades.size + ", netR=" + net + ", PF=" + pf + ", winPct=" + winPct
    }

    private fun tradeStats(label: String, trades: List<Trade>): String {
        val wins = trades.filter { it.r > 0.0 }
        val losses = trades.filter { it.r < 0.0 }
        val grossProfit = wins.sumOf { it.r }
        val grossLoss = -losses.sumOf { it.r }
        val net = trades.sumOf { it.r }
        val pf = if (grossLoss > 0.0) grossProfit / grossLoss else Double.POSITIVE_INFINITY
        return "XAU_REPLAY_$label trades=${trades.size}, wins=${wins.size}, losses=${losses.size}, " +
            "winRate=${if (trades.isEmpty()) 0.0 else wins.size * 100.0 / trades.size}, " +
            "netR=$net, PF=$pf, SL=${trades.count { it.exit == "SL" }}, TP3=${trades.count { it.exit == "TP3" }}"
    }

    // Slippage is charged adversely on both entry and exit, in USD per ounce per side.
    private fun costStats(label: String, trades: List<Trade>, slippagePerSide: Double): String {
        val adjusted = trades.map { trade ->
            trade.r - (2.0 * slippagePerSide / trade.riskDistance)
        }
        val wins = adjusted.filter { it > 0.0 }
        val losses = adjusted.filter { it < 0.0 }
        val grossProfit = wins.sum()
        val grossLoss = -losses.sum()
        val net = adjusted.sum()
        val pf = if (grossLoss > 0.0) grossProfit / grossLoss else Double.POSITIVE_INFINITY
        return "$label spreadAlreadyIncluded=true, slippageUsdPerSide=$slippagePerSide, " +
            "closedTrades=${trades.size}, winRate=${if (adjusted.isEmpty()) 0.0 else wins.size * 100.0 / adjusted.size}, " +
            "netR=$net, PF=$pf, negativeTrades=${losses.size}"
    }
}
