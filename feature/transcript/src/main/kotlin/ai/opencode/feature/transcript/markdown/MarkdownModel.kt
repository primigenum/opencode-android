package ai.opencode.feature.transcript.markdown

import ai.opencode.core.ui.ProseDirection
import ai.opencode.server.model.SessionLink
import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.LayoutDirection

/**
 * Inline styled text. Pure data (no Compose styles) so it can be parsed off the main thread, cached
 * and compared; renderers map it to an `AnnotatedString`.
 */
@Immutable
data class InlineText(val runs: List<InlineRun>) {
    val text: String by lazy(LazyThreadSafetyMode.PUBLICATION) { runs.joinToString("") { it.text } }

    val isEmpty: Boolean get() = runs.all { it.text.isEmpty() }

    private val cachedDirection: LayoutDirection? by lazy(LazyThreadSafetyMode.PUBLICATION) { proseScore().direction }

    fun proseScore(): ProseDirection.Score {
        val scorer = ProseDirection.Scorer()
        for (run in runs) {
            val skipped = run.code || run.codeAutolink || run.sessionChip != null ||
                run.languageIdentifier != null ||
                (run.link != null && (run.text == run.link || SessionLink.id(run.link) != null))
            if (skipped) {
                scorer.flushBreak()
                continue
            }
            scorer.add(run.text)
        }
        return scorer.finish()
    }

    fun proseDirection(): LayoutDirection? = cachedDirection

    fun containsRtl(): Boolean {
        for (run in runs) {
            if (ProseDirection.containsRtl(run.text)) return true
        }
        return false
    }

    override fun toString(): String = "InlineText(${text.length} chars, ${runs.size} runs)"

    companion object {
        val empty = InlineText(emptyList())
        fun plain(text: String): InlineText = if (text.isEmpty()) empty else InlineText(listOf(InlineRun(text)))

        /** Runs with empty ones dropped and adjacent equal-attribute runs merged (as `AttributedString` coalesces them). */
        fun coalesced(runs: List<InlineRun>): InlineText {
            val out = ArrayList<InlineRun>(runs.size)
            var pending: InlineRun? = null
            var pendingText: StringBuilder? = null
            for (run in runs) {
                if (run.text.isEmpty()) continue
                if (pending != null && pending.sameAttributes(run)) {
                    if (pendingText == null) pendingText = StringBuilder(pending.text)
                    pendingText.append(run.text)
                    continue
                }
                if (pending != null) out.add(if (pendingText == null) pending else pending.copy(text = pendingText.toString()))
                pending = run
                pendingText = null
            }
            if (pending != null) out.add(if (pendingText == null) pending else pending.copy(text = pendingText.toString()))
            return if (out.isEmpty()) empty else InlineText(out)
        }
    }
}

/**
 * One attribute run. [link] is the run's URL string (web, `opencode-file://`,
 * `opencode-session://`); [languageIdentifier] marks lifted math
 * (`MathSyntax.Delimiter.languageIdentifier`, `x-math-…`). [sessionChip] is set only by
 * `SessionLinkText.present` on the padding and label of a session link drawn as a chip.
 */
@Immutable
data class InlineRun(
    val text: String,
    val emphasized: Boolean = false,
    val strong: Boolean = false,
    val code: Boolean = false,
    val strikethrough: Boolean = false,
    val link: String? = null,
    val languageIdentifier: String? = null,
    val secondary: Boolean = false,
    val sessionChip: SessionChip? = null,
    /** True for an HTTP(S) URL autolinked inside an inline code span (not an explicit Markdown link). */
    val codeAutolink: Boolean = false,
) {
    /** Same attributes (everything but the text): adjacent runs that are can merge. */
    fun sameAttributes(other: InlineRun): Boolean =
        emphasized == other.emphasized && strong == other.strong && code == other.code &&
            strikethrough == other.strikethrough && link == other.link &&
            languageIdentifier == other.languageIdentifier && secondary == other.secondary &&
            sessionChip == other.sessionChip && codeAutolink == other.codeAutolink
}

/**
 * One session link drawn as a chip. [muted] while nothing named it yet (the short ID in code);
 * [isSubagent] picks the subagent glyph.
 */
@Immutable
data class SessionChip(val id: String, val muted: Boolean, val isSubagent: Boolean)

/** A token the syntax highlighter coloured: `[start, end)` in UTF-16 chars of the source (media's [SyntaxHighlighter]). */
typealias SyntaxToken = ai.opencode.feature.media.SyntaxHighlighter.Token

typealias SyntaxTokenKind = ai.opencode.feature.media.SyntaxHighlighter.TokenKind

/** Majority direction across directed header and body cells, breaking ties by RTL char count. */
fun tableDirection(header: List<InlineText>, rows: List<List<InlineText>>): LayoutDirection? {
    var rtlCells = 0
    var ltrCells = 0
    var rtlChars = 0
    var ltrChars = 0
    fun count(cell: InlineText) {
        val score = cell.proseScore()
        rtlChars += score.rtlChars
        ltrChars += score.ltrChars
        if (score.direction == LayoutDirection.Rtl) rtlCells += 1
        else if (score.direction == LayoutDirection.Ltr) ltrCells += 1
    }
    for (cell in header) count(cell)
    for (row in rows) {
        for (cell in row) count(cell)
    }
    if (rtlCells == 0 && ltrCells == 0) return null
    if (rtlCells > ltrCells) return LayoutDirection.Rtl
    if (ltrCells > rtlCells) return LayoutDirection.Ltr
    return if (rtlChars >= ltrChars) LayoutDirection.Rtl else LayoutDirection.Ltr
}
