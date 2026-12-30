package com.kruxsys.klex.ui.common

import org.junit.Assert.assertEquals
import org.junit.Test

class CardSizesTest {
    @Test
    fun wideCardsKeepTheirSizeWhereTwoFit() {
        assertEquals(3 to 1f, CardSizes.fit(widthPx = 850, cardPx = 256, gapPx = 16, scale = 1f))
        assertEquals(4 to 0.75f, CardSizes.fit(widthPx = 850, cardPx = 256, gapPx = 16, scale = 0.75f))
    }

    @Test
    fun aPhoneGetsTwoSmallerOnes() {
        val (columns, scale) = CardSizes.fit(widthPx = 360, cardPx = 200, gapPx = 8, scale = 1f)
        assertEquals(2, columns)
        assertEquals(360f, columns * (200 * scale + 8), 0.01f)
    }
}
