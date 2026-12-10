package dev.stint.app.ui

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.stint.shared.JOURNAL_TEXT_LIMIT
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class KoreanSpellCheckerTest {
    @Test
    fun `local suggestions identify complete Korean words at UTF-16 offsets`() {
        val text = "🙂 과제를 햇다. 몇일 뒤에도 햇다."
        val found = commonKoreanSpellingIssues(text)
        assertEquals(listOf("햇다", "몇일", "햇다"), found.map { text.substring(it.start, it.endExclusive) })
        assertEquals(listOf("했다", "며칠", "했다"), found.map { it.suggestions.single() })
        assertEquals(text.indexOf("햇다"), found.first().start)
        assertEquals(emptyList(), commonKoreanSpellingIssues("이미 했다. 준비가 됐다."))
    }

    @Test
    fun `merging ignores duplicate ranges unchanged suggestions and invalid offsets`() {
        val local = SpellingIssue(3, 5, listOf("했다"))
        val issues = mergeSpellingIssues(
            "🙂 햇다. 맞춤법",
            listOf(local),
            listOf(
                SpellingIssue(0, 1, listOf("x")),
                SpellingIssue(3, 5, listOf("하였다")),
                SpellingIssue(7, 10, listOf("맞춤법", "맞는 말", "맞는 말", "여러\n줄")),
                SpellingIssue(9, 200, listOf("x")),
            ),
        )
        assertEquals(listOf(local, SpellingIssue(7, 10, listOf("맞는 말"))), issues)
    }

    @Test
    fun `accepting a suggestion replaces one occurrence and moves the selection`() {
        val text = "햇다. 햇다."
        val selected = commonKoreanSpellingIssues(text).last()
        val value = applySpellingSuggestion(TextFieldValue(text), text, selected, "했다")
        assertEquals(TextFieldValue("햇다. 했다.", selection = TextRange(6)), value)
    }

    @Test
    fun `stale and oversized suggestions are left alone`() {
        val issue = SpellingIssue(0, 2, listOf("했다", "하였다"))
        assertNull(applySpellingSuggestion(TextFieldValue("했다"), "햇다", issue, "했다"))
        val full = "햇다" + "x".repeat(JOURNAL_TEXT_LIMIT - 2)
        assertNull(applySpellingSuggestion(TextFieldValue(full), full, issue, "하였다"))
    }

    @Test
    fun `system checker sees committed words in the same UTF-16 positions`() {
        val value = TextFieldValue("🙂 몇일 햇다 다짐", composition = TextRange(8, 7))
        assertEquals("🙂 몇일    다짐", committedSpellingInput(value))
        assertEquals(listOf("며칠", "했다"), commonKoreanSpellingIssues(value.text).map { it.suggestions.single() })
    }

    @Test
    fun `explicit correction can finish the whole composing word`() {
        val value = TextFieldValue("햇다", selection = TextRange(2), composition = TextRange(1, 2))
        val issue = commonKoreanSpellingIssues(value.text).single()
        assertEquals(TextFieldValue("했다", selection = TextRange(2)), applySpellingSuggestion(value, value.text, issue, "했다"))
        val overlapping = TextFieldValue("햇다가", composition = TextRange(1, 3))
        assertNull(applySpellingSuggestion(overlapping, overlapping.text, issue, "했다"))
    }

    @Test
    fun `correcting an earlier word preserves the current composition and caret`() {
        val value = TextFieldValue("안되요 지금", selection = TextRange(6), composition = TextRange(5, 6))
        val issue = commonKoreanSpellingIssues(value.text).single()
        val corrected = applySpellingSuggestion(value, value.text, issue, "안 돼요")
        assertEquals(TextFieldValue("안 돼요 지금", selection = TextRange(7), composition = TextRange(6, 7)), corrected)
    }
}
