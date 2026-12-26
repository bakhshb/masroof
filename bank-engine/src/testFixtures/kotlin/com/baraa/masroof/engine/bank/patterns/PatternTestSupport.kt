package com.baraa.masroof.engine.bank.patterns

import com.baraa.masroof.engine.bank.BankRuleSchema
import com.baraa.masroof.engine.bank.interpretation.SourceText

/** Test vocabulary: each literal rule as one role-profile pattern of a bank definition. */
fun BankRuleSchema.asMessagePatterns(bankId: String, senders: List<String>, displayName: String? = null) =
    BankMessagePatterns(bankId, senders, displayName, rules.map { rule ->
        SavedMessagePattern(rule.id, bankId, senders.first(), rule.family.name, parts = emptyList(),
            factContract = PatternFactContract(rule.family, rule.direction), roleProfile = copy(rules = listOf(rule)))
    })

/** The single pattern whose preview matches, or null when none or several do. */
fun uniqueMatch(patterns: List<SavedMessagePattern>, bankId: String, sender: String, body: String): Pair<SavedMessagePattern, Preview>? =
    patterns.mapNotNull { pattern -> pattern.preview(bankId, sender, body)?.let { pattern to it } }.singleOrNull()

/** One value of an example message and the field it fills. */
data class FieldChoice(val field: String, val start: Int, val end: Int, val ignored: Boolean = false)

/** A template pattern built from an example message, as versions that could be taught one stored it. */
fun taughtPattern(id: String, bankId: String, sender: String, label: String, body: String, choices: List<FieldChoice>): SavedMessagePattern {
    var cursor = 0
    val parts = buildList {
        choices.sortedBy { it.start }.forEach { choice ->
            val value = SourceText(body.substring(choice.start, choice.end)).text
            val kind = fieldKind(choice.field, value)
            add(StaticText(body.substring(cursor, choice.start)))
            add(FieldSlot(choice.field, kind, if (kind == FieldKind.DIGITS) value.length else 0, choice.ignored))
            cursor = choice.end
        }
        add(StaticText(body.substring(cursor)))
    }
    return SavedMessagePattern(id, bankId, sender, label, parts = parts).also { it.validate() }
}

private fun fieldKind(field: String, value: String): FieldKind {
    fun reads(kind: FieldKind) = value.matches(Regex(kind.pattern(value))) && kind.accepts(value)
    return when {
        field in setOf("amount", "available_balance", "outstanding_balance", "international_fee", "foreign_amount", "due_amount") &&
            reads(FieldKind.DECIMAL) -> FieldKind.DECIMAL
        value.matches(Regex("[0-9]+")) -> FieldKind.DIGITS
        reads(FieldKind.MONEY) -> FieldKind.MONEY
        else -> FieldKind.entries.firstOrNull { it.dateFormat != null && reads(it) } ?: FieldKind.TEXT
    }
}
