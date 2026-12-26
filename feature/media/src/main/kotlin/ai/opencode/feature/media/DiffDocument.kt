package ai.opencode.feature.media

import ai.opencode.feature.media.DiffPreviewLines.Kind
import androidx.compose.runtime.Immutable

/**
 * A parsed patch for the transcript's diff viewer: every visible row with its old and new line
 * numbers, the added/removed counts, and a notice for patches that carry no textual lines
 * (binary files, or an empty diff). Pure, so parsing, splitting, search and quoting stay testable.
 */
@Immutable
data class DiffDocument(
    val rows: List<Row>,
    val added: Int,
    val removed: Int,
    val notice: String? = null,
) {
    val isEmpty: Boolean get() = rows.isEmpty()

    @Immutable
    data class Row(
        val kind: Kind,
        val text: String,
        val oldLine: Int? = null,
        val newLine: Int? = null,
    ) {
        val selectable: Boolean get() = kind != Kind.Hunk
        val anchorLine: Int? get() = newLine ?: oldLine
    }

    sealed interface SplitRow {
        data class Hunk(val text: String) : SplitRow
        data class Lines(val left: SplitCell?, val right: SplitCell?) : SplitRow
    }

    @Immutable
    data class SplitCell(val rowIndex: Int, val line: Int?, val kind: Kind, val text: String)

    /** Side-by-side rows: context on both sides, consecutive removed/added paired by position, hunks across. */
    fun splitRows(): List<SplitRow> {
        val result = ArrayList<SplitRow>(rows.size)
        val removed = ArrayList<IndexedValue<Row>>()
        val added = ArrayList<IndexedValue<Row>>()
        fun flush() {
            val count = maxOf(removed.size, added.size)
            for (i in 0 until count) {
                val left = removed.getOrNull(i)
                val right = added.getOrNull(i)
                result += SplitRow.Lines(
                    left = left?.let { cell(it, it.value.oldLine) },
                    right = right?.let { cell(it, it.value.newLine) },
                )
            }
            removed.clear()
            added.clear()
        }
        rows.forEachIndexed { index, row ->
            when (row.kind) {
                Kind.Hunk -> {
                    flush()
                    result += SplitRow.Hunk(row.text)
                }
                Kind.Context -> {
                    flush()
                    result += SplitRow.Lines(
                        SplitCell(index, row.oldLine, Kind.Context, row.text),
                        SplitCell(index, row.newLine, Kind.Context, row.text),
                    )
                }
                Kind.Removed -> removed += IndexedValue(index, row)
                Kind.Added -> added += IndexedValue(index, row)
            }
        }
        flush()
        return result
    }

    private fun cell(indexed: IndexedValue<Row>, line: Int?): SplitCell =
        SplitCell(indexed.index, line, indexed.value.kind, indexed.value.text)

    /** The selected rows as a quote for the composer, headed by `path:line` or `path:first-last`. */
    fun quoteText(path: String, range: IntRange): String? {
        if (range.isEmpty()) return null
        val selected = ArrayList<Row>()
        for (index in range) {
            if (index in rows.indices) selected += rows[index]
        }
        if (selected.isEmpty() || selected.none { it.selectable }) return null
        val numbers = selected.mapNotNull { it.anchorLine }
        val header = if (numbers.isEmpty()) {
            path
        } else {
            val start = numbers.min()
            val end = numbers.max()
            if (start == end) "$path:$start" else "$path:$start-$end"
        }
        val body = selected.joinToString("\n") { row ->
            when (row.kind) {
                Kind.Added -> "+${row.text}"
                Kind.Removed -> "-${row.text}"
                Kind.Context -> " ${row.text}"
                Kind.Hunk -> row.text
            }
        }
        return "$header\n$body"
    }

    companion object {
        private val hunkHeader = Regex("""^@@\s+-(\d+)(?:,(\d+))?\s+\+(\d+)(?:,(\d+))?\s+@@""")

        private data class HunkSpec(val oldStart: Int, val oldCount: Int, val newStart: Int, val newCount: Int)

        private fun parseHunk(line: String): HunkSpec? {
            val match = hunkHeader.find(line) ?: return null
            val oldStart = match.groupValues[1].toIntOrNull() ?: return null
            val oldCount = match.groupValues[2].toIntOrNull() ?: 1
            val newStart = match.groupValues[3].toIntOrNull() ?: return null
            val newCount = match.groupValues[4].toIntOrNull() ?: 1
            return HunkSpec(oldStart, oldCount, newStart, newCount)
        }

        private fun isHeader(line: String): Boolean =
            line.startsWith("diff --git ") ||
                line.startsWith("index ") ||
                line.startsWith("Index:") ||
                line.startsWith("===") ||
                line.startsWith("---") ||
                line.startsWith("+++") ||
                line.startsWith("old mode ") ||
                line.startsWith("new mode ") ||
                line.startsWith("deleted file mode ") ||
                line.startsWith("new file mode ") ||
                line.startsWith("similarity index ") ||
                line.startsWith("dissimilarity index ") ||
                line.startsWith("rename from ") ||
                line.startsWith("rename to ") ||
                line.startsWith("copy from ") ||
                line.startsWith("copy to ")

        private fun isBinary(line: String): Boolean =
            line.startsWith("Binary file") || line == "GIT binary patch"

        /**
         * Tolerant unified-diff parser: CRLF, missing headers, partial hunks, multiple hunks and
         * binary markers all read without throwing; unknown lines stay as context.
         */
        fun parse(patch: String): DiffDocument {
            val rows = ArrayList<Row>()
            var notice: String? = null
            var oldLine = 1
            var newLine = 1
            var inHunk = false
            var oldRemaining = 0
            var newRemaining = 0
            val normalized = patch.replace("\r\n", "\n").replace('\r', '\n')
            for (line in normalized.split("\n")) {
                if (inHunk && oldRemaining <= 0 && newRemaining <= 0) inHunk = false
                if (line.startsWith("@@")) {
                    rows += Row(Kind.Hunk, line)
                    val spec = parseHunk(line)
                    if (spec != null) {
                        oldLine = spec.oldStart
                        newLine = spec.newStart
                        oldRemaining = spec.oldCount
                        newRemaining = spec.newCount
                        inHunk = true
                    } else {
                        inHunk = false
                        oldRemaining = 0
                        newRemaining = 0
                    }
                    continue
                }
                if (!inHunk) {
                    if (isHeader(line)) continue
                    if (isBinary(line)) {
                        notice = line.trim()
                        break
                    }
                    if (line.isEmpty()) continue
                } else if (line.startsWith("\\")) {
                    continue
                }
                when {
                    line.startsWith("\\") -> Unit
                    line.startsWith("+") -> {
                        rows += Row(Kind.Added, line.substring(1), oldLine = null, newLine = newLine)
                        newLine += 1
                        if (inHunk) newRemaining -= 1
                    }
                    line.startsWith("-") -> {
                        rows += Row(Kind.Removed, line.substring(1), oldLine = oldLine, newLine = null)
                        oldLine += 1
                        if (inHunk) oldRemaining -= 1
                    }
                    line.startsWith(" ") -> {
                        rows += Row(Kind.Context, line.substring(1), oldLine = oldLine, newLine = newLine)
                        oldLine += 1
                        newLine += 1
                        if (inHunk) {
                            oldRemaining -= 1
                            newRemaining -= 1
                        }
                    }
                    line.isEmpty() -> {
                        if (inHunk) {
                            rows += Row(Kind.Context, "", oldLine = oldLine, newLine = newLine)
                            oldLine += 1
                            newLine += 1
                            oldRemaining -= 1
                            newRemaining -= 1
                        }
                    }
                    else -> {
                        rows += Row(Kind.Context, line, oldLine = oldLine, newLine = newLine)
                        oldLine += 1
                        newLine += 1
                        if (inHunk) {
                            oldRemaining -= 1
                            newRemaining -= 1
                        }
                    }
                }
            }
            while (rows.lastOrNull()?.let { it.kind == Kind.Context && it.text.isEmpty() } == true) rows.removeAt(rows.lastIndex)
            return DiffDocument(
                rows = rows,
                added = rows.count { it.kind == Kind.Added },
                removed = rows.count { it.kind == Kind.Removed },
                notice = notice,
            )
        }

        /** Adapts the old `DiffPreviewLines` (e.g. `replacement`) to a numbered document starting at line 1. */
        fun fromLines(lines: List<DiffPreviewLines.Line>): DiffDocument {
            var oldLine = 1
            var newLine = 1
            val rows = ArrayList<Row>(lines.size)
            for (line in lines) {
                when (line.kind) {
                    Kind.Added -> {
                        rows += Row(Kind.Added, line.text.drop(1), oldLine = null, newLine = newLine)
                        newLine += 1
                    }
                    Kind.Removed -> {
                        rows += Row(Kind.Removed, line.text.drop(1), oldLine = oldLine, newLine = null)
                        oldLine += 1
                    }
                    Kind.Context -> {
                        rows += Row(Kind.Context, line.text.drop(1), oldLine = oldLine, newLine = newLine)
                        oldLine += 1
                        newLine += 1
                    }
                    Kind.Hunk -> rows += Row(Kind.Hunk, line.text)
                }
            }
            return DiffDocument(
                rows = rows,
                added = rows.count { it.kind == Kind.Added },
                removed = rows.count { it.kind == Kind.Removed },
            )
        }
    }
}

/** Case-insensitive search over a diff document's rows, with wrapping next/previous navigation. */
object DiffSearch {
    @Immutable
    data class Match(val rowIndex: Int, val start: Int, val end: Int)

    fun matches(document: DiffDocument, query: String, limit: Int = Int.MAX_VALUE): List<Match> {
        if (query.isEmpty()) return emptyList()
        val rows = minOf(limit.coerceAtLeast(0), document.rows.size)
        val result = ArrayList<Match>()
        for (index in 0 until rows) {
            val text = document.rows[index].text
            var from = 0
            while (from <= text.length - query.length) {
                val at = text.indexOf(query, startIndex = from, ignoreCase = true)
                if (at < 0) break
                result += Match(index, at, at + query.length)
                from = at + maxOf(1, query.length)
            }
        }
        return result
    }

    fun next(current: Int, total: Int): Int =
        if (total <= 0) -1 else ((current.coerceAtLeast(0) + 1) % total)

    fun previous(current: Int, total: Int): Int =
        if (total <= 0) -1 else if (current <= 0) total - 1 else (current - 1) % total
}
