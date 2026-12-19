package helium314.keyboard.yazi.checker

/**
 * One checker finding. [start]/[end] are UTF-16 offsets into the checked
 * text (the same indexing Android's Editable uses); for
 * [YaziChecker.checkWord] they are always `0..word.length`.
 *
 * [replacement] is the single best fix ("tap to fix"), or null when the
 * checker is only confident something looks wrong (low-confidence spelling
 * with no candidate). [confidence] is 0.0..1.0; UI may hide issues below
 * ~0.6 if it wants only confident fixes.
 */
data class YaziIssue(
    val start: Int,
    val end: Int,
    val original: String,
    val replacement: String?,
    val type: Type,
    val confidence: Double,
    val explanationAz: String,
) {
    /** Grammarly-style colours: SPELLING = red, PUNCTUATION = yellow. */
    enum class Type { SPELLING, PUNCTUATION }
}
