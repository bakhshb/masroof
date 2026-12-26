package com.baraa.masroof.testsupport

import com.baraa.masroof.engine.bank.patterns.taughtPattern
import com.baraa.masroof.application.patterns.MessagePatternsWorkflow
import com.baraa.masroof.application.patterns.PatternOperation
import com.baraa.masroof.engine.bank.patterns.FieldChoice
import com.baraa.masroof.engine.bank.patterns.SavedMessagePattern

/** Stores a pattern the way versions that could be taught one left it: switched off and without financial approval. */
suspend fun MessagePatternsWorkflow.storeTaughtPattern(bankId: String, sender: String, operation: PatternOperation, body: String,
    fields: List<Pair<String, String>>, id: String = "taught"): SavedMessagePattern {
    val pattern = taughtPattern(id, bankId, sender, operation.name, body, fields.map { (field, value) ->
        body.indexOf(value).let { FieldChoice(field, it, it + value.length) }
    }).copy(enabled = false)
    val current = load()
    saveBank(current.generation, current.banks.single { it.bankId == bankId }.copy(patterns = listOf(pattern)))
    return pattern
}
