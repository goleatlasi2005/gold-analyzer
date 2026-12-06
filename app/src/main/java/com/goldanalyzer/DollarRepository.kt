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

data class DollarQuote(
    val priceToman: Long,
    val source: String,
    val observedAtMillis: Long,
    val isFresh: Boolean
)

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

    private fun buildQuote(
        price: Double,
        source: String,
        timestamp: String,
        providerFresh: Boolean = true
    ): DollarQuote {
        if (!price.isFinite() || price <= 0.0 || price > Long.MAX_VALUE.toDouble()) {
            error("قیمت دریافتی دلار معتبر نیست.")
        }

        val observedAt = parseUtcTimestamp(timestamp)
        val now = System.currentTimeMillis()

        if (observedAt <= 0L || observedAt > now + FUTURE_TOLERANCE_MILLIS) {
            error("زمان ثبت قیمت دلار معتبر نیست.")
        }

        val age = (now - observedAt).coerceAtLeast(0L)

        return DollarQuote(
            priceToman = price.toLong(),
            source = source,
            observedAtMillis = observedAt,
            isFresh = providerFresh && age <= MAX_AGE_MILLIS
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
                timestamp = timestamp
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun getNerkhAraQuote(): DollarQuote? {
        return try {
            withContext(Dispatchers.IO) {
                val request = Request.Builder()
                    .url("https://nerkhara.com/api/v1/latest/usd.json")
                    .header("Accept", "application/json")
                    .header("User-Agent", "Gold Analyzer Android")
                    .get()
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        error("خطای دریافت قیمت دلار از نرخ‌آرا: HTTP ${response.code}")
                    }

                    val body = response.body?.string()
                        ?: error("پاسخی از نرخ‌آرا دریافت نشد.")

                    val root = JSONObject(body)
                    val item = root.optJSONObject("item")
                        ?: error("اطلاعات دلار در نرخ‌آرا پیدا نشد.")

                    val unit = item.optString("unit", "")
                    if (unit != "IRT") {
                        error("واحد قیمت دلار نرخ‌آرا قابل تشخیص نیست.")
                    }

                    val price = item.optDouble("price", Double.NaN)
                    val timestamp = item.optString("updated_utc", "")
                    val stale = item.optBoolean("stale", true)

                    buildQuote(
                        price = price,
                        source = "نرخ‌آرا",
                        timestamp = timestamp,
                        providerFresh = !stale
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    suspend fun getPrice(): DollarQuote = supervisorScope {
        val talasanjTask = async { getTalasanjQuote() }
        val nerkhAraTask = async { getNerkhAraQuote() }

        val talasanj = talasanjTask.await()
        val nerkhAra = nerkhAraTask.await()

        talasanj?.takeIf { it.isFresh }
            ?: nerkhAra?.takeIf { it.isFresh }
            ?: talasanj
            ?: nerkhAra
            ?: error("قیمت دلار از طلاسنج و نرخ‌آرا دریافت نشد.")
    }
}
