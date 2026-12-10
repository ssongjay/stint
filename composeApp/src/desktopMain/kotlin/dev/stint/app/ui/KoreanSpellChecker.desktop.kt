package dev.stint.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.coroutines.coroutineContext

@Composable
internal actual fun rememberKoreanSpellChecker(): KoreanSpellChecker? =
    remember { NativeKoreanSpellChecker.create() }

internal class NativeKoreanSpellChecker private constructor() : KoreanSpellChecker {
    override suspend fun check(text: String): List<SpellingIssue> {
        if (text.isBlank()) return emptyList()
        return withContext(Dispatchers.IO) {
            coroutineContext.ensureActive()
            val response = try {
                nativeCheck(text)
            } catch (_: LinkageError) {
                return@withContext emptyList()
            }
            coroutineContext.ensureActive()
            runCatching {
                Json.decodeFromString<List<NativeSpellingIssue>>(response).mapNotNull { issue ->
                    issue.takeIf {
                        it.start >= 0 &&
                            it.endExclusive in (it.start + 1)..text.length
                    }?.let {
                        SpellingIssue(it.start, it.endExclusive, it.suggestions.take(MAX_SUGGESTIONS))
                    }
                }.take(MAX_ISSUES)
            }.getOrDefault(emptyList())
        }
    }

    private external fun nativeCheck(text: String): String

    companion object {
        private const val MAX_ISSUES = 12
        private const val MAX_SUGGESTIONS = 5

        fun create(): NativeKoreanSpellChecker? =
            if (NativeKoreanSpellCheckerLibrary.available) NativeKoreanSpellChecker() else null
    }
}

@Serializable
private data class NativeSpellingIssue(
    val start: Int,
    val endExclusive: Int,
    val suggestions: List<String> = emptyList(),
)

private object NativeKoreanSpellCheckerLibrary {
    val available: Boolean = runCatching {
        val override = System.getProperty("stint.spellchecker.library").orEmpty()
        val library = if (override.isNotBlank()) {
            Path.of(override)
        } else {
            val resources = System.getProperty("compose.application.resources.dir")
                ?.takeIf(String::isNotBlank) ?: return@runCatching false
            Path.of(resources, "libStintKoreanSpellChecker.dylib")
        }
        if (!Files.isRegularFile(library)) return@runCatching false
        System.load(library.toAbsolutePath().toString())
        true
    }.getOrDefault(false)
}
