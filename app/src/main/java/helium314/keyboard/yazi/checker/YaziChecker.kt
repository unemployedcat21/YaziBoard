package helium314.keyboard.yazi.checker

import helium314.keyboard.yazi.checker.AzText.azCapitalize
import helium314.keyboard.yazi.checker.AzText.azLower
import java.io.InputStream

/**
 * Yazı checker core — offline Azerbaijani spelling + strict punctuation.
 * Pure Kotlin/JVM: no Android APIs, no network, no INTERNET permission.
 * Ported from the original Yazı JS checker (layers/spelling.js,
 * layers/rules.js, spell/restore.js, spell/edit-distance.js,
 * spell/morphology.js, core/unicode.js, core/protected.js).
 *
 * ## Dictionary asset format (what the app must ship)
 * Canonical plain-text wordlist, UTF-8, one word per line:
 * ```
 * word<TAB>freq
 * ```
 * e.g. `kitabxana<TAB>190`. Words lowercase Azerbaijani (NFC), freq is the
 * 0..255 probability value from `dictionaries/az.combined` (`f=` field);
 * sorting is not required. Generate it from az.combined at build time by
 * rewriting each ` word=X,f=N` line as `X<TAB>N` and dropping the header.
 *
 * The loader ([parseDictionary] / [fromLines] / [fromStream]) ALSO accepts
 * az.combined lines verbatim (` word=X,f=N`, `#` comments and the
 * `dictionary=...` header are skipped), plus bare words and `word freq`,
 * so the asset can be az.combined itself if that is easier to wire.
 *
 * ## Name safety (the critical policy — fixes the old "68% of unknown
 * names flagged" bug). A spelling issue is NEVER raised for:
 *  - a Capitalised unknown word mid-sentence (assumed a name: Ibrahim, Felix)
 *  - a Capitalised unknown word at sentence start, UNLESS restoring special
 *    letters gives an exact dictionary word ("Mekteb" -> "Məktəb" is allowed;
 *    edit-distance guesses at sentence start are not — could be a name)
 *  - ALL-CAPS unknown words (acronyms), words with internal capitals (iPhone)
 *  - words containing digits, apostrophes or hyphens (1834-cü, Nizami'nin)
 *  - words with non-Azerbaijani letters (Cyrillic, w, é — out of scope)
 *  - words of <= 2 letters, unless special-letter restoration is an exact
 *    dictionary hit ("is" -> "iş")
 *  - personal-dictionary words, and words that reduce to a known stem by
 *    stripping known Azerbaijani suffixes (morphology rescue)
 *
 * Trade-off, accepted deliberately: a capitalised typo mid-sentence
 * ("Bu Mekteb böyükdür") is not flagged. Missing a fix is cheaper than
 * "correcting" somebody's name.
 *
 * Threading: the checker is immutable after construction except for a small
 * suggestion cache guarded by synchronization; safe to share.
 */
class YaziChecker(
    words: Map<String, Int>,
    personalWords: Set<String> = emptySet(),
) {
    /** Lowercase (AZ) word -> frequency 0..255. */
    private val dict: Map<String, Int> = buildMap {
        for ((word, freq) in words) {
            val key = azLower(AzText.nfc(word.trim()))
            if (key.isNotEmpty()) put(key, maxOf(get(key) ?: 0, freq))
        }
    }

    private val personal: Set<String> =
        personalWords.mapTo(mutableSetOf()) { azLower(AzText.nfc(it.trim())) }

    /**
     * Length buckets with a 32-bit letter-presence mask per word, only used
     * for the distance-2 scan. The mask is a cheap necessary-condition
     * prefilter: one edit flips at most 2 mask bits, so distance <= 2
     * implies at most 4 differing bits — most of the bucket is skipped
     * without running the DP.
     */
    private val byLength: Map<Int, List<Pair<String, Int>>> =
        dict.keys.groupBy { it.length }
            .mapValues { (_, words) -> words.map { it to letterMask(it) } }

    val size: Int get() = dict.size

    // Small LRU: unknown-word checks repeat across keystrokes.
    private val cache = object : LinkedHashMap<String, SuggestResult>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SuggestResult>?): Boolean =
            size > CACHE_MAX
    }

    /**
     * Exact dictionary / personal-dictionary membership (case-insensitive,
     * AZ casing). Does NOT include the morphology rescue — [checkWord] is
     * the authority on whether a word gets flagged.
     */
    fun knows(word: String): Boolean {
        val lower = azLower(AzText.nfc(word.trim()))
        return lower in dict || lower in personal
    }

    /**
     * Ranked fix candidates for [word], best first, casing matched to the
     * input ("Mekteb" -> ["Məktəb"]). Applies the same name-safety guards as
     * [checkWord] (capitalised unknown words only get exact-restoration
     * candidates), so it is safe to show directly in the suggestion strip.
     * Empty for known/personal/skipped words.
     */
    fun suggestions(word: String, limit: Int = 4): List<String> {
        val trimmed = word.trim()
        if (!isCheckable(trimmed)) return emptyList()
        val lower = azLower(AzText.nfc(trimmed))
        if (lower in dict || lower in personal || isMorphologicallyValid(lower)) return emptyList()
        val result = suggest(lower)
        val allowed = when {
            AzText.isCapitalized(trimmed) ->
                if (result.reason == Reason.RESTORE) result.candidates else emptyList()
            trimmed.length <= 2 ->
                if (result.reason == Reason.RESTORE) result.candidates else emptyList()
            else -> result.candidates
        }
        return allowed.take(limit).map { AzText.matchCase(trimmed, it) }
    }

    /**
     * Check one word. Returns 0 or 1 spelling issue (offsets 0..word.length).
     * [sentenceStart] must be true when the word begins a sentence — it is
     * what allows "Mekteb" -> "Məktəb" while keeping mid-sentence names safe.
     * When in doubt (strip checking the word being typed), pass false: the
     * safe default never flags a capitalised word.
     */
    fun checkWord(word: String, sentenceStart: Boolean = false): List<YaziIssue> {
        val issue = checkWordInternal(word, sentenceStart, offset = 0) ?: return emptyList()
        return listOf(issue)
    }

    private fun checkWordInternal(word: String, sentenceStart: Boolean, offset: Int): YaziIssue? {
        if (!isCheckable(word)) return null
        val lower = azLower(AzText.nfc(word))
        if (lower in dict || lower in personal) return null
        if (isMorphologicallyValid(lower)) return null

        val capitalized = AzText.isCapitalized(word)
        // Name safety: capitalised unknown mid-sentence is a name. Full stop.
        if (capitalized && !sentenceStart) return null

        val result = suggest(lower)

        // Sentence-start capitalised: only exact special-letter restoration
        // may flag it. Edit-distance guesses could be mangling a name.
        if (capitalized && result.reason != Reason.RESTORE) return null
        // Very short words: only exact restoration ("is" -> "iş").
        if (word.length <= 2 && result.reason != Reason.RESTORE) return null

        val top = result.candidates.firstOrNull()
        return if (top != null) {
            YaziIssue(
                start = offset,
                end = offset + word.length,
                original = word,
                replacement = AzText.matchCase(word, top),
                type = YaziIssue.Type.SPELLING,
                confidence = result.confidence,
                explanationAz = when (result.reason) {
                    Reason.RESTORE ->
                        "Xüsusi hərflər olmadan yazılıb. Bərpa edilmiş variant təklif olunur."
                    else -> "Bu söz lüğətdə yoxdur. Yaxın variantlar təklif olunur."
                },
            )
        } else {
            // Lowercase unknown with no candidate: flag at low confidence
            // with no replacement, so the UI can choose to hide it (< 0.6).
            if (capitalized) return null
            YaziIssue(
                start = offset,
                end = offset + word.length,
                original = word,
                replacement = null,
                type = YaziIssue.Type.SPELLING,
                confidence = 0.40,
                explanationAz = "Bu söz lüğətdə yoxdur.",
            )
        }
    }

    /** Guards shared by checkWord/suggestions: anything failing these is
     *  never flagged and never gets suggestions. */
    private fun isCheckable(word: String): Boolean {
        if (word.length < 2) return false
        if (word.any { it.isDigit() }) return false
        if (word.any { it in AzText.APOSTROPHES || it in AzText.HYPHENS }) return false
        if (AzText.hasForeignLetters(word)) return false
        if (AzText.isAllCaps(word)) return false
        if (AzText.hasInternalUpper(word)) return false
        return true
    }

    // ------------------------------------------------------------------
    // Suggestion engine
    // ------------------------------------------------------------------

    private enum class Reason { RESTORE, TYPO, NONE }

    private data class SuggestResult(
        val candidates: List<String>, // lowercase, ranked best first
        val confidence: Double,
        val reason: Reason,
    )

    private fun suggest(lower: String): SuggestResult {
        synchronized(cache) { cache[lower]?.let { return it } }
        val result = suggestUncached(lower)
        synchronized(cache) { cache[lower] = result }
        return result
    }

    private fun suggestUncached(lower: String): SuggestResult {
        // 1. Special-letter restoration (exact dictionary hits only):
        //    "mekteb" -> "məktəb", "gözel" -> "gözəl".
        val restored = restorationMatches(lower)
        if (restored.isNotEmpty()) {
            return SuggestResult(
                candidates = restored,
                confidence = if (restored.size == 1) 0.92 else 0.78,
                reason = Reason.RESTORE,
            )
        }

        // 2. Digraph typing: "gorushdum" (sh=ş), "chay" (ch=ç), "agha" (gh=ğ).
        //    Collapse digraphs, then exact hit or restoration on the variant.
        val digraph = digraphMatches(lower)
        if (digraph.isNotEmpty()) {
            return SuggestResult(
                candidates = digraph,
                confidence = if (digraph.size == 1) 0.90 else 0.76,
                reason = Reason.RESTORE,
            )
        }

        // 3. Ordinary typos: Damerau-Levenshtein distance 1 (generated
        //    candidates, dictionary-size independent), then distance 2 via
        //    length-bucket scan — only when no distance-1 candidate exists
        //    and the word is long enough for distance 2 to be meaningful.
        val maxDist = if (lower.length >= 5) 2 else 1
        var edit = editCandidatesDistance1(lower)
        var distance = 1
        if (edit.isEmpty() && maxDist == 2) {
            edit = editCandidatesDistance2(lower)
            distance = 2
        }
        if (edit.isNotEmpty()) {
            val ranked = edit.sortedWith(
                compareByDescending<String> { dict[it] ?: 0 }
                    .thenBy { kotlin.math.abs(it.length - lower.length) }
                    .thenBy { it },
            )
            val topFreq = dict[ranked.first()] ?: 0
            val confidence = when (distance) {
                1 -> when {
                    topFreq >= 158 -> 0.85
                    topFreq >= 126 -> 0.75
                    else -> 0.62
                }
                else -> if (topFreq >= 126) 0.65 else 0.55
            }
            return SuggestResult(ranked, confidence, Reason.TYPO)
        }

        return SuggestResult(emptyList(), 0.40, Reason.NONE)
    }

    /**
     * Enumerate restorations of the ambiguous plain letters
     * (e,i,o,u,c,s,g -> special variants) and keep exact dictionary hits.
     * Unlike the JS original this also runs when the word already contains
     * some special letters ("gözel" -> "gözəl"). Capped at 10 ambiguous
     * letters (1024 lookups); longer plain-typed words get no restoration.
     * Ranked by frequency, then fewest changed letters, then alphabetically.
     */
    private fun restorationMatches(lower: String): List<String> {
        val positions = lower.indices.filter { lower[it] in AzText.RESTORE_MAP }
        if (positions.isEmpty() || positions.size > MAX_RESTORE_AMBIGUOUS) return emptyList()
        val found = mutableListOf<Pair<String, Int>>() // candidate to changedCount
        val total = 1 shl positions.size
        val chars = lower.toCharArray()
        for (mask in 0 until total) {
            var changed = 0
            for ((bit, pos) in positions.withIndex()) {
                val options = AzText.RESTORE_MAP.getValue(lower[pos])
                val pick = options[(mask shr bit) and 1]
                chars[pos] = pick
                if (pick != lower[pos]) changed++
            }
            if (changed == 0) continue
            val candidate = String(chars)
            if (candidate in dict) found += candidate to changed
        }
        return found
            .sortedWith(
                compareByDescending<Pair<String, Int>> { dict[it.first] ?: 0 }
                    .thenBy { it.second }
                    .thenBy { it.first },
            )
            .map { it.first }
            .distinct()
    }

    private fun digraphMatches(lower: String): List<String> {
        val pairs = listOf("sh" to "ş", "ch" to "ç", "gh" to "ğ")
        var variants = listOf(lower)
        for ((plain, real) in pairs) {
            val next = mutableListOf<String>()
            for (v in variants) {
                next += v
                if (plain in v) next += v.replace(plain, real)
            }
            variants = next.distinct().take(8)
        }
        val found = mutableSetOf<String>()
        for (variant in variants) {
            if (variant == lower) continue
            if (variant in dict) found += variant
            found += restorationMatches(variant)
        }
        return found.sortedWith(
            compareByDescending<String> { dict[it] ?: 0 }.thenBy { it },
        )
    }

    /** All dictionary words at edit distance exactly 1 (delete / transpose /
     *  substitute / insert over the 32-letter Azerbaijani alphabet). */
    private fun editCandidatesDistance1(lower: String): List<String> {
        val found = mutableSetOf<String>()
        fun consider(candidate: String) {
            if (candidate.length >= 2 && candidate != lower && candidate in dict) {
                found += candidate
            }
        }
        for (i in lower.indices) {
            consider(lower.removeRange(i, i + 1)) // deletion
        }
        for (i in 0 until lower.length - 1) { // transposition
            if (lower[i] == lower[i + 1]) continue
            val chars = lower.toCharArray()
            val tmp = chars[i]; chars[i] = chars[i + 1]; chars[i + 1] = tmp
            consider(String(chars))
        }
        for (i in lower.indices) { // substitution
            for (ch in AzText.AZ_LOWER) {
                if (ch == lower[i]) continue
                consider(lower.replaceRange(i, i + 1, ch.toString()))
            }
        }
        for (i in 0..lower.length) { // insertion
            for (ch in AzText.AZ_LOWER) {
                consider(lower.substring(0, i) + ch + lower.substring(i))
            }
        }
        return found.toList()
    }

    /** Dictionary words at Damerau-Levenshtein distance <= 2, via scan of
     *  the length buckets (len-2..len+2) with early-exit distance. Only
     *  reached when no distance-1 candidate exists; result is cached. */
    private fun editCandidatesDistance2(lower: String): List<String> {
        val found = mutableListOf<String>()
        val mask = letterMask(lower)
        for (len in (lower.length - 2)..(lower.length + 2)) {
            for ((candidate, candidateMask) in byLength[len].orEmpty()) {
                if (candidate == lower) continue
                if (Integer.bitCount(mask xor candidateMask) > 4) continue
                if (damerauLevenshtein(lower, candidate, max = 2) <= 2) found += candidate
            }
        }
        return found
    }

    private fun letterMask(word: String): Int {
        var mask = 0
        for (ch in word) {
            if (ch.code < LETTER_INDEX.size) {
                val index = LETTER_INDEX[ch.code]
                if (index >= 0) mask = mask or (1 shl index)
            }
        }
        return mask
    }

    /** Optimal-string-alignment Damerau-Levenshtein, bailing out above [max]
     *  (returns max+1). Ported from spell/edit-distance.js. */
    private fun damerauLevenshtein(a: String, b: String, max: Int): Int {
        if (kotlin.math.abs(a.length - b.length) > max) return max + 1
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prevPrev = IntArray(b.length + 1)
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            var rowMin = curr[0]
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                var value = minOf(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
                if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) {
                    value = minOf(value, prevPrev[j - 2] + 1) // transposition
                }
                curr[j] = value
                if (value < rowMin) rowMin = value
            }
            if (rowMin > max) return max + 1
            val rotated = prevPrev
            prevPrev = prev
            prev = curr
            curr = rotated
        }
        val result = prev[b.length]
        return if (result > max) max + 1 else result
    }

    // ------------------------------------------------------------------
    // Morphology rescue (spell/morphology.js)
    // ------------------------------------------------------------------

    /**
     * Azerbaijani is agglutinative: the wordlist cannot enumerate every
     * surface form. Accept a word if stripping a bounded chain of known
     * suffixes reduces it to a known stem. Precision mechanism only — it
     * never proposes spellings, it only suppresses false flags.
     */
    private fun isMorphologicallyValid(lower: String): Boolean {
        if (lower.length < MIN_STEM + 1) return false
        return stripSearch(lower, depth = 0)
    }

    private fun stripSearch(word: String, depth: Int): Boolean {
        if (depth >= MAX_STRIP_DEPTH) return false
        for (suffix in SUFFIX_LIST) {
            if (suffix.length >= word.length) continue
            if (!word.endsWith(suffix)) continue
            val stem = word.dropLast(suffix.length)
            if (stem.length < MIN_STEM) continue
            if (stem in dict || stem in personal) return true
            if (stripSearch(stem, depth + 1)) return true
        }
        return false
    }

    // ------------------------------------------------------------------
    // Full-text check: spelling per word + punctuation rules
    // ------------------------------------------------------------------

    /**
     * Check [text]: spelling per word plus the strict punctuation rules
     * (ported from layers/rules.js). URLs/e-mails are protected. Issues are
     * sorted by start offset. A sentence-capitalisation or final-period fix
     * on a word that also has a spelling fix is folded into that spelling
     * replacement instead of producing two overlapping issues.
     */
    fun checkText(text: String): List<YaziIssue> {
        if (text.isBlank()) return emptyList()
        val protectedSpans = AzText.protectedSpans(text)
        val tokens = AzText.iterateWords(text)

        val spelling = mutableListOf<YaziIssue>()
        for ((index, token) in tokens.withIndex()) {
            if (AzText.intersectsAny(token.start, token.end, protectedSpans)) continue
            val sentenceStart = isSentenceStart(text, tokens, index)
            checkWordInternal(token.word, sentenceStart, token.start)?.let { spelling += it }
        }

        val punctuation = checkPunctuation(text, tokens, protectedSpans)

        // Fold capitalisation / final-period into a same-span spelling fix.
        val spellingBySpan = spelling.associateBy { it.start to it.end }.toMutableMap()
        val keptPunctuation = mutableListOf<YaziIssue>()
        for (issue in punctuation) {
            val sameSpan = spellingBySpan[issue.start to issue.end]
            val foldable = sameSpan?.replacement != null &&
                (issue.explanationAz == EXPL_CAPITALIZATION || issue.explanationAz == EXPL_FINAL_PERIOD)
            if (foldable) {
                val span = checkNotNull(sameSpan)
                val folded = if (issue.explanationAz == EXPL_CAPITALIZATION) {
                    azCapitalize(span.replacement.orEmpty())
                } else {
                    span.replacement.orEmpty() + "."
                }
                spellingBySpan[issue.start to issue.end] = span.copy(replacement = folded)
            } else {
                keptPunctuation += issue
            }
        }

        return (spellingBySpan.values + keptPunctuation)
            .distinctBy { Triple(it.start, it.end, it.type) }
            .sortedWith(compareBy({ it.start }, { it.end }, { it.type.ordinal }))
    }

    /** Is tokens[index] at the start of a sentence? (text start, paragraph
     *  break, or after . ! ? — but not after an initial/abbreviation/ellipsis) */
    private fun isSentenceStart(text: String, tokens: List<AzText.Token>, index: Int): Boolean {
        val token = tokens[index]
        val before = text.substring(0, token.start)
        if (before.isBlank()) return true
        if (PARAGRAPH_BREAK_REGEX.containsMatchIn(before)) return true
        val sentenceEnd = SENTENCE_END_REGEX.find(before) ?: return false
        if (before.trimEnd().endsWith("...")) return false // ellipsis = continuation
        val prev = tokens.getOrNull(index - 1)
        if (prev != null && (prev.word.length <= 1 || azLower(prev.word) in ABBREVIATIONS)) {
            return false
        }
        return sentenceEnd.groupValues[1].isNotEmpty()
    }

    private fun checkPunctuation(
        text: String,
        tokens: List<AzText.Token>,
        protectedSpans: List<IntRange>,
    ): List<YaziIssue> {
        val issues = mutableListOf<YaziIssue>()
        fun push(start: Int, end: Int, replacement: String, confidence: Double, explanationAz: String) {
            if (end <= start) return
            if (text.substring(start, end) == replacement) return
            if (AzText.intersectsAny(start, end, protectedSpans)) return
            issues += YaziIssue(
                start = start,
                end = end,
                original = text.substring(start, end),
                replacement = replacement,
                type = YaziIssue.Type.PUNCTUATION,
                confidence = confidence,
                explanationAz = explanationAz,
            )
        }

        // Space before punctuation: "salam , dünya" -> "salam, dünya"
        for (m in SPACE_BEFORE_REGEX.findAll(text)) {
            if (m.range.first == 0 || text[m.range.first - 1] == '\n') continue
            push(
                m.range.first, m.range.last + 1, m.groupValues[1], 0.97,
                "Durğu işarəsindən əvvəl boşluq qoyulmur.",
            )
        }

        // Missing space after , ; : ! ? : "salam,dünya" -> "salam, dünya"
        for (m in SPACE_AFTER_REGEX.findAll(text)) {
            val at = m.range.first
            push(
                at, at + 2, "${m.groupValues[1]} ${text[at + 1]}", 0.97,
                "Durğu işarəsindən sonra boşluq qoyulur.",
            )
        }
        // Full stop glued to next word; decimals have digits both sides,
        // initials/abbreviations are excluded.
        for (m in DOT_GLUED_REGEX.findAll(text)) {
            val at = m.range.first
            val prevWord = PREV_WORD_REGEX.find(text.substring(0, at))?.groupValues?.get(1) ?: ""
            if (prevWord.length <= 1) continue
            if (azLower(prevWord) in ABBREVIATIONS) continue
            push(
                at, at + 2, ". ${text[at + 1]}", 0.97,
                "Nöqtədən sonra boşluq qoyulur.",
            )
        }

        // Double spaces (not indentation; trailing spaces are removable)
        for (m in DOUBLE_SPACE_REGEX.findAll(text)) {
            val start = m.range.first
            if (start == 0 || text[start - 1] == '\n') continue
            val end = m.range.last + 1
            val atLineEnd = end >= text.length || text[end] == '\n'
            push(
                start, end, if (atLineEnd) "" else " ", 0.95,
                if (atLineEnd) "Sətrin sonunda artıq boşluqlar var."
                else "İki söz arasında bir boşluq kifayətdir.",
            )
        }

        // Repeated punctuation: "!!" -> "!", ".." -> ".", "...." -> "...",
        // but a legit ellipsis "..." is preserved.
        for (m in REPEATED_REGEX.findAll(text)) {
            val run = m.value
            if (run == "...") continue
            val replacement = if (run.startsWith('.')) {
                if (run.length > 3) "..." else "."
            } else {
                run.substring(0, 1)
            }
            push(
                m.range.first, m.range.last + 1, replacement, 0.97,
                "Eyni durğu işarəsi təkrarlanıb.",
            )
        }

        // Sentence-start capitalisation (AZ casing: i->İ, ı->I)
        for ((index, token) in tokens.withIndex()) {
            val first = token.word.firstOrNull() ?: continue
            if (!AzText.isLowerAz(first)) continue
            if (!isSentenceStart(text, tokens, index)) continue
            if (AzText.intersectsAny(token.start, token.end, protectedSpans)) continue
            push(
                token.start, token.end, azCapitalize(token.word), 0.97,
                EXPL_CAPITALIZATION,
            )
        }

        // Comma suggestions — lower confidence, never errors. Azerbaijani
        // comma use is partly judgement; propose, the writer decides.
        val lowerText = azLower(text) // length-preserving for AZ text
        for ((conj, regex) in COMMA_BEFORE_REGEXES) {
            for (m in regex.findAll(lowerText)) {
                val conjStart = m.range.last + 1 - conj.length
                val originalConj = text.substring(conjStart, conjStart + conj.length)
                push(
                    m.range.first + 1, conjStart + conj.length,
                    ", $originalConj", 0.80,
                    "«$conj» bağlayıcısından əvvəl adətən vergül qoyulur.",
                )
            }
        }
        for ((opener, regex) in COMMA_AFTER_REGEXES) {
            for (m in regex.findAll(lowerText)) {
                val wordStart = m.range.first + m.groupValues[1].length
                val originalWord = text.substring(wordStart, wordStart + opener.length)
                push(
                    wordStart, m.range.last + 1,
                    "$originalWord, ", 0.75,
                    "«$opener» sözündən sonra adətən vergül qoyulur.",
                )
            }
        }

        // Missing final period (suggestion only, paragraphs of 4+ words)
        val trimmedEnd = text.trimEnd().length
        val tail = text.substring(0, trimmedEnd)
        val lastPara = tail.split(PARAGRAPH_SPLIT_REGEX).last()
        val wordCount = AzText.iterateWords(lastPara).size
        if (wordCount >= 4 && tail.isNotEmpty() && (tail.last().isLetterOrDigit())) {
            val last = tokens.lastOrNull()
            if (last != null && last.end == trimmedEnd) {
                push(
                    last.start, last.end, "${last.word}.", 0.85,
                    EXPL_FINAL_PERIOD,
                )
            }
        } else if (wordCount >= 4 && tail.isNotEmpty() && tail.last() in ",;:") {
            push(
                trimmedEnd - 1, trimmedEnd, ".", 0.80,
                "Mətn vergül və ya nöqtəli vergüllə bitir. Nöqtə daha uyğundur.",
            )
        }

        return issues
    }

    companion object {
        private const val CACHE_MAX = 512
        private const val MAX_RESTORE_AMBIGUOUS = 10
        private const val MIN_STEM = 3
        private const val MAX_STRIP_DEPTH = 3
        private const val EXPL_CAPITALIZATION = "Cümlə böyük hərflə başlayır."
        private const val EXPL_FINAL_PERIOD = "Son cümlənin sonunda nöqtə yoxdur."

        /** Words after which a full stop is an abbreviation, not a sentence end. */
        private val ABBREVIATIONS = setOf(
            "və s", "məs", "dr", "prof", "akad", "səh", "c", "b", "e", "ş", "k",
            "m", "n", "t", "i", "a", "red", "tərc", "bax", "qeyd",
        )

        /** Conjunctions Azerbaijani punctuation puts a comma before. */
        private val COMMA_BEFORE = listOf(
            "amma", "lakin", "ancaq", "halbuki", "çünki", "əksinə", "nəticədə",
            "ona görə", "buna görə", "yəni",
        )

        /** Sentence-opening words normally followed by a comma. */
        private val COMMA_AFTER_OPENERS = listOf(
            "məsələn", "birincisi", "ikincisi", "üçüncüsü", "nəhayət",
            "ümumiyyətlə", "təəssüf ki", "xoşbəxtlikdən", "doğrusu", "əslində",
        )

        private val SPACE_BEFORE_REGEX = Regex("""[^\S\n]+([,.;:!?…)\]}»])""")
        private val SPACE_AFTER_REGEX = Regex("""([,;:!?])(?=\p{L})""")
        private val DOT_GLUED_REGEX = Regex("""\.(?=\p{L})""")
        private val DOUBLE_SPACE_REGEX = Regex("""[^\S\n]{2,}""")
        private val REPEATED_REGEX = Regex("""([!?])\1+|([,;:])\2+|\.{2,}""")
        private val PARAGRAPH_BREAK_REGEX = Regex("""\n\s*\n\s*[«"“'(]?\s*$""")
        private val SENTENCE_END_REGEX = Regex("""([.!?])["»”')\]]*\s+$""")
        private val PREV_WORD_REGEX = Regex("""(\p{L}+)$""")
        private val PARAGRAPH_SPLIT_REGEX = Regex("""\n\s*\n""")
        private val COMMA_BEFORE_REGEXES: List<Pair<String, Regex>> = COMMA_BEFORE.map { conj ->
            conj to Regex("""(\p{L})[ \t]+(${conj.replace(" ", "[ \t]+")})(?=[\s.,;:!?…]|$)""")
        }
        private val COMMA_AFTER_REGEXES: List<Pair<String, Regex>> = COMMA_AFTER_OPENERS.map { opener ->
            opener to Regex(
                """(^|[.!?]\s+|\n\s*)(${opener.replace(" ", "[ \t]+")})[ \t]+(?=\p{L})""",
                RegexOption.MULTILINE,
            )
        }

        /** Azerbaijani suffix inventory for the morphology rescue,
         *  longest first. Ported from spell/morphology.js. */
        private val SUFFIX_LIST: List<String> = listOf(
            "larındakı", "lərindəki", "larımızın", "lərimizin", "larımızdan", "lərimizdən",
            "larındakılar", "lərindəkilər",
            "dakı", "dəki", "taki", "təki",
            "ları", "ləri", "ların", "lərin", "larda", "lərdə", "lardan", "lərdən",
            "larımız", "lərimiz", "larınız", "ləriniz",
            "mızın", "mizin", "muzun", "müzün", "nızın", "nizin", "nuzun", "nüzün",
            "lar", "lər",
            "ımızda", "imizdə", "umuzda", "ümüzdə", "ınızda", "inizdə", "unuzda", "ünüzdə",
            "ımıza", "imizə", "umuza", "ümüzə", "ımızdan", "imizdən", "umuzdan", "ümüzdən",
            "sında", "sində", "sunda", "sündə", "sından", "sindən", "sundan", "sündən",
            "sına", "sinə", "suna", "sünə", "sını", "sini", "sunu", "sünü",
            "nda", "ndə", "nta", "ntə", "ndan", "ndən", "ntan", "ntən",
            "nın", "nin", "nun", "nün",
            "ya", "yə", "yı", "yi", "yu", "yü",
            "da", "də", "ta", "tə", "dan", "dən", "tan", "tən",
            "ın", "in", "un", "ün",
            "la", "lə",
            "dır", "dir", "dur", "dür", "tır", "tir", "tur", "tür",
            "yıq", "yik", "yuq", "yük",
            "dığı", "diyi", "duğu", "düyü", "dığın", "diyin", "duğun", "düyün",
            "acaq", "əcək", "yacaq", "yəcək", "acağı", "əcəyi",
            "mış", "miş", "muş", "müş", "mışdır", "mişdir", "muşdur", "müşdür",
            "maq", "mək", "maqda", "məkdə", "maqdan", "məkdən", "maqla", "məklə",
            "malı", "məli", "malıdır", "məlidir",
            "lıqda", "likdə", "luqda", "lükdə",
            "arkən", "ərkən", "yarkən", "yərkən",
            "araq", "ərək", "yaraq", "yərək",
            "anda", "əndə", "yanda", "yəndə",
            "ır", "ir", "ur", "ür", "ar", "ər", "yır", "yir", "yur", "yür", "yar", "yər",
            "dı", "di", "du", "dü", "tı", "ti", "tu", "tü",
            "ıb", "ib", "ub", "üb", "yıb", "yib", "yub", "yüb",
            "ıl", "il", "ul", "ül", "nıl", "nil", "nul", "nül",
            "sın", "sin", "sun", "sün", "sınlar", "sinlər",
            "ım", "im", "um", "üm", "am", "əm",
            "san", "sən",
            "sı", "si", "su", "sü",
            "ı", "i", "u", "ü",
            "a", "ə", "e",
            "n", "m", "q", "k", "y", "s",
            "sız", "siz", "suz", "süz", "lı", "li", "lu", "lü",
            "lıq", "lik", "luq", "lük", "lığ", "liy", "luğ", "lüy",
            "cı", "ci", "cu", "cü", "çı", "çi", "çu", "çü",
            "cıq", "cik", "cuq", "cük",
            "kı", "ki",
            "gilər", "gil",
        ).distinct().sortedWith(compareByDescending<String> { it.length }.thenBy { it })

        /**
         * Parse a dictionary wordlist. Canonical format is one
         * `word<TAB>freq` per line (UTF-8); az.combined lines
         * (` word=X,f=N`), `#` comments, the `dictionary=...` header,
         * `word freq` and bare words are also accepted. Duplicate words
         * keep the highest frequency.
         */
        fun parseDictionary(lines: Sequence<String>): Map<String, Int> {
            val out = mutableMapOf<String, Int>()
            for (raw in lines) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                if (line.startsWith("dictionary=")) continue
                val word: String
                val freq: Int
                if (line.startsWith("word=")) {
                    val parts = line.removePrefix("word=").split(",")
                    word = parts.firstOrNull()?.trim().orEmpty()
                    freq = parts.firstOrNull { it.startsWith("f=") }
                        ?.removePrefix("f=")?.trim()?.toIntOrNull() ?: DEFAULT_FREQ
                } else {
                    val parts = line.split('\t', ' ').filter { it.isNotEmpty() }
                    word = parts.firstOrNull().orEmpty()
                    freq = parts.getOrNull(1)?.toIntOrNull() ?: DEFAULT_FREQ
                }
                if (word.isEmpty()) continue
                val key = azLower(AzText.nfc(word))
                out[key] = maxOf(out[key] ?: 0, freq)
            }
            return out
        }

        private const val DEFAULT_FREQ = 126

        /** Char code -> Azerbaijani alphabet index (or -1), for letterMask. */
        private val LETTER_INDEX: IntArray = IntArray(0x300) { -1 }.also { table ->
            AzText.AZ_LOWER.forEachIndexed { index, ch -> table[ch.code] = index }
        }

        fun fromLines(
            lines: Sequence<String>,
            personalWords: Set<String> = emptySet(),
        ): YaziChecker = YaziChecker(parseDictionary(lines), personalWords)

        /** Load from a UTF-8 stream (e.g. an Android asset). Caller closes it. */
        fun fromStream(
            stream: InputStream,
            personalWords: Set<String> = emptySet(),
        ): YaziChecker =
            fromLines(stream.bufferedReader(Charsets.UTF_8).lineSequence(), personalWords)
    }
}
