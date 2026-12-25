package com.baraa.masroof.presentation.review

import com.baraa.masroof.R
import org.junit.Assert.assertEquals
import org.junit.Test

class ReviewReasonLabelsTest {
    /** Nothing writes some of these any more, but rows stored by earlier versions still hold them. */
    @Test
    fun storedParseReasons_keepTheirText() {
        assertEquals(R.string.review_reason_unsupported_format, ReviewReasonLabels.labelRes("unsupported_bank_message_format"))
        assertEquals(R.string.review_error_loan_source, ReviewReasonLabels.labelRes("loan_missing_source"))
        assertEquals(R.string.review_error_loan_source, ReviewReasonLabels.labelRes("loan_source_not_owned"))
        assertEquals(R.string.review_reason_invalid_parsed_event, ReviewReasonLabels.labelRes("invalid_parsed_event"))
        assertEquals(R.string.review_reason_parse_review_required, ReviewReasonLabels.labelRes("parse_partial"))
        assertEquals(R.string.review_reason_parse_review_required, ReviewReasonLabels.labelRes("parse_review_required"))
    }
}
