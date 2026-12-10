package dev.stint.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.stint.shared.JOURNAL_TEXT_LIMIT

/** Offsets are UTF-16 indices in the exact draft that was checked. */
internal data class SpellingIssue(
    val start: Int,
    val endExclusive: Int,
    val suggestions: List<String>,
)

internal fun interface KoreanSpellChecker {
    suspend fun check(text: String): List<SpellingIssue>
}

@Composable
internal expect fun rememberKoreanSpellChecker(): KoreanSpellChecker?

private val KoreanWord = Regex("[가-힣]+")

// Conservative word-level help when a Korean system spell checker is unavailable offline.
private val CommonKoreanTypos = mapOf(
    "햇다" to "했다",
    "햇어요" to "했어요",
    "햇습니다" to "했습니다",
    "햇는데" to "했는데",
    "햇고" to "했고",
    "햇어" to "했어",
    "햇다가" to "했다가",
    "햇으면" to "했으면",
    "됬다" to "됐다",
    "됬어요" to "됐어요",
    "됬습니다" to "됐습니다",
    "됬는데" to "됐는데",
    "됬고" to "됐고",
    "안됬다" to "안됐다",
    "안됬어요" to "안 됐어요",
    "잘됬다" to "잘됐다",
    "되요" to "돼요",
    "되서" to "돼서",
    "안되요" to "안 돼요",
    "않되요" to "안 돼요",
    "어떻해" to "어떡해",
    "어떻하지" to "어떡하지",
    "몇일" to "며칠",
    "웬지" to "왠지",
    "왠만하면" to "웬만하면",
    "왠만한" to "웬만한",
    "오랫만에" to "오랜만에",
    "오랫만이다" to "오랜만이다",
    "할께" to "할게",
    "갈께" to "갈게",
    "할려고" to "하려고",
)

internal fun commonKoreanSpellingIssues(text: String): List<SpellingIssue> =
    KoreanWord.findAll(text).mapNotNull { match ->
        CommonKoreanTypos[match.value]?.let { replacement ->
            SpellingIssue(match.range.first, match.range.last + 1, listOf(replacement))
        }
    }.toList()

/** Hide the unfinished word from system spell checkers without shifting visible offsets. */
internal fun committedSpellingInput(value: TextFieldValue): String {
    val text = value.text
    val composition = value.composition?.takeUnless { it.collapsed } ?: return text
    var start = composition.min
    var end = composition.max
    while (start > 0 && text[start - 1].isLetterOrDigit()) start--
    while (end < text.length && text[end].isLetterOrDigit()) end++
    return text.replaceRange(start, end, " ".repeat(end - start))
}

internal fun mergeSpellingIssues(
    text: String,
    local: List<SpellingIssue>,
    platform: List<SpellingIssue>,
): List<SpellingIssue> {
    val accepted = mutableListOf<SpellingIssue>()
    for (issue in local + platform) {
        if (!issue.fits(text)) continue
        if (accepted.any { issue.start < it.endExclusive && it.start < issue.endExclusive }) continue
        val word = text.substring(issue.start, issue.endExclusive)
        val suggestions = issue.suggestions.asSequence()
            .filter { it.length <= 80 && it.isNotBlank() && it != word && '\n' !in it && '\r' !in it }
            .distinct()
            .take(3)
            .toList()
        if (suggestions.isNotEmpty()) accepted += issue.copy(suggestions = suggestions)
    }
    return accepted.sortedBy(SpellingIssue::start)
}

private fun SpellingIssue.fits(text: String): Boolean =
    start in 0 until endExclusive && endExclusive <= text.length &&
        text.getOrNull(start)?.isLowSurrogate() != true && text.getOrNull(endExclusive)?.isLowSurrogate() != true

internal fun applySpellingSuggestion(
    value: TextFieldValue,
    checkedText: String,
    issue: SpellingIssue,
    replacement: String,
): TextFieldValue? {
    if (value.text != checkedText || !issue.fits(checkedText) ||
        replacement !in issue.suggestions
    ) return null
    val corrected = checkedText.replaceRange(issue.start, issue.endExclusive, replacement)
    if (corrected.length > JOURNAL_TEXT_LIMIT) return null
    val caret = TextRange(issue.start + replacement.length)
    val composition = value.composition?.takeUnless { it.collapsed }
        ?: return TextFieldValue(corrected, selection = caret)
    if (issue.start <= composition.min && issue.endExclusive >= composition.max) {
        // An explicit correction of the composing word commits the new spelling.
        return TextFieldValue(corrected, selection = caret)
    }
    if (issue.start < composition.max && composition.min < issue.endExclusive) return null

    val delta = replacement.length - (issue.endExclusive - issue.start)
    fun shift(offset: Int): Int = when {
        offset >= issue.endExclusive -> offset + delta
        offset > issue.start -> caret.end
        else -> offset
    }
    return TextFieldValue(
        corrected,
        selection = TextRange(shift(value.selection.start), shift(value.selection.end)),
        composition = TextRange(shift(composition.start), shift(composition.end)),
    )
}
