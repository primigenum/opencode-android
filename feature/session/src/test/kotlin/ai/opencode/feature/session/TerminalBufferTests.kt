package ai.opencode.feature.session

import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalBufferTests {
    @Test fun sgrAndBracketedPasteLeaveOnlyText() {
        val buffer = TerminalBuffer()
        buffer.append("\u001B[32mOK\u001B[0m \u001B[?2004h")
        assertEquals("OK", buffer.text())
    }

    @Test fun oscSequencesAreConsumedWithEitherTerminator() {
        val buffer = TerminalBuffer()
        buffer.append("\u001B]0;user@host:~/dir\u0007$ ls")
        assertEquals("$ ls", buffer.text())

        buffer.append("\n\u001B]8;;https://example.com\u001B\\link")
        assertEquals("$ ls\nlink", buffer.text())
    }

    @Test fun carriageReturnOverwritesTheCurrentLine() {
        val buffer = TerminalBuffer()
        buffer.append("Downloading 10%\rDownloading 100%\r\nDone")
        assertEquals(listOf("Downloading 100%", "Done"), buffer.lines())
    }

    @Test fun backspaceMovesTheCursorAndOverwrites() {
        val buffer = TerminalBuffer()
        buffer.append("abc\bX")
        assertEquals("abX", buffer.text())
    }

    @Test fun backspaceSpaceBackspaceErasesTheCharacter() {
        val buffer = TerminalBuffer()
        buffer.append("abc\b \b")
        assertEquals("ab", buffer.text())
    }

    @Test fun backspaceAtColumnZeroDoesNothing() {
        val buffer = TerminalBuffer()
        buffer.append("\b\bX")
        assertEquals("X", buffer.text())
    }

    @Test fun clearScreenDropsEverythingBeforeIt() {
        val buffer = TerminalBuffer()
        buffer.append("one\ntwo\u001B[2Jthree")
        assertEquals("three", buffer.text())

        buffer.append("\u001B[3J")
        assertEquals("", buffer.text())
    }

    @Test fun clearLineErasesFromTheCursorToTheEnd() {
        val buffer = TerminalBuffer()
        buffer.append("abc\rXY\u001B[K")
        assertEquals("XY", buffer.text())
    }

    @Test fun clearEntireLineLeavesItEmpty() {
        val buffer = TerminalBuffer()
        buffer.append("abc\u001B[2K")
        assertEquals("", buffer.text())
    }

    @Test fun boundedLinesKeepTheNewest() {
        val buffer = TerminalBuffer(maxLines = 3)
        buffer.append("1\n2\n3\n4")
        assertEquals(listOf("2", "3", "4"), buffer.lines())
    }

    @Test fun longLinesAreTruncatedAtTheLimit() {
        val buffer = TerminalBuffer(maxLineLength = 10)
        buffer.append("a".repeat(50))
        assertEquals("a".repeat(10), buffer.text())
    }

    @Test fun escapeSequencesCanSplitAcrossChunks() {
        val buffer = TerminalBuffer()
        buffer.append("\u001B[")
        buffer.append("32mOK\u001B[0")
        buffer.append("m!\u001B]0;title")
        buffer.append("\u0007")
        assertEquals("OK!", buffer.text())

        buffer.append("\u001B")
        buffer.append("[2Jx")
        assertEquals("x", buffer.text())
    }

    @Test fun tabStopsEveryEightColumns() {
        val buffer = TerminalBuffer()
        buffer.append("a\tb")
        assertEquals("a       b", buffer.text())
    }

    @Test fun belAndResidualNulAreIgnored() {
        val buffer = TerminalBuffer()
        buffer.append("a\u0007\u0000b")
        assertEquals("ab", buffer.text())
    }
}
