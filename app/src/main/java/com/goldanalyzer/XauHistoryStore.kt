package com.goldanalyzer

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.zip.GZIPInputStream

internal data class XauStoredSeries(
    val series: CandleSeries,
    val savedAtMillis: Long
)

/**
 * Durable local store for Twelve Data XAU/USD candles.
 * The bundled seed is imported once; subsequent responses are upserted by
 * (timeframe, open_time), so a restart never discards the six-month history.
 */
internal class XauHistoryStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DATABASE_NAME, null, DATABASE_VERSION) {

    private val appContext = context.applicationContext

    @Volatile
    private var seedChecked = false

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE candles (
                interval_minutes INTEGER NOT NULL,
                open_time INTEGER NOT NULL,
                open REAL NOT NULL,
                high REAL NOT NULL,
                low REAL NOT NULL,
                close REAL NOT NULL,
                volume REAL NOT NULL,
                close_time INTEGER NOT NULL,
                PRIMARY KEY(interval_minutes, open_time)
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX idx_xau_candles_time ON candles(interval_minutes, open_time)"
        )
        db.execSQL(
            "CREATE TABLE metadata (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Version 1 is the first durable schema.
    }

    fun readSeries(intervalMinutes: Int): XauStoredSeries? {
        ensureSeedImported()
        val db = readableDatabase
        val candles = mutableListOf<Candle>()
        db.rawQuery(
            """
            SELECT open_time, open, high, low, close, volume, close_time
            FROM candles
            WHERE interval_minutes = ?
            ORDER BY open_time ASC
            """.trimIndent(),
            arrayOf(intervalMinutes.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                candles += Candle(
                    openTime = cursor.getLong(0),
                    open = cursor.getDouble(1),
                    high = cursor.getDouble(2),
                    low = cursor.getDouble(3),
                    close = cursor.getDouble(4),
                    volume = cursor.getDouble(5),
                    closeTime = cursor.getLong(6)
                )
            }
        }

        if (candles.isEmpty()) return null
        val savedAt = readMetadata(db, fetchedAtKey(intervalMinutes))?.toLongOrNull() ?: 0L
        return XauStoredSeries(
            series = CandleSeries(
                symbol = "XAUUSD",
                interval = intervalLabel(intervalMinutes),
                candles = candles,
                sourceAsOfMillis = savedAt.takeIf { it > 0L }
            ),
            savedAtMillis = savedAt
        )
    }

    fun upsert(
        intervalMinutes: Int,
        candles: List<Candle>,
        fetchedAtMillis: Long
    ) {
        if (candles.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val statement = db.compileStatement(
                """
                INSERT OR REPLACE INTO candles
                (interval_minutes, open_time, open, high, low, close, volume, close_time)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent()
            )
            try {
                for (candle in candles) {
                    if (!isValid(candle)) continue
                    statement.clearBindings()
                    statement.bindLong(1, intervalMinutes.toLong())
                    statement.bindLong(2, candle.openTime)
                    statement.bindDouble(3, candle.open)
                    statement.bindDouble(4, candle.high)
                    statement.bindDouble(5, candle.low)
                    statement.bindDouble(6, candle.close)
                    statement.bindDouble(7, candle.volume)
                    statement.bindLong(8, candle.closeTime)
                    statement.executeInsert()
                }
            } finally {
                statement.close()
            }

            db.execSQL(
                """
                DELETE FROM candles
                WHERE interval_minutes = ?
                  AND open_time NOT IN (
                    SELECT open_time FROM candles
                    WHERE interval_minutes = ?
                    ORDER BY open_time DESC
                    LIMIT ?
                  )
                """.trimIndent(),
                arrayOf(
                    intervalMinutes,
                    intervalMinutes,
                    historyLimit(intervalMinutes)
                )
            )
            writeMetadata(db, fetchedAtKey(intervalMinutes), fetchedAtMillis.toString())
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun ensureSeedImported() {
        if (seedChecked) return
        synchronized(this) {
            if (seedChecked) return
            val db = writableDatabase
            if (readMetadata(db, SEED_VERSION_KEY) == SEED_VERSION.toString()) {
                seedChecked = true
                return
            }

            val asset = try {
                appContext.assets.open(SEED_ASSET)
            } catch (_: Exception) {
                // The app remains usable with live API data if the optional seed
                // asset has not yet been added to the Android assets directory.
                seedChecked = true
                return
            }

            val counts = mutableMapOf<Int, Int>()
            db.beginTransaction()
            try {
                GZIPInputStream(asset).bufferedReader(Charsets.UTF_8).useLines { lines ->
                    val statement = db.compileStatement(
                        """
                        INSERT OR REPLACE INTO candles
                        (interval_minutes, open_time, open, high, low, close, volume, close_time)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        """.trimIndent()
                    )
                    try {
                        lines.forEach { line ->
                            val parts = line.split(',')
                            if (parts.size != 7) return@forEach
                            val interval = intervalMinutes(parts[0]) ?: return@forEach
                            val timestamp = parts[1]
                            val open = parts[2].toDoubleOrNull() ?: return@forEach
                            val high = parts[3].toDoubleOrNull() ?: return@forEach
                            val low = parts[4].toDoubleOrNull() ?: return@forEach
                            val close = parts[5].toDoubleOrNull() ?: return@forEach
                            val volume = parts[6].toDoubleOrNull() ?: 0.0
                            val openTime = parseOpenTime(interval, timestamp)
                                ?: return@forEach
                            val closeTime = if (interval == 0) {
                                nextDailyBoundary(timestamp) - 1L
                            } else {
                                openTime + interval.toLong() * 60_000L - 1L
                            }
                            val candle = Candle(
                                openTime, open, high, low, close, volume, closeTime
                            )
                            if (!isValid(candle)) return@forEach

                            statement.clearBindings()
                            statement.bindLong(1, interval.toLong())
                            statement.bindLong(2, openTime)
                            statement.bindDouble(3, open)
                            statement.bindDouble(4, high)
                            statement.bindDouble(5, low)
                            statement.bindDouble(6, close)
                            statement.bindDouble(7, volume)
                            statement.bindLong(8, closeTime)
                            statement.executeInsert()
                            counts[interval] = (counts[interval] ?: 0) + 1
                        }
                    } finally {
                        statement.close()
                    }
                }

                val expectedCounts = mapOf(
                    5 to 36_132,
                    15 to 12_044,
                    30 to 6_022,
                    60 to 3_011,
                    240 to 769,
                    0 to 250
                )
                check(expectedCounts.all { (interval, expected) ->
                    counts[interval] == expected
                }) {
                    "تعداد کندل‌های بسته تاریخچه با نسخه بررسی‌شده مطابقت ندارد: $counts"
                }
                expectedCounts.keys.forEach {
                    writeMetadata(db, fetchedAtKey(it), "0")
                }
                writeMetadata(db, SEED_VERSION_KEY, SEED_VERSION.toString())
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            seedChecked = true
        }
    }

    private fun parseOpenTime(interval: Int, value: String): Long? = runCatching {
        if (interval == 0) {
            LocalDate.parse(value, DateTimeFormatter.ISO_LOCAL_DATE)
                .atStartOfDay(EXCHANGE_ZONE)
                .toInstant()
                .toEpochMilli()
        } else {
            LocalDateTime.parse(value, INTRADAY_FORMATTER)
                .toInstant(ZoneOffset.UTC)
                .toEpochMilli()
        }
    }.getOrNull()

    private fun nextDailyBoundary(value: String): Long {
        val date = LocalDate.parse(value, DateTimeFormatter.ISO_LOCAL_DATE)
        return date.plusDays(1).atStartOfDay(EXCHANGE_ZONE)
            .toInstant().toEpochMilli()
    }

    private fun readMetadata(db: SQLiteDatabase, key: String): String? =
        db.rawQuery(
            "SELECT value FROM metadata WHERE key = ?",
            arrayOf(key)
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }

    private fun writeMetadata(db: SQLiteDatabase, key: String, value: String) {
        val values = ContentValues().apply {
            put("key", key)
            put("value", value)
        }
        db.insertWithOnConflict("metadata", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun fetchedAtKey(interval: Int) = "fetched_at_$interval"

    private fun intervalMinutes(value: String): Int? = when (value) {
        "M5" -> 5
        "M15" -> 15
        "M30" -> 30
        "H1" -> 60
        "H4" -> 240
        "D1" -> 0
        else -> null
    }

    private fun intervalLabel(interval: Int) =
        if (interval == 0) "1d" else "${interval}m"

    private fun historyLimit(interval: Int): Int = when (interval) {
        5 -> 60_000
        15 -> 20_000
        30 -> 10_000
        60 -> 6_000
        240 -> 2_000
        0 -> 5_200
        else -> 5_000
    }

    private fun isValid(c: Candle): Boolean =
        c.openTime > 0L &&
            c.closeTime > c.openTime &&
            c.open.isFinite() && c.high.isFinite() &&
            c.low.isFinite() && c.close.isFinite() &&
            c.volume.isFinite() && c.open > 0.0 &&
            c.high >= maxOf(c.open, c.close) &&
            c.low <= minOf(c.open, c.close) &&
            c.high >= c.low && c.low > 0.0 && c.close > 0.0 &&
            c.volume >= 0.0

    companion object {
        private const val DATABASE_NAME = "xau_history.db"
        private const val DATABASE_VERSION = 1
        private const val SEED_ASSET = "xau_history_seed.csv.gz"
        private const val SEED_VERSION_KEY = "seed_version"
        private const val SEED_VERSION = 1
        private val EXCHANGE_ZONE = ZoneId.of("Australia/Sydney")
        private val INTRADAY_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    }
}
