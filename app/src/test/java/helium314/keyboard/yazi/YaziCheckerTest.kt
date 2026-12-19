package helium314.keyboard.yazi

import helium314.keyboard.yazi.checker.YaziChecker
import helium314.keyboard.yazi.checker.YaziIssue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure JVM tests for the Yazı checker core — small in-memory dictionary
 * fixture, no Robolectric, no Android. Frequencies mirror the real
 * az.combined scale (30 / 126 / 158 / 190 / 222 / 254).
 */
class YaziCheckerTest {

    private val fixture = mapOf(
        "kitabxana" to 190, "kitab" to 190, "məktəb" to 190, "məktəbdə" to 190,
        "görüşdüm" to 158, "gördüm" to 158, "müəllim" to 190, "azərbaycan" to 254,
        "salam" to 158, "dünya" to 222, "gözəl" to 190, "qızıl" to 190, "çay" to 190,
        "iş" to 222, "içəri" to 158, "insan" to 222, "amma" to 222, "məsələn" to 190,
        "çox" to 222, "yaxşı" to 222, "gəldi" to 190, "getdi" to 158, "mən" to 254,
        "mənə" to 222, "bu" to 254, "bir" to 254, "ev" to 190, "su" to 190,
        "və" to 254, "nə" to 222, "da" to 254, "də" to 254, "ilə" to 254,
        "üçün" to 254, "böyük" to 222, "kiçik" to 190, "yeni" to 222, "dost" to 190,
        "şəhər" to 190, "gün" to 222, "var" to 222, "yaz" to 190, "aç" to 190,
        "qiymət" to 190, "manat" to 190, "şair" to 190, "gəncəvi" to 158,
        "ışıq" to 190, "o" to 254,
    )

    private val checker = YaziChecker(fixture)

    private fun spellingIssues(text: String) =
        checker.checkText(text).filter { it.type == YaziIssue.Type.SPELLING }

    private fun punctuationIssues(text: String) =
        checker.checkText(text).filter { it.type == YaziIssue.Type.PUNCTUATION }

    // ------------------------------------------------------------------
    // Spelling: restoration, digraphs, edit distance
    // ------------------------------------------------------------------

    @Test fun editDistanceTypo() {
        val issues = checker.checkWord("kitabxna")
        assertEquals(1, issues.size)
        assertEquals("kitabxana", issues[0].replacement)
        assertEquals(YaziIssue.Type.SPELLING, issues[0].type)
        assertEquals(0, issues[0].start)
        assertEquals(8, issues[0].end)
        assertTrue(issues[0].confidence >= 0.75)
    }

    @Test fun specialLetterRestoration() {
        assertEquals("məktəb", checker.checkWord("mekteb")[0].replacement)
        assertEquals("gözəl", checker.checkWord("gozel")[0].replacement)
        assertEquals("qızıl", checker.checkWord("qizil")[0].replacement)
        // Restoration also works when some special letters are already typed.
        assertEquals("gözəl", checker.checkWord("gözel")[0].replacement)
        assertTrue(checker.checkWord("mekteb")[0].confidence >= 0.85)
    }

    @Test fun digraphRestoration() {
        assertEquals("görüşdüm", checker.checkWord("gorushdum")[0].replacement)
        assertEquals("çay", checker.checkWord("chay")[0].replacement)
    }

    @Test fun correctWordsUnchanged() {
        assertTrue(checker.checkWord("müəllim").isEmpty())
        assertTrue(checker.checkWord("azərbaycan").isEmpty())
        assertTrue(checker.checkWord("Azərbaycan", sentenceStart = true).isEmpty())
        assertTrue(checker.checkText("Müəllim məktəbdədir.").isEmpty())
    }

    @Test fun morphologyRescueAcceptsInflectedForms() {
        // kitab + lar + ım + ızdan style chains reduce to a known stem.
        assertTrue(checker.checkWord("kitablarımdan").isEmpty())
        assertTrue(checker.checkWord("məktəbə").isEmpty())
        assertTrue(checker.checkWord("yaxşıdır").isEmpty())
    }

    @Test fun unknownGibberishIsLowConfidenceOnly() {
        val issues = checker.checkWord("qzxvbn")
        assertTrue(issues.all { it.confidence <= 0.5 && it.replacement == null })
    }

    @Test fun suggestionsAreRankedAndCaseMatched() {
        assertEquals("məktəb", checker.suggestions("mekteb").first())
        assertEquals("Məktəb", checker.suggestions("Mekteb").first())
        assertEquals("kitabxana", checker.suggestions("kitabxna").first())
        assertTrue(checker.suggestions("məktəb").isEmpty()) // known word
    }

    // ------------------------------------------------------------------
    // Name safety — the critical policy
    // ------------------------------------------------------------------

    @Test fun namesUnchangedMidSentence() {
        assertTrue(checker.checkWord("Ibrahim").isEmpty())
        assertTrue(checker.checkWord("Felix").isEmpty())
        assertTrue(spellingIssues("Mən Ibrahim və Felix ilə görüşdüm.").isEmpty())
    }

    @Test fun namesUnchangedAtSentenceStart() {
        assertTrue(checker.checkWord("Ibrahim", sentenceStart = true).isEmpty())
        assertTrue(checker.checkWord("Felix", sentenceStart = true).isEmpty())
        assertTrue(spellingIssues("Ibrahim və Felix gəldi.").isEmpty())
    }

    @Test fun sentenceStartRestorationAllowed() {
        val issues = checker.checkWord("Mekteb", sentenceStart = true)
        assertEquals(1, issues.size)
        assertEquals("Məktəb", issues[0].replacement)
        assertEquals(
            "Məktəb",
            spellingIssues("Mekteb böyükdür.").single().replacement,
        )
    }

    @Test fun capitalizedTypoMidSentenceNotFlagged() {
        // Deliberate trade-off: could be a name, so we stay silent.
        assertTrue(checker.checkWord("Mekteb", sentenceStart = false).isEmpty())
        assertTrue(spellingIssues("Bu Mekteb böyükdür.").isEmpty())
        // Edit-distance guesses never flag a capitalised word, even at
        // sentence start ("Kitabxna" might be a name we don't know).
        assertTrue(checker.checkWord("Kitabxna", sentenceStart = true).isEmpty())
        assertTrue(checker.suggestions("Ibrahim").isEmpty())
        assertTrue(checker.suggestions("Felix").isEmpty())
    }

    @Test fun allCapsDigitsApostropheHyphenSkipped() {
        assertTrue(checker.checkWord("MEKTEB").isEmpty())
        assertTrue(checker.checkWord("NASA").isEmpty())
        assertTrue(checker.checkWord("1834cü").isEmpty())
        assertTrue(checker.checkWord("Nizami'nin").isEmpty())
        assertTrue(checker.checkWord("ab-hava").isEmpty())
        assertTrue(checker.checkWord("iPhone").isEmpty())
    }

    @Test fun shortWordsOnlyExactRestoration() {
        assertEquals("iş", checker.checkWord("is")[0].replacement)
        assertTrue(checker.checkWord("su").isEmpty()) // known
        assertTrue(checker.checkWord("zz").isEmpty()) // no restoration, no flag
        assertTrue(checker.checkWord("a").isEmpty())
    }

    @Test fun personalDictionaryWordsKnown() {
        val withPersonal = YaziChecker(fixture, personalWords = setOf("miksd", "Bratva"))
        assertTrue(withPersonal.checkWord("miksd").isEmpty())
        assertTrue(withPersonal.knows("bratva"))
        assertTrue(withPersonal.knows("MƏKTƏB"))
        assertTrue(checker.knows("məktəb"))
        assertTrue(!checker.knows("mekteb"))
    }

    // ------------------------------------------------------------------
    // Punctuation rules
    // ------------------------------------------------------------------

    @Test fun doubleSpace() {
        val issues = punctuationIssues("Salam  dünya.")
        assertEquals(1, issues.size)
        assertEquals(" ", issues[0].replacement)
        assertEquals("  ", issues[0].original)
    }

    @Test fun spaceBeforePunctuation() {
        val issues = punctuationIssues("Salam , dünya.")
        assertEquals(1, issues.size)
        assertEquals(",", issues[0].replacement)
        assertEquals(" ,", issues[0].original)
    }

    @Test fun missingSpaceAfterPunctuation() {
        val issues = punctuationIssues("Salam,dünya.")
        assertEquals(1, issues.size)
        assertEquals(", d", issues[0].replacement)
    }

    @Test fun repeatedPunctuation() {
        assertEquals("!", punctuationIssues("Salam!!").single().replacement)
        assertEquals(".", punctuationIssues("Salam..").single().replacement)
        assertEquals("...", punctuationIssues("Salam....").single().replacement)
    }

    @Test fun ellipsisPreserved() {
        assertTrue(punctuationIssues("Salam... dünya.").isEmpty())
    }

    @Test fun sentenceCapitalizationAzerbaijaniCasing() {
        // i -> İ (not I), ı -> I (not İ)
        val issues = punctuationIssues("Bu iş çoxdur. insan gəldi.")
        assertEquals("İnsan", issues.single().replacement)
        val issues2 = punctuationIssues("Bu ev böyükdür. ışıq var.")
        assertEquals("Işıq", issues2.single().replacement)
        // Text start counts as sentence start.
        assertEquals("Salam", punctuationIssues("salam dünya.").single().replacement)
    }

    @Test fun decimalAndInitialGuards() {
        assertTrue(punctuationIssues("Qiymət 3.14 manatdır.").isEmpty())
        assertTrue(checker.checkText("N. Gəncəvi böyük şairdir.").isEmpty())
    }

    @Test fun commaBeforeConjunctionSuggestion() {
        val issues = punctuationIssues("Mən gəldim amma o getdi.")
        assertEquals(1, issues.size)
        assertEquals(", amma", issues[0].replacement)
        assertTrue(issues[0].confidence < 0.85) // suggestion, not error
        // Already has the comma: no suggestion.
        assertTrue(punctuationIssues("Mən gəldim, amma o getdi.").isEmpty())
    }

    @Test fun commaAfterOpenerSuggestion() {
        val issues = punctuationIssues("Məsələn bu çox yaxşıdır.")
        assertEquals(1, issues.size)
        assertEquals("Məsələn, ", issues[0].replacement)
        assertTrue(issues[0].confidence < 0.85)
    }

    @Test fun finalPeriodSuggestion() {
        val issues = punctuationIssues("Mən bu gün məktəbə getdim")
        assertEquals(1, issues.size)
        assertEquals("getdim.", issues[0].replacement)
        assertTrue(issues[0].confidence < 0.9)
        // Short fragment: no final-period nagging.
        assertTrue(punctuationIssues("Salam dünya").isEmpty())
    }

    @Test fun urlsAndEmailsProtected() {
        val text = "Mənə test@example.com yaz və https://example.com/mekteb aç."
        assertTrue(checker.checkText(text).isEmpty())
    }

    @Test fun spellingOffsetsInText() {
        val issues = spellingIssues("Mən mekteb gördüm.")
        assertEquals(1, issues.size)
        assertEquals(4, issues[0].start)
        assertEquals(10, issues[0].end)
        assertEquals("mekteb", issues[0].original)
        assertEquals("məktəb", issues[0].replacement)
    }

    @Test fun capitalizationFoldedIntoSpellingFix() {
        // "mekteb" at sentence start: one issue, replacement already capitalised.
        val issues = checker.checkText("mekteb böyükdür.")
        assertEquals(1, issues.size)
        assertEquals("Məktəb", issues[0].replacement)
        assertEquals(YaziIssue.Type.SPELLING, issues[0].type)
    }

    // ------------------------------------------------------------------
    // Dictionary loader formats
    // ------------------------------------------------------------------

    @Test fun loaderAcceptsCanonicalTabFormat() {
        val loaded = YaziChecker.fromLines(
            sequenceOf("kitabxana\t190", "məktəb\t190", "# comment", ""),
        )
        assertEquals(2, loaded.size)
        assertEquals("məktəb", loaded.checkWord("mekteb")[0].replacement)
    }

    @Test fun loaderAcceptsCombinedFormat() {
        val loaded = YaziChecker.fromLines(
            sequenceOf(
                "# Yazı Keyboard Azerbaijani main dictionary wordlist (combined format)",
                "dictionary=main:az,locale=az,description=Azərbaycan,version=1,date=1797552000",
                " word=kitabxana,f=190",
                " word=məktəb,f=190",
            ),
        )
        assertEquals(2, loaded.size)
        assertEquals("kitabxana", loaded.checkWord("kitabxna")[0].replacement)
        assertTrue(loaded.knows("məktəb"))
    }

    @Test fun loaderAcceptsStream() {
        val bytes = "məktəb\t190\nkitab\t190\n".toByteArray(Charsets.UTF_8)
        val loaded = YaziChecker.fromStream(bytes.inputStream())
        assertEquals(2, loaded.size)
        assertNull(loaded.checkWord("məktəb").firstOrNull())
    }
}
