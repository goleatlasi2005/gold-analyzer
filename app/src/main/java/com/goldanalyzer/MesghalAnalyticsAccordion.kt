package com.goldanalyzer

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * MAZANEH-only UI scaffold.
 *
 * It is not wired into MainActivity yet, so the existing market screens
 * and their timeframe controls remain untouched.
 */
@Composable
fun MesghalAnalyticsAccordion(
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        MesghalTimeframe.entries.forEach { timeframe ->
            MesghalExpandableSection(
                title = timeframe.displayName,
                initiallyExpanded = false
            ) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MesghalExpandableSection(title = "نمودار") {
                        MesghalPendingContent(
                            message = "نمودار این تایم‌فریم پس از تأیید منبع کندل فعال می‌شود."
                        )
                    }

                    MesghalExpandableSection(title = "سیگنال اختصاصی") {
                        MesghalPendingContent(
                            message = "سیگنال مستقل این تایم‌فریم پس از اعتبارسنجی داده‌ها فعال می‌شود."
                        )
                    }

                    MesghalExpandableSection(title = "تحلیل تکنیکال") {
                        MesghalPendingContent(
                            message = "تحلیل تکنیکال این تایم‌فریم پس از اعتبارسنجی داده‌ها فعال می‌شود."
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MesghalExpandableSection(
    title: String,
    initiallyExpanded: Boolean = false,
    content: @Composable () -> Unit
) {
    var expanded by rememberSaveable(title) {
        mutableStateOf(initiallyExpanded)
    }

    Card(
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 14.dp, vertical = 13.dp)
            ) {
                Text(
                    text = if (expanded) "⌄" else "›",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(end = 10.dp)
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
            }

            if (expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 12.dp)
                ) {
                    content()
                }
            }
        }
    }
}

@Composable
private fun MesghalPendingContent(
    message: String
) {
    Text(
        text = message,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 12.dp)
    )
}
