package dev.stint.app.ui

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NativeKoreanSpellCheckerTest {
    @Test
    fun koreanTypoUsesUtf16OffsetsAndOffersTheNativeCorrection() = runBlocking {
        if (!System.getProperty("os.name").startsWith("Mac")) return@runBlocking
        val checker = assertNotNull(NativeKoreanSpellChecker.create())
        val text = "오늘 과제를 햇다."

        val issue = assertNotNull(checker.check(text).firstOrNull { text.substring(it.start, it.endExclusive) == "햇다" })

        assertEquals(7, issue.start)
        assertEquals(9, issue.endExclusive)
        assertTrue("했다" in issue.suggestions)
    }
}
