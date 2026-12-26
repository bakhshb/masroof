package com.baraa.masroof.presentation.patterns

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import com.baraa.masroof.R
import com.baraa.masroof.application.patterns.PatternOperation

@Composable
internal fun patternFieldName(key: String): String {
    val keys = stringArrayResource(R.array.pattern_field_keys)
    return stringArrayResource(R.array.pattern_field_names).getOrNull(keys.indexOf(key)) ?: key
}

/** Plain explanation and an SMS example for a field such as Ref / Acc; null for unknown keys. */
@Composable
internal fun patternFieldHelp(key: String): String? {
    val keys = stringArrayResource(R.array.pattern_field_keys)
    return stringArrayResource(R.array.pattern_field_help).getOrNull(keys.indexOf(key))
}

@Composable
internal fun patternOperationName(label: String): String {
    val index = PatternOperation.entries.indexOfFirst { it.name == label }
    return stringArrayResource(R.array.pattern_operations).getOrNull(index) ?: when (label) {
        "FINANCING_INSTALLMENT" -> stringResource(R.string.review_family_financing_installment)
        "FEE" -> stringResource(R.string.review_family_fee)
        "NON_FINANCIAL" -> stringResource(R.string.review_reason_non_financial)
        "BALANCE_NOTICE" -> stringResource(R.string.pattern_balance_notice)
        else -> label
    }
}
