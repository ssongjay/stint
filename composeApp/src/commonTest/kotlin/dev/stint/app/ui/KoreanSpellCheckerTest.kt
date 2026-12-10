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
    fun `stale or composing drafts and oversized suggestions are left alone`() {
        val issue = SpellingIssue(0, 2, listOf("했다", "하였다"))
        assertNull(applySpellingSuggestion(TextFieldValue("했다"), "햇다", issue, "했다"))
        assertNull(applySpellingSuggestion(TextFieldValue("햇다", composition = TextRange(0, 1)), "햇다", issue, "했다"))
        val full = "햇다" + "x".repeat(JOURNAL_TEXT_LIMIT - 2)
        assertNull(applySpellingSuggestion(TextFieldValue(full), full, issue, "하였다"))
    }
}
