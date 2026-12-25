package com.baraa.masroof.parsing.validator

/**
 * Aggregated validation outcome for a parse draft/event.
 *
 * [isAcceptableForAutomaticUse] is the automation firewall: a financial draft with any
 * ERROR finding is finalized as REVIEW_REQUIRED, never SUCCESS. Warnings never block.
 */
data class ValidationResult(
    val findings: List<ValidationFinding>,
) {
    val errors: List<ValidationFinding>
        get() = findings.filter { it.severity == ValidationSeverity.ERROR }

    val isAcceptableForAutomaticUse: Boolean
        get() = errors.isEmpty()

    /** Human-readable reasons for the review row when automatic use is blocked. */
    val reviewReasons: List<String>
        get() = errors.map { it.message }
}
