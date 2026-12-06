package com.goldanalyzer

/**
 * MAZANEH-only timeframe configuration.
 *
 * Intentionally separate from the shared XAU/Ayiar timeframe list.
 */
enum class MesghalTimeframe(
    val intervalMinutes: Int,
    val displayName: String
) {
    ONE_MINUTE(1, "۱ دقیقه"),
    FIVE_MINUTES(5, "۵ دقیقه"),
    FIFTEEN_MINUTES(15, "۱۵ دقیقه"),
    THIRTY_MINUTES(30, "۳۰ دقیقه"),
    ONE_HOUR(60, "۱ ساعت"),
    FOUR_HOURS(240, "۴ ساعت");

    companion object {
        fun fromIntervalMinutes(value: Int): MesghalTimeframe? =
            entries.firstOrNull { it.intervalMinutes == value }
    }
}

/**
 * Volume is deliberately absent. DaryaGold's archived MAZANEH candles
 * did not provide volume, so MAZANEH analytics must not fabricate it.
 */
data class MesghalCandle(
    val openTimeMillis: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val closeTimeMillis: Long
) {
    fun isValid(): Boolean =
        openTimeMillis > 0L &&
            closeTimeMillis >= openTimeMillis &&
            listOf(open, high, low, close).all { it.isFinite() && it > 0.0 } &&
            high >= maxOf(open, close, low) &&
            low <= minOf(open, close, high)
}

data class MesghalCandleSeries(
    val timeframe: MesghalTimeframe,
    val candles: List<MesghalCandle>,
    val sourceAsOfMillis: Long? = null
)

enum class MesghalSignalDirection {
    BUY,
    SELL,
    NEUTRAL
}

/** Independent signal payload for one MAZANEH timeframe. */
data class MesghalTimeframeSignal(
    val timeframe: MesghalTimeframe,
    val direction: MesghalSignalDirection,
    val score: Int? = null,
    val entryPrice: Double? = null,
    val stopLoss: Double? = null,
    val takeProfits: List<Double> = emptyList(),
    val explanation: String? = null
)

/** Analysis result is also isolated to one MAZANEH timeframe. */
data class MesghalTimeframeAnalysis(
    val timeframe: MesghalTimeframe,
    val summary: String,
    val trend: String? = null,
    val supportLevels: List<Double> = emptyList(),
    val resistanceLevels: List<Double> = emptyList()
)

/**
 * Contract only: no network endpoint or provider is selected yet.
 * The live DaryaGold connection is intentionally deferred until validation.
 */
interface MesghalCandleDataSource {
    suspend fun loadCandles(timeframe: MesghalTimeframe): MesghalCandleSeries
}

/**
 * Contract only: implementation and scoring rules are deferred until
 * the candle source passes the live-data check.
 */
interface MesghalIndependentAnalytics {
    suspend fun analyze(
        series: MesghalCandleSeries
    ): MesghalTimeframeAnalysis

    suspend fun createSignal(
        series: MesghalCandleSeries
    ): MesghalTimeframeSignal
}
