package com.baraa.masroof.engine.bank.interpretation

import com.baraa.masroof.engine.bank.Evidence
import com.baraa.masroof.finance.value.BankId

/**
 * Shared security gate: bank rules and learned patterns cannot override OTP evidence. The one exception is the label of
 * the voucher code in [voucherLabel]'s layout; any other OTP evidence in that message still wins.
 */
internal fun otpEvidence(source: SourceText, bank: BankId): List<Evidence> {
    val voucherLabel = voucherLabel(source, bank)
    return (OTP_TERMS.flatMap { term -> source.phrase(term).findAll(source.text).toList() } +
        GLUED_OTP.findAll(source.text) + temporaryCode(source).findAll(source.text))
        .filter { it.range != voucherLabel }.map { source.evidence("security.otp", "family", it.range) }
}

/**
 * Barq's marketplace purchase prints the code he bought under «رمز التفعيل». The range of that label, only when the
 * whole message is that layout line by line; a sign-in code is short, so the voucher has ten characters or more.
 */
private fun voucherLabel(source: SourceText, bank: BankId): IntRange? =
    if (bank.value != "BANK_BARQ") null else BARQ_MARKETPLACE_PURCHASE.matchEntire(source.text)?.groups?.get(1)?.range

private val BARQ_MARKETPLACE_PURCHASE = CompiledPatterns.of("[ \\n]*" + listOf("عملية شراء من خلال منصة التسوق", "ل [^\\n]+",
    "بمبلغ *: *${MoneyGrammar.NUMBER}", "[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}", "(رمز التفعيل) *:", "[a-z0-9-]{10,}",
    "serial *: *[a-z0-9-]+", "expiration date *: *[0-9]{4}-[0-9]{2}-[0-9]{2} *\\.?").joinToString("(?: *\\n)+ *") + "[ \\n]*")

// "OTP1234": the code may touch the word.
private val GLUED_OTP = CompiledPatterns.of("(?<![\\p{L}\\p{N}_])otp(?=[0-9])")

// "رمز مؤقت 4406": a temporary code only with the code itself; "paid with a temporary code" alone, or an amount
// after the words («رمز مؤقت 1500.00 SAR»), is not one.
private fun temporaryCode(source: SourceText) = CompiledPatterns.of(source.phrase("رمز مؤقت").pattern
    .removeSuffix("(?![\\p{L}\\p{N}_])") + " *:? *[0-9]{4,8}(?![\\p{L}\\p{N}_.,])(?! *${MoneyGrammar.CURRENCY})")

private val OTP_TERMS = listOf("otp", "one time password", "one-time password", "password", "passcode", "pin",
    "verification code", "security code", "authentication code", "رمز التحقق", "رمز تحقق", "رمز التوثيق",
    "رمز تاكيد", "رمز لمرة واحدة", "كلمة المرور", "كلمة مرور", "رمز التفعيل", "رمز سري",
    "الرقم السري لمرة واحدة", "الرقم السري لمره واحده", "الرمز السري", "رمز التأكيد", "رمز الدخول", "رمز المرور",
    "كلمة السر", "كود التحقق", "كود التفعيل", "activation code", "do not share this code", "لا تشارك الرمز")
// Approval/authorization and "transaction code" wording are left out on purpose: real purchase SMS carry them.

internal fun hasUnprovenExecution(source: SourceText) = NON_EXECUTION_TERMS.any { source.phrase(it).containsMatchIn(source.text) }

internal fun hasNoticeContext(source: SourceText) = NOTICE_CONTEXT_TERMS.any { source.phrase(it).containsMatchIn(source.text) }

internal fun hasQuotedContext(source: SourceText) = source.text.lineSequence().any {
    it.trimStart().let { line -> line.startsWith(">") || line.startsWith("```") || line.startsWith('"') || line.startsWith('«') || line.startsWith('“') }
}

private val NON_EXECUTION_TERMS = listOf("declined", "rejected", "unsuccessful", "failed", "pending", "request", "cancelled", "canceled", "not", "never", "لم", "لن", "لا", "غير", "رفض", "مرفوض", "مرفوضة", "طلب", "قيد التنفيذ", "تعذر", "الغاء")
private val NOTICE_CONTEXT_TERMS = listOf("statement", "كشف حساب", "beneficiary added", "اضافة مستفيد", "advertisement", "offer", "عرض", "minimum payment", "payment due date", "تاريخ الاستحقاق")
