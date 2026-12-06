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
}
