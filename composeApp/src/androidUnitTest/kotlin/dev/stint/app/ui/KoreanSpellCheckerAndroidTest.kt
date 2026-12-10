package dev.stint.app.ui

import kotlin.test.Test
import kotlin.test.assertEquals

class KoreanSpellCheckerAndroidTest {
    @Test
    fun koreanWordsKeepUtf16OffsetsUsedByComposeTextFields() {
        val text = "🙂 오늘 과제를 햇다. AI는 그대로"

        val tokens = androidSpellingTokens(text)

        assertEquals(listOf("오늘", "과제를", "햇다", "는", "그대로"), tokens.map(AndroidSpellingToken::text))
        tokens.forEach { token ->
            assertEquals(token.text, text.substring(token.start, token.endExclusive))
        }
    }

    @Test
    fun checkerBoundsTheAmountOfWorkForLongDrafts() {
        val text = List(120) { "기록" }.joinToString(" ")

        assertEquals(80, androidSpellingTokens(text).size)
    }
}
