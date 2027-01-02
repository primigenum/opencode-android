package ai.opencode.feature.transcript.markdown

import ai.opencode.feature.media.MemoryWarningCenter
import ai.opencode.feature.media.SyntaxHighlighter
import ai.opencode.server.model.AgentFileReference
import ai.opencode.server.model.SessionLink
import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.LayoutDirection

/** One rendered Markdown block. Inline text is [InlineText], parsed by [InlineMarkdownParser]. */
@Immutable
data class OpenCodeMarkdownBlock(val id: Int, val kind: Kind, val direction: LayoutDirection? = null) {
    sealed interface Kind {
        data class Paragraph(val text: InlineText) : Kind
        data class NumberedItem(val marker: String, val text: InlineText) : Kind
        /** A bullet (`•`), a task box (`[ ]`, `[~]`, `[x]`) or a nested numbered item; `level` 0 is top level. */
        data class ListItem(val marker: String, val level: Int, val text: InlineText) : Kind
        data class Blockquote(val text: InlineText) : Kind
        data class Heading(val level: Int, val text: InlineText) : Kind
        data class Code(val code: HighlightedCode) : Kind
        /** `alignments` has one entry per header cell. */
        data class Table(val header: List<InlineText>, val rows: List<List<InlineText>>, val alignments: List<TableAlignment>) : Kind
        data class Image(val alt: String, val source: String) : Kind
        data class PullRequest(val title: String, val url: String) : Kind
        /** A thematic break (`---`, `***`, `___`). */
        data object Divider : Kind
        /** Cards for media and documents the agent pointed at. */
        data class Files(val files: List<AgentFileReference>) : Kind
        /** Display math (`$$…$$`, `\[…\]`), typeset natively. */
        data class Math(val math: MathBlock) : Kind
        /** A finished ```` ```mermaid ```` fence, drawn as a diagram. While its fence is still open it streams as code. */
        data class Mermaid(val source: String) : Kind
    }

    enum class TableAlignment(val separator: String) { Default("---"), Left(":---"), Center(":---:"), Right("---:") }

    @Immutable
    data class MathBlock(val source: String, /** The lines as written, delimiters included, for copying. */ val raw: String)

    /**
     * A fenced block with its highlighted tokens. Equality is source and language only: the tokens
     * are derived from them. [reusing] continues a previous highlight of the same language whose
     * safe prefix this source still starts with.
     */
    @Immutable
    class HighlightedCode(val source: String, val language: String?, reusing: HighlightedCode? = null) {
        private val result: SyntaxHighlighter.Result = SyntaxHighlighter.highlightIncremental(
            source,
            language,
            previous = reusing?.takeIf { it.language == language }?.let {
                SyntaxHighlighter.Previous(it.source, it.result.safePrefixUTF8Count, it.result.safePrefixTokens)
            },
        )

        val tokens: List<SyntaxToken> get() = result.tokens
        val safePrefixUTF8Count: Int get() = result.safePrefixUTF8Count
        /** The safe prefix in UTF-16 chars, for reuse checks against Kotlin strings. */
        internal val safePrefixLength: Int by lazy(LazyThreadSafetyMode.PUBLICATION) {
            SyntaxHighlighter.utf16Offset(source, result.safePrefixUTF8Count) ?: 0
        }

        /** Whether [code] still starts with this highlight's safe prefix. */
        internal fun prefixMatches(code: String): Boolean =
            safePrefixUTF8Count > 0 && code.length >= safePrefixLength && code.regionMatches(0, source, 0, safePrefixLength)

        override fun equals(other: Any?): Boolean =
            other is HighlightedCode && other.source == source && other.language == language
        override fun hashCode(): Int = source.hashCode() * 31 + (language?.hashCode() ?: 0)
        override fun toString(): String = "HighlightedCode(language=$language, ${source.length} chars)"
    }

    /** The block back as Markdown, for copying a reply; null for blocks derived from text already in the reply. */
    val markdown: String?
        get() = when (val kind = kind) {
            is Kind.Paragraph -> markdown(kind.text)
            is Kind.NumberedItem -> "${kind.marker} ${markdown(kind.text)}"
            is Kind.ListItem -> "  ".repeat(kind.level) +
                (if (kind.marker == "•") "-" else if (kind.marker in taskMarkers) "- ${kind.marker}" else kind.marker) +
                " " + markdown(kind.text)
            is Kind.Blockquote -> markdown(kind.text).split('\n').joinToString("\n") { "> $it" }
            is Kind.Heading -> "#".repeat(kind.level) + " " + markdown(kind.text)
            is Kind.Code -> "```${kind.code.language ?: ""}\n${kind.code.source}\n```"
            is Kind.Table -> (listOf(kind.header.map(::tableCellMarkdown), kind.alignments.map { it.separator }) + kind.rows.map { row -> row.map(::tableCellMarkdown) })
                .joinToString("\n") { cells -> "| " + cells.joinToString(" | ") + " |" }
            is Kind.Image -> "![${kind.alt}](${kind.source})"
            Kind.Divider -> "---"
            is Kind.Math -> kind.math.raw
            is Kind.Mermaid -> "```mermaid\n${kind.source}\n```"
            // Derived from text that is already in the reply.
            is Kind.PullRequest, is Kind.Files -> null
        }

    /**
     * Inline parsing is a pure function of its source. Share only those results, not block
     * structure: a later character can still turn prose into a table. Keys are the exact source
     * (Kotlin string equality never folds Unicode), bounded by entry count and retained UTF-8
     * bytes, evicted oldest first. A memory warning empties all three tables.
     */
    class InlineCache(
        private val maximumEntries: Int = 512,
        private val maximumSourceBytes: Int = 128 * 1024,
        memoryWarnings: MemoryWarningCenter? = null,
    ) {
        init {
            require(maximumEntries >= 0 && maximumSourceBytes >= 0)
        }

        data class Entry(val attributed: InlineText, val cardFiles: List<AgentFileReference>)

        sealed interface SegmentItem {
            data class Block(val kind: Kind, val cardFiles: List<AgentFileReference>) : SegmentItem
            data class CardFiles(val files: List<AgentFileReference>) : SegmentItem
            data class PushDirection(val tag: String, val direction: LayoutDirection?, val inherit: Boolean = false, val raw: String? = null) : SegmentItem
            data class PopDirection(val tag: String, val raw: String, val afterParagraph: Boolean = false, val inline: Boolean = false) : SegmentItem
        }

        data class TableRowEntry(val cells: List<InlineText>, val cardFiles: List<AgentFileReference>)

        private class Table<V> {
            val values = LinkedHashMap<String, V>()
            val sizes = HashMap<String, Int>()
            var bytes = 0

            fun clear() {
                values.clear()
                sizes.clear()
                bytes = 0
            }

            fun insert(value: V, key: String, keyBytes: Int, maximumEntries: Int, maximumBytes: Int) {
                if (values.containsKey(key)) return
                while (values.isNotEmpty() && (values.size >= maximumEntries || bytes + keyBytes > maximumBytes)) {
                    val evicted = values.keys.first()
                    values.remove(evicted)
                    bytes -= sizes.remove(evicted) ?: 0
                }
                values[key] = value
                sizes[key] = keyBytes
                bytes += keyBytes
            }
        }

        private val lock = Any()
        private val inlines = Table<Entry>()
        private val segments = Table<List<SegmentItem>>()
        private val tableRows = Table<TableRowEntry>()

        init {
            memoryWarnings?.observe(::clear)
        }

        val entryCount: Int get() = synchronized(lock) { inlines.values.size }
        val retainedSourceBytes: Int get() = synchronized(lock) { inlines.bytes }
        val allEntryCount: Int get() = synchronized(lock) { inlines.values.size + segments.values.size + tableRows.values.size }

        fun clear() {
            synchronized(lock) {
                inlines.clear()
                segments.clear()
                tableRows.clear()
            }
        }

        fun parse(text: String): Entry {
            synchronized(lock) { inlines.values[text] }?.let { return it }
            val bytes = SwiftText.utf8Length(text)
            if (maximumEntries <= 0 || bytes > maximumSourceBytes) return uncachedInlineEntry(text)
            // Live projection and a row's lookup can miss simultaneously. Neither holds the lock
            // while parsing; a duplicate miss is harmless.
            val parsed = uncachedInlineEntry(text)
            synchronized(lock) { inlines.insert(parsed, text, bytes, maximumEntries, maximumSourceBytes) }
            return parsed
        }

        fun parseCompletedSegment(segment: String): List<SegmentItem> {
            synchronized(lock) { segments.values[segment] }?.let { return it }
            val bytes = SwiftText.utf8Length(segment)
            if (maximumEntries <= 0 || bytes > maximumSourceBytes) return parseTextSegment(segment, this)
            val parsed = parseTextSegment(segment, this)
            synchronized(lock) { segments.insert(parsed, segment, bytes, maximumEntries, maximumSourceBytes) }
            return parsed
        }

        fun parseTableRow(line: String): TableRowEntry {
            synchronized(lock) { tableRows.values[line] }?.let { return it }
            val bytes = SwiftText.utf8Length(line)
            if (maximumEntries <= 0 || bytes > maximumSourceBytes) return uncachedTableRow(line, this)
            val parsed = uncachedTableRow(line, this)
            synchronized(lock) { tableRows.insert(parsed, line, bytes, maximumEntries, maximumSourceBytes) }
            return parsed
        }

        companion object {
            /** The process-wide cache: pure parse results, no business state. */
            val shared: InlineCache = InlineCache(memoryWarnings = MemoryWarningCenter.default)
        }
    }

    companion object {
        /** List markers of open, in-progress and done task items. */
        const val openTask = "[ ]"
        const val activeTask = "[~]"
        const val doneTask = "[x]"
        val taskMarkers: List<String> = listOf(openTask, activeTask, doneTask)

        /** The blocks back as Markdown, for copying a reply. */
        fun markdown(blocks: List<OpenCodeMarkdownBlock>): String {
            val result = StringBuilder()
            var previousIsListItem = false
            for (block in blocks) {
                val markdown = block.markdown ?: continue
                val isListItem = block.kind is Kind.NumberedItem || block.kind is Kind.ListItem
                if (result.isNotEmpty()) result.append(if (previousIsListItem && isListItem) "\n" else "\n\n")
                result.append(markdown)
                previousIsListItem = isListItem
            }
            return result.toString()
        }

        /** Inline formatting back as Markdown: bold, italic, code, and links. */
        fun markdown(inline: InlineText): String = markdown(inline, escapingPipes = false)

        private fun tableCellMarkdown(inline: InlineText): String = markdown(inline, escapingPipes = true)

        /** With [escapingPipes], every pipe outside math is escaped so the text stays in one table cell. */
        private fun markdown(inline: InlineText, escapingPipes: Boolean): String {
            val result = StringBuilder()
            var i = 0
            while (i < inline.runs.size) {
                val run = inline.runs[i]
                val math = MathSyntax.Delimiter.from(run.languageIdentifier)
                if (run.code && math == null && (run.link == null || run.codeAutolink)) {
                    val span = StringBuilder(run.text)
                    i++
                    while (i < inline.runs.size) {
                        val next = inline.runs[i]
                        if (!next.code || MathSyntax.Delimiter.from(next.languageIdentifier) != null ||
                            (next.link != null && !next.codeAutolink) ||
                            next.emphasized != run.emphasized || next.strong != run.strong || next.strikethrough != run.strikethrough
                        ) break
                        span.append(next.text)
                        i++
                    }
                    val code = span.toString()
                    result.append(codeSpanMarkdown(if (escapingPipes) code.replace("|", "\\|") else code))
                    continue
                }
                var piece = run.text
                if (math != null) piece = math.open + piece + math.close
                if (run.code && math == null) {
                    piece = codeSpanMarkdown(if (escapingPipes) piece.replace("|", "\\|") else piece)
                } else {
                    if (escapingPipes && math == null) piece = escapeTablePipes(piece)
                    if (run.emphasized) piece = "*$piece*"
                    if (run.strong) piece = "**$piece**"
                }
                val link = run.link
                if (link != null && AgentFileReference.fromLinkURL(link) == null && SessionLink.id(link) == null) {
                    piece = "[$piece]($link)"
                }
                result.append(piece)
                i++
            }
            return result.toString()
        }

        /** [text] with each pipe escaped, doubling the backslashes before it so they stay literal. */
        private fun escapeTablePipes(text: String): String {
            if (text.indexOf('|') < 0) return text
            val result = StringBuilder(text.length + 4)
            var backslashes = 0
            for (character in text) {
                if (character == '\\') {
                    backslashes++
                    result.append(character)
                } else if (character == '|') {
                    result.append("\\".repeat(backslashes))
                    backslashes = 0
                    result.append("\\|")
                } else {
                    backslashes = 0
                    result.append(character)
                }
            }
            return result.toString()
        }

        private fun codeSpanMarkdown(text: String): String {
            var maxRun = 0
            var current = 0
            for (c in text) {
                if (c == '`') {
                    current++
                    if (current > maxRun) maxRun = current
                } else {
                    current = 0
                }
            }
            if (maxRun == 0) return "`$text`"
            val fence = "`".repeat(maxRun + 1)
            val pad = if (text.startsWith('`') || text.endsWith('`') || (text.startsWith(' ') && text.endsWith(' ') && text.any { it != ' ' })) " " else ""
            return "$fence$pad$text$pad$fence"
        }

        /**
         * [text] with CRLF line endings as LF. Models sometimes stream `\r\n` (seen from
         * opencode/big-pickle on a live server), and lines here split on `\n` never inside `\r\n`,
         * so a reply's lists and paragraphs collapsed into one paragraph showing literal `- `
         * markers.
         */
        fun lineFeeds(text: String): String = if (text.indexOf('\r') < 0) text else text.replace("\r\n", "\n")

        /**
         * The blocks of [text]. [reusing] is the row's previous blocks: their code highlights
         * continue instead of starting over.
         */
        fun blocks(
            text: String,
            inlineCache: InlineCache? = InlineCache.shared,
            reusing: List<OpenCodeMarkdownBlock> = emptyList(),
        ): List<OpenCodeMarkdownBlock> {
            val text = lineFeeds(text)
            // The previous row already owns these values. No growing code cache or incremental
            // grammar state survives a stream or a navigation change.
            val previousCodes = reusing.mapNotNull { (it.kind as? Kind.Code)?.code }
            var codeOrdinal = 0
            val blocks = ArrayList<OpenCodeMarkdownBlock>()
            val seenFiles = HashSet<String>()
            val directions = ArrayDeque<Pair<String, LayoutDirection?>>()
            val segments = codeFenceSegments(text)
            for ((index, segment) in segments.withIndex()) {
                if (index % 2 == 0) {
                    val items = if (index + 1 < segments.size && inlineCache != null) {
                        inlineCache.parseCompletedSegment(segment)
                    } else {
                        parseTextSegment(segment, inlineCache)
                    }
                    appendSegmentItems(items, blocks, seenFiles, directions)
                } else {
                    val (language, code) = fence(segment)
                    if (code.isEmpty()) continue
                    // Only a closed fence is drawn; an open one is still streaming.
                    if (index + 1 < segments.size && language?.lowercase() == "mermaid") {
                        blocks.add(OpenCodeMarkdownBlock(blocks.size, Kind.Mermaid(code)))
                        continue
                    }
                    val currentOrdinal = codeOrdinal
                    codeOrdinal++
                    val atOrdinal = previousCodes.getOrNull(currentOrdinal)
                    val candidate = if (atOrdinal != null && atOrdinal.language == language &&
                        (atOrdinal.source == code || atOrdinal.prefixMatches(code))
                    ) {
                        atOrdinal
                    } else {
                        previousCodes.firstOrNull { it.language == language && it.source == code }
                            ?: previousCodes.lastOrNull { it.language == language && it.prefixMatches(code) }
                    }
                    val highlighted = if (candidate != null && candidate.source == code) candidate
                    else HighlightedCode(code, language, candidate)
                    blocks.add(OpenCodeMarkdownBlock(blocks.size, Kind.Code(highlighted)))
                }
            }
            return blocks
        }

        /** A fenced segment's language hint and trimmed source. */
        fun fence(segment: String): Pair<String?, String> {
            var newline = -1
            for (i in segment.indices) {
                if (segment[i] == '\n' && (i == 0 || segment[i - 1] != '\r')) {
                    newline = i
                    break
                }
            }
            if (newline < 0) return null to SwiftText.trimWhitespaceAndNewlines(segment)
            val hint = SwiftText.trimWhitespace(segment.substring(0, newline))
            val code = segment.substring(newline + 1)
                .trimStart(SwiftText::isNewline)
                .trimEnd(SwiftText::isWhitespaceOrNewline)
            return (hint.ifEmpty { null }) to code
        }

        private fun isTick(c: Char): Boolean = c == '`' || c == '\u1FEF' // U+1FEF GREEK VARIA is canonically "`".

        /**
         * The text split at every ```` ``` ````, on grapheme clusters, so a fence whose last
         * backtick carries a combining mark or joiner is not a fence.
         */
        fun codeFenceSegments(text: String): List<String> {
            val n = text.length
            var segments: ArrayList<String>? = null
            var segmentStart = 0
            var i = 0
            while (i + 2 < n) {
                if (isTick(text[i]) && isTick(text[i + 1]) && isTick(text[i + 2]) &&
                    !(i + 3 < n && SwiftText.extendsGrapheme(text[i + 3]))
                ) {
                    if (segments == null) segments = ArrayList()
                    segments.add(text.substring(segmentStart, i))
                    segmentStart = i + 3
                    i += 3
                    continue
                }
                i++
            }
            if (segments == null) return listOf(text)
            segments.add(text.substring(segmentStart))
            return segments
        }

        fun appendSegmentItems(
            items: List<InlineCache.SegmentItem>,
            blocks: MutableList<OpenCodeMarkdownBlock>,
            seenFiles: MutableSet<String>,
            directions: ArrayDeque<Pair<String, LayoutDirection?>> = ArrayDeque(),
        ) {
            for (item in items) {
                val cardFiles = when (item) {
                    is InlineCache.SegmentItem.Block -> {
                        val direction = when (item.kind) {
                            is Kind.Code, is Kind.Mermaid, is Kind.Math -> null
                            else -> directions.lastOrNull()?.second
                        }
                        blocks.add(OpenCodeMarkdownBlock(blocks.size, item.kind, direction))
                        item.cardFiles
                    }
                    is InlineCache.SegmentItem.CardFiles -> item.files
                    is InlineCache.SegmentItem.PushDirection -> {
                        if (item.inherit) {
                            if (directions.isNotEmpty() && directions.size < MAX_HTML_DIR_DEPTH) {
                                directions.addLast(item.tag to directions.last().second)
                            } else if (item.raw != null) {
                                blocks.add(OpenCodeMarkdownBlock(blocks.size, Kind.Paragraph(InlineText.plain(item.raw)), null))
                            }
                        } else if (directions.size < MAX_HTML_DIR_DEPTH) {
                            directions.addLast(item.tag to item.direction)
                        }
                        continue
                    }
                    is InlineCache.SegmentItem.PopDirection -> {
                        if (directions.isNotEmpty() && directions.last().first.equals(item.tag, ignoreCase = true)) {
                            directions.removeLast()
                        } else {
                            val previous = if (item.afterParagraph) blocks.lastOrNull() else null
                            if (previous != null && previous.kind is Kind.Paragraph) {
                                val sep = if (item.inline) "" else "\n"
                                val merged = InlineText(previous.kind.text.runs + InlineRun(sep + item.raw))
                                blocks[blocks.lastIndex] = previous.copy(kind = Kind.Paragraph(merged))
                            } else {
                                blocks.add(OpenCodeMarkdownBlock(blocks.size, Kind.Paragraph(InlineText.plain(item.raw)), directions.lastOrNull()?.second))
                            }
                        }
                        continue
                    }
                }
                if (cardFiles.isEmpty()) continue
                val unseen = cardFiles.filter { seenFiles.add(it.path) }
                if (unseen.isNotEmpty()) blocks.add(OpenCodeMarkdownBlock(blocks.size, Kind.Files(unseen)))
            }
        }

        fun parseTextSegment(segment: String, cache: InlineCache?): List<InlineCache.SegmentItem> {
            val items = ArrayList<InlineCache.SegmentItem>()
            val paragraph = ArrayList<String>()
            var listMarker: String? = null
            var listLevel = 0
            // Indents of the open list's levels, so `-` under `2.` nests whether the author
            // indented two, three, or four spaces.
            val listIndents = ArrayList<Int>()

            fun flushParagraph() {
                var text = SwiftText.trimWhitespaceAndNewlines(paragraph.joinToString("\n"))
                paragraph.clear()
                try {
                    if (text.isEmpty()) return
                    // A task item (`- [ ] ...`, `- [~] ...`, `- [x] ...`) takes its box as the marker.
                    if (listMarker == "•") {
                        val lowered = text.lowercase()
                        val box = taskMarkers.firstOrNull { lowered.startsWith("$it ") }
                        if (box != null) {
                            listMarker = box
                            text = SwiftText.trimWhitespace(text.substring(box.length))
                        }
                    }
                    val marker = listMarker
                    val wrapped = if (marker != null) unwrapSingleDirTag(text) else null
                    val body = wrapped?.second ?: text
                    if (wrapped != null) items.add(InlineCache.SegmentItem.PushDirection(wrapped.first.first, wrapped.first.second))
                    val parsed = inlineEntry(body, cache)
                    val kind: Kind = when {
                        marker != null && marker != "•" && marker !in taskMarkers && listLevel == 0 -> Kind.NumberedItem(marker, parsed.attributed)
                        marker != null -> Kind.ListItem(marker, listLevel, parsed.attributed)
                        else -> Kind.Paragraph(parsed.attributed)
                    }
                    items.add(InlineCache.SegmentItem.Block(kind, parsed.cardFiles))
                    if (wrapped != null) items.add(InlineCache.SegmentItem.PopDirection(wrapped.first.first, "</${wrapped.first.first}>"))
                    appendPullRequests(body, items)
                } finally {
                    listMarker = null
                }
            }

            val lines = SwiftText.lines(segment)
            var index = 0
            while (index < lines.size) {
                var rawLine = lines[index]
                var trimmed = SwiftText.trimWhitespace(rawLine)
                val deferredCloses = ArrayList<Pair<String, String>>()

                // Blank lines end the current paragraph so real paragraph gaps render.
                if (trimmed.isEmpty()) {
                    flushParagraph()
                    index++
                    continue
                }

                var unwrapped = 0
                var skippedSelfClosing = false
                while (trimmed.startsWith("<") && unwrapped < MAX_HTML_DIR_DEPTH) {
                    val closeTag = htmlDirClose(trimmed)
                    if (closeTag != null) {
                        val hadParagraph = paragraph.isNotEmpty() && listMarker == null
                        flushParagraph()
                        listIndents.clear()
                        items.add(InlineCache.SegmentItem.PopDirection(closeTag, trimmed, afterParagraph = hadParagraph))
                        trimmed = ""
                        break
                    }
                    val open = scanHtmlOpenTag(trimmed) ?: break
                    if (!open.hasDir) {
                        if (!open.selfClosing && open.rest.isEmpty() && open.rawTag == "<${open.tag}>") {
                            flushParagraph()
                            listIndents.clear()
                            items.add(InlineCache.SegmentItem.PushDirection(open.tag, null, inherit = true, raw = open.rawTag))
                            trimmed = ""
                        }
                        break
                    }
                    flushParagraph()
                    listIndents.clear()
                    if (!open.selfClosing) {
                        items.add(InlineCache.SegmentItem.PushDirection(open.tag, open.direction))
                    } else {
                        skippedSelfClosing = true
                    }
                    trimmed = SwiftText.trimWhitespace(open.rest)
                    rawLine = trimmed
                    unwrapped++
                }
                if (trimmed.isEmpty()) {
                    if (skippedSelfClosing || unwrapped > 0 || deferredCloses.isNotEmpty() || htmlDirClose(SwiftText.trimWhitespace(lines[index])) != null || scanHtmlOpenTag(SwiftText.trimWhitespace(lines[index]))?.let { !it.hasDir && it.rest.isEmpty() } == true) {
                        index++
                        continue
                    }
                }
                while (trimmed.endsWith(">") && deferredCloses.size < MAX_HTML_DIR_DEPTH) {
                    val match = htmlDirTrailingCloseRegex.find(trimmed) ?: break
                    val tag = match.groupValues[1]
                    val before = SwiftText.trimWhitespace(trimmed.substring(0, match.range.first))
                    if (before.isEmpty() || before.contains("<$tag", ignoreCase = true)) break
                    deferredCloses.add(match.groupValues[1] to match.value.trim())
                    trimmed = before
                    rawLine = if (rawLine.endsWith(match.value)) rawLine.dropLast(match.value.length).trimEnd() else before
                }
                fun emitDeferredCloses() {
                    if (deferredCloses.isEmpty()) return
                    val hadParagraph = paragraph.isNotEmpty() && listMarker == null
                    flushParagraph()
                    listIndents.clear()
                    for (i in deferredCloses.lastIndex downTo 0) {
                        val (tag, raw) = deferredCloses[i]
                        items.add(InlineCache.SegmentItem.PopDirection(tag, raw, afterParagraph = hadParagraph || items.lastOrNull() is InlineCache.SegmentItem.Block, inline = true))
                    }
                }
                val (bidiMarks, unmarked) = stripLeadingBidiMarks(trimmed)
                if (bidiMarks.isNotEmpty() && (unmarked.startsWith(">") || unmarked.startsWith("#") || isListItem(unmarked))) {
                    trimmed = unmarked
                }

                if (trimmed.startsWith("$$") || trimmed.startsWith("\\[")) {
                    val math = MathSyntax.display(lines, index)
                    if (math != null) {
                        flushParagraph()
                        items.add(InlineCache.SegmentItem.Block(Kind.Math(MathBlock(math.source, math.raw)), emptyList()))
                        emitDeferredCloses()
                        index = math.end
                        continue
                    }
                }

                val image = markdownImage(trimmed)
                if (image != null) {
                    flushParagraph()
                    if (image is Kind.Files) items.add(InlineCache.SegmentItem.CardFiles(image.files))
                    else items.add(InlineCache.SegmentItem.Block(image, emptyList()))
                    emitDeferredCloses()
                    index++
                    continue
                }

                if (trimmed.startsWith(">")) {
                    flushParagraph()
                    val quote = ArrayList<String>()
                    while (index < lines.size) {
                        val line = if (quote.isEmpty()) trimmed else stripLeadingBidiMarks(SwiftText.trimWhitespace(lines[index])).second
                        if (!line.startsWith(">")) break
                        var content = line.substring(1)
                        if (content.startsWith(" ")) content = content.substring(1)
                        quote.add(content)
                        index++
                    }
                    val joined = bidiMarks + quote.joinToString("\n")
                    val wrapped = unwrapSingleDirTag(joined.trim())
                    val body = wrapped?.second ?: joined
                    if (wrapped != null) items.add(InlineCache.SegmentItem.PushDirection(wrapped.first.first, wrapped.first.second))
                    val parsed = inlineEntry(body, cache)
                    items.add(InlineCache.SegmentItem.Block(Kind.Blockquote(parsed.attributed), parsed.cardFiles))
                    if (wrapped != null) items.add(InlineCache.SegmentItem.PopDirection(wrapped.first.first, "</${wrapped.first.first}>"))
                    emitDeferredCloses()
                    continue
                }

                // Checked before list items: `- - -` is a break, not a bullet.
                if (isThematicBreak(trimmed)) {
                    flushParagraph()
                    items.add(InlineCache.SegmentItem.Block(Kind.Divider, emptyList()))
                    emitDeferredCloses()
                    index++
                    continue
                }

                // Each top-level list item becomes its own block for breathing room.
                if (isListItem(trimmed)) {
                    flushParagraph()
                    var indent = 0
                    for (c in lines[index]) {
                        if (c == ' ') indent += 1 else if (c == '\t') indent += 4 else break
                    }
                    while (listIndents.isNotEmpty() && listIndents.last() > indent) listIndents.removeAt(listIndents.size - 1)
                    if (listIndents.lastOrNull() != indent) listIndents.add(indent)
                    listLevel = minOf(listIndents.size - 1, 3)
                    val space = trimmed.indexOf(' ')
                    val itemBody = if (SwiftText.isNumber(trimmed[0]) && space >= 0) {
                        listMarker = trimmed.substring(0, space)
                        trimmed.substring(space + 1)
                    } else {
                        listMarker = "•"
                        trimmed.substring(2)
                    }
                    paragraph.add(if (bidiMarks.isNotEmpty()) bidiMarks + itemBody else itemBody)
                    emitDeferredCloses()
                    index++
                    continue
                }
                // Anything but an item or its indented continuation ends the list.
                val firstChar = lines[index].firstOrNull()
                if (firstChar != ' ' && firstChar != '\t') listIndents.clear()

                if (trimmed.startsWith("|") && index + 1 < lines.size && isTableSeparator(SwiftText.trimWhitespace(lines[index + 1]))) {
                    flushParagraph()
                    val tableCardFiles = ArrayList<AgentFileReference>()
                    val header = tableCells(trimmed, cache, tableCardFiles)
                    val rows = ArrayList<List<InlineText>>()
                    var next = index + 2
                    while (next < lines.size) {
                        val rowLine = SwiftText.trimWhitespace(lines[next])
                        if (!rowLine.startsWith("|")) break
                        rows.add(tableCells(rowLine, cache, tableCardFiles).take(header.size))
                        next++
                    }
                    val alignments = tableAlignments(SwiftText.trimWhitespace(lines[index + 1]), header.size)
                    items.add(InlineCache.SegmentItem.Block(Kind.Table(header, rows, alignments), tableCardFiles))
                    emitDeferredCloses()
                    index = next
                    continue
                }

                if (trimmed.startsWith("#")) {
                    val level = trimmed.takeWhile { it == '#' }.length
                    val rest = trimmed.substring(level)
                    val heading = SwiftText.trimWhitespace(rest)
                    // A heading's hashes are followed by a space, so "#114 merged" or "#hashtag"
                    // stays prose rather than a title (CommonMark ATX).
                    if (heading.isNotEmpty() && level <= 6 && (rest.startsWith(" ") || rest.startsWith("\t"))) {
                        flushParagraph()
                        val parsed = inlineEntry(if (bidiMarks.isNotEmpty()) bidiMarks + heading else heading, cache)
                        items.add(InlineCache.SegmentItem.Block(Kind.Heading(level, parsed.attributed), parsed.cardFiles))
                        emitDeferredCloses()
                        index++
                        continue
                    }
                }

                paragraph.add(rawLine)
                emitDeferredCloses()
                index++
            }
            flushParagraph()
            return items
        }

        /** Three or more of the same `-`, `*` or `_`, optionally spaced. */
        fun isThematicBreak(line: String): Boolean {
            val mark = line.firstOrNull() ?: return false
            if (mark != '-' && mark != '*' && mark != '_') return false
            var count = 0
            for (c in line) {
                if (c == ' ' || c == '\t') continue
                if (c != mark) return false
                count++
            }
            return count >= 3
        }

        private fun isTableSeparator(line: String): Boolean {
            if (!line.startsWith("|") || !line.contains('-')) return false
            return line.all { it == '|' || it == '-' || it == ':' || it == ' ' }
        }

        private const val MAX_HTML_DIR_DEPTH = 16
        private val htmlContainerTags = setOf("div", "p", "section", "article", "blockquote")
        private val htmlDirCloseRegex = Regex("^<\\s*/\\s*(div|p|section|article|blockquote)\\s*>\\s*$", RegexOption.IGNORE_CASE)
        private val htmlDirTrailingCloseRegex = Regex("<\\s*/\\s*(div|p|section|article|blockquote)\\s*>\\s*$", RegexOption.IGNORE_CASE)

        private data class HtmlOpenTag(
            val tag: String,
            val hasDir: Boolean,
            val direction: LayoutDirection?,
            val selfClosing: Boolean,
            val rawTag: String,
            val rest: String,
        )

        private fun scanHtmlOpenTag(line: String): HtmlOpenTag? {
            if (!line.startsWith("<")) return null
            var i = 1
            val n = line.length
            while (i < n && line[i].isWhitespace()) i++
            val nameStart = i
            while (i < n && line[i].isLetter()) i++
            val tag = line.substring(nameStart, i).lowercase()
            if (tag !in htmlContainerTags) return null
            if (i < n && line[i] != '>' && line[i] != '/' && !line[i].isWhitespace()) return null
            var hasDir = false
            var dir: LayoutDirection? = null
            while (i < n) {
                while (i < n && line[i].isWhitespace()) i++
                if (i >= n) return null
                if (line[i] == '>') {
                    return HtmlOpenTag(tag, hasDir, dir, selfClosing = false, rawTag = line.substring(0, i + 1), rest = line.substring(i + 1))
                }
                if (line[i] == '/' && i + 1 < n && line[i + 1] == '>') {
                    return HtmlOpenTag(tag, hasDir, dir, selfClosing = true, rawTag = line.substring(0, i + 2), rest = line.substring(i + 2))
                }
                val attrStart = i
                while (i < n && !line[i].isWhitespace() && line[i] != '=' && line[i] != '>' && line[i] != '/') i++
                if (i == attrStart) return null
                val attr = line.substring(attrStart, i).lowercase()
                while (i < n && line[i].isWhitespace()) i++
                if (i >= n) return null
                if (line[i] != '=') continue
                i++
                while (i < n && line[i].isWhitespace()) i++
                if (i >= n) return null
                val value = if (line[i] == '"' || line[i] == '\'') {
                    val quote = line[i++]
                    val valStart = i
                    while (i < n && line[i] != quote) i++
                    if (i >= n) return null
                    val v = line.substring(valStart, i)
                    i++
                    v
                } else {
                    val valStart = i
                    while (i < n && !line[i].isWhitespace() && line[i] != '>' && !(line[i] == '/' && i + 1 < n && line[i + 1] == '>')) i++
                    line.substring(valStart, i)
                }
                if (attr == "dir") {
                    when (value.trim().lowercase()) {
                        "rtl" -> { hasDir = true; dir = LayoutDirection.Rtl }
                        "ltr" -> { hasDir = true; dir = LayoutDirection.Ltr }
                        "auto" -> { hasDir = true; dir = null }
                    }
                }
            }
            return null
        }

        private fun htmlDirClose(trimmed: String): String? =
            htmlDirCloseRegex.matchEntire(trimmed)?.groupValues?.get(1)

        private fun unwrapSingleDirTag(text: String): Pair<Pair<String, LayoutDirection?>, String>? {
            val open = scanHtmlOpenTag(text) ?: return null
            if (!open.hasDir || open.selfClosing) return null
            val close = htmlDirTrailingCloseRegex.find(open.rest) ?: return null
            if (!close.groupValues[1].equals(open.tag, ignoreCase = true)) return null
            return (open.tag to open.direction) to SwiftText.trimWhitespace(open.rest.substring(0, close.range.first))
        }

        fun stripLeadingBidiMarks(text: String): Pair<String, String> {
            var i = 0
            while (i < text.length && (text[i] == '\u200E' || text[i] == '\u200F' || text[i] == '\u061C')) i++
            return if (i == 0) "" to text else text.substring(0, i) to text.substring(i)
        }

        private fun tableAlignments(separator: String, columns: Int): List<TableAlignment> {
            val cells = separator.removePrefix("|").split('|').map(SwiftText::trimWhitespace)
            val alignments = ArrayList<TableAlignment>()
            for (column in 0 until columns) {
                val cell = cells.getOrNull(column) ?: ""
                alignments.add(
                    when {
                        cell.startsWith(":") && cell.endsWith(":") -> TableAlignment.Center
                        cell.endsWith(":") -> TableAlignment.Right
                        cell.startsWith(":") -> TableAlignment.Left
                        else -> TableAlignment.Default
                    },
                )
            }
            return alignments
        }

        private fun tableCells(line: String, cache: InlineCache?, cardFiles: MutableList<AgentFileReference>): List<InlineText> {
            val row = cache?.parseTableRow(line) ?: uncachedTableRow(line, null)
            if (row.cardFiles.isNotEmpty()) cardFiles.addAll(row.cardFiles)
            return row.cells
        }

        fun uncachedTableRow(line: String, cache: InlineCache?): InlineCache.TableRowEntry {
            val cardFiles = ArrayList<AgentFileReference>()
            val cells = splitTableCells(line).map { cell ->
                val parsed = inlineEntry(cell, cache)
                if (parsed.cardFiles.isNotEmpty()) cardFiles.addAll(parsed.cardFiles)
                tableCellLineBreaks(parsed.attributed)
            }
            return InlineCache.TableRowEntry(cells, cardFiles)
        }

        /**
         * The trimmed cells of a pipe-table row, split in one pass. Pipes inside closed code
         * spans, inline math (`$…$`, `$$…$$`, `\(…\)`) and escaped `\|` stay in their cell.
         */
        fun splitTableCells(line: String): List<String> {
            val c = SwiftText.trimWhitespace(line)
            if (c.indexOf('|') < 0) return listOf(c)
            val count = c.length
            val scan = TableRowScan(c)
            val cells = ArrayList<String>()
            val current = StringBuilder(count)
            var index = if (c.startsWith("|")) 1 else 0
            while (index < count) {
                val character = c[index]
                if (character == '`') {
                    var end = index + 1
                    while (end < count && c[end] == '`') end++
                    val run = end - index
                    val close = scan.closingBackticks(run, end)
                    current.append(c, index, end)
                    if (close == null) {
                        index = end
                        continue
                    }
                    // A bare `|` stays literal in a closed code span, and `\|` unescapes to `|` (GFM).
                    var inner = end
                    while (inner < close) {
                        if (c[inner] == '\\' && inner + 1 < close && c[inner + 1] == '|') {
                            current.append('|')
                            inner += 2
                        } else {
                            current.append(c[inner])
                            inner++
                        }
                    }
                    current.append(c, close, close + run)
                    index = close + run
                    continue
                }
                if (character == '\\' && index + 1 < count) {
                    val next = c[index + 1]
                    if (next == '|') {
                        current.append('|')
                        index += 2
                        continue
                    }
                    if (next == '(') {
                        val end = scan.parenMathEnd(index)
                        if (end != null) {
                            current.append(c, index, end)
                            index = end
                            continue
                        }
                    }
                    // Other escapes stay for the inline parser; after `\\` a `|` still splits.
                    current.append(character).append(next)
                    index += 2
                    continue
                }
                if (character == '$') {
                    val end = scan.dollarEnd(index)
                    current.append(c, index, end)
                    index = end
                    continue
                }
                if (character == '|') {
                    if (index == count - 1) break
                    cells.add(SwiftText.trimWhitespace(current))
                    current.setLength(0)
                    index++
                    continue
                }
                current.append(character)
                index++
            }
            cells.add(SwiftText.trimWhitespace(current))
            return cells
        }

        /**
         * The index of the last pipe in a table row that separates cells, skipping code spans,
         * math and escaped `\|`. A code span still streaming in belongs to the last cell.
         */
        fun lastTableSeparatorIndex(line: String): Int? {
            val count = line.length
            val scan = TableRowScan(line)
            var lastBar: Int? = null
            var index = 0
            while (index < count) {
                val character = line[index]
                if (character == '`') {
                    var end = index + 1
                    while (end < count && line[end] == '`') end++
                    val run = end - index
                    val close = scan.closingBackticks(run, end) ?: break
                    index = close + run
                    continue
                }
                if (character == '\\' && index + 1 < count) {
                    if (line[index + 1] == '(') {
                        val end = scan.parenMathEnd(index)
                        if (end != null) {
                            index = end
                            continue
                        }
                    }
                    index += 2
                    continue
                }
                if (character == '$') {
                    index = scan.dollarEnd(index)
                    continue
                }
                if (character == '|') lastBar = index
                index++
            }
            return lastBar
        }
        private val tableCellBreak = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)

        /**
         * A `<br>` (`<br/>`, `<br />`) in a table cell's prose breaks the line, as GitHub renders
         * it, since a pipe row can't hold a newline. Code, links and math keep their text; no other
         * HTML is read.
         */
        private fun tableCellLineBreaks(cell: InlineText): InlineText {
            if (cell.runs.none { it.breaksTableCellLines() }) return cell
            return InlineText(
                cell.runs.map { run ->
                    if (run.breaksTableCellLines()) run.copy(text = run.text.replace(tableCellBreak, "\n")) else run
                },
            )
        }

        private fun InlineRun.breaksTableCellLines(): Boolean =
            !code && link == null && languageIdentifier == null && sessionChip == null && tableCellBreak.containsMatchIn(text)

        private fun inlineEntry(text: String, cache: InlineCache?): InlineCache.Entry = cache?.parse(text) ?: uncachedInlineEntry(text)

        fun uncachedInlineEntry(text: String): InlineCache.Entry {
            // Math is lifted out first, so Markdown never reads its `*`, `_` or `\`.
            val (masked, math) = MathSyntax.extractInline(text)
            val parsed = SessionLink.mark(InlineMarkdownParser.parse(masked), masked)
            val runs = ArrayList(parsed.runs)

            val cardCandidates = ArrayList<Pair<Int, AgentFileReference>>()

            // Inline code: monospaced, one text style smaller (mono reads optically larger),
            // dimmed instead of boxed — it should read as text, not a chip.
            var expanded: ArrayList<InlineRun>? = null
            var offset = 0
            for (i in runs.indices) {
                val run = runs[i]
                if (run.code) {
                    val file = if (run.link == null) AgentFileReference.fromInlineCode(run.text) else null
                    val split = if (file == null && run.link == null && run.text.contains("://")) CodeUrlAutolink.splitOrNull(run) else null
                    when {
                        file != null -> {
                            val linked = run.copy(link = file.linkURL)
                            if (expanded != null) expanded.add(linked) else runs[i] = linked
                            if (file.kind.showsCard) cardCandidates.add(offset to file)
                        }
                        split != null -> {
                            val list = expanded ?: ArrayList<InlineRun>(runs.size + split.size).also { out ->
                                for (k in 0 until i) out.add(runs[k])
                                expanded = out
                            }
                            list.addAll(split)
                        }
                        else -> {
                            val dimmed = run.copy(secondary = true)
                            if (expanded != null) expanded.add(dimmed) else runs[i] = dimmed
                        }
                    }
                } else {
                    expanded?.add(run)
                }
                offset += run.text.length
            }
            if (expanded != null) {
                runs.clear()
                runs.addAll(expanded)
            }

            // Links to local files (`[spec](docs/spec.pdf)`, `file://…`) open in the viewer too;
            // web links keep opening in the browser.
            offset = 0
            for (i in runs.indices) {
                val run = runs[i]
                val link = run.link
                if (link != null) {
                    if (AgentFileReference.urlScheme(link) == AgentFileReference.LINK_SCHEME) {
                        val file = AgentFileReference.fromLinkURL(link)
                        if (file != null && file.kind.showsCard) cardCandidates.add(offset to file)
                    } else {
                        val file = AgentFileReference.fromLink(link)
                        if (file != null) {
                            runs[i] = run.copy(link = file.linkURL)
                            if (file.kind.showsCard) cardCandidates.add(offset to file)
                        }
                    }
                }
                offset += run.text.length
            }

            for (index in math.indices.reversed()) {
                val span = math[index]
                val joined = runs.joinToString("") { it.text }
                val start = joined.indexOf(MathSyntax.placeholder(index))
                if (start < 0) continue
                // Styled as inline code, which is how anything that doesn't typeset math
                // (previews, peeks) shows it.
                replaceRange(runs, start, start + MathSyntax.placeholder(index).length) { attributes ->
                    attributes.copy(
                        text = span.source,
                        code = true,
                        languageIdentifier = span.delimiter.languageIdentifier,
                        link = null,
                        secondary = true,
                    )
                }
            }

            val cardFiles: List<AgentFileReference> = when {
                cardCandidates.isEmpty() -> emptyList()
                math.isEmpty() -> if (cardCandidates.size == 1) listOf(cardCandidates[0].second)
                else cardCandidates.sortedBy { it.first }.map { it.second }
                else -> runs.mapNotNull { run -> run.link?.let(AgentFileReference::fromLinkURL) }.filter { it.kind.showsCard }
            }
            return InlineCache.Entry(InlineText.coalesced(runs), cardFiles)
        }

        /** Replaces the characters `[start, end)` with one run made from the attributes of the run at [start]. */
        private fun replaceRange(runs: MutableList<InlineRun>, start: Int, end: Int, make: (InlineRun) -> InlineRun) {
            var offset = 0
            var i = 0
            val out = ArrayList<InlineRun>(runs.size + 2)
            var inserted = false
            while (i < runs.size) {
                val run = runs[i]
                val runStart = offset
                val runEnd = offset + run.text.length
                offset = runEnd
                i++
                if (runEnd <= start || runStart >= end) {
                    out.add(run)
                    continue
                }
                if (runStart < start) out.add(run.copy(text = run.text.substring(0, start - runStart)))
                if (!inserted) {
                    out.add(make(run))
                    inserted = true
                }
                if (runEnd > end) out.add(run.copy(text = run.text.substring(end - runStart)))
            }
            runs.clear()
            runs.addAll(out)
        }

        /**
         * Agent-authored images are normally their own Markdown block. Keeping the original
         * source string lets the view resolve public URLs, data URIs and project-relative files
         * through the authenticated filesystem endpoint.
         */
        private fun markdownImage(line: String): Kind? {
            if (!line.startsWith("![") || !line.endsWith(")")) return null
            val separator = line.indexOf("](")
            if (separator < 0 || separator + 2 > line.length - 1) return null
            val alt = line.substring(2, separator)
            var source = SwiftText.trimWhitespaceAndNewlines(line.substring(separator + 2, line.length - 1))
            if (source.startsWith("<") && source.endsWith(">") && source.length >= 2) {
                source = source.substring(1, source.length - 1)
            } else {
                val title = source.indexOf(" \"")
                if (title >= 0) source = source.substring(0, title)
            }
            if (source.isEmpty()) return null
            // `![demo](demo.mp4)` names a video, not an image: give it a card.
            val file = AgentFileReference.fromLink(source)
            if (file != null && file.kind != AgentFileReference.Kind.Image && file.kind.showsCard) return Kind.Files(listOf(file))
            return Kind.Image(alt, source)
        }

        /**
         * Streaming text without a last line that holds only the start of a block (`-`, `##`,
         * `1.`, `>`, a fence's first backticks). That line waits for its first word: drawn now,
         * it would show as a paragraph and then turn into a list item, heading or quote,
         * reflowing the row and changing its height. The ended text is shown whole.
         */
        fun holdingPendingMarker(text: String): String {
            val lineStart = text.lastIndexOf('\n') + 1
            val line = SwiftText.trimWhitespace(text.substring(lineStart))
            if (line.isEmpty() || !isPendingMarker(line)) return text
            return text.substring(0, lineStart)
        }

        private fun isPendingMarker(line: String): Boolean {
            val first = line.firstOrNull() ?: return false
            if (first == '<' && '>' !in line && line.length <= 40) {
                val lowered = line.lowercase()
                val body = if (lowered.startsWith("</")) lowered.substring(2) else lowered.substring(1)
                val name = body.takeWhile { it.isLetter() }
                if (body.isEmpty() || htmlContainerTags.any { it.startsWith(name) && (name == body || name == it && body[name.length].isWhitespace()) }) {
                    return true
                }
            }
            if (line.codePointCount(0, line.length) > 10) return false
            if (first in "#`~" || first in "-*_") {
                return line.all { it == first } && line.length <= (if (first == '#') 6 else 2)
            }
            if (line == "+" || line == "•" || line == ">") return true
            val digits = line.takeWhile { SwiftText.isNumber(it) }
            if (digits.isEmpty()) return false
            val rest = line.substring(digits.length)
            return rest.isEmpty() || rest == "." || rest == ")"
        }

        fun isListItem(line: String): Boolean {
            if (line.startsWith("- ") || line.startsWith("* ") || line.startsWith("• ")) return true
            val digits = line.takeWhile { SwiftText.isNumber(it) }
            return digits.isNotEmpty() && line.startsWith(". ", digits.length)
        }

        private val pullRequestPattern = Regex(
            "https://github\\.com/([\\p{L}\\p{M}\\p{Nd}\\p{Pc}.-]+)/([\\p{L}\\p{M}\\p{Nd}\\p{Pc}.-]+)/pull/(\\p{Nd}+)",
        )

        private fun appendPullRequests(text: String, items: MutableList<InlineCache.SegmentItem>) {
            if (!text.contains("github.com/")) return
            for (match in pullRequestPattern.findAll(text)) {
                val (owner, repo, number) = match.destructured
                items.add(InlineCache.SegmentItem.Block(Kind.PullRequest("$owner/$repo #$number", match.value), emptyList()))
            }
        }
    }
}

/**
 * Finds code spans and inline math in one table row for [OpenCodeMarkdownBlock.splitTableCells].
 * Its lookups remember what they found, so a whole row stays linear; use one per row and only
 * move forward through it.
 */
private class TableRowScan(private val c: String) {
    private val count = c.length
    private var backtickRuns: HashMap<Int, ArrayDeque<Int>>? = null
    private val parityCache = HashMap<Int, Boolean>()
    private var hasClosingParen = true

    /** The start of the next run of exactly [run] backticks at or after [start]. */
    fun closingBackticks(run: Int, start: Int): Int? {
        var runs = backtickRuns
        if (runs == null) {
            runs = HashMap()
            var scan = start
            while (scan < count) {
                if (c[scan] != '`') {
                    scan++
                    continue
                }
                var end = scan + 1
                while (end < count && c[end] == '`') end++
                runs.getOrPut(end - scan) { ArrayDeque() }.addLast(scan)
                scan = end
            }
            backtickRuns = runs
        }
        val candidates = runs[run] ?: return null
        while (candidates.isNotEmpty()) {
            val candidate = candidates.removeFirst()
            if (candidate >= start) return candidate
        }
        return null
    }

    /** The end of the `\(…\)` math opening at [index], or null when it doesn't close. */
    fun parenMathEnd(index: Int): Int? {
        if (!hasClosingParen) return null
        val close = MathSyntax.find("\\)", c, index + 2)
        if (close == null) {
            hasClosingParen = false
            return null
        }
        if (!MathSyntax.isSource(c, index + 2, close)) return null
        return close + 2
    }

    /** The end of the `$…$` or `$$…$$` math opening at [index], or just past its `$` run when it isn't math. */
    fun dollarEnd(index: Int): Int {
        var runEnd = index + 1
        while (runEnd < count && c[runEnd] == '$') runEnd++
        val run = runEnd - index
        if (run > 2) return runEnd
        val doubleDollar = run == 2
        val close = mathClose(index, doubleDollar) ?: return runEnd
        if (!isValidMathSpan(index, close, doubleDollar, checkParity = true)) return runEnd
        return close + run
    }

    private fun mathClose(open: Int, doubleDollar: Boolean): Int? {
        if (!doubleDollar) return MathSyntax.closingDollar(c, open + 1)
        val close = exactDoubleDollar(open + 2) ?: return null
        if (!MathSyntax.isSource(c, open + 2, close)) return null
        return close
    }

    /** The first unescaped run of exactly two `$`, so price tiers like `$$$` never close `$$`. */
    private fun exactDoubleDollar(start: Int): Int? {
        var index = start
        while (index < count) {
            if (c[index] == '\\') {
                index += 2
                continue
            }
            if (c[index] == '$') {
                var end = index + 1
                while (end < count && c[end] == '$') end++
                if (end - index == 2) return index
                index = end
                continue
            }
            index++
        }
        return null
    }

    private fun isMathContent(character: Char): Boolean =
        !SwiftText.isCharacterWhitespace(character) && character !in "|$*_~()[]\"'"

    private fun containsMath(start: Int, end: Int): Boolean {
        for (i in start until end) {
            if (isMathContent(c[i])) return true
        }
        return false
    }

    /** Whether math from [open] to [close] that crosses a pipe is really math and not two cells. */
    private fun isValidMathSpan(open: Int, close: Int, doubleDollar: Boolean, checkParity: Boolean): Boolean {
        val delimiterLength = if (doubleDollar) 2 else 1
        val openEnd = open + delimiterLength
        var pipeCount = 0
        var firstPipe = -1
        var lastPipe = -1
        var scan = openEnd
        while (scan < close) {
            if (c[scan] == '\\') {
                scan += 2
                continue
            }
            if (c[scan] == '|') {
                pipeCount++
                if (firstPipe < 0) firstPipe = scan
                lastPipe = scan
            }
            scan++
        }
        if (firstPipe < 0) return true

        // Prose or Markdown just before a single `$` closer means it opens math in a later cell,
        // except a TeX superscript like `$|x|^*$`.
        if (!doubleDollar && !isEscaped(close - 1)) {
            val previous = c[close - 1]
            if (previous in "([{_~\"") return false
            if (previous == '*' && !(close >= openEnd + 2 && c[close - 2] == '^')) return false
        }

        if (!containsMath(openEnd, close)) {
            // Only bars, as in `$|$` or `$||$`, and not touching a cell pipe or a word.
            var pureBars = true
            for (i in openEnd until close) {
                if (c[i] != '|') pureBars = false
            }
            var previousBad = false
            if (open > 0) {
                val previous = c[open - 1]
                previousBad = previous == '|' || previous == ')' || previous.isLetter() || SwiftText.isNumber(previous)
            }
            var nextBad = false
            if (close + delimiterLength < count) {
                val next = c[close + delimiterLength]
                nextBad = next == '|' || next.isLetter() || SwiftText.isNumber(next)
            }
            if (!pureBars || previousBad || nextBad) return false
        } else {
            val beforeHasMath = containsMath(openEnd, firstPipe)
            val afterHasMath = containsMath(lastPipe + 1, close)
            if (!beforeHasMath || !afterHasMath) {
                // Bars around math, as in `$|x|$`: an even count, math between them, and tight inner edges.
                if (pipeCount % 2 != 0 || firstPipe >= lastPipe || !containsMath(firstPipe + 1, lastPipe)) return false
                val afterFirst = c[firstPipe + 1]
                if (!beforeHasMath && (SwiftText.isCharacterWhitespace(afterFirst) || afterFirst == '|')) return false
                val beforeLast = c[lastPipe - 1]
                if (!afterHasMath && (SwiftText.isCharacterWhitespace(beforeLast) || beforeLast == '|')) return false
            }
        }

        if (!checkParity) return true
        return hasOddDelimiterChain(close, doubleDollar)
    }

    private fun isEscaped(index: Int): Boolean {
        var backslashes = 0
        var cursor = index - 1
        while (cursor >= 0 && c[cursor] == '\\') {
            backslashes++
            cursor--
        }
        return backslashes % 2 == 1
    }

    /**
     * Whether [close] really closes: it starts a chain of valid math steps of odd length. An even
     * chain means the `$` opens math in a later cell (`| $5 | word/$x$ |`). Remembered per position
     * so long rows stay linear.
     */
    private fun hasOddDelimiterChain(close: Int, doubleDollar: Boolean): Boolean {
        parityCache[close]?.let { return it }
        val chain = arrayListOf(close)
        var cursor = close
        while (true) {
            val next = mathClose(cursor, doubleDollar) ?: break
            if (!isValidMathSpan(cursor, next, doubleDollar, checkParity = false)) break
            val cached = parityCache[next]
            if (cached != null) {
                var parity = !cached
                for (position in chain.asReversed()) {
                    parityCache[position] = parity
                    parity = !parity
                }
                return parityCache.getValue(close)
            }
            chain.add(next)
            cursor = next
        }
        if (chain.size > 1) {
            var parity = true
            for (position in chain.asReversed()) {
                parityCache[position] = parity
                parity = !parity
            }
        }
        return chain.size % 2 == 1
    }
}