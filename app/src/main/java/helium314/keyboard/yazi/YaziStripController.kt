package helium314.keyboard.yazi

import android.content.Context
import helium314.keyboard.latin.dictionary.Dictionary
import helium314.keyboard.latin.suggestions.SuggestedWordInfo
import helium314.keyboard.latin.suggestions.SuggestedWords
import helium314.keyboard.yazi.checker.YaziChecker
import helium314.keyboard.yazi.checker.YaziIssue

/**
 * Yazı Phase 1 strip integration: turns checker issues in the text before
 * the cursor into tappable correction chips in the suggestion strip.
 *
 * Safety rules:
 *  - suggest-only, never silent auto-correct (caller forces
 *    willAutoCorrect=false whenever chips are injected);
 *  - only the issue touching the cursor (current word, or last word /
 *    punctuation just typed) becomes a chip — older issues only count
 *    toward the badge number, they are never rewritten from the strip;
 *  - password / no-learning fields are excluded by the caller (LatinIME);
 *  - applying a chip replaces exactly the original span at the cursor and
 *    verifies the text still matches before touching anything.
 */
class YaziStripController(context: Context) {

    private val appContext = context.applicationContext
    @Volatile private var dictWords: Map<String, Int>? = null
    @Volatile private var checker: YaziChecker? = null
    @Volatile private var loading = false

    /** Chip currently shown in the strip, keyed by its SuggestedWordInfo. */
    class Chip(
        val info: SuggestedWordInfo,
        val originalWithSuffix: String,
        val replacementWithSuffix: String,
        val issue: YaziIssue,
        val addToPersonalDictionary: Boolean = false,
    )

    @Volatile var currentChips: List<Chip> = emptyList()
        private set

    fun ensureLoaded() {
        if (checker != null || loading) return
        loading = true
        Thread {
            try {
                val words = appContext.assets.open(ASSET_PATH).use { stream ->
                    YaziChecker.parseDictionary(
                        stream.bufferedReader(Charsets.UTF_8).lineSequence()
                    )
                }
                dictWords = words
                checker = YaziChecker(words, personalWords())
            } catch (e: Exception) {
                // No dictionary asset -> no chips, keyboard keeps working.
                checker = null
            } finally {
                loading = false
            }
        }.apply { isDaemon = true; name = "yazi-checker-load" }.start()
    }

    private fun personalWords(): Set<String> =
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_PERSONAL, emptySet()) ?: emptySet()

    fun addToPersonalDictionary(word: String) {
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val updated = personalWords().toMutableSet()
        updated.add(word.lowercase())
        prefs.edit().putStringSet(KEY_PERSONAL, updated).apply()
        dictWords?.let { checker = YaziChecker(it, updated) }
    }

    /**
     * Build chips for [textBeforeCursor]. Returns empty list when the
     * checker is not loaded yet or nothing near the cursor is wrong.
     */
    fun chipsFor(textBeforeCursor: String): List<Chip> {
        val activeChecker = checker ?: run { ensureLoaded(); return emptyList() }
        if (textBeforeCursor.isBlank()) return emptyList()
        // Only check the current sentence-ish tail; keeps it fast and the
        // badge count meaningful.
        val tailStart = maxOf(
            textBeforeCursor.lastIndexOf('\n'),
            textBeforeCursor.lastIndexOf(". "),
            textBeforeCursor.lastIndexOf("! "),
            textBeforeCursor.lastIndexOf("? "),
        ).let { if (it < 0) 0 else it + 1 }
        val tail = textBeforeCursor.substring(tailStart)
        if (tail.isBlank()) return emptyList()
        val issues = activeChecker.checkText(tail)
            .filter { it.replacement != null && it.confidence >= MIN_CONFIDENCE }
        if (issues.isEmpty()) {
            currentChips = emptyList()
            return emptyList()
        }
        // The actionable issue is the last one, and only if it touches the
        // cursor (allowing trailing spaces/punctuation the user just typed).
        val issue = issues.last()
        val suffix = tail.substring(issue.end)
        if (suffix.length > MAX_SUFFIX || suffix.any { it.isLetterOrDigit() }) {
            currentChips = emptyList()
            return emptyList()
        }
        val replacement = issue.replacement ?: return emptyList()
        val dot = if (issue.type == YaziIssue.Type.SPELLING) "🔴" else "🟡"
        val badge = if (issues.size > 1) " ·${issues.size}" else ""
        val label = "$dot $replacement$badge"
        val chips = mutableListOf<Chip>()
        chips += Chip(
            info = SuggestedWordInfo(
                label, null, SuggestedWordInfo.MAX_SCORE,
                SuggestedWordInfo.KIND_CORRECTION,
                DICTIONARY_YAZI,
                SuggestedWordInfo.NOT_AN_INDEX,
                SuggestedWordInfo.NOT_A_CONFIDENCE,
            ),
            originalWithSuffix = issue.original + suffix,
            replacementWithSuffix = replacement + suffix,
            issue = issue,
        )
        if (issue.type == YaziIssue.Type.SPELLING) {
            chips += Chip(
                info = SuggestedWordInfo(
                    "＋ ${issue.original}", null, SuggestedWordInfo.MAX_SCORE - 1,
                    SuggestedWordInfo.KIND_CORRECTION,
                    DICTIONARY_YAZI,
                    SuggestedWordInfo.NOT_AN_INDEX,
                    SuggestedWordInfo.NOT_A_CONFIDENCE,
                ),
                originalWithSuffix = issue.original + suffix,
                replacementWithSuffix = issue.original + suffix,
                issue = issue,
                addToPersonalDictionary = true,
            )
        }
        currentChips = chips
        return chips
    }

    fun chipFor(info: SuggestedWordInfo?): Chip? =
        currentChips.firstOrNull { it.info === info }

    fun clearChips() {
        currentChips = emptyList()
    }

    companion object {
        const val ASSET_PATH = "yazi/az-words.tsv"
        private const val PREFS = "yazi_checker"
        private const val KEY_PERSONAL = "personal_words"
        private const val MIN_CONFIDENCE = 0.6
        private const val MAX_SUFFIX = 3
        private val DICTIONARY_YAZI = Dictionary.PhonyDictionary("yazi")

        /** Inject chips after the typed word (index 1), or first when predicting. */
        fun inject(suggested: SuggestedWords, chips: List<Chip>): SuggestedWords {
            if (chips.isEmpty()) return suggested
            val list = suggested.suggestedWordInfoList.toMutableList()
            val insertAt = if (list.isNotEmpty() &&
                list[0].isKindOf(SuggestedWordInfo.KIND_TYPED)) 1 else 0
            list.addAll(insertAt, chips.map { it.info })
            return SuggestedWords(
                list.take(SuggestedWords.MAX_SUGGESTIONS),
                suggested.rawSuggestions,
                suggested.typedWordInfo,
                suggested.typedWordValid,
                false, // never silent auto-correct a Yazı chip
                suggested.isObsoleteSuggestions,
                suggested.inputStyle,
                suggested.sequenceNumber,
            )
        }
    }
}
