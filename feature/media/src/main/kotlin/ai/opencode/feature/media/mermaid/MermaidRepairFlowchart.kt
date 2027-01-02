package ai.opencode.feature.media

import ai.opencode.feature.media.MermaidRepair.PassthroughBlockState
import ai.opencode.feature.media.MermaidRepair.isEntitySemicolon
import ai.opencode.feature.media.MermaidRepair.trailingHorizontalWS
import ai.opencode.feature.media.MermaidRepair.trimWS

/** [MermaidRepair] for `flowchart` and `graph` diagrams. */
internal object MermaidFlowchartRepair {
    private val flowchartReservedNodePrefixes = setOf(
        "end", "subgraph", "graph", "flowchart", "style", "class", "classDef", "linkStyle", "interpolate", "swimlane",
    )

    private val flowchartReservedExactNodes = setOf(
        "call", "click", "href", "_self", "_blank", "_parent", "_top",
    )

    private class FlowchartContext(val explicitlyShapedIDs: Set<String>, val usedIDs: MutableSet<String>) {
        val aliases = HashMap<String, String>()
        val labeledBareIDs = HashSet<String>()
        var subgraphCounter = 1

        fun alias(rawID: String): String {
            aliases[rawID]?.let { return it }
            val stem = MermaidRepair.idStem(rawID)
            var candidate = "n_$stem"
            var n = 2
            while (candidate in usedIDs || isFlowchartReservedNodeID(candidate)) {
                candidate = "n_${n}_$stem"
                n += 1
            }
            usedIDs.add(candidate)
            aliases[rawID] = candidate
            return candidate
        }

        fun nextSubgraphID(): String {
            while ("sub_$subgraphCounter" in usedIDs) subgraphCounter += 1
            val id = "sub_$subgraphCounter"
            usedIDs.add(id)
            subgraphCounter += 1
            return id
        }
    }

    private fun isFlowchartReservedNodeID(id: String): Boolean {
        if (id.isEmpty()) return false
        if (id in flowchartReservedExactNodes) return true
        return id.takeWhile { it != '-' } in flowchartReservedNodePrefixes
    }

    private fun isSpaceOrTab(ch: Char): Boolean = ch == ' ' || ch == '\t'

    fun repair(rawLines: List<String>, headerIndex: Int): String {
        val lines = coalesceFlowchartMultilineShapes(rawLines, headerIndex + 1)
        val ctx = makeFlowchartContext(lines, headerIndex)
        val output = ArrayList<String>(lines.size)
        val passthrough = PassthroughBlockState()

        for ((lineIdx, line) in lines.withIndex()) {
            if (lineIdx < headerIndex) {
                output.add(line)
                continue
            }
            if (passthrough.shouldSkip(trimWS(line))) {
                output.add(line)
                continue
            }
            val (codePart, trailingComment) = splitFlowchartComment(line)
            output.add(repairFlowchartLineClauses(codePart, lineIdx == headerIndex, ctx) + trailingComment)
        }
        return output.joinToString("\n")
    }

    /**
     * Joins lines where a node label bracket opens on one line and closes on a later one; leaves
     * directives, `accDescr` and unclosed syntax alone.
     */
    private fun coalesceFlowchartMultilineShapes(lines: List<String>, startIndex: Int): List<String> {
        if (startIndex >= lines.size) return lines
        val out = ArrayList<String>(lines.size)
        out.addAll(lines.subList(0, startIndex))
        val passthrough = PassthroughBlockState()
        var i = startIndex
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = trimWS(line)
            if (passthrough.shouldSkip(trimmed) || trimmed.startsWith("subgraph ") || trimmed == "subgraph" || trimmed == "end") {
                out.add(line)
                i += 1
                continue
            }
            val codeOnly = splitFlowchartComment(line).first
            if (unclosedFlowchartBracketBalance(codeOnly) > 0) {
                var combined = codeOnly
                var j = i + 1
                var closed = false
                while (j < lines.size) {
                    val nextTrimmed = trimWS(lines[j])
                    if (nextTrimmed == "end" || nextTrimmed == "subgraph" || nextTrimmed.startsWith("subgraph ") || nextTrimmed.startsWith("%%{")) {
                        break
                    }
                    val (nextCode, nextComment) = splitFlowchartComment(lines[j])
                    combined += "\n" + nextCode
                    if (unclosedFlowchartBracketBalance(combined) == 0) {
                        combined += nextComment
                        closed = true
                        break
                    }
                    j += 1
                }
                if (closed) {
                    out.add(combined)
                    i = j + 1
                    continue
                }
            }
            out.add(line)
            i += 1
        }
        return out
    }

    private fun unclosedFlowchartBracketBalance(text: String): Int {
        var inQuotes = false
        var quoteSafeDepth = 0
        var rawDepth = 0
        for (ch in text) {
            if (ch == '[' || ch == '(' || ch == '{') rawDepth += 1
            if (ch == ']' || ch == ')' || ch == '}') rawDepth = maxOf(0, rawDepth - 1)
            if (ch == '"') {
                inQuotes = !inQuotes
            } else if (!inQuotes) {
                if (ch == '[' || ch == '(' || ch == '{') quoteSafeDepth += 1
                if (ch == ']' || ch == ')' || ch == '}') quoteSafeDepth = maxOf(0, quoteSafeDepth - 1)
            }
        }
        if (rawDepth == 0) return 0
        return if (inQuotes) maxOf(1, quoteSafeDepth) else quoteSafeDepth
    }

    private fun makeFlowchartContext(lines: List<String>, headerIndex: Int): FlowchartContext {
        val usedIDs = HashSet<String>()
        val explicitlyShapedIDs = HashSet<String>()
        val passthrough = PassthroughBlockState()
        for (idx in headerIndex until lines.size) {
            if (passthrough.shouldSkip(trimWS(lines[idx]))) continue
            val chars = splitFlowchartComment(lines[idx]).first
            var i = 0
            var inQuotes = false
            var inPipe = false
            var bracketDepth = 0
            while (i < chars.length) {
                val ch = chars[i]
                if (ch == '"') {
                    inQuotes = !inQuotes
                    i += 1
                    continue
                }
                if (!inQuotes) {
                    if (ch == '[' || ch == '(' || ch == '{') {
                        bracketDepth += 1
                        i += 1
                        continue
                    }
                    if (ch == ']' || ch == ')' || ch == '}') {
                        bracketDepth = maxOf(0, bracketDepth - 1)
                        i += 1
                        continue
                    }
                    if (ch == '|' && bracketDepth == 0) {
                        inPipe = !inPipe
                        i += 1
                        continue
                    }
                }
                if (!inQuotes && !inPipe && bracketDepth == 0 && (ch.isLetterOrDigit() || ch == '_')) {
                    val start = i
                    i += 1
                    while (i < chars.length &&
                        (chars[i].isLetterOrDigit() || chars[i] == '_' || (chars[i] == '-' && i + 1 < chars.length && chars[i + 1].isLetterOrDigit()))
                    ) {
                        i += 1
                    }
                    val word = chars.substring(start, i)
                    usedIDs.add(word)
                    if (isFlowchartReservedNodeID(word)) {
                        var k = i
                        while (k < chars.length && isSpaceOrTab(chars[k])) k += 1
                        val hasBracketShape = k < chars.length &&
                            (chars[k] == '[' || chars[k] == '(' || chars[k] == '{' || (k == i && chars[k] == '>'))
                        val hasPropsShape = i + 1 < chars.length && chars[i] == '@' && chars[i + 1] == '{'
                        if (hasBracketShape || hasPropsShape) explicitlyShapedIDs.add(word)
                    }
                } else {
                    i += 1
                }
            }
        }
        return FlowchartContext(explicitlyShapedIDs, usedIDs)
    }

    /** Splits off a trailing `%%` comment, only when it ends [line] (no line break after it). */
    private fun splitFlowchartComment(line: String): Pair<String, String> {
        var inQuotes = false
        for (i in line.indices) {
            if (line[i] == '"') {
                inQuotes = !inQuotes
            } else if (!inQuotes && i + 1 < line.length && line[i] == '%' && line[i + 1] == '%') {
                val tail = line.substring(i)
                if (!tail.contains('\n')) return line.substring(0, i) to tail
            }
        }
        return line to ""
    }

    private fun repairFlowchartLineClauses(codePart: String, isHeaderLine: Boolean, ctx: FlowchartContext): String {
        val clauses = splitTopLevelFlowchartSemicolons(codePart)
        val built = StringBuilder(codePart.length + 16)
        for ((idx, item) in clauses.withIndex()) {
            built.append(repairSingleFlowchartClause(item.first, isHeaderLine && idx == 0, ctx))
            if (item.second) built.append(';')
        }
        return built.toString()
    }

    /** Clauses split at top-level semicolons, each with whether a semicolon followed it. */
    private fun splitTopLevelFlowchartSemicolons(text: String): List<Pair<String, Boolean>> {
        if (!text.contains(';')) return listOf(text to false)
        val result = ArrayList<Pair<String, Boolean>>()
        var start = 0
        var inQuotes = false
        var inPipe = false
        var bracketDepth = 0
        for (i in text.indices) {
            val ch = text[i]
            if (ch == '"') {
                inQuotes = !inQuotes
            } else if (!inQuotes) {
                if (ch == '[' || ch == '(' || ch == '{') {
                    bracketDepth += 1
                } else if (ch == ']' || ch == ')' || ch == '}') {
                    bracketDepth = maxOf(0, bracketDepth - 1)
                } else if (ch == '|' && bracketDepth == 0) {
                    inPipe = !inPipe
                } else if (ch == ';' && bracketDepth == 0 && !inPipe && !isEntitySemicolon(text, i)) {
                    result.add(text.substring(start, i) to true)
                    start = i + 1
                }
            }
        }
        result.add(text.substring(start) to false)
        return result
    }

    private fun repairSingleFlowchartClause(clause: String, isHeaderClause: Boolean, ctx: FlowchartContext): String {
        if (isHeaderClause) return clause
        val leadWS = clause.takeWhile { isSpaceOrTab(it) }
        val tailWS = trailingHorizontalWS(clause)
        val trimmed = trimWS(clause)
        if (trimmed.isEmpty() || trimmed == "end") return clause

        if (trimmed == "subgraph" || trimmed.startsWith("subgraph ") || trimmed.startsWith("subgraph\t") ||
            trimmed.startsWith("subgraph[") || trimmed.startsWith("subgraph\"")
        ) {
            return leadWS + repairSubgraphClause(trimmed, ctx) + tailWS
        }
        for (passthrough in listOf("direction ", "direction\t", "classDef ", "classDef\t", "linkStyle ", "linkStyle\t")) {
            if (trimmed.startsWith(passthrough)) return clause
        }
        for (keyword in listOf("style", "class", "click")) {
            if (isFlowchartTargetDirective(trimmed, keyword)) {
                return leadWS + repairFlowchartTargetDirective(trimmed, keyword, ctx) + tailWS
            }
        }
        return repairFlowchartVerticesAndEdges(clause, ctx)
    }

    private fun repairSubgraphClause(trimmed: String, ctx: FlowchartContext): String {
        val rest = trimWS(trimmed.substring("subgraph".length))
        if (rest.isEmpty()) return trimmed

        fixAlreadyQuoted(rest)?.let { return "subgraph $it" }

        var idEnd = 0
        while (idEnd < rest.length && isFlowchartSimpleIDChar(rest[idEnd])) idEnd += 1
        if (idEnd > 0) {
            var wsEnd = idEnd
            while (wsEnd < rest.length && isSpaceOrTab(rest[wsEnd])) wsEnd += 1
            if (wsEnd < rest.length && rest[wsEnd] == '[' && rest.last() == ']') {
                val rawID = rest.substring(0, idEnd)
                val fixedID = if (isFlowchartReservedNodeID(rawID) || rawID == "default") ctx.alias(rawID) else rawID
                val inner = rest.substring(wsEnd + 1, rest.length - 1)
                val fixedInner = repairFlowchartLabelText(inner, forceQuoteForSlashes = true)
                return "subgraph $fixedID[$fixedInner]"
            }
        }

        if (isFlowchartReservedNodeID(rest) || rest == "default") {
            val subAlias = ctx.alias(rest)
            return "subgraph $subAlias[\"${escapeFlowchartQuotes(rest)}\"]"
        }
        var hasReservedWord = false
        for (token in rest.split(' ', '\t')) {
            if (isFlowchartReservedNodeID(token) || token == "default") hasReservedWord = true
        }
        if (hasReservedWord || rest.any { isSubgraphHostileChar(it) } || containsFlowchartLinkToken(rest)) {
            val subID = ctx.nextSubgraphID()
            return "subgraph $subID[\"${escapeFlowchartQuotes(rest)}\"]"
        }
        return trimmed
    }

    private fun containsFlowchartLinkToken(chars: String): Boolean {
        for (i in chars.indices) {
            if (matchFlowchartRawLink(chars, i, allowLeadingEndpoint = false) != null) return true
        }
        return false
    }

    /** Tells `click nodeId "https://..."` from a vertex named `click` (`click --> B`, `click [Label] --> B`). */
    private fun isFlowchartTargetDirective(trimmed: String, keyword: String): Boolean {
        if (!trimmed.startsWith("$keyword ") && !trimmed.startsWith("$keyword\t")) return false
        val after = trimmed.substring(keyword.length).dropWhile { isSpaceOrTab(it) }
        val first = after.firstOrNull() ?: return false
        if (first == '&' || first == '[' || first == '(' || first == '{' || first == '>' || first == ':' || first == '@') {
            return false
        }
        return matchFlowchartDirectLink(after, 0, allowLeadingEndpoint = true) == null &&
            matchFlowchartInlineEdge(after, 0, allowLeadingEndpoint = true) == null
    }

    private fun repairFlowchartTargetDirective(trimmed: String, keyword: String, ctx: FlowchartContext): String {
        val afterKeyword = trimmed.substring(keyword.length)
        val ws = afterKeyword.takeWhile { isSpaceOrTab(it) }
        val body = afterKeyword.substring(ws.length)
        val targetPart = body.takeWhile { !it.isWhitespace() }
        val remainder = body.substring(targetPart.length)
        val targets = ArrayList<String>()
        for (raw in targetPart.split(",")) {
            targets.add(if (isFlowchartReservedNodeID(raw)) ctx.alias(raw) else raw)
        }
        return "$keyword$ws${targets.joinToString(",")}$remainder"
    }

    private fun repairFlowchartVerticesAndEdges(clause: String, ctx: FlowchartContext): String {
        val chars = clause
        val out = StringBuilder(chars.length + 24)
        var i = 0
        var expectingLink = false

        while (i < chars.length) {
            val ch = chars[i]
            if (ch.isWhitespace()) {
                out.append(ch)
                i += 1
                continue
            }
            if (ch == '&') {
                out.append('&')
                expectingLink = false
                i += 1
                continue
            }

            val inlineEdge = matchFlowchartInlineEdge(chars, i, expectingLink)
            if (inlineEdge != null) {
                out.append(inlineEdge.text)
                expectingLink = false
                i = inlineEdge.nextIndex
                continue
            }

            val directLink = matchFlowchartDirectLink(chars, i, expectingLink)
            if (directLink != null) {
                out.append(directLink.text)
                i = directLink.nextIndex
                expectingLink = false
                var wsEnd = i
                while (wsEnd < chars.length && isSpaceOrTab(chars[wsEnd])) wsEnd += 1
                if (wsEnd < chars.length && chars[wsEnd] == '|') {
                    val closePipe = findClosingPipe(chars, wsEnd + 1)
                    if (closePipe != null) {
                        out.append(chars, i, wsEnd + 1)
                        out.append(repairFlowchartEdgeLabel(chars.substring(wsEnd + 1, closePipe)))
                        out.append('|')
                        i = closePipe + 1
                    }
                }
                continue
            }

            if (ch == '"') {
                val closeQuote = findClosingQuote(chars, i + 1)
                if (closeQuote != null) {
                    out.append(chars, i, closeQuote + 1)
                    i = closeQuote + 1
                } else {
                    out.append(chars, i, chars.length)
                    break
                }
                continue
            }

            val idEnd = scanFlowchartNodeID(chars, i)
            if (idEnd == i) {
                out.append(ch)
                i += 1
                continue
            }

            val rawID = chars.substring(i, idEnd)
            var wsEnd = idEnd
            while (wsEnd < chars.length && isSpaceOrTab(chars[wsEnd])) wsEnd += 1

            val shapeStart = if (idEnd < chars.length && chars[idEnd] in "[({>") {
                idEnd
            } else if (wsEnd > idEnd && wsEnd < chars.length && chars[wsEnd] in "[({") {
                wsEnd
            } else {
                null
            }

            val shape = if (shapeStart != null) scanFlowchartNodeShape(chars, shapeStart) else null
            val hasPropsAt = idEnd + 1 < chars.length && chars[idEnd] == '@' && chars[idEnd + 1] == '{'

            if (isFlowchartReservedNodeID(rawID)) {
                val resolved = ctx.alias(rawID)
                if (shape != null || hasPropsAt || rawID in ctx.explicitlyShapedIDs || rawID in ctx.labeledBareIDs) {
                    out.append(resolved)
                } else {
                    ctx.labeledBareIDs.add(rawID)
                    out.append("$resolved[\"${escapeFlowchartQuotes(rawID)}\"]")
                }
            } else {
                out.append(rawID)
            }

            var pos = idEnd
            if (shape != null) {
                out.append(shape.open)
                out.append(repairFlowchartNodeLabel(shape.open, shape.inner))
                out.append(shape.close)
                pos = shape.nextIndex
            }

            val modEnd = scanPostVertexModifiers(chars, pos)
            if (modEnd > pos) {
                out.append(chars, pos, modEnd)
                pos = modEnd
            }

            expectingLink = true
            i = pos
        }

        return out.toString()
    }

    private fun isFlowchartSimpleIDChar(ch: Char): Boolean = ch.isLetterOrDigit() || ch == '_' || ch == '-'

    private fun scanFlowchartNodeID(chars: String, start: Int): Int {
        var i = start
        while (i < chars.length) {
            val ch = chars[i]
            if (ch.isWhitespace() || ch in "[](){}|><&;\",") break
            if (ch == ':' && i + 2 < chars.length && chars[i + 1] == ':' && chars[i + 2] == ':') break
            if (ch == '@') {
                if (i + 1 < chars.length && chars[i + 1] == '{') break
                if (matchFlowchartRawLink(chars, i + 1, allowLeadingEndpoint = true) != null ||
                    matchFlowchartRawInlineEdge(chars, i + 1, allowLeadingEndpoint = true) != null
                ) {
                    break
                }
            }
            if (i > start) {
                if (matchFlowchartRawLink(chars, i, allowLeadingEndpoint = false) != null ||
                    matchFlowchartRawInlineEdge(chars, i, allowLeadingEndpoint = false) != null
                ) {
                    break
                }
            }
            i += 1
        }
        return i
    }

    // Links and edge labels

    private class LinkMatch(val text: String, val nextIndex: Int)

    private fun isFlowchartArrowhead(ch: Char): Boolean = ch == '>' || ch == 'x' || ch == 'o'

    private fun scanRepeatedLinkStroke(chars: String, index: Int, stroke: Char, allowArrowhead: Boolean): Int? {
        if (index + 1 >= chars.length || chars[index] != stroke || chars[index + 1] != stroke) return null
        var end = index + 2
        while (end < chars.length && chars[end] == stroke) end += 1
        if (allowArrowhead && end < chars.length && isFlowchartArrowhead(chars[end])) return end + 1
        return if (end - index >= 3) end else null
    }

    private fun scanFlowchartStrokeEnd(chars: String, index: Int, kind: Char, allowBareDot: Boolean = false): Int? {
        when (kind) {
            '-', '=' -> return scanRepeatedLinkStroke(chars, index, kind, allowArrowhead = true)
            '~' -> return scanRepeatedLinkStroke(chars, index, '~', allowArrowhead = false)
            '.' -> {
                var pos = index
                if (pos < chars.length && chars[pos] == '-') {
                    pos += 1
                } else if (!allowBareDot) {
                    return null
                }
                if (pos >= chars.length || chars[pos] != '.') return null
                while (pos < chars.length && chars[pos] == '.') pos += 1
                if (pos >= chars.length || chars[pos] != '-') return null
                pos += 1
                if (pos < chars.length && isFlowchartArrowhead(chars[pos])) pos += 1
                return pos
            }
            else -> return null
        }
    }

    private fun skipLeadingLinkEndpoint(chars: String, start: Int, allowLeadingEndpoint: Boolean): Int {
        if (start + 2 >= chars.length) return start
        val c = chars[start]
        if (!(c == '<' || (allowLeadingEndpoint && (c == 'o' || c == 'x')))) return start
        val c1 = chars[start + 1]
        val c2 = chars[start + 2]
        return if ((c1 == '-' && (c2 == '-' || c2 == '.')) || (c1 == '=' && c2 == '=')) start + 1 else start
    }

    private fun matchWithOptionalEdgeID(
        chars: String,
        start: Int,
        allowLeadingEndpoint: Boolean,
        rawMatcher: (String, Int, Boolean) -> LinkMatch?,
    ): LinkMatch? {
        if (allowLeadingEndpoint) {
            var p = start
            while (p < chars.length && isFlowchartSimpleIDChar(chars[p])) p += 1
            if (p > start && p < chars.length && chars[p] == '@') {
                val raw = rawMatcher(chars, p + 1, true)
                if (raw != null) return LinkMatch(chars.substring(start, p + 1) + raw.text, raw.nextIndex)
            }
        }
        return rawMatcher(chars, start, allowLeadingEndpoint)
    }

    private fun matchFlowchartDirectLink(chars: String, start: Int, allowLeadingEndpoint: Boolean): LinkMatch? =
        matchWithOptionalEdgeID(chars, start, allowLeadingEndpoint) { c, s, a -> matchFlowchartRawLink(c, s, a) }

    private fun matchFlowchartRawLink(chars: String, start: Int, allowLeadingEndpoint: Boolean): LinkMatch? {
        val i = skipLeadingLinkEndpoint(chars, start, allowLeadingEndpoint)
        if (i + 1 >= chars.length) return null
        val kind = if (chars[i] == '-' && chars[i + 1] == '.') '.' else chars[i]
        if (kind != '-' && kind != '.' && kind != '=' && kind != '~') return null
        val end = scanFlowchartStrokeEnd(chars, i, kind) ?: return null
        return LinkMatch(chars.substring(start, end), end)
    }

    private fun matchFlowchartInlineEdge(chars: String, start: Int, allowLeadingEndpoint: Boolean): LinkMatch? =
        matchWithOptionalEdgeID(chars, start, allowLeadingEndpoint) { c, s, a -> matchFlowchartRawInlineEdge(c, s, a) }

    private fun matchFlowchartRawInlineEdge(chars: String, start: Int, allowLeadingEndpoint: Boolean): LinkMatch? {
        val s = skipLeadingLinkEndpoint(chars, start, allowLeadingEndpoint)
        if (s + 2 >= chars.length) return null
        val c0 = chars[s]
        val c1 = chars[s + 1]
        val c2 = chars[s + 2]

        val kind = if (c0 == '-' && c1 == '-' && c2 != '-' && !isFlowchartArrowhead(c2)) {
            '-'
        } else if (c0 == '-' && c1 == '.' && c2 != '-' && c2 != '.') {
            '.'
        } else if (c0 == '=' && c1 == '=' && c2 != '=' && !isFlowchartArrowhead(c2)) {
            '='
        } else {
            return null
        }

        val labelStart = s + 2
        val openToken = chars.substring(start, s + 2)
        var i = labelStart
        var inQuotes = false
        var fallbackIndex = -1
        var fallbackCloser: LinkMatch? = null

        while (i < chars.length) {
            if (chars[i] == '"') {
                inQuotes = !inQuotes
                if (!inQuotes) fallbackCloser = null
                i += 1
                continue
            }
            val closer = matchInlineEdgeCloser(chars, i, kind)
            if (closer != null) {
                if (!inQuotes) return formatInlineEdge(chars, openToken, labelStart, i, closer, kind)
                if (fallbackCloser == null) {
                    fallbackIndex = i
                    fallbackCloser = closer
                }
            }
            i += 1
        }
        if (inQuotes && fallbackCloser != null) {
            return formatInlineEdge(chars, openToken, labelStart, fallbackIndex, fallbackCloser, kind)
        }
        return null
    }

    private fun formatInlineEdge(
        chars: String,
        openToken: String,
        labelStart: Int,
        closeIndex: Int,
        closer: LinkMatch,
        kind: Char,
    ): LinkMatch? {
        val rawLabel = chars.substring(labelStart, closeIndex)
        val leadWS = rawLabel.takeWhile { isSpaceOrTab(it) }
        val tailWS = trailingHorizontalWS(rawLabel)
        val trimmed = trimWS(rawLabel)
        if (trimmed.isEmpty()) return null
        val kindHostile = (kind == '.' && trimmed.contains('.')) ||
            (kind == '=' && trimmed.contains('=')) ||
            (kind == '-' && trimmed.contains("--"))
        val fixed = repairFlowchartLabelText(trimmed, forceQuote = kindHostile)
        val padLead = leadWS.ifEmpty { " " }
        val padTail = tailWS.ifEmpty { " " }
        return LinkMatch("$openToken$padLead$fixed$padTail${closer.text}", closer.nextIndex)
    }

    private fun matchInlineEdgeCloser(chars: String, index: Int, kind: Char): LinkMatch? {
        val end = scanFlowchartStrokeEnd(chars, index, kind, allowBareDot = true) ?: return null
        return LinkMatch(chars.substring(index, end), end)
    }

    private fun findClosingPipe(chars: String, start: Int): Int? {
        var i = start
        var inQuotes = false
        var firstRawPipe: Int? = null
        while (i < chars.length) {
            if (chars[i] == '|' && firstRawPipe == null) firstRawPipe = i
            if (chars[i] == '"') {
                inQuotes = !inQuotes
            } else if (!inQuotes && chars[i] == '|') {
                // The first raw pipe wins only when an unclosed quote ran on across a later edge
                // (`| B -->|`), never for `|` inside `"a | b"`.
                val raw = firstRawPipe
                if (raw != null && raw < i && containsFlowchartLinkToken(chars.substring(raw + 1, i))) return raw
                return i
            }
            i += 1
        }
        return firstRawPipe
    }

    private fun repairFlowchartEdgeLabel(raw: String): String {
        val trimmed = trimWS(raw)
        if (trimmed.isEmpty()) return raw
        fixAlreadyQuoted(trimmed)?.let { return it }
        if (raw.none { isSubgraphHostileChar(it) }) return raw
        return "\"${escapeFlowchartQuotes(trimmed)}\""
    }

    // Node shapes and label quoting

    private class FlowchartShape(val open: String, val inner: String, val close: String, val nextIndex: Int)

    private val compoundShapeDelimiters = listOf(
        "(((" to ")))",
        "((" to "))",
        "([" to "])",
        "(-" to "-)",
        "[[" to "]]",
        "[(" to ")]",
        "{{" to "}}",
        "[/" to "/]",
        "[\\" to "\\]",
        "[/" to "\\]",
        "[\\" to "/]",
    )

    private fun scanFlowchartNodeShape(chars: String, start: Int): FlowchartShape? {
        if (start >= chars.length) return null
        val opener = chars[start]

        if (opener == '>') {
            val closeIdx = findShapeClosingIndex(chars, start, null, ']') ?: return null
            return FlowchartShape(">", chars.substring(start + 1, closeIdx), "]", closeIdx + 1)
        }

        val closeChar = when (opener) {
            '[' -> ']'
            '(' -> ')'
            '{' -> '}'
            else -> return null
        }
        val outerClose = findShapeClosingIndex(chars, start, opener, closeChar) ?: return null

        val fullSlice = chars.substring(start, outerClose + 1)
        for ((cOpen, cClose) in compoundShapeDelimiters) {
            if (fullSlice.length < cOpen.length + cClose.length) continue
            if (fullSlice.startsWith(cOpen) && fullSlice.endsWith(cClose)) {
                val interior = fullSlice.substring(cOpen.length, fullSlice.length - cClose.length)
                if (isValidCompoundInterior(interior, cOpen.last(), cClose.first())) {
                    return FlowchartShape(cOpen, interior, cClose, outerClose + 1)
                }
            }
        }
        return FlowchartShape(opener.toString(), chars.substring(start + 1, outerClose), closeChar.toString(), outerClose + 1)
    }

    /**
     * Rejects outer pairs like `D[(1) First (2)]` or `E((a) + (b))`, where the inner bracket closes
     * early and reopens at the end, and keeps real compound shapes like `A([1) Start job])`.
     */
    private fun isValidCompoundInterior(interior: String, innerOpen: Char, innerClose: Char): Boolean {
        if (innerOpen != '[' && innerOpen != '(' && innerOpen != '{') return true
        var depth = 0
        var closedOuterEarly = false
        var inQuotes = false
        for (ch in interior) {
            if (ch == '"') {
                inQuotes = !inQuotes
                continue
            }
            if (inQuotes) continue
            if (ch == innerOpen) {
                if (closedOuterEarly) return false
                depth += 1
            } else if (ch == innerClose) {
                depth -= 1
                if (depth < 0) {
                    closedOuterEarly = true
                    depth = 0
                }
            }
        }
        return !closedOuterEarly
    }

    /**
     * The outer closing delimiter of a node shape, through nested brackets, quoted interiors
     * (`A["arr[0] --> arr[1]"]`), unbalanced inner brackets (`A[Range [0, 1)]`) and odd inner
     * quotes (`A[12" pipe] --> B[24" pipe]`).
     */
    private fun findShapeClosingIndex(chars: String, openIndex: Int, openChar: Char?, closeChar: Char): Int? {
        var unquotedClose: Int? = null
        var balanced: Int? = null
        if (openChar != null) {
            val rawBalanced = findBalancedClose(chars, openIndex, openChar, closeChar, respectQuotes = false)
            if (rawBalanced != null && isValidPostVertexBoundary(chars, rawBalanced + 1)) unquotedClose = rawBalanced
            val quotedBalanced = findBalancedClose(chars, openIndex, openChar, closeChar, respectQuotes = true)
            if (quotedBalanced != null && isValidPostVertexBoundary(chars, quotedBalanced + 1)) balanced = quotedBalanced
        }
        if (unquotedClose == null) {
            unquotedClose = findFirstBoundaryClose(chars, openIndex + 1, closeChar, respectQuotes = false)
        }
        val preferred = balanced
            ?: findFirstBoundaryClose(chars, openIndex + 1, closeChar, respectQuotes = true)
            ?: return unquotedClose
        if (isCleanlySingleQuotedShape(chars, openIndex, preferred)) return preferred
        if (unquotedClose != null && unquotedClose < preferred && hasExplicitEdgeOrSeparator(chars, unquotedClose + 1)) {
            return unquotedClose
        }
        return preferred
    }

    /**
     * Whether the label between [openIndex] and [closeIndex] (inside any compound delimiters)
     * starts with `"` and ends on its first closing `"`.
     */
    private fun isCleanlySingleQuotedShape(chars: String, openIndex: Int, closeIndex: Int): Boolean {
        val fullSlice = chars.substring(openIndex, closeIndex + 1)
        var interior = chars.substring(openIndex + 1, closeIndex)
        for ((cOpen, cClose) in compoundShapeDelimiters) {
            if (fullSlice.length < cOpen.length + cClose.length) continue
            if (fullSlice.startsWith(cOpen) && fullSlice.endsWith(cClose)) {
                interior = fullSlice.substring(cOpen.length, fullSlice.length - cClose.length)
                break
            }
        }
        var firstNonWS = 0
        while (firstNonWS < interior.length && interior[firstNonWS].isWhitespace()) firstNonWS += 1
        var lastNonWS = interior.length - 1
        while (lastNonWS > firstNonWS && interior[lastNonWS].isWhitespace()) lastNonWS -= 1
        if (lastNonWS <= firstNonWS || interior[firstNonWS] != '"' || interior[lastNonWS] != '"') return false
        return findClosingQuote(interior, firstNonWS + 1) == lastNonWS
    }

    private fun findFirstBoundaryClose(chars: String, start: Int, closeChar: Char, respectQuotes: Boolean): Int? {
        var i = start
        var inQuotes = false
        while (i < chars.length) {
            if (respectQuotes && chars[i] == '"') {
                inQuotes = !inQuotes
            } else if ((!respectQuotes || !inQuotes) && chars[i] == closeChar && isValidPostVertexBoundary(chars, i + 1)) {
                return i
            }
            i += 1
        }
        return null
    }

    private fun hasExplicitEdgeOrSeparator(chars: String, index: Int): Boolean {
        val i = skipPostVertexModifiersAndSpaces(chars, index)
        return i < chars.length && isEdgeOrSeparatorAt(chars, i)
    }

    private fun isValidPostVertexBoundary(chars: String, index: Int): Boolean {
        val i = skipPostVertexModifiersAndSpaces(chars, index)
        return i >= chars.length || isEdgeOrSeparatorAt(chars, i)
    }

    private fun isEdgeOrSeparatorAt(chars: String, index: Int): Boolean =
        chars[index] == '&' ||
            chars[index] == ';' ||
            matchFlowchartDirectLink(chars, index, allowLeadingEndpoint = true) != null ||
            matchFlowchartInlineEdge(chars, index, allowLeadingEndpoint = true) != null

    private fun findBalancedClose(
        chars: String,
        openIndex: Int,
        openChar: Char,
        closeChar: Char,
        respectQuotes: Boolean = true,
    ): Int? {
        var depth = 1
        var i = openIndex + 1
        var inQuotes = false
        while (i < chars.length) {
            val ch = chars[i]
            if (respectQuotes && ch == '"') {
                inQuotes = !inQuotes
            } else if (!respectQuotes || !inQuotes) {
                if (ch == openChar) {
                    depth += 1
                } else if (ch == closeChar) {
                    depth -= 1
                    if (depth == 0) return i
                }
            }
            i += 1
        }
        return null
    }

    private fun scanPostVertexModifiers(chars: String, index: Int): Int {
        var i = index
        if (i + 1 < chars.length && chars[i] == '@' && chars[i + 1] == '{') {
            val closeProps = findBalancedClose(chars, i + 1, '{', '}')
            if (closeProps != null) i = closeProps + 1
        }
        if (i + 2 < chars.length && chars[i] == ':' && chars[i + 1] == ':' && chars[i + 2] == ':') {
            i += 3
            while (i < chars.length && isFlowchartSimpleIDChar(chars[i])) i += 1
        }
        return i
    }

    private fun skipPostVertexModifiersAndSpaces(chars: String, index: Int): Int {
        var i = scanPostVertexModifiers(chars, index)
        while (i < chars.length && isSpaceOrTab(chars[i])) i += 1
        return i
    }

    private fun findClosingQuote(chars: String, start: Int): Int? {
        val index = chars.indexOf('"', start)
        return if (index >= 0) index else null
    }

    private fun repairFlowchartNodeLabel(openDelim: String, inner: String): String {
        val slashShape = openDelim == "[/" || openDelim == "[\\"
        val first = inner.firstOrNull()
        val ambiguousLeading = when (openDelim) {
            "[" -> first == '/' || first == '\\' || first == '(' || first == '['
            "(" -> first == '(' || first == '[' || first == '-'
            "{" -> first == '{'
            else -> false
        }
        return repairFlowchartLabelText(inner, forceQuote = ambiguousLeading, forceQuoteForSlashes = slashShape)
    }

    private fun repairFlowchartLabelText(inner: String, forceQuote: Boolean = false, forceQuoteForSlashes: Boolean = false): String {
        fixAlreadyQuoted(trimWS(inner))?.let { return it }
        val needsQuotes = forceQuote ||
            inner.any { isFlowchartLabelHostileChar(it) } ||
            (forceQuoteForSlashes && (inner.contains('/') || inner.contains('\\')))
        if (!needsQuotes) return inner
        return "\"${escapeFlowchartQuotes(inner)}\""
    }

    private fun isFlowchartLabelHostileChar(ch: Char): Boolean = ch in "()[]{}|\"@:<>;"

    private fun isSubgraphHostileChar(ch: Char): Boolean =
        isFlowchartLabelHostileChar(ch) || ch == '/' || ch == '\\' || ch == ',' || ch == '=' || ch == '~'

    /**
     * Inner quotes become `#quot;`; an escaping backslash goes only when the backslashes before
     * the quote are odd in number (`\"` → `#quot;`, `\\"` → `\\#quot;`).
     */
    private fun escapeFlowchartQuotes(text: String): String {
        if (!text.contains('"')) return text
        val out = StringBuilder(text.length + 12)
        var i = 0
        while (i < text.length) {
            if (text[i] == '\\') {
                val runStart = i
                while (i < text.length && text[i] == '\\') i += 1
                val runLen = i - runStart
                if (i < text.length && text[i] == '"') {
                    val keepSlashes = if (runLen % 2 == 0) runLen else runLen - 1
                    repeat(keepSlashes) { out.append('\\') }
                    out.append("#quot;")
                    i += 1
                } else {
                    repeat(runLen) { out.append('\\') }
                }
            } else if (text[i] == '"') {
                out.append("#quot;")
                i += 1
            } else {
                out.append(text[i])
                i += 1
            }
        }
        return out.toString()
    }

    /**
     * The quoted string normalized when [trimmed] is already wrapped in `"..."`, inner quotes
     * escaped as `#quot;` (not inside a `` "`...`" `` Markdown string).
     */
    private fun fixAlreadyQuoted(trimmed: String): String? {
        if (trimmed.length < 2 || trimmed.first() != '"' || trimmed.last() != '"') return null
        val interior = trimmed.substring(1, trimmed.length - 1)
        if (interior.isNotEmpty() && interior.first() == '`' && interior.last() == '`') return trimmed
        if (!interior.contains('"')) return trimmed
        return "\"${escapeFlowchartQuotes(interior)}\""
    }
}