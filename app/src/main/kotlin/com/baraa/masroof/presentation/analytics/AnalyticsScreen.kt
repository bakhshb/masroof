package com.baraa.masroof.presentation.analytics

import com.baraa.masroof.application.dashboard.TransactionLocalDate
import com.baraa.masroof.presentation.navigation.AnalyticsNavigation

import android.Manifest
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.baraa.masroof.R
import com.baraa.masroof.application.analytics.*
import com.baraa.masroof.presentation.common.*
import com.baraa.masroof.presentation.common.MasroofText as Text
import com.baraa.masroof.ui.components.MASROOF_FIT_MIN_SCALE
import com.baraa.masroof.ui.components.fitScale
import com.baraa.masroof.ui.components.scaledBy
import com.baraa.masroof.presentation.locale.formatLocalizedMoney
import com.baraa.masroof.presentation.settings.ManagedCommitmentUi
import com.baraa.masroof.presentation.settings.SettingsCommitmentEditorScreen
import com.baraa.masroof.ui.theme.MasroofSpacing
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import java.time.*
import java.time.format.DateTimeFormatter

val LocalAnalyticsWorkflow = staticCompositionLocalOf<AnalyticsWorkflow?> { null }
/** Rendering seam for comparing the exact same Home with/without the additive card. */
val LocalAnalyticsCardsEnabled = staticCompositionLocalOf { true }
@Composable private fun workflow(): AnalyticsWorkflow {
    LocalAnalyticsWorkflow.current?.let { return it }
    val context = LocalContext.current
    return remember(context) { AnalyticsWorkflow.from(context) }
}

@Composable fun ForecastCard(onOpen: () -> Unit) {
    if (!LocalAnalyticsCardsEnabled.current) return
    val workflow = workflow()
    val state by workflow.state.collectAsState()
    val value = state.snapshot
    MasroofCard(Modifier.fillMaxWidth().clickable(onClick = onOpen).testTag("lab-forecast-entry")) {
        val (label, guidance) = statusRes(state)
        val status = stringResource(label)
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MasroofSpacing.sectionHeaderGap)) {
            MasroofSectionHeader(title = stringResource(R.string.lab_analysis_period), icon = MasroofIcons.analysis,
                onViewAll = onOpen, viewAllLabel = stringResource(R.string.lab_analysis_open), modifier = Modifier.weight(1f))
            guidance?.let { MasroofGuidanceButton(status, stringResource(it)) }
        }
        Text(updatedLine(state)?.let { stringResource(R.string.home_forecast_status_line, status, it) } ?: status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        value?.total?.let { Amount(stringResource(R.string.lab_analysis_expected_total), it, MasroofAmountRole.Hero) }
        if (value != null && value.total == null) Amount(stringResource(R.string.lab_analysis_actual), value.actual, MasroofAmountRole.Hero)
        // Same split as the Forecasts tab: spent so far vs expected for the rest.
        value?.remaining?.let { remaining -> com.baraa.masroof.ui.components.MasroofForecastSplit(analysisAmount(value.actual).amount,
            analysisAmount(remaining).amount, com.baraa.masroof.application.locale.AppDigits.display(
                "${stringResource(R.string.lab_analysis_actual)} ${visualMoney(value.actual)} · ${stringResource(R.string.lab_analysis_remaining)} ${visualMoney(remaining)}"),
                Modifier.padding(bottom = MasroofSpacing.inlineGap)) }
        Text(stringResource(R.string.lab_analysis_sections), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun statusRes(state: AnalysisUiState): Pair<Int, Int?> {
    val label = when {
        state.unavailable -> R.string.lab_analysis_failed
        state.snapshot == null -> R.string.lab_analysis_preparing
        // A refresh keeps the last status and its help; the line below says it is updating.
        state.snapshot.status != "READY" -> R.string.lab_analysis_insufficient
        state.snapshot.quality.blocked -> R.string.lab_analysis_quality_warning
        state.snapshot.method == "WEEKDAY_MEDIAN" -> R.string.lab_analysis_initial
        else -> R.string.lab_analysis_ready
    }
    val guidance = when (label) {
        R.string.lab_analysis_insufficient -> R.string.lab_analysis_need_data
        R.string.lab_analysis_initial, R.string.lab_analysis_ready -> R.string.lab_analysis_forecast_hint
        R.string.lab_analysis_quality_warning -> R.string.lab_analysis_quality_hint
        else -> null
    }
    return label to guidance
}

@Composable private fun Status(state: AnalysisUiState) {
    val (label, guidance) = statusRes(state)
    MasroofGuidanceLabel(stringResource(label), guidance?.let { stringResource(it) },
        style = MaterialTheme.typography.labelMedium, contentColor = MaterialTheme.colorScheme.primary)
    updatedLine(state)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
}

/** One "updating" / "last result" line for the home entry and the analysis screen. */
@Composable private fun updatedLine(state: AnalysisUiState): String? = state.snapshot?.let {
    if (state.updating) stringResource(R.string.lab_analysis_updating) else stringResource(R.string.lab_analysis_updated, timestamp(it.issuedAt))
}

@Composable fun AnalyticsRoute(onBack: () -> Unit, onOpenTransaction: (String) -> Unit,
    onOpenReview: () -> Unit = {}, onRequestSmsPermission: () -> Unit = {}, onRescan: () -> Unit = {}) {
    val workflow = workflow()
    val state by workflow.state.collectAsState()
    val scope = rememberCoroutineScope()
    val target by AnalyticsNavigation.target.collectAsState()
    var displayedTab by rememberSaveable { mutableIntStateOf(0) }
    val spendingScroll = rememberScrollState()
    val forecastScroll = rememberScrollState()
    val commitmentsScroll = rememberScrollState()
    var detail by rememberSaveable { mutableStateOf<String?>(null) }
    val detailScroll = key(detail) { rememberScrollState() }
    var evidenceKey by rememberSaveable { mutableStateOf<String?>(null) }
    var settings by rememberSaveable { mutableStateOf(target == "settings") }
    var settingsEntry by rememberSaveable { mutableStateOf(target == "settings") }
    var endedAlert by rememberSaveable { mutableStateOf(false) }
    var purchaseRange by rememberSaveable { mutableIntStateOf(0) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf(false) }
    var pendingTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var focusedAlert by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(target) {
        target?.let { pendingTarget = it; AnalyticsNavigation.clear() }
    }
    LaunchedEffect(pendingTarget, state.updating, state.snapshot?.sourceHash) {
        val id = pendingTarget ?: return@LaunchedEffect
        if (id == "settings") { settings = true; settingsEntry = true; pendingTarget = null; return@LaunchedEffect }
        if (state.updating) return@LaunchedEffect
        val alert = state.alerts.firstOrNull { it.id == id } ?: try { workflow.findAlert(id) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { null }
        settings = false; settingsEntry = false
        detail = null
        evidenceKey = null
        displayedTab = if (alert?.kind in listOf("DUE", "PAYMENT")) 2 else 0
        purchaseRange = 0
        endedAlert = alert == null || alert.resolved
        if (alert != null && !alert.resolved) {
            focusedAlert = id
            // Opening the alert matters more than marking it read; a failed mark is logged, not thrown.
            try { workflow.markAlert(id) } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { workflow.appLogService.warn("LAB_ANALYTICS", "Mark analysis alert read failed (${e.javaClass.simpleName})") }
            if (alert.kind == "PAYMENT") alert.evidenceId?.let(onOpenTransaction)
        }
        pendingTarget = null
    }
    BackHandler(enabled = !saving) {
        when { editing != null -> editing = null; evidenceKey != null -> evidenceKey = null; detail != null -> detail = null; settings -> if (settingsEntry) onBack() else { settings = false }; else -> onBack() }
    }
    BackHandler(enabled = saving) { }
    val candidate = state.snapshot?.candidates?.firstOrNull { it.key == editing }
    if (candidate != null) {
        val editor = remember(candidate.key) { workflow.editorDraft(candidate) }
        SettingsCommitmentEditorScreen(
            commitment = ManagedCommitmentUi(candidate.key, editor.name, editor.amount, editor.transactionDate,
                editor.recurrence, editor.dueDate, true, candidate.sourceIds.last()),
            saving = saving, onBack = { if (!saving) editing = null },
            onSave = { draft ->
                saving = true; failure = false
                scope.launch {
                    try { if (workflow.acceptCandidate(candidate.key, draft)) editing = null else failure = true }
                    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_: Exception) { failure = true }
                    finally { saving = false }
                }
            }, onToggleActive = {}, onDelete = {}, newSuggestion = true,
        )
        if (failure) AlertDialog(onDismissRequest = { failure = false },
            text = { Text(stringResource(R.string.lab_analysis_save_failed)) },
            confirmButton = { MasroofTextButton(onClick = { failure = false }) { Text(stringResource(R.string.lab_analysis_close)) } })
        return
    }
    if (settings) {
        val leave = { if (settingsEntry) onBack() else settings = false }
        // The form copies the stored values once, so it waits for them: after process death it can open first.
        if (state.preferencesLoaded) Preferences(workflow, state, leave)
        else MasroofSecondaryScaffold(stringResource(R.string.lab_analysis_settings), leave, stringResource(R.string.settings_back)) { modifier ->
            Box(modifier, contentAlignment = androidx.compose.ui.Alignment.Center) {
                // Both the stored read and the refresh failed: say so and offer the retry, still without an empty form.
                if (state.unavailable) Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                    Status(state)
                    MasroofTextButton(onClick = workflow::request) { Text(stringResource(R.string.dashboard_retry)) }
                } else CircularProgressIndicator()
            }
        }
        return
    }
    evidenceKey?.let { selected ->
        key(selected) { AnalysisTransactionsScreen(state.snapshot, selected, workflow, { evidenceKey = null }, onOpenTransaction,
            state = state) }
        return
    }
    if (detail != null) {
        val title = when (detail) {
            "quality" -> R.string.analysis_quality_details
            "merchants" -> R.string.analysis_merchants
            else -> R.string.analysis_performance_open
        }
        MasroofSecondaryScaffold(stringResource(title), { detail = null }, stringResource(R.string.settings_back)) { modifier ->
            Column(modifier.verticalScroll(detailScroll), verticalArrangement = Arrangement.spacedBy(MasroofSpacing.sectionGap)) {
                when (detail) {
                    "quality" -> state.snapshot?.let { AnalysisDataQuality(it, workflow, onOpenTransaction, onOpenReview, onRequestSmsPermission, onRescan) }
                    "merchants" -> state.snapshot?.let { AnalysisMerchantCard(it, { evidenceKey = it }, showAll = true) }
                    else -> AnalysisPerformanceOverview(state, workflow)
                }
            }
        }
        return
    }
    MasroofSecondaryScaffold(stringResource(R.string.lab_analysis_title), onBack,
        stringResource(R.string.settings_back), actions = {
            IconButton(onClick = { settingsEntry = false; settings = true }, modifier = Modifier.testTag("lab-analysis-settings")) {
                Icon(MasroofIcons.settings, stringResource(R.string.lab_analysis_settings), Modifier.size(com.baraa.masroof.ui.theme.MasroofIconSizes.appBarAction))
            }
        }) { modifier ->
        Column(modifier, verticalArrangement = Arrangement.spacedBy(MasroofSpacing.sectionGap)) {
            // Labels shrink together, only when one does not fit, so a long English tab never breaks mid-word.
            val tabLabels = listOf(R.string.lab_analysis_spending_tab, R.string.analysis_forecasts_tab, R.string.lab_analysis_commitments).map { stringResource(it) }
            val tabStyle = MaterialTheme.typography.titleSmall
            val tabMeasurer = androidx.compose.ui.text.rememberTextMeasurer()
            val tabPadding = with(androidx.compose.ui.platform.LocalDensity.current) { (MasroofSpacing.smallGap * 2).roundToPx() }
            BoxWithConstraints {
                val labelWidth = constraints.maxWidth / tabLabels.size - tabPadding
                val tabScale = remember(tabLabels, tabStyle, labelWidth) {
                    tabLabels.minOf { tabMeasurer.fitScale(androidx.compose.ui.text.AnnotatedString(it), tabStyle, labelWidth) ?: MASROOF_FIT_MIN_SCALE }
                }
                SecondaryTabRow(selectedTabIndex = displayedTab) {
                    tabLabels.forEachIndexed { index, label ->
                        Tab(selected = displayedTab == index, onClick = { pendingTarget = null; focusedAlert = null; displayedTab = index },
                            modifier = Modifier.testTag("analysis-tab-$index").heightIn(min = MasroofSpacing.minimumTouchTarget)) {
                            Text(label, Modifier.padding(horizontal = MasroofSpacing.smallGap),
                                style = tabStyle.scaledBy(tabScale), maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(when (displayedTab) {
                1 -> forecastScroll; 2 -> commitmentsScroll; else -> spendingScroll
            }),
                verticalArrangement = Arrangement.spacedBy(MasroofSpacing.sectionGap)) {
                if (displayedTab != 0 || purchaseRange == 0) state.snapshot?.let { Text("${day(it.periodStart)} — ${day(it.periodEnd - 1)}", style = MaterialTheme.typography.bodySmall) }
                if (state.updating || state.unavailable || state.snapshot == null || displayedTab == 1) Status(state)
                if (endedAlert) Text(stringResource(R.string.lab_analysis_alert_ended))
                if (state.unavailable) MasroofTextButton(onClick = workflow::request) { Text(stringResource(R.string.dashboard_retry)) }
                when (displayedTab) {
                    0 -> SpendingTab(state, purchaseRange, { purchaseRange = it }, { detail = "merchants" }, { evidenceKey = it })
                    1 -> ForecastTab(state, workflow, { detail = "quality" }, { detail = "performance" })
                    2 -> {
                        state.snapshot?.let { s -> CommitmentsOverview(s, workflow, focusedAlert) { focusedAlert = null } }
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            MasroofSectionHeader(stringResource(R.string.lab_analysis_candidates), Modifier.weight(1f), icon = MasroofIcons.analysis)
                            if (state.snapshot?.candidates?.isNotEmpty() == true) MasroofGuidanceButton(
                                stringResource(R.string.lab_analysis_candidates), stringResource(R.string.personal_recurring_decisions_hint))
                        }
                        if (state.snapshot?.candidates?.isEmpty() == true) MasroofCard {
                            com.baraa.masroof.ui.components.MasroofAnalysisEmptyState(stringResource(R.string.lab_analysis_no_candidates),
                                stringResource(R.string.analysis_commitments_separate), MasroofIcons.calendar)
                        }
                        state.snapshot?.candidates?.forEach { c ->
                            MasroofCard(Modifier.testTag("lab-candidate-${c.key}")) {
                                Text(c.name, style = MaterialTheme.typography.titleSmall)
                                Text(stringResource(when (c.origin) {
                                    "HUMAN_DECISION" -> R.string.recurring_human_origin
                                    else -> R.string.recurring_rules_origin
                                }), style = MaterialTheme.typography.bodySmall)
                                Amount(stringResource(R.string.lab_analysis_estimated), c.amount)
                                if (c.overdue) Text(stringResource(R.string.lab_analysis_overdue_candidate), style = MaterialTheme.typography.bodySmall)
                                Text("${stringResource(when (c.cadence) { "WEEKLY" -> R.string.lab_analysis_weekly; "YEARLY" -> R.string.settings_commitment_recurrence_yearly; else -> R.string.lab_analysis_monthly })} · ${day(c.nextDay)}")
                                EvidenceGroup(c.sourceIds, stringResource(R.string.lab_analysis_previous_payments),
                                    workflow, state.snapshot?.sourceHash.orEmpty(), onOpenTransaction)
                                MasroofButton(onClick = { editing = c.key }, enabled = !state.updating, modifier = Modifier.fillMaxWidth()) {
                                    Text(stringResource(R.string.lab_analysis_review_candidate))
                                }
                                MasroofTextButton(onClick = { scope.launchLogged(workflow.appLogService, "LAB_ANALYTICS", "Reject recurring candidate") { workflow.rejectCandidate(c.key, notRecurring = true) } }, modifier = Modifier.testTag("recurring-not-${c.key}")) { Text(stringResource(R.string.recurring_not_recurring)) }
                                MasroofTextButton(onClick = { scope.launchLogged(workflow.appLogService, "LAB_ANALYTICS", "Dismiss recurring candidate") { workflow.rejectCandidate(c.key) } }, modifier = Modifier.testTag("recurring-dismiss-${c.key}")) { Text(stringResource(R.string.recurring_dismiss)) }
                            }
                        }
                        if (state.recurringCorrections.isNotEmpty()) MasroofCard {
                            Text(stringResource(R.string.recurring_previous_decisions), style = MaterialTheme.typography.titleSmall)
                            var visible by rememberSaveable { mutableIntStateOf(20) }
                            state.recurringCorrections.take(visible).forEach { correction ->
                                Text(correction.name, style = MaterialTheme.typography.bodyMedium)
                                Text(stringResource(if (correction.kind == "NOT_RECURRING") R.string.recurring_not_recurring else R.string.recurring_dismiss), style = MaterialTheme.typography.bodySmall)
                                MasroofTextButton(onClick = { scope.launchLogged(workflow.appLogService, "LAB_ANALYTICS", "Undo recurring correction") { workflow.undoRecurringCorrection(correction.seriesKey) } }, modifier = Modifier.testTag("recurring-undo-${correction.seriesKey}")) { Text(stringResource(R.string.recurring_undo)) }
                            }
                            if (visible < state.recurringCorrections.size) MasroofTextButton(onClick = { visible += 20 }) { Text(stringResource(R.string.lab_analysis_more)) }
                        }
                    }

                }
                Spacer(Modifier.height(MasroofSpacing.screenVertical))
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable internal fun FocusAnalysisItem(active: Boolean, onConsumed: () -> Unit, content: @Composable () -> Unit) {
    val requester = remember { BringIntoViewRequester() }
    LaunchedEffect(active) { if (active) { delay(100); requester.bringIntoView(); onConsumed() } }
    Column(Modifier.fillMaxWidth().bringIntoViewRequester(requester)) { content() }
}

@Composable fun unreadAnalysisAlerts(workflow: AnalyticsWorkflow?): Int {
    if (workflow == null) return 0
    val state by workflow.state.collectAsState()
    return unreadAnalysisAlertCount(state, currentAnalysisTime())
}

@Composable private fun SpendingTab(state: AnalysisUiState, range: Int, onRangeChanged: (Int) -> Unit,
    onMerchants: () -> Unit, onOpenGroup: (String) -> Unit) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(MasroofSpacing.inlineGap)) {
        listOf(0 to R.string.lab_analysis_current_period, 3 to R.string.lab_analysis_last_three, 6 to R.string.lab_analysis_last_six).forEach { (value, label) ->
            MasroofChoice(label = stringResource(label), selected = range == value, onClick = { onRangeChanged(value) }, modifier = Modifier.testTag("lab-history-$value"))
        }
    }
    if (range > 0) HistoricalPurchases(state, range)
    state.snapshot?.let { s ->
        if (range == 0) {
            AnalysisSpendingHero(s)
            AnalysisSpendingExplanation(s, onOpenGroup)
            AnalysisMerchantCard(s, onOpenGroup, onViewAll = onMerchants)
            AnalysisChangeCard(s, onOpenGroup)
            AnalysisSpendingObservations(state, onOpenGroup)
        }
    }
}

@Composable private fun Preferences(workflow: AnalyticsWorkflow, state: AnalysisUiState, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val original = state.preferences
    var draft by remember { mutableStateOf(original) }
    var budget by rememberSaveable { mutableStateOf(original.budget?.let { workflow.money(it).amount.toPlainString() }.orEmpty()) }
    var reminder by rememberSaveable { mutableStateOf(original.reminderDays.toString()) }
    var budgetInvalid by remember { mutableStateOf(false) }
    var daysInvalid by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var denied by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> draft = draft.copy(phone = granted); denied = !granted }
    BackHandler(enabled = saving) { }
    MasroofSecondaryScaffold(stringResource(R.string.lab_analysis_settings), { if (!saving) onBack() }, stringResource(R.string.settings_back)) { modifier ->
        Column(modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(MasroofSpacing.sectionGap)) {
            MasroofCard {
                MasroofGuidanceLabel(stringResource(R.string.lab_analysis_budget_section), stringResource(R.string.lab_analysis_budget_hint), style = MaterialTheme.typography.titleSmall)
                MasroofFormField(value = budget, onValueChange = { budget = it; budgetInvalid = false }, enabled = !saving,
                    label = { Text(stringResource(R.string.lab_analysis_budget)) },
                    placeholder = { Text(stringResource(R.string.lab_analysis_budget_example)) },
                    supportingText = { Text(stringResource(R.string.lab_analysis_budget_optional)) }, isError = budgetInvalid,
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal), singleLine = true, modifier = Modifier.fillMaxWidth().testTag("lab-analysis-budget"))
                if (budgetInvalid) Text(stringResource(R.string.lab_analysis_budget_invalid), color = MaterialTheme.colorScheme.error)
                PreferenceToggle(stringResource(R.string.lab_analysis_budget_toggle), draft.budgetAlerts, !saving, stringResource(R.string.lab_analysis_budget_hint)) { draft = draft.copy(budgetAlerts = it) }
            }
            MasroofCard {
                Text(stringResource(R.string.lab_analysis_commitments), style = MaterialTheme.typography.titleSmall)
                PreferenceToggle(stringResource(R.string.lab_analysis_due_toggle), draft.dueAlerts, !saving, stringResource(R.string.lab_analysis_due_hint)) { draft = draft.copy(dueAlerts = it) }
                if (draft.dueAlerts) {
                    MasroofFormField(value = reminder, onValueChange = { reminder = it; daysInvalid = false }, enabled = !saving,
                        label = { Text(stringResource(R.string.lab_analysis_reminder_days)) }, isError = daysInvalid,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number), singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("lab-analysis-reminder"))
                    if (daysInvalid) Text(stringResource(R.string.lab_analysis_days_invalid), color = MaterialTheme.colorScheme.error)
                }
                PreferenceToggle(stringResource(R.string.lab_analysis_payment_toggle), draft.paymentAlerts, !saving, stringResource(R.string.lab_analysis_payment_hint)) { draft = draft.copy(paymentAlerts = it) }
            }
            MasroofCard {
                PreferenceToggle(stringResource(R.string.lab_analysis_phone), draft.phone, !saving,
                    stringResource(R.string.lab_analysis_shadow) + "\n\n" + stringResource(R.string.lab_analysis_phone_hint)) { enabled ->
                    if (enabled && Build.VERSION.SDK_INT >= 33) launcher.launch(Manifest.permission.POST_NOTIFICATIONS) else draft = draft.copy(phone = enabled)
                }
                if (denied) Text(stringResource(R.string.lab_analysis_permission_denied))
            }
            if (failed) Text(stringResource(R.string.lab_analysis_preferences_failed), color = MaterialTheme.colorScheme.error)
            MasroofButton(onClick = {
                val parsed = runCatching { workflow.parseBudget(budget) }
                val days = if (draft.dueAlerts) normalizeAnalysisNumber(reminder).toIntOrNull() else original.reminderDays
                budgetInvalid = parsed.isFailure
                daysInvalid = days == null || days !in 1..30
                if (!budgetInvalid && !daysInvalid) {
                    saving = true; failed = false
                    scope.launch {
                        try { workflow.updatePreferences(draft.copy(budget = parsed.getOrNull(), reminderDays = requireNotNull(days))); onBack() }
                        catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (_: Exception) { failed = true } finally { saving = false }
                    }
                }
            }, enabled = !saving, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.settings_save)) }
            MasroofOutlinedButton(onClick = onBack, enabled = !saving, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.settings_cancel)) }
        }
    }
}

@Composable private fun PreferenceToggle(title: String, checked: Boolean, enabled: Boolean, guidance: String? = null, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(MasroofSpacing.inlineGap)) {
        MasroofGuidanceLabel(title, guidance, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge,
            contentColor = MaterialTheme.colorScheme.onSurface)
        Switch(checked, onChange, enabled = enabled)
    }
}
@Composable internal fun Amount(label: String, cents: Long, role: MasroofAmountRole = MasroofAmountRole.Card) {
    Column(Modifier.fillMaxWidth().padding(vertical = MasroofSpacing.inlineGap)) {
        if (label.isNotEmpty()) Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        MasroofAmountText(formatLocalizedMoney(analysisAmount(cents)), role, maxLines = 2)
    }
}
@Composable internal fun day(value: Long): String = DateTimeFormatter.ofPattern("d MMM yyyy", LocalConfiguration.current.locales[0]).format(LocalDate.ofEpochDay(value))
@Composable internal fun timestamp(value: Long): String = DateTimeFormatter.ofPattern("d MMM · HH:mm", LocalConfiguration.current.locales[0]).format(Instant.ofEpochMilli(value).atZone(TransactionLocalDate.zone))
