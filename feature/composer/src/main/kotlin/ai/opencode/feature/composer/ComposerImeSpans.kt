package ai.opencode.feature.composer

import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.UnderlineSpan
import android.view.inputmethod.InputConnection
import android.view.inputmethod.TextAttribute
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.style.TextDecoration
import kotlin.math.min

/** One IME-marked UTF-16 range, painted with the host's danger colour. */
internal data class ImeMark(val start: Int, val end: Int, val underline: Boolean)

/**
 * Compose-state holder of the IME's spelling marks: the text snapshot they were captured for and
 * the marked ranges. The IME's own colour is not stored because the host paints every mark with
 * its theme danger colour; only whether the payload underlined the range survives.
 */
@Stable
internal class ImeSpellMarks {
    var snapshot by mutableStateOf("")
        private set
    var marks by mutableStateOf<List<ImeMark>>(emptyList())
        private set

    /** Clears every mark and forgets the snapshot (connection closed or field released). */
    fun clear() {
        marks = emptyList()
        snapshot = ""
    }

    /**
     * Shifts, drops or keeps the marks across the edit from the snapshot to [newText]: ranges
     * before the edit stay, ranges after it shift, and ranges touched by the edit are dropped
     * (their characters no longer match what the IME marked).
     */
    fun reconcile(newText: String) {
        val old = snapshot
        if (newText == old) return
        snapshot = newText
        val oldMarks = marks
        if (oldMarks.isEmpty()) return
        val next = reconcileImeMarks(old, oldMarks, newText)
        if (next != oldMarks) marks = next
    }

    /** Validated [newMarks] (in snapshot offsets) merge with the current marks and normalize. */
    fun addMarks(newMarks: List<ImeMark>) {
        val valid = newMarks.filter { it.start >= 0 && it.end <= snapshot.length && it.start < it.end }
        if (valid.isEmpty()) return
        marks = normalizeImeMarks(marks + valid, snapshot.length)
    }

    /** Drops the marks overlapping [start, end) because a new IME payload replaces that region. */
    fun clearRange(start: Int, end: Int) {
        if (marks.isEmpty() || start >= end) return
        val next = marks.filterNot { it.start < end && it.end > start }
        if (next != marks) marks = next
    }
}

/**
 * Shifts, drops or keeps [oldMarks] across the edit from [oldText] to [newText]: ranges before the
 * edit stay, ranges after it shift, and ranges touched by the edit are dropped (their characters no
 * longer match what the IME marked).
 */
internal fun reconcileImeMarks(oldText: String, oldMarks: List<ImeMark>, newText: String): List<ImeMark> {
    if (newText == oldText || oldMarks.isEmpty()) return oldMarks
    val prefix = commonPrefix(oldText, newText)
    val suffix = commonSuffix(oldText, newText, prefix)
    val oldEditEnd = oldText.length - suffix
    val delta = newText.length - oldText.length
    val removed = oldEditEnd > prefix
    val kept = oldMarks.mapNotNull { mark ->
        when {
            mark.end <= prefix -> mark
            removed && mark.start >= oldEditEnd -> mark.shifted(delta)
            removed -> null
            // Pure insertion: marks at or after the insertion point shift. Inserting inside a
            // marked range changes its word, so the mark is dropped.
            mark.start >= prefix -> mark.shifted(delta)
            else -> null
        }
    }
    return normalizeImeMarks(kept, newText.length)
}

private fun ImeMark.shifted(delta: Int) = copy(start = start + delta, end = end + delta)

private fun commonPrefix(a: String, b: String): Int {
    val limit = min(a.length, b.length)
    var n = 0
    while (n < limit && a[n] == b[n]) n++
    return n
}

private fun commonSuffix(a: String, b: String, prefix: Int): Int {
    val limit = min(a.length - prefix, b.length - prefix)
    var n = 0
    while (n < limit && a[a.length - 1 - n] == b[b.length - 1 - n]) n++
    return n
}

/** Clamps ranges to [length] and splits/merges overlaps into sorted disjoint marks. */
internal fun normalizeImeMarks(list: List<ImeMark>, length: Int): List<ImeMark> {
    val bounded = list.mapNotNull { mark ->
        val start = mark.start.coerceIn(0, length)
        val end = mark.end.coerceIn(0, length)
        if (start < end) mark.copy(start = start, end = end) else null
    }
    if (bounded.isEmpty()) return emptyList()
    val boundaries = bounded.flatMap { listOf(it.start, it.end) }.distinct().sorted()
    val result = mutableListOf<ImeMark>()
    for (i in 0 until boundaries.size - 1) {
        val start = boundaries[i]
        val end = boundaries[i + 1]
        if (start >= end) continue
        var covered = false
        var underline = false
        for (mark in bounded) {
            if (mark.start <= start && mark.end >= end) {
                covered = true
                if (mark.underline) underline = true
            }
        }
        if (!covered) continue
        val last = result.lastOrNull()
        if (last != null && last.end == start && last.underline == underline) {
            result[result.lastIndex] = last.copy(end = end)
        } else {
            result += ImeMark(start, end, underline)
        }
    }
    return result
}

/**
 * Extracts the IME spelling marks from a `Spanned` payload inserted at [baseOffset] in
 * [targetText]. Only `ForegroundColorSpan` creates a mark: most IMEs underline the word being
 * composed, so a bare `UnderlineSpan` must not paint text as a misspelling; it only adds the
 * underline to a range that is already coloured. A range whose characters in [targetText] differ
 * from the payload is dropped because the offsets no longer map.
 */
internal fun extractImeMarks(spanned: CharSequence, baseOffset: Int, targetText: String): List<ImeMark> {
    if (spanned !is Spanned) return emptyList()
    val length = spanned.length
    val colored = spanned.getSpans(0, length, ForegroundColorSpan::class.java).mapNotNull { span ->
        spanRange(spanned, span, length)
    }
    if (colored.isEmpty()) return emptyList()
    val underlined = spanned.getSpans(0, length, UnderlineSpan::class.java).mapNotNull { span ->
        spanRange(spanned, span, length)
    }
    val coloredMarks = normalizeImeMarks(colored.map { ImeMark(it.start, it.end, underline = false) }, length)
    val local = decorateWithUnderline(coloredMarks, underlined)
    return local.mapNotNull { segment ->
        val start = baseOffset + segment.start
        val end = baseOffset + segment.end
        if (start < 0 || end > targetText.length || start >= end) return@mapNotNull null
        if (spanned.subSequence(segment.start, segment.end).toString() != targetText.substring(start, end)) {
            return@mapNotNull null
        }
        ImeMark(start, end, segment.underline)
    }
}

/** Splits the coloured marks wherever an underline starts or ends and flags the underlined pieces. */
private fun decorateWithUnderline(colored: List<ImeMark>, underlined: List<SpanBounds>): List<ImeMark> {
    if (underlined.isEmpty()) return colored
    val result = mutableListOf<ImeMark>()
    for (mark in colored) {
        val cuts = (listOf(mark.start, mark.end) + underlined.flatMap { listOf(it.start, it.end) })
            .filter { it in mark.start..mark.end }
            .distinct()
            .sorted()
        for (i in 0 until cuts.size - 1) {
            val start = cuts[i]
            val end = cuts[i + 1]
            val underline = underlined.any { it.start <= start && it.end >= end }
            val last = result.lastOrNull()
            if (last != null && last.end == start && last.underline == underline) {
                result[result.lastIndex] = last.copy(end = end)
            } else {
                result += ImeMark(start, end, underline)
            }
        }
    }
    return result
}

private data class SpanBounds(val start: Int, val end: Int)

private fun spanRange(spanned: Spanned, span: Any, length: Int): SpanBounds? {
    val start = spanned.getSpanStart(span).coerceIn(0, length)
    val end = spanned.getSpanEnd(span).coerceIn(0, length)
    return if (start < end) SpanBounds(start, end) else null
}

/**
 * Wraps the IME's [InputConnection] to capture `Spanned` spelling marks before Compose's stateless
 * connection drops them: `commitText` and the 3-arg overloads call `toString()`, and
 * `finishComposingText` clears its composing annotations. Everything else delegates unchanged.
 */
internal class ImeSpanTrackingConnection(
    private val delegate: InputConnection,
    private val marks: ImeSpellMarks,
    private val state: TextFieldState,
) : InputConnection by delegate {

    override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
        val base = compositionBase()
        val result = delegate.setComposingText(text, newCursorPosition)
        capture(text, base)
        return result
    }

    override fun setComposingText(
        text: CharSequence,
        newCursorPosition: Int,
        textAttribute: TextAttribute?,
    ): Boolean {
        val base = compositionBase()
        val result = delegate.setComposingText(text, newCursorPosition, textAttribute)
        capture(text, base)
        return result
    }

    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
        val base = compositionBase()
        val result = delegate.commitText(text, newCursorPosition)
        capture(text, base)
        return result
    }

    override fun commitText(
        text: CharSequence,
        newCursorPosition: Int,
        textAttribute: TextAttribute?,
    ): Boolean {
        val base = compositionBase()
        val result = delegate.commitText(text, newCursorPosition, textAttribute)
        capture(text, base)
        return result
    }

    override fun finishComposingText(): Boolean {
        val result = delegate.finishComposingText()
        // Compose clears its own composing annotations here; the captured marks outlive the
        // composition so confirmed words keep their colour.
        marks.reconcile(state.text.toString())
        return result
    }

    override fun closeConnection() {
        delegate.closeConnection()
        marks.clear()
    }

    // The insertion replaces the composing region or the selection; reading it before delegating
    // is the only way to know where the payload starts once Compose has moved the caret.
    private fun compositionBase(): Int = state.composition?.min ?: state.selection.min

    private fun capture(text: CharSequence?, base: Int) {
        val newText = state.text.toString()
        marks.reconcile(newText)
        if (text == null) return
        // The new payload replaces whatever the IME had marked in its range, even when the payload
        // is plain or only underlined: no new mark is extracted then, so the old one must go.
        imePayloadRange(base, text, newText)?.let { range -> marks.clearRange(range.first, range.last + 1) }
        marks.addMarks(extractImeMarks(text, base, newText))
    }
}

/**
 * The `[first, last]` range of [newText] that [payload] landed on after being inserted at
 * [base], or null when the payload did not land there (offsets out of bounds, empty payload or
 * different characters, e.g. the IME moved the caret elsewhere).
 */
internal fun imePayloadRange(base: Int, payload: CharSequence, newText: String): IntRange? {
    val text = payload.toString()
    if (text.isEmpty() || base < 0) return null
    val end = base + text.length
    if (end > newText.length) return null
    if (!newText.regionMatches(base, text, 0, text.length)) return null
    return base until end
}

/**
 * Paints the autocomplete styling (when enabled) and every valid IME mark with the theme's danger
 * colour, underlined when the IME underlined it. Read-only over the state: only [TextFieldBuffer.addStyle]
 * is used, never a state edit.
 */
internal class ComposerImeOutputTransformation(
    private val autocomplete: () -> OutputTransformation?,
    private val marks: () -> List<ImeMark>,
    private val danger: Color,
) : OutputTransformation {
    override fun TextFieldBuffer.transformOutput() {
        autocomplete()?.let { applyOutputTransformation(it, this) }
        val current = marks()
        val textLength = length
        for (mark in current) {
            if (mark.start < 0 || mark.end > textLength || mark.start >= mark.end) continue
            addStyle(
                SpanStyle(
                    color = danger,
                    textDecoration = if (mark.underline) TextDecoration.Underline else null,
                ),
                mark.start,
                mark.end,
            )
        }
    }
}

private fun applyOutputTransformation(transformation: OutputTransformation, buffer: TextFieldBuffer) {
    with(transformation) { buffer.transformOutput() }
}
