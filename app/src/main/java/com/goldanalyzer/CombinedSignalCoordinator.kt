
package com.goldanalyzer

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

data class CombinedTimeframeResult(
    val timeframeLabel: String,
    val weightPercent: Int,
    val candleCount: Int,
    val lastCandleTime: Long?,
    val signal: TradingSignal?,
    val errorMessage: String? = null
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

object CombinedSignalCoordinator {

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
                }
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
