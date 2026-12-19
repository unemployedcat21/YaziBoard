// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.keyboard.emoji

import android.content.Context
import android.graphics.Paint
import android.os.Build
import androidx.core.content.edit
import helium314.keyboard.keyboard.KeyboardTypeface
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.prefs

object SupportedEmojis {
    private val unsupportedEmojis = hashSetOf<String>()

    fun load(context: Context) {
        determineMaxSdk(context)
        val storedMaxSdk = context.prefs().getInt(Settings.PREF_EMOJI_MAX_SDK, 0)
        val lines = context.assets.open("emoji/minApi.txt").reader().readLines()
        // Re-probe the font on every load: the stored value is seeded once (or set manually in
        // advanced settings), so without this a later system emoji-font update (e.g. Emoji 18.0
        // arriving on Android 16) would never unlock the new emojis. The probe only ever raises
        // the effective level when the glyph is really present, so it cannot cause tofu, and a
        // manually raised stored value is still respected.
        val maxSdk = maxOf(storedMaxSdk, probeMaxSdk(lines))
        unsupportedEmojis.clear()
        lines.forEach {
            val s = it.split(" ")
            val minApi = s.first().toInt()
            if (minApi > maxSdk)
                unsupportedEmojis.addAll(s.drop(1))
        }
    }

    private fun probeMaxSdk(lines: List<String>): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return 0
        val paint = Paint()
        (KeyboardTypeface.emojiTypeface() ?: KeyboardTypeface.customTypeface())
            ?.let { paint.setTypeface(it) }
        return lines.maxOf {
            val s = it.split(" ")
            if (paint.hasGlyph(s[1])) s.first().toInt() else 0
        }
    }

    private fun determineMaxSdk(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        if (context.prefs().contains(Settings.PREF_EMOJI_MAX_SDK)) return
        val paint = Paint()
        (KeyboardTypeface.emojiTypeface() ?: KeyboardTypeface.customTypeface())
            ?.let { paint.setTypeface(it) }
        val maxApi = context.assets.open("emoji/minApi.txt").reader().readLines().maxOf {
            val s = it.split(" ")
            val supported = paint.hasGlyph(s[1])
            if (supported) s.first().toInt() else 0
        }
        val newMax = maxApi.coerceAtLeast(Build.VERSION.SDK_INT)
        context.prefs().edit { putInt(Settings.PREF_EMOJI_MAX_SDK, newMax) }
    }

    fun isUnsupported(emoji: String) = emoji in unsupportedEmojis
}
