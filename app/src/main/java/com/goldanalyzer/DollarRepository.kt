package com.goldanalyzer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

data class DollarQuote(
    val priceToman: Long,
    val source: String,
    val observedAtMillis: Long,
    val isFresh: Boolean,
    val changePercent: Double? = null
)

data class DollarQuotes(
    val talasanj: DollarQuote? = null,
    val nerkhAra: DollarQuote? = null,
    val tgju: DollarQuote? = null
) {
    fun quoteFor(source: String): DollarQuote? = when (source) {
        "طلاسنج" -> talasanj
        "نرخ‌آرا" -> nerkhAra
        "TGJU" -> tgju
        else -> null
    }

    fun hasAnyQuote(): Boolean =
        talasanj != null || nerkhAra != null || tgju != null
}

class DollarRepository(
    private val talasanjRepository: TalasanjRepository = TalasanjRepository(),
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()
) {
    companion object {
        private const val MAX_AGE_MILLIS = 15 * 60 * 1000L
        private const val FUTURE_TOLERANCE_MILLIS = 60_000L
    }

    private fun parseUtcTimestamp(value: String): Long {
        if (value.isBlank()) error("زمان ثبت قیمت دلار مشخص نیست.")
        return try {
            Instant.parse(value).toEpochMilli()
        } catch (_: Exception) {
            LocalDateTime.parse(
                value,
                DateTimeFormatter.ISO_LOCAL_DATE_TIME
            ).toInstant(ZoneOffset.UTC).toEpochMilli()
        }
    }

    private fun parseTgjuTimestamp(value: String): Long {
        if (value.isBlank()) error("زمان ثبت قیمت دلار در TGJU مشخص نیست.")
        val formatter = SimpleDateFormat(
            "yyyy-MM-dd HH:mm:ss",
            Locale.US
        ).apply {
            isLenient = false
            timeZone = TimeZone.getTimeZone("Asia/Tehran")
        }
        return formatter.parse(value)?.time
            ?: error("زمان ثبت قیمت دلار در TGJU قابل پردازش نیست.")
    }

    private fun buildQuote(
        price: Double,
        source: String,
        observedAt: Long,
        providerFresh: Boolean = true,
        changePercent: Double? = null
    ): DollarQuote {
        if (!price.isFinite() || price <= 0.0 || price > Long.MAX_VALUE.toDouble()) {
            error("قیمت دریافتی دلار معتبر نیست.")
        }

        val now = System.currentTimeMillis()
        if (observedAt <= 0L || observedAt > now + FUTURE_TOLERANCE_MILLIS) {
            error("زمان ثبت قیمت دلار معتبر نیست.")
        }

        val age = (now - observedAt).coerceAtLeast(0L)
        return DollarQuote(
            priceToman = price.toLong(),
            source = source,
            observedAtMillis = observedAt,
            isFresh = providerFresh && age <= MAX_AGE_MILLIS,
            changePercent = changePercent?.takeIf { it.isFinite() }
        )
    }

    private suspend fun getTalasanjQuote(): DollarQuote? {
        return try {
            val prices = talasanjRepository.getPrices()
            val price = prices.usdToman ?: return null
            val timestamp = prices.usdUpdatedAt?.takeIf { it.isNotBlank() }
                ?: prices.updatedAt
            buildQuote(
                price = price.toDouble(),
                source = "طلاسنج",
                observedAt = parseUtcTimestamp(timestamp),
                changePercent = prices.usdChangePercent
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun getNerkhAraQuote(): DollarQuote? = try {
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url("https://nerkhara.com/api/v1/latest/usd.json")
                .header("Accept", "application/json")
                .header("User-Agent", "Gold Analyzer Android")
                .get()
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("نرخ‌آرا: HTTP ${response.code}")
                val body = response.body?.string() ?: error("پاسخی از نرخ‌آرا دریافت نشد.")
                val item = JSONObject(body).optJSONObject("item")
                    ?: error("اطلاعات دلار در نرخ‌آرا پیدا نشد.")
                if (item.optString("unit", "") != "IRT") {
                    error("واحد قیمت دلار نرخ‌آرا قابل تشخیص نیست.")
                }

                val price = item.optDouble("price", Double.NaN)
                val timestamp = item.optString("updated_utc", "")
                val stale = item.optBoolean("stale", true)
                val change = if (item.has("change_pct")) {
                    item.optDouble("change_pct", Double.NaN)
                } else null

                buildQuote(
                    price = price,
                    source = "نرخ‌آرا",
                    observedAt = parseUtcTimestamp(timestamp),
                    providerFresh = !stale,
                    changePercent = change
                )
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private suspend fun getTgjuQuote(): DollarQuote? = try {
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url("https://call1.tgju.org/ajax.json")
                .header("Accept", "application/json")
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36")
                .get()
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("TGJU: HTTP ${response.code}")
                val body = response.body?.string() ?: error("پاسخی از TGJU دریافت نشد.")
                val root = JSONObject(body)
                val current = root.optJSONObject("current") ?: root
                val item = current.optJSONObject("price_dollar_rl")
                    ?: error("نماد دلار بازار آزاد در TGJU پیدا نشد.")

                val priceRial = item.optString("p", "")
                    .replace(",", "")
                    .trim()
                    .toDoubleOrNull()
                    ?: error("قیمت دلار TGJU معتبر نیست.")
                val timestamp = item.optString("ts", "")
                val observedAt = parseTgjuTimestamp(timestamp)

                val rawPercent = if (item.has("dp")) {
                    item.optDouble("dp", Double.NaN)
                } else null
                val direction = item.optString("dt", "")
                val signedPercent = rawPercent?.let {
                    when {
                        direction.contains("کاهش") || direction.contains("منفی") -> -kotlin.math.abs(it)
                        direction.contains("افزایش") || direction.contains("مثبت") -> kotlin.math.abs(it)
                        else -> it
                    }
                }

                buildQuote(
                    price = priceRial / 10.0,
                    source = "TGJU",
                    observedAt = observedAt,
                    changePercent = signedPercent
                )
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    suspend fun getQuotes(): DollarQuotes = supervisorScope {
        val talasanjTask = async { getTalasanjQuote() }
        val nerkhAraTask = async { getNerkhAraQuote() }
        val tgjuTask = async { getTgjuQuote() }

        DollarQuotes(
            talasanj = talasanjTask.await(),
            nerkhAra = nerkhAraTask.await(),
            tgju = tgjuTask.await()
        )
    }
}
