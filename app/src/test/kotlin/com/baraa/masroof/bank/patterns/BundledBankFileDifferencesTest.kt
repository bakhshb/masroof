package com.baraa.masroof.bank.patterns

import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * Five bank files repeat one set of rules. This lists every place a bank may differ from the Alinma file, so a word
 * added to one bank and forgotten in the others fails here: add it to all five, or write the difference down.
 */
class BundledBankFileDifferencesTest {
    @Test fun theFiveBankFilesDifferOnlyWhereItIsWrittenDown() {
        val rules = listOf("ALINMA", "BARQ", "EMIRATES_NBD", "SAB", "SNB").associateWith(::rules)
        // The card statement exists in two banks only, so Al Ahli's is compared with SAB's.
        val base = rules.getValue("SAB").filterKeys { it == "card-statement" } + rules.getValue("ALINMA")
        val found = (rules - "ALINMA").flatMap { (bank, own) ->
            (base.keys - own.keys).map { "$bank $it missing" } + (own.keys - base.keys).map { "$bank $it added" } +
                own.filterKeys(base::containsKey).flatMap { (name, rule) ->
                    differences(base.getValue(name), rule).map { "$bank $name $it" }
                }
        }
        assertEquals(ALLOWED.trimIndent().lines().sorted().joinToString("\n"), found.sorted().joinToString("\n"))
    }

    /** Rule name without the bank's own prefix, to every word list and value in the rule by its path. */
    private fun rules(bank: String): Map<String, Map<String, List<String>>> {
        val file = File("src/main/assets/bank-patterns/BANK_$bank.patterns.json")
        val patterns = Json.parseToJsonElement(file.readText()).jsonObject.getValue("banks").jsonArray.single()
            .jsonObject.getValue("patterns").jsonArray.map { it.jsonObject }
        return patterns.associate { pattern ->
            val id = pattern.getValue("id").jsonPrimitive.content
            id.substringAfter('.') to buildMap { flatten(JsonObject(pattern - "sender"), "", id, this) }
        }
    }

    private fun flatten(value: JsonElement, path: String, id: String, into: MutableMap<String, List<String>>) {
        when {
            value is JsonObject -> value.forEach { (key, child) -> flatten(child, "$path/$key", id, into) }
            value is JsonArray && value.any { it !is JsonPrimitive } ->
                value.forEachIndexed { index, child -> flatten(child, "$path[$index]", id, into) }
            value is JsonArray -> into[path] = value.map { it.jsonPrimitive.content }
            else -> into[path] = listOf(value.jsonPrimitive.content.let { if (it == id) "own id" else it })
        }
    }

    private fun differences(base: Map<String, List<String>>, own: Map<String, List<String>>): List<String> =
        (base.keys + own.keys).flatMap { path ->
            val before = base[path].orEmpty()
            val after = own[path].orEmpty()
            val name = path.substringAfter("rules[0]/")
            when {
                before == after && (path in base) == (path in own) -> emptyList()
                before.toSet() == after.toSet() -> listOf("$name order")
                else -> (after - before.toSet()).map { "$name +$it" } + (before - after.toSet()).map { "$name -$it" }
            }
        }

    private companion object {
        /** `+` only this bank has the word, `-` only the others do. */
        const val ALLOWED = """
            BARQ bill labels/AMOUNT +فيزا
            BARQ bill labels/AMOUNT +مدى
            BARQ card-payment labels/AMOUNT +فيزا
            BARQ card-payment labels/AMOUNT +مدى
            BARQ card-statement missing
            BARQ fee labels/AMOUNT +فيزا
            BARQ fee labels/AMOUNT +مدى
            BARQ marketplace-purchase added
            BARQ purchase labels/AMOUNT +فيزا
            BARQ purchase labels/AMOUNT +مدى
            BARQ purchase labels/AVAILABLE_BALANCE -balance
            BARQ purchase labels/AVAILABLE_BALANCE -الرصيد
            BARQ purchase labels/AVAILABLE_BALANCE -الرصيد المتاح
            BARQ purchase labels/AVAILABLE_BALANCE -الرصيد المتبقي
            BARQ refund labels/AMOUNT +فيزا
            BARQ refund labels/AMOUNT +مدى
            BARQ transfer-in labels/AMOUNT +فيزا
            BARQ transfer-in labels/AMOUNT +مدى
            BARQ transfer-in labels/SOURCE_ACCOUNT +card number
            BARQ transfer-in labels/SOURCE_ACCOUNT +from a/c
            BARQ transfer-in labels/SOURCE_ACCOUNT +البطاقة
            BARQ transfer-in observations/amount.standalone +Credit transfer
            BARQ transfer-in observations/amount.standalone +incoming transfer
            BARQ transfer-in observations/amount.standalone +إيداع حوالة واردة
            BARQ transfer-in observations/amount.standalone +إيداع راتب
            BARQ transfer-in observations/amount.standalone +ايداع رواتب
            BARQ transfer-in observations/amount.standalone +حوالة داخلية واردة
            BARQ transfer-in observations/amount.standalone +حوالة واردة
            BARQ transfer-in observations/network.inter +Money Added to your Barq wallet
            BARQ transfer-in observations/network.inter +إضافة أموال لمحفظة
            BARQ transfer-in phrases +Money Added to your Barq wallet
            BARQ transfer-in phrases +إضافة أموال لمحفظة
            BARQ transfer-out labels/AMOUNT +فيزا
            BARQ transfer-out labels/AMOUNT +مدى
            BARQ transfer-out labels/DESTINATION_ACCOUNT +to a/c
            EMIRATES_NBD card-statement missing
            EMIRATES_NBD fee observations/label.suffix +fee charged
            EMIRATES_NBD fee observations/label.suffix +خصم رسوم
            EMIRATES_NBD fee observations/label.suffix +رسوم خدمة
            EMIRATES_NBD installment observations/label.suffix +loan repayment
            EMIRATES_NBD installment observations/label.suffix +خصم قسط تمويل
            EMIRATES_NBD installment observations/label.suffix +سداد قسط
            EMIRATES_NBD notice phrases +TAWARRUQ
            EMIRATES_NBD notice phrases +نود تذكيركم بإستحقاق قسط
            EMIRATES_NBD purchase labels/AVAILABLE_BALANCE +الصرف المتبقي
            EMIRATES_NBD purchase labels/AVAILABLE_BALANCE -الرصيد المتبقي
            SAB bill labels/CARD +باستخدام بطاقة الأول Visa Noon الائتمانية
            SAB bill labels/CARD +باستخدام بطاقة الاول VISA الائتمانية
            SAB purchase labels/CARD +باستخدام بطاقة الأول Visa Noon الائتمانية
            SAB purchase labels/CARD +باستخدام بطاقة الاول VISA الائتمانية
            SAB refund labels/CARD +باستخدام بطاقة الأول Visa Noon الائتمانية
            SAB refund labels/CARD +باستخدام بطاقة الاول VISA الائتمانية
            SAB withdrawal labels/CARD +باستخدام بطاقة الأول Visa Noon الائتمانية
            SAB withdrawal labels/CARD +باستخدام بطاقة الاول VISA الائتمانية
            SNB card-statement labels/CARD +تم اصدار الكشف الإلكتروني لبطاقتك الائتمانية
            SNB card-statement labels/CARD -تم إصدار كشف حساب بطاقة Mastercard الائتمانية
            SNB card-statement labels/CARD -تم إصدار كشف حساب بطاقة Visa Noon الائتمانية
            SNB card-statement labels/CARD -تم إصدار كشف حساب بطاقة Visa الائتمانية
            SNB card-statement observations/card.statement +الكشف
            SNB card-statement phrases +تم اصدار الكشف الإلكتروني لبطاقتك الائتمانية
            SNB card-statement phrases -تم إصدار كشف حساب بطاقة Mastercard الائتمانية
            SNB card-statement phrases -تم إصدار كشف حساب بطاقة Visa Noon الائتمانية
            SNB card-statement phrases -تم إصدار كشف حساب بطاقة Visa الائتمانية
            SNB purchase labels/AVAILABLE_BALANCE +الصرف المتبقي
            SNB purchase labels/AVAILABLE_BALANCE -الرصيد المتبقي
            SNB transfer-out labels/DESTINATION_ACCOUNT +ل
        """
    }
}
