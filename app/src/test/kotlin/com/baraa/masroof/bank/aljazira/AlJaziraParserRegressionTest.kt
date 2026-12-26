package com.baraa.masroof.bank.aljazira

import com.baraa.masroof.testsupport.aljaziraSenderDetector
import com.baraa.masroof.testsupport.EngineFixtureParser
import com.baraa.masroof.testsupport.engineFixtureAdapter

import com.baraa.masroof.bank.BankRoutingResult
import com.baraa.masroof.bank.BankSmsRegistry
import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.domain.model.AccountReference
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.BankNetworkType
import com.baraa.masroof.domain.model.Confidence
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.MoneyDirection
import com.baraa.masroof.domain.model.ParseStatus
import com.baraa.masroof.parsing.model.AmountCandidate
import com.baraa.masroof.parsing.model.AmountSourceKind
import com.baraa.masroof.parsing.model.BankDetectionResult
import com.baraa.masroof.parsing.model.ParseResult
import com.baraa.masroof.parsing.model.ParsedEventDraft
import com.baraa.masroof.parsing.model.SmsParseInput
import com.baraa.masroof.parsing.validator.DefaultParsedEventValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * Mandatory P4 regression coverage beyond the parameterized fixture corpus.
 */
class AlJaziraParserRegressionTest {
    private val pipeline = EngineFixtureParser()
    private val validator = DefaultParsedEventValidator()
    private val detector = aljaziraSenderDetector()
    private val registry = BankSmsRegistry(listOf(engineFixtureAdapter()))

    @Test
    fun transferOutInter_d360BeneficiaryBank_acceptedShape() {
        val result = parse(
            """
            عملية حوالة مالية صادرة مقبولة
            خصمت من حساب: 3401
            الى: سامي ف. خالد نو
            مبلغ العملية: 110.00 SAR
            المعرف البديل \الايبان : 2835
            [بنك دال ثلاثمائة وستون]
            في: 2026-08-14 18:56
            رقم المعاملة: 2BTMS10926385174
            """.trimIndent(),
        ) as ParseResult.Success
        assertEquals(MessageFamily.TRANSFER_OUT, result.event.messageFamily)
        assertEquals("3401", result.event.sourceAccountRef?.maskedNumber)
        assertEquals(Bank.BANK_ALJAZIRA, result.event.sourceAccountRef?.bank)
        assertEquals("2835", result.event.destinationAccountRef?.maskedNumber)
        assertEquals(Bank.fromId("BANK_D360"), result.event.destinationAccountRef?.bank)
        assertEquals(Money.of("110.00", Currency.SAR), result.event.amount)
        assertEquals("سامي ف. خالد نو", result.event.counterparty)
        assertEquals("2BTMS10926385174", result.details.transactionReference)
        assertEquals(BankNetworkType.INTER_BANK, result.event.bankNetworkType)
    }

    @Test
    fun transferInInter_externalSourceUnknown_destinationAlJazira() {
        val result = parse(
            """
            حوالة واردة: محلية
            عبر: بنك الرياض
            مبلغ: SAR 110.00
            إلى: 3401
            اسم المرسل: TEST_COMPANY
            رقم حساب المرسل: 8888
            البنك المرسل: بنك الرياض
            في: 2026-08-03 09:27
            """.trimIndent(),
        ) as ParseResult.Success
        assertEquals(BankNetworkType.INTER_BANK, result.event.bankNetworkType)
        assertEquals("8888", result.event.sourceAccountRef?.maskedNumber)
        assertEquals(Bank.fromId("BANK_RIYAD"), result.event.sourceAccountRef?.bank)
        assertEquals("3401", result.event.destinationAccountRef?.maskedNumber)
        assertEquals(Bank.BANK_ALJAZIRA, result.event.destinationAccountRef?.bank)
    }

    @Test
    fun transferInInter_withoutSenderAccountLine_hasNoSourceAccount() {
        // Same body as fixture transfer_in_inter_ar_001: no bank-only phantom source reference.
        val result = parse(
            """
            حوالة واردة: محلية
            عبر: بنك الرياض
            مبلغ: SAR 4,218.93
            إلى: 3401
            اسم المرسل: TEST_COMPANY
            البنك المرسل: بنك الرياض
            في: 2026-08-03 09:27
            """.trimIndent(),
        ) as ParseResult.Success
        assertEquals(BankNetworkType.INTER_BANK, result.event.bankNetworkType)
        assertNull(result.event.sourceAccountRef)
    }

    @Test
    fun internalAtmWithdrawal_hisabRaqam_extractsSourceAccount() {
        val result = parse(
            """
            سحب نقدي داخلي صراف الي
            بطاقة 8405:مدى
            حساب رقم: 3401
            بمبلغ: SAR 2,300.00
            مكان السحب: أبــها - 7318
            في: 2026-08-02 17:56
            """.trimIndent(),
        ) as ParseResult.Success
        assertEquals(MessageFamily.WITHDRAWAL, result.event.messageFamily)
        assertEquals(Bank.BANK_ALJAZIRA, result.event.sourceAccountRef?.bank)
        assertEquals("3401", result.event.sourceAccountRef?.maskedNumber)
        assertEquals("8405", result.event.cardRef?.last4)
        assertEquals(Money.of("2300.00", Currency.SAR), result.event.amount)
    }

    @Test
    fun creditCardPurchase_isPurchaseNotCardPayment() {
        val result = parse(
            """
            شراء عبر نقاط البيع (Samsung Pay)
            بطاقة ائتمانية: 7384
            لدى: TEST_SHOP_C
            بمبلغ: 163.47 SAR
            في: 09:23 30-07-2026
            """.trimIndent(),
        ) as ParseResult.Success
        assertEquals(MessageFamily.PURCHASE, result.event.messageFamily)
        assertTrue(result.event.messageFamily != MessageFamily.CARD_PAYMENT)
    }

    @Test
    fun localTransferVerificationCode_isNonFinancialWithoutAmount() {
        val result = parse(
            """
            رمز التحقق: 5274
            السبب: تحويل محلي - تطبيق الجوال
            المبلغ: 640
            التاريخ: 14:46 08-08-2026
            """.trimIndent(),
        )
        assertTrue(result is ParseResult.NonFinancial)
        val nf = result as ParseResult.NonFinancial
        assertEquals(MessageFamily.OTP, nf.event.messageFamily)
        assertEquals(ParseStatus.NON_FINANCIAL, nf.event.parseStatus)
        assertNull(nf.event.amount)
    }

    @Test
    fun coincidentalAmountEqualToLast4_isNotUniversallyRejected() {
        val money = Money.of("3401.00", Currency.SAR)
        val selected = AmountCandidate(money, "مبلغ", AmountSourceKind.TRANSACTION_AMOUNT)
        val draft = ParsedEventDraft(
            rawSmsId = "coin-1",
            bank = Bank.BANK_ALJAZIRA,
            messageFamily = MessageFamily.TRANSFER_OUT,
            direction = MoneyDirection.OUTGOING,
            amount = money,
            sourceAccountRef = AccountReference(Bank.BANK_ALJAZIRA, "3401"),
            confidence = Confidence(0.9),
            parseStatus = ParseStatus.SUCCESS,
            amountCandidates = listOf(selected),
            selectedAmount = selected,
        )
        val validation = validator.validate(draft)
        assertTrue(validation.isAcceptableForAutomaticUse)
    }

    @Test
    fun exactAlJaziraSender_isDetected() {
        val result = detector.detect("AlJazira", "body")
        assertTrue(result is BankDetectionResult.Detected)
        assertEquals(Bank.BANK_ALJAZIRA, (result as BankDetectionResult.Detected).bank)
    }

    @Test
    fun transferInInter_newAcceptedFormat_depositedToAccountAndValueLabel() {
        val result = parse(
            """
            عملية حوالة مالية واردة
            أودعت إلى حساب: 3401
            القيمة: 1,050.00 SAR
            من: هدى ط. سالم
            [بنك الرياض]
            خصمت من حساب : 9723
            في: 21:36 30-07-2026
            رقم المعاملة: 2BTMS13058274196
            """.trimIndent(),
        ) as ParseResult.Success
        assertEquals(MessageFamily.TRANSFER_IN, result.event.messageFamily)
        assertEquals(Money.of("1050.00", Currency.SAR), result.event.amount)
        assertEquals("3401", result.event.destinationAccountRef?.maskedNumber)
        assertEquals(Bank.BANK_ALJAZIRA, result.event.destinationAccountRef?.bank)
        assertNull(result.event.sourceAccountRef)
        assertEquals("هدى ط. سالم", result.event.counterparty)
        assertEquals(BankNetworkType.INTER_BANK, result.event.bankNetworkType)
        assertEquals(ParseStatus.SUCCESS, result.event.parseStatus)
    }

    @Test
    fun activationCode_isNonFinancialWithoutAmount() {
        val result = parse(
            "رمز التفعيل : 9416 لإضافة المستفيد (عبر التطبيق) : (سامي فهد بن خالد نور)",
        )
        assertTrue(result is ParseResult.NonFinancial)
        val nf = result as ParseResult.NonFinancial
        assertEquals(MessageFamily.OTP, nf.event.messageFamily)
        assertEquals(ParseStatus.NON_FINANCIAL, nf.event.parseStatus)
        assertNull(nf.event.amount)
    }

    @Test
    fun onlinePurchaseUsdAmount_isParsed() {
        val result = parse(
            """
            شراء عبر الانترنت
            بطاقة ائتمانية: 7384
            لدى: CURSOR, AI POWERED IDE
            بمبلغ: USD 24.00
            في: 2026-08-06 20:37
            الدولة: USA
            رسوم العمليات الدولية: 2.07
            سعر الصرف: 3.761428
            الرصيد المتاح: SAR 16327.55
            إجمالي المبلغ المستحق: SAR 2583.74
            """.trimIndent(),
        ) as ParseResult.Success
        assertEquals(MessageFamily.PURCHASE, result.event.messageFamily)
        assertEquals(Money.of("24.00", Currency.USD), result.event.amount)
        assertEquals("CURSOR, AI POWERED IDE", result.event.merchant)
    }

    @Test
    fun englishRefund_midLineAmount_isParsed() {
        val result = parse(
            """
            Credit Card: Refund
            Card: Credit Number: 8516
            From: Tamara
            Amount: 71.95 SAR
            Balance: 16391.44 SAR
            Date: 2026-08-05 17:56
            Due Amount: 2583.74 SAR
            """.trimIndent(),
        ) as ParseResult.Success
        assertEquals(MessageFamily.REFUND, result.event.messageFamily)
        assertEquals(Money.of("71.95", Currency.SAR), result.event.amount)
        assertEquals("Tamara", result.event.merchant)
    }

    @Test
    fun creditCardStatementNotice_isNonFinancialWithoutAmount() {
        val result = parse(
            """
            بطاقة إئتمانية: إصدار كشف حساب
            بطاقة: 7384 بطاقة إئتمانية
            إجمالي المبلغ المستحق: SAR 0.00
            تاريخ الاستحقاق: 08/09/2026
            """.trimIndent(),
        )
        assertTrue(result is ParseResult.NonFinancial)
        val nf = result as ParseResult.NonFinancial
        assertEquals(MessageFamily.NON_FINANCIAL, nf.event.messageFamily)
        assertNull(nf.event.amount)
    }

    @Test
    fun beneficiaryStatusNotice_isNonFinancialWithoutAmount() {
        val result = parse(
            """
            اسم المستفيد : سامي ف بن
            الاسم المختصر : ادخاري D360
            حالة: غير نشط
            حساب: SA5736000071928453762835
            بنك: D360 بنك
            في : 14:19 2026-07-29
            """.trimIndent(),
        )
        assertTrue(result is ParseResult.NonFinancial)
        val nf = result as ParseResult.NonFinancial
        assertEquals(MessageFamily.NON_FINANCIAL, nf.event.messageFamily)
        assertNull(nf.event.amount)
    }

    @Test
    fun mokafatyLoyaltyPoints_isNonFinancialWithoutAmount() {
        val result = parse(
            "إجمالي رصيد نقاطك في برنامج مكافآتي هو 9248.17 نقطة.",
        )
        assertTrue(result is ParseResult.NonFinancial)
        val nf = result as ParseResult.NonFinancial
        assertEquals(MessageFamily.NON_FINANCIAL, nf.event.messageFamily)
        assertEquals(ParseStatus.NON_FINANCIAL, nf.event.parseStatus)
        assertNull(nf.event.amount)
    }

    @Test
    fun englishOnlinePurchaseOtp_isNonFinancialWithoutAmount() {
        val result = parse(
            """
            One Time Password for Online Purchase
            Code: 7364
            For: SAUDI ELECTRICITY COMPANY
            Amount: SAR 392.7
            Date: 2026-08-12 08:04
            """.trimIndent(),
        )
        assertTrue(result is ParseResult.NonFinancial)
        val nf = result as ParseResult.NonFinancial
        assertEquals(MessageFamily.OTP, nf.event.messageFamily)
        assertEquals(ParseStatus.NON_FINANCIAL, nf.event.parseStatus)
        assertNull(nf.event.amount)
    }

    @Test
    fun arabicOneTimePassword_cardReveal_isNonFinancialWithoutAmount() {
        val result = parse(
            """
            كلمة مرور صالحة لمرة واحدة
            رمز التفعيل: 6183
            السبب: إظهار بيانات البطاقة
            التاريخ: 10:10 09-08-2026
            """.trimIndent(),
        )
        assertTrue(result is ParseResult.NonFinancial)
        val nf = result as ParseResult.NonFinancial
        assertEquals(MessageFamily.OTP, nf.event.messageFamily)
        assertEquals(ParseStatus.NON_FINANCIAL, nf.event.parseStatus)
        assertNull(nf.event.amount)
    }

    @Test
    fun arabicOneTimePassword_onlinePurchaseZeroAmount_isNonFinancialWithoutAmount() {
        val result = parse(
            """
            كلمة مرور صالحة لمرة واحدة للشراء عبر الإنترنت
            كلمة المرور: 8352
            لدى: Hungerstation
            مبلغ: SAR 0.0
            في: 10:16 09-08-2026
            """.trimIndent(),
        )
        assertTrue(result is ParseResult.NonFinancial)
        val nf = result as ParseResult.NonFinancial
        assertEquals(MessageFamily.OTP, nf.event.messageFamily)
        assertEquals(ParseStatus.NON_FINANCIAL, nf.event.parseStatus)
        assertNull(nf.event.amount)
    }

    @Test
    fun saudiElectricityOnlinePurchase_stillParsesAsPurchase() {
        val result = parse(
            """
            شراء عبر الانترنت
            بطاقة ائتمانية: 7384
            بمبلغ :392.70 SAR
            لدى :SAUDI ELECTRICITY COMP
            في :08:04 12-08-2026
            الرصيد المتاح :SAR 13418.76
            إجمالي المبلغ المستحق:3648.29 SAR
            """.trimIndent(),
        ) as ParseResult.Success
        assertEquals(MessageFamily.PURCHASE, result.event.messageFamily)
        assertEquals(Money.of("392.70", Currency.SAR), result.event.amount)
        assertEquals("7384", result.event.cardRef?.last4)
        assertEquals("SAUDI ELECTRICITY COMP", result.event.merchant)
    }

    @Test
    fun nearMissSenders_areNotAlJazira() {
        listOf("JaziraNews", "OtherBank", "MyJaziraService", "jazira").forEach { sender ->
            val detection = detector.detect(sender, "شراء بمبلغ: 10.00 SAR")
            assertTrue("$sender should be Unknown", detection is BankDetectionResult.Unknown)
            val route = registry.route(sender, "شراء عبر الانترنت بمبلغ: 10.00 SAR")
            assertTrue("$sender must not route to AlJazira", route is BankRoutingResult.NotMatched)
        }
    }

    @Test
    fun plausibleNearMiss_isSuspectedNotParsed() {
        val detection = detector.detect("NotAlJazira", "شراء بمبلغ: 10.00 SAR")
        assertTrue(detection is BankDetectionResult.Suspected)
        val route = registry.route("AlJaziraX", "شراء عبر الانترنت بمبلغ: 10.00 SAR")
        assertTrue(route is BankRoutingResult.SuspectedBank)
    }

    @Test
    fun intraTransfer_bareDmyDateTime_extractsOccurredAt() {
        val result = parse(
            """
            حوالة واردة داخلية
            مبلغ: SAR 5,350.00
            إلى: 3402
            اسم المرسل: سامي نور
            رقم حساب المرسل: 3401
            البنك المرسل: بنك الجزيرة
            07:51 27-08-2026
            """.trimIndent(),
        ) as ParseResult.Success
        assertEquals(java.time.LocalDateTime.parse("2026-08-27T07:51"), result.details.occurredAtLocal)
    }

    @Test
    fun intraTransferOut_bareDmyDateTime_extractsOccurredAt() {
        val result = parse(
            """
            حوالة صادرة الى حسابك الجاري
            من: 3401
            مبلغ: SAR 5,350.00
            إلى: 3402
            07:51 27-08-2026
            """.trimIndent(),
        ) as ParseResult.Success
        assertEquals(java.time.LocalDateTime.parse("2026-08-27T07:51"), result.details.occurredAtLocal)
    }

    @Test
    fun typographyVariantLabels_doNotDegradeMerchantDisplayText() {
        val result = parse(
            """
            شـراء عبر الإنترنت
            بطاقة: 7384
            لـدي: مطعم الأصيل
            بِمبلغ: 46.85 SAR
            في: 14:47 03-08-2026
            """.trimIndent(),
        ) as ParseResult.Success
        assertEquals(MessageFamily.PURCHASE, result.event.messageFamily)
        assertEquals(Money.of("46.85", Currency.SAR), result.event.amount)
        assertEquals("مطعم الأصيل", result.event.merchant)
    }

    @Test
    fun unrecognizedSender_isNotRoutedToAlJazira() {
        val route = registry.route("OtherBank", "شراء عبر الانترنت بمبلغ: 10.00 SAR")
        assertTrue(route is BankRoutingResult.NotMatched)
        assertEquals(
            "sender_not_in_scope",
            (route as BankRoutingResult.NotMatched).reason,
        )
    }

    private fun parse(body: String): ParseResult =
        pipeline.parse(
            SmsParseInput(
                rawSmsId = "regression",
                sender = "AlJazira",
                body = body,
                receivedAt = Instant.parse("2026-08-10T00:00:00Z"),
            ),
        )
}
