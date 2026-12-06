package com.goldanalyzer

/**
 * Coordinates one timeframe at a time for MAZANEH only.
 *
 * No combined short-term or medium-term signal methods are provided.
 * This class is a wiring boundary; it deliberately does not fetch data
 * or calculate signals until the live source has been approved.
 */
class MesghalAnalyticsCoordinator(
    private val candleDataSource: MesghalCandleDataSource,
    private val analytics: MesghalIndependentAnalytics
) {
    suspend fun loadTimeframe(
        timeframe: MesghalTimeframe
    ): MesghalTimeframeResult {
        val series = candleDataSource.loadCandles(timeframe)

        require(series.timeframe == timeframe) {
            "تایم‌فریم کندل دریافتی با درخواست مطابقت ندارد."
        }
        require(series.candles.isNotEmpty()) {
            "برای این تایم‌فریم کندلی دریافت نشد."
        }
        require(series.candles.all { it.isValid() }) {
            "داده‌های OHLC این تایم‌فریم معتبر نیستند."
        }

        val orderedCandles = series.candles
            .distinctBy { it.openTimeMillis }
            .sortedBy { it.openTimeMillis }

        val normalizedSeries = series.copy(candles = orderedCandles)

        return MesghalTimeframeResult(
            series = normalizedSeries,
            analysis = analytics.analyze(normalizedSeries),
            signal = analytics.createSignal(normalizedSeries)
        )
    }
}

data class MesghalTimeframeResult(
    val series: MesghalCandleSeries,
    val analysis: MesghalTimeframeAnalysis,
    val signal: MesghalTimeframeSignal
)
