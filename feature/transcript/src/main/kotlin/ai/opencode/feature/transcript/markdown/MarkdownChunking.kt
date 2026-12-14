package ai.opencode.feature.transcript.markdown

import android.icu.text.BreakIterator

/**
 * How a prose block's inline text splits into Texts small enough to be measured and drawn: at most
 * [maxChars] UTF-16 chars and [maxLines] lines each, a trailing `\n` counting as the end of the
 * chunk's last line (`\n` + 1 lines).
 */
data class Policy(val maxChars: Int = 8_000, val maxLines: Int = 160) {
    init {
        require(maxChars > 0) { "maxChars must be positive, was $maxChars" }
        require(maxLines > 0) { "maxLines must be positive, was $maxLines" }
    }
}

/** [start] until [end), in UTF-16 offsets of the original text, and [text], the slice it draws. */
data class Chunk(val start: Int, val end: Int, val text: InlineText)

/**
 * Splits one prose block's text into bounded chunks without losing a character, so a huge
 * paragraph is never laid out as one `Text`.
 *
 * Chunks are contiguous and exact: `chunks(inline).joinToString("") { it.text.text }` is the
 * original text. Greedy from each start, the end is the largest boundary that fits, preferring
 * after a `\n`, then after whitespace, then the last grapheme boundary (a cluster is never split).
 * A protected group (a contiguous run of equal link, a session chip, a formula) is never split:
 * the chunk ends before it, or the group goes alone when it alone is larger than the limits (with
 * a single cluster wider than the window, the only chunks that can pass them). Groups are aligned
 * to whole clusters (a group may include the cluster crossing its border) and overlapping groups
 * merge. The last chunk takes the whole remainder, so appending text (streaming) only grows it
 * and never moves a chunk already complete.
 *
 * The policy reads only the original text and its run attributes, so a caller that draws a
 * re-styled copy (file links checked) computes the same ranges from the original and slices the
 * copy with [slice].
 */
object MarkdownChunking {
    val Default = Policy()

    fun chunks(inline: InlineText, policy: Policy = Default): List<Chunk> {
        val text = inline.text
        if (text.length <= policy.maxChars && lines(text, 0, text.length) <= policy.maxLines) {
            return listOf(Chunk(0, text.length, inline))
        }
        val characters = BreakIterator.getCharacterInstance()
        characters.setText(text)
        val protected = protectedRanges(inline.runs, characters)
        val result = ArrayList<Chunk>()
        var start = 0
        while (start < text.length) {
            val lineLimit = lineLimit(text, start, policy)
            // The last chunk (the rest fits in the window and in the lines) is taken whole:
            // any other end inside it would move when more text arrives. Every earlier chunk
            // decides inside text already written, so it never changes as the reply streams.
            var end = if (text.length - start <= policy.maxChars && lineLimit >= text.length) {
                text.length
            } else {
                boundary(text, characters, start, minOf(text.length, start + policy.maxChars, lineLimit))
            }
            for (range in protected) {
                if (range.first < end && end <= range.last) {
                    end = if (range.first > start) range.first else range.last + 1
                    break
                }
            }
            result += Chunk(start, end, slice(inline, start, end))
            start = end
        }
        return result
    }

    /** [inline]'s runs clipped to `[start, end)`, attributes kept and text unchanged. */
    fun slice(inline: InlineText, start: Int, end: Int): InlineText {
        val length = inline.text.length
        require(start in 0..end && end <= length) { "slice($start, $end) outside 0..$length" }
        if (start == 0 && end == length) return inline
        val runs = ArrayList<InlineRun>()
        var offset = 0
        for (run in inline.runs) {
            val from = maxOf(start, offset)
            val to = minOf(end, offset + run.text.length)
            if (to > from) runs += run.copy(text = run.text.substring(from - offset, to - offset))
            offset += run.text.length
        }
        return if (runs.isEmpty()) InlineText.empty else InlineText(runs)
    }

    /** Lines in `[start, end)`: every `\n` ends a line, the last one included. */
    private fun lines(text: String, start: Int, end: Int): Int {
        var count = 1
        for (index in start until end) if (text[index] == '\n') count++
        return count
    }

    /**
     * The offset of the newline that would start line [Policy.maxLines] + 1, so a chunk ending
     * there or before holds at most [Policy.maxLines] lines; [Int.MAX_VALUE] when the window has
     * room for them all.
     */
    private fun lineLimit(text: String, start: Int, policy: Policy): Int {
        val byChars = minOf(text.length, start + policy.maxChars)
        var newlines = 0
        for (index in start until byChars) {
            if (text[index] != '\n') continue
            newlines++
            if (newlines >= policy.maxLines) return index
        }
        return Int.MAX_VALUE
    }

    /**
     * The chunk end within `[start, limit]`: after the last `\n` boundary, else after the last
     * whitespace boundary, else the last grapheme boundary. A window narrower than the first
     * cluster keeps the cluster whole (it may pass `limit`).
     */
    private fun boundary(text: String, characters: BreakIterator, start: Int, limit: Int): Int {
        var cursor = start
        var afterNewline = -1
        var afterWhitespace = -1
        var last = -1
        while (true) {
            val next = characters.following(cursor)
            if (next == BreakIterator.DONE || next > limit) break
            cursor = next
            last = next
            val before = text[next - 1]
            if (before == '\n') {
                afterNewline = next
            } else if (before.isWhitespace()) {
                afterWhitespace = next
            }
        }
        if (afterNewline > start) return afterNewline
        if (afterWhitespace > start) return afterWhitespace
        if (last > start) return last
        val forced = characters.following(start)
        return if (forced == BreakIterator.DONE) text.length else forced
    }

    /**
     * Ranges that must stay in one chunk, aligned to whole clusters: contiguous runs sharing a
     * non-null link (a link's text, a session chip's padding and label), and each formula run.
     * A range grows to the cluster crossing its border (a combining mark after a link's last
     * letter belongs with it) and ranges that then overlap merge: a split between them would
     * split the cluster they share. Ranges that only touch stay apart; their border is a
     * cluster boundary.
     */
    private fun protectedRanges(runs: List<InlineRun>, characters: BreakIterator): List<IntRange> {
        val length = runs.sumOf { it.text.length }
        val raw = ArrayList<IntRange>()
        var offset = 0
        var index = 0
        while (index < runs.size) {
            val run = runs[index]
            val link = run.link
            if (link != null) {
                val start = offset
                var end = offset
                while (index < runs.size && runs[index].link == link) {
                    end += runs[index].text.length
                    index++
                }
                if (end > start) raw += start until end
                offset = end
                continue
            }
            val end = offset + run.text.length
            if (end > offset && (run.sessionChip != null || run.languageIdentifier != null)) raw += offset until end
            offset = end
            index++
        }
        if (raw.isEmpty()) return raw
        val merged = ArrayList<IntRange>(raw.size)
        for (range in raw) {
            var start = range.first
            var end = range.last + 1
            if (!characters.isBoundary(start)) start = characters.preceding(start)
            if (!characters.isBoundary(end)) {
                val next = characters.following(end)
                end = if (next == BreakIterator.DONE) length else next
            }
            val last = merged.lastOrNull()
            if (last != null && start <= last.last) {
                merged[merged.size - 1] = minOf(last.first, start)..maxOf(last.last, end - 1)
            } else {
                merged += start until end
            }
        }
        return merged
    }
}
