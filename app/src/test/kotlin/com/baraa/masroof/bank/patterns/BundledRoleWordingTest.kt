package com.baraa.masroof.bank.patterns

import com.baraa.masroof.testsupport.TestSmsBodies.BARQ_MARKETPLACE_PURCHASE
import com.baraa.masroof.testsupport.TestSmsBodies.VOUCHER_CODE
import com.baraa.masroof.testsupport.bundledPatterns
import com.baraa.masroof.engine.bank.Interpretation
import com.baraa.masroof.engine.bank.MessageFamily
import com.baraa.masroof.engine.bank.MessageInput
import com.baraa.masroof.engine.bank.MoneyDirection
import com.baraa.masroof.engine.bank.ParseStatus
import com.baraa.masroof.engine.bank.patterns.FieldKind
import com.baraa.masroof.engine.bank.patterns.FieldSlot
import com.baraa.masroof.engine.bank.patterns.PatternFactContract
import com.baraa.masroof.engine.bank.patterns.PatternFactInterpreter
import com.baraa.masroof.engine.bank.patterns.PatternPart
import com.baraa.masroof.engine.bank.patterns.SavedMessagePattern
import com.baraa.masroof.engine.bank.patterns.StaticText
import com.baraa.masroof.finance.value.BankId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

/** Bundled role wording; fictional values in production layouts. */
class BundledRoleWordingTest {
    @Test fun barqAccountLinesAreAccountsNotParties() {
        val incoming = parse("BANK_BARQ", "barq", "Credit transfer Local\nAmount: 43.25 SAR\nFrom: Test Sender\nFrom a/c: **8765\nBank: NCBKSARI\n2026-10-20 12:30")
        assertEquals(MessageFamily.TRANSFER_IN, incoming.facts.family)
        assertEquals("Test Sender", incoming.facts.counterparty)
        assertEquals("8765", incoming.facts.sourceAccount?.maskedNumber)
        assertFalse(incoming.diagnostics.any { it.code == "CONFLICTING_counterparty" })
        val outgoing = parse("BANK_BARQ", "barq", "Debit Transfer Internal\nAmount: 43.25 SAR\nTo: Test Receiver\nTo A/C:**8765\n2026-10-20 12:30")
        assertEquals(MessageFamily.TRANSFER_OUT, outgoing.facts.family)
        assertEquals("Test Receiver", outgoing.facts.counterparty)
        assertEquals("8765", outgoing.facts.destinationAccount?.maskedNumber)
        assertFalse(outgoing.diagnostics.any { it.code == "CONFLICTING_counterparty" })
    }

    @Test fun snbCompactRecipientLineIsTheDestinationAccount() {
        val result = parse("BANK_SNB", "SNB-AlAhli", "حوالة صادرة داخلية ب43.25 SAR\nل8765* مستفيد تجريبي\n2026-10-20 12:30")
        assertEquals(MessageFamily.TRANSFER_OUT, result.facts.family)
        assertEquals("8765", result.facts.destinationAccount?.maskedNumber)
        val merchant = parse("BANK_SNB", "SNB-AlAhli", "حوالة صادرة داخلية ب43.25 SAR\nلدى متجر 8765\n2026-10-20 12:30")
        assertNull(merchant.facts.destinationAccount)
    }

    @Test fun aljaziraPurchaseReversalIsARefundAndAPurchaseStaysAPurchase() {
        val reversal = parse("BANK_ALJAZIRA", "AlJazira", "عكس عملية شراء عبر الانترنت\nبطاقة ائتمانية : 7271\nبمبلغ: SAR 30.94\nلدى :UBER\nفي: 2026-11-15 11:24\nالرصيد المتاح : SAR 4686.89\nإجمالي المستحق: SAR 11567.98")
        assertEquals(MessageFamily.REFUND, reversal.facts.family)
        assertEquals(0, java.math.BigDecimal("30.94").compareTo(reversal.facts.amount?.amount))
        assertEquals(com.baraa.masroof.finance.value.Currency.SAR, reversal.facts.amount?.currency)
        assertEquals("7271", reversal.facts.card?.last4)
        val purchase = parse("BANK_ALJAZIRA", "AlJazira", "شراء عبر الانترنت\nبطاقة ائتمانية : 7271\nبمبلغ: SAR 30.94\nلدى :UBER\nفي: 2026-11-15 11:24\nالرصيد المتاح : SAR 4686.89")
        assertEquals(MessageFamily.PURCHASE, purchase.facts.family)
    }

    /** The marketplace purchase is the one message whose «رمز التفعيل» is what he bought, not a sign-in code. */
    @Test fun onlyBarqsOwnMarketplaceLayoutMayCarryAnActivationCode() {
        for (body in listOf(BARQ_MARKETPLACE_PURCHASE, BARQ_MARKETPLACE_PURCHASE.replace(Regex(" +\n"), "\n"))) {
            val voucher = parse("BANK_BARQ", "barq app", body)
            assertEquals(MessageFamily.PURCHASE, voucher.facts.family)
            assertEquals("SAMPLE GAMES", voucher.facts.merchant)
            assertEquals(sar("34.5"), voucher.facts.amount)
            assertEquals(java.time.LocalDateTime.parse("2026-10-08T17:13:00"), voucher.facts.occurredAtLocal)
            assertNull(voucher.facts.transactionReference)
            val code = body.indexOf(VOUCHER_CODE)
            assertFalse("the code is never evidence", voucher.evidence.any { it.start < code + VOUCHER_CODE.length && it.end > code })
            // Barq's wallet pays it, so it waits for that account instead of posting without one.
            assertEquals(ParseStatus.REVIEW_REQUIRED, voucher.status)
        }
        val codes = mapOf(
            "another bank" to ("BANK_ALJAZIRA" to BARQ_MARKETPLACE_PURCHASE),
            "a short code" to ("BANK_BARQ" to BARQ_MARKETPLACE_PURCHASE.replace(VOUCHER_CODE, "482913")),
            "no serial" to ("BANK_BARQ" to BARQ_MARKETPLACE_PURCHASE.replace(Regex("Serial.*\n"), "")),
            "an extra line" to ("BANK_BARQ" to BARQ_MARKETPLACE_PURCHASE + "\nلا تشارك الرمز"),
            "another code word" to ("BANK_BARQ" to BARQ_MARKETPLACE_PURCHASE.replace("SAMPLE GAMES", "SAMPLE OTP")),
            "the phrase twice" to ("BANK_BARQ" to BARQ_MARKETPLACE_PURCHASE.replace("SAMPLE GAMES", "رمز التفعيل")),
            "a plain code" to ("BANK_BARQ" to "عملية شراء\nبمبلغ: 34.5\nرمز التفعيل: 482913"),
        )
        codes.forEach { (name, message) ->
            assertEquals(name, MessageFamily.OTP, parse(message.first, "barq app", message.second).facts.family)
        }
    }

    /** Two AlJazira refund layouts only his taught patterns read before; a phone that keeps those still reads each once. */
    @Test fun aljaziraOneLineRefundAndPointsCashbackAreRefundsWithAndWithoutTheTaughtPatterns() {
        fun slot(field: String, kind: FieldKind, ignored: Boolean = false) = FieldSlot(field, kind, if (kind == FieldKind.DIGITS) 4 else 0, ignored)
        fun taught(id: String, vararg parts: PatternPart) = SavedMessagePattern(id, "BANK_ALJAZIRA", "AlJazira", "REFUND", parts = parts.toList(),
            factContract = PatternFactContract(MessageFamily.REFUND, MoneyDirection.INCOMING, cardBank = BankId("BANK_ALJAZIRA"), version = 2))
        val taught = listOf(
            taught("mine-line", StaticText("Credit Card: Refund Card: Credit Number: "), slot("card", FieldKind.DIGITS), StaticText(" From: "),
                slot("merchant", FieldKind.TEXT), StaticText(" Amount: "), slot("amount", FieldKind.MONEY), StaticText(" Balance: "),
                slot("balance", FieldKind.MONEY, ignored = true), StaticText(" Date: "), slot("occurred_at", FieldKind.DATE_YMD),
                StaticText(" Due Amount: "), slot("due", FieldKind.MONEY, ignored = true), StaticText("")),
            taught("mine-points", StaticText("بطاقة إئتمانية: استرجاع نقدي لنقاط المكافأت\nبطاقة: بطاقة إئتمانية\nرقم: "),
                slot("card", FieldKind.DIGITS), StaticText("\nمبلغ: "), slot("amount", FieldKind.MONEY), StaticText("\nرصيد: "),
                slot("balance", FieldKind.MONEY, ignored = true), StaticText("\nفي: "), slot("occurred_at", FieldKind.TIME_DMY_LONG), StaticText("")))
        val line = "Credit Card: Refund Card: Credit Number: 1111 From: House of Donuts Amount: 75.65 SAR Balance: 17230.68 SAR " +
            "Date: 2026-08-05 17:41 Due Amount: 2694.32 SAR"
        val points = "بطاقة إئتمانية: استرجاع نقدي لنقاط المكافأت\nبطاقة: بطاقة إئتمانية\nرقم: 1111\nمبلغ: 900.00SAR\nرصيد: 9272.64SAR\nفي: 15:43 16-07-2026"
        for (extra in listOf(emptyList(), taught)) for ((body, merchant, amount, balance, time) in listOf(
            listOf(line, "House of Donuts", "75.65", "17230.68", "2026-08-05T17:41"),
            listOf(points, null, "900.00", "9272.64", "2026-07-16T15:43"),
        )) {
            val refund = parse("BANK_ALJAZIRA", "AlJazira", requireNotNull(body), extra)
            assertEquals("${refund.diagnostics}", ParseStatus.SUCCESS, refund.status)
            assertEquals(MessageFamily.REFUND, refund.facts.family)
            assertEquals("1111", refund.facts.card?.last4)
            assertEquals(merchant, refund.facts.merchant)
            assertEquals(sar(requireNotNull(amount)), refund.facts.amount)
            assertEquals(sar(requireNotNull(balance)), refund.facts.availableBalance)
            assertEquals(java.time.LocalDateTime.parse(time), refund.facts.occurredAtLocal)
        }
    }

    private fun sar(amount: String) = com.baraa.masroof.finance.value.Money.of(amount, com.baraa.masroof.finance.value.Currency.SAR)

    private fun parse(bank: String, sender: String, body: String, taught: List<SavedMessagePattern> = emptyList()): Interpretation {
        val config = bundledPatterns(bank).let { it.copy(banks = it.banks.map { own -> own.copy(patterns = own.patterns + taught) }) }
        return PatternFactInterpreter(config).interpretRouted(
            MessageInput("wording", sender, body, Instant.parse("2026-10-20T12:00:00Z"), true), BankId(bank))
    }
}
