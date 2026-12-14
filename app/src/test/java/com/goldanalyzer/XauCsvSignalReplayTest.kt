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
        return loadRowsFromCsv(File("../${config.name}_filtered_6m.csv"), config)
    }

    private fun loadRowsFromCsv(file: File, config: Config): List<Row> {
        require(file.isFile) { "CSV not found: ${file.absolutePath}" }
        val lines = file.readLines()
        require(lines.isNotEmpty()) { "Empty CSV: ${file.name}" }
        val expectedHeader = "datetime,open,high,low,close"
        require(lines.first().removePrefix("\uFEFF").trim().startsWith(expectedHeader)) {
            "Unexpected CSV header in ${file.name}: ${lines.first()}"
        }

        val intervalMillis = config.intervalMinutes!!.toLong() * 60_000L
        return lines.drop(1).filter { it.isNotBlank() }.map { line ->
            val cells = line.split(',')
            require(cells.size >= 5) { "Malformed CSV row in ${file.name}: $line" }
            val localDateTime = LocalDateTime.parse(cells[0], formatter)
            val open = cells[1].toDouble()
            val high = cells[2].toDouble()
            val low = cells[3].toDouble()
            val close = cells[4].toDouble()
            val openMillis = localDateTime.toInstant(ZoneOffset.UTC).toEpochMilli()
            Row(
                candle = Candle(openMillis, open, high, low, close, 0.0, openMillis + intervalMillis),
                date = localDateTime.toLocalDate(),
                open = open,
                high = high,
                low = low,
                close = close
            )
        }.sortedBy { it.candle.openTime }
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




    /** Causal snapshots; sampled every five bars to reduce overlapping 20-bar outcomes. */
    private data class BoundarySample(
        val date: LocalDate, val outcome: String, val widthAtr: Double,
        val emaDriftAtr: Double, val supportAge: Int, val resistanceAge: Int,
        val minTouches: Int, val maxSpreadAtr: Double, val minReactionAtr: Double,
        val position: Double, val nearestBoundaryAtr: Double,
        val bodyRatio: Double, val closeLocation: Double
    )

    @Test
    fun causalBoundaryPredictorDiagnostics() {
        val configs = listOf(
            Config("M5", 5, 200, 200), Config("M15", 15, 200, 200),
            Config("M30", 30, 160, 160), Config("H1", 60, 130, 100)
        )
        for (config in configs) {
            val samples = collectBoundarySamples(loadRows(config), config)
            val oos = samples.filter { !it.date.isBefore(LocalDate.parse("2026-10-01")) }
            fun stats(label: String, group: List<BoundarySample>): String {
                val confirmed = group.count { it.outcome.startsWith("CONFIRMED_") }
                val failed = group.count { it.outcome.startsWith("FAILED_") }
                val unresolved = group.count { it.outcome.startsWith("UNRESOLVED_") }
                val noBreak = group.count { it.outcome == "NO_BREAK_20" }
                val decisive = confirmed + failed + noBreak
                return "$label n=${group.size} confirmed=${confirmed} confirmedPct=${if (group.isEmpty()) 0.0 else confirmed * 100.0 / group.size} failed=${failed} noBreak=${noBreak} unresolved=${unresolved} decisiveConfirmedPct=${if (decisive == 0) 0.0 else confirmed * 100.0 / decisive}"
            }
            val buckets = listOf(
                "WIDTH_lt4" to oos.filter { it.widthAtr < 4.0 },
                "WIDTH_4to6" to oos.filter { it.widthAtr >= 4.0 && it.widthAtr < 6.0 },
                "WIDTH_ge6" to oos.filter { it.widthAtr >= 6.0 },
                "DRIFT_lt0.25" to oos.filter { it.emaDriftAtr < 0.25 },
                "DRIFT_0.25to0.5" to oos.filter { it.emaDriftAtr >= 0.25 && it.emaDriftAtr < 0.5 },
                "DRIFT_ge0.5" to oos.filter { it.emaDriftAtr >= 0.5 },
                "TOUCHES_min2" to oos.filter { it.minTouches == 2 },
                "TOUCHES_min3plus" to oos.filter { it.minTouches >= 3 },
                "AGE_fresh20" to oos.filter { maxOf(it.supportAge, it.resistanceAge) <= 20 },
                "AGE_21to60" to oos.filter { maxOf(it.supportAge, it.resistanceAge) in 21..60 },
                "AGE_stale60plus" to oos.filter { maxOf(it.supportAge, it.resistanceAge) > 60 },
                "SPREAD_le0.25" to oos.filter { it.maxSpreadAtr <= 0.25 },
                "SPREAD_0.25to0.5" to oos.filter { it.maxSpreadAtr > 0.25 && it.maxSpreadAtr <= 0.5 },
                "SPREAD_gt0.5" to oos.filter { it.maxSpreadAtr > 0.5 },
                "REACTION_lt0.5" to oos.filter { it.minReactionAtr < 0.5 },
                "REACTION_0.5to1" to oos.filter { it.minReactionAtr >= 0.5 && it.minReactionAtr < 1.0 },
                "REACTION_ge1" to oos.filter { it.minReactionAtr >= 1.0 },
                "NEAR_lt0.5" to oos.filter { it.nearestBoundaryAtr < 0.5 },
                "NEAR_0.5to1" to oos.filter { it.nearestBoundaryAtr >= 0.5 && it.nearestBoundaryAtr < 1.0 },
                "NEAR_ge1" to oos.filter { it.nearestBoundaryAtr >= 1.0 },
                "POSITION_lower" to oos.filter { it.position <= 0.3333 },
                "POSITION_middle" to oos.filter { it.position > 0.3333 && it.position < 0.6667 },
                "POSITION_upper" to oos.filter { it.position >= 0.6667 },
                "BODY_lt0.25" to oos.filter { it.bodyRatio < 0.25 },
                "BODY_0.25to0.5" to oos.filter { it.bodyRatio >= 0.25 && it.bodyRatio < 0.5 },
                "BODY_ge0.5" to oos.filter { it.bodyRatio >= 0.5 },
                "CLOSE_lt0.3" to oos.filter { it.closeLocation < 0.3 },
                "CLOSE_0.3to0.7" to oos.filter { it.closeLocation >= 0.3 && it.closeLocation <= 0.7 },
                "CLOSE_gt0.7" to oos.filter { it.closeLocation > 0.7 }
            )
            println("XAU_CAUSAL_BOUNDARY ${config.name} " + stats("ALL", samples) +
                " | " + stats("OOS_OCT_DEC", oos) + " | OOS_FEATURES " +
                buckets.joinToString(" | ") { stats(it.first, it.second) })
        }
    }


    /**
     * Non-overlapping, pre-fixed boundary predictor check.
     * Each snapshot is exactly 20 bars apart, matching the 20-bar label horizon,
     * so outcome windows do not overlap. Thresholds are fixed from the prior
     * exploratory pass; this is a robustness check, not a pristine untouched test.
     */
    @Test
    fun nonOverlappingFixedBoundaryRules() {
        val configs = listOf(
            Config("M5", 5, 200, 200), Config("M15", 15, 200, 200),
            Config("M30", 30, 160, 160), Config("H1", 60, 130, 100)
        )
        val cutoff = LocalDate.parse("2026-10-01")
        for (config in configs) {
            val samples = collectBoundarySamples(loadRows(config), config, stepBars = 20)
            val train = samples.filter { it.date.isBefore(cutoff) }
            val test = samples.filter { !it.date.isBefore(cutoff) }

            fun report(label: String, group: List<BoundarySample>): String {
                val n = group.size
                val confirmed = group.count { it.outcome.startsWith("CONFIRMED_") }
                val failed = group.count { it.outcome.startsWith("FAILED_") }
                val noBreak = group.count { it.outcome == "NO_BREAK_20" }
                val unresolved = group.count { it.outcome.startsWith("UNRESOLVED_") }
                val decisive = confirmed + failed + noBreak
                val rate = if (n == 0) 0.0 else confirmed * 100.0 / n
                val decisiveRate = if (decisive == 0) 0.0 else confirmed * 100.0 / decisive
                val p = if (decisive == 0) 0.0 else confirmed.toDouble() / decisive
                val z = 1.96
                val d = decisive.coerceAtLeast(1).toDouble()
                val denom = 1.0 + z * z / d
                val center = (p + z * z / (2.0 * d)) / denom
                val margin = z * kotlin.math.sqrt((p * (1.0 - p) / d +
                    z * z / (4.0 * d * d)) / (denom * denom))
                return "$label n=$n decisive=$decisive confirmed=$confirmed rateAll=${"%.1f".format(rate)}% " +
                    "decisiveRate=${"%.1f".format(decisiveRate)}% Wilson95=[${"%.1f".format((center-margin)*100.0)}," +
                    "${"%.1f".format((center+margin)*100.0)}] failed=$failed noBreak=$noBreak unresolved=$unresolved"
            }

            val rules = listOf(
                "ALL" to test,
                "NARROW_width_lt4" to test.filter { it.widthAtr < 4.0 },
                "NEAR_boundary_lt0.5" to test.filter { it.nearestBoundaryAtr < 0.5 },
                "FIXED_combo_width_lt4_and_near_lt0.5" to test.filter {
                    it.widthAtr < 4.0 && it.nearestBoundaryAtr < 0.5
                },
                "CONTROL_width_ge4_or_far" to test.filter {
                    it.widthAtr >= 4.0 || it.nearestBoundaryAtr >= 0.5
                }
            )
            println("XAU_NONOVERLAP_FIXED ${config.name} " +
                report("TRAIN_JAN_SEP_ALL", train) + " | " +
                report("TEST_OCT_DEC_ALL", test) + " | " +
                rules.joinToString(" | ") { report(it.first, it.second) })
            test.groupBy { it.date.withDayOfMonth(1) }.toSortedMap().forEach { (month, monthRows) ->
                println("XAU_NONOVERLAP_MONTH ${config.name} $month " +
                    rules.drop(1).joinToString(" | ") { (label, _) ->
                        val group = monthRows.filter { sample ->
                            when (label) {
                                "NARROW_width_lt4" -> sample.widthAtr < 4.0
                                "NEAR_boundary_lt0.5" -> sample.nearestBoundaryAtr < 0.5
                                "FIXED_combo_width_lt4_and_near_lt0.5" ->
                                    sample.widthAtr < 4.0 && sample.nearestBoundaryAtr < 0.5
                                else -> sample.widthAtr >= 4.0 || sample.nearestBoundaryAtr >= 0.5
                            }
                        }
                        report(label, group)
                    })
            }
        }
    }

    /**
     * Frozen-threshold validation on newly fetched M5 candles after the old
     * dataset's last date (2026-12-11). Historical candles are retained only
     * for EMA/pivot warm-up; only post-cutoff snapshots are scored.
     */
    @Test
    fun liveFutureM5BoundaryHoldout() {
        val file = File("../M5_live_future.csv")
        if (!file.isFile) {
            println("XAU_LIVE_HOLDOUT_SKIPPED: manual workflow_dispatch fetch was not run")
            return
        }
        val config = Config("M5", 5, 200, 200)
        val rows = loadRowsFromCsv(file, config)
        require(rows.size >= 300) { "Insufficient fresh M5 history for EMA200: ${rows.size}" }
        require(rows.zipWithNext().all { it.first.candle.openTime < it.second.candle.openTime }) {
            "Fresh M5 candles are not strictly chronological"
        }
        require(rows.all { TimeframeAnalysisStore.isValidCandle(it.candle) }) {
            "Fresh M5 file contains invalid OHLC candles"
        }
        val oldDataEnd = LocalDate.parse("2026-12-11")
        require(rows.last().date.isAfter(oldDataEnd)) {
            "No new M5 candles after frozen historical cutoff $oldDataEnd; latest=${rows.last().date}"
        }

        // Every outcome window is 20 bars and snapshots are 20 bars apart.
        val samples = collectBoundarySamples(rows, config, stepBars = 20)
            .filter { it.date.isAfter(oldDataEnd) && it.outcome != "CENSORED" }
        fun report(label: String, group: List<BoundarySample>): String {
            val n = group.size
            val confirmed = group.count { it.outcome.startsWith("CONFIRMED_") }
            val failed = group.count { it.outcome.startsWith("FAILED_") }
            val noBreak = group.count { it.outcome == "NO_BREAK_20" }
            val unresolved = group.count { it.outcome.startsWith("UNRESOLVED_") }
            val decisive = confirmed + failed + noBreak
            val p = if (decisive == 0) 0.0 else confirmed.toDouble() / decisive
            val z = 1.96
            val d = decisive.coerceAtLeast(1).toDouble()
            val denom = 1.0 + z * z / d
            val center = (p + z * z / (2.0 * d)) / denom
            val margin = z * kotlin.math.sqrt((p * (1.0 - p) / d +
                z * z / (4.0 * d * d)) / (denom * denom))
            return "$label n=$n decisive=$decisive confirmed=$confirmed rateAll=${if (n == 0) 0.0 else confirmed * 100.0 / n} " +
                "decisiveRate=${p * 100.0} Wilson95=[${(center-margin)*100.0},${(center+margin)*100.0}] " +
                "failed=$failed noBreak=$noBreak unresolved=$unresolved"
        }

        val rules = listOf(
            "ALL" to samples,
            "NARROW_width_lt4" to samples.filter { it.widthAtr < 4.0 },
            "NEAR_boundary_lt0.5" to samples.filter { it.nearestBoundaryAtr < 0.5 },
            "FIXED_combo_width_lt4_and_near_lt0.5" to samples.filter {
                it.widthAtr < 4.0 && it.nearestBoundaryAtr < 0.5
            },
            "CONTROL_width_ge4_or_far" to samples.filter {
                it.widthAtr >= 4.0 || it.nearestBoundaryAtr >= 0.5
            }
        )
        println(
            "XAU_LIVE_HOLDOUT M5 first=${samples.minOfOrNull { it.date }} " +
                "last=${samples.maxOfOrNull { it.date }} totalSamples=${samples.size} " +
                rules.joinToString(" | ") { report(it.first, it.second) }
        )
        if (samples.size < 8) {
            println("XAU_LIVE_HOLDOUT_INTERPRETATION INSUFFICIENT_SAMPLE: fewer than 8 non-overlapping post-cutoff observations")
        }
    }

    private fun collectBoundarySamples(rows: List<Row>, config: Config, stepBars: Int = 5): List<BoundarySample> {
        val samples = mutableListOf<BoundarySample>()
        val pivotSide = 3
        val lookback = 120
        var i = maxOf(config.minimumCandles, 160)
        while (i <= rows.lastIndex - 20) {
            val historyStart = maxOf(0, i - 999)
            val history = rows.subList(historyStart, i + 1)
            val candles = history.map { it.candle }
            val atr = TechnicalIndicators.atr(candles, 14).lastOrNull()
            if (atr == null || atr <= 0.0 || !atr.isFinite()) { i += stepBars; continue }
            val firstPivot = maxOf(historyStart + pivotSide, i - lookback + pivotSide)
            val lastPivot = i - pivotSide
            val highs = mutableListOf<PivotPoint>()
            val lows = mutableListOf<PivotPoint>()
            for (p in firstPivot..lastPivot) {
                val local = rows.subList(p - pivotSide, p + pivotSide + 1)
                val bar = rows[p]
                if (bar.high == local.maxOf { it.high } && local.count { it.high == bar.high } == 1) highs += PivotPoint(p, bar.high)
                if (bar.low == local.minOf { it.low } && local.count { it.low == bar.low } == 1) lows += PivotPoint(p, bar.low)
            }
            val tolerance = atr * 0.35
            val supports = clusterPivotZones(lows, tolerance, rows, i, true, atr)
            val resistances = clusterPivotZones(highs, tolerance, rows, i, false, atr)
            val close = rows[i].close
            val support = supports.filter { it.center < close }.maxByOrNull { it.center }
            val resistance = resistances.filter { it.center > close }.minByOrNull { it.center }
            if (support != null && resistance != null) {
                val widthAtr = (resistance.center - support.center) / atr
                if (widthAtr in 2.5..10.0) {
                    val ema = TechnicalIndicators.ema(candles.map { it.close }, 20)
                    val now = ema.lastOrNull()
                    val prior = ema.getOrNull((ema.size - 11).coerceAtLeast(0))
                    if (now != null && prior != null) {
                        val bar = rows[i]
                        val span = (bar.high - bar.low).coerceAtLeast(1e-9)
                        val position = ((close - support.center) / (resistance.center - support.center)).coerceIn(0.0, 1.0)
                        val label = classifyBoundaryOutcome(rows, i, support.center, resistance.center, atr)
                        samples += BoundarySample(
                            date = bar.date, outcome = label.first, widthAtr = widthAtr,
                            emaDriftAtr = kotlin.math.abs(now - prior) / atr,
                            supportAge = i - support.lastIndex, resistanceAge = i - resistance.lastIndex,
                            minTouches = minOf(support.touches, resistance.touches),
                            maxSpreadAtr = maxOf(support.spreadAtr, resistance.spreadAtr),
                            minReactionAtr = minOf(support.medianReactionAtr, resistance.medianReactionAtr),
                            position = position,
                            nearestBoundaryAtr = minOf(close - support.center, resistance.center - close) / atr,
                            bodyRatio = kotlin.math.abs(bar.close - bar.open) / span,
                            closeLocation = ((bar.close - bar.low) / span).coerceIn(0.0, 1.0)
                        )
                    }
                }
            }
            i += stepBars
        }
        return samples
    }

    private data class RangeTrade(
        val entryDate: LocalDate,
        val exitDate: LocalDate,
        val isBuy: Boolean,
        val r: Double,
        val exit: String,
        val rangeWidthAtr: Double,
        val supportTouches: Int,
        val resistanceTouches: Int,
        val rewardRisk: Double,
        val candleBodyRatio: Double,
        val closeLocation: Double,
        val boundaryPenetrationAtr: Double,
        val barsHeld: Int,
        val supportAgeBars: Int,
        val resistanceAgeBars: Int,
        val supportSpreadAtr: Double,
        val resistanceSpreadAtr: Double,
        val supportReactionAtr: Double,
        val resistanceReactionAtr: Double,
        val boundaryOutcome: String,
        val barsToBoundaryEvent: Int
    )

    private data class PivotPoint(val index: Int, val price: Double)
    private data class PriceZone(
        val center: Double,
        val touches: Int,
        val firstIndex: Int,
        val lastIndex: Int,
        val spreadAtr: Double,
        val medianReactionAtr: Double
    )

    /**
     * Causal pivot-zone range test.
     * A pivot becomes usable only after pivotSide completed bars to its right.
     * Pivot prices are clustered into zones; the nearest confirmed support below
     * and resistance above the current close are selected, not the lookback extremes.
     */
    private fun clusterPivotZones(
        points: List<PivotPoint>,
        tolerance: Double,
        rows: List<Row>,
        currentIndex: Int,
        isSupport: Boolean,
        currentAtr: Double
    ): List<PriceZone> {
        if (points.isEmpty() || tolerance <= 0.0) return emptyList()
        val sorted = points.sortedBy { it.price }
        val groups = mutableListOf<MutableList<PivotPoint>>()
        for (point in sorted) {
            val group = groups.lastOrNull()
            if (group == null || point.price - group.map { it.price }.average() > tolerance) {
                groups += mutableListOf(point)
            } else {
                group += point
            }
        }
        return groups.mapNotNull { raw ->
            // Multiple nearby pivots from one short burst count as one reaction.
            val independent = mutableListOf<PivotPoint>()
            for (point in raw.sortedBy { it.index }) {
                if (independent.isEmpty() || point.index - independent.last().index >= 5) {
                    independent += point
                }
            }
            if (independent.size < 2) null else {
                // Measure reactions only over five fully observed bars after each pivot.
                // This deliberately excludes the still-forming/partially observed reaction.
                val reactions = independent
                    .filter { it.index + 5 <= currentIndex }
                    .map { point ->
                        val after = rows.subList(point.index + 1, point.index + 6)
                        val excursion = if (isSupport) {
                            after.maxOf { it.high } - point.price
                        } else {
                            point.price - after.minOf { it.low }
                        }
                        (excursion / currentAtr).coerceAtLeast(0.0)
                    }.sorted()
                val medianReaction = if (reactions.isEmpty()) 0.0 else
                    reactions[reactions.size / 2]
                val prices = independent.map { it.price }
                PriceZone(
                    center = prices.sorted().let { it[it.size / 2] },
                    touches = independent.size,
                    firstIndex = independent.first().index,
                    lastIndex = independent.last().index,
                    spreadAtr = (prices.maxOrNull()!! - prices.minOrNull()!!) / currentAtr,
                    medianReactionAtr = medianReaction
                )
            }
        }
    }

    /**
     * Retrospective label only: after a range signal, classify the first boundary
     * breach using up to 20 subsequent completed closes. Two consecutive closes
     * beyond the boundary confirm acceptance; a return inside within five bars
     * labels a failed break. This label is never used to create a trade.
     */
    private fun classifyBoundaryOutcome(
        rows: List<Row>, signalIndex: Int, support: Double, resistance: Double, atr: Double
    ): Pair<String, Int> {
        val horizon = 20
        val confirmationWindow = 5
        val end = minOf(rows.lastIndex, signalIndex + horizon)
        if (end - signalIndex < horizon) return "CENSORED" to (end - signalIndex)
        val buffer = atr * 0.35
        var direction = 0
        var firstBreach = -1
        for (k in (signalIndex + 1)..end) {
            val close = rows[k].close
            val side = when {
                close > resistance + buffer -> 1
                close < support - buffer -> -1
                else -> 0
            }
            if (side != 0) { direction = side; firstBreach = k; break }
        }
        if (firstBreach < 0) return "NO_BREAK_20" to horizon
        val label = if (direction > 0) "UP" else "DOWN"
        val confirmEnd = minOf(end, firstBreach + confirmationWindow)
        var consecutiveOutside = 1
        for (k in (firstBreach + 1)..confirmEnd) {
            val close = rows[k].close
            val stillOutside = if (direction > 0) close > resistance + buffer
                else close < support - buffer
            if (stillOutside) {
                consecutiveOutside++
                if (consecutiveOutside >= 2) return "CONFIRMED_${label}_BREAK" to (k - signalIndex)
            } else {
                val backInside = if (direction > 0) close <= resistance + buffer
                    else close >= support - buffer
                if (backInside) return "FAILED_${label}_BREAK" to (k - signalIndex)
                consecutiveOutside = 0
            }
        }
        return "UNRESOLVED_${label}_BREACH" to (firstBreach - signalIndex)
    }

    private fun replayPivotRange(rows: List<Row>, config: Config): List<RangeTrade> {
        val trades = mutableListOf<RangeTrade>()
        val pivotSide = 3
        val lookback = 120
        var i = maxOf(config.minimumCandles, 160)

        while (i < rows.lastIndex) {
            val historyStart = maxOf(0, i - 999)
            val history = rows.subList(historyStart, i + 1)
            val candles = history.map { it.candle }
            val atr = TechnicalIndicators.atr(candles, 14).lastOrNull()
            if (atr == null || atr <= 0.0 || !atr.isFinite()) { i++; continue }

            // The latest eligible pivot is i-pivotSide: its right-hand confirmation bars have closed.
            val firstPivot = maxOf(historyStart + pivotSide, i - lookback + pivotSide)
            val lastPivot = i - pivotSide
            val highs = mutableListOf<PivotPoint>()
            val lows = mutableListOf<PivotPoint>()
            for (p in firstPivot..lastPivot) {
                val local = rows.subList(p - pivotSide, p + pivotSide + 1)
                val bar = rows[p]
                if (bar.high == local.maxOf { it.high } && local.count { it.high == bar.high } == 1) {
                    highs += PivotPoint(p, bar.high)
                }
                if (bar.low == local.minOf { it.low } && local.count { it.low == bar.low } == 1) {
                    lows += PivotPoint(p, bar.low)
                }
            }

            val tolerance = atr * 0.35
            val supportZones = clusterPivotZones(lows, tolerance, rows, i, true, atr)
            val resistanceZones = clusterPivotZones(highs, tolerance, rows, i, false, atr)
            val close = rows[i].close
            val support = supportZones.filter { it.center < close }
                .maxByOrNull { it.center }
            val resistance = resistanceZones.filter { it.center > close }
                .minByOrNull { it.center }
            if (support == null || resistance == null) { i++; continue }

            val width = resistance.center - support.center
            val widthAtr = width / atr
            if (widthAtr !in 2.5..10.0) { i++; continue }

            // Reject directional regimes using only causal EMA20 drift over the prior ten bars.
            val closes = candles.map { it.close }
            val ema20 = TechnicalIndicators.ema(closes, 20)
            val emaNow = ema20.lastOrNull()
            val emaPrior = ema20.getOrNull((ema20.size - 11).coerceAtLeast(0))
            if (emaNow == null || emaPrior == null ||
                kotlin.math.abs(emaNow - emaPrior) > atr * 0.75) {
                i++; continue
            }

            // Enter only after a rejection candle at a boundary; never in the middle of the box.
            val bar = rows[i]
            val supportDistance = bar.low - support.center
            val resistanceDistance = resistance.center - bar.high
            val buy = supportDistance in -tolerance..tolerance &&
                bar.close > bar.open && bar.close >= support.center
            val sell = resistanceDistance in -tolerance..tolerance &&
                bar.close < bar.open && bar.close <= resistance.center
            if (!buy && !sell) { i++; continue }

            val isBuy = buy
            val entryBar = rows[i + 1]
            val entry = if (isBuy) entryBar.open + halfSpread else entryBar.open - halfSpread
            val stop = if (isBuy) support.center - atr * 0.45 else resistance.center + atr * 0.45
            // Take profit just inside the opposite confirmed zone, not at an unfillable exact extreme.
            val target = if (isBuy) resistance.center - tolerance else support.center + tolerance
            val risk = if (isBuy) entry - stop else stop - entry
            val reward = if (isBuy) target - entry else entry - target
            if (!risk.isFinite() || !reward.isFinite() || risk <= 0.0 ||
                reward <= 0.0 || reward / risk < 1.3) {
                i++; continue
            }

            var exitPrice: Double? = null
            var exitIndex = i + 1
            var exitReason = "DATA_END"
            for (j in (i + 1)..rows.lastIndex) {
                val future = rows[j]
                val executableHigh = if (isBuy) future.high - halfSpread else future.high + halfSpread
                val executableLow = if (isBuy) future.low - halfSpread else future.low + halfSpread
                val stopHit = if (isBuy) executableLow <= stop else executableHigh >= stop
                val targetHit = if (isBuy) executableHigh >= target else executableLow <= target
                // Conservative same-candle handling.
                if (stopHit) { exitPrice = stop; exitIndex = j; exitReason = "SL"; break }
                if (targetHit) { exitPrice = target; exitIndex = j; exitReason = "RANGE_TARGET"; break }
            }

            if (exitPrice == null) break
            val signedMove = if (isBuy) exitPrice - entry else entry - exitPrice
            val candleSpan = (bar.high - bar.low).coerceAtLeast(1e-9)
            val bodyRatio = kotlin.math.abs(bar.close - bar.open) / candleSpan
            val closeLocation = ((bar.close - bar.low) / candleSpan).coerceIn(0.0, 1.0)
            val penetrationAtr = if (isBuy) (support.center - bar.low) / atr
                else (bar.high - resistance.center) / atr
            val boundaryLabel = classifyBoundaryOutcome(rows, i, support.center, resistance.center, atr)
            trades += RangeTrade(
                entryDate = entryBar.date,
                exitDate = rows[exitIndex].date,
                isBuy = isBuy,
                r = signedMove / risk,
                exit = exitReason,
                rangeWidthAtr = widthAtr,
                supportTouches = support.touches,
                resistanceTouches = resistance.touches,
                rewardRisk = reward / risk,
                candleBodyRatio = bodyRatio,
                closeLocation = closeLocation,
                boundaryPenetrationAtr = penetrationAtr,
                barsHeld = exitIndex - i,
                supportAgeBars = i - support.lastIndex,
                resistanceAgeBars = i - resistance.lastIndex,
                supportSpreadAtr = support.spreadAtr,
                resistanceSpreadAtr = resistance.spreadAtr,
                supportReactionAtr = support.medianReactionAtr,
                resistanceReactionAtr = resistance.medianReactionAtr,
                boundaryOutcome = boundaryLabel.first,
                barsToBoundaryEvent = boundaryLabel.second
            )
            i = exitIndex + 1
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
            var equity = 0.0
            var peak = 0.0
            var maxDd = 0.0
            var streak = 0
            var maxStreak = 0
            group.forEach {
                equity += it.r
                peak = maxOf(peak, equity)
                maxDd = maxOf(maxDd, peak - equity)
                streak = if (it.r < 0.0) streak + 1 else 0
                maxStreak = maxOf(maxStreak, streak)
            }
            val net = group.sumOf { it.r }
            return "$label n=${group.size}, wins=${wins.size}, netR=$net, PF=$pf, winPct=${if (group.isEmpty()) 0.0 else wins.size * 100.0 / group.size}, maxDD_R=$maxDd, maxLossStreak=$maxStreak"
        }
        val monthly = oos.groupBy { it.entryDate.withDayOfMonth(1) }.toSortedMap()
            .entries.joinToString(" | ") { (month, group) -> stats(month.toString(), group) }
        val touchInfo = oos.joinToString { "S${it.supportTouches}/R${it.resistanceTouches}" }
        val boundaryOutcomeStats = oos.groupBy { it.boundaryOutcome }.toSortedMap().entries.joinToString(" | ") { (label, group) ->
            stats(label, group) + ", medianBarsToEvent=" + group.map { it.barsToBoundaryEvent }.sorted().let { values ->
                if (values.isEmpty()) 0 else values[values.size / 2]
            }
        }
        fun bucket(label: String, group: List<RangeTrade>): String = stats(label, group)
        val widthBuckets = listOf(
            "2.5-4ATR" to oos.filter { it.rangeWidthAtr < 4.0 },
            "4-6ATR" to oos.filter { it.rangeWidthAtr >= 4.0 && it.rangeWidthAtr < 6.0 },
            "6-8ATR" to oos.filter { it.rangeWidthAtr >= 6.0 && it.rangeWidthAtr < 8.0 },
            "8-10ATR" to oos.filter { it.rangeWidthAtr >= 8.0 }
        ).joinToString(" | ") { bucket(it.first, it.second) }
        val rrBuckets = listOf(
            "RR1.3-1.6" to oos.filter { it.rewardRisk < 1.6 },
            "RR1.6-2" to oos.filter { it.rewardRisk >= 1.6 && it.rewardRisk < 2.0 },
            "RR2plus" to oos.filter { it.rewardRisk >= 2.0 }
        ).joinToString(" | ") { bucket(it.first, it.second) }
        val touchBuckets = listOf(
            "both2" to oos.filter { it.supportTouches == 2 && it.resistanceTouches == 2 },
            "any3plus" to oos.filter { it.supportTouches >= 3 || it.resistanceTouches >= 3 }
        ).joinToString(" | ") { bucket(it.first, it.second) }
        val candleBuckets = listOf(
            "weakBody_lt0.25" to oos.filter { it.candleBodyRatio < 0.25 },
            "body_0.25-0.5" to oos.filter { it.candleBodyRatio >= 0.25 && it.candleBodyRatio < 0.5 },
            "body_ge0.5" to oos.filter { it.candleBodyRatio >= 0.5 }
        ).joinToString(" | ") { bucket(it.first, it.second) }
        val sideCloseBuckets = listOf(
            "BUY_closeTop_gt0.7" to oos.filter { it.isBuy && it.closeLocation >= 0.7 },
            "BUY_closeLow_lt0.5" to oos.filter { it.isBuy && it.closeLocation < 0.5 },
            "SELL_closeLow_lt0.3" to oos.filter { !it.isBuy && it.closeLocation <= 0.3 },
            "SELL_closeHigh_gt0.5" to oos.filter { !it.isBuy && it.closeLocation > 0.5 }
        ).joinToString(" | ") { bucket(it.first, it.second) }
        val penetrationBuckets = listOf(
            "penetration_lt0.1ATR" to oos.filter { it.boundaryPenetrationAtr < 0.1 },
            "penetration_0.1-0.35ATR" to oos.filter { it.boundaryPenetrationAtr >= 0.1 && it.boundaryPenetrationAtr < 0.35 },
            "penetration_ge0.35ATR" to oos.filter { it.boundaryPenetrationAtr >= 0.35 }
        ).joinToString(" | ") { bucket(it.first, it.second) }
        val holdBuckets = listOf(
            "held_1-3bars" to oos.filter { it.barsHeld in 1..3 },
            "held_4-10bars" to oos.filter { it.barsHeld in 4..10 },
            "held_gt10bars" to oos.filter { it.barsHeld > 10 }
        ).joinToString(" | ") { bucket(it.first, it.second) }
        val zoneAgeBuckets = listOf(
            "fresh_le20" to oos.filter { maxOf(it.supportAgeBars, it.resistanceAgeBars) <= 20 },
            "age21_60" to oos.filter {
                maxOf(it.supportAgeBars, it.resistanceAgeBars) in 21..60
            },
            "stale_gt60" to oos.filter { maxOf(it.supportAgeBars, it.resistanceAgeBars) > 60 }
        ).joinToString(" | ") { bucket(it.first, it.second) }
        val zoneSpreadBuckets = listOf(
            "coherent_le0.25ATR" to oos.filter {
                maxOf(it.supportSpreadAtr, it.resistanceSpreadAtr) <= 0.25
            },
            "spread0.25_0.5ATR" to oos.filter {
                maxOf(it.supportSpreadAtr, it.resistanceSpreadAtr) > 0.25 &&
                    maxOf(it.supportSpreadAtr, it.resistanceSpreadAtr) <= 0.5
            },
            "dispersed_gt0.5ATR" to oos.filter {
                maxOf(it.supportSpreadAtr, it.resistanceSpreadAtr) > 0.5
            }
        ).joinToString(" | ") { bucket(it.first, it.second) }
        val reactionBuckets = listOf(
            "weak_lt0.5ATR" to oos.filter {
                minOf(it.supportReactionAtr, it.resistanceReactionAtr) < 0.5
            },
            "moderate_0.5_1ATR" to oos.filter {
                minOf(it.supportReactionAtr, it.resistanceReactionAtr) >= 0.5 &&
                    minOf(it.supportReactionAtr, it.resistanceReactionAtr) < 1.0
            },
            "strong_ge1ATR" to oos.filter {
                minOf(it.supportReactionAtr, it.resistanceReactionAtr) >= 1.0
            }
        ).joinToString(" | ") { bucket(it.first, it.second) }
        return "XAU_PIVOT_RANGE_V2 $name " + stats("ALL", trades) + " | " +
            stats("OOS", oos) + " | BUY " + stats("BUY", oos.filter { it.isBuy }) +
            " | SELL " + stats("SELL", oos.filter { !it.isBuy }) +
            " | MONTHS " + monthly + " | WIDTH " + widthBuckets +
            " | RR " + rrBuckets + " | TOUCH " + touchBuckets +
            " | CANDLE_BODY " + candleBuckets + " | CLOSE_LOCATION " + sideCloseBuckets +
            " | BOUNDARY_PENETRATION " + penetrationBuckets + " | HOLD " + holdBuckets +
            " | ZONE_AGE " + zoneAgeBuckets + " | ZONE_COHERENCE " + zoneSpreadBuckets +
            " | ZONE_REACTION " + reactionBuckets + " | BOUNDARY_OUTCOME " + boundaryOutcomeStats +
            " | TOUCHES " + touchInfo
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

    /**
     * Walk-forward research only. Candidate filters use features known at the
     * signal candle close; no future trade outcome is used to form a feature.
     * Parameters are selected on the pre-Oct training segment, checked on Oct,
     * and reported separately on Nov-Dec as an untouched final segment.
     */
    @Test
    fun adaptiveRangeFiltersWalkForwardM5M15M30() {
        val configs = listOf(
            Config("M5", 5, 200, 200),
            Config("M15", 15, 200, 200),
            Config("M30", 30, 160, 160)
        )
        val trainEnd = LocalDate.parse("2026-10-01")
        val validationEnd = LocalDate.parse("2026-11-01")

        data class Filter(
            val name: String,
            val maxWidthAtr: Double,
            val minRewardRisk: Double,
            val minBodyRatio: Double,
            val minTouches: Int,
            val buyCloseMin: Double,
            val sellCloseMax: Double
        )

        val candidates = listOf(
            Filter("balanced", 4.0, 1.3, 0.25, 2, 0.65, 0.35),
            Filter("quality", 4.0, 1.6, 0.40, 2, 0.70, 0.30),
            Filter("tight_zone", 3.5, 1.3, 0.25, 3, 0.65, 0.35),
            Filter("strong_rejection", 6.0, 1.3, 0.50, 2, 0.75, 0.25),
            Filter("wide_rr", 6.0, 2.0, 0.25, 2, 0.65, 0.35)
        )

        for (config in configs) {
            val all = replayPivotRange(loadRows(config), config)
            // A trade belongs to a segment only when BOTH entry and exit are inside it.
            // This prevents a pre-cutoff trade from importing a future outcome into training.
            val train = all.filter { it.entryDate < trainEnd && it.exitDate < trainEnd }
            val validation = all.filter {
                !it.entryDate.isBefore(trainEnd) && it.entryDate < validationEnd &&
                    !it.exitDate.isBefore(trainEnd) && it.exitDate < validationEnd
            }
            val finalTest = all.filter {
                !it.entryDate.isBefore(validationEnd) && !it.exitDate.isBefore(validationEnd)
            }

            fun accepts(t: RangeTrade, f: Filter): Boolean {
                if (t.rangeWidthAtr > f.maxWidthAtr || t.rewardRisk < f.minRewardRisk ||
                    t.candleBodyRatio < f.minBodyRatio ||
                    minOf(t.supportTouches, t.resistanceTouches) < f.minTouches) return false
                return if (t.isBuy) t.closeLocation >= f.buyCloseMin
                    else t.closeLocation <= f.sellCloseMax
            }

            fun score(group: List<RangeTrade>): Double {
                if (group.size < 8) return Double.NEGATIVE_INFINITY
                val wins = group.filter { it.r > 0.0 }.sumOf { it.r }
                val losses = -group.filter { it.r < 0.0 }.sumOf { it.r }
                val pf = if (losses > 0.0) wins / losses else if (wins > 0.0) 5.0 else 0.0
                val net = group.sumOf { it.r }
                // Mild sample-size penalty prevents tiny groups winning on one outlier.
                return if (net > 0.0 && pf > 1.0) (kotlin.math.ln(1.0 + pf) * kotlin.math.sqrt(group.size.toDouble())) + net / group.size
                    else net / group.size
            }

            val selected = candidates.map { filter ->
                filter to train.filter { accepts(it, filter) }
            }.filter { it.second.size >= 8 }
                .maxByOrNull { score(it.second) }

            fun report(label: String, group: List<RangeTrade>): String {
                val wins = group.filter { it.r > 0.0 }.sumOf { it.r }
                val losses = -group.filter { it.r < 0.0 }.sumOf { it.r }
                val pf = if (losses > 0.0) wins / losses else if (wins > 0.0) Double.POSITIVE_INFINITY else 0.0
                return "$label n=${group.size} netR=${group.sumOf { it.r }} PF=$pf " +
                    "BUY_n=${group.count { it.isBuy }} BUY_R=${group.filter { it.isBuy }.sumOf { it.r }} " +
                    "SELL_n=${group.count { !it.isBuy }} SELL_R=${group.filter { !it.isBuy }.sumOf { it.r }}"
            }

            val chosen = selected?.first
            val trainSelected = selected?.second.orEmpty()
            val validationSelected = if (chosen == null) emptyList() else validation.filter { accepts(it, chosen) }
            val finalSelected = if (chosen == null) emptyList() else finalTest.filter { accepts(it, chosen) }

            println(
                "XAU_ADAPTIVE_WALK_FORWARD ${config.name} candidate=${chosen?.name ?: "NO_TRAIN_CANDIDATE"} " +
                    "params=${chosen ?: "none"} | " + report("BASE_TRAIN", train) + " | " +
                    report("SELECTED_TRAIN", trainSelected) + " | " +
                    report("BASE_VALIDATION_OCT", validation) + " | " +
                    report("SELECTED_VALIDATION_OCT", validationSelected) + " | " +
                    report("BASE_FINAL_NOV_DEC", finalTest) + " | " +
                    report("SELECTED_FINAL_NOV_DEC", finalSelected)
            )
            // A candidate is not considered deployable merely because it was selected.
            // Keep the experiment visible even when the final sample is small or negative.
            assertTrue("${config.name}: replay data must be chronological", all.zipWithNext().all { it.first.entryDate <= it.second.entryDate })
        }
    }


    /**
     * Leak-free expanding-window monthly walk-forward for the range strategy.
     * Each fold selects parameters only from trades fully closed before the month,
     * then evaluates only trades both opened and closed inside that next month.
     */
    @Test
    fun rangeFiltersMonthlyExpandingWalkForwardLeakFree() {
        val configs = listOf(
            Config("M5", 5, 200, 200),
            Config("M15", 15, 200, 200),
            Config("M30", 30, 160, 160)
        )
        val folds = listOf(
            LocalDate.parse("2026-09-01") to LocalDate.parse("2026-10-01"),
            LocalDate.parse("2026-10-01") to LocalDate.parse("2026-11-01"),
            LocalDate.parse("2026-11-01") to LocalDate.parse("2026-12-01"),
            LocalDate.parse("2026-12-01") to LocalDate.parse("2026-12-12")
        )
        data class Filter(
            val name: String, val maxWidthAtr: Double, val minRewardRisk: Double,
            val minBodyRatio: Double, val minTouches: Int,
            val buyCloseMin: Double, val sellCloseMax: Double
        )
        val candidates = listOf(
            Filter("balanced", 4.0, 1.3, 0.25, 2, 0.65, 0.35),
            Filter("quality", 4.0, 1.6, 0.40, 2, 0.70, 0.30),
            Filter("tight_zone", 3.5, 1.3, 0.25, 3, 0.65, 0.35),
            Filter("strong_rejection", 6.0, 1.3, 0.50, 2, 0.75, 0.25),
            Filter("wide_rr", 6.0, 2.0, 0.25, 2, 0.65, 0.35)
        )
        for (config in configs) {
            val all = replayPivotRange(loadRows(config), config)
            for ((start, end) in folds) {
                val train = all.filter { it.entryDate < start && it.exitDate < start }
                val test = all.filter {
                    !it.entryDate.isBefore(start) && it.entryDate < end &&
                        !it.exitDate.isBefore(start) && it.exitDate < end
                }
                fun accepts(t: RangeTrade, f: Filter): Boolean {
                    if (t.rangeWidthAtr > f.maxWidthAtr || t.rewardRisk < f.minRewardRisk ||
                        t.candleBodyRatio < f.minBodyRatio ||
                        minOf(t.supportTouches, t.resistanceTouches) < f.minTouches) return false
                    return if (t.isBuy) t.closeLocation >= f.buyCloseMin
                        else t.closeLocation <= f.sellCloseMax
                }
                fun score(group: List<RangeTrade>): Double {
                    if (group.size < 8) return Double.NEGATIVE_INFINITY
                    val grossWin = group.filter { it.r > 0.0 }.sumOf { it.r }
                    val grossLoss = -group.filter { it.r < 0.0 }.sumOf { it.r }
                    val pf = if (grossLoss > 0.0) grossWin / grossLoss else if (grossWin > 0.0) 5.0 else 0.0
                    val net = group.sumOf { it.r }
                    return if (net > 0.0 && pf > 1.0)
                        kotlin.math.ln(1.0 + pf) * kotlin.math.sqrt(group.size.toDouble()) + net / group.size
                    else net / group.size
                }
                val selected = candidates.map { filter -> filter to train.filter { trade -> accepts(trade, filter) } }
                    .filter { it.second.size >= 8 }.maxByOrNull { score(it.second) }
                val chosen = selected?.first
                val filtered = if (chosen == null) emptyList() else test.filter { accepts(it, chosen) }
                fun stats(group: List<RangeTrade>): String {
                    val win = group.filter { it.r > 0.0 }.sumOf { it.r }
                    val loss = -group.filter { it.r < 0.0 }.sumOf { it.r }
                    val pf = if (loss > 0.0) win / loss else if (win > 0.0) Double.POSITIVE_INFINITY else 0.0
                    return "n=${group.size}, netR=${group.sumOf { it.r }}, PF=$pf, " +
                        "BUY=${group.filter { it.isBuy }.sumOf { it.r }}, SELL=${group.filter { !it.isBuy }.sumOf { it.r }}"
                }
                println(
                    "XAU_RANGE_MONTHLY_WF ${config.name} fold=$start..$end " +
                        "trainClosed=${train.size} selected=${chosen?.name ?: "NO_CANDIDATE"} " +
                        "baselineTest{${stats(test)}} selectedTest{${stats(filtered)}}"
                )
            }
        }
    }

}