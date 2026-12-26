package com.baraa.masroof.presentation.dashboard

import org.junit.Assert.assertEquals
import org.junit.Test

class TransactionPreviewSubtitleTest {
    @Test
    fun typeIsDroppedOnlyWhenTheTitleAlreadySaysItAndACardRemains() {
        assertEquals("Mada ···8405", previewSubtitle("Cash withdrawal", "Cash withdrawal", "Mada ···8405"))
        assertEquals("Purchase · Card ···7384", previewSubtitle("Keeta", "Purchase", "Card ···7384"))
        assertEquals("Cash withdrawal", previewSubtitle("Cash withdrawal", "Cash withdrawal", null))
    }
}
