package com.baraa.masroof.presentation.dashboard

import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.baraa.masroof.presentation.common.MasroofOutlinedButton as OutlinedButton
import com.baraa.masroof.presentation.common.MasroofText as Text
import com.baraa.masroof.presentation.common.MasroofTextButton as TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.baraa.masroof.R
import com.baraa.masroof.application.commitment.CommitmentFromTransactionService
import com.baraa.masroof.domain.model.AccountReference
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.presentation.common.IconLabelRow
import com.baraa.masroof.presentation.common.IconTextButtonOutlined
import com.baraa.masroof.presentation.common.MasroofAmountRole
import com.baraa.masroof.presentation.common.MasroofAmountText
import com.baraa.masroof.presentation.common.MasroofCard
import com.baraa.masroof.presentation.common.MasroofIcons
import com.baraa.masroof.presentation.common.MasroofSecondaryScaffold
import com.baraa.masroof.presentation.common.MasroofSectionHeader
import com.baraa.masroof.presentation.common.ShareActionIcon
import com.baraa.masroof.presentation.locale.formatLocalizedMoney
import com.baraa.masroof.presentation.locale.formatLocalizedTransactionDate
import com.baraa.masroof.presentation.review.ReviewReasonLabels
import com.baraa.masroof.presentation.settings.settingsBankLabel
import com.baraa.masroof.ui.theme.MasroofIconSizes
import com.baraa.masroof.ui.theme.MasroofSpacing
import com.baraa.masroof.ui.theme.MasroofThemeExtras

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransactionDetailScreen(
    transaction: TransactionPreviewUi,
    smsEvidence: List<TransactionSmsEvidenceUi>,
    smsLoading: Boolean,
    reclassifying: Boolean,
    reclassifySuccess: Boolean,
    ignoring: Boolean,
    markingCommitment: Boolean = false,
    isCommitted: Boolean = false,
    markCommitmentSuccess: Boolean = false,
    reclassifyError: String? = null,
    ignoreError: String? = null,
    markCommitmentError: String? = null,
    onBack: () -> Unit,
    onReclassify: (FinancialTransactionType) -> Unit,
    onIgnore: () -> Unit,
    onMarkAsCommitment: () -> Unit = {},
    ownedCards: List<OwnedCardUi> = emptyList(),
    ownAccountCandidate: AccountReference? = null,
    savingOwnAccount: Boolean = false,
    ownAccountFailed: Boolean = false,
    ownAccountSaved: Boolean = false,
    onConfirmOwnAccount: () -> Unit = {},
) {
    var showReclassifySheet by rememberSaveable { mutableStateOf(false) }
    var pendingType by rememberSaveable { mutableStateOf<String?>(null) }
    var showConfirmDialog by rememberSaveable { mutableStateOf(false) }
    var showIgnoreConfirmDialog by rememberSaveable { mutableStateOf(false) }
    var showMarkCommitmentConfirmDialog by rememberSaveable { mutableStateOf(false) }
    var showOwnAccountConfirmDialog by rememberSaveable { mutableStateOf(false) }

    val actionInProgress = reclassifying || ignoring || markingCommitment || savingOwnAccount

    val pendingTypeEnum = pendingType?.let { name ->
        runCatching { FinancialTransactionType.valueOf(name) }.getOrNull()
    }

    LaunchedEffect(reclassifySuccess) {
        if (reclassifySuccess) {
            showReclassifySheet = false
            showConfirmDialog = false
            pendingType = null
        }
    }

    LaunchedEffect(markCommitmentSuccess) {
        if (markCommitmentSuccess) {
            showMarkCommitmentConfirmDialog = false
        }
    }

    if (showMarkCommitmentConfirmDialog) {
        ConfirmActionDialog(
            icon = MasroofIcons.calendar,
            title = stringResource(R.string.transaction_detail_mark_commitment_confirm_title),
            body = stringResource(R.string.transaction_detail_mark_commitment_confirm_body),
            confirmLabel = stringResource(R.string.transaction_detail_mark_commitment_confirm_action),
            busy = actionInProgress,
            onConfirm = onMarkAsCommitment,
            onDismiss = { showMarkCommitmentConfirmDialog = false },
        )
    }

    if (showOwnAccountConfirmDialog && ownAccountCandidate != null) {
        ConfirmActionDialog(
            icon = MasroofIcons.selfTransfer,
            title = stringResource(R.string.transaction_detail_own_account_confirm_title),
            subject = stringResource(R.string.transaction_detail_own_account_subject,
                settingsBankLabel(ownAccountCandidate.bank), ownAccountCandidate.maskedNumber.orEmpty().takeLast(4)),
            body = stringResource(R.string.transaction_detail_own_account_confirm_body),
            confirmLabel = stringResource(R.string.transaction_detail_own_account_confirm_action),
            busy = actionInProgress,
            onConfirm = {
                onConfirmOwnAccount()
                showOwnAccountConfirmDialog = false
            },
            onDismiss = { showOwnAccountConfirmDialog = false },
        )
    }

    if (showIgnoreConfirmDialog) {
        ConfirmActionDialog(
            icon = MasroofIcons.warning,
            tint = MaterialTheme.colorScheme.error,
            title = stringResource(R.string.transaction_detail_ignore_confirm_title),
            subject = transaction.title,
            body = stringResource(R.string.transaction_detail_ignore_confirm_body),
            confirmLabel = stringResource(R.string.transaction_detail_ignore_confirm_action),
            busy = actionInProgress,
            onConfirm = {
                onIgnore()
                showIgnoreConfirmDialog = false
            },
            onDismiss = { showIgnoreConfirmDialog = false },
        )
    }

    if (showConfirmDialog && pendingTypeEnum != null && pendingTypeEnum != transaction.type) {
        ConfirmActionDialog(
            icon = MasroofIcons.reviewQueue,
            title = stringResource(R.string.transaction_reclassify_confirm_title),
            subject = transaction.title,
            body = stringResource(
                R.string.transaction_reclassify_confirm_body,
                transactionTypeLabel(transaction.type),
                transactionTypeLabel(pendingTypeEnum),
            ),
            confirmLabel = stringResource(R.string.transaction_reclassify_confirm_action),
            busy = actionInProgress,
            onConfirm = {
                onReclassify(pendingTypeEnum)
                showConfirmDialog = false
            },
            onDismiss = { showConfirmDialog = false },
        )
    }

    if (showReclassifySheet) {
        TransactionReclassifyBottomSheet(
            currentType = transaction.type,
            selectedType = pendingTypeEnum,
            saving = reclassifying,
            onDismiss = {
                if (!actionInProgress) {
                    showReclassifySheet = false
                    pendingType = null
                }
            },
            onSelectType = { type -> pendingType = type.name },
            onSave = { showConfirmDialog = true },
        )
    }

    val context = LocalContext.current
    val shareChooserTitle = stringResource(R.string.transaction_share)
    val shareSubject = stringResource(R.string.transaction_detail_title)
    val shareText = transactionDetailShareText(transaction)

    val extended = MasroofThemeExtras.extendedColors
    MasroofSecondaryScaffold(
        title = stringResource(R.string.transaction_detail_title),
        onBack = onBack,
        backContentDescription = stringResource(R.string.settings_back),
        actions = {
            ShareActionIcon(
                enabled = true,
                onClick = {
                    SharePlainText.share(
                        context = context,
                        text = shareText,
                        chooserTitle = shareChooserTitle,
                        subject = shareSubject,
                    )
                },
            )
        },
    ) { contentModifier ->
        Column(
            modifier = contentModifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(MasroofSpacing.screenVertical),
        ) {
            MasroofCard {
                Text(
                    transactionTitle(transaction),
                    style = MaterialTheme.typography.titleMedium,
                )
                MasroofAmountText(
                    amount = transaction.direction.amountSign + formatLocalizedMoney(transaction.amount),
                    role = MasroofAmountRole.Hero,
                    color = when {
                        transaction.direction.isInward -> extended.inflow
                        transaction.direction == TransactionDirectionUi.OUTWARD -> extended.outflow
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                    modifier = Modifier.padding(top = MasroofSpacing.sectionHeaderGap),
                )
            }

            MasroofSectionHeader(
                title = stringResource(R.string.transaction_detail_info_section),
                icon = MasroofIcons.recentTransactions,
            )
            MasroofCard {
                Column(verticalArrangement = Arrangement.spacedBy(MasroofSpacing.carouselGap)) {
                    IconLabelRow(
                        icon = MasroofIcons.transactionType(transaction.typeLabelResHint),
                        label = stringResource(R.string.transaction_detail_type),
                        trailing = transactionTypeLabel(transaction.typeLabelResHint),
                    )
                    IconLabelRow(
                        icon = MasroofIcons.calendar,
                        label = stringResource(R.string.transaction_detail_date),
                        trailing = formatLocalizedTransactionDate(transaction.localDate),
                    )
                    IconLabelRow(
                        icon = TransactionDirectionPresentation.icon(transaction.direction),
                        label = stringResource(R.string.transaction_detail_direction),
                        trailing = stringResource(TransactionDirectionPresentation.labelRes(transaction.direction)),
                    )
                    transaction.cardLast4?.let { last4 ->
                        val cardLabel = cardDisplayLabelFromTransaction(
                            row = transaction,
                            cards = ownedCards,
                        )
                        cardLabel?.let { label ->
                            IconLabelRow(
                                icon = MasroofIcons.cardPayment,
                                label = stringResource(R.string.transaction_detail_card),
                                trailing = label,
                            )
                        }
                    }
                    (transaction.title?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.transaction_unknown_merchant).takeIf { transaction.type.expectsMerchant() })?.let { title ->
                        IconLabelRow(
                            icon = MasroofIcons.merchant,
                            label = stringResource(R.string.transaction_detail_merchant),
                            trailing = title,
                        )
                    }
                    transaction.sarEquivalent?.let { sar ->
                        IconLabelRow(
                            icon = MasroofIcons.income,
                            label = stringResource(R.string.transaction_detail_sar_equivalent),
                            trailing = formatLocalizedMoney(sar),
                        )
                    }
                    transaction.appliedExchangeRate?.let { rate ->
                        IconLabelRow(
                            icon = MasroofIcons.externalOut,
                            label = stringResource(
                                R.string.transaction_detail_exchange_rate,
                                transaction.amount.currency.name,
                            ),
                            trailing = rate.stripTrailingZeros().toPlainString(),
                        )
                    }
                    transaction.exchangeRateSource?.let { source ->
                        IconLabelRow(
                            icon = MasroofIcons.reviewQueue,
                            label = stringResource(R.string.transaction_detail_exchange_rate_source),
                            trailing = stringResource(ExchangeRateSourcePresentation.labelRes(source)),
                        )
                    }
                }
            }

            if (smsLoading) {
                CircularProgressIndicator(modifier = Modifier.align(Alignment.CenterHorizontally))
            } else if (smsEvidence.isNotEmpty()) {
                MasroofSectionHeader(
                    title = stringResource(R.string.transaction_detail_sms_section),
                    icon = MasroofIcons.sms,
                )
                smsEvidence.forEachIndexed { index, evidence ->
                    if (smsEvidence.size > 1) {
                        Text(
                            stringResource(
                                R.string.transaction_detail_sms_index,
                                index + 1,
                                smsEvidence.size,
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    evidence.sender?.let { sender ->
                        IconLabelRow(
                            icon = MasroofIcons.sender,
                            label = stringResource(R.string.review_sender, sender),
                        )
                    }
                    com.baraa.masroof.presentation.interpretation.InterpretationProvenanceCard(evidence.provenance)
                    MasroofCard {
                        com.baraa.masroof.presentation.common.SmsBodyText(evidence.body)
                    }
                }
            }

            OutlinedButton(
                onClick = {
                    pendingType = null
                    showReclassifySheet = true
                },
                enabled = !actionInProgress,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    imageVector = MasroofIcons.reviewQueue,
                    contentDescription = null,
                    modifier = Modifier.size(MasroofIconSizes.md),
                )
                Spacer(Modifier.width(MasroofSpacing.sectionHeaderGap))
                Text(stringResource(R.string.transaction_detail_edit_category))
            }

            if (ownAccountCandidate != null) {
                IconTextButtonOutlined(
                    onClick = { showOwnAccountConfirmDialog = true },
                    enabled = !actionInProgress,
                    icon = MasroofIcons.selfTransfer,
                    text = stringResource(R.string.transaction_detail_own_account),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (!isCommitted && CommitmentFromTransactionService.canMarkAsCommitment(transaction.type)) {
                IconTextButtonOutlined(
                    onClick = { showMarkCommitmentConfirmDialog = true },
                    enabled = !actionInProgress,
                    icon = MasroofIcons.calendar,
                    text = stringResource(R.string.transaction_detail_mark_commitment),
                    modifier = Modifier.fillMaxWidth(),
                )
            } else if (isCommitted) {
                Text(
                    stringResource(R.string.transaction_detail_mark_commitment_already),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            IconTextButtonOutlined(
                onClick = { showIgnoreConfirmDialog = true },
                enabled = !actionInProgress,
                icon = MasroofIcons.warning,
                text = stringResource(R.string.review_action_ignore),
                modifier = Modifier.fillMaxWidth(),
            )

            if (reclassifySuccess) {
                Text(
                    stringResource(R.string.transaction_detail_reclassify_success),
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (markCommitmentSuccess) {
                Text(
                    stringResource(R.string.transaction_detail_mark_commitment_success),
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (ownAccountSaved) {
                Text(
                    stringResource(R.string.transaction_detail_own_account_success),
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (ownAccountFailed) {
                Text(
                    stringResource(R.string.transaction_detail_own_account_failed),
                    color = MaterialTheme.colorScheme.error,
                )
            }
            (reclassifyError ?: ignoreError ?: markCommitmentError)?.let { reason ->
                val isMarkCommitmentError = reclassifyError == null && ignoreError == null
                Text(
                    stringResource(
                        when {
                            reclassifyError != null -> R.string.transaction_detail_reclassify_failed
                            ignoreError != null -> R.string.transaction_detail_ignore_failed
                            else -> R.string.transaction_detail_mark_commitment_failed
                        },
                    ),
                    color = MaterialTheme.colorScheme.error,
                )
                if (!isMarkCommitmentError) {
                    val detailRes = ReviewReasonLabels.labelRes(reason)
                    Text(
                        detailRes?.let { stringResource(it) } ?: reason,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else if (reason == "already_exists") {
                    Text(
                        stringResource(R.string.transaction_detail_mark_commitment_already),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }

            if (actionInProgress) {
                CircularProgressIndicator(modifier = Modifier.align(Alignment.CenterHorizontally))
            }
        }
    }
}

/** One question before a change to this transaction; nothing closes it while [busy]. */
@Composable
private fun ConfirmActionDialog(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    body: String,
    confirmLabel: String,
    busy: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    subject: String? = null,
    tint: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.primary,
) {
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        icon = { Icon(imageVector = icon, contentDescription = null, tint = tint) },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(MasroofSpacing.sectionHeaderGap)) {
                subject?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                Text(body, style = MaterialTheme.typography.bodyMedium)
            }
        },
        confirmButton = { TextButton(onClick = onConfirm, enabled = !busy) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.settings_cancel)) } },
    )
}
