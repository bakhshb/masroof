package com.baraa.masroof.application.dashboard

import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test

class ForeignPurchaseSarConverterTest {
    @Test
    fun usdPurchase_convertsWithFee() {
        val sar = ForeignPurchaseSarConverter.foreignToSar(
            foreignAmount = Money.of("24.00", Currency.USD),
            exchangeRate = java.math.BigDecimal("3.761428"),
            internationalFee = Money.of("2.07", Currency.SAR),
        )
        assertNotNull(sar)
        assertEquals(Currency.SAR, sar!!.currency)
        // 24 * 3.761428 = 90.274272 + 2.07 fee
        assertEquals(Money.of("92.34", Currency.SAR), sar)
    }

    @Test
    fun usdRefund_withoutFeeWhenRateInSameSms() {
        val sar = ForeignPurchaseSarConverter.foreignToSar(
            foreignAmount = Money.of("7.24", Currency.USD),
            exchangeRate = java.math.BigDecimal("3.761428"),
        )
        assertNotNull(sar)
        assertEquals(Money.of("27.23", Currency.SAR), sar)
    }

    @Test
    fun eurPurchase_convertsWithoutFee() {
        val sar = ForeignPurchaseSarConverter.foreignToSar(
            foreignAmount = Money.of("20.00", Currency.EUR),
            exchangeRate = java.math.BigDecimal("4.3466"),
        )
        assertNotNull(sar)
        assertEquals(Money.of("86.93", Currency.SAR), sar)
    }

    @Test
    fun gbpPurchase_convertsWithoutFee() {
        val sar = ForeignPurchaseSarConverter.foreignToSar(
            foreignAmount = Money.of("10.00", Currency.GBP),
            exchangeRate = java.math.BigDecimal("5.0797"),
        )
        assertNotNull(sar)
        assertEquals(Money.of("50.80", Currency.SAR), sar)
    }

    @Test
    fun feeInPurchaseCurrency_isConvertedNotAddedAsSar() {
        val sar = ForeignPurchaseSarConverter.foreignToSar(
            foreignAmount = Money.of("24.00", Currency.USD),
            exchangeRate = java.math.BigDecimal("3.761428"),
            internationalFee = Money.of("2.50", Currency.USD),
        )
        // 90.27 + 2.50 * 3.761428 (9.40)
        assertEquals(Money.of("99.67", Currency.SAR), sar)
    }

    @Test
    fun feeInAnUnrelatedCurrency_isLeftOut() {
        val sar = ForeignPurchaseSarConverter.foreignToSar(
            foreignAmount = Money.of("24.00", Currency.USD),
            exchangeRate = java.math.BigDecimal("3.761428"),
            internationalFee = Money.of("2.50", Currency.EUR),
        )
        assertEquals(Money.of("90.27", Currency.SAR), sar)
    }
}
