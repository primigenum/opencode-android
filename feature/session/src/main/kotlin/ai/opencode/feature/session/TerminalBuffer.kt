package ai.opencode.feature.session

/**
 * A bounded terminal screen for a PTY's raw output: applies the control sequences a shell emits
 * and keeps only what a person would see. Appends may split a sequence anywhere; the parser state,
 * current line and column survive between chunks.
 */
class TerminalBuffer(
    maxLines: Int = 2000,
    maxLineLength: Int = 4096,
) {
    private val lineLimit = maxLines.coerceAtLeast(1)
    private val lineLengthLimit = maxLineLength.coerceAtLeast(1)
    private val lines = mutableListOf(StringBuilder())
    private var column = 0
    private var state = EscapeState.Text
    private val parameters = StringBuilder()

    fun append(chunk: String) {
        for (char in chunk) consume(char)
    }

    /** The visible lines, newest last, without trailing blanks. */
    fun lines(): List<String> = lines.map { it.toString().trimEnd(' ') }

    fun text(): String = lines().joinToString("\n")

    private fun consume(char: Char) {
        when (state) {
            EscapeState.Text -> text(char)
            EscapeState.Escape -> escape(char)
            EscapeState.Csi -> csi(char)
            EscapeState.Osc -> osc(char)
            EscapeState.OscEscape -> state = if (char == '\\') EscapeState.Text else EscapeState.Osc
            EscapeState.Charset -> state = EscapeState.Text
        }
    }

    private fun text(char: Char) {
        when (char) {
            '\u001B' -> state = EscapeState.Escape
            '\n' -> newLine()
            '\r' -> column = 0
            '\b' -> if (column > 0) column -= 1
            '\t' -> tab()
            '\u0007', '\u0000', '\u007F' -> Unit
            else -> if (char >= ' ') write(char)
        }
    }

    private fun escape(char: Char) {
        state = EscapeState.Text
        when (char) {
            '[' -> {
                parameters.clear()
                state = EscapeState.Csi
            }
            ']' -> state = EscapeState.Osc
            '(', ')', '#' -> state = EscapeState.Charset
            'c' -> clearScreen()
        }
    }

    private fun csi(char: Char) {
        when {
            char in '\u0030'..'\u003F' || char in '\u0020'..'\u002F' -> parameters.append(char)
            char in '@'..'~' -> {
                val mode = parameters.toString().toIntOrNull()
                when (char) {
                    'J' -> eraseDisplay(mode)
                    'K' -> eraseLine(mode)
                }
                parameters.clear()
                state = EscapeState.Text
            }
            else -> {
                state = EscapeState.Text
                consume(char)
            }
        }
    }

    private fun osc(char: Char) {
        when (char) {
            '\u0007' -> state = EscapeState.Text
            '\u001B' -> state = EscapeState.OscEscape
        }
    }

    private fun eraseDisplay(mode: Int?) {
        when (mode) {
            1 -> {
                for (index in 0 until lines.lastIndex) lines[index].setLength(0)
                blankPrefix(column + 1)
            }
            2, 3 -> clearScreen()
            else -> {
                if (column < lines.last().length) lines.last().setLength(column)
            }
        }
    }

    private fun eraseLine(mode: Int?) {
        when (mode) {
            1 -> blankPrefix(column + 1)
            2 -> lines.last().setLength(0)
            else -> {
                if (column < lines.last().length) lines.last().setLength(column)
            }
        }
    }

    private fun blankPrefix(count: Int) {
        val line = lines.last()
        for (index in 0 until minOf(count, line.length)) line.setCharAt(index, ' ')
    }

    private fun write(char: Char) {
        if (column >= lineLengthLimit) return
        val line = lines.last()
        while (line.length < column) line.append(' ')
        if (column < line.length) line.setCharAt(column, char) else line.append(char)
        column += 1
    }

    private fun tab() {
        val stop = (column / 8 + 1) * 8
        while (column < stop && column < lineLengthLimit) write(' ')
    }

    private fun newLine() {
        lines.add(StringBuilder())
        column = 0
        while (lines.size > lineLimit) lines.removeAt(0)
    }

    private fun clearScreen() {
        lines.clear()
        lines.add(StringBuilder())
        column = 0
    }

    private enum class EscapeState { Text, Escape, Csi, Osc, OscEscape, Charset }
}
