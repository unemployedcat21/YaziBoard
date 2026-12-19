package helium314.keyboard.yazi.checker

import java.text.Normalizer

/**
 * Azerbaijani text helpers, ported from the original Yazı JS checker
 * (src/core/unicode.js + src/core/protected.js + src/spell/restore.js).
 *
 * Casing is Azerbaijani, NOT locale-default: i -> İ, ı -> I (and back
 * I -> ı, İ -> i). Explicit tables are used instead of Locale("az") so the
 * behaviour is identical on the JVM, in unit tests, and on every Android
 * version regardless of ICU data.
 */
internal object AzText {

    /** Azerbaijani Latin alphabet, lowercase, official order (32 letters). */
    const val AZ_LOWER = "abcçdeəfgğhxıijkqlmnoöprsştuüvyz"
    const val AZ_UPPER = "ABCÇDEƏFGĞHXIİJKQLMNOÖPRSŞTUÜVYZ"

    private val lowerToUpper: Map<Char, Char> = AZ_LOWER.zip(AZ_UPPER).toMap()
    private val upperToLower: Map<Char, Char> = AZ_UPPER.zip(AZ_LOWER).toMap()

    /** Plain ASCII stand-in -> [plain, special] restoration options. */
    val RESTORE_MAP: Map<Char, List<Char>> = mapOf(
        'e' to listOf('e', 'ə'),
        'i' to listOf('i', 'ı'),
        'o' to listOf('o', 'ö'),
        'u' to listOf('u', 'ü'),
        'c' to listOf('c', 'ç'),
        's' to listOf('s', 'ş'),
        'g' to listOf('g', 'ğ'),
    )

    const val APOSTROPHES = "'’ʼ`"
    const val HYPHENS = "-‐‑"

    fun nfc(s: String): String {
        // Fast path: Azerbaijani letters are all precomposed below U+0300,
        // and combining marks start at U+0300 — without them NFC is identity.
        // (Keeps 151k-word dictionary loading cheap.)
        if (s.none { it.code >= 0x300 }) return s
        return Normalizer.normalize(s, Normalizer.Form.NFC)
    }

    /** Azerbaijani lowercase: I -> ı, İ -> i. Length-preserving for AZ text. */
    fun azLower(s: String): String {
        val out = StringBuilder(s.length)
        for (ch in s) out.append(upperToLower[ch] ?: ch.lowercaseChar())
        return out.toString()
    }

    /** Azerbaijani uppercase: i -> İ, ı -> I. */
    fun azUpper(s: String): String {
        val out = StringBuilder(s.length)
        for (ch in s) out.append(lowerToUpper[ch] ?: ch.uppercaseChar())
        return out.toString()
    }

    /** Capitalise first letter (AZ casing), rest untouched. */
    fun azCapitalize(s: String): String =
        if (s.isEmpty()) s else azUpper(s.substring(0, 1)) + s.substring(1)

    fun isAzLetter(ch: Char): Boolean = ch in AZ_LOWER || ch in AZ_UPPER

    fun isUpperAz(ch: Char): Boolean = ch in AZ_UPPER
    fun isLowerAz(ch: Char): Boolean = ch in AZ_LOWER

    /** True if the word contains a letter outside the Azerbaijani alphabet
     *  (Cyrillic, 'w', 'é', ...). Such words are out of scope: never flagged. */
    fun hasForeignLetters(word: String): Boolean =
        word.any { it.isLetter() && !isAzLetter(it) }

    fun isAllCaps(word: String): Boolean {
        val letters = word.filter { it.isLetter() }
        return letters.length >= 2 && letters.all { isUpperAz(it) }
    }

    /** First letter upper, not all-caps: "Məktəb", "Ibrahim". */
    fun isCapitalized(word: String): Boolean =
        word.isNotEmpty() && isUpperAz(word[0]) && !isAllCaps(word)

    /** Internal capitals: "iPhone", "McDonald" — brands/names, never flagged. */
    fun hasInternalUpper(word: String): Boolean =
        word.drop(1).any { isUpperAz(it) }

    /**
     * Restore the casing pattern of [original] onto a lowercase [candidate]:
     * ALL-CAPS -> ALL-CAPS (AZ casing), Capitalised -> Capitalised, else as-is.
     */
    fun matchCase(original: String, candidate: String): String {
        if (original.isEmpty() || candidate.isEmpty()) return candidate
        if (isAllCaps(original)) return azUpper(candidate)
        if (isUpperAz(original[0])) return azCapitalize(candidate)
        return candidate
    }

    data class Token(val word: String, val start: Int, val end: Int)

    /**
     * Word-like tokens with UTF-16 offsets. A token is a run of letters/digits
     * plus apostrophes/hyphens that sit between two such characters
     * ("ab-hava", "Nizami'nin", "1834-cü"). Leading/trailing joiners excluded.
     */
    fun iterateWords(text: String): List<Token> {
        val tokens = mutableListOf<Token>()
        var i = 0
        while (i < text.length) {
            if (!text[i].isLetterOrDigit()) {
                i++
                continue
            }
            var j = i
            var lastContent = i
            while (j < text.length) {
                val ch = text[j]
                when {
                    ch.isLetterOrDigit() -> {
                        lastContent = j
                        j++
                    }
                    (ch in APOSTROPHES || ch in HYPHENS) &&
                        j + 1 < text.length && text[j + 1].isLetterOrDigit() -> j++
                    else -> break
                }
            }
            val end = lastContent + 1
            tokens += Token(text.substring(i, end), i, end)
            i = end
        }
        return tokens
    }

    private val URL_REGEX = Regex("""[a-z][a-z0-9+.-]*://[^\s<>()"']+""", RegexOption.IGNORE_CASE)
    private val EMAIL_REGEX = Regex("""[^\s@<>()"',;]+@[^\s@<>()"',;]+\.[a-z]{2,}""", RegexOption.IGNORE_CASE)

    /** Spans no checker layer may touch: URLs and e-mail addresses. */
    fun protectedSpans(text: String): List<IntRange> {
        if (text.isEmpty()) return emptyList()
        val spans = mutableListOf<IntRange>()
        for (m in URL_REGEX.findAll(text)) spans += m.range
        for (m in EMAIL_REGEX.findAll(text)) spans += m.range
        return spans
    }

    fun intersectsAny(start: Int, end: Int, spans: List<IntRange>): Boolean =
        spans.any { start <= it.last && end - 1 >= it.first }
}
