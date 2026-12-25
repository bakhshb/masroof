package com.baraa.masroof.presentation.review

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.LayoutDirection
import com.baraa.masroof.R
import com.baraa.masroof.presentation.common.MasroofBottomSheet
import com.baraa.masroof.presentation.common.MasroofCard
import com.baraa.masroof.presentation.common.MasroofFormField
import com.baraa.masroof.presentation.common.MasroofIcons
import com.baraa.masroof.presentation.common.MasroofText
import com.baraa.masroof.presentation.common.SmsBodyText
import com.baraa.masroof.presentation.dashboard.MoneyUiFormatter
import com.baraa.masroof.presentation.locale.formatLocalizedMoney
import com.baraa.masroof.ui.theme.MasroofFontWeights
import com.baraa.masroof.ui.theme.MasroofIconSizes
import com.baraa.masroof.ui.theme.MasroofShapes
import com.baraa.masroof.ui.theme.MasroofSpacing

/** A local draft of the amount and merchant of a waiting message; only Save sends it. */
@Composable
internal fun ReviewCorrectionSheet(
    detail: ReviewDetailUi,
    busy: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onSave: (ReviewCorrectionDraft) -> Unit,
) {
    // Saved outside the sheet's own window, so a rotation or a stopped process keeps what was typed. Only typed
    // text is saved: the message and the values read from it come from the database again.
    var amountText by rememberSaveable { mutableStateOf<String?>(null) }
    var merchantText by rememberSaveable { mutableStateOf<String?>(null) }
    // A failure left by another action is not this sheet's.
    var sent by rememberSaveable { mutableStateOf(false) }
    val draft = ReviewCorrectionDraft(amountText, merchantText)
    val correction = ReviewCorrection(detail, draft)
    MasroofBottomSheet(
        title = stringResource(R.string.review_correct_title), onDismiss = onDismiss,
        onApply = { sent = true; onSave(draft) }, applyLabel = stringResource(R.string.settings_save),
        canApply = correction.canSave, busy = busy,
    ) {
        error?.takeIf { sent }?.let { MasroofText(it, color = MaterialTheme.colorScheme.error) }
        MasroofCard { SmsBodyText(detail.body) }
        val currency = MoneyUiFormatter.currencyLabel(correction.currency, LocalConfiguration.current.locales[0].toLanguageTag())
        MasroofFormField(
            value = correction.amountText, onValueChange = { amountText = it }, enabled = !busy, singleLine = true,
            modifier = Modifier.fillMaxWidth(), isError = correction.amountInvalid,
            label = { MasroofText(stringResource(R.string.review_correct_amount, currency)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            supportingText = if (!correction.amountInvalid) null else ({
                MasroofText(stringResource(R.string.review_correct_amount_invalid), color = MaterialTheme.colorScheme.error)
            }),
        )
        if (correction.correctsMerchant) MasroofFormField(
            value = correction.merchantText, onValueChange = { merchantText = it }, enabled = !busy, singleLine = true,
            modifier = Modifier.fillMaxWidth(), label = { MasroofText(stringResource(R.string.review_correct_merchant)) },
        )
        if (correction.amount != null || correction.merchant != null) {
            Surface(Modifier.fillMaxWidth().testTag("review-correct-changes"), shape = MasroofShapes.small,
                color = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.onPrimaryContainer) {
                Column(Modifier.padding(MasroofSpacing.sectionGap).semantics { liveRegion = LiveRegionMode.Polite },
                    verticalArrangement = Arrangement.spacedBy(MasroofSpacing.inlineGap)) {
                    correction.amount?.let {
                        ChangeRow(stringResource(R.string.settings_commitment_amount),
                            detail.amount?.let { old -> formatLocalizedMoney(old) }, formatLocalizedMoney(it))
                    }
                    correction.merchant?.let { ChangeRow(stringResource(R.string.review_correct_merchant), detail.merchant, it) }
                }
            }
        }
    }
}

/** The old value struck out, then the new one; a screen reader hears them as one sentence. */
@Composable
private fun ChangeRow(name: String, before: String?, after: String) {
    val old = before?.takeIf { it.isNotBlank() } ?: "—"
    val spoken = "$name: " + stringResource(R.string.transaction_reclassify_preview, old, after)
    Row(Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = spoken }, verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MasroofSpacing.sectionHeaderGap)) {
        MasroofText(name, style = MaterialTheme.typography.bodySmall)
        MasroofText(old, Modifier.weight(1f), textDecoration = TextDecoration.LineThrough)
        Icon(if (LocalLayoutDirection.current == LayoutDirection.Rtl) MasroofIcons.periodPrevious else MasroofIcons.periodNext,
            null, Modifier.size(MasroofIconSizes.md))
        MasroofText(after, Modifier.weight(1f), fontWeight = MasroofFontWeights.bold)
    }
}
