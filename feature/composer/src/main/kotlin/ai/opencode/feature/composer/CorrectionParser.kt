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

    /** Replace every wrong word in scope: "no es X, es Y". */
    data class ReplaceAll(val target: String, val replacement: String) : CorrectionCommand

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

    private const val maxReplacementLength = 120

    private val interjections: List<String> by lazy {
        listOf("oye", "oiga").map(::normalize)
    }

    private data class NegationRule(val prefix: String, val delimiters: Set<String>)

    private val negationRules: List<NegationRule> by lazy {
        listOf(
            NegationRule("no es ", setOf("es", "era")),
            NegationRule("non è ", setOf("e", "era")),
            NegationRule("no, it's not ", setOf("it's", "its")),
            NegationRule("no it's not ", setOf("it's", "its")),
            NegationRule("it's not ", setOf("it's", "its")),
        ).map { NegationRule(normalize(it.prefix), it.delimiters) }
            .sortedByDescending { it.prefix.length }
    }

    fun parse(raw: String): CorrectionCommand {
        val cleaned = raw.trim().replace(whitespace, " ")
        if (cleaned.isEmpty()) return CorrectionCommand.Empty
        if (isUndo(cleaned)) return CorrectionCommand.Undo
        replaceCommand(cleaned)?.let { return it }
        replaceAllCommand(cleaned)?.let { return it }
        return changeCommand(cleaned) ?: CorrectionCommand.Literal(cleaned)
    }

    /** Lowercase, accent-stripped form used to compare command words and tokens. */
    fun normalize(text: String): String = foldWithOrigins(text).first

    /** [normalize] with outer punctuation ignored, for a single spoken token. */
    fun normalizeToken(token: String): String =
        normalize(straightApostrophes(token.trim { it.isWhitespace() || it in punctuation }))

    private fun straightApostrophes(text: String): String =
        if ('\u2019' !in text && '\u2018' !in text) {
            text
        } else {
            buildString(text.length) {
                for (char in text) append(if (char == '\u2019' || char == '\u2018') '\'' else char)
            }
        }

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

    private fun replaceAllCommand(cleaned: String): CorrectionCommand? {
        val fixed = straightApostrophes(cleaned)
        val (folded, origins) = foldWithOrigins(fixed)
        val start = skipInterjection(folded)
        var restStart = -1
        var delimiters: Set<String> = emptySet()
        for (rule in negationRules) {
            if (folded.startsWith(rule.prefix, start)) {
                restStart = start + rule.prefix.length
                delimiters = rule.delimiters
                break
            }
            val bare = rule.prefix.trimEnd()
            if (folded.startsWith(bare, start)) {
                val next = start + bare.length
                if (next == folded.length || folded[next].isWhitespace() || folded[next] in punctuation) {
                    return CorrectionCommand.Ambiguous
                }
            }
        }
        if (restStart < 0) return null
        val tokens = tokenize(folded, restStart)
        val items = sideItems(folded, cleaned, origins, tokens)
        val delimiterIndexes = items.withIndex().mapNotNull { (index, item) ->
            val word = item as? SideItem.Word
            if (word != null && word.folded in delimiters) index else null
        }
        if (delimiterIndexes.isEmpty()) return null
        if (delimiterIndexes.size > 1) return CorrectionCommand.Ambiguous
        val cut = delimiterIndexes.single()
        val target = resolveSide(items.subList(0, cut), isReplacement = false)
        val replacement = resolveSide(items.subList(cut + 1, items.size), isReplacement = true)
        if (target !is ResolvedSide.Value || replacement !is ResolvedSide.Value) {
            return CorrectionCommand.Ambiguous
        }
        if (target.form.isEmpty() || replacement.form.isEmpty()) return CorrectionCommand.Ambiguous
        if (replacement.form.length > maxReplacementLength) return CorrectionCommand.Ambiguous
        return CorrectionCommand.ReplaceAll(target.form, replacement.form)
    }

    private fun skipInterjection(folded: String): Int {
        for (interjection in interjections) {
            if (!folded.startsWith(interjection)) continue
            val next = interjection.length
            if (next < folded.length && folded[next] !in punctuation && !folded[next].isWhitespace()) continue
            var index = next
            while (index < folded.length && (folded[index].isWhitespace() || folded[index] in punctuation)) index++
            return index
        }
        return 0
    }

    private fun tokenize(folded: String, start: Int): List<ParserToken> {
        val tokens = ArrayList<ParserToken>()
        var index = start
        while (index < folded.length) {
            while (index < folded.length && folded[index].isWhitespace()) index++
            if (index >= folded.length) break
            val rawStart = index
            while (index < folded.length && !folded[index].isWhitespace()) index++
            val rawEnd = index
            var bareStart = rawStart
            var bareEnd = rawEnd
            while (bareStart < bareEnd && folded[bareStart] in punctuation) bareStart++
            while (bareEnd > bareStart && folded[bareEnd - 1] in punctuation) bareEnd--
            if (bareStart < bareEnd) tokens.add(ParserToken(rawStart, rawEnd, bareStart, bareEnd))
        }
        return tokens
    }

    private fun sideItems(
        folded: String,
        cleaned: String,
        origins: IntArray,
        tokens: List<ParserToken>,
    ): List<SideItem> {
        val items = ArrayList<SideItem>()
        var index = 0
        while (index < tokens.size) {
            val token = tokens[index]
            val bare = folded.substring(token.bareStart, token.bareEnd)
            if (isSeparatedSpelling(bare)) {
                val canonical = bare.filter { it != '-' && it != '.' }
                items.add(
                    SideItem.Spelling(
                        canonical = canonical,
                        display = canonical.uppercase(Locale.ROOT),
                        startsPunctuated = token.hasLeadingPunctuation,
                        endsPunctuated = token.hasTrailingPunctuation,
                    ),
                )
                index++
                continue
            }
            if (isSingleLetter(bare)) {
                val letters = StringBuilder(bare)
                var end = index + 1
                while (end < tokens.size && !tokens[end - 1].hasTrailingPunctuation) {
                    val nextBare = folded.substring(tokens[end].bareStart, tokens[end].bareEnd)
                    if (!isSingleLetter(nextBare)) break
                    letters.append(nextBare)
                    end++
                }
                if (end - index >= 3) {
                    val canonical = letters.toString()
                    items.add(
                        SideItem.Spelling(
                            canonical = canonical,
                            display = canonical.uppercase(Locale.ROOT),
                            startsPunctuated = token.hasLeadingPunctuation,
                            endsPunctuated = tokens[end - 1].hasTrailingPunctuation,
                        ),
                    )
                    index = end
                    continue
                }
            }
            val display = originalSlice(cleaned, origins, token.bareStart, token.bareEnd)
            items.add(
                SideItem.Word(
                    folded = bare,
                    display = display,
                    startsPunctuated = token.hasLeadingPunctuation,
                    endsPunctuated = token.hasTrailingPunctuation,
                ),
            )
            index++
        }
        return items
    }

    private fun isSeparatedSpelling(bare: String): Boolean {
        val candidate = bare.removePrefix("-")
        if (candidate.length < 5 || candidate.none { it == '-' || it == '.' }) return false
        val parts = candidate.split('-', '.')
        return parts.size >= 3 && parts.all { it.length == 1 && it[0].isLetter() }
    }

    private fun isSingleLetter(bare: String): Boolean = bare.length == 1 && bare[0].isLetter()

    private fun originalSlice(cleaned: String, origins: IntArray, start: Int, end: Int): String {
        if (start >= end || start >= origins.size) return ""
        val originalStart = origins[start]
        val originalEnd = if (end < origins.size) origins[end] else cleaned.length
        if (originalStart >= originalEnd) return ""
        return cleaned.substring(originalStart, originalEnd)
    }

    private fun resolveSide(items: List<SideItem>, isReplacement: Boolean): ResolvedSide {
        val words = items.filterIsInstance<SideItem.Word>()
        val spellings = items.filterIsInstance<SideItem.Spelling>()
        if (items.size != words.size + spellings.size) return ResolvedSide.Invalid
        if (items.size == 1) {
            words.firstOrNull()?.let { return ResolvedSide.Value(it.display, it.folded) }
            val spelling = spellings.single()
            return ResolvedSide.Value(spelling.display, spelling.canonical)
        }
        if (items.size != 2 || words.size != 1 || spellings.size != 1) return ResolvedSide.Invalid
        val first = items[0]
        val second = items[1]
        val word = words.single()
        val spelling = spellings.single()
        return when {
            word.folded == spelling.canonical -> ResolvedSide.Value(word.display, word.folded)
            !isReplacement || first !is SideItem.Word -> ResolvedSide.Invalid
            word.folded.length < 2 -> ResolvedSide.Invalid
            !first.endsPunctuated && !second.startsPunctuated -> ResolvedSide.Invalid
            else -> ResolvedSide.Value(spelling.display, spelling.canonical)
        }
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

private data class ParserToken(
    val rawStart: Int,
    val rawEnd: Int,
    val bareStart: Int,
    val bareEnd: Int,
) {
    val hasLeadingPunctuation: Boolean get() = bareStart > rawStart
    val hasTrailingPunctuation: Boolean get() = bareEnd < rawEnd
}

private sealed interface SideItem {
    val startsPunctuated: Boolean
    val endsPunctuated: Boolean

    data class Word(
        val folded: String,
        val display: String,
        override val startsPunctuated: Boolean,
        override val endsPunctuated: Boolean,
    ) : SideItem

    data class Spelling(
        val canonical: String,
        val display: String,
        override val startsPunctuated: Boolean,
        override val endsPunctuated: Boolean,
    ) : SideItem
}

private sealed interface ResolvedSide {
    data class Value(val form: String, val canonical: String) : ResolvedSide
    data object Invalid : ResolvedSide
}
