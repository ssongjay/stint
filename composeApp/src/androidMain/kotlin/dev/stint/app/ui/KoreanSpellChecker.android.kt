package dev.stint.app.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.view.textservice.SpellCheckerInfo
import android.view.textservice.SpellCheckerSession
import android.view.textservice.SuggestionsInfo
import android.view.textservice.TextInfo
import android.view.textservice.TextServicesManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

private const val SPELL_CHECK_TIMEOUT_MILLIS = 2_500L
private const val MAX_CHECKED_WORDS = 80
private const val MAX_SUGGESTIONS = 4

internal data class AndroidSpellingToken(
    val text: String,
    val start: Int,
    val endExclusive: Int,
)

internal fun androidSpellingTokens(text: String): List<AndroidSpellingToken> =
    HANGUL_WORD.findAll(text)
        .take(MAX_CHECKED_WORDS)
        .map { match ->
            AndroidSpellingToken(
                text = match.value,
                start = match.range.first,
                endExclusive = match.range.last + 1,
            )
        }
        .toList()

@Composable
internal actual fun rememberKoreanSpellChecker(): KoreanSpellChecker? {
    val context = LocalContext.current.applicationContext
    val checker = remember(context) { AndroidKoreanSpellChecker.create(context) }
    DisposableEffect(checker) {
        onDispose { checker?.close() }
    }
    return checker
}

private class AndroidKoreanSpellChecker private constructor() :
    KoreanSpellChecker,
    SpellCheckerSession.SpellCheckerSessionListener,
    AutoCloseable {

    private val requestMutex = Mutex()
    private val nextRequestId = AtomicInteger(1)
    private val pending = AtomicReference<PendingRequest?>()
    private val closed = AtomicBoolean(false)
    private lateinit var session: SpellCheckerSession

    override suspend fun check(text: String): List<SpellingIssue> {
        val tokens = androidSpellingTokens(text)
        if (tokens.isEmpty() || closed.get()) return emptyList()

        return requestMutex.withLock {
            if (closed.get()) return@withLock emptyList()
            val requestId = nextRequestId.getAndIncrement()
            val result = CompletableDeferred<List<SpellingIssue>>()
            val request = PendingRequest(requestId, tokens, result)
            check(pending.compareAndSet(null, request))
            try {
                @Suppress("DEPRECATION")
                session.getSuggestions(
                    tokens.mapIndexed { index, token -> TextInfo(token.text, requestId, index) }.toTypedArray(),
                    MAX_SUGGESTIONS,
                    false,
                )
                try {
                    withTimeout(SPELL_CHECK_TIMEOUT_MILLIS) { result.await() }
                } catch (_: TimeoutCancellationException) {
                    disable()
                    emptyList()
                } catch (cancelled: CancellationException) {
                    val callbackConsumed = withContext(NonCancellable) {
                        withTimeoutOrNull(SPELL_CHECK_TIMEOUT_MILLIS) {
                            result.await()
                            true
                        } ?: false
                    }
                    if (!callbackConsumed) disable()
                    throw cancelled
                }
            } finally {
                pending.compareAndSet(request, null)
            }
        }
    }

    override fun onGetSuggestions(results: Array<out SuggestionsInfo>?) {
        val request = pending.get() ?: return
        if (results == null) {
            request.result.complete(emptyList())
            return
        }
        val issues = results.mapNotNull { info ->
            if (info.cookie != request.id) return@mapNotNull null
            val token = request.tokens.getOrNull(info.sequence) ?: return@mapNotNull null
            val attributes = info.suggestionsAttributes
            val inDictionary = attributes and SuggestionsInfo.RESULT_ATTR_IN_THE_DICTIONARY != 0
            val looksLikeTypo = attributes and SuggestionsInfo.RESULT_ATTR_LOOKS_LIKE_TYPO != 0 ||
                attributes and SuggestionsInfo.RESULT_ATTR_HAS_RECOMMENDED_SUGGESTIONS != 0
            if (inDictionary || !looksLikeTypo) return@mapNotNull null
            val suggestions = (0 until info.suggestionsCount.coerceAtLeast(0))
                .mapNotNull { index -> info.getSuggestionAt(index)?.trim() }
                .filter { suggestion -> suggestion.isNotEmpty() && suggestion != token.text }
                .distinct()
                .take(3)
            if (suggestions.isEmpty()) null else SpellingIssue(token.start, token.endExclusive, suggestions)
        }.sortedBy(SpellingIssue::start)
        request.result.complete(issues)
    }

    override fun onGetSentenceSuggestions(results: Array<out android.view.textservice.SentenceSuggestionsInfo>?) = Unit

    override fun close() {
        disable()
        pending.getAndSet(null)?.result?.complete(emptyList())
    }

    private fun disable() {
        if (closed.compareAndSet(false, true) && this::session.isInitialized) {
            session.close()
        }
    }

    private data class PendingRequest(
        val id: Int,
        val tokens: List<AndroidSpellingToken>,
        val result: CompletableDeferred<List<SpellingIssue>>,
    )

    companion object {
        fun create(context: Context): AndroidKoreanSpellChecker? {
            // Android did not expose the selected-provider identity before API 31.
            // Without that identity, locality cannot be established, so the common
            // on-device fallback remains the checker on older devices.
            if (Build.VERSION.SDK_INT < 31) return null
            val manager = context.getSystemService(TextServicesManager::class.java) ?: return null
            val provider = manager.currentSpellCheckerInfo ?: return null
            if (!manager.isSpellCheckerEnabled || !provider.supportsKorean()) return null
            if (!provider.isDemonstrablyLocal(context.packageManager)) return null
            if (manager.currentSpellCheckerInfo?.id != provider.id) return null
            val checker = AndroidKoreanSpellChecker()
            @Suppress("DEPRECATION")
            val session = manager.newSpellCheckerSession(null, Locale.KOREAN, checker, false) ?: return null
            checker.session = session
            return checker
        }
    }
}

private fun SpellCheckerInfo.supportsKorean(): Boolean =
    (0 until subtypeCount).any { index ->
        val subtype = getSubtypeAt(index)
        val languageTag = if (Build.VERSION.SDK_INT >= 21) subtype.languageTag else ""
        @Suppress("DEPRECATION")
        val locale = languageTag.takeIf(String::isNotBlank) ?: subtype.locale
        Locale.forLanguageTag(locale.replace('_', '-')).language == Locale.KOREAN.language
    }

private fun SpellCheckerInfo.isDemonstrablyLocal(packageManager: PackageManager): Boolean {
    val packageInfo = runCatching {
        if (Build.VERSION.SDK_INT >= 33) {
            packageManager.getPackageInfo(
                packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS)
        }
    }.getOrNull() ?: return false
    return Manifest.permission.INTERNET !in packageInfo.requestedPermissions.orEmpty() &&
        packageManager.checkPermission(Manifest.permission.INTERNET, packageName) == PackageManager.PERMISSION_DENIED
}

private val HANGUL_WORD = Regex("[가-힣]+")
