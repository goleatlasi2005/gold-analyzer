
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
import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit

class XauCandleRepository(
    context: Context,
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

    private val exchangeZone = ZoneId.of("Australia/Sydney")

    private fun nextDailyBoundaryAfter(timestamp: Long): Long {
        val localDate = Instant.ofEpochMilli(timestamp).atZone(exchangeZone).toLocalDate()
        return localDate.plusDays(1).atStartOfDay(exchangeZone).toInstant().toEpochMilli()
    }

    private val cacheMutex = Mutex()
    private val requestRateMutex = Mutex()
    private val requestStartTimes = ArrayDeque<Long>()

    // Twelve Data Basic: حداکثر ۸ درخواست در هر ۶۰ ثانیه.
    private suspend fun awaitRequestRateSlot() {
        requestRateMutex.withLock {
            while (true) {
                val now = System.currentTimeMillis()
                while (
                    requestStartTimes.isNotEmpty() &&
                    now - requestStartTimes.peekFirst() >= 60_000L
                ) {
                    requestStartTimes.removeFirst()
                }

                if (requestStartTimes.size < 8) {
                    requestStartTimes.addLast(now)
                    return@withLock
                }

                val oldestRequestAt = requestStartTimes.peekFirst() ?: now
                val waitMillis =
                    60_000L - (now - oldestRequestAt) + 100L
                delay(waitMillis.coerceAtLeast(100L))
            }
        }
    }
    private val historyStore = XauHistoryStore(context)
    private val cache = mutableMapOf<Int, CacheEntry>()
    private val lastAttemptAt = mutableMapOf<Int, Long>()
    private val lastFailureMessage = mutableMapOf<Int, String>()
    private val inFlight = mutableMapOf<Int, Deferred<CandleSeries>>()

    private val requestScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // در زمان رفتن برنامه به پس‌زمینه، درخواست‌های صف‌شده و درحال‌انتظار لغو می‌شوند.
    suspend fun cancelPendingRequests() {
        cacheMutex.withLock {
            inFlight.values.forEach { it.cancel() }
            inFlight.clear()
        }
    }

    override suspend fun getCandles(
        intervalMinutes: Int,
        forceRefresh: Boolean
    ): CandleSeries = withContext(Dispatchers.IO) {

        if (!XauMarketSchedule.isOpen()) {
            throw IOException("بازار انس در این ساعت تعطیل است؛ دریافت و تحلیل کندل‌ها تا زمان بازگشایی متوقف شد.")
        }

        require(intervalMinutes in listOf(5, 15, 30, 60, 240, 0)) {
            "تایم‌فریم انس معتبر نیست"
        }

        val now = System.currentTimeMillis()
        val intervalMillis = if (intervalMinutes == 0) {
            24L * 60L * 60L * 1000L
        } else {
            intervalMinutes.toLong() * 60_000L
        }

        var shouldStart = false

        val task = cacheMutex.withLock {

            val cached = cache[intervalMinutes] ?: historyStore
                .readSeries(intervalMinutes)
                ?.let { stored ->
                    CacheEntry(stored.series, stored.savedAtMillis).also {
                        cache[intervalMinutes] = it
                    }
                }
            val lastAttempt = lastAttemptAt[intervalMinutes]
            val retryAfterFailureAt = lastAttempt
                ?.takeIf { cached == null || it > cached.savedAt }
                ?.let { it + 30_000L }

            val lastCandle = cached?.series?.candles?.maxByOrNull { it.openTime }
            val cachedNextRefreshAt = cached?.let { entry ->
                val lastCloseExclusive = lastCandle?.let { it.closeTime + 1L } ?: 0L
                val nextBoundaryAfterFetch = if (intervalMinutes == 0) {
                    nextDailyBoundaryAfter(entry.savedAt) + 5_000L
                } else {
                    ((entry.savedAt / intervalMillis) + 1L) * intervalMillis + 5_000L
                }
                if (lastCloseExclusive > entry.savedAt) {
                    lastCloseExclusive + 5_000L
                } else {
                    nextBoundaryAfterFetch
                }
            }
            val nextRefreshAt = when {
                cachedNextRefreshAt == null -> retryAfterFailureAt
                retryAfterFailureAt == null -> cachedNextRefreshAt
                else -> maxOf(cachedNextRefreshAt, retryAfterFailureAt)
            }

            if (
                cached == null &&
                !forceRefresh &&
                retryAfterFailureAt != null &&
                now < retryAfterFailureAt
            ) {
                val previousFailure = lastFailureMessage[intervalMinutes]
                    ?: "علت خطای قبلی ثبت نشده است."
                throw IOException(
                    "دریافت کندل‌های انس در تلاش قبلی ناموفق بود. علت ثبت‌شده: $previousFailure. تلاش مجدد خودکار حدود ۳۰ ثانیه پس از خطا انجام می‌شود."
                )
            }

            // زمان‌بندی بر اساس مرز واقعی کندل است، نه TTL ثابت و کوتاه.
            // اگر منبع کندل جاری را نفرستاده باشد، فقط در مرز بعدی دوباره بررسی می‌کنیم.
            if (
                cached != null &&
                !forceRefresh &&
                nextRefreshAt != null &&
                now < nextRefreshAt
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
                    val outputSize = if (
                        cached == null ||
                        now - cached.savedAt > intervalMillis * 10L
                    ) {
                        5000
                    } else {
                        10
                    }
                    val fetched = fetchCandles(intervalMinutes, outputSize)
                    val mergedCandles = (cached?.series?.candles.orEmpty() + fetched.candles)
                        .associateBy { it.openTime }
                        .values
                        .sortedBy { it.openTime }
                        .takeLast(historyLimit(intervalMinutes))
                    val result = fetched.copy(candles = mergedCandles)
                    historyStore.upsert(
                        intervalMinutes = intervalMinutes,
                        candles = fetched.candles,
                        fetchedAtMillis = fetched.sourceAsOfMillis ?: System.currentTimeMillis()
                    )

                    cacheMutex.withLock {
                        cache[intervalMinutes] = CacheEntry(
                            series = result,
                            savedAt = System.currentTimeMillis()
                        )
                        lastAttemptAt.remove(intervalMinutes)
                        lastFailureMessage.remove(intervalMinutes)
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

            cacheMutex.withLock {
                lastAttemptAt[intervalMinutes] = System.currentTimeMillis()
                lastFailureMessage[intervalMinutes] =
                    e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            }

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

    private fun historyLimit(intervalMinutes: Int): Int = when (intervalMinutes) {
        5 -> 60_000
        15 -> 20_000
        30 -> 10_000
        60 -> 6_000
        240 -> 2_000
        0 -> 5_200
        else -> 5_000
    }

    private suspend fun fetchCandles(
        intervalMinutes: Int,
        outputSize: Int
    ): CandleSeries = withContext(Dispatchers.IO) {

        val sourceInterval = when (intervalMinutes) {
            5 -> "5min"
            15 -> "15min"
            30 -> "30min"
            60 -> "1h"
            240 -> "4h"
            0 -> "1day"
            else -> error("تایم‌فریم انس معتبر نیست")
        }

        val request = Request.Builder()
            .url(
                "https://gold-analyzer-twelvedata.gole-atlasi2005.workers.dev/candles" +
                    "?interval=$sourceInterval&outputsize=$outputSize"
            )
            .header("Accept", "application/json")
            .header("X-Client-Token", BuildConfig.TWELVE_DATA_CLIENT_TOKEN)
            .get()
            .build()

        currentCoroutineContext().ensureActive()
        awaitRequestRateSlot()
        currentCoroutineContext().ensureActive()
        if (!XauMarketSchedule.isOpen()) {
            throw IOException("بازار انس هنگام انتظار برای نوبت درخواست تعطیل شد؛ درخواست Twelve Data ارسال نشد.")
        }
        try {
            return@withContext XauMarketSession.runIfOpen(
                isOpen = { XauMarketSchedule.isOpen() },
                closedMessage = "بازار انس هنگام آماده‌سازی درخواست تعطیل شد؛ درخواست Twelve Data ارسال نشد."
            ) {
                httpClient.newCall(request).execute().use { response ->
                    currentCoroutineContext().ensureActive()
                    if (!response.isSuccessful) {
                        error("خطای دریافت کندل انس از Twelve Data: ${response.code}")
                    }
                    val body = response.body?.string()
                        ?: error("پاسخی برای کندل‌های انس دریافت نشد")
                    currentCoroutineContext().ensureActive()
                    parseCandles(body, intervalMinutes)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            throw e
        }
    }

    private suspend fun parseCandles(body: String, intervalMinutes: Int): CandleSeries {
        val root = JSONObject(body)
        if (root.optString("status") != "ok") {
            val message = root.optString("message")
                .ifBlank { "پاسخ معتبر از Twelve Data دریافت نشد" }
            error(message)
        }
        val values = root.optJSONArray("values")
            ?: error("فهرست کندل‌های Twelve Data در پاسخ وجود ندارد")
        val durationMinutes = if (intervalMinutes == 0) 1440 else intervalMinutes
        val durationMillis = durationMinutes * 60_000L
        val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        val candles = mutableListOf<Candle>()

        for (i in 0 until values.length()) {
            if (i % 100 == 0) currentCoroutineContext().ensureActive()
            val item = values.optJSONObject(i) ?: continue
            // Twelve Data's XAU/USD commodity daily bars use Australia/Sydney
            // exchange dates. The timezone parameter is ignored for 1day candles.
            val dailyDate = if (intervalMinutes == 0) {
                runCatching {
                    java.time.LocalDate.parse(
                        item.optString("datetime"),
                        DateTimeFormatter.ISO_LOCAL_DATE
                    )
                }.getOrNull() ?: continue
            } else {
                null
            }
            val openTime = runCatching {
                if (dailyDate != null) {
                    dailyDate.atStartOfDay(exchangeZone).toInstant().toEpochMilli()
                } else {
                    LocalDateTime.parse(item.optString("datetime"), formatter)
                        .toInstant(ZoneOffset.UTC)
                        .toEpochMilli()
                }
            }.getOrNull() ?: continue
            val closeTime = if (dailyDate != null) {
                dailyDate.plusDays(1).atStartOfDay(exchangeZone)
                    .toInstant().toEpochMilli() - 1L
            } else {
                if (openTime > Long.MAX_VALUE - durationMillis) continue
                openTime + durationMillis - 1L
            }

            val open = item.optDouble("open", Double.NaN)
            val high = item.optDouble("high", Double.NaN)
            val low = item.optDouble("low", Double.NaN)
            val close = item.optDouble("close", Double.NaN)
            val volume = item.optDouble("volume", 0.0)
            if (openTime <= 0L || closeTime <= openTime ||
                !open.isFinite() || !high.isFinite() || !low.isFinite() ||
                !close.isFinite() || !volume.isFinite() || open <= 0.0 ||
                high <= 0.0 || low <= 0.0 || close <= 0.0 || volume < 0.0 ||
                high < low || high < maxOf(open, close) || low > minOf(open, close)) continue

            if (intervalMinutes != 0 && intervalMinutes != 240 && openTime % durationMillis != 0L) continue
            val candle = Candle(openTime, open, high, low, close, volume, closeTime)
            if (isValidCandle(candle)) candles.add(candle)
        }
        currentCoroutineContext().ensureActive()
        val sorted = candles.distinctBy { it.openTime }.sortedBy { it.openTime }
        if (sorted.isEmpty()) {
            error("هیچ کندل معتبری از Twelve Data برای این تایم‌فریم دریافت نشد")
        }
        return CandleSeries(
            symbol = "XAUUSD",
            interval = if (intervalMinutes == 0) "1d" else "${intervalMinutes}m",
            candles = sorted,
            // زمان دریافت پاسخ، زمان تازگی منبع است؛ نه زمان بسته‌شدن کندل جاری.
            sourceAsOfMillis = System.currentTimeMillis()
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
