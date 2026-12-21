package com.goldanalyzer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class XauSignalPolicyTest {

    @Test
    fun xauTimeframesUseBacktestedDirectionalThresholds() {
        assertEquals(SignalThresholdPolicy(null, 50, 20.0), XauSignalPolicy.forInterval(15, true))
        assertEquals(SignalThresholdPolicy(null, 40), XauSignalPolicy.forInterval(30, true))
        assertEquals(SignalThresholdPolicy(45, 45), XauSignalPolicy.forInterval(240, true))
    }

    @Test
    fun unvalidatedTimeframesKeepTheExistingBaseline() {
        val baseline = SignalThresholdPolicy(40, 40)
        assertEquals(baseline, XauSignalPolicy.forInterval(5, true))
        assertEquals(baseline, XauSignalPolicy.forInterval(60, true))
        assertEquals(baseline, XauSignalPolicy.forInterval(null, true))
    }

    @Test
    fun nonXauMarketsKeepTheExistingFortyPointThresholds() {
        for (interval in listOf<Int?>(5, 15, 30, 60, 240, null)) {
            assertEquals(SignalThresholdPolicy(40, 40), XauSignalPolicy.forInterval(interval, false))
        }
    }

    @Test
    fun disabledDirectionCannotCreateAnIndependentSignal() {
        assertEquals(SignalType.HOLD, SignalEngine.resolveSignalType(80, null, 50))
        assertEquals(SignalType.SELL, SignalEngine.resolveSignalType(-50, null, 50))
    }

    @Test
    fun disabledDirectionCannotLeakIntoCombinedBuySignal() {
        val ordinaryBuy = TradingSignal(
            type = SignalType.BUY,
            score = 100,
            entryPrice = 4000.0,
            stopLoss = 3980.0,
            takeProfit1 = 4020.0,
            takeProfit2 = 4040.0,
            reasons = emptyList(),
            takeProfit3 = 4060.0,
            atr = 10.0
        )
        val filteredBuy = ordinaryBuy.copy(
            type = SignalType.HOLD,
            score = 80,
            buyEnabled = false
        )
        val combined = CombinedSignalEngine.combine(
            signals = listOf(
                WeightedTradingSignal("۵ دقیقه", 15, ordinaryBuy),
                WeightedTradingSignal("۱۵ دقیقه", 30, filteredBuy),
                WeightedTradingSignal("۳۰ دقیقه", 55, filteredBuy)
            ),
            primaryTimeframeLabel = "۳۰ دقیقه"
        )
        assertEquals(SignalType.HOLD, combined?.type)
        assertTrue((combined?.score ?: 100) < 40)
    }

    @Test
    fun defaultTradingSignalsKeepBothDirectionsEnabled() {
        val signal = TradingSignal(
            type = SignalType.HOLD,
            score = 0,
            entryPrice = 4000.0,
            stopLoss = 0.0,
            takeProfit1 = 0.0,
            takeProfit2 = 0.0,
            reasons = emptyList()
        )
        assertTrue(signal.buyEnabled)
        assertTrue(signal.sellEnabled)
    }
}
