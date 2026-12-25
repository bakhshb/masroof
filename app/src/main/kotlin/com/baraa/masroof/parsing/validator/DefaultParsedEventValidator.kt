package com.baraa.masroof.parsing.validator

import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.ParseStatus
import com.baraa.masroof.parsing.model.AmountSourceKind
import com.baraa.masroof.parsing.model.FINANCIAL_FAMILY_DIRECTIONS
import com.baraa.masroof.parsing.model.ParsedEventDraft
import com.baraa.masroof.parsing.model.isFinancialFamily
import java.time.Clock
import java.time.LocalDateTime

/**
 * Bank-agnostic validator: the final firewall between extracted facts and automatic
 * financial use. Every ERROR finding blocks SUCCESS in [com.baraa.masroof.parsing.finalize.ParseFinalizer].
 *
 * Structural rules:
 * - V-009 financial family requires an amount; V-010 the amount must be positive.
 * - V-011 financial family requires a direction consistent with the family.
 * - V-012 financial classification confidence must meet [AutomaticUsePolicy.minFinancialConfidence].
 * - V-013 / V-014 card and account suffixes, when present, must be exactly four ASCII digits.
 * - V-015 local occurrence time, when present, must be plausible under [AutomaticUsePolicy].
 * - V-016 / V-017 conflicting strong facts (same account on both sides, purchase channel
 *   on a non-purchase family).
 * - V-008 missing purchase merchant (warning only).
 *
 * Amount provenance: V-006 the amount must rest on evidence read as the transaction amount
 * ([ParsedEventDraft.selectedAmount] / [ParsedEventDraft.amountCandidates]).
 * Numeric coincidence between a legitimate amount and a last4 is **not** an error.
 *
 * Validates parse facts only: never resolves ownership or decides transaction type.
 */
class DefaultParsedEventValidator(
    private val policy: AutomaticUsePolicy = AutomaticUsePolicy(),
    private val clock: Clock = Clock.systemUTC(),
) : ParsedEventValidator {
    override fun validate(draft: ParsedEventDraft): ValidationResult {
        val findings = mutableListOf<ValidationFinding>()
        val family = draft.messageFamily

        if (family.isFinancialFamily) {
            findings += validateFinancialStructure(draft, family)
        }

        if (family == MessageFamily.PURCHASE && draft.merchant.isNullOrBlank()) {
            findings += ValidationFinding(
                code = "V-008",
                message = "Merchant is missing on purchase; optional but noted",
                severity = ValidationSeverity.WARNING,
            )
        }

        findings += validateReferenceShapes(draft)
        findings += validateOccurredAt(draft)
        findings += validateConflictingFacts(draft, family)
        findings += validateAmountProvenance(draft)

        if (draft.parseStatus == ParseStatus.SUCCESS && findings.any { it.severity == ValidationSeverity.ERROR }) {
            findings += ValidationFinding(
                code = "STATUS_CONFLICT",
                message = "ParseStatus.SUCCESS is incompatible with validation errors",
                severity = ValidationSeverity.ERROR,
            )
        }

        return ValidationResult(findings)
    }

    private fun validateFinancialStructure(draft: ParsedEventDraft, family: MessageFamily): List<ValidationFinding> {
        val findings = mutableListOf<ValidationFinding>()
        val amount = draft.amount
        if (amount == null) {
            findings += finding("V-009", "Required amount is missing for financial family $family")
        } else if (amount.amount.signum() <= 0) {
            findings += finding("V-010", "Financial amount must be positive, was ${amount.amount.toPlainString()}")
        }

        val allowed = FINANCIAL_FAMILY_DIRECTIONS.getValue(family)
        val direction = draft.direction
        if (direction == null || direction !in allowed) {
            findings += finding("V-011", "Direction $direction is inconsistent with family $family (expected $allowed)")
        }

        val score = draft.confidence.score
        if (score < policy.minFinancialConfidence) {
            findings += finding(
                "V-012",
                "Classification confidence $score is below the automatic-use minimum ${policy.minFinancialConfidence}",
            )
        }
        return findings
    }

    private fun validateReferenceShapes(draft: ParsedEventDraft): List<ValidationFinding> {
        val findings = mutableListOf<ValidationFinding>()
        draft.cardRef?.last4?.let { last4 ->
            if (!SUFFIX_SHAPE.matches(last4)) {
                findings += finding("V-013", "Card suffix '$last4' is not four digits")
            }
        }
        listOfNotNull(draft.sourceAccountRef?.maskedNumber, draft.destinationAccountRef?.maskedNumber)
            .filterNot(SUFFIX_SHAPE::matches)
            .forEach { masked -> findings += finding("V-014", "Account suffix '$masked' is not four digits") }
        return findings
    }

    private fun validateOccurredAt(draft: ParsedEventDraft): List<ValidationFinding> {
        val occurredAt = draft.details.occurredAtLocal ?: return emptyList()
        val latest = LocalDateTime.now(clock).plus(policy.maxFutureSkew)
        return if (occurredAt.isBefore(policy.earliestOccurredAtLocal) || occurredAt.isAfter(latest)) {
            listOf(finding("V-015", "Occurrence time $occurredAt is outside the plausible window"))
        } else {
            emptyList()
        }
    }

    private fun validateConflictingFacts(draft: ParsedEventDraft, family: MessageFamily): List<ValidationFinding> {
        val findings = mutableListOf<ValidationFinding>()
        val source = draft.sourceAccountRef
        if (source?.maskedNumber != null && source == draft.destinationAccountRef) {
            findings += finding("V-016", "Source and destination are the same account reference")
        }
        if (draft.purchaseChannel != null && family != MessageFamily.PURCHASE) {
            findings += finding("V-017", "Purchase channel ${draft.purchaseChannel} conflicts with family $family")
        }
        return findings
    }

    private fun validateAmountProvenance(draft: ParsedEventDraft): List<ValidationFinding> {
        val selected = draft.selectedAmount
        return when {
            draft.amount == null || (selected == null && draft.amountCandidates.isEmpty()) -> emptyList()
            selected == null -> listOf(finding("V-006", "Transaction amount lacks extraction provenance"))
            selected.sourceKind == AmountSourceKind.OTHER ->
                listOf(finding("V-006", "Amount not associated with a strong amount label"))
            else -> emptyList()
        }
    }

    private fun finding(code: String, message: String) = ValidationFinding(
        code = code,
        message = message,
        severity = ValidationSeverity.ERROR,
    )

    private companion object {
        private val SUFFIX_SHAPE = Regex("""[0-9]{4}""")
    }
}
