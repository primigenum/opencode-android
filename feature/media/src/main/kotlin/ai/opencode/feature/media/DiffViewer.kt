package ai.opencode.feature.media

import ai.opencode.core.R as CoreR
import ai.opencode.core.ui.OpenCodeColors
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeIconButton
import ai.opencode.core.ui.OpenCodeSearchField
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

enum class DiffDisplayMode { Unified, Split }

/**
 * The transcript's full diff viewer: unified or split, added/removed counts, search with
 * highlighted current match, and line/range selection that sends a quote to the composer.
 */
@Composable
fun DiffViewerView(
    path: String,
    document: DiffDocument,
    quoteLabel: String,
    onQuote: (String) -> Unit,
    modifier: Modifier = Modifier,
    limit: Int = Int.MAX_VALUE,
    wraps: Boolean = true,
) {
    val colors = OpenCodeTheme.colors
    var mode by remember(document, path) { mutableStateOf(DiffDisplayMode.Unified) }
    var searchVisible by remember(document, path) { mutableStateOf(false) }
    var query by remember(document, path) { mutableStateOf("") }
    var currentMatch by remember(document, path) { mutableStateOf(0) }
    var anchor by remember(document, path) { mutableStateOf<Int?>(null) }
    var focus by remember(document, path) { mutableStateOf<Int?>(null) }
    val visibleCount = limit.coerceIn(0, document.rows.size)
    val visibleDocument = remember(document, visibleCount) {
        if (visibleCount == document.rows.size) document else document.copy(rows = document.rows.subList(0, visibleCount))
    }
    val matches = remember(document, query, visibleCount) { DiffSearch.matches(document, query, visibleCount) }
    val currentIndex = if (matches.isEmpty()) -1 else currentMatch.coerceIn(0, matches.lastIndex)
    val activeMatch = matches.getOrNull(currentIndex)
    val selectionRange = if (anchor != null && focus != null) minOf(anchor!!, focus!!)..maxOf(anchor!!, focus!!) else null
    val quoteText = selectionRange?.let { document.quoteText(path, it) }
    fun clearSelection() {
        anchor = null
        focus = null
    }
    fun tapRow(index: Int) {
        val start = anchor
        if (start == null) {
            anchor = index
            focus = index
        } else if (anchor == focus && start == index) {
            clearSelection()
        } else {
            focus = index
        }
    }
    val monospace = OpenCodeTextStyles.footnote.copy(fontFamily = OpenCodeFonts.monospace)
    Column(modifier.testTag("diff-viewer")) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            FilterChip(
                selected = mode == DiffDisplayMode.Unified,
                onClick = { mode = DiffDisplayMode.Unified },
                label = { Text(stringResource(R.string.media_diff_unified), maxLines = 1) },
                modifier = Modifier.testTag("diff-mode-unified"),
            )
            FilterChip(
                selected = mode == DiffDisplayMode.Split,
                onClick = { mode = DiffDisplayMode.Split },
                label = { Text(stringResource(R.string.media_diff_split), maxLines = 1) },
                modifier = Modifier.testTag("diff-mode-split"),
            )
            Spacer(Modifier.weight(1f))
            Text("+${document.added}", style = monospace, color = colors.diffAddedText, modifier = Modifier.testTag("diff-count-added"))
            Text("-${document.removed}", style = monospace, color = colors.diffRemovedText, modifier = Modifier.testTag("diff-count-removed"))
            OpenCodeIconButton(
                symbol = SFSymbol.Magnifyingglass,
                contentDescription = stringResource(CoreR.string.common_search),
                onClick = {
                    searchVisible = !searchVisible
                    if (!searchVisible) query = ""
                },
                modifier = Modifier.testTag("diff-search-toggle"),
            )
        }
        if (searchVisible) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OpenCodeSearchField(
                    value = query,
                    onValueChange = {
                        query = it
                        currentMatch = 0
                    },
                    placeholder = stringResource(CoreR.string.common_search),
                    modifier = Modifier.weight(1f).testTag("diff-search-field"),
                )
                // The counter shares the field's row so the transcript never shifts while typing.
                if (query.isNotEmpty()) {
                    Text(
                        if (matches.isEmpty()) stringResource(R.string.media_diff_no_matches) else "${currentIndex + 1}/${matches.size}",
                        Modifier.padding(horizontal = 6.dp).testTag("diff-search-status"),
                        style = OpenCodeTextStyles.footnote,
                        color = colors.secondaryText,
                        maxLines = 1,
                    )
                }
                OpenCodeIconButton(
                    symbol = SFSymbol.ChevronUp,
                    contentDescription = stringResource(R.string.media_diff_previous_match),
                    onClick = { currentMatch = DiffSearch.previous(currentIndex, matches.size) },
                    modifier = Modifier.testTag("diff-search-previous"),
                    enabled = matches.isNotEmpty(),
                )
                OpenCodeIconButton(
                    symbol = SFSymbol.ChevronDown,
                    contentDescription = stringResource(R.string.media_diff_next_match),
                    onClick = { currentMatch = DiffSearch.next(currentIndex, matches.size) },
                    modifier = Modifier.testTag("diff-search-next"),
                    enabled = matches.isNotEmpty(),
                )
            }
        }
        if (selectionRange != null && quoteText != null) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    quoteText.substringBefore('\n'),
                    Modifier.weight(1f),
                    style = OpenCodeTextStyles.footnote,
                    color = colors.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(onClick = {
                    onQuote(quoteText)
                    clearSelection()
                }, modifier = Modifier.testTag("diff-quote")) {
                    Text(quoteLabel, maxLines = 1)
                }
                OpenCodeIconButton(
                    symbol = SFSymbol.Xmark,
                    contentDescription = stringResource(CoreR.string.common_close),
                    onClick = ::clearSelection,
                    modifier = Modifier.testTag("diff-clear-selection"),
                )
            }
        }
        if (document.notice != null) {
            Text(
                document.notice,
                Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp).testTag("diff-notice"),
                style = monospace,
                color = colors.secondaryText,
            )
        }
        if (visibleCount == 0) {
            if (document.notice == null) {
                Text(
                    stringResource(R.string.media_diff_empty),
                    Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp).testTag("diff-empty"),
                    style = OpenCodeTextStyles.footnote,
                    color = colors.secondaryText,
                )
            }
            return@Column
        }
        when (mode) {
            DiffDisplayMode.Unified -> {
                for (index in 0 until visibleCount) {
                    UnifiedRow(
                        index = index,
                        row = visibleDocument.rows[index],
                        colors = colors,
                        wraps = wraps,
                        selected = selectionRange?.contains(index) == true,
                        matches = matches.filter { it.rowIndex == index },
                        activeMatch = activeMatch,
                        onTap = { tapRow(index) },
                    )
                }
            }
            DiffDisplayMode.Split -> {
                val split = remember(visibleDocument) { visibleDocument.splitRows() }
                for (row in split) {
                    when (row) {
                        is DiffDocument.SplitRow.Hunk -> Text(
                            row.text,
                            Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                            style = monospace,
                            color = colors.secondaryText,
                            maxLines = if (wraps) Int.MAX_VALUE else 1,
                            overflow = if (wraps) TextOverflow.Clip else TextOverflow.Ellipsis,
                        )
                        is DiffDocument.SplitRow.Lines -> Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                            SplitCellView(
                                row.left,
                                Modifier.weight(1f),
                                colors,
                                wraps,
                                selectionRange,
                                matches,
                                activeMatch,
                                ::tapRow,
                            )
                            Box(Modifier.width(0.5.dp).fillMaxHeight().background(colors.border))
                            SplitCellView(
                                row.right,
                                Modifier.weight(1f),
                                colors,
                                wraps,
                                selectionRange,
                                matches,
                                activeMatch,
                                ::tapRow,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun fillFor(kind: DiffPreviewLines.Kind, colors: OpenCodeColors): Color = when (kind) {
    DiffPreviewLines.Kind.Added -> colors.diffAddedFill
    DiffPreviewLines.Kind.Removed -> colors.diffRemovedFill
    DiffPreviewLines.Kind.Context, DiffPreviewLines.Kind.Hunk -> Color.Transparent
}

private fun textFor(kind: DiffPreviewLines.Kind, colors: OpenCodeColors): Color = when (kind) {
    DiffPreviewLines.Kind.Added -> colors.diffAddedText
    DiffPreviewLines.Kind.Removed -> colors.diffRemovedText
    DiffPreviewLines.Kind.Context -> colors.text
    DiffPreviewLines.Kind.Hunk -> colors.secondaryText
}

private fun markerFor(kind: DiffPreviewLines.Kind): String = when (kind) {
    DiffPreviewLines.Kind.Added -> "+"
    DiffPreviewLines.Kind.Removed -> "-"
    DiffPreviewLines.Kind.Context -> " "
    DiffPreviewLines.Kind.Hunk -> ""
}

@Composable
private fun UnifiedRow(
    index: Int,
    row: DiffDocument.Row,
    colors: OpenCodeColors,
    wraps: Boolean,
    selected: Boolean,
    matches: List<DiffSearch.Match>,
    activeMatch: DiffSearch.Match?,
    onTap: () -> Unit,
) {
    val monospace = OpenCodeTextStyles.footnote.copy(fontFamily = OpenCodeFonts.monospace)
    if (row.kind == DiffPreviewLines.Kind.Hunk) {
        Text(
            row.text,
            Modifier.fillMaxWidth().padding(horizontal = 6.dp),
            style = monospace,
            color = colors.secondaryText,
            maxLines = if (wraps) Int.MAX_VALUE else 1,
            overflow = if (wraps) TextOverflow.Clip else TextOverflow.Ellipsis,
        )
        return
    }
    val clickable = Modifier
        .clickable(onClick = onTap)
        .semantics { this.selected = selected }
    val rowModifier = Modifier
        .fillMaxWidth()
        .testTag("diff-row-$index")
        .background(fillFor(row.kind, colors))
        .then(if (selected) Modifier.background(colors.selection.copy(alpha = 0.22f)) else Modifier)
        .then(clickable)
        .padding(horizontal = 6.dp)
    Row(rowModifier) {
        Text(
            row.anchorLine?.toString() ?: "",
            Modifier.width(30.dp),
            style = monospace,
            color = colors.tertiaryText,
            textAlign = TextAlign.End,
            maxLines = 1,
        )
        Text(
            markerFor(row.kind),
            Modifier.width(12.dp),
            style = monospace,
            color = textFor(row.kind, colors),
            maxLines = 1,
        )
        HighlightedLine(
            row = row,
            colors = colors,
            wraps = wraps,
            matches = matches,
            activeMatch = activeMatch,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun SplitCellView(
    cell: DiffDocument.SplitCell?,
    modifier: Modifier,
    colors: OpenCodeColors,
    wraps: Boolean,
    selectionRange: IntRange?,
    matches: List<DiffSearch.Match>,
    activeMatch: DiffSearch.Match?,
    onTap: (Int) -> Unit,
) {
    if (cell == null) {
        Spacer(modifier)
        return
    }
    val monospace = OpenCodeTextStyles.footnote.copy(fontFamily = OpenCodeFonts.monospace)
    if (cell.kind == DiffPreviewLines.Kind.Hunk) {
        Text(cell.text, modifier.padding(horizontal = 6.dp), style = monospace, color = colors.secondaryText)
        return
    }
    val selected = selectionRange?.contains(cell.rowIndex) == true
    val row = DiffDocument.Row(cell.kind, cell.text, oldLine = cell.line, newLine = cell.line)
    Row(
        modifier
            .background(fillFor(cell.kind, colors))
            .then(if (selected) Modifier.background(colors.selection.copy(alpha = 0.22f)) else Modifier)
            .clickable { onTap(cell.rowIndex) }
            .semantics { this.selected = selected }
            .padding(horizontal = 4.dp),
    ) {
        Text(
            cell.line?.toString() ?: "",
            Modifier.width(28.dp).padding(end = 4.dp),
            style = monospace,
            color = colors.tertiaryText,
            textAlign = TextAlign.End,
            maxLines = 1,
        )
        HighlightedLine(
            row = row,
            colors = colors,
            wraps = wraps,
            matches = matches.filter { it.rowIndex == cell.rowIndex },
            activeMatch = activeMatch,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun HighlightedLine(
    row: DiffDocument.Row,
    colors: OpenCodeColors,
    wraps: Boolean,
    matches: List<DiffSearch.Match>,
    activeMatch: DiffSearch.Match?,
    modifier: Modifier = Modifier,
) {
    val spoken = when (row.kind) {
        DiffPreviewLines.Kind.Added -> stringResource(R.string.media_diff_added_description, row.text)
        DiffPreviewLines.Kind.Removed -> stringResource(R.string.media_diff_removed_description, row.text)
        else -> row.text
    }
    val highlighted = buildHighlighted(row.text, matches, activeMatch, colors)
    Text(
        highlighted,
        modifier.semantics { contentDescription = spoken },
        style = OpenCodeTextStyles.footnote.copy(fontFamily = OpenCodeFonts.monospace),
        color = textFor(row.kind, colors),
        maxLines = if (wraps) Int.MAX_VALUE else 1,
        overflow = if (wraps) TextOverflow.Clip else TextOverflow.Ellipsis,
    )
}

private fun buildHighlighted(
    text: String,
    matches: List<DiffSearch.Match>,
    activeMatch: DiffSearch.Match?,
    colors: OpenCodeColors,
): AnnotatedString {
    if (matches.isEmpty()) return AnnotatedString(text)
    return buildAnnotatedString {
        var cursor = 0
        for (match in matches) {
            if (match.start < cursor || match.end > text.length) continue
            if (match.start > cursor) append(text.substring(cursor, match.start))
            val style = if (match == activeMatch) {
                SpanStyle(background = colors.focusRing.copy(alpha = 0.75f), color = colors.canvas)
            } else {
                SpanStyle(background = colors.focusRing.copy(alpha = 0.35f))
            }
            withStyle(style) { append(text.substring(match.start, match.end)) }
            cursor = match.end
        }
        if (cursor < text.length) append(text.substring(cursor))
    }
}
