package com.baraa.masroof.engine.bank.patterns

import com.baraa.masroof.engine.bank.interpretation.SourceText

/** Whether a text shows an amount with its currency. Never a bank, field role, ownership or financial authority. */
object MoneyMention {
    private val date = "(?:[0-9]{4}[-/][0-9]{1,2}[-/][0-9]{1,2}|[0-9]{1,2}[-/][0-9]{1,2}[-/](?:[0-9]{4}|[0-9]{2}))"
    private val time = "[0-9]{1,2}:[0-9]{2}(?::[0-9]{2})?"
    private val timestamp = Regex("(?<![0-9])(?:$date[t ]+$time|$time +$date)(?![0-9:])")
    private val dateOnly = Regex("(?<![0-9])$date(?![0-9])")
    private val masked = Regex("(?<![\\p{L}\\p{N}_])(?:\\*+[a-z0-9]+|x+[0-9][a-z0-9]*)(?![\\p{L}\\p{N}_])")
    private val currency = "(?:sar|sr|usd|eur|gbp|ريال(?: سعودي)?|ر\\.س\\.?|[$€£])"
    private val magnitude = "[+\\-−]?[0-9]+(?:[.,][0-9]+)*"
    private val money = Regex("(?<![\\p{L}\\p{N}_.,+\\-−])(?:$currency *$magnitude|$magnitude *$currency)(?![\\p{L}\\p{N}_]|[.,][0-9])")

    fun isIn(body: String): Boolean {
        if (body.length !in 1..4096) return false
        val text = SourceText(body).text
        // Protect whole tokens: a timestamp must not supply an amount, nor a masked reference lose its prefix.
        val taken = mutableListOf<IntRange>()
        fun free(pattern: Regex) = pattern.findAll(text).map { it.range }.filter { range ->
            range.last - range.first < 160 && taken.none { it.first <= range.last && range.first <= it.last }
        }
        for (pattern in listOf(timestamp, dateOnly, masked)) taken += free(pattern).toList()
        return free(money).any()
    }
}
