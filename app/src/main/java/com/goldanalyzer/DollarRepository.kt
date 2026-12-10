package com.goldanalyzer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

data class DollarQuote(val priceToman: Long, val observedAtMillis: Long, val isFresh: Boolean, val changePercent: Double? = null)
data class DollarQuotes(val talasanj: DollarQuote? = null, val nerkhAra: DollarQuote? = null) {
    fun quoteFor(source: String): DollarQuote? = when (source) {
        "طلاسنج" -> talasanj
        "نرخ‌آرا" -> nerkhAra
        else -> null
    }
    fun hasAnyQuote(): Boolean = talasanj != null || nerkhAra != null
}

class DollarRepository(
    private val talasanjRepository: TalasanjRepository = TalasanjRepository(),
    private val httpClient: OkHttpClient = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS).callTimeout(15, TimeUnit.SECONDS).build()
) {
    companion object {
        private const val MAX_AGE_MILLIS = 15 * 60 * 1000L
        private const val FUTURE_TOLERANCE_MILLIS = 60_000L
    }
    private fun parseUtcTimestamp(value: String): Long {
        if (value.isBlank()) error("زمان ثبت قیمت دلار مشخص نیست.")
        return try { Instant.parse(value).toEpochMilli() } catch (_: Exception) {
            LocalDateTime.parse(value, DateTimeFormatter.ISO_LOCAL_DATE_TIME).toInstant(ZoneOffset.UTC).toEpochMilli()
        }
    }
    private fun buildQuote(price: Double, observedAt: Long, providerFresh: Boolean = true, changePercent: Double? = null): DollarQuote {
        if (!price.isFinite() || price <= 0.0 || price > Long.MAX_VALUE.toDouble()) error("قیمت دریافتی دلار معتبر نیست.")
        val now = System.currentTimeMillis()
        if (observedAt <= 0L || observedAt > now + FUTURE_TOLERANCE_MILLIS) error("زمان ثبت قیمت دلار معتبر نیست.")
        return DollarQuote(price.toLong(), observedAt, providerFresh && now - observedAt <= MAX_AGE_MILLIS, changePercent?.takeIf { it.isFinite() })
    }
    private suspend fun getTalasanjQuote(): DollarQuote? {
        return try {
            val prices = talasanjRepository.getPrices()
            val price = prices.usdToman ?: return null
            val timestamp = prices.usdUpdatedAt?.takeIf { it.isNotBlank() } ?: prices.updatedAt
            buildQuote(price.toDouble(), parseUtcTimestamp(timestamp), changePercent = prices.usdChangePercent)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun getNerkhAraQuote(): DollarQuote? = try {
        withContext(Dispatchers.IO) {
            val request = Request.Builder().url("https://nerkhara.com/api/v1/latest/usd.json")
                .header("Accept", "application/json").header("User-Agent", "Gold Analyzer Android").get().build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("نرخ‌آرا: HTTP ${response.code}")
                val body = response.body?.string() ?: error("پاسخی از نرخ‌آرا دریافت نشد.")
                val item = JSONObject(body).optJSONObject("item") ?: error("اطلاعات دلار در نرخ‌آرا پیدا نشد.")
                if (item.optString("unit", "") != "IRT") error("واحد قیمت دلار نرخ‌آرا قابل تشخیص نیست.")
                val change = if (item.has("change_pct")) item.optDouble("change_pct", Double.NaN) else null
                buildQuote(item.optDouble("price", Double.NaN), parseUtcTimestamp(item.optString("updated_utc", "")), !item.optBoolean("stale", true), change)
            }
        }
    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    suspend fun getQuotes(): DollarQuotes = supervisorScope {
        val talasanjTask = async { getTalasanjQuote() }
        val araTask = async { getNerkhAraQuote() }
        DollarQuotes(talasanjTask.await(), araTask.await())
    }
}
