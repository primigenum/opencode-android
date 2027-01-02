package ai.opencode.feature.transcript.markdown

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.transcript.markdown.OpenCodeMarkdownBlock.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test

class MarkdownTableTests {
    @get:Rule val isolation = TestIsolationRule()

    private fun split(line: String): List<String> = OpenCodeMarkdownBlock.splitTableCells(line)

    @Test fun pipeTableKeepsInlineCodePipesAndSurroundingBoldIntact() {
        val markdown = "| You said | Say this |\n|---|---|\n" +
            "| \"that quirk...\" | **\"The Johnson–Lindenstrauss lemma (a consequence of concentration of measure): in `d` dimensions, " +
            "the number of unit vectors you can pack with `|dot(u, v)| ≤ ε` grows exponentially in `d`.\"** |"

        val blocks = OpenCodeMarkdownBlock.blocks(markdown, inlineCache = null)
        assertEquals(1, blocks.size)
        val table = blocks.single().kind as? Kind.Table ?: return fail("Expected a table block")
        assertEquals(listOf("You said", "Say this"), table.header.map { it.text })
        assertEquals(1, table.rows.size)
        assertEquals(2, table.rows[0].size)
        assertEquals("\"that quirk...\"", table.rows[0][0].text)

        val second = table.rows[0][1]
        val expectedPlain = "\"The Johnson–Lindenstrauss lemma (a consequence of concentration of measure): in d dimensions, " +
            "the number of unit vectors you can pack with |dot(u, v)| ≤ ε grows exponentially in d.\""
        assertEquals(expectedPlain, second.text)
        assertFalse(second.text.contains("**"))
        assertFalse(second.text.contains("`"))

        val boldRuns = second.runs.filter { it.strong }
        assertTrue(boldRuns.isNotEmpty())
        assertEquals(expectedPlain, boldRuns.joinToString("") { it.text })
        assertEquals(listOf("d", "|dot(u, v)| ≤ ε", "d"), second.runs.filter { it.code }.map { it.text })

        // Streaming with InlineCache matches fresh parsing at every character boundary.
        val cache = OpenCodeMarkdownBlock.InlineCache()
        var previous = emptyList<OpenCodeMarkdownBlock>()
        for (length in 0..markdown.length) {
            val prefix = markdown.substring(0, length)
            val fresh = OpenCodeMarkdownBlock.blocks(prefix, inlineCache = null)
            previous = OpenCodeMarkdownBlock.blocks(prefix, inlineCache = cache, reusing = previous)
            assertEquals(fresh, previous)
        }

        // Live streaming with the tail heal never leaks raw `**` or splits into 3 columns
        // while typing through `|dot(u, v)| ≤ ε`.
        val stream = MarkdownStream(inlineCache = null)
        val startOffset = markdown.indexOf("**\"The") + 6
        for (length in startOffset..markdown.length) {
            val prefix = markdown.substring(0, length)
            val liveBlocks = stream.update(prefix, streaming = length < markdown.length)
            val liveTable = liveBlocks.firstOrNull()?.kind as? Kind.Table ?: return fail("Expected live table row at prefix length $length")
            val liveRow = liveTable.rows.firstOrNull() ?: return fail("Expected live table row at prefix length $length")
            assertEquals("Unexpected column split at prefix length $length: $prefix", 2, liveRow.size)
            val cellText = liveRow[1].text
            assertFalse("Raw ** leaked while streaming at length $length: $cellText", cellText.contains("**"))
            assertFalse("Raw backtick leaked while streaming at length $length: $cellText", cellText.contains("`"))
        }
    }

    @Test fun splitTableCellsHandlesCodeSpansEscapesMathAndEmptyCells() {
        // Multi-backtick code spans, GFM §4.10 escaped `\|` inside code spans, and unclosed backticks.
        assertEquals(listOf("``a | b``", "c"), split("| ``a | b`` | c |"))
        assertEquals(listOf("``a `|` b``", "c"), split("| ``a `|` b`` | c |"))
        assertEquals(listOf("`a | b`", "c"), split("""| `a \| b` | c |"""))
        assertEquals(listOf("``a | b``", "c"), split("""| ``a \| b`` | c |"""))
        assertEquals(listOf("`unclosed", "b"), split("| `unclosed | b |"))
        assertEquals(listOf("``unclosed", "b`", "c"), split("| ``unclosed | b` | c |"))
        assertEquals(listOf("`unclosed", "``a | b``", "c"), split("| `unclosed | ``a | b`` | c |"))
        assertEquals(listOf("""\`a""", "b`"), split("""| \`a | b` |"""))
        assertEquals(listOf("""\\`a | b`"""), split("""| \\`a | b` |"""))
        assertEquals(listOf("""`\`""", "b"), split("""| `\` | b |"""))

        // Escaped pipes and even/odd backslash runs outside code spans.
        assertEquals(listOf("a | b", "c"), split("""| a \| b | c |"""))
        assertEquals(listOf("""a \\""", "b"), split("""| a \\| b |"""))
        assertEquals(listOf("""a \\| b""", "c"), split("""| a \\\| b | c |"""))
        assertEquals(listOf("a |"), split("""| a \|"""))
        assertEquals(listOf("""a \\"""), split("""| a \\|"""))

        // Inline math spans stay intact across all delimiters (including spaced `$$ … $$` and trailing punctuation).
        assertEquals(listOf("""${'$'}|dot(u, v)| \le \varepsilon${'$'}""", "ok"), split("""| ${'$'}|dot(u, v)| \le \varepsilon${'$'} | ok |"""))
        assertEquals(listOf("""\(|x| + |y|\)""", "ok"), split("""| \(|x| + |y|\) | ok |"""))
        assertEquals(listOf("$$|x| + |y|$$", "ok"), split("| $$|x| + |y|$$ | ok |"))
        assertEquals(listOf("$$ |x| + |y| $$", "ok"), split("| $$ |x| + |y| $$ | ok |"))
        assertEquals(listOf("""${'$'}\|v\|_2 \le 1${'$'}""", "norm"), split("""| ${'$'}\|v\|_2 \le 1${'$'} | norm |"""))
        assertEquals(listOf("\$|x|\$'s", "ok"), split("| \$|x|\$'s | ok |"))
        assertEquals(listOf("\$", "A", "\$B", "ok"), split("| \$|A|\$B | ok |"))
        assertEquals(listOf("\$|x|\$", "\$|y|\$"), split("|\$|x|\$|\$|y|\$|"))
        assertEquals(listOf("\$P(A | B)\$", "\$Q(C)\$"), split("|\$P(A | B)\$|\$Q(C)\$|"))
        assertEquals(listOf("\$P(A | B)\$", "\$HOME"), split("|\$P(A | B)\$|\$HOME|"))
        assertEquals(listOf("$$ |x| + |y| $$", "$$"), split("| $$ |x| + |y| $$ | $$ |"))
        assertEquals(listOf("$$ P(A | B) $$", "$$ Q(C) $$"), split("| $$ P(A | B) $$ | $$ Q(C) $$ |"))
        assertEquals(listOf("**\$|x|\$**", "**\$**"), split("| **\$|x|\$** | **\$** |"))
        assertEquals(listOf("\$P(A | B)\$/\$Q(C)\$", "ok"), split("| \$P(A | B)\$/\$Q(C)\$ | ok |"))
        assertEquals(listOf("\$|\$", "divides"), split("| \$|\$ | divides |"))
        assertEquals(listOf("\$||\$", "parallel"), split("| \$||\$ | parallel |"))
        assertEquals(listOf("\$|x|^*\$", "dual"), split("| \$|x|^*\$ | dual |"))
        assertEquals(listOf("""\(a \\) | b\)""", "ok"), split("""| \(a \\) | b\) | ok |"""))

        // Currency, price tiers, formatted math in a later cell, and unclosed delimiters still split.
        assertEquals(listOf("\$5", "\$10"), split("| \$5 | \$10 |"))
        assertEquals(listOf("\$5", "\$10"), split("|\$5|\$10|"))
        assertEquals(listOf("\$5", "\$x\$"), split("|\$5|\$x\$|"))
        assertEquals(listOf("\$5", "\$(x)\$"), split("|\$5|\$(x)\$|"))
        assertEquals(listOf("\$5", "\$|x|\$"), split("|\$5|\$|x|\$|"))
        assertEquals(listOf("\$5", "\$-x\$"), split("|\$5|\$-x\$|"))
        assertEquals(listOf("\$5", "\$|x|\$"), split("| \$5 | \$|x|\$ |"))
        assertEquals(listOf("\$5", "**\$x\$**"), split("| \$5 | **\$x\$** |"))
        assertEquals(listOf("Pro (\$20)", "Runs in **\$O(n)\$**"), split("| Pro (\$20) | Runs in **\$O(n)\$** |"))
        assertEquals(listOf("\$5", "(\$x\$)"), split("| \$5 | (\$x\$) |"))
        assertEquals(listOf("\$5", "See (\$x\$)"), split("| \$5 | See (\$x\$) |"))
        assertEquals(listOf("\$", "\$"), split("|\$|\$|"))
        assertEquals(listOf("$$", "$$"), split("|$$|$$|"))
        assertEquals(listOf("**\$**", "**\$**"), split("| **\$** | **\$** |"))
        assertEquals(listOf("**$$**", "**$$**"), split("| **$$** | **$$** |"))
        assertEquals(listOf("Mid", "$$", "$$$"), split("| Mid | $$ | $$$ |"))
        assertEquals(listOf("$$$", "Luxury", "$$$"), split("| $$$ | Luxury | $$$ |"))
        assertEquals(listOf("$$", "Notes", "$$"), split("| $$ | Notes | $$ |"))
        assertEquals(listOf("Cost: $$", "Notes", "Cost: $$"), split("| Cost: $$ | Notes | Cost: $$ |"))
        assertEquals(listOf("\$5", "Notes", "**\$x\$**", "**\$y\$**"), split("| \$5 | Notes | **\$x\$** | **\$y\$** |"))
        assertEquals(listOf("\$5", "Notes", "word/\$x\$", "word/\$y\$"), split("| \$5 | Notes | word/\$x\$ | word/\$y\$ |"))
        assertEquals(listOf("\$unclosed", "b"), split("| \$unclosed | b |"))
        assertEquals(listOf("\$unclosed", "**\$x\$**"), split("| \$unclosed | **\$x\$** |"))
        assertEquals(listOf("""\(unclosed""", "b"), split("""| \(unclosed | b |"""))
        assertEquals(listOf("`echo \$x`", "`echo \$y`"), split("| `echo \$x` | `echo \$y` |"))

        // Ordinary rows, streaming partial rows, and empty cells stay unchanged.
        assertEquals(listOf("a", "", "c"), split("| a | | c |"))
        assertEquals(listOf("a", ""), split("| a | |"))
        assertEquals(listOf("", ""), split("| | |"))
        assertEquals(listOf("a", "b"), split("| a | b"))
        assertEquals(listOf("a", "b"), split("a | b"))
        assertEquals(listOf("a"), split("| a |"))
        assertEquals(listOf(""), split("||"))
        assertEquals(listOf(""), split("|"))
        assertEquals(listOf(""), split(""))
    }

    @Test fun pipeTableRendersEscapedPipesCodeSpansAndInlineMath() {
        val markdown = """
            | Case | Value |
            |---|---|
            | code-escaped | `a \| b` |
            | double-backtick | ``a | b`` |
            | escaped-pipe | a \| b |
            | double-backslash | a \\| b |
            | trailing-escaped | a \|
            | dollar-math | ${'$'}|dot(u, v)| \le \varepsilon${'$'} |
            | paren-math | \(|x| + |y|\) |
            | currency | ${'$'}5 | ${'$'}10 |
            | empty | | c |
        """.trimIndent()

        val blocks = OpenCodeMarkdownBlock.blocks(markdown, inlineCache = null)
        assertEquals(1, blocks.size)
        val table = blocks[0].kind as? Kind.Table ?: return fail("Expected a single table block")
        val rows = table.rows
        assertEquals(listOf("Case", "Value"), table.header.map { it.text })
        assertEquals(9, rows.size)

        // `a \| b` unescapes to inline code `a | b`
        assertEquals(listOf("code-escaped", "a | b"), rows[0].map { it.text })
        assertTrue(rows[0][1].runs.any { it.code })

        // ``a | b`` stays inline code `a | b`
        assertEquals(listOf("double-backtick", "a | b"), rows[1].map { it.text })
        assertTrue(rows[1][1].runs.any { it.code })

        // `a \| b` outside code spans renders literal `a | b` in one cell
        assertEquals(listOf("escaped-pipe", "a | b"), rows[2].map { it.text })

        // `| double-backslash | a \\| b |` splits after `\\`, rendering `a \` and `b`.
        // The header has two columns, so Android drops the third cell.
        assertEquals(listOf("double-backslash", """a \"""), rows[3].map { it.text })

        // Trailing `\|` is preserved as literal `|`
        assertEquals(listOf("trailing-escaped", "a |"), rows[4].map { it.text })

        // Inline `$...$` and `\(...\)` math stay intact and keep their math attributes
        assertEquals(2, rows[5].size)
        val dollarRun = rows[5][1].runs.firstOrNull { MathSyntax.Delimiter.from(it.languageIdentifier) == MathSyntax.Delimiter.Dollar }
        assertEquals("""|dot(u, v)| \le \varepsilon""", dollarRun?.text)

        assertEquals(2, rows[6].size)
        val parenRun = rows[6][1].runs.firstOrNull { MathSyntax.Delimiter.from(it.languageIdentifier) == MathSyntax.Delimiter.Parenthesis }
        assertEquals("|x| + |y|", parenRun?.text)

        // Currency `$5 | $10` splits into separate cells with no math runs
        assertEquals(listOf("currency", "\$5"), rows[7].map { it.text })
        assertTrue(rows[7][1].runs.all { MathSyntax.Delimiter.from(it.languageIdentifier) == null })

        // Empty cell stays empty
        assertEquals(listOf("empty", ""), rows[8].map { it.text })
    }

    @Test fun pipeTableMarkdownRoundTripsEscapedPipesCodeSpansAndMath() {
        val markdown = """
            | Kind | Sample |
            |---|---|
            | plain | a \| b |
            | slash | a \\\| b |
            | bold | **a \| b** |
            | code | `|dot(u, v)| ≤ ε` |
            | code-slash | `a \\| b` |
            | nested-code | ``a `|` b`` |
            | math | ${'$'}|dot(u, v)| \le \varepsilon${'$'} |
        """.trimIndent()

        val original = OpenCodeMarkdownBlock.blocks(markdown, inlineCache = null)
        val serialized = OpenCodeMarkdownBlock.markdown(original)
        val reparsed = OpenCodeMarkdownBlock.blocks(serialized, inlineCache = null)
        assertEquals(original, reparsed)
    }

    @Test fun tailHealSkipsPipesInsideCodeMathAndEscapesInTableRows() {
        assertEquals(
            "| a | b |\n|---|---|\n| x | **text `|dot(u, v)| ≤ ε` grows**",
            MarkdownTailHeal.healLastBlock("| a | b |\n|---|---|\n| x | **text `|dot(u, v)| ≤ ε` grows"),
        )
        assertEquals(
            "| a | b |\n|---|---|\n| x | **text `|dot`**",
            MarkdownTailHeal.healLastBlock("| a | b |\n|---|---|\n| x | **text `|dot"),
        )
        assertEquals(
            "| a | b |\n|---|---|\n| x | **a \\| b**",
            MarkdownTailHeal.healLastBlock("| a | b |\n|---|---|\n| x | **a \\| b"),
        )
        assertEquals(
            "| a | b |\n|---|---|\n| x | **\$|x| + |y|\$ grows**",
            MarkdownTailHeal.healLastBlock("| a | b |\n|---|---|\n| x | **\$|x| + |y|\$ grows"),
        )
    }
}