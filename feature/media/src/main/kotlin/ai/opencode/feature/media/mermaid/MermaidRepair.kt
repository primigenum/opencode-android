package ai.opencode.feature.media

/**
 * Repairs common model mistakes in Mermaid source. Pure and deterministic; the renderer runs it
 * once, only after Pele rejects the source as written.
 */
object MermaidRepair {
    fun repair(source: String): String {
        val unwrapped = unwrapEnvelope(source)
        val normalized = normalizeCurlyQuotes(unwrapped)
        val lines = normalized.split("\n")
        val (keyword, headerIndex) = firstDiagramKeyword(lines) ?: return normalized
        return when (keyword) {
            "sequencediagram" -> repairSequenceDiagram(lines, headerIndex)
            "flowchart", "flowchart-elk", "graph" -> MermaidFlowchartRepair.repair(lines, headerIndex)
            else -> normalized
        }
    }

    // Envelope and delimiters

    /**
     * Strips a byte order mark and zero-width characters and unwraps accidental outer Markdown
     * code fences (```` ```mermaid ... ``` ```` or `~~~mermaid ... ~~~`).
     */
    fun unwrapEnvelope(source: String): String {
        val cleaned = source.replace("\r\n", "\n").replace("\r", "\n").filter {
            it != '\uFEFF' && it != '\u200B' && it != '\u200C' && it != '\u200D' && it != '\u2060'
        }
        val lines = cleaned.split("\n").toMutableList()
        var changedFence = false
        while (true) {
            val firstNonBlank = lines.indexOfFirst { trimWS(it).isNotEmpty() }
            if (firstNonBlank < 0 || !isOpeningFence(trimWS(lines[firstNonBlank]))) break
            changedFence = true
            lines.subList(0, firstNonBlank + 1).clear()
            val lastNonBlank = lines.indexOfLast { trimWS(it).isNotEmpty() }
            if (lastNonBlank >= 0 && isClosingFence(trimWS(lines[lastNonBlank]))) {
                lines.subList(lastNonBlank, lines.size).clear()
            }
        }
        val lastNonBlank = lines.indexOfLast { trimWS(it).isNotEmpty() }
        if (lastNonBlank >= 0 && isClosingFence(trimWS(lines[lastNonBlank]))) {
            changedFence = true
            lines.subList(lastNonBlank, lines.size).clear()
        }
        return if (changedFence) lines.joinToString("\n") else cleaned
    }

    private fun isOpeningFence(trimmed: String): Boolean {
        for (marker in charArrayOf('`', '~')) {
            val ticks = trimmed.takeWhile { it == marker }.length
            if (ticks < 3) continue
            val info = trimWS(trimmed.substring(ticks)).lowercase()
            if (info.isEmpty() || info == "mermaid") return true
        }
        return false
    }

    private fun isClosingFence(trimmed: String): Boolean {
        for (marker in charArrayOf('`', '~')) {
            if (trimmed.length >= 3 && trimmed.all { it == marker }) return true
        }
        return false
    }

    /**
     * Replaces curly quotes used as Mermaid string delimiters, keeping curly quotes inside
     * straight-quoted strings and apostrophes inside words (`Kit’s`).
     */
    private fun normalizeCurlyQuotes(text: String): String {
        if (text.none { it == '\u201C' || it == '\u201D' || it == '\u2018' || it == '\u2019' }) return text
        val out = StringBuilder(text.length)
        var inStraightDoubleQuote = false
        for (i in text.indices) {
            val ch = text[i]
            if (ch == '\n') {
                inStraightDoubleQuote = false
                out.append(ch)
            } else if (ch == '"') {
                if (inStraightDoubleQuote) {
                    inStraightDoubleQuote = false
                } else if (hasClosingQuoteOnLine(text, i)) {
                    inStraightDoubleQuote = true
                }
                out.append(ch)
            } else if (ch == '\u201C' || ch == '\u201D') {
                out.append(if (inStraightDoubleQuote) ch else '"')
            } else if (ch == '\u2018') {
                out.append(if (inStraightDoubleQuote) ch else '\'')
            } else if (ch == '\u2019') {
                if (inStraightDoubleQuote) {
                    out.append(ch)
                } else {
                    val prevWord = i > 0 && text[i - 1].isLetterOrDigit()
                    val nextWord = i + 1 < text.length && text[i + 1].isLetterOrDigit()
                    out.append(if (prevWord && nextWord) ch else '\'')
                }
            } else {
                out.append(ch)
            }
        }
        return out.toString()
    }

    private fun hasClosingQuoteOnLine(text: String, index: Int): Boolean {
        var j = index + 1
        while (j < text.length && text[j] != '\n') {
            if (text[j] == '"') return true
            j += 1
        }
        return false
    }

    // Shared header and directive scanning

    /** Spaces and tabs (and other horizontal spaces) trimmed from both ends, never line breaks. */
    internal fun trimWS(text: String): String = text.trim { isHorizontalWS(it) }

    private fun isHorizontalWS(ch: Char): Boolean =
        ch == ' ' || ch == '\t' || Character.getType(ch) == Character.SPACE_SEPARATOR.toInt()

    internal fun trailingHorizontalWS(text: String): String = text.takeLastWhile { it == ' ' || it == '\t' }

    internal class PassthroughBlockState {
        private var inDirective = false
        private var inAccDescrBlock = false

        fun skipCommentOrDirective(trimmed: String, allowHashComment: Boolean = false): Boolean {
            if (inDirective) {
                if (trimmed.contains("}%%")) inDirective = false
                return true
            }
            if (trimmed.isEmpty() || trimmed.startsWith("%%") || (allowHashComment && trimmed.startsWith("#"))) {
                if (trimmed.startsWith("%%{") && !trimmed.contains("}%%")) inDirective = true
                return true
            }
            return false
        }

        fun shouldSkip(trimmed: String, allowHashComment: Boolean = false): Boolean {
            if (inAccDescrBlock) {
                if (trimmed.contains("}")) inAccDescrBlock = false
                return true
            }
            if (skipCommentOrDirective(trimmed, allowHashComment)) return true
            val lower = trimmed.lowercase()
            if (lower.startsWith("accdescr") || lower.startsWith("acctitle")) {
                val rest = trimmed.drop(8).dropWhile { it == ' ' || it == '\t' }
                if (rest.firstOrNull() == ':') return true
                if (lower.startsWith("accdescr") && rest.firstOrNull() == '{') {
                    if (!rest.contains("}")) inAccDescrBlock = true
                    return true
                }
            }
            return false
        }
    }

    /** The diagram's keyword, lowercased, and its line, past front matter, comments and directives. */
    fun firstDiagramKeyword(lines: List<String>): Pair<String, Int>? {
        var inFrontMatter = false
        val passthrough = PassthroughBlockState()
        for ((index, line) in lines.withIndex()) {
            val trimmed = trimWS(line)
            if (trimmed == "---" && (index == 0 || inFrontMatter)) {
                inFrontMatter = !inFrontMatter
                continue
            }
            if (inFrontMatter) {
                if (trimmed == "...") inFrontMatter = false
                continue
            }
            if (passthrough.skipCommentOrDirective(trimmed)) continue
            val keyword = trimmed.takeWhile { !it.isWhitespace() && it != ';' && it != ':' && it != '{' }.lowercase()
            return if (keyword.isEmpty()) null else keyword to index
        }
        return null
    }

    // Sequence diagram repair

    /** Case-insensitive tokens that Pele's sequence lexer reads before an actor name. */
    private val sequenceReservedKeywords = setOf(
        "opt", "alt", "else", "end", "loop", "par", "par_over", "and", "rect",
        "note", "box", "critical", "option", "break", "activate", "deactivate",
        "create", "destroy", "autonumber", "link", "links", "properties", "details",
        "title", "acctitle", "accdescr", "participant", "actor", "as", "over", "off",
        "sequencediagram",
    )

    private val sequenceBlockOpeners = setOf(
        "loop", "rect", "opt", "alt", "par", "par_over", "critical", "break", "box",
    )

    private val sequenceRestOfLineKeywords = setOf(
        "loop", "rect", "opt", "alt", "else", "par", "par_over", "and",
        "critical", "option", "break", "box", "title", "acctitle", "accdescr", "note",
    )

    /** Longest first, so `-->>` wins over `-->` and `->`. */
    private val sequenceArrows = listOf(
        "<<-->>", "<<->>",
        "--|\\", "--|/", "--\\\\", "--//", "/|--", "\\|--", "//--", "\\\\--",
        "-->>", "-->", "--x", "--X", "--)",
        "-|\\", "-|/", "-\\\\", "-//", "/|-", "\\|-", "//-", "\\\\-",
        "->>", "->", "-x", "-X", "-)",
    )

    private val dividerParents: Map<String, Set<String>> = mapOf(
        "else" to setOf("alt"),
        "and" to setOf("par", "par_over"),
        "option" to setOf("critical"),
    )

    private sealed interface AmbiguousArrowKind {
        data object None : AmbiguousArrowKind
        data object BlockOpener : AmbiguousArrowKind
        data class Divider(val parentBlocks: Set<String>) : AmbiguousArrowKind
    }

    private class SequenceArrow(
        val indent: String,
        val fromPrefixMod: String,
        val from: String,
        val fromSuffixMod: String,
        val wsBeforeArrow: String,
        val arrow: String,
        val wsAfterArrow: String,
        val toPrefixMod: String,
        val to: String,
        val toSuffixMod: String,
        val wsBeforeColon: String,
        val message: String,
        val relocatedMod: Boolean,
        val ambiguous: AmbiguousArrowKind,
    )

    private sealed interface SequenceLine {
        class Passthrough(val line: String) : SequenceLine
        class Raw(val line: String) : SequenceLine
        class Participant(
            val indent: String,
            val createPrefix: String,
            val kind: String,
            val rawID: String,
            val config: String,
            val label: String?,
        ) : SequenceLine
        class Arrow(val arrow: SequenceArrow) : SequenceLine
        class Note(
            val indent: String,
            val placement: String,
            val actors: List<String>,
            val wsBeforeColon: String,
            val message: String,
        ) : SequenceLine
        class ActorCommand(val indent: String, val command: String, val actor: String) : SequenceLine
        class ActorMetadata(
            val indent: String,
            val keyword: String,
            val actor: String,
            val wsBeforeColon: String,
            val rest: String,
        ) : SequenceLine
    }

    private sealed interface SequenceBlockToken {
        data class Opener(val name: String) : SequenceBlockToken
        data class Divider(val parentBlocks: Set<String>) : SequenceBlockToken
        data object End : SequenceBlockToken
    }

    private fun parseBlockToken(statement: String, checkArrow: Boolean = false): SequenceBlockToken? {
        val trimmed = trimWS(statement)
        val lower = trimmed.lowercase()
        if (lower == "end") return SequenceBlockToken.End
        val first = lower.takeWhile { it.isLetter() || it == '_' }
        val rest = lower.substring(first.length)
        if (rest.isNotEmpty() && !rest[0].isWhitespace()) return null
        if (checkArrow && findSequenceArrow(trimmed) != null) return null
        if (first in sequenceBlockOpeners) return SequenceBlockToken.Opener(first)
        val parents = dividerParents[first] ?: return null
        return SequenceBlockToken.Divider(parents)
    }

    /** Pushes an opener, pops an `end`; true when the stack grew. */
    private fun applyBlockToken(token: SequenceBlockToken, stack: MutableList<String>): Boolean {
        when (token) {
            is SequenceBlockToken.Opener -> {
                stack.add(token.name)
                return true
            }
            SequenceBlockToken.End -> {
                stack.removeLastOrNull()
                return false
            }
            is SequenceBlockToken.Divider -> return false
        }
    }

    private class DestroyableArrow(val outputIndex: Int, val from: String, val to: String)

    private fun repairSequenceDiagram(rawLines: List<String>, headerIndex: Int): String {
        val lines = expandSequenceLines(rawLines, headerIndex)
        val parsed = ArrayList<SequenceLine>(lines.size)

        val declaredActors = HashSet<String>()
        val knownActors = HashSet<String>()
        var explicitOpenBlocks = 0
        var endCount = 0
        val passthrough = PassthroughBlockState()

        for ((index, line) in lines.withIndex()) {
            if (index <= headerIndex) {
                parsed.add(SequenceLine.Passthrough(line))
                continue
            }
            val trimmed = trimWS(line)
            if (passthrough.shouldSkip(trimmed, allowHashComment = true)) {
                parsed.add(SequenceLine.Passthrough(line))
                continue
            }
            val stmt = parseSequenceLine(line)
            when (stmt) {
                is SequenceLine.Participant -> {
                    declaredActors.add(stmt.rawID)
                    knownActors.add(stmt.rawID)
                }
                is SequenceLine.Note -> knownActors.addAll(stmt.actors)
                is SequenceLine.ActorCommand -> knownActors.add(stmt.actor)
                is SequenceLine.ActorMetadata -> knownActors.add(stmt.actor)
                is SequenceLine.Arrow -> {
                    if (stmt.arrow.ambiguous == AmbiguousArrowKind.None) {
                        knownActors.add(stmt.arrow.from)
                        knownActors.add(stmt.arrow.to)
                    }
                }
                is SequenceLine.Raw -> {
                    when (parseBlockToken(trimmed)) {
                        SequenceBlockToken.End -> endCount += 1
                        is SequenceBlockToken.Opener -> explicitOpenBlocks += 1
                        else -> {}
                    }
                }
                is SequenceLine.Passthrough -> {}
            }
            parsed.add(stmt)
        }

        // Lines like `Opt ->> Host: msg` or `Option -->> Host: ok`, read against the open blocks.
        val activeBlockStack = ArrayList<String>()
        for (i in parsed.indices) {
            val stmt = parsed[i]
            if (stmt is SequenceLine.Raw) {
                parseBlockToken(stmt.line)?.let { applyBlockToken(it, activeBlockStack) }
            } else if (stmt is SequenceLine.Arrow) {
                val msg = stmt.arrow
                val ambiguous = msg.ambiguous
                if (ambiguous == AmbiguousArrowKind.None) continue
                if (ambiguous == AmbiguousArrowKind.BlockOpener && explicitOpenBlocks < endCount && msg.from !in declaredActors) {
                    explicitOpenBlocks += 1
                    activeBlockStack.add(msg.from.lowercase())
                    parsed[i] = SequenceLine.Raw(lines[i])
                } else if (ambiguous is AmbiguousArrowKind.Divider &&
                    activeBlockStack.lastOrNull()?.let { it in ambiguous.parentBlocks } == true &&
                    msg.from !in declaredActors
                ) {
                    parsed[i] = SequenceLine.Raw(lines[i])
                } else {
                    knownActors.add(msg.from)
                    knownActors.add(msg.to)
                }
            }
        }

        val usedLower = HashSet<String>()
        for (actor in knownActors) usedLower.add(actor.lowercase())
        val aliases = HashMap<String, String>()
        val referencedReservedOrder = ArrayList<String>()

        fun resolveActor(rawID: String): String {
            val trimmed = trimWS(rawID)
            if (!isSequenceReservedActor(trimmed)) return trimmed
            aliases[trimmed]?.let { return it }
            val stem = idStem(trimmed)
            var candidate = "p_$stem"
            var counter = 2
            while (candidate.lowercase() in usedLower || candidate.lowercase() in sequenceReservedKeywords) {
                candidate = "p_${counter}_$stem"
                counter += 1
            }
            usedLower.add(candidate.lowercase())
            aliases[trimmed] = candidate
            referencedReservedOrder.add(trimmed)
            return candidate
        }

        // A `create participant` stays only for an actor not seen yet whose next message, before
        // another `create`, is sent to it.
        val validCreateIndices = HashSet<Int>()
        val seenForCreate = HashSet<String>()
        for ((index, stmt) in parsed.withIndex()) {
            when (stmt) {
                is SequenceLine.Participant -> {
                    if (stmt.createPrefix.isNotEmpty() &&
                        stmt.rawID !in seenForCreate &&
                        nextMessageBeforeCreate(parsed, index)?.second == stmt.rawID
                    ) {
                        validCreateIndices.add(index)
                    }
                    seenForCreate.add(stmt.rawID)
                }
                is SequenceLine.Arrow -> {
                    seenForCreate.add(stmt.arrow.from)
                    seenForCreate.add(stmt.arrow.to)
                }
                is SequenceLine.Note -> seenForCreate.addAll(stmt.actors)
                is SequenceLine.ActorCommand -> {
                    if (stmt.command.lowercase() != "destroy") seenForCreate.add(stmt.actor)
                }
                is SequenceLine.ActorMetadata -> seenForCreate.add(stmt.actor)
                else -> {}
            }
        }

        val output = ArrayList<String>(parsed.size + 4)
        var pendingCreate = false
        var lastDestroyableArrow: DestroyableArrow? = null

        for ((index, stmt) in parsed.withIndex()) {
            when (stmt) {
                is SequenceLine.Passthrough -> output.add(stmt.line)
                is SequenceLine.Raw -> {
                    if (parseBlockToken(stmt.line) != null) lastDestroyableArrow = null
                    output.add(escapeSequenceHeaderSemicolonsIfNeeded(stmt.line))
                }
                is SequenceLine.Participant -> {
                    val keepCreate = stmt.createPrefix.isNotEmpty() && index in validCreateIndices
                    val effectiveCreate = if (keepCreate) stmt.createPrefix else ""
                    if (keepCreate) pendingCreate = true
                    val resolved = resolveActor(stmt.rawID)
                    val baseLabel = stmt.label ?: if (resolved != stmt.rawID) stmt.rawID else null
                    val effectiveLabel = baseLabel?.let { escapeSequenceSemicolons(it) }
                    if (resolved != stmt.rawID || effectiveCreate != stmt.createPrefix || effectiveLabel != stmt.label) {
                        val asClause = if (effectiveLabel != null) " as $effectiveLabel" else ""
                        output.add("${stmt.indent}$effectiveCreate${stmt.kind} $resolved${stmt.config}$asClause")
                    } else {
                        output.add(lines[index])
                    }
                }
                is SequenceLine.Arrow -> {
                    val a = stmt.arrow
                    val rFrom = resolveActor(a.from)
                    val rTo = resolveActor(a.to)
                    val rMsg = escapeSequenceSemicolons(a.message)
                    val arrowOutIdx = output.size
                    if (rFrom != a.from || rTo != a.to || rMsg != a.message || a.relocatedMod) {
                        output.add(
                            "${a.indent}${a.fromPrefixMod}$rFrom${a.fromSuffixMod}${a.wsBeforeArrow}${a.arrow}" +
                                "${a.wsAfterArrow}${a.toPrefixMod}$rTo${a.toSuffixMod}${a.wsBeforeColon}:$rMsg",
                        )
                    } else {
                        output.add(lines[index])
                    }
                    // Pele handles the last created and last destroyed actor one at a time: a
                    // creating message can't also take a moved `destroy`.
                    if (pendingCreate) {
                        pendingCreate = false
                        lastDestroyableArrow = null
                    } else {
                        lastDestroyableArrow = DestroyableArrow(arrowOutIdx, a.from, a.to)
                    }
                }
                is SequenceLine.Note -> {
                    val rActors = stmt.actors.map { resolveActor(it) }
                    val rMsg = escapeSequenceSemicolons(stmt.message)
                    if (rActors != stmt.actors || rMsg != stmt.message) {
                        output.add("${stmt.indent}${stmt.placement} ${rActors.joinToString(", ")}${stmt.wsBeforeColon}:$rMsg")
                    } else {
                        output.add(lines[index])
                    }
                }
                is SequenceLine.ActorCommand -> {
                    val rActor = resolveActor(stmt.actor)
                    val rendered = if (rActor != stmt.actor) "${stmt.indent}${stmt.command} $rActor" else lines[index]
                    if (stmt.command.lowercase() == "destroy") {
                        val next = nextMessageBeforeCreate(parsed, index, validCreateIndices)
                        val nextValid = !pendingCreate && next != null && (next.first == stmt.actor || next.second == stmt.actor)
                        val prev = lastDestroyableArrow
                        if (nextValid) {
                            output.add(rendered)
                            lastDestroyableArrow = null
                        } else if (prev != null && (prev.from == stmt.actor || prev.to == stmt.actor)) {
                            output.add(prev.outputIndex, rendered)
                            lastDestroyableArrow = null
                        }
                    } else {
                        output.add(rendered)
                    }
                }
                is SequenceLine.ActorMetadata -> {
                    val rActor = resolveActor(stmt.actor)
                    val rRest = escapeSequenceSemicolons(stmt.rest)
                    if (rActor != stmt.actor || rRest != stmt.rest) {
                        output.add("${stmt.indent}${stmt.keyword} $rActor${stmt.wsBeforeColon}:$rRest")
                    } else {
                        output.add(lines[index])
                    }
                }
            }
        }

        for (rawID in referencedReservedOrder) {
            if (rawID in declaredActors) continue
            val alias = aliases[rawID] ?: continue
            output.add("  participant $alias as ${escapeSequenceSemicolons(rawID)}")
        }

        return output.joinToString("\n")
    }

    /** Letters, digits and underscores kept, anything else turned into an underscore. */
    internal fun idStem(raw: String): String {
        val stem = StringBuilder(raw.length)
        for (ch in raw) stem.append(if (ch.isLetterOrDigit() || ch == '_') ch else '_')
        return stem.toString()
    }

    /** The next message's sender and receiver, unless a `create` comes first. */
    private fun nextMessageBeforeCreate(
        parsed: List<SequenceLine>,
        index: Int,
        validCreates: Set<Int>? = null,
    ): Pair<String, String>? {
        for (j in index + 1 until parsed.size) {
            val stmt = parsed[j]
            if (stmt is SequenceLine.Participant && stmt.createPrefix.isNotEmpty()) {
                if (validCreates == null || j in validCreates) return null
            } else if (stmt is SequenceLine.Arrow) {
                return stmt.arrow.from to stmt.arrow.to
            }
        }
        return null
    }

    private fun restOfLineHeaderPrefixLength(statement: String): Int? {
        val lower = statement.lowercase()
        val first = lower.takeWhile { it.isLetter() || it == '_' }
        if (first !in sequenceRestOfLineKeywords || first == "note") return null
        val next = lower.getOrNull(first.length) ?: return null
        return if (next.isWhitespace() || next == ':') first.length else null
    }

    private fun escapeSequenceHeaderSemicolonsIfNeeded(line: String): String {
        if (!line.contains(';')) return line
        val indent = line.takeWhile { it == ' ' || it == '\t' }
        val body = line.substring(indent.length)
        val kwLen = restOfLineHeaderPrefixLength(body) ?: return line
        return indent + body.take(kwLen) + escapeSequenceSemicolons(body.substring(kwLen))
    }

    private fun isSequenceReservedActor(id: String): Boolean {
        if (id.isEmpty()) return false
        val lower = id.lowercase()
        if (lower in sequenceReservedKeywords) return true
        if (lower.startsWith("left of") || lower.startsWith("right of")) return true
        val firstWord = lower.takeWhile { it.isLetterOrDigit() || it == '_' }
        return firstWord in sequenceReservedKeywords
    }

    private class SplitState(var spareEnds: Int) {
        val blockStack = ArrayList<String>()
    }

    /**
     * Puts statements joined by semicolons on their own lines, leaving prose semicolons in
     * messages, notes, headers and `as` labels for `#59;` escaping.
     */
    private fun expandSequenceLines(lines: List<String>, headerIndex: Int): List<String> {
        val state = SplitState(countUnmatchedStandaloneEnds(lines, headerIndex + 1))
        val result = ArrayList<String>(lines.size)
        val passthrough = PassthroughBlockState()

        for ((index, line) in lines.withIndex()) {
            if (index < headerIndex) {
                result.add(line)
                continue
            }
            val trimmed = trimWS(line)
            if (index > headerIndex && passthrough.shouldSkip(trimmed, allowHashComment = true)) {
                result.add(line)
                continue
            }
            val indent = line.takeWhile { it == ' ' || it == '\t' }
            val segments = splitSequenceSemicolons(trimmed, index == headerIndex, state)
            if (segments.size == 1 && segments[0] == trimmed) {
                result.add(line)
            } else {
                for ((segIdx, seg) in segments.withIndex()) {
                    val pad = if (index == headerIndex && segIdx > 0) "  " else indent
                    result.add(pad + seg)
                }
            }
        }
        return result
    }

    private fun countUnmatchedStandaloneEnds(lines: List<String>, startIndex: Int): Int {
        if (startIndex >= lines.size) return 0
        var openers = 0
        var ends = 0
        val passthrough = PassthroughBlockState()
        for (i in startIndex until lines.size) {
            val trimmed = trimWS(lines[i])
            if (passthrough.shouldSkip(trimmed, allowHashComment = true)) continue
            val firstSegment = trimWS(trimmed.takeWhile { it != ';' })
            val uncommented = stripTrailingSequenceComment(firstSegment)
            val statement = if (uncommented.lowercase() == "end") uncommented else firstSegment
            when (parseBlockToken(statement, checkArrow = true)) {
                SequenceBlockToken.End -> ends += 1
                is SequenceBlockToken.Opener -> openers += 1
                else -> {}
            }
        }
        return maxOf(0, ends - openers)
    }

    private fun stripTrailingSequenceComment(text: String): String {
        val index = text.indexOf("%%")
        if (index < 0) return trimWS(text)
        return trimWS(text.substring(0, index))
    }

    private fun splitSequenceSemicolons(trimmed: String, isHeader: Boolean, state: SplitState): List<String> {
        if (!trimmed.contains(';')) {
            updateSequenceBlockStack(stripTrailingSequenceComment(trimmed), state.blockStack)
            return listOf(trimmed)
        }
        val chars = trimmed
        val segments = ArrayList<String>()
        var start = 0
        var inQuotes = false
        var braceDepth = 0
        var seenColon = false
        var seenAs = false

        var i = 0
        while (i < chars.length) {
            val ch = chars[i]
            if (ch == '"') {
                inQuotes = !inQuotes
            } else if (!inQuotes) {
                if (ch == '{' && i > 0 && chars[i - 1] == '@') {
                    braceDepth += 1
                } else if (ch == '}' && braceDepth > 0) {
                    braceDepth -= 1
                } else if (braceDepth == 0) {
                    val currentSoFar = trimWS(chars.substring(start, i))
                    if (!seenColon && !seenAs && restOfLineHeaderPrefixLength(currentSoFar) == null &&
                        i + 1 < chars.length && ch == '%' && chars[i + 1] == '%'
                    ) {
                        break
                    }
                    if (ch == ':') {
                        seenColon = true
                    } else if (!seenColon && matchesWordAs(chars, i)) {
                        seenAs = true
                    } else if (ch == ';' && !isEntitySemicolon(chars, i)) {
                        val remainder = trimWS(chars.substring(i + 1))
                        val shouldSplit = if (isHeader && segments.isEmpty()) {
                            true
                        } else if (!seenColon && !seenAs && restOfLineHeaderPrefixLength(currentSoFar) == null) {
                            true
                        } else {
                            val probeStack = ArrayList(state.blockStack)
                            updateSequenceBlockStack(currentSoFar, probeStack)
                            startsWithSequenceStatement(remainder, probeStack, state.spareEnds)
                        }
                        if (shouldSplit) {
                            appendSplitSegment(currentSoFar, currentSoFar, segments, state)
                            start = i + 1
                            seenColon = false
                            seenAs = false
                        }
                    }
                }
            }
            i += 1
        }
        val tail = trimWS(chars.substring(start))
        appendSplitSegment(tail, stripTrailingSequenceComment(tail), segments, state)
        return if (segments.isEmpty()) listOf(trimmed) else segments
    }

    private fun appendSplitSegment(segment: String, stackInput: String, segments: MutableList<String>, state: SplitState) {
        if (segment.isEmpty()) return
        val isContinuation = segments.isNotEmpty()
        val grew = updateSequenceBlockStack(stackInput, state.blockStack)
        if (isContinuation && grew && state.spareEnds > 0) state.spareEnds -= 1
        segments.add(segment)
    }

    private fun updateSequenceBlockStack(statement: String, blockStack: MutableList<String>): Boolean {
        val token = parseBlockToken(statement, checkArrow = true) ?: return false
        return applyBlockToken(token, blockStack)
    }

    private fun startsWithSequenceStatement(text: String, blockStack: List<String>, spareEnds: Int): Boolean {
        if (text.isEmpty()) return false
        val firstSegment = trimWS(text.takeWhile { it != ';' })
        val lower = firstSegment.lowercase()
        if (lower == "autonumber" || lower.startsWith("autonumber ")) return true
        val statementPrefixes = listOf(
            "participant ", "actor ", "create participant ", "create actor ", "activate ", "deactivate ", "destroy ",
        )
        for (prefix in statementPrefixes) {
            if (lower.startsWith(prefix)) return true
        }
        if (lower.startsWith("note ") && firstSegment.contains(':')) {
            val afterNote = trimWS(lower.substring(5))
            if (afterNote.startsWith("over ") || afterNote.startsWith("left of ") || afterNote.startsWith("right of ")) {
                return true
            }
        }
        val token = parseBlockToken(firstSegment)
        if (token != null) {
            return when (token) {
                SequenceBlockToken.End -> blockStack.isNotEmpty()
                is SequenceBlockToken.Divider -> blockStack.lastOrNull()?.let { it in token.parentBlocks } == true
                is SequenceBlockToken.Opener -> text.split(";").any { trimWS(it).lowercase() == "end" } || spareEnds > 0
            }
        }
        val colon = firstSegment.indexOf(':')
        if (colon >= 0 && findSequenceArrow(firstSegment.substring(0, colon)) != null) return true
        return false
    }

    private fun matchesWordAs(chars: String, index: Int): Boolean {
        if (index <= 0 || index + 2 >= chars.length || !chars[index - 1].isWhitespace()) return false
        return chars[index].lowercaseChar() == 'a' && chars[index + 1].lowercaseChar() == 's' && chars[index + 2].isWhitespace()
    }

    private fun parseSequenceLine(line: String): SequenceLine {
        val indent = line.takeWhile { it == ' ' || it == '\t' }
        val body = trimWS(line.substring(indent.length))
        val lower = body.lowercase()
        return parseSequenceParticipant(indent, body, lower)
            ?: parseSequenceNote(indent, body, lower)
            ?: parseSequenceMetadata(indent, body, lower)
            ?: parseSequenceArrowLine(indent, body)
            ?: parseSequenceCommand(indent, body, lower)
            ?: SequenceLine.Raw(line)
    }

    private fun parseSequenceParticipant(indent: String, body: String, lower: String): SequenceLine? {
        var rest = body
        var lowerRest = lower
        var createPrefix = ""
        if (lowerRest.startsWith("create") && lowerRest.getOrNull(6)?.isWhitespace() == true) {
            val wsCount = rest.substring(6).takeWhile { it.isWhitespace() }.length
            createPrefix = rest.take(6 + wsCount)
            rest = rest.substring(6 + wsCount)
            lowerRest = lowerRest.substring(6 + wsCount)
        }
        val kindLength = if (lowerRest.startsWith("participant") && lowerRest.getOrNull(11)?.isWhitespace() == true) {
            11
        } else if (lowerRest.startsWith("actor") && lowerRest.getOrNull(5)?.isWhitespace() == true) {
            5
        } else {
            return null
        }
        val kind = rest.take(kindLength)
        val tail = trimWS(rest.substring(kindLength))
        if (tail.isEmpty()) return null

        // `Actor ->> Host: msg` or `Participant() ->> Host: msg` is a message.
        if (createPrefix.isEmpty()) {
            var probe = tail
            if (probe.startsWith("()")) probe = probe.substring(2).dropWhile { it.isWhitespace() }
            if (sequenceArrows.any { probe.startsWith(it) }) return null
        }

        val atIdx = findConfigStart(tail)
        val closeBrace = if (atIdx != null) tail.indexOf('}', atIdx) else -1
        if (atIdx != null && closeBrace >= 0) {
            val rawID = trimWS(tail.substring(0, atIdx))
            if (rawID.isEmpty() || findSequenceArrow(rawID) != null || rawID.contains(':')) return null
            val config = tail.substring(atIdx, closeBrace + 1)
            val afterConfig = trimWS(tail.substring(closeBrace + 1))
            if (afterConfig.lowercase().startsWith("as") && afterConfig.getOrNull(2)?.isWhitespace() == true) {
                val label = trimWS(afterConfig.substring(2))
                return SequenceLine.Participant(indent, createPrefix, kind, rawID, config, label)
            }
            return if (afterConfig.isEmpty()) SequenceLine.Participant(indent, createPrefix, kind, rawID, config, null) else null
        }

        var i = 1
        while (i + 2 < tail.length) {
            if (matchesWordAs(tail, i)) {
                val id = trimWS(tail.substring(0, i))
                val label = trimWS(tail.substring(i + 3))
                if (id.isEmpty() || findSequenceArrow(id) != null || id.contains(':')) return null
                return SequenceLine.Participant(indent, createPrefix, kind, id, "", label)
            }
            i += 1
        }
        if (findSequenceArrow(tail) != null || tail.contains(':')) return null
        return SequenceLine.Participant(indent, createPrefix, kind, tail, "", null)
    }

    private fun findConfigStart(chars: String): Int? {
        var i = 0
        while (i + 1 < chars.length) {
            if (matchesWordAs(chars, i)) return null
            if (chars[i] == '@' && chars[i + 1] == '{') return i
            i += 1
        }
        return null
    }

    private fun parseSequenceNote(indent: String, body: String, lower: String): SequenceLine? {
        if (!lower.startsWith("note") || lower.getOrNull(4)?.isWhitespace() != true) return null
        val colonIdx = body.indexOf(':')
        if (colonIdx < 0) return null
        val head = body.substring(0, colonIdx)
        val message = body.substring(colonIdx + 1)
        if (findSequenceArrow(head) != null) return null

        val wsBeforeColon = trailingHorizontalWS(head)
        val trimmedHead = trimWS(head)
        val afterNote = trimWS(trimmedHead.substring(4))
        val afterNoteLower = afterNote.lowercase()

        val placementLength = if (afterNoteLower.startsWith("left of") && afterNoteLower.getOrNull(7)?.isWhitespace() == true) {
            7
        } else if (afterNoteLower.startsWith("right of") && afterNoteLower.getOrNull(8)?.isWhitespace() == true) {
            8
        } else if (afterNoteLower.startsWith("over") && afterNoteLower.getOrNull(4)?.isWhitespace() == true) {
            4
        } else {
            return null
        }
        val placementWord = afterNote.take(placementLength)
        val actorsSlice = afterNote.substring(placementLength)
        val noteWord = trimmedHead.take(4)
        val actors = ArrayList<String>()
        for (part in actorsSlice.split(",")) {
            val actor = trimWS(part)
            if (actor.isNotEmpty()) actors.add(actor)
        }
        if (actors.isEmpty()) return null
        return SequenceLine.Note(indent, "$noteWord $placementWord", actors, wsBeforeColon, message)
    }

    private fun parseSequenceMetadata(indent: String, body: String, lower: String): SequenceLine? {
        val colonIdx = body.indexOf(':')
        if (colonIdx < 0) return null
        val head = body.substring(0, colonIdx)
        if (findSequenceArrow(head) != null) return null
        for (kw in listOf("links", "link", "properties", "details")) {
            if (lower.startsWith(kw) && lower.getOrNull(kw.length)?.isWhitespace() == true) {
                val keyword = head.take(kw.length)
                val rawRest = head.substring(kw.length)
                val wsBeforeColon = trailingHorizontalWS(rawRest)
                val actor = trimWS(rawRest)
                if (actor.isEmpty()) return null
                val rest = body.substring(colonIdx + 1)
                return SequenceLine.ActorMetadata(indent, keyword, actor, wsBeforeColon, rest)
            }
        }
        return null
    }

    private fun parseSequenceCommand(indent: String, body: String, lower: String): SequenceLine? {
        if (body.contains(':') || findSequenceArrow(body) != null) return null
        for (kw in listOf("activate", "deactivate", "destroy")) {
            if (lower.startsWith(kw) && lower.getOrNull(kw.length)?.isWhitespace() == true) {
                val command = body.take(kw.length)
                val actor = trimWS(body.substring(kw.length))
                if (actor.isEmpty()) return null
                return SequenceLine.ActorCommand(indent, command, actor)
            }
        }
        return null
    }

    private fun parseSequenceArrowLine(indent: String, body: String): SequenceLine? {
        val colonIdx = body.indexOf(':')
        if (colonIdx < 0) return null
        val head = body.substring(0, colonIdx)
        val message = body.substring(colonIdx + 1)
        val match = findSequenceArrow(head) ?: return null

        val leftFull = match.before
        val wsBeforeArrow = trailingHorizontalWS(leftFull)
        var fromSlice = trimWS(leftFull)
        var fromPrefixMod = ""
        if (fromSlice.startsWith("()")) {
            fromPrefixMod = "()"
            fromSlice = fromSlice.substring(2)
        }
        var fromSuffixMod = ""
        if (fromSlice.endsWith("()")) {
            fromSuffixMod = "()"
            fromSlice = fromSlice.dropLast(2)
        }
        val from = trimWS(fromSlice)
        if (from.isEmpty()) return null

        val fromLower = from.lowercase()
        val firstWord = fromLower.takeWhile { it.isLetter() || it == '_' }
        var ambiguous: AmbiguousArrowKind = AmbiguousArrowKind.None
        if (firstWord in sequenceRestOfLineKeywords) {
            val afterWord = fromLower.substring(firstWord.length)
            if (afterWord.firstOrNull()?.isWhitespace() == true) return null
            if (afterWord.isEmpty() && wsBeforeArrow.isNotEmpty() && fromPrefixMod.isEmpty() && fromSuffixMod.isEmpty()) {
                val parents = dividerParents[firstWord]
                ambiguous = if (firstWord in sequenceBlockOpeners) {
                    AmbiguousArrowKind.BlockOpener
                } else if (parents != null) {
                    AmbiguousArrowKind.Divider(parents)
                } else {
                    return null
                }
            }
        }

        val rightFull = match.after
        val wsAfterArrow = rightFull.takeWhile { it == ' ' || it == '\t' }
        val wsBeforeColon = trailingHorizontalWS(rightFull)
        var targetSlice = trimWS(rightFull)

        var toPrefixMod = ""
        val first = targetSlice.firstOrNull()
        if (first != null && (first == '+' || first == '-')) {
            toPrefixMod += first
            targetSlice = targetSlice.substring(1)
            val extraWS = targetSlice.takeWhile { it == ' ' || it == '\t' }
            toPrefixMod += extraWS
            targetSlice = targetSlice.substring(extraWS.length)
        }
        if (targetSlice.startsWith("()")) {
            toPrefixMod += "()"
            targetSlice = targetSlice.substring(2)
        }

        var toSuffixMod = ""
        if (targetSlice.endsWith("()")) {
            toSuffixMod = "()"
            targetSlice = targetSlice.dropLast(2)
        }
        var relocatedMod = false
        val last = targetSlice.lastOrNull()
        if (toPrefixMod.isEmpty() && last != null && (last == '+' || last == '-') && targetSlice.length > 1) {
            toPrefixMod = last.toString()
            targetSlice = targetSlice.dropLast(1)
            relocatedMod = true
        }

        val to = trimWS(targetSlice)
        val firstTo = to.firstOrNull()
        if (firstTo == null || firstTo == '-' || firstTo == '>' || firstTo == '<') return null

        return SequenceLine.Arrow(
            SequenceArrow(
                indent = indent,
                fromPrefixMod = fromPrefixMod,
                from = from,
                fromSuffixMod = fromSuffixMod,
                wsBeforeArrow = wsBeforeArrow,
                arrow = match.arrow,
                wsAfterArrow = wsAfterArrow,
                toPrefixMod = toPrefixMod,
                to = to,
                toSuffixMod = toSuffixMod,
                wsBeforeColon = wsBeforeColon,
                message = message,
                relocatedMod = relocatedMod,
                ambiguous = ambiguous,
            ),
        )
    }

    private class SequenceArrowMatch(val before: String, val arrow: String, val after: String)

    private fun findSequenceArrow(head: String): SequenceArrowMatch? {
        for (i in head.indices) {
            for (arrow in sequenceArrows) {
                if (!head.startsWith(arrow, i)) continue
                val afterIdx = i + arrow.length
                val before = trimWS(head.substring(0, i))
                var checkAfter = trimWS(head.substring(afterIdx))
                val f = checkAfter.firstOrNull()
                if (f == '+' || f == '-') checkAfter = checkAfter.substring(1)
                val targetFirst = trimWS(checkAfter).firstOrNull()
                if (before.isNotEmpty() && targetFirst != null && targetFirst != '-' && targetFirst != '>' && targetFirst != '<') {
                    return SequenceArrowMatch(head.substring(0, i), arrow, head.substring(afterIdx))
                }
            }
        }
        return null
    }

    private fun escapeSequenceSemicolons(text: String): String {
        if (!text.contains(';')) return text
        val out = StringBuilder(text.length + 8)
        for (i in text.indices) {
            if (text[i] == ';' && !isEntitySemicolon(text, i)) {
                out.append("#59;")
            } else {
                out.append(text[i])
            }
        }
        return out.toString()
    }

    /**
     * A Mermaid `#...;` entity (`#59;`, `#quot;`), which Pele decodes before lexing. An HTML
     * `&amp;` isn't one: Pele's sequence preprocessor doesn't read it, so its `;` is escaped.
     */
    internal fun isEntitySemicolon(chars: String, semicolonIndex: Int): Boolean {
        if (semicolonIndex < 2) return false
        var j = semicolonIndex - 1
        var count = 0
        while (j >= 0 && chars[j].code < 128 && chars[j].isLetterOrDigit() && count < 12) {
            j -= 1
            count += 1
        }
        return count >= 1 && j >= 0 && chars[j] == '#'
    }
}