package com.baraa.masroof.bank.aljazira

import com.baraa.masroof.bank.BankRoutingResult
import com.baraa.masroof.bank.BankSmsRegistry
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.parsing.model.ParseResult
import com.baraa.masroof.parsing.model.SmsParseInput
import com.baraa.masroof.testsupport.engineFixtureAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * AlJazira notices with no amount are read as non-financial and its code messages as codes, so a fresh
 * install does not fill the review list with them (owner, 2026-12-06). The same wording with an amount
 * stays reviewable, except the confirmation of a card payment, whose payment has its own message. Values are invented.
 */
class AlJaziraInformationalNoticeTest {
    private val registry = BankSmsRegistry(listOf(engineFixtureAdapter()))
    private val senders = listOf("AlJazira", "Jazira Bank")

    private fun parse(body: String, sender: String): ParseResult {
        val route = registry.route(sender, body)
        assertTrue("$sender routes to AlJazira: $route", route is BankRoutingResult.Matched)
        return (route as BankRoutingResult.Matched).adapter.parse(
            SmsParseInput(rawSmsId = "notice", sender = sender, body = body, receivedAt = Instant.parse("2026-12-06T09:00:00Z")),
        )
    }

    private fun assertFamily(family: MessageFamily, body: String) = senders.forEach { sender ->
        val result = parse(body, sender)
        assertTrue("$sender: $body -> $result", result is ParseResult.NonFinancial)
        assertEquals(body, family, (result as ParseResult.NonFinancial).event.messageFamily)
    }

    private fun assertReviewable(body: String) = senders.forEach { sender ->
        val result = parse(body, sender)
        assertTrue("$sender: $body -> $result", result is ParseResult.ReviewRequired)
    }

    @Test
    fun noticesWithoutAnAmount_areNonFinancial() = listOf(
        "عزيزي العميل،\nلتجربة مصرفية أفضل، نود إبلاغك أن بعض خدماتنا ستكون غير متاحة يوم الجمعة 4 ديسمبر من الساعة 1 حتى 5 صباحاً.",
        "عميلنا العزيز\nسيتم تنفيذ بعض التحديثات التقنية لأنظمة البنك يوم السبت 5 ديسمبر 2026.",
        "عزيزي عميل الماسي،\nضمن جهودنا لتحسين تجربتك المصرفية، ستكون جميع قنواتنا الرقمية خارج الخدمة يوم الجمعة.",
        "عزيزي العميل ,تم إضافة بطاقتكم المنتهية برقم 7271 بنجاح إلى محفظة Samsung Pay",
        "عزيزي العميل,\nتم إيقاف خدمة الشراء الآمن عبر الإنترنت بنجاح لبطاقة مدى المنتهية بـ 3001",
        "عزيزي العميل،\nبناء على طلبك، تم تغيير الحد اليومي للشراء عبر الإنترنت الخاص بك.",
        "عزيزي العميل، لقد استخدمت 90% من حدك الائتماني لبطاقتك رقم 7271",
        "Dear customer You have used 90% of your credit card limit 7271",
        "طلب الأشتراك الى برنامج التقسيط \"لا تأجل\" تم بنجاح",
        "تم استلام طلبك الخاص بالاشتراك في برنامج \"لاتأجل\" وسيتم إفادتكم عند الانتهاء",
        "عميلنا العزيز، لقد تم إغلاق طلبكم رقم 10000000001، وللمزيد من المعلومات يرجى التواصل معنا",
        "Dear Customer, your previous Request number 10000000001 has been reopened",
        "بطاقة: مدى\nرقم: 3001\nلحساب: 3001\nحالة:مفقودة\nفي: 10:00 01-12-2026",
        "Issuing Card: Credit\nNumber: 7271\nstatus: Created\nDate: 2026-12-01 10:00",
        "Your card 7271 has been activated, you can use it immediately and enjoy the card",
        "عزيزي العميل , تم استلام طلبك لإعادة إصدار بطاقتك الائتمانية المنتهية برقم 7271",
        "عزيزي عميل الويلث\nبطاقتك مدى رقم 3001 من بنك الجزيرة قاربت على الإنتهاء",
        "تم بنجاح اضافة المعرف البديل 0500000000",
        "New sign-in to your online banking account",
        "Dear customer,\nTo protect you, your account has been blocked as a precautionary action.",
        "فاتورة: TEST_BILLER\nحالة: حذف\nفي: 01-12-2026",
        "اسم المستفيد : TEST_PERSON\nاسم المخصص : TEST_SHORT\nحالة: نشط",
        "Beneficiary: TEST_PERSON\nNickname: TEST_SHORT\nStatus: Active",
        "امر مستديم\nإشعار: لم يتم التنفيذ\nفي: 10:00 01-12-2026",
        "عميلنا العزيز\nنفيدكم بأنه سيتم تحديث تعرفة الخدمات والمنتجات البنكية اعتباراً من تاريخ 01/01/2027.",
        "عزيزي العميل،\nاحرص على شراء تذاكر الفعاليات من مصادرها الرسمية لكي لا تقع ضحية الاحتيال المالي",
    ).forEach { assertFamily(MessageFamily.NON_FINANCIAL, it) }

    @Test
    fun codeMessages_areNotFinancial() {
        listOf(
            "الرجاء استخدام الرمز 4821 لتغيير رقمك السري للبطاقة المنتهية بـ 7271",
            "الرجاء استخدام الرقم 4821 للدخول لخدمات الجزيرة فون",
            "Enter code 4821 to log in to AlJazira Online",
        ).forEach { assertFamily(MessageFamily.NON_FINANCIAL, it) }
        // A temporary code wins over the purchase it quotes.
        assertFamily(MessageFamily.OTP, "رمز مؤقت 4821\nلعملية شراء عبر الإنترنت بمبلغ 120.00 SAR لدى TEST_STORE")
    }

    @Test
    fun sameWordingWithAnAmount_staysReviewable() = listOf(
        "عزيزي العميل\nبناء على طلبك فقد تم تغيير الحد اليومي للشراء عبر الإنترنت ليصبح 5,000.00 SAR",
        "عزيزي العميل، لقد استخدمت 90% من حدك الائتماني لبطاقتك رقم 7271\nالمبلغ المستحق: 1,250.00 SAR",
        "عزيزي العميل,\nتم إيقاف خدمة الشراء الآمن عبر الإنترنت بنجاح\nبمبلغ: 50.00 SAR",
        "امر مستديم\nبمبلغ: 300.00 SAR\nفي: 10:00 01-12-2026",
        "فاتورة: TEST_BILLER\nمبلغ: 210.00 SAR\nحالة: نشط",
    ).forEach(::assertReviewable)

    /** The bank sends two messages for one card payment: the payment itself, then this confirmation of it (owner, 2026-12-25). */
    @Test
    fun cardPaymentConfirmation_isANotice_andThePaymentItselfStillReadsAsAPayment() {
        assertFamily(MessageFamily.NON_FINANCIAL,
            "بطاقة ائتمانية: تأكيد السداد\nبطاقة ائتمانية رقم 7271\nبمبلغ SAR 210.00\nفي 10:00 01-12-2026\nالرصيد المتاح 4,000.00 SAR")
        senders.forEach { sender ->
            val result = parse("بطاقة إئتمانية: تسديد\nبطاقة: 7271\nمبلغ: 210.00 SAR\nمن حساب: 3001\nفي: 10:00 01-12-2026", sender)
            assertTrue("$sender: $result", result is ParseResult.Success)
            assertEquals(MessageFamily.CARD_PAYMENT, (result as ParseResult.Success).event.messageFamily)
        }
    }

    @Test
    fun courtesyHeaderAloneStillHidesNothing() {
        // A greeting followed by a purchase is still reviewed, never read as a notice.
        assertReviewable("عميلنا العزيز،\nشراء\nمبلغ: 43.25 SAR\nبطاقة: 7271")
    }

    @Test
    fun anAmountOrABareCodeWord_neverMakesANotice() = listOf(
        // A glued amount the excludes' whole words miss.
        "امر مستديم\nبـ:300.00ر.س\nفي: 10:00 01-12-2026",
        "فاتورة: TEST_BILLER\nتم السداد 210.00SAR",
        // A greeting line followed by a notice rule with no excludes and an amount.
        "عميلنا العزيز،\nتم إضافة 20.00 SAR إلى حسابك مقابل استبدال رصيد نقاطك",
        // "With a temporary code" without the code is not an OTP.
        "تم سحب 500.00 SAR من الصراف باستخدام رمز مؤقت",
        // An amount after the words is not a code.
        "سحب نقدي باستخدام رمز مؤقت 1500.00 SAR",
        "رمز مؤقت 5000 ريال",
        // An amount with an unknown or missing currency.
        "امر مستديم\nبـ: 300.00 SR.\nفي: 10:00 01-12-2026",
        "امر مستديم\nبـ: 300.00\nفي: 10:00 01-12-2026",
    ).forEach { body -> senders.forEach { sender ->
        val result = parse(body, sender)
        assertTrue("$sender: $body -> $result", result !is ParseResult.NonFinancial)
    } }
}
