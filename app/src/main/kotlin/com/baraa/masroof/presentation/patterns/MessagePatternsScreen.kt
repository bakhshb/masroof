package com.baraa.masroof.presentation.patterns

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import com.baraa.masroof.R
import com.baraa.masroof.application.patterns.*
import com.baraa.masroof.presentation.common.*
import com.baraa.masroof.presentation.common.MasroofText as Text
import com.baraa.masroof.ui.theme.MasroofIconSizes
import com.baraa.masroof.ui.theme.MasroofSpacing
import kotlinx.coroutines.launch

/** One bank's catalog; approval and application remain separate explicit actions. [approvalPatternId] opens on that pattern's approval, with the message of [approvalReviewId]. */
@Composable
fun MessagePatternsScreen(workflow: MessagePatternsWorkflow, bankId: String,
    approvalPatternId: String? = null, approvalReviewId: String? = null, onOpenReview: ((String) -> Unit)? = null, onBack: () -> Unit,
    onImportBank: ((String) -> Unit)? = null, onOpenAccounts: (() -> Unit)? = null) {
    var snapshot by remember { mutableStateOf<PatternCatalog?>(null) }
    // Opened from a review for one pattern's approval: Back returns to that review.
    var selectedPattern by rememberSaveable { mutableStateOf(approvalPatternId) }
    var name by rememberSaveable { mutableStateOf("") }
    var sender by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var overlapping by remember { mutableStateOf(false) }
    var approving by rememberSaveable { mutableStateOf(approvalPatternId != null) }
    var showPending by rememberSaveable { mutableStateOf(false) }
    var pending by remember { mutableStateOf<PendingPatternReport?>(null) }
    var applied by remember { mutableStateOf<PendingPatternApplyReport?>(null) }
    var savedApproval by rememberSaveable { mutableStateOf(false) }
    var confirmingDelete by rememberSaveable { mutableStateOf(false) }
    var history by rememberSaveable { mutableStateOf(false) }
    var quickPreview by remember { mutableStateOf<PatternDefinitionView?>(null) }
    val scope = rememberCoroutineScope()
    fun work(action: suspend () -> Unit) {
        if (busy) return
        busy = true; failed = false; overlapping = false
        scope.launch {
            try { workflow.attempt("MessagePatternsScreen", { failed = true }) {
                try { action() } catch (e: PatternApprovalException) {
                    if (e.problem != PatternApprovalProblem.PATTERN_CONFLICT) throw e
                    overlapping = true
                }
            } } finally { busy = false }
        }
    }
    fun back() {
        if (busy) return
        overlapping = false
        when {
            history -> history = false
            approving -> { approving = false; if (approvalPatternId != null) onBack() }
            selectedPattern != null && approvalPatternId != null -> onBack()
            selectedPattern != null -> { selectedPattern = null; savedApproval = false; applied = null }
            showPending -> showPending = false
            else -> onBack()
        }
    }
    LaunchedEffect(workflow) {
        workflow.attempt("MessagePatternsScreen", { failed = true }) { snapshot = workflow.catalog() }
    }
    BackHandler { back() }
    val bank = snapshot?.banks?.singleOrNull { it.bankId == bankId }
    val pattern = bank?.currentPatterns?.singleOrNull { it.id == selectedPattern }
    // Waiting messages only an approval would read; those the pattern already reads have their own process action.
    val awaitingApproval = if (pattern == null || !workflow.canApprove) 0
        else pending?.let { it.approvableCount(pattern.id) - if (pattern.canApply) it.matchingCount(pattern.id) else 0 } ?: 0
    fun applyPending(generation: Long, patternId: String? = null) = work {
        pending = null
        val result = workflow.applyPending(bankId, generation, patternId)
        applied = result
        pending = result.pendingAfter
    }
    LaunchedEffect(bank?.bankId, snapshot?.generation, selectedPattern) {
        if (bank != null && workflow.canPreviewPending && (selectedPattern == null || pattern != null)) {
            pending = null
            workflow.attempt("MessagePatternsScreen", { failed = true }) { pending = workflow.previewPending(bank.bankId, requireNotNull(snapshot).generation,
                forceEnabledPatternId = pattern?.takeUnless { it.canApply }?.id) }
        }
    }
    if (pattern != null && approving) {
        PatternFinancialApprovalScreen(workflow, requireNotNull(snapshot).generation, pattern, awaitingApproval, approvalReviewId,
            onSaved = { saved -> snapshot = saved; approving = false; savedApproval = true; applied = null }, onBack = ::back)
        return
    }
    if (bank != null && pattern != null && history) {
        PatternHistoryScreen(bank, pattern, busy, failed, overlapping, ::back) { revision -> work {
            workflow.restoreRevision(requireNotNull(snapshot).generation, bank.bankId, pattern.id, revision)
            snapshot = workflow.catalog(); savedApproval = false; applied = null; history = false
        } }
        return
    }
    if (bank != null && pattern == null && showPending) {
        MasroofSecondaryScaffold(stringResource(R.string.pattern_pending_title), ::back, stringResource(R.string.settings_back)) { modifier ->
            Column(modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(MasroofSpacing.sectionGap)) {
                PatternPendingCard(pending, busy, applied,
                    onRefresh = { work { pending = workflow.previewPending(bank.bankId, requireNotNull(snapshot).generation) } },
                    onApply = if (workflow.canApplyPending && bank.currentPatterns.any { it.canApply }) ({ applyPending(requireNotNull(snapshot).generation) })
                        else null, onOpenReview = onOpenReview)
            }
        }
        return
    }
    quickPreview?.let { preview ->
        MasroofBottomSheet(title = stringResource(R.string.pattern_template_preview),
            subtitle = patternOperationName(preview.label), onDismiss = { quickPreview = null },
            onApply = { quickPreview = null }, applyLabel = stringResource(R.string.pattern_preview_done)) {
            PatternTemplatePreview(preview)
        }
    }
    if (confirmingDelete && bank != null && pattern != null) PatternDeleteDialog(
        name = patternOperationName(pattern.label), identity = "${bank.bankId} / ${pattern.id}",
        onDismiss = { confirmingDelete = false }, onDelete = {
            confirmingDelete = false
            work {
                snapshot = workflow.deletePattern(requireNotNull(snapshot).generation, bank.bankId, pattern.id)
                selectedPattern = null; savedApproval = false; applied = null; pending = null
            }
        })
    MasroofSecondaryScaffold(
        title = pattern?.let { patternOperationName(it.label) } ?: bank?.let { it.displayName ?: it.bankId } ?: stringResource(R.string.pattern_title),
        onBack = ::back,
        backContentDescription = stringResource(when {
            pattern != null && approvalPatternId != null -> R.string.teaching_return_review
            pattern != null -> R.string.teaching_saved_patterns
            else -> R.string.settings_back
        }),
    ) { modifier ->
        Column(modifier.imePadding().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(MasroofSpacing.sectionGap)) {
            if (busy || snapshot == null && !failed) CircularProgressIndicator()
            if (failed) {
                MasroofGuidanceLabel(stringResource(R.string.review_action_failed), stringResource(R.string.pattern_failed), contentColor = MaterialTheme.colorScheme.error)
                MasroofOutlinedButton(onClick = { work {
                    snapshot = workflow.catalog()
                    if (bank != null && workflow.canPreviewPending) pending = workflow.previewPending(bank.bankId, requireNotNull(snapshot).generation)
                } }, enabled = !busy) { Text(stringResource(R.string.dashboard_retry)) }
            }
            if (overlapping) Text(stringResource(R.string.pattern_enable_conflict), color = MaterialTheme.colorScheme.error)
            val configuration = snapshot
            if (configuration != null) when {
                bank == null -> {
                    MasroofCard {
                        OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.pattern_bank_name)) }, enabled = !busy)
                        OutlinedTextField(sender, { sender = it }, label = { Text(stringResource(R.string.pattern_sender)) }, enabled = !busy)
                        MasroofButton(onClick = { work { snapshot = workflow.addBank(configuration.generation, name, sender, bankId) } },
                            enabled = !busy && name.isNotBlank() && sender.isNotBlank()) { Text(stringResource(R.string.pattern_add_bank)) }
                    }
                }
                pattern != null -> {
                    if (savedApproval && applied == null) MasroofGuidanceLabel(stringResource(R.string.pattern_approval_saved), stringResource(R.string.pattern_approval_saved_help),
                        contentColor = MaterialTheme.colorScheme.primary)
                    PatternDetailCard(bank, pattern, busy,
                        onApprove = if (workflow.canApprove) ({ approving = true; applied = null; savedApproval = false }) else null,
                        onToggle = { work {
                            workflow.setEnabled(configuration.generation, bank.bankId, pattern.id, !pattern.enabled)
                            snapshot = workflow.catalog(); savedApproval = false; applied = null
                        } },
                        onDelete = { confirmingDelete = true },
                        onHistory = { history = true })
                    if (awaitingApproval > 0) MasroofHintBox(stringResource(R.string.pattern_approval_matching_preview, awaitingApproval))
                    if (pattern.canApply && workflow.canApplyPending &&
                        (awaitingApproval == 0 || (pending?.matchingCount(pattern.id) ?: 0) > 0)) {
                        MasroofCard {
                            val report = pending
                            if (report == null) CircularProgressIndicator()
                            else {
                                val count = report.matchingCount(pattern.id)
                                Text(stringResource(if (count == 0) R.string.pattern_approval_no_pending else R.string.pattern_approval_matching_count, count))
                                if (count > 0) MasroofButton(onClick = { applyPending(configuration.generation, patternId = pattern.id) },
                                    enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("pattern-apply-matching")) {
                                    Text(stringResource(R.string.pattern_approval_process_matching, count))
                                }
                                if (report.limited) Text(stringResource(R.string.pattern_pending_limited))
                            }
                            applied?.let { PatternApplyResult(it) }
                        }
                    }
                    if ((applied?.posted ?: 0) > 0 && onOpenAccounts != null) MasroofButton(onOpenAccounts,
                        enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.pattern_approval_view_accounts)) }
                }
                else -> {
                    MasroofCard {
                        val bankName = bank.displayName ?: bank.bankId
                        Text(bankName, style = MaterialTheme.typography.titleMedium)
                        // A sender spelled like the bank name would only repeat the title.
                        bank.senders.filter { it != bankName }.takeIf { it.isNotEmpty() }
                            ?.let { Text(it.joinToString(), style = MaterialTheme.typography.bodySmall) }
                    }
                    Text(stringResource(R.string.teaching_catalog), style = MaterialTheme.typography.titleLarge)
                    val conflicting = pending?.conflictingPatternIds.orEmpty()
                    bank.currentPatterns.groupBy { it.label }.forEach { (label, patterns) ->
                        MasroofCard {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(patternOperationName(label), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                                Text(pluralStringResource(R.plurals.teaching_patterns_count, patterns.size, patterns.size), style = MaterialTheme.typography.labelMedium)
                            }
                            patterns.forEachIndexed { index, item ->
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    MasroofReferenceNavigationRow(
                                        title = item.example.lineSequence().firstOrNull { it.isNotBlank() }?.take(80) ?: patternOperationName(item.label),
                                        subtitle = patternOperationName(item.label),
                                        badges = patternBadges(item, item.id in conflicting), icon = MasroofIcons.sms,
                                        onClick = { if (!busy) { selectedPattern = item.id; applied = null; savedApproval = false } },
                                        divider = index != patterns.lastIndex,
                                        modifier = Modifier.weight(1f).testTag("pattern-open-${bank.bankId}-${item.id}"),
                                    )
                                    IconButton(onClick = { quickPreview = item }, enabled = !busy,
                                        modifier = Modifier.testTag("pattern-preview-${bank.bankId}-${item.id}")) {
                                        Icon(MasroofIcons.preview, stringResource(R.string.pattern_template_preview),
                                            Modifier.size(MasroofIconSizes.md), tint = MaterialTheme.colorScheme.primary)
                                    }
                                }
                            }
                        }
                    }
                    if (workflow.canPreviewPending) MasroofOutlinedButton(onClick = { showPending = true },
                        enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.pattern_pending_title)) }
                    onImportBank?.let { action -> MasroofOutlinedButton({ action(bank.bankId) }, enabled = !busy) {
                        Text(stringResource(R.string.pattern_import_bank))
                    } }

                }
            }
        }
    }
}

@Composable
internal fun PatternChoice(options: List<String>, selected: String, enabled: Boolean, onChoose: (Int) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(MasroofSpacing.cardInnerGap),
        verticalArrangement = Arrangement.spacedBy(MasroofSpacing.cardInnerGap)) {
        options.forEachIndexed { index, option ->
            MasroofChoice(option, option == selected, { onChoose(index) }, enabled = enabled)
        }
    }
}
