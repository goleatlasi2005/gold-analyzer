package com.goldanalyzer

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

internal class XauCandleDatabase(context: Context) :
    SQLiteOpenHelper(context, "xau_candle_history.db", null, 2) {

    override fun onCreate(db: SQLiteDatabase) {
        createCandleTable(db)
        createFetchStateTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createFetchStateTable(db)
    }

    private fun createCandleTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS xau_candles (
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
            "CREATE INDEX IF NOT EXISTS idx_xau_candles_interval_time " +
                "ON xau_candles(interval_minutes, open_time)"
        )
    }

    private fun createFetchStateTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS xau_fetch_state (
                interval_minutes INTEGER PRIMARY KEY,
                fetched_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    @Synchronized
    fun readCandles(intervalMinutes: Int): List<Candle> {
        val result = mutableListOf<Candle>()
        readableDatabase.query(
            "xau_candles",
            arrayOf("open_time", "open", "high", "low", "close", "volume", "close_time"),
            "interval_minutes = ?",
            arrayOf(intervalMinutes.toString()),
            null,
            null,
            "open_time ASC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    Candle(
                        openTime = cursor.getLong(0),
                        open = cursor.getDouble(1),
                        high = cursor.getDouble(2),
                        low = cursor.getDouble(3),
                        close = cursor.getDouble(4),
                        volume = cursor.getDouble(5),
                        closeTime = cursor.getLong(6)
                    )
                )
            }
        }
        return result
    }

    @Synchronized
    fun readLastFetchTime(intervalMinutes: Int): Long? {
        readableDatabase.query(
            "xau_fetch_state",
            arrayOf("fetched_at"),
            "interval_minutes = ?",
            arrayOf(intervalMinutes.toString()),
            null,
            null,
            null,
            "1"
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getLong(0) else null
        }
    }

    @Synchronized
    fun saveCandles(intervalMinutes: Int, candles: List<Candle>) {
        if (candles.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val values = ContentValues()
            for (candle in candles) {
                values.clear()
                values.put("interval_minutes", intervalMinutes)
                values.put("open_time", candle.openTime)
                values.put("open", candle.open)
                values.put("high", candle.high)
                values.put("low", candle.low)
                values.put("close", candle.close)
                values.put("volume", candle.volume)
                values.put("close_time", candle.closeTime)
                db.insertWithOnConflict(
                    "xau_candles",
                    null,
                    values,
                    SQLiteDatabase.CONFLICT_REPLACE
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun saveLastFetchTime(intervalMinutes: Int, fetchedAt: Long) {
        val values = ContentValues().apply {
            put("interval_minutes", intervalMinutes)
            put("fetched_at", fetchedAt)
        }
        writableDatabase.insertWithOnConflict(
            "xau_fetch_state",
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }
}
