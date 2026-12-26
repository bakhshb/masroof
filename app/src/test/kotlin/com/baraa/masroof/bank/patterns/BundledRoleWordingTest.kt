package com.baraa.masroof.bank.patterns

import com.baraa.masroof.testsupport.TestSmsBodies.BARQ_MARKETPLACE_PURCHASE
import com.baraa.masroof.testsupport.TestSmsBodies.VOUCHER_CODE
import com.baraa.masroof.testsupport.bundledPatterns
import com.baraa.masroof.engine.bank.Interpretation
import com.baraa.masroof.engine.bank.MessageFamily
import com.baraa.masroof.engine.bank.MessageInput
import com.baraa.masroof.engine.bank.ParseStatus
import com.baraa.masroof.engine.bank.patterns.PatternFactInterpreter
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
            assertEquals(com.baraa.masroof.finance.value.Money.of("34.5", com.baraa.masroof.finance.value.Currency.SAR), voucher.facts.amount)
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

    private fun parse(bank: String, sender: String, body: String): Interpretation {
        val config = bundledPatterns(bank)
        return PatternFactInterpreter(config).interpretRouted(
            MessageInput("wording", sender, body, Instant.parse("2026-10-20T12:00:00Z"), true), BankId(bank))
    }
}
