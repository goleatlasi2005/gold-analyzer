package com.goldanalyzer

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.util.Date
import java.util.Locale

private val TgjuPanelDarkGold = Color(0xFF987019)
private val TgjuPanelTextGray = Color(0xFF777777)
private val TgjuPanelGreen = Color(0xFF26834A)
private val TgjuPanelRed = Color(0xFFB3261E)

@Composable
fun TgjuGoldPricePanel() {
    val uriHandler = LocalUriHandler.current

    var talasanjPrices by remember { mutableStateOf<TalasanjPrices?>(null) }
    var talasanjLoading by remember { mutableStateOf(true) }
    var talasanjError by remember { mutableStateOf<String?>(null) }

    var tgjuQuote by remember { mutableStateOf<TgjuGoldQuote?>(null) }
    var tgjuLoading by remember { mutableStateOf(true) }
    var tgjuError by remember { mutableStateOf<String?>(null) }

    var talineQuote by remember { mutableStateOf<TalineGoldQuote?>(null) }
    var talineLoading by remember { mutableStateOf(true) }
    var talineError by remember { mutableStateOf<String?>(null) }

    // ترتیب اولویت منابع: طلاسنج، TGJU، طلاین؛ طلاسنج منبع پیش‌فرض است.
    var selectedSource by remember { mutableStateOf("طلاسنج") }

    val talasanjRepository = remember { TalasanjRepository() }
    val tgjuRepository = remember { TgjuGoldRepository() }
    val talineRepository = remember { TalineGoldRepository() }

    LaunchedEffect(Unit) {
        while (true) {
            try {
                talasanjLoading = talasanjPrices == null
                talasanjPrices = talasanjRepository.getPrices()
                talasanjError = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                talasanjError = e.message ?: "خطا در دریافت قیمت طلاسنج"
            } finally {
                talasanjLoading = false
            }
            delay(60_000L)
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            try {
                tgjuLoading = tgjuQuote == null
                tgjuQuote = tgjuRepository.getLivePrice()
                tgjuError = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                tgjuError = e.message ?: "خطا در دریافت قیمت TGJU"
            } finally {
                tgjuLoading = false
            }
            delay(60_000L)
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            try {
                talineLoading = talineQuote == null
                talineQuote = talineRepository.getLivePrice()
                talineError = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                talineError = e.message ?: "خطا در دریافت قیمت طلاین"
            } finally {
                talineLoading = false
            }
            delay(60_000L)
        }
    }

    val effectiveSource = when {
        selectedSource == "طلاسنج" && talasanjPrices != null -> "طلاسنج"
        selectedSource == "TGJU" && tgjuQuote != null -> "TGJU"
        selectedSource == "طلاین" && talineQuote != null -> "طلاین"
        talasanjPrices != null -> "طلاسنج"
        tgjuQuote != null -> "TGJU"
        talineQuote != null -> "طلاین"
        else -> selectedSource
    }

    val selectedSourceAvailable = when (selectedSource) {
        "طلاسنج" -> talasanjPrices != null
        "TGJU" -> tgjuQuote != null
        "طلاین" -> talineQuote != null
        else -> false
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            "قیمت لحظه‌ای طلای ۱۸ عیار",
            color = TgjuPanelDarkGold,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf("طلاسنج", "TGJU", "طلاین").forEach { source ->
                FilterChip(
                    selected = effectiveSource == source,
                    onClick = { selectedSource = source },
                    label = { Text(source) }
                )
            }
        }

        if (!selectedSourceAvailable && (
            talasanjPrices != null || tgjuQuote != null || talineQuote != null
        )) {
            Text(
                "منبع انتخاب‌شده در دسترس نیست؛ قیمت منبع جایگزین طبق اولویت نمایش داده می‌شود.",
                color = TgjuPanelTextGray,
                fontSize = 12.sp
            )
        }

        when (effectiveSource) {
            "طلاسنج" -> {
                val q = talasanjPrices
                if (q != null) {
                    Text(
                        String.format(Locale.US, "%,d تومان", q.gold18Toman),
                        color = TgjuPanelDarkGold,
                        fontSize = 29.sp,
                        fontWeight = FontWeight.Bold
                    )
                    val percent = q.gold18ChangePercent
                    if (percent != null) {
                        val changeColor = when {
                            percent > 0.0 -> TgjuPanelGreen
                            percent < 0.0 -> TgjuPanelRed
                            else -> TgjuPanelTextGray
                        }
                        Text(
                            "درصد تغییر نسبت به روز قبل: ${String.format(Locale.US, "%+.2f", percent)}٪",
                            color = changeColor,
                            fontWeight = FontWeight.SemiBold
                        )
                    } else {
                        Text("درصد تغییر نسبت به روز قبل در دسترس نیست", color = TgjuPanelTextGray)
                    }
                    Text("آخرین به‌روزرسانی: ${q.updatedAt}", color = TgjuPanelTextGray, fontSize = 12.sp)
                    Text(
                        "وضعیت بازار: ${if (q.marketOpen) "باز" else "بسته"}",
                        color = TgjuPanelTextGray,
                        fontSize = 12.sp
                    )
                    Text(
                        "قیمت‌ها از طلاسنج",
                        modifier = Modifier.clickable { uriHandler.openUri("https://talasanj.info") },
                        color = Color(0xFF1565C0),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                } else if (talasanjLoading) {
                    CircularProgressIndicator(color = TgjuPanelDarkGold)
                    Text("در حال دریافت قیمت از طلاسنج...", color = TgjuPanelTextGray)
                } else {
                    Text("قیمت طلاسنج دریافت نشد: ${talasanjError ?: "خطای نامشخص"}", color = TgjuPanelRed)
                }
            }

            "TGJU" -> {
                val q = tgjuQuote
                if (q != null) {
                    Text(
                        String.format(Locale.US, "%,.0f تومان", q.currentPriceToman),
                        color = TgjuPanelDarkGold,
                        fontSize = 29.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("بیشترین: ${String.format(Locale.US, "%,.0f", q.highToman)} تومان", color = TgjuPanelGreen, fontSize = 12.sp)
                        Spacer(Modifier.width(8.dp))
                        Text("کمترین: ${String.format(Locale.US, "%,.0f", q.lowToman)} تومان", color = TgjuPanelRed, fontSize = 12.sp)
                    }
                    Text("زمان ثبت: ${Date(q.observedAtMillis)}", color = TgjuPanelTextGray, fontSize = 12.sp)
                    Text(
                        if (q.isFresh) "وضعیت داده: تازه" else "هشدار: داده TGJU قدیمی است",
                        color = if (q.isFresh) TgjuPanelGreen else TgjuPanelRed,
                        fontSize = 12.sp
                    )
                    Text(
                        "مشاهده TGJU",
                        modifier = Modifier.clickable { uriHandler.openUri("https://www.tgju.org") },
                        color = Color(0xFF1565C0),
                        fontSize = 13.sp
                    )
                } else if (tgjuLoading) {
                    CircularProgressIndicator(color = TgjuPanelDarkGold)
                    Text("در حال دریافت قیمت از TGJU...", color = TgjuPanelTextGray)
                } else {
                    Text("قیمت TGJU دریافت نشد: ${tgjuError ?: "خطای نامشخص"}", color = TgjuPanelRed)
                }
            }

            "طلاین" -> {
                val q = talineQuote
                if (q != null) {
                    Text(
                        "قیمت خرید: ${String.format(Locale.US, "%,d", q.buyPriceToman)} تومان",
                        color = TgjuPanelGreen,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        "قیمت فروش: ${String.format(Locale.US, "%,d", q.sellPriceToman)} تومان",
                        color = TgjuPanelRed,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text("زمان دریافت: ${Date(q.receivedAtMillis)}", color = TgjuPanelTextGray, fontSize = 12.sp)
                } else if (talineLoading) {
                    CircularProgressIndicator(color = TgjuPanelDarkGold)
                    Text("در حال دریافت قیمت از طلاین...", color = TgjuPanelTextGray)
                } else {
                    Text("قیمت طلاین دریافت نشد: ${talineError ?: "خطای نامشخص"}", color = TgjuPanelRed)
                }
            }
        }

        Text(
            "قیمت منابع فقط برای نمایش است و در تحلیل یا سیگنال دخالت ندارد.",
            color = TgjuPanelTextGray,
            fontSize = 12.sp
        )
    }
}
