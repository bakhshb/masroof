package com.baraa.masroof.engine.bank.patterns

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class MoneyMentionTest {
    @Test fun anAmountWithItsCurrencyIsFoundInAnyWordingAndDigits() {
        listOf("قيمة:٨٧٫٦٥SR", "A: -10.005 USD", "B: 1.234,56 EUR", "C: SAR50", "D: 0SR", "بمبلغ (007) SAR 72.10 لدى EXAMPLE")
            .forEach { assertTrue(MoneyMention.isIn(it), it) }
    }

    @Test fun datesMaskedReferencesAndBareNumbersAreNotMoney() {
        listOf("At:12/10/26 18:06 SAR", "Field:*50SR", "Code:AB123", "Acc:001", "Amount SAR", "", "5 SAR".padEnd(4097))
            .forEach { assertFalse(MoneyMention.isIn(it), it.take(40)) }
    }
}
