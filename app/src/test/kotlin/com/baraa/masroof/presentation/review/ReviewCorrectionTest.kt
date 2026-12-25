package com.baraa.masroof.presentation.review

import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.ReviewKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReviewCorrectionTest {
    private val dollars = detail(Money.of("125.00", Currency.USD), "Shop")

    @Test
    fun arabicDigits_changeTheAmountInTheMessagesOwnCurrency_andSendNothingElse() {
        val typed = read(dollars, amount = "١٬٢٨٥٫٥")

        assertEquals(Money.of("1285.50", Currency.USD), typed.amount)
        assertNull(typed.merchant)
        assertTrue(typed.canSave)
    }

    @Test
    fun theSameValuesWrittenAnotherWay_areNoChange() {
        val typed = read(dollars, amount = "١٢٥", merchant = " Shop ")

        assertNull(typed.amount)
        assertNull(typed.merchant)
        assertFalse(typed.amountInvalid)
        assertFalse(typed.canSave)
    }

    @Test
    fun anAmountNotAboveZero_blocksSavingEvenWithANewMerchant() {
        for (amount in listOf("0", "0.00", "-5", "", "12,50", "1.005")) {
            val typed = read(dollars, amount, merchant = "Bakery")
            assertTrue(amount, typed.amountInvalid)
            assertFalse(amount, typed.canSave)
        }
    }

    @Test
    fun aClearedMerchant_blocksSaving_butOneTheMessageNeverHadDoesNot() {
        assertFalse(read(dollars, amount = "130", merchant = " ").canSave)

        val unread = detail(amount = null, merchant = null)
        assertFalse(read(unread, amount = "", merchant = "").let { it.canSave || it.amountInvalid })
        assertEquals("Bakery", read(unread, amount = "", merchant = " Bakery ").takeIf { it.canSave }?.merchant)
        assertEquals(Money.of("40", Currency.SAR), read(unread, amount = "40", merchant = "").takeIf { it.canSave }?.amount)
    }

    @Test
    fun aTransferHasNoMerchantToCorrect() {
        val typed = read(detail(Money.of("20", Currency.SAR), null, MessageFamily.TRANSFER_OUT), merchant = "Shop")

        assertNull(typed.merchant)
        assertFalse(typed.canSave)
    }

    private fun read(detail: ReviewDetailUi, amount: String? = null, merchant: String? = null) =
        ReviewCorrection(detail, ReviewCorrectionDraft(amount, merchant))

    private fun detail(amount: Money?, merchant: String?, family: MessageFamily = MessageFamily.PURCHASE) = ReviewDetailUi(
        id = "review", rawSmsId = "sms", kind = ReviewKind.NEEDS_REVIEW, kindLabelRes = 0, sender = null, body = "",
        dateLabel = "", messageFamily = family, amountLabel = null, merchant = merchant, counterparty = null,
        reasonLabels = emptyList(), pairCandidates = emptyList(), showExternalTransferAction = false,
        showIncomingIncomeAction = false, showFinancialTypeActions = false, showDismissNonFinancialAction = false,
        amount = amount,
    )
}
