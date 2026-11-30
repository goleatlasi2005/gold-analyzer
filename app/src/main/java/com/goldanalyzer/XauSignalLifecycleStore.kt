
package com.goldanalyzer

import android.content.Context

/**
 * وضعیت چرخه سیگنال‌های انس را بین اجرای برنامه‌ها نگه می‌دارد.
 * اعتبار و انقضا برای همان کندل ثبت می‌شوند.
 */
object XauSignalLifecycleStore {

    private const val PREFS_NAME = "xau_signal_lifecycle"

    private fun preferences(context: Context) =
        context.getSharedPreferences(
            PREFS_NAME,
            Context.MODE_PRIVATE
        )

    fun getExpiredReason(
        context: Context,
        lifecycleKey: String,
        candleTime: Long
    ): String? {
        val prefs = preferences(context)

        val savedCandleTime = prefs.getLong(
            "${lifecycleKey}_candle_time",
            Long.MIN_VALUE
        )

        if (savedCandleTime != candleTime) return null

        return prefs.getString(
            "${lifecycleKey}_reason",
            null
        )
    }

    fun wasSignalValid(
        context: Context,
        lifecycleKey: String,
        candleTime: Long
    ): Boolean {
        return preferences(context).getLong(
            "${lifecycleKey}_valid_candle_time",
            Long.MIN_VALUE
        ) == candleTime
    }

    fun markSignalValid(
        context: Context,
        lifecycleKey: String,
        candleTime: Long
    ) {
        preferences(context).edit()
            .putLong(
                "${lifecycleKey}_valid_candle_time",
                candleTime
            )
            .apply()
    }

    fun markExpired(
        context: Context,
        lifecycleKey: String,
        candleTime: Long,
        reason: String
    ) {
        preferences(context).edit()
            .putLong(
                "${lifecycleKey}_candle_time",
                candleTime
            )
            .putString(
                "${lifecycleKey}_reason",
                reason
            )
            .apply()
    }
}
