package ai.opencode.feature.composer

import java.text.Normalizer
import java.util.Locale

/** Half-open UTF-16 range in the composer's draft. */
data class TextSpan(val start: Int, val end: Int) {
    init {
        require(start >= 0) { "start must be non-negative" }
        require(end > start) { "span must be non-empty" }
    }

    val length: Int get() = end - start
}

/** What the deterministic voice-correction parser read from one transcript. */
sealed interface CorrectionCommand {
    /** Re-speak the target: "no, dije X", "perdón, era X", "sorry, it was X". */
    data class Replace(val text: String) : CorrectionCommand

    /** Swap one token or phrase inside the target: "cambia A por B", "replace A with B". */
    data class Change(val from: String, val to: String) : CorrectionCommand

    /** Restore the draft before the last applied correction. */
    data object Undo : CorrectionCommand

    /** Words for the target when the user selected text. */
    data class Literal(val text: String) : CorrectionCommand

    data object Empty : CorrectionCommand
    data object Ambiguous : CorrectionCommand
}

/**
 * Deterministic Spanish/Italian/English correction commands (no LLM). Argument text keeps the
 * transcript's casing and punctuation; whitespace is only trimmed and collapsed.
 */
object CorrectionParser {
    private val whitespace = Regex("\\s+")

    private val punctuation = ".,;:!?¡¿…\"'\u2019\u201D\u201C\u2018\u00AB\u00BB()[]{}"

    private val undoPhrases = setOf(
        "deshaz",
        "deshacer",
        "deshaz eso",
        "annulla",
        "undo",
        "undo that",
    )

    private val replacePrefixes: List<String> by lazy {
        listOf(
            "no, dije ",
            "no dije ",
            "perdón, era ",
            "perdón era ",
            "perdona, era ",
            "perdón, dije ",
            "no, era ",
            "no, ho detto ",
            "scusa, era ",
            "no, i said ",
            "sorry, it was ",
            "no, it was ",
            "no, i meant ",
        ).map { foldWithOrigins(it).first }.distinct().sortedByDescending { it.length }
    }

    private val verbDelimiters: Map<String, Set<String>> = mapOf(
        "cambia" to setOf("por", "con"),
        "sostituisci" to setOf("con"),
        "change" to setOf("for"),
        "replace" to setOf("with"),
    )

    private val anyDelimiter: Set<String> = verbDelimiters.values.flatten().toSet()

    fun parse(raw: String): CorrectionCommand {
        val cleaned = raw.trim().replace(whitespace, " ")
        if (cleaned.isEmpty()) return CorrectionCommand.Empty
        if (isUndo(cleaned)) return CorrectionCommand.Undo
        replaceCommand(cleaned)?.let { return it }
        return changeCommand(cleaned) ?: CorrectionCommand.Literal(cleaned)
    }

    /** Lowercase, accent-stripped form used to compare command words and tokens. */
    fun normalize(text: String): String = foldWithOrigins(text).first

    /** [normalize] with outer punctuation ignored, for a single spoken token. */
    fun normalizeToken(token: String): String = normalize(token.trim { it.isWhitespace() || it in punctuation })

    private fun isUndo(cleaned: String): Boolean {
        val bare = cleaned.trim { it.isWhitespace() || it in punctuation }
        return bare.isNotEmpty() && normalize(bare) in undoPhrases
    }

    private fun replaceCommand(cleaned: String): CorrectionCommand? {
        val (folded, origins) = foldWithOrigins(cleaned)
        for (prefix in replacePrefixes) {
            val bare = prefix.trimEnd()
            if (folded == bare) return CorrectionCommand.Ambiguous
            if (folded.length <= prefix.length || !folded.startsWith(prefix)) continue
            val from = origins[prefix.length]
            val argument = cleaned.substring(from).trim()
            return if (argument.isEmpty()) CorrectionCommand.Ambiguous else CorrectionCommand.Replace(argument)
        }
        return null
    }

    private fun changeCommand(cleaned: String): CorrectionCommand? {
        val tokens = cleaned.split(' ')
        if (tokens.size < 2) return null
        val delimiters = verbDelimiters[normalizeToken(tokens[0])] ?: return null
        val cut = (1 until tokens.size).firstOrNull { normalizeToken(tokens[it]) in delimiters } ?: return null
        if (cut == 1 || cut == tokens.lastIndex) return CorrectionCommand.Ambiguous
        // A second delimiter in the replacement text makes the split ambiguous.
        if ((cut + 1 until tokens.size).any { normalizeToken(tokens[it]) in anyDelimiter }) return CorrectionCommand.Ambiguous
        val from = tokens.subList(1, cut).joinToString(" ").trim()
        val to = tokens.subList(cut + 1, tokens.size).joinToString(" ").trim()
        if (from.isEmpty() || to.isEmpty()) return CorrectionCommand.Ambiguous
        return CorrectionCommand.Change(from, to)
    }

    /**
     * NFD-folds [text] per code point (marks dropped, lowercase) and maps every folded UTF-16
     * index back to its start index in [text].
     */
    private fun foldWithOrigins(text: String): Pair<String, IntArray> {
        val folded = StringBuilder(text.length)
        val origins = ArrayList<Int>(text.length)
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            val decomposed = Normalizer.normalize(String(Character.toChars(codePoint)), Normalizer.Form.NFD)
            val stripped = buildString {
                var i = 0
                while (i < decomposed.length) {
                    val cp = decomposed.codePointAt(i)
                    if (!isMark(Character.getType(cp))) appendCodePoint(cp)
                    i += Character.charCount(cp)
                }
            }
            val lower = stripped.lowercase(Locale.ROOT)
            folded.append(lower)
            repeat(lower.length) { origins.add(index) }
            index += Character.charCount(codePoint)
        }
        return folded.toString() to origins.toIntArray()
    }

    private fun isMark(type: Int): Boolean =
        type == Character.NON_SPACING_MARK.toInt() ||
            type == Character.COMBINING_SPACING_MARK.toInt() ||
            type == Character.ENCLOSING_MARK.toInt()
}
