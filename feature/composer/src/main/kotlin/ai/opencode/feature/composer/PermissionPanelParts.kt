package ai.opencode.feature.composer

import ai.opencode.core.strings.localized
import ai.opencode.core.ui.OpenCodeSurfaces
import ai.opencode.core.ui.openCodeHairline
import ai.opencode.feature.media.DiffPreview
import ai.opencode.feature.media.DiffPreviewLines
import androidx.compose.material3.MaterialTheme
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.server.model.OpenCodeJSONValue
import ai.opencode.server.model.OpenCodePermissionRequest
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import ai.opencode.core.ui.OpenCodeFonts
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp

/**
 * A permission in a line or two: its tool arguments, its command flattened onto one line, the file
 * it edits (with `+N −M`), or what it reaches.
 */
data class PermissionSummary(val text: String, val isCode: Boolean) {
    companion object {
        operator fun invoke(permission: OpenCodePermissionRequest, command: String?): PermissionSummary {
            val preview = permission.filePreview
            if (preview != null) {
                val (file, patch) = preview
                val lines = patch.split("\n")
                val added = lines.count { it.startsWith("+") && !it.startsWith("+++") }
                val removed = lines.count { it.startsWith("-") && !it.startsWith("---") }
                return PermissionSummary("${lastPathComponent(file)}  +$added −$removed", isCode = false)
            }
            val arguments = permissionArguments(permission, command, PermissionArgumentLimits.Summary)
            if (arguments != null) return PermissionSummary(arguments.joinToString(", ") { it.text }, isCode = true)
            if (command != null) return PermissionSummary(flattened(command), isCode = true)
            return PermissionSummary(flattened(permission.resources.joinToString(" ")), isCode = permission.resources.isNotEmpty())
        }

        /** Every Unicode whitespace, newlines included. */
        fun flattened(text: String): String = buildString {
            var pending = false
            for (char in text) {
                if (char.isWhitespace()) {
                    pending = isNotEmpty()
                } else {
                    if (pending) append(' ')
                    pending = false
                    append(char)
                }
            }
        }
    }
}

/** How many rows show, and how many characters each key, each value and all rows joined may take. */
internal enum class PermissionArgumentLimits(val rows: Int, val key: Int, val value: Int, val total: Int) {
    Summary(rows = 6, key = 24, value = 32, total = 320),
    Preview(rows = 40, key = 64, value = 2_000, total = 8_000),
}

/** An argument, or without a [key] a command no argument states, a resource, or the count of rows left out. */
internal data class PermissionArgument(val key: String?, val value: String) {
    val text: String get() = if (key == null) value else "$key: $value"
}

/**
 * The arguments a tool call asks to run with (`metadata.input`), one escaped and bounded row each,
 * in the order the tool sent them. They replace the lone `*` resource an MCP tool asks for; the command and any other
 * resources come first. Null without arguments, or when the only one is [command] itself.
 */
internal fun permissionArguments(
    permission: OpenCodePermissionRequest,
    command: String?,
    limits: PermissionArgumentLimits = PermissionArgumentLimits.Preview,
): List<PermissionArgument>? {
    val input = permission.metadata?.get("input")?.obj
    if (input.isNullOrEmpty()) return null
    val keys = input.keys.toMutableList()
    val entries = ArrayList<Pair<String?, OpenCodeJSONValue>>()
    if (command != null) {
        if (input["command"]?.string == command) {
            if (input.size == 1) return null
            keys.remove("command")
            entries.add("command" to OpenCodeJSONValue.Str(command))
        } else {
            entries.add(null to OpenCodeJSONValue.Str(command))
        }
    }
    if (permission.resources != listOf("*")) {
        for (resource in permission.resources) entries.add(null to OpenCodeJSONValue.Str(resource))
    }
    for (key in keys) entries.add(key to input.getValue(key))

    val shown = entries.take(limits.rows)
    val names = shown.map { (key, _) -> if (key == null) null else argumentText(key, limits.key) }
    var values = shown.map { (_, value) -> argumentValue(value, limits.value) }

    // Room left for values once keys, separators, ellipses and the closing count are paid for.
    var room = limits.total - 24
    for (name in names) room -= codePoints(name.orEmpty()) + 6
    val lengths = values.map { codePoints(it) }.sorted()
    if (lengths.sum() > room) {
        // Long values split what short ones leave, so none crowds out the rest.
        for ((index, length) in lengths.withIndex()) {
            val share = room / (lengths.size - index)
            if (length > share) {
                val cap = share.coerceIn(1, limits.value)
                values = shown.map { (_, value) -> argumentValue(value, cap) }
                break
            }
            room -= length
        }
    }

    val rows = ArrayList<PermissionArgument>()
    for (index in shown.indices) rows.add(PermissionArgument(names[index], values[index]))
    val hidden = entries.size - shown.size
    if (hidden > 0) rows.add(PermissionArgument(null, localized(R.string.composer_permission_more_arguments, hidden)))
    return rows
}

private fun codePoints(text: String): Int = text.codePointCount(0, text.length)

private fun argumentValue(value: OpenCodeJSONValue, limit: Int): String {
    if (value is OpenCodeJSONValue.Str) return argumentText(value.value, limit)
    val line = ArgumentLine(limit)
    line.json(value)
    return line.finished()
}

/** The text as the tool sent it, on one line. */
private fun argumentText(text: String, limit: Int): String {
    val line = ArgumentLine(limit)
    line.text(text, quoted = false)
    return line.finished()
}

/** Line breaks, control characters and invisible formatting such as bidi overrides, spelled out. */
private fun escaped(point: Int, quoted: Boolean): String? {
    when (point) {
        '\n'.code -> return "\\n"
        '\r'.code -> return "\\r"
        '\t'.code -> return "\\t"
        '\\'.code -> return if (quoted) "\\\\" else null
        '"'.code -> return if (quoted) "\\\"" else null
    }
    return when (Character.getType(point).toByte()) {
        Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.SURROGATE ->
            "\\u{${point.toString(16).uppercase()}}"
        else -> null
    }
}

/** One line of output that stops growing at [limit] characters. */
private class ArgumentLine(private val limit: Int) {
    private val out = StringBuilder()
    private var count = 0
    private var truncated = false

    fun finished(): String = if (truncated) "$out…" else out.toString()

    fun text(source: String, quoted: Boolean) {
        var index = 0
        while (index < source.length && !truncated) {
            val point = source.codePointAt(index)
            val next = index + Character.charCount(point)
            append(escaped(point, quoted) ?: source.substring(index, next))
            index = next
        }
    }

    /** Compact JSON, written only as far as it fits. */
    fun json(value: OpenCodeJSONValue, depth: Int = 0) {
        when (value) {
            is OpenCodeJSONValue.Str -> {
                append("\"")
                text(value.value, quoted = true)
                append("\"")
            }
            is OpenCodeJSONValue.Array -> {
                if (depth >= 8) return append("…")
                append("[")
                for ((index, item) in value.values.withIndex()) {
                    if (truncated) return
                    if (index > 0) append(",")
                    json(item, depth + 1)
                }
                append("]")
            }
            is OpenCodeJSONValue.Object -> {
                if (depth >= 8) return append("…")
                append("{")
                for ((index, key) in value.values.keys.withIndex()) {
                    if (truncated) return
                    if (index > 0) append(",")
                    json(OpenCodeJSONValue.Str(key), depth + 1)
                    append(":")
                    json(value.values.getValue(key), depth + 1)
                }
                append("}")
            }
            else -> append(value.compactText)
        }
    }

    private fun append(piece: String) {
        if (truncated) return
        val size = codePoints(piece)
        if (count + size > limit) {
            truncated = true
            return
        }
        out.append(piece)
        count += size
    }
}

/** Keys set apart from values, so a value that wraps can't pass for a row. */
internal fun styledArguments(arguments: List<PermissionArgument>, keyColor: Color): AnnotatedString = buildAnnotatedString {
    for ((index, argument) in arguments.withIndex()) {
        if (index > 0) append('\n')
        if (argument.key != null) {
            withStyle(SpanStyle(color = keyColor, fontWeight = FontWeight.SemiBold)) { append("${argument.key}: ") }
        }
        append(argument.value)
    }
}

/** The path's last component; a root with a trailing slash reads `/`. */
internal fun lastPathComponent(path: String): String {
    val trimmed = path.trimEnd('/')
    if (trimmed.isEmpty()) return if (path.isEmpty()) "" else "/"
    return trimmed.substringAfterLast('/')
}

/** The permission actions' sizes. */
object RequestTunables {
    /** `requests.permission.scopeMaxHeight`: the scope list's maximum height (120…400). */
    val scopeMaxHeight = 220.dp
    /** `requests.permission.labelHeight`: the action label's height (20…44); with the button's padding, a 48 dp target. */
    val labelHeight = 30.dp
    /** `requests.permission.buttonRadius`: the actions' corner radius (6…24), the card's family rather than a capsule. */
    val buttonRadius = 8.dp
}

/** Transcript fonts and corner the request panel borrows from the app's transcript styles. */
internal object RequestTranscriptMetrics {
    /** Matches `TranscriptFonts.toolFont`: footnote, monospaced. */
    val toolFont: TextStyle get() = OpenCodeTextStyles.footnote.copy(fontFamily = OpenCodeFonts.monospace, textDirection = TextDirection.Ltr)
    /** Matches `TranscriptFonts.codeFont`: subheadline, monospaced. */
    val codeFont: TextStyle get() = OpenCodeTextStyles.subheadline.copy(fontFamily = OpenCodeFonts.monospace, textDirection = TextDirection.Ltr)
    /** Matches `TranscriptMetrics.controlCornerRadius`. */
    val controlCornerRadius = 6.dp
    /** Matches `TranscriptBandStyle.verticalPadding`: from a hairline to the content's first line box. */
    val bandVerticalPadding = 12.dp
}

/**
 * A permission action: normal height, its corners [RequestTunables.buttonRadius]. Primary is the
 * accent fill (Always Allow), secondary the desktop's neutral hairline one (Allow Once).
 */
@Composable
internal fun RequestPermissionButton(
    primary: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    val shape = RoundedCornerShape(RequestTunables.buttonRadius)
    val padding = PaddingValues(horizontal = 16.dp, vertical = 9.dp)
    val sized = modifier.heightIn(min = RequestTunables.labelHeight + 18.dp)
    if (primary) {
        Button(onClick, sized, enabled, shape = shape, colors = ButtonDefaults.buttonColors(), contentPadding = padding, content = content)
    } else {
        // The desktop's neutral button: a light neutral fill and a hairline.
        FilledTonalButton(
            onClick, sized, enabled, shape = shape,
            colors = ButtonDefaults.filledTonalButtonColors(containerColor = OpenCodeSurfaces.neutralFill, contentColor = OpenCodeTheme.colors.text),
            border = OpenCodeSurfaces.border,
            contentPadding = padding, content = content,
        )
    }
}

/**
 * Always Allow's scope, shown in full before it's given: every pattern
 * wraps, selectable, and a long list scrolls above the confirm, which stays in view.
 */
@Composable
fun PermissionScopeConfirm(save: List<String>, confirm: () -> Unit, modifier: Modifier = Modifier) {
    val colors = OpenCodeTheme.colors
    Column(modifier.width(280.dp).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            stringResource(R.string.composer_request_scope_title),
            style = OpenCodeTextStyles.footnote.copy(fontWeight = FontWeight.Medium),
            color = colors.secondaryText,
        )
        SelectionContainer(
            Modifier
                .heightIn(max = RequestTunables.scopeMaxHeight)
                .verticalScroll(rememberScrollState())
                .testTag("request-scope-list"),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                for (pattern in save) {
                    Text(pattern, style = RequestTranscriptMetrics.toolFont, color = colors.text, modifier = Modifier.fillMaxWidth())
                }
            }
        }
        RequestPermissionButton(primary = true, onClick = confirm, modifier = Modifier.fillMaxWidth().testTag("request-always-confirm")) {
            Text(
                stringResource(R.string.composer_request_always_allow),
                style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold),
                maxLines = 1,
            )
        }
    }
}

/** What a permission would do: the command as a full-width band, or the file and its diff. */
@Composable
fun PermissionPreview(permission: OpenCodePermissionRequest, command: String?, modifier: Modifier = Modifier) {
    val colors = OpenCodeTheme.colors
    val preview = permission.filePreview
    val arguments = remember(permission, command) { permissionArguments(permission, command) }
    Column(modifier.padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when {
            preview != null -> {
                SelectionContainer {
                    Text(
                        preview.first,
                        style = RequestTranscriptMetrics.codeFont,
                        color = colors.secondaryText,
                        modifier = Modifier.padding(horizontal = RequestDockMetrics.edge),
                    )
                }
                // The desktop diff block: a hairline ring around the lines.
                val shape = RoundedCornerShape(RequestTranscriptMetrics.controlCornerRadius)
                DiffPreview(
                    remember(preview.second) { DiffPreviewLines.lines(preview.second) },
                    Modifier.padding(horizontal = RequestDockMetrics.edge).clip(shape).openCodeHairline(shape),
                )
            }
            arguments != null -> {
                val shape = RoundedCornerShape(RequestTranscriptMetrics.controlCornerRadius)
                SelectionContainer {
                    Text(
                        remember(arguments, colors.secondaryText) { styledArguments(arguments, colors.secondaryText) },
                        style = RequestTranscriptMetrics.codeFont,
                        color = colors.text,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = RequestDockMetrics.edge)
                            .clip(shape)
                            .background(colors.canvas)
                            .openCodeHairline(shape)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    )
                }
            }
            command != null -> PermissionBand(command)
            permission.resources.isNotEmpty() -> PermissionBand(permission.resources.joinToString("\n"))
        }
    }
}

@Composable
private fun PermissionBand(text: String) {
    val colors = OpenCodeTheme.colors
    val styled = remember(text, colors.tertiaryText) {
        buildAnnotatedString {
            withStyle(SpanStyle(color = colors.tertiaryText)) { append("$ ") }
            append(text)
        }
    }
    val rule = colors.border
    SelectionContainer {
        Text(
            styled,
            style = RequestTranscriptMetrics.codeFont,
            color = colors.text,
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.text.copy(alpha = if (colors.isDark) 0.035f else 0.025f))
                // The hairlines overlay the band's top and bottom edges (they add no height).
                .drawWithContent {
                    drawContent()
                    val px = 1f
                    drawRect(rule, topLeft = Offset.Zero, size = Size(size.width, px))
                    drawRect(rule, topLeft = Offset(0f, size.height - px), size = Size(size.width, px))
                }
                .padding(vertical = RequestTranscriptMetrics.bandVerticalPadding, horizontal = RequestDockMetrics.edge),
        )
    }
}
