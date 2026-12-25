package com.baraa.masroof.presentation.review

import com.baraa.masroof.application.analytics.parseAnalysisAmount
import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import java.math.BigDecimal

/** What the user typed over a message's amount and merchant; null is a field not touched yet. */
data class ReviewCorrectionDraft(val amountText: String? = null, val merchantText: String? = null)

/**
 * [draft] read against the values [detail] shows. [amount] and [merchant] are null unless they really changed, so
 * only a changed value is sent. A transfer posts no merchant, so it has none to correct.
 */
internal class ReviewCorrection(detail: ReviewDetailUi, draft: ReviewCorrectionDraft) {
    /** The message's own currency; a message without a read amount is in riyals, as the field's label says. */
    val currency: Currency = detail.amount?.currency ?: Currency.SAR
    val correctsMerchant: Boolean = detail.correctsMerchant
    val amountText: String = draft.amountText ?: detail.amount?.amount?.toPlainString().orEmpty()
    val merchantText: String = draft.merchantText ?: detail.merchant.orEmpty()

    private val typedAmount: Money? = draft.amountText?.let(::parseAnalysisAmount)
        ?.takeIf { it.signum() > 0 && it.isWholeCents() }?.let { Money.of(it, currency) }
    val amountInvalid: Boolean = draft.amountText != null && typedAmount == null &&
        !(amountText.isBlank() && detail.amount == null)
    val amount: Money? = typedAmount?.takeIf { it != detail.amount }

    private val merchantCleared = correctsMerchant && merchantText.isBlank() && !detail.merchant.isNullOrBlank()
    val merchant: String? = merchantText.trim()
        .takeIf { correctsMerchant && it.isNotEmpty() && it != detail.merchant?.trim() }

    val canSave: Boolean = !amountInvalid && !merchantCleared && (amount != null || merchant != null)

    private fun BigDecimal.isWholeCents() = stripTrailingZeros().scale() <= Money.SCALE
}
