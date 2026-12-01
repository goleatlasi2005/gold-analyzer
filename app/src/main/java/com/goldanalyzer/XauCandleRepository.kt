
package com.goldanalyzer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit

class XauCandleRepository(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .callTimeout(18, TimeUnit.SECONDS)
        .build()
) : MarketCandleRepository {

    private data class CacheEntry(
        val series: CandleSeries,
        val savedAt: Long
    )

    private val cacheMutex = Mutex()
    private val cache = mutableMapOf<Int, CacheEntry>()
    private val inFlight = mutableMapOf<Int, Deferred<CandleSeries>>()

    private val requestScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override suspend fun getCandles(
        intervalMinutes: Int,
        forceRefresh: Boolean
    ): CandleSeries = withContext(Dispatchers.IO) {

        require(intervalMinutes in listOf(5, 15, 30, 60, 240, 0)) {
            "تایم‌فریم انس معتبر نیست"
        }

        val now = System.currentTimeMillis()

        val minimumRefreshInterval =
            if (intervalMinutes == 0) 5 * 60_000L else 15_000L

        var shouldStart = false

        val task = cacheMutex.withLock {

            val cached = cache[intervalMinutes]

            if (
                !forceRefresh &&
                cached != null &&
                now - cached.savedAt < minimumRefreshInterval
            ) {
                return@withLock CompletableDeferred(cached.series)
            }

            val running = inFlight[intervalMinutes]

            if (running != null) {
                return@withLock running
            }

            val newTask = requestScope.async(
                start = CoroutineStart.LAZY
            ) {
                try {
                    val result = fetchCandles(intervalMinutes)

                    cacheMutex.withLock {
                        cache[intervalMinutes] = CacheEntry(
                            series = result,
                            savedAt = System.currentTimeMillis()
                        )
                    }

                    result

                } finally {
                    cacheMutex.withLock {
                        if (
                            inFlight[intervalMinutes] ===
                            kotlinx.coroutines.currentCoroutineContext()[
                                kotlinx.coroutines.Job
                            ]
                        ) {
                            inFlight.remove(intervalMinutes)
                        }
                    }
                }
            }

            inFlight[intervalMinutes] = newTask
            shouldStart = true
            newTask
        }

        if (shouldStart) {
            task.start()
        }

        try {
            task.await()

        } catch (e: CancellationException) {
            throw e

        } catch (e: Exception) {

            val previous = cacheMutex.withLock {
                cache[intervalMinutes]?.series
            }

            if (previous != null) {
                previous
            } else {
                throw e
            }
        }
    }

    private suspend fun fetchCandles(
        intervalMinutes: Int
    ): CandleSeries = withContext(Dispatchers.IO) {

        val sourceInterval = when (intervalMinutes) {
            240 -> "60m"
            0 -> "1d"
            else -> "${intervalMinutes}m"
        }

        val range = when (intervalMinutes) {
            5, 15 -> "5d"
            30, 60 -> "1mo"
            240 -> "3mo"
            else -> "1y"
        }

        val request = Request.Builder()
            .url(
                "https://xaus.com/api/v1/chart" +
                    "?symbol=xau" +
                    "&range=$range" +
                    "&interval=$sourceInterval"
            )
            .header("Accept", "application/json")
            .header("User-Agent", "Mozilla/5.0")
            .get()
            .build()

        var lastError: IOException? = null

        for (attempt in 0..1) {

            currentCoroutineContext().ensureActive()

            try {
                httpClient.newCall(request).execute().use { response ->

                    currentCoroutineContext().ensureActive()

                    if (!response.isSuccessful) {
                        error("خطای دریافت کندل انس: ${response.code}")
                    }

                    val body = response.body?.string()
                        ?: error("پاسخی برای نمودار انس دریافت نشد")

                    currentCoroutineContext().ensureActive()

                    return@withContext parseCandles(
                        body = body,
                        intervalMinutes = intervalMinutes
                    )
                }

            } catch (e: CancellationException) {
                throw e

            } catch (e: IOException) {

                currentCoroutineContext().ensureActive()
                lastError = e

                if (attempt == 0) {
                    delay(500L)
                }
            }
        }

        throw (
            lastError
                ?: IOException("ارتباط با سرور انس برقرار نشد")
            )
    }

    private suspend fun parseCandles(
        body: String,
        intervalMinutes: Int
    ): CandleSeries {

        val root = JSONObject(body)

        val sourceAsOfMillis = runCatching {
            val asOf = root
                .optJSONObject("data_state")
                ?.optString("as_of")
                ?.takeIf { it.isNotBlank() }
                ?: return@runCatching null

            Instant.parse(asOf).toEpochMilli()
        }.getOrNull()

        val points = root.optJSONArray("points")
            ?: error("اطلاعات کندل انس در پاسخ وجود ندارد")

        val durationMinutes = when (intervalMinutes) {
            0 -> 1440
            240 -> 60
            else -> intervalMinutes
        }

        val durationMillis = durationMinutes * 60_000L
        val candles = mutableListOf<Candle>()

        for (i in 0 until points.length()) {

            if (i % 100 == 0) {
                currentCoroutineContext().ensureActive()
            }

            val item = points.optJSONObject(i) ?: continue

            val timestamp = item.optLong("t", 0L)
            val open = item.optDouble("o", Double.NaN)
            val high = item.optDouble("h", Double.NaN)
            val low = item.optDouble("l", Double.NaN)
            val close = item.optDouble("c", Double.NaN)
            val volume = item.optDouble("v", 0.0)

            if (
                timestamp <= 0L ||
                !open.isFinite() ||
                !high.isFinite() ||
                !low.isFinite() ||
                !close.isFinite() ||
                !volume.isFinite() ||
                open <= 0.0 ||
                high <= 0.0 ||
                low <= 0.0 ||
                close <= 0.0 ||
                volume < 0.0 ||
                high < low ||
                high < maxOf(open, close) ||
                low > minOf(open, close)
            ) {
                continue
            }

            val openTime = if (timestamp < 10_000_000_000L) {
                if (timestamp > Long.MAX_VALUE / 1000L) {
                    continue
                }
                timestamp * 1000L
            } else {
                timestamp
            }

            if (
                openTime <= 0L ||
                openTime > Long.MAX_VALUE - durationMillis
            ) {
                continue
            }

            // زمان شروع کندل باید روی مرز زمانی تایم‌فریم باشد.
            // نقاط لحظه‌ای با زمان نامنظم وارد تحلیل نمی‌شوند.
            if (
                intervalMinutes != 0 &&
                openTime % durationMillis != 0L
            ) {
                continue
            }

            val candle = Candle(
                openTime = openTime,
                open = open,
                high = high,
                low = low,
                close = close,
                volume = volume,
                closeTime = openTime + durationMillis - 1L
            )

            if (isValidCandle(candle)) {
                candles.add(candle)
            }
        }

        currentCoroutineContext().ensureActive()

        val sorted = candles
            .distinctBy { it.openTime }
            .sortedBy { it.openTime }

        if (sorted.isEmpty()) {
            error("هیچ کندل معتبری برای انس دریافت نشد")
        }

        val result = if (intervalMinutes == 240) {

            sorted
                .groupBy { it.openTime / 14_400_000L }
                .values
                .mapNotNull { group ->

                    val ordered = group.sortedBy { it.openTime }

                    if (ordered.size != 4) {
                        return@mapNotNull null
                    }

                    val first = ordered.first()
                    val last = ordered.last()

                    val isComplete = ordered.zipWithNext()
                        .all { (a, b) ->
                            b.openTime - a.openTime == 3_600_000L
                        }

                    if (!isComplete) {
                        return@mapNotNull null
                    }

                    val bucketStart =
                        (first.openTime / 14_400_000L) *
                            14_400_000L

                    val aggregated = Candle(
                        openTime = bucketStart,
                        open = first.open,
                        high = ordered.maxOf { it.high },
                        low = ordered.minOf { it.low },
                        close = last.close,
                        volume = ordered.sumOf { it.volume },
                        closeTime = bucketStart +
                            14_400_000L - 1L
                    )

                    aggregated.takeIf { isValidCandle(it) }
                }

        } else {
            sorted
        }

        currentCoroutineContext().ensureActive()

        if (result.isEmpty()) {
            error("کندل کامل برای تایم‌فریم انتخاب‌شده دریافت نشد")
        }

        return CandleSeries(
            symbol = "XAUUSD",
            interval = if (intervalMinutes == 0) {
                "1d"
            } else {
                "${intervalMinutes}m"
            },
            candles = result,
            sourceAsOfMillis = sourceAsOfMillis
        )
    }

    override suspend fun getDailyCandles(
        count: Int,
        forceRefresh: Boolean
    ): CandleSeries {

        require(count > 0) {
            "تعداد کندل باید بیشتر از صفر باشد"
        }

        val dailySeries = getCandles(
            intervalMinutes = 0,
            forceRefresh = forceRefresh
        )

        return dailySeries.copy(
            candles = dailySeries.candles.takeLast(count)
        )
    }

    private fun isValidCandle(candle: Candle): Boolean {
        return candle.openTime > 0L &&
            candle.closeTime > candle.openTime &&
            candle.open.isFinite() &&
            candle.high.isFinite() &&
            candle.low.isFinite() &&
            candle.close.isFinite() &&
            candle.volume.isFinite() &&
            candle.open > 0.0 &&
            candle.high > 0.0 &&
            candle.low > 0.0 &&
            candle.close > 0.0 &&
            candle.volume >= 0.0 &&
            candle.high >= candle.low &&
            candle.high >= maxOf(candle.open, candle.close) &&
            candle.low <= minOf(candle.open, candle.close)
    }
}
