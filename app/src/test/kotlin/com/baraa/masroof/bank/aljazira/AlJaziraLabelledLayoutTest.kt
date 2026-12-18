package com.baraa.masroof.bank.aljazira

import com.baraa.masroof.bank.BankRoutingResult
import com.baraa.masroof.bank.BankSmsRegistry
import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.domain.model.AccountReference
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.BankNetworkType
import com.baraa.masroof.parsing.model.CardSmsChannel
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.parsing.model.ParseResult
import com.baraa.masroof.parsing.model.SmsParseInput
import com.baraa.masroof.testsupport.engineFixtureAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDateTime

/**
 * AlJazira messages from a fresh install with no taught patterns and no registered accounts or cards (owner,
 * 2026-12-06), routed by sender and parsed with the bundled patterns as production does.
 */
class AlJaziraLabelledLayoutTest {
    private val registry = BankSmsRegistry(listOf(engineFixtureAdapter()))

    private fun parse(body: String, sender: String): ParseResult {
        val route = registry.route(sender, body)
        assertTrue("$sender routes to AlJazira: $route", route is BankRoutingResult.Matched)
        return (route as BankRoutingResult.Matched).adapter.parse(
            SmsParseInput(rawSmsId = "layout", sender = sender, body = body, receivedAt = Instant.parse("2026-12-06T09:00:00Z")),
        )
    }

    private fun success(body: String, sender: String): ParseResult.Success =
        parse(body, sender).let { assertTrue("$sender: $it", it is ParseResult.Success); it as ParseResult.Success }

    private val senders = listOf("Jazira Bank", "AlJazira")

    @Test
    fun transferBetweenYourAccounts_isAnIntraBankTransfer() = senders.forEach { sender ->
        val result = success("حوالة صادرة بين حساباتك\nمن: 3002\nمبلغ: SAR 6,000.00\nإلى: 3001\nفي: 15-07-2026 09:38", sender)
        assertEquals(MessageFamily.TRANSFER_OUT, result.event.messageFamily)
        assertEquals(Money.of("6000.00", Currency.SAR), result.event.amount)
        assertEquals(AccountReference(Bank.BANK_ALJAZIRA, "3002"), result.event.sourceAccountRef)
        assertEquals(AccountReference(Bank.BANK_ALJAZIRA, "3001"), result.event.destinationAccountRef)
        assertEquals(BankNetworkType.INTRA_BANK, result.event.bankNetworkType)
        assertEquals(LocalDateTime.parse("2026-07-15T09:38"), result.details.occurredAtLocal)
    }

    @Test
    fun creditPurchase_readsTheDueAmountWrittenUnderItsLabel() = senders.forEach { sender ->
        listOf(
            Triple("MEED SAQR 2115", "75.00", "2026-07-27 09:32" to "19369.57"),
            Triple("THE SMOKED RIBS OF THE TR", "542.00", "2026-08-28 14:50" to "19880.34"),
        ).forEach { (merchant, amount, rest) ->
            val (time, available) = rest
            val result = success(
                "شراء عبر نقاط البيع (Google Pay)\nبطاقة ائتمانية: 7271\nلدى: $merchant\nبمبلغ: SAR $amount\nفي: $time\n" +
                    "الرصيد المتاح: SAR $available\nإجمالي المبلغ المستحق:\n0 SAR",
                sender,
            )
            assertEquals(MessageFamily.PURCHASE, result.event.messageFamily)
            assertEquals(Money.of(amount, Currency.SAR), result.event.amount)
            assertEquals(merchant, result.event.merchant)
            assertEquals("7271", result.event.cardRef?.last4)
            assertEquals(CardSmsChannel.CREDIT, result.details.cardSmsChannel)
            assertEquals(Money.of(available, Currency.SAR), result.details.availableBalance)
            assertEquals(Money.of("0", Currency.SAR), result.details.outstandingBalance)
            assertEquals(LocalDateTime.parse(time.replace(' ', 'T')), result.details.occurredAtLocal)
        }
    }

    @Test
    fun dueLabelFollowedByAnotherLabel_isStillUnread() {
        val result = parse(
            "شراء عبر نقاط البيع (Google Pay)\nبطاقة ائتمانية: 7271\nلدى: MEED SAQR 2115\nبمبلغ: SAR 75.00\nفي: 2026-07-27 09:32\n" +
                "إجمالي المبلغ المستحق:\nالرصيد المتاح: SAR 19369.57",
            "AlJazira",
        )
        assertTrue("a label under the due label is not its value: $result", result is ParseResult.ReviewRequired)
    }

    @Test
    fun localTransferNamingOnlyTheReceivingBank_staysInReviewWithItsFacts() = senders.forEach { sender ->
        val result = parse("حوالة صادرة محلية\nمن: 3003\nالبنك المستقبل: البنك العربي الوطني\nمبلغ: SAR 32,539.33\nفي: 03-08-2026 11:26", sender)
        // No receiving account or name in the message: the user decides whose money it was.
        assertTrue("$sender: $result", result is ParseResult.ReviewRequired)
        val draft = requireNotNull((result as ParseResult.ReviewRequired).draft)
        assertEquals(MessageFamily.TRANSFER_OUT, draft.messageFamily)
        assertEquals(Money.of("32539.33", Currency.SAR), draft.amount)
        assertEquals(AccountReference(Bank.BANK_ALJAZIRA, "3003"), draft.sourceAccountRef)
        assertNull(draft.destinationAccountRef)
        assertEquals(listOf("ENGINE_VALIDATION_ERROR"), result.findings.map { it.code }.filter { it.startsWith("ENGINE_") })
    }

    @Test
    fun refundToMadaCard_isAnIncomingRefund() = senders.forEach { sender ->
        val result = success("عملية استرجاع\nبطاقة مدى رقم: 8219\nحساب رقم: 3001\nبمبلغ: SAR 1.00\nلدى: HUNGERSTATION\nفي: 09-08-2026 10:02", sender)
        assertRefund(result, "1.00", LocalDateTime.parse("2026-08-09T10:02"))
    }

    /** The same refund in the wordings and layouts AlJazira uses for its other messages. */
    @Test
    fun refundVariants_allParse() {
        for (title in listOf("عملية استرجاع", "عملية استرداد", "استرجاع مبلغ", "استرداد مبلغ", "استرجاع مبلغ عملية شراء عبر نقاط البيع", "استرداد مبلغ عملية شراء عبر نقاط البيع"))
            for (card in listOf("بطاقة مدى رقم: 8219", "بطاقة (مدى):8219", "بطاقة مدى رقم:8219"))
                for (amount in listOf("بمبلغ: SAR 12.50", "بمبلغ: 12.50 SAR", "بمبلغ : SAR 12.50"))
                    for ((time, local) in listOf("09-08-2026 10:02" to "2026-08-09T10:02", "2026-08-09 10:02" to "2026-08-09T10:02")) {
                        val body = "$title\n$card\nحساب رقم: 3001\n$amount\nلدى: HUNGERSTATION\nفي: $time"
                        assertRefund(success(body, "Jazira Bank"), "12.50", LocalDateTime.parse(local))
                    }
    }

    private fun assertRefund(result: ParseResult.Success, amount: String, time: LocalDateTime) {
        assertEquals(MessageFamily.REFUND, result.event.messageFamily)
        assertEquals(Money.of(amount, Currency.SAR), result.event.amount)
        assertEquals("8219", result.event.cardRef?.last4)
        assertEquals(AccountReference(Bank.BANK_ALJAZIRA, "3001"), result.event.destinationAccountRef)
        assertNull(result.event.sourceAccountRef)
        assertEquals("HUNGERSTATION", result.event.merchant)
        assertEquals(CardSmsChannel.DEBIT, result.details.cardSmsChannel)
        assertEquals(time, result.details.occurredAtLocal)
    }

    @Test
    fun rejectedRefundAndRefundCode_areNotRefunds() {
        listOf(
            "عملية استرجاع مرفوضة\nبطاقة مدى رقم: 8219\nحساب رقم: 3001\nبمبلغ: SAR 1.00\nلدى: HUNGERSTATION\nفي: 09-08-2026 10:02",
            "رمز التحقق لعملية استرجاع: 482913\nبمبلغ: SAR 1.00\nلدى: HUNGERSTATION\nلا تشارك الرمز",
        ).forEach { body ->
            val result = parse(body, "Jazira Bank")
            assertFalse("never posted: $result", result is ParseResult.Success)
        }
    }

    @Test
    fun cashbackWording_isNotARefund() {
        val result = parse("استرجاع نقدي\nبطاقة ائتمانية: 7271\nبمبلغ: SAR 15.00\nفي: 09-08-2026 10:02", "Jazira Bank")
        assertFalse("cashback is not a refund: $result", result is ParseResult.Success && result.event.messageFamily == MessageFamily.REFUND)
    }

    @Test
    fun madaPurchaseWithAccountLine_readsTheAccount() {
        val result = success("شراء عبر نقاط البيع\nبطاقة مدى رقم: 8219\nحساب رقم: 3001\nلدى: HUNGERSTATION\nبمبلغ: SAR 20.00\nفي: 09-08-2026 10:02", "Jazira Bank")
        assertEquals(MessageFamily.PURCHASE, result.event.messageFamily)
        assertEquals(Money.of("20.00", Currency.SAR), result.event.amount)
        assertEquals("8219", result.event.cardRef?.last4)
        assertEquals(AccountReference(Bank.BANK_ALJAZIRA, "3001"), result.event.sourceAccountRef)
    }

    @Test
    fun oneLineWalletPurchase_readsEveryRole() = senders.forEach { sender ->
        val result = success(
            "Online Purchase (Samsung Pay) credit card: 3478 at: ananinja.com of: 87.65 SAR on: 2026-08-16 21:46 " +
                "Available Balance is 11445.02 SAR Due Amount: 7039.74 SAR",
            sender,
        )
        assertWalletPurchase(result, "ananinja.com", "87.65")
        assertEquals(Money.of("11445.02", Currency.SAR), result.details.availableBalance)
        assertEquals(Money.of("7039.74", Currency.SAR), result.details.outstandingBalance)
        assertEquals(LocalDateTime.parse("2026-08-16T21:46"), result.details.occurredAtLocal)
    }

    /** Every wallet name, bare or in brackets, with each colon spacing AlJazira writes, on one line or several. */
    @Test
    fun walletPurchaseVariants_allParse() {
        for (kind in listOf("Online", "Internet"))
            for (wallet in listOf("", " Apple Pay", " (Apple Pay)", " Samsung Pay", " (Samsung Pay)", " (Google Pay)", " Google Pay", " (mada Pay)"))
                for (colon in listOf(": ", " : ", " :"))
                    for (separator in listOf(" ", "\n")) {
                        val body = listOf("$kind Purchase$wallet credit card${colon}3478", "at${colon}ananinja.com", "of${colon}87.65 SAR",
                            "on${colon}2026-08-16 21:46", "Available Balance is 11445.02 SAR", "Due Amount: 7039.74 SAR").joinToString(separator)
                        assertWalletPurchase(success(body, "Jazira Bank"), "ananinja.com", "87.65")
                    }
    }

    @Test
    fun walletPurchase_merchantNamedWithOfOrOn_staysWhole() {
        for (merchant in listOf("HOUSE OF DONUTS", "CARRY ON CAFE"))
            for (separator in listOf(" ", "\n")) {
                val body = listOf("Online Purchase (Google Pay) credit card: 3478", "at: $merchant", "of: 87.65 SAR", "on: 2026-08-16 21:46",
                    "Available Balance is 11445.02 SAR", "Due Amount: 7039.74 SAR").joinToString(separator)
                assertWalletPurchase(success(body, "Jazira Bank"), merchant, "87.65")
            }
    }

    @Test
    fun creditCardRefundTitle_withEitherWord() = listOf("استرجاع", "استرداد").forEach { word ->
        val result = success("بطاقة ائتمانية: $word مبلغ\nبطاقة: Credit\nرقم: 7271\nمن: TEST_SHOP\nمبلغ: 6.51 SAR\nرصيد: 11303.00 SAR\n" +
            "في: 18:23 17-08-2026\nإجمالي المبلغ المستحق:7683.86 SAR", "Jazira Bank")
        assertEquals(MessageFamily.REFUND, result.event.messageFamily)
        assertEquals(Money.of("6.51", Currency.SAR), result.event.amount)
        assertEquals("7271", result.event.cardRef?.last4)
    }

    private fun assertWalletPurchase(result: ParseResult.Success, merchant: String, amount: String) {
        assertEquals(MessageFamily.PURCHASE, result.event.messageFamily)
        assertEquals(Money.of(amount, Currency.SAR), result.event.amount)
        assertEquals(merchant, result.event.merchant)
        assertEquals("3478", result.event.cardRef?.last4)
        assertEquals(CardSmsChannel.CREDIT, result.details.cardSmsChannel)
    }

    @Test
    fun aliasTransferWithoutName_staysInReviewWithItsFacts() = senders.forEach { sender ->
        // Placeholder alias with the real shape: a phone alias is a full number, never shortened to four digits.
        val result = parse(
            "عملية حوالة مالية صادرة مقبولة\nخصمت من حساب: 3001\nالى:\nمبلغ العملية: SAR 500.00\nالمعرف البديل \\الايبان : 966500000001\n" +
                "[البنك الأهلي السعودي]\nفي: 11-07-2026 17:37\nرقم المعاملة: 2BTMS11737234336",
            sender,
        )
        assertAliasTransferInReview(result, "500.00")
    }

    /** Recipient name present or not, a phone or IBAN alias, either currency position: the bank line under the alias binds. */
    @Test
    fun aliasTransferVariants() {
        for (to in listOf("الى:", "إلى:", "الى: TEST BENEFICIARY"))
            for (alias in listOf("966500000001", "0500000001", "SA0000000000000000000001", "****1234", "1234"))
                for (amount in listOf("SAR 500.00", "500.00 SAR")) {
                    val body = "عملية حوالة مالية صادرة مقبولة\nخصمت من حساب: 3001\n$to\nمبلغ العملية: $amount\n" +
                        "المعرف البديل \\الايبان : $alias\n[البنك الأهلي السعودي]\nفي: 11-07-2026 17:37\nرقم المعاملة: 2BTMS11737234336"
                    val result = parse(body, "Jazira Bank")
                    if (to.endsWith(":")) assertAliasTransferInReview(result, "500.00")
                    else {
                        assertTrue("$body: $result", result is ParseResult.Success)
                        result as ParseResult.Success
                        assertEquals(MessageFamily.TRANSFER_OUT, result.event.messageFamily)
                        assertEquals(Money.of("500.00", Currency.SAR), result.event.amount)
                        assertEquals(AccountReference(Bank.BANK_ALJAZIRA, "3001"), result.event.sourceAccountRef)
                        assertEquals("TEST BENEFICIARY", result.event.counterparty)
                        assertEquals(BankNetworkType.INTER_BANK, result.event.bankNetworkType)
                    }
                }
    }

    private fun assertAliasTransferInReview(result: ParseResult, amount: String) {
        // No recipient name and a full alias: the user decides whose account it is (owner, 2026-12-06).
        assertTrue("$result", result is ParseResult.ReviewRequired)
        result as ParseResult.ReviewRequired
        val draft = requireNotNull(result.draft)
        assertEquals(MessageFamily.TRANSFER_OUT, draft.messageFamily)
        assertEquals(Money.of(amount, Currency.SAR), draft.amount)
        assertEquals(AccountReference(Bank.BANK_ALJAZIRA, "3001"), draft.sourceAccountRef)
        assertEquals(BankNetworkType.INTER_BANK, draft.bankNetworkType)
        assertEquals(listOf("ENGINE_VALIDATION_ERROR"), result.findings.map { it.code }.filter { it.startsWith("ENGINE_") })
    }

    @Test
    fun bankBracketNotUnderTheRecipient_staysUnbound() {
        val result = parse(
            "عملية حوالة مالية صادرة مقبولة\nخصمت من حساب: 3001\nالى:\nمبلغ العملية: SAR 500.00\n[البنك الأهلي السعودي]\n" +
                "المعرف البديل \\الايبان : 966500000001\nفي: 11-07-2026 17:37",
            "Jazira Bank",
        )
        assertTrue("$result", result is ParseResult.ReviewRequired)
        assertNotEquals(BankNetworkType.INTER_BANK, requireNotNull((result as ParseResult.ReviewRequired).draft).bankNetworkType)
    }

    /** AlJazira's credit-card top-up of a Barq wallet as the owner received it (Dec 2026): wording, spelling and spacing kept; card, amount and time invented. */
    private val visaBalanceTransfer = "تحويل رصيد فيزا\nبطاقة إئتمانية: 4821\nمن: barq\nبمبلغ: 180.00 SAR \nفي: 21:40 03-12-2026"

    @Test
    fun visaBalanceTransfer_isACreditCardPaymentToTheNamedWallet() = senders.forEach { sender ->
        val result = success(visaBalanceTransfer, sender)
        assertEquals(MessageFamily.PURCHASE, result.event.messageFamily)
        assertEquals(Money.of("180.00", Currency.SAR), result.event.amount)
        assertEquals("4821", result.event.cardRef?.last4)
        assertEquals("barq", result.event.merchant)
        assertNull(result.event.sourceAccountRef)
        assertEquals(LocalDateTime.parse("2026-12-03T21:40"), result.details.occurredAtLocal)
    }

    @Test
    fun visaBalanceTransfer_withHamzaOrPlainSpelling_readsTheSame() = senders.forEach { sender ->
        val plain = success(visaBalanceTransfer.replace("إئتمانية", "ائتمانية"), sender)
        assertEquals("4821", plain.event.cardRef?.last4)
        assertEquals("barq", plain.event.merchant)
    }

    @Test
    fun visaBalanceTransfer_withAnotherTransferCue_isNotPosted() = senders.forEach { sender ->
        val result = parse(visaBalanceTransfer + "\nحوالة صادرة", sender)
        assertFalse("a second transfer cue still conflicts: $result", result is ParseResult.Success)
    }

    @Test
    fun purchaseWithAFromLine_keepsItsMerchant_fromIsAPayeeOnlyUnderTheTopUpTitle() = senders.forEach { sender ->
        val result = success("شراء عبر الانترنت\nبطاقة ائتمانية: 4821\nبمبلغ: 40.00 SAR\nلدى: TEST SHOP\nمن خلال: Apple Pay\nفي: 10:00 01-12-2026", sender)
        assertEquals("TEST SHOP", result.event.merchant)
    }
}
