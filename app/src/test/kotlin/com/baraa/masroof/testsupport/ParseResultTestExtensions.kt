package com.baraa.masroof.testsupport

import com.baraa.masroof.parsing.model.ParseResult
import com.baraa.masroof.parsing.model.ParsedEventDetails

/** The details a parse produced. */
internal fun ParseResult.parsedDetails(): ParsedEventDetails = when (this) {
    is ParseResult.Success -> details
    is ParseResult.ReviewRequired -> details
    is ParseResult.NonFinancial -> details
}
