package ai.opencode.core.ui

import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection

/**
 * Resolves the dominant writing direction of prose, honoring explicit leading marks and
 * letting short leading Latin labels before a separator stay right-to-left.
 */
object ProseDirection {
    data class Score(
        val direction: LayoutDirection?,
        val rtlChars: Int,
        val ltrChars: Int,
    )

    class Scorer {
        private var isolates = 0
        private var leadingMark: LayoutDirection? = null
        private var first: LayoutDirection? = null
        private var last: LayoutDirection? = null
        private var rtlChars = 0
        private var ltrChars = 0
        private var rtlWords = 0
        private var ltrWords = 0
        private var ltrWordsBeforeRtl = 0
        private var ltrWordsAfterRtl = 0
        private var sawRtl = false
        private var seenLtrBeforeRtl = false
        private var pendingSep = false
        private var sepBeforeFirstRtl = false
        private var wordRtl = false
        private var wordLtr = false

        fun add(text: CharSequence, start: Int = 0, end: Int = text.length) {
            var i = start
            while (i < end) {
                val cp = Character.codePointAt(text, i)
                i += Character.charCount(cp)
                if (cp == 0x2066 || cp == 0x2067 || cp == 0x2068) {
                    isolates += 1
                    continue
                }
                if (cp == 0x2069) {
                    if (isolates > 0) isolates -= 1
                    continue
                }
                val dir = Character.getDirectionality(cp)
                if (dir == Character.DIRECTIONALITY_PARAGRAPH_SEPARATOR) {
                    flushWord()
                    isolates = 0
                    continue
                }
                if (isolates > 0) continue

                if (cp == 0x200F || cp == 0x061C || cp == 0x202B || cp == 0x202E) {
                    if (first == null && leadingMark == null) leadingMark = LayoutDirection.Rtl
                    continue
                }
                if (cp == 0x200E || cp == 0x202A || cp == 0x202D) {
                    if (first == null && leadingMark == null) leadingMark = LayoutDirection.Ltr
                    continue
                }
                if (Character.isWhitespace(cp) || isWordSeparator(cp)) {
                    flushWord()
                    if (!sawRtl && seenLtrBeforeRtl && isLabelSeparator(cp)) {
                        pendingSep = true
                    }
                    continue
                }
                if (dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT || dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC) {
                    if (wordLtr) flushWord()
                    if (!sawRtl) {
                        if (seenLtrBeforeRtl && pendingSep) sepBeforeFirstRtl = true
                        sawRtl = true
                    }
                    if (first == null) first = LayoutDirection.Rtl
                    last = LayoutDirection.Rtl
                    rtlChars += 1
                    wordRtl = true
                } else if (dir == Character.DIRECTIONALITY_LEFT_TO_RIGHT) {
                    if (wordRtl) flushWord()
                    if (first == null) first = LayoutDirection.Ltr
                    last = LayoutDirection.Ltr
                    ltrChars += 1
                    wordLtr = true
                    if (!sawRtl) {
                        seenLtrBeforeRtl = true
                        pendingSep = false
                    }
                }
            }
        }

        fun flushBreak() = flushWord()

        private fun flushWord() {
            if (wordRtl) {
                rtlWords += 1
                wordRtl = false
            } else if (wordLtr) {
                ltrWords += 1
                if (sawRtl) ltrWordsAfterRtl += 1 else ltrWordsBeforeRtl += 1
                wordLtr = false
            }
        }

        fun finish(): Score {
            flushWord()
            val resolved = when {
                leadingMark != null -> leadingMark
                rtlChars == 0 && ltrChars == 0 -> null
                rtlChars == 0 -> LayoutDirection.Ltr
                first == LayoutDirection.Rtl -> LayoutDirection.Rtl
                rtlChars >= ltrChars ||
                    rtlWords > ltrWords ||
                    (rtlWords == ltrWords && last == LayoutDirection.Rtl) ||
                    (sepBeforeFirstRtl && ltrWordsBeforeRtl <= 4 && rtlWords > ltrWordsAfterRtl) -> LayoutDirection.Rtl
                else -> LayoutDirection.Ltr
            }
            return Score(resolved, rtlChars, ltrChars)
        }
    }

    fun detect(text: CharSequence): LayoutDirection? {
        if (text.isEmpty()) return null
        val scorer = Scorer()
        scorer.add(text)
        return scorer.finish().direction
    }

    fun containsRtl(text: CharSequence): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            i += Character.charCount(cp)
            val dir = Character.getDirectionality(cp)
            if (dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT || dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC) {
                return true
            }
        }
        return false
    }

    private fun isWordSeparator(cp: Int): Boolean = when (cp) {
        ':'.code, 0x2014, 0x2013, '-'.code, ','.code, ';'.code,
        0x061B, 0x060C, '('.code, ')'.code, '['.code, ']'.code, '{'.code, '}'.code,
        '"'.code, '\''.code, 0x00AB, 0x00BB -> true
        else -> false
    }

    private fun isLabelSeparator(cp: Int): Boolean =
        cp == ':'.code || cp == 0x2014 || cp == 0x2013 || cp == '-'.code
}

fun LayoutDirection.toTextDirection(): TextDirection =
    if (this == LayoutDirection.Rtl) TextDirection.Rtl else TextDirection.Ltr
