package dev.stint.app.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.stint.shared.JOURNAL_TEXT_LIMIT
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

private data class CheckedDraft(
    val text: String,
    val committedText: String,
    val issues: List<SpellingIssue>,
)

@Composable
internal fun JournalSpellingField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    onCorrection: (checkedText: String, issue: SpellingIssue, replacement: String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val checker = rememberKoreanSpellChecker()
    val text = value.text
    val committedText = remember(text, value.composition) { committedSpellingInput(value) }
    var result by remember { mutableStateOf<CheckedDraft?>(null) }
    var ignored by remember { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(text, committedText, enabled, checker) {
        if (!enabled || text.none { it in '가'..'힣' }) return@LaunchedEffect
        delay(450)
        val local = commonKoreanSpellingIssues(text)
        result = CheckedDraft(text, committedText, local)
        if (checker == null || committedText.none { it in '가'..'힣' }) return@LaunchedEffect
        val platform = try {
            checker.check(committedText)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            emptyList()
        }
        val committedIssues = platform.filter {
            text.regionMatches(it.start, committedText, it.start, it.endExclusive - it.start)
        }
        result = CheckedDraft(text, committedText, mergeSpellingIssues(text, local, committedIssues))
    }

    val issues = if (!enabled) emptyList() else result?.takeIf { it.text == text && it.committedText == committedText }
        ?.issues.orEmpty().filter { text.substring(it.start, it.endExclusive) !in ignored }
    val transformation = remember(text, issues) {
        VisualTransformation { input ->
            if (input.text != text || issues.isEmpty()) {
                return@VisualTransformation TransformedText(input, OffsetMapping.Identity)
            }
            val highlighted = buildAnnotatedString {
                append(input)
                for (issue in issues) {
                    if (issue.endExclusive <= input.length) {
                        addStyle(SpanStyle(color = ErrorRed, textDecoration = TextDecoration.Underline), issue.start, issue.endExclusive)
                    }
                }
            }
            TransformedText(highlighted, OffsetMapping.Identity)
        }
    }
    val selected = issues.firstOrNull { value.selection.end in it.start..it.endExclusive } ?: issues.firstOrNull()
    Column(Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = value,
            onValueChange = { if (it.text.length <= JOURNAL_TEXT_LIMIT) onValueChange(it) },
            modifier = modifier.fillMaxWidth(),
            label = { Text("있었던 일과 그때의 감정") },
            placeholder = { Text("무슨 일이 있었고, 어떤 기분이었나요?") },
            minLines = 4,
            maxLines = 8,
            supportingText = {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(if (checker == null) "기본 맞춤법 검사" else "맞춤법 검사")
                    Text("${text.length} / $JOURNAL_TEXT_LIMIT")
                }
            },
            visualTransformation = transformation,
            enabled = enabled,
        )
        if (selected != null) {
            val word = text.substring(selected.start, selected.endExclusive)
            Text(
                "맞춤법 제안 · $word",
                style = MaterialTheme.typography.labelMedium,
                color = InkMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                for (correction in selected.suggestions) {
                    TextButton(onClick = { onCorrection(text, selected, correction) }) { Text(correction) }
                }
                TextButton(onClick = { ignored = ignored + word }) { Text("무시", color = InkMuted) }
            }
        }
    }
}
