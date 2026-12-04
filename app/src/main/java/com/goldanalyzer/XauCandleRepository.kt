package com.goldanalyzer

import android.content.Context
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
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.DayOfWeek
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME
import java.util.Locale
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

    companion object {
        private const val WORKER_URL =
            "https://gold-analyzer-twelvedata.gole-atlasi2005.workers.dev/candles"
        private const val REQUEST_SPACING_MILLIS = 8_500L
        private val INTRADAY_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US)
        // MT5's observed session schedule follows New York DST:
        // 14:25–16:30 New York = 21:55–00:00 Tehran in summer,
        // and 22:55–01:00 Tehran in winter.
        private val MARKET_SESSION_ZONE = ZoneId.of("America/New_York")
        private val DAILY_SESSION_START = LocalTime.of(14, 25)
        private val DAILY_SESSION_END = LocalTime.of(16, 30)
    }

    private data class CacheEntry(
        val series: CandleSeries,
        val savedAt: Long
    )

    private val database = XauCandleDatabase(context.applicationContext)
    private val cacheMutex = Mutex()
    private val requestQueueMutex = Mutex()
    private var lastRequestStartedAt = 0L
    private val cache = mutableMapOf<Int, CacheEntry>()
    private val inFlight = mutableMapOf<Int, Deferred<CandleSeries>>()
    private val requestScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override suspend fun getCandles(
        intervalMinutes: Int,
        forceRefresh: Boolean
    ): CandleSeries = withContext(Dispatchers.IO) {
        require(intervalMinutes in listOf(5, 15, 30, 60, 240, 0)) {
            "تایم‌فریم انس معتبر نیست"
        }

        val now = System.currentTimeMillis()
        val minimumRefreshInterval = minimumRefreshIntervalMillis(intervalMinutes)
        var shouldStart = false
        var taskToStart: Deferred<CandleSeries>? = null

        val task = cacheMutex.withLock {
            val cached = cache[intervalMinutes] ?: run {
                val storedCandles = database.readCandles(intervalMinutes)
                if (storedCandles.isEmpty()) {
                    null
                } else {
                    val storedSeries = CandleSeries(
                        symbol = "XAUUSD",
                        interval = intervalLabel(intervalMinutes),
                        candles = storedCandles,
                        sourceAsOfMillis = storedCandles.maxOfOrNull { it.closeTime },
                        fetchedAtMillis = database.readLastFetchTime(intervalMinutes)
                    )
                    // A database-restored entry uses savedAt=0 to force a
                    // fresh provider check, but its candles can be shown now.
                    val lastFetchTime = database.readLastFetchTime(intervalMinutes)
                        ?: (storedCandles.maxOfOrNull { it.closeTime }?.plus(1L) ?: 0L)
                    CacheEntry(storedSeries, lastFetchTime).also {
                        cache[intervalMinutes] = it
                    }
                }
            }
            if (
                !forceRefresh &&
                cached != null &&
                cached.savedAt > 0L &&
                now - cached.savedAt < minimumRefreshInterval
            ) {
                return@withLock CompletableDeferred(cached.series)
            }

            val running = inFlight[intervalMinutes]
            if (running != null) return@withLock running

            val newTask = requestScope.async(start = CoroutineStart.LAZY) {
                try {
                    val previousSeries = cacheMutex.withLock {
                        cache[intervalMinutes]?.series
                    }
                    val fetched = fetchCandles(intervalMinutes, previousSeries)
                    val mergedCandles = (
                        previousSeries?.candles.orEmpty() + fetched.candles
                    ).distinctBy { it.openTime }.sortedBy { it.openTime }
                    database.saveCandles(intervalMinutes, mergedCandles)
                    val previousLatestClose = previousSeries?.candles
                        ?.maxOfOrNull { it.closeTime } ?: 0L
                    val fetchedLatestClose = mergedCandles
                        .maxOfOrNull { it.closeTime } ?: 0L
                    // When a new completed candle arrives, anchor the next
                    // refresh to that candle's close, not the HTTP response
                    // time. If the market has not produced a new candle,
                    // back off one full timeframe from this check.
                    val refreshBaseAt = if (
                        fetchedLatestClose > previousLatestClose
                    ) {
                        fetchedLatestClose + 1L
                    } else {
                        System.currentTimeMillis()
                    }
                    database.saveLastFetchTime(intervalMinutes, refreshBaseAt)
                    val result = fetched.copy(
                        candles = mergedCandles,
                        sourceAsOfMillis = mergedCandles.maxOfOrNull { it.closeTime }
                    )
                    cacheMutex.withLock {
                        cache[intervalMinutes] = CacheEntry(
                            series = result,
                            savedAt = refreshBaseAt
                        )
                    }
                    result
                } finally {
                    cacheMutex.withLock {
                        if (
                            inFlight[intervalMinutes] ===
                            kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                        ) {
                            inFlight.remove(intervalMinutes)
                        }
                    }
                }
            }

            inFlight[intervalMinutes] = newTask
            shouldStart = true
            taskToStart = newTask

            // Fresh persisted entries have already returned above. Only
            // stale entries reach this point and start a provider request.
            newTask
        }

        if (shouldStart) taskToStart?.start()

        try {
            task.await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val previous = cacheMutex.withLock {
                cache[intervalMinutes]?.series
            }
            if (previous != null) previous else throw e
        }
    }

    private fun minimumRefreshIntervalMillis(intervalMinutes: Int): Long {
        val durationMillis = (if (intervalMinutes == 0) 1440L else intervalMinutes.toLong()) *
            60_000L
        val refreshDelay = when (intervalMinutes) {
            5, 15, 30 -> 5_000L
            60, 240 -> 10_000L
            else -> 20_000L
        }
        return durationMillis + refreshDelay
    }

    private fun intervalLabel(intervalMinutes: Int): String = when (intervalMinutes) {
        0 -> "1day"
        60 -> "1h"
        240 -> "4h"
        else -> "${intervalMinutes}min"
    }

    private suspend fun fetchCandles(
        intervalMinutes: Int,
        previousSeries: CandleSeries?
    ): CandleSeries = withContext(Dispatchers.IO) {
            val sourceInterval = when (intervalMinutes) {
                5 -> "5min"
                15 -> "15min"
                30 -> "30min"
                60 -> "1h"
                240 -> "4h"
                else -> "1day"
            }
            val outputSize = when (intervalMinutes) {
                5, 15 -> 5000
                30, 60 -> 2000
                240 -> 1000
                else -> 500
            }

            val durationMillis = (if (intervalMinutes == 0) 1440L else intervalMinutes.toLong()) *
                60_000L
            val latestSaved = previousSeries?.candles?.maxByOrNull { it.openTime }
            val estimatedMissingBars = latestSaved?.let {
                ((System.currentTimeMillis() - it.closeTime).coerceAtLeast(0L) / durationMillis)
            } ?: Long.MAX_VALUE

            // If the app was offline long enough to exceed the provider's
            // 5000-record window, reload the latest full window to restore
            // enough recent history for analysis.
            val useIncremental = latestSaved != null && estimatedMissingBars < 4500L
            val startDate = if (useIncremental) {
                if (intervalMinutes == 0) {
                    Instant.ofEpochMilli(latestSaved!!.openTime)
                        .atZone(ZoneOffset.UTC)
                        .toLocalDate()
                        .plusDays(1)
                        .format(DateTimeFormatter.ISO_LOCAL_DATE)
                } else {
                    INTRADAY_FORMATTER.format(
                        Instant.ofEpochMilli(latestSaved!!.openTime)
                            .atZone(ZoneOffset.UTC)
                            .toLocalDateTime()
                    )
                }
            } else null

            val requestUrl = buildString {
                append("$WORKER_URL?interval=$sourceInterval")
                if (startDate != null) {
                    append("&start_date=")
                    append(java.net.URLEncoder.encode(startDate, "UTF-8"))
                    append("&order=asc")
                } else {
                    append("&outputsize=$outputSize")
                    append("&order=desc")
                }
            }

            val requestBuilder = Request.Builder()
                .url(requestUrl)
                .header("Accept", "application/json")
                .header("User-Agent", "GoldAnalyzer/1.0")
                .header("Cache-Control", "no-cache")
                .get()

            BuildConfig.GOLD_WORKER_CLIENT_TOKEN
                .takeIf { it.isNotBlank() }
                ?.let { requestBuilder.header("X-Client-Token", it) }

            val request = requestBuilder.build()

            requestQueueMutex.withLock {
                currentCoroutineContext().ensureActive()
                val waitMillis = REQUEST_SPACING_MILLIS -
                    (System.currentTimeMillis() - lastRequestStartedAt)
                if (lastRequestStartedAt > 0L && waitMillis > 0L) {
                    delay(waitMillis)
                }
                currentCoroutineContext().ensureActive()
                lastRequestStartedAt = System.currentTimeMillis()

                httpClient.newCall(request).execute().use { response ->
                    currentCoroutineContext().ensureActive()
                    if (!response.isSuccessful) {
                        val detail = response.body?.string()?.take(300).orEmpty()
                        error("خطای دریافت کندل انس از Twelve Data: HTTP ${response.code} ${detail}")
                    }
                    val body = response.body?.string()
                        ?: error("پاسخی برای کندل‌های انس دریافت نشد")
                    // زمان واقعی دریافت پاسخ روی دستگاه؛ هدر Date سرور ممکن است قدیمی یا نامعتبر باشد.
                    val receivedAt = System.currentTimeMillis()
                    parseCandles(
                        body = body,
                        intervalMinutes = intervalMinutes,
                        fetchedAtMillis = receivedAt
                    )
                }
            }
        }

    private suspend fun parseCandles(
        body: String,
        intervalMinutes: Int,
        fetchedAtMillis: Long
    ): CandleSeries {
        val root = JSONObject(body)
        val dataObject = root.optJSONObject("data")
        val values = root.optJSONArray("values")
            ?: dataObject?.optJSONArray("values")
            ?: root.optJSONArray("candles")
            ?: error("فهرست کندل‌های Twelve Data در پاسخ وجود ندارد")

        val durationMinutes = if (intervalMinutes == 0) 1440 else intervalMinutes
        val durationMillis = durationMinutes * 60_000L
        val nowMillis = System.currentTimeMillis()
        val candles = mutableListOf<Candle>()

        for (i in 0 until values.length()) {
            if (i % 100 == 0) currentCoroutineContext().ensureActive()
            val item = values.optJSONObject(i) ?: continue

            val dateTime = item.optString("datetime").takeIf { it.isNotBlank() }
                ?: item.optString("date").takeIf { it.isNotBlank() }
                ?: continue
            val open = item.optString("open").toDoubleOrNull() ?: continue
            val high = item.optString("high").toDoubleOrNull() ?: continue
            val low = item.optString("low").toDoubleOrNull() ?: continue
            val close = item.optString("close").toDoubleOrNull() ?: continue
            val volume = item.optString("volume").toDoubleOrNull() ?: 0.0

            val openTime = parseOpenTime(dateTime, intervalMinutes) ?: continue
            if (openTime <= 0L || openTime > Long.MAX_VALUE - durationMillis) continue

            // Twelve Data's native XAU/USD 4h candles do not use one
            // fixed UTC grid year-round. Their start times shift seasonally,
            // so validate their OHLC/time range but do not reject them by
            // modulo against a fixed 00/04/08/12/16/20 UTC boundary.
            if (
                intervalMinutes != 0 &&
                intervalMinutes != 240 &&
                openTime % durationMillis != 0L
            ) continue

            val candle = Candle(
                openTime = openTime,
                open = open,
                high = high,
                low = low,
                close = close,
                volume = volume,
                closeTime = openTime + durationMillis - 1L
            )

            if (
                isValidCandle(candle) &&
                candle.closeTime <= nowMillis &&
                isTradingSessionCandle(
                    dateTime = dateTime,
                    intervalMinutes = intervalMinutes,
                    openTime = candle.openTime,
                    closeTime = candle.closeTime
                )
            ) {
                candles.add(candle)
            }
        }

        currentCoroutineContext().ensureActive()
        val sorted = candles.distinctBy { it.openTime }.sortedBy { it.openTime }
        if (sorted.isEmpty()) {
            error("هیچ کندل کامل و معتبری از Twelve Data دریافت نشد")
        }

        // Keep market-data time separate from transport time. The latest
        // completed candle is the source timestamp used by signal freshness;
        // fetchedAtMillis only records when this HTTP response arrived.
        val latestCandleClose = sorted.maxOfOrNull { it.closeTime }

        return CandleSeries(
            symbol = "XAUUSD",
            interval = if (intervalMinutes == 0) "1day" else when (intervalMinutes) {
                60 -> "1h"
                240 -> "4h"
                else -> "${intervalMinutes}min"
            },
            candles = sorted,
            sourceAsOfMillis = latestCandleClose,
            fetchedAtMillis = fetchedAtMillis.takeIf { it > 0L }
        )
    }

    private fun parseOpenTime(value: String, intervalMinutes: Int): Long? {
        return try {
            if (intervalMinutes == 0) {
                LocalDate.parse(value.take(10))
                    .minusDays(1)
                    .atTime(20, 0)
                    .toInstant(ZoneOffset.UTC)
                    .toEpochMilli()
            } else {
                val normalized = value.replace('T', ' ')
                LocalDateTime.parse(normalized, INTRADAY_FORMATTER)
                    .toInstant(ZoneOffset.UTC)
                    .toEpochMilli()
            }
        } catch (_: DateTimeParseException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun readSourceTimestamp(root: JSONObject): Long? {
        val candidates = listOf(
            root.opt("sourceAsOfMillis"),
            root.opt("source_as_of"),
            root.opt("asOf"),
            root.opt("as_of"),
            root.optJSONObject("meta")?.opt("asOf"),
            root.optJSONObject("meta")?.opt("as_of")
        )

        for (candidate in candidates) {
            when (candidate) {
                is Number -> {
                    val value = candidate.toLong()
                    if (value > 0L) return if (value < 10_000_000_000L) value * 1000L else value
                }
                is String -> {
                    val value = candidate.trim()
                    if (value.isEmpty() || value == "null") continue
                    value.toLongOrNull()?.let {
                        if (it > 0L) return if (it < 10_000_000_000L) it * 1000L else it
                    }
                    runCatching { Instant.parse(value).toEpochMilli() }
                        .getOrNull()
                        ?.takeIf { it > 0L }
                        ?.let { return it }
                }
            }
        }
        return null
    }

    private fun parseHttpDateMillis(value: String): Long? =
        runCatching {
            java.time.ZonedDateTime.parse(value, RFC_1123_DATE_TIME)
                .toInstant()
                .toEpochMilli()
        }.getOrNull()

    override suspend fun getDailyCandles(
        count: Int,
        forceRefresh: Boolean
    ): CandleSeries {
        require(count > 0) { "تعداد کندل باید بیشتر از صفر باشد" }
        val dailySeries = getCandles(intervalMinutes = 0, forceRefresh = forceRefresh)
        return dailySeries.copy(candles = dailySeries.candles.takeLast(count))
    }

    /**
     * Removes candles that belong to known XAU market closures.
     *
     * Twelve Data intraday datetimes are parsed as UTC above. The observed
     * MT5 pause follows New York daylight-saving time:
     * - Daily: 14:25–16:30 New York (21:55–00:00 Tehran in summer;
     *   22:55–01:00 Tehran in winter).
     * - Weekly: Friday 14:25 New York to Sunday 16:30 New York.
     *
     * Short intraday candles are excluded whenever any part overlaps a
     * closed session, preventing partially synthetic OHLC from entering
     * indicators. A 4h candle is excluded only when it is wholly inside
     * the weekly closure; boundary candles are retained because they also
     * contain a substantial active-market segment. Daily bars use their
     * Twelve Data date label (the date on which the daily bar closes), so
     * Saturday and Sunday labels are weekend-only partial bars and are
     * excluded. Daily bars are not filtered by the short daily pause.
     */
    private fun isTradingSessionCandle(
        dateTime: String,
        intervalMinutes: Int,
        openTime: Long,
        closeTime: Long
    ): Boolean {
        if (intervalMinutes == 0) {
            val labelDate = runCatching {
                LocalDate.parse(dateTime.take(10))
            }.getOrNull() ?: return false

            return labelDate.dayOfWeek != DayOfWeek.SATURDAY &&
                labelDate.dayOfWeek != DayOfWeek.SUNDAY
        }

        val barStart = Instant.ofEpochMilli(openTime).atZone(MARKET_SESSION_ZONE)
        val barEnd = Instant.ofEpochMilli(closeTime + 1L).atZone(MARKET_SESSION_ZONE)
        val isFourHour = intervalMinutes == 240

        var date = barStart.toLocalDate().minusDays(7)
        val lastDate = barEnd.toLocalDate().plusDays(1)

        while (!date.isAfter(lastDate)) {
            if (date.dayOfWeek == DayOfWeek.FRIDAY) {
                val weeklyClose = LocalDateTime.of(
                    date,
                    DAILY_SESSION_START
                ).atZone(MARKET_SESSION_ZONE).toInstant()
                val weeklyOpen = LocalDateTime.of(
                    date.plusDays(2),
                    DAILY_SESSION_END
                ).atZone(MARKET_SESSION_ZONE).toInstant()

                if (isFourHour) {
                    val whollyInsideWeeklyClosure =
                        !barStart.toInstant().isBefore(weeklyClose) &&
                            !barEnd.toInstant().isAfter(weeklyOpen)
                    if (whollyInsideWeeklyClosure) return false
                } else {
                    val overlapsWeeklyClosure =
                        barStart.toInstant().isBefore(weeklyOpen) &&
                            barEnd.toInstant().isAfter(weeklyClose)
                    if (overlapsWeeklyClosure) return false
                }
            }

            if (!isFourHour) {
                val dailyPauseStart = LocalDateTime.of(
                    date,
                    DAILY_SESSION_START
                ).atZone(MARKET_SESSION_ZONE).toInstant()
                val dailyPauseEnd = LocalDateTime.of(
                    date,
                    DAILY_SESSION_END
                ).atZone(MARKET_SESSION_ZONE).toInstant()

                val overlapsDailyPause =
                    barStart.toInstant().isBefore(dailyPauseEnd) &&
                        barEnd.toInstant().isAfter(dailyPauseStart)
                if (overlapsDailyPause) return false
            }

            date = date.plusDays(1)
        }

        return true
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
