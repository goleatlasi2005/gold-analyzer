package com.goldanalyzer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Historical OHLC source for the Mesghal (MAZANEH/TMN) market.
 *
 * Prices are kept in the source's native scale. No rial/toman conversion is
 * performed here; conversion belongs only to the live-quote presentation layer.
 */
class DaryaGoldMazanehCandleRepository(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()
) : MarketCandleRepository {

    private data class CacheEntry(
        val series: CandleSeries,
        val savedAtMillis: Long
    )

    private val mutex = Mutex()
    private val cache = mutableMapOf<Int, CacheEntry>()

    companion object {
        private const val BASE_URL =
            "https://tv.daryagold.com/api/data/histoday/"

        private const val MAX_PAGES = 12
        private const val PAGE_LIMIT = 1000

        private val SUPPORTED_INTERVALS =
            setOf(5, 15, 30, 60, 240, 1440)

        private fun targetCandles(intervalMinutes: Int): Int =
            when (intervalMinutes) {
                5, 15, 30 -> 300
                60, 240 -> 180
                1440 -> 220
                else -> 200
            }

        private fun cacheDurationMillis(intervalMinutes: Int): Long =
            when (intervalMinutes) {
                5, 15 -> 30_000L
                30, 60 -> 60_000L
                240 -> 3 * 60_000L
                1440 -> 10 * 60_000L
                else -> 30_000L
            }
    }

    override suspend fun getCandles(
        intervalMinutes: Int,
        forceRefresh: Boolean
    ): CandleSeries = withContext(Dispatchers.IO) {

        require(intervalMinutes in SUPPORTED_INTERVALS) {
            "تایم‌فریم مظنه معتبر نیست."
        }

        mutex.withLock {
            val now = System.currentTimeMillis()
            val cached = cache[intervalMinutes]

            if (
                !forceRefresh &&
                cached != null &&
                now >= cached.savedAtMillis &&
                now - cached.savedAtMillis <
                    cacheDurationMillis(intervalMinutes)
            ) {
                return@withLock cached.series
            }

            val result = fetchHistory(
                intervalMinutes = intervalMinutes,
                targetCount = targetCandles(intervalMinutes)
            )

            cache[intervalMinutes] = CacheEntry(
                series = result,
                savedAtMillis = System.currentTimeMillis()
            )

            result
        }
    }

    override suspend fun getDailyCandles(
        count: Int,
        forceRefresh: Boolean
    ): CandleSeries {
        require(count > 0) {
            "تعداد کندل روزانه باید بیشتر از صفر باشد."
        }

        val daily = getCandles(
            intervalMinutes = 1440,
            forceRefresh = forceRefresh
        )

        return daily.copy(candles = daily.candles.takeLast(count))
    }

    private suspend fun fetchHistory(
        intervalMinutes: Int,
        targetCount: Int
    ): CandleSeries {
        val durationMillis = intervalMinutes.toLong() * 60_000L
        val candlesByTime = linkedMapOf<Long, Candle>()

        var toTimestamp = System.currentTimeMillis() / 1000L
        var previousOldestTimestamp: Long? = null

        repeat(MAX_PAGES) {
            currentCoroutineContext().ensureActive()

            val page = requestPage(
                intervalMinutes = intervalMinutes,
                toTimestamp = toTimestamp,
                durationMillis = durationMillis
            )

            if (page.isEmpty()) {
                return@repeat
            }

            val oldestTimestamp = page.minOf { it.openTime / 1000L }

            // A repeated or non-advancing page means the server did not
            // honor the older toTs cursor. Stop instead of looping forever.
            if (
                previousOldestTimestamp != null &&
                oldestTimestamp >= previousOldestTimestamp
            ) {
                return@repeat
            }

            page.forEach { candle ->
                candlesByTime[candle.openTime] = candle
            }

            if (candlesByTime.size >= targetCount) {
                return@repeat
            }

            previousOldestTimestamp = oldestTimestamp

            if (oldestTimestamp <= 1L) {
                return@repeat
            }

            // Move the next page strictly before the oldest candle received.
            toTimestamp = oldestTimestamp - 1L
        }

        currentCoroutineContext().ensureActive()

        val sorted = candlesByTime.values.sortedBy { it.openTime }

        if (sorted.isEmpty()) {
            error("هیچ کندل معتبری از DaryaGold برای مظنه دریافت نشد.")
        }

        return CandleSeries(
            symbol = "MAZANEH/TMN",
            interval = if (intervalMinutes == 1440) {
                "1d"
            } else {
                "${intervalMinutes}m"
            },
            candles = sorted
        )
    }

    private suspend fun requestPage(
        intervalMinutes: Int,
        toTimestamp: Long,
        durationMillis: Long
    ): List<Candle> = withContext(Dispatchers.IO) {

        val url = BASE_URL +
            "?e=DaryaGold" +
            "&fsym=MAZANEH" +
            "&tsym=TMN" +
            "&fromTs=0" +
            "&toTs=$toTimestamp" +
            "&resolution=$intervalMinutes" +
            "&limit=$PAGE_LIMIT"

        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "GoldAnalyzer/1.0")
            .get()
            .build()

        currentCoroutineContext().ensureActive()

        httpClient.newCall(request).execute().use { response ->
            currentCoroutineContext().ensureActive()

            if (!response.isSuccessful) {
                error("خطای دریافت کندل مظنه از DaryaGold: HTTP ${response.code}")
            }

            val body = response.body?.string()
                ?: error("پاسخ خالی از DaryaGold دریافت شد.")

            currentCoroutineContext().ensureActive()

            val root = JSONObject(body)
            val status = root.optString("Response", "")

            if (
                status.isNotBlank() &&
                !status.equals("Success", ignoreCase = true)
            ) {
                error("DaryaGold دریافت تاریخچه مظنه را ناموفق اعلام کرد.")
            }

            val data = root.optJSONArray("Data")
                ?: error("آرایه Data در پاسخ DaryaGold وجود ندارد.")

            val result = ArrayList<Candle>(data.length())

            for (index in 0 until data.length()) {
                if (index % 100 == 0) {
                    currentCoroutineContext().ensureActive()
                }

                val item = data.optJSONObject(index) ?: continue

                val rawTimestamp = item.optLong("time", 0L)
                val timestampSeconds = when {
                    rawTimestamp >= 10_000_000_000L ->
                        rawTimestamp / 1000L
                    else -> rawTimestamp
                }

                if (
                    timestampSeconds <= 0L ||
                    timestampSeconds > toTimestamp ||
                    timestampSeconds > Long.MAX_VALUE / 1000L
                ) {
                    continue
                }

                val open = item.optDouble("open", Double.NaN)
                val high = item.optDouble("high", Double.NaN)
                val low = item.optDouble("low", Double.NaN)
                val close = item.optDouble("close", Double.NaN)

                if (
                    !open.isFinite() ||
                    !high.isFinite() ||
                    !low.isFinite() ||
                    !close.isFinite() ||
                    open <= 0.0 ||
                    high <= 0.0 ||
                    low <= 0.0 ||
                    close <= 0.0 ||
                    high < low ||
                    high < maxOf(open, close) ||
                    low > minOf(open, close)
                ) {
                    continue
                }

                val openTime = timestampSeconds * 1000L

                if (openTime > Long.MAX_VALUE - durationMillis) {
                    continue
                }

                val candle = Candle(
                    openTime = openTime,
                    open = open,
                    high = high,
                    low = low,
                    close = close,
                    volume = 0.0,
                    closeTime = openTime + durationMillis - 1L
                )

                if (TimeframeAnalysisStore.isValidCandle(candle)) {
                    result.add(candle)
                }
            }

            result.distinctBy { it.openTime }
                .sortedBy { it.openTime }
        }
    }
}
