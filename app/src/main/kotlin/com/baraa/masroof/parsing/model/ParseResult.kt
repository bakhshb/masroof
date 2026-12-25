package com.baraa.masroof.parsing.model

import com.baraa.masroof.domain.model.Confidence
import com.baraa.masroof.domain.model.ParseStatus
import com.baraa.masroof.domain.model.ParsedEvent
import com.baraa.masroof.parsing.validator.ValidationFinding

/**
 * Explicit parse outcome. Expected SMS failures must not rely on exceptions.
 *
 * Every outcome carries its [event], whose [ParsedEvent.parseStatus] agrees with the sealed variant.
 * Does not encode ownership, self-transfer, expense/income, or net-worth meaning.
 *
 * [ParsedEventDetails] carries typed parse-time facts (reference, balances, biller,
 * local timestamp) that are not on [ParsedEvent].
 */
sealed interface ParseResult {
    val event: ParsedEvent

    data class Success(
        override val event: ParsedEvent,
        val details: ParsedEventDetails = ParsedEventDetails(),
    ) : ParseResult {
        init {
            require(event.parseStatus == ParseStatus.SUCCESS) {
                "ParseResult.Success requires event.parseStatus == SUCCESS, was ${event.parseStatus}"
            }
        }
    }

    data class ReviewRequired(
        val draft: ParsedEventDraft?,
        override val event: ParsedEvent,
        val findings: List<ValidationFinding>,
        val reasons: List<String>,
        val details: ParsedEventDetails = ParsedEventDetails(),
    ) : ParseResult {
        init {
            require(event.parseStatus == ParseStatus.REVIEW_REQUIRED) {
                "ParseResult.ReviewRequired event must have parseStatus REVIEW_REQUIRED, was ${event.parseStatus}"
            }
        }
    }

    data class NonFinancial(
        val reason: String,
        val confidence: Confidence? = null,
        override val event: ParsedEvent,
        val details: ParsedEventDetails = ParsedEventDetails(),
    ) : ParseResult {
        init {
            require(event.parseStatus == ParseStatus.NON_FINANCIAL) {
                "ParseResult.NonFinancial event must have parseStatus NON_FINANCIAL, was ${event.parseStatus}"
            }
        }
    }
}
