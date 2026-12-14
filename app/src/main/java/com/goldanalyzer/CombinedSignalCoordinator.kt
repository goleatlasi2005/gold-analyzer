
package com.goldanalyzer

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

data class CombinedTimeframeResult(
    val timeframeLabel: String,
    val weightPercent: Int,
    val candleCount: Int,
    val lastCandleTime: Long?,
    val signal: TradingSignal?,
    val errorMessage: String? = null,
    val sourceAsOfMillis: Long? = null
)

data class CombinedPeriodResult(
    val title: String,
    val timeframes: List<CombinedTimeframeResult>,
    val combinedSignal: TradingSignal?
)

data class CombinedSignalSnapshot(
    val shortTerm: CombinedPeriodResult,
    val mediumTerm: CombinedPeriodResult,
    val updatedAt: Long
)

// مجموعه هماهنگ داده‌ها و تحلیل‌های انس
data class XauAnalysisSnapshot(
    val selectedSeries: CandleSeries,
    val selectedAnalysis: TimeframeAnalysis,
    val shortTerm: CombinedPeriodResult,
    val mediumTerm: CombinedPeriodResult,
    val updatedAt: Long
)

object CombinedSignalCoordinator {

    /**
     * دریافت یک‌باره داده تمام تایم‌فریم‌های انس و ساخت
     * تحلیل اختصاصی و سیگنال‌های ترکیبی از همان داده‌ها.
     */
    suspend fun loadXauSnapshot(
        repository: MarketCandleRepository,
        selectedIntervalMinutes: Int,
        nowMillis: Long = System.currentTimeMillis(),
        forceRefresh: Boolean = true
    ): XauAnalysisSnapshot = coroutineScope {

        check(XauMarketSchedule.isOpen()) {
            "بازار انس تعطیل است؛ تحلیل جدید تا زمان بازگشایی متوقف شد."
        }

        require(
            selectedIntervalMinutes in listOf(5, 15, 30, 60, 240, 0)
        ) {
            "تایم‌فریم انتخاب‌شده انس معتبر نیست."
        }

        val intervals = listOf(5, 15, 30, 60, 240, 0)

        // دریافت هر تایم‌فریم فقط یک‌بار
        val seriesByInterval = mutableMapOf<Int, CandleSeries>()
        for (interval in intervals) {
            check(XauMarketSchedule.isOpen()) {
                "بازار انس در حین دریافت داده تعطیل شد؛ درخواست‌های بعدی متوقف شدند."
            }
            seriesByInterval[interval] = repository.getCandles(
                intervalMinutes = interval,
                forceRefresh = forceRefresh
            )
        }

        check(XauMarketSchedule.isOpen()) {
            "بازار انس تعطیل شد؛ تحلیل تایم‌فریم‌ها انجام نشد."
        }

        // تحلیل تمام تایم‌فریم‌ها با همان داده‌های دریافت‌شده
        val analysesByInterval: Map<Int, TimeframeAnalysis> =
            intervals
                .map { interval ->
                    async {
                        XauMarketSession.runIfOpen(
                            isOpen = { XauMarketSchedule.isOpen() },
                            closedMessage = "بازار انس تعطیل شد؛ تحلیل جدید انجام نشد."
                        ) {
                            interval to TimeframeAnalysisStore.analyzeSeries(
                                series = seriesByInterval.getValue(interval),
                                repository = repository,
                                intervalMinutes = interval.takeIf { it > 0 },
                                nowMillis = nowMillis
                            )
                        }
                    }
                }
                .map { it.await() }
                .toMap()

        val fiveMinute = toCombinedTimeframeResult(
            analysesByInterval.getValue(5),
            "۵ دقیقه",
            15
        )

        val fifteenMinute = toCombinedTimeframeResult(
            analysesByInterval.getValue(15),
            "۱۵ دقیقه",
            30
        )

        val thirtyMinute = toCombinedTimeframeResult(
            analysesByInterval.getValue(30),
            "۳۰ دقیقه",
            55
        )

        val oneHour = toCombinedTimeframeResult(
            analysesByInterval.getValue(60),
            "۱ ساعت",
            15
        )

        val fourHour = toCombinedTimeframeResult(
            analysesByInterval.getValue(240),
            "۴ ساعت",
            30
        )

        val daily = toCombinedTimeframeResult(
            analysesByInterval.getValue(0),
            "روزانه",
            55
        )

        val shortResults = listOf(
            fiveMinute,
            fifteenMinute,
            thirtyMinute
        )

        val shortTerm = CombinedPeriodResult(
            title = "کوتاه‌مدت",
            timeframes = shortResults,
            combinedSignal = combinePeriod(
                results = shortResults,
                primaryTimeframeLabel = "۳۰ دقیقه"
            )
        )

        val mediumResults = listOf(
            oneHour,
            fourHour,
            daily
        )

        val mediumTerm = CombinedPeriodResult(
            title = "میان‌مدت",
            timeframes = mediumResults,
            combinedSignal = combinePeriod(
                results = mediumResults,
                primaryTimeframeLabel = "روزانه"
            )
        )

        XauAnalysisSnapshot(
            selectedSeries = seriesByInterval.getValue(
                selectedIntervalMinutes
            ),
            selectedAnalysis = analysesByInterval.getValue(
                selectedIntervalMinutes
            ),
            shortTerm = shortTerm,
            mediumTerm = mediumTerm,
            updatedAt = nowMillis
        )
    }

    private fun toCombinedTimeframeResult(
        analysis: TimeframeAnalysis,
        label: String,
        weightPercent: Int
    ): CombinedTimeframeResult {

        return CombinedTimeframeResult(
            timeframeLabel = label,
            weightPercent = weightPercent,
            candleCount = analysis.completedCandles.size,
            lastCandleTime = analysis.completedCandles
                .lastOrNull()
                ?.closeTime,
            signal = analysis.signal,
            errorMessage = if (analysis.signal == null) {
                "داده کامل برای محاسبه سیگنال کافی نیست."
            } else {
                null
            },
            sourceAsOfMillis = analysis.series.sourceAsOfMillis
        )
    }

    suspend fun load(
        repository: MarketCandleRepository,
        nowMillis: Long = System.currentTimeMillis(),
        forceRefresh: Boolean = false
    ): CombinedSignalSnapshot {

        val shortTerm = loadShortTerm(
            repository = repository,
            nowMillis = nowMillis,
            forceRefresh = forceRefresh
        )

        val mediumTerm = loadMediumTerm(
            repository = repository,
            nowMillis = nowMillis,
            forceRefresh = forceRefresh
        )

        return CombinedSignalSnapshot(
            shortTerm = shortTerm,
            mediumTerm = mediumTerm,
            updatedAt = nowMillis
        )
    }

    suspend fun loadShortTerm(
        repository: MarketCandleRepository,
        nowMillis: Long = System.currentTimeMillis(),
        forceRefresh: Boolean = false
    ): CombinedPeriodResult = coroutineScope {

        val fiveMinute = async {
            loadTimeframe(
                repository = repository,
                intervalMinutes = 5,
                label = "۵ دقیقه",
                weightPercent = 15,
                nowMillis = nowMillis,
                forceRefresh = forceRefresh
            )
        }

        val fifteenMinute = async {
            loadTimeframe(
                repository = repository,
                intervalMinutes = 15,
                label = "۱۵ دقیقه",
                weightPercent = 30,
                nowMillis = nowMillis,
                forceRefresh = forceRefresh
            )
        }

        val thirtyMinute = async {
            loadTimeframe(
                repository = repository,
                intervalMinutes = 30,
                label = "۳۰ دقیقه",
                weightPercent = 55,
                nowMillis = nowMillis,
                forceRefresh = forceRefresh
            )
        }

        val results = listOf(
            fiveMinute.await(),
            fifteenMinute.await(),
            thirtyMinute.await()
        )

        CombinedPeriodResult(
            title = "کوتاه‌مدت",
            timeframes = results,
            combinedSignal = combinePeriod(
                results = results,
                primaryTimeframeLabel = "۳۰ دقیقه"
            )
        )
    }

    suspend fun loadMediumTerm(
        repository: MarketCandleRepository,
        nowMillis: Long = System.currentTimeMillis(),
        forceRefresh: Boolean = false
    ): CombinedPeriodResult {

        val fourHour = loadTimeframe(
            repository = repository,
            intervalMinutes = 240,
            label = "۴ ساعت",
            weightPercent = 30,
            nowMillis = nowMillis,
            forceRefresh = forceRefresh
        )

        val daily = loadTimeframe(
            repository = repository,
            intervalMinutes = null,
            label = "روزانه",
            weightPercent = 55,
            nowMillis = nowMillis,
            forceRefresh = forceRefresh
        )

        val oneHour = loadTimeframe(
            repository = repository,
            intervalMinutes = 60,
            label = "۱ ساعت",
            weightPercent = 15,
            nowMillis = nowMillis,
            forceRefresh = forceRefresh
        )

        val results = listOf(
            oneHour,
            fourHour,
            daily
        )

        return CombinedPeriodResult(
            title = "میان‌مدت",
            timeframes = results,
            combinedSignal = combinePeriod(
                results = results,
                primaryTimeframeLabel = "روزانه"
            )
        )
    }

    private suspend fun loadTimeframe(
        repository: MarketCandleRepository,
        intervalMinutes: Int?,
        label: String,
        weightPercent: Int,
        nowMillis: Long,
        forceRefresh: Boolean
    ): CombinedTimeframeResult {

        return try {
            val analysis = TimeframeAnalysisStore.getAnalysis(
                repository = repository,
                intervalMinutes = intervalMinutes,
                nowMillis = nowMillis,
                forceRefresh = forceRefresh
            )

            CombinedTimeframeResult(
                timeframeLabel = label,
                weightPercent = weightPercent,
                candleCount = analysis.completedCandles.size,
                lastCandleTime = analysis.completedCandles
                    .lastOrNull()
                    ?.closeTime,
                signal = analysis.signal,
                errorMessage = if (analysis.signal == null) {
                    "داده کامل برای محاسبه سیگنال کافی نیست."
                } else {
                    null
                },
                sourceAsOfMillis = analysis.series.sourceAsOfMillis
            )

        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e

        } catch (e: Exception) {
            CombinedTimeframeResult(
                timeframeLabel = label,
                weightPercent = weightPercent,
                candleCount = 0,
                lastCandleTime = null,
                signal = null,
                errorMessage = e.message
                    ?: "خطا در دریافت یا تحلیل کندل‌ها"
            )
        }
    }

    private fun combinePeriod(
        results: List<CombinedTimeframeResult>,
        primaryTimeframeLabel: String
    ): TradingSignal? {

        if (
            results.size != 3 ||
            results.any { it.signal == null }
        ) {
            return null
        }

        val weightedSignals = results.map { result ->
            WeightedTradingSignal(
                timeframeLabel = result.timeframeLabel,
                weightPercent = result.weightPercent,
                signal = result.signal!!
            )
        }

        return CombinedSignalEngine.combine(
            signals = weightedSignals,
            primaryTimeframeLabel = primaryTimeframeLabel
        )
    }
}
