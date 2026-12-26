package com.baraa.masroof.domain.model

import java.text.Normalizer
import java.util.Locale

/**
 * Stable, conservative merchant grouping key. It intentionally does not infer aliases,
 * strip identifiers, or rewrite stored merchant labels.
 */
object MerchantNameNormalizer {
    fun key(name: String): String =
        Normalizer.normalize(name, Normalizer.Form.NFC)
            .trim()
            .replace(WHITESPACE, " ")
            .replace(SPACING_AROUND_SAFE_PUNCTUATION, "$1")
            .lowercase(Locale.ROOT)

    private val WHITESPACE = Regex("""\s+""")
    private val SPACING_AROUND_SAFE_PUNCTUATION = Regex("""\s*([,،._-])\s*""")
}
