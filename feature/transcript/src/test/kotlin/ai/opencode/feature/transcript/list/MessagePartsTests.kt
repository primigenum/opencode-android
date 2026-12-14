package ai.opencode.feature.transcript.list

import ai.opencode.feature.transcript.markdown.InlineText
import ai.opencode.feature.transcript.markdown.OpenCodeMarkdownBlock
import ai.opencode.feature.transcript.markdown.OpenCodeMarkdownBlock.Kind
import ai.opencode.core.testing.TestIsolationRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class MessagePartsTests {
    @get:Rule val isolation = TestIsolationRule()

    private fun paragraph(id: Int, chars: Int = 10): OpenCodeMarkdownBlock =
        OpenCodeMarkdownBlock(id, Kind.Paragraph(InlineText.plain("p".repeat(chars))))

    private fun assertPartition(blocks: List<OpenCodeMarkdownBlock>, spans: List<MessageParts.Span>?) {
        val plan = spans ?: error("expected a split")
        var next = 0
        for (span in plan) {
            assertEquals("spans are contiguous", next, span.start)
            assertTrue("spans are never empty", span.endExclusive > span.start)
            next = span.endExclusive
        }
        assertEquals("spans cover every block", blocks.size, next)
    }

    @Test
    fun nothingSplitsBelowTheLimits() {
        assertNull(MessageParts.plan(emptyList()))
        assertNull("one part", MessageParts.plan(List(63) { paragraph(it) }))
        assertNull("a full part alone", MessageParts.plan(List(64) { paragraph(it) }))
    }

    @Test
    fun aBlockOverTheCountStartsTheNextSpan() {
        val blocks = List(65) { paragraph(it) }
        val spans = MessageParts.plan(blocks)
        assertEquals(listOf(MessageParts.Span(0, 64), MessageParts.Span(64, 65)), spans)
        assertPartition(blocks, spans)
    }

    @Test
    fun aBlockOverTheCharsStartsTheNextSpan() {
        val blocks = List(30) { paragraph(it, chars = 1_000) }
        val spans = MessageParts.plan(blocks) ?: error("expected a split")
        assertPartition(blocks, spans)
        for (span in spans) {
            assertTrue(span.endExclusive - span.start <= MessageParts.maxBlocks)
            val chars = blocks.subList(span.start, span.endExclusive).sumOf(MessageParts::blockChars)
            assertTrue("part chars $chars", chars <= MessageParts.maxChars)
        }
        assertEquals(2, spans.size)
    }

    @Test
    fun oneOversizedBlockGoesAloneAndTheRestStaysBounded() {
        val blocks = listOf(paragraph(0, 10), paragraph(1, 20_000), paragraph(2, 10), paragraph(3, 10))
        val spans = MessageParts.plan(blocks) ?: error("expected a split")
        assertPartition(blocks, spans)
        assertEquals(MessageParts.Span(0, 1), spans[0])
        assertEquals("the oversized block alone", MessageParts.Span(1, 2), spans[1])
        assertTrue(spans.drop(2).all { blocks.subList(it.start, it.endExclusive).sumOf(MessageParts::blockChars) <= MessageParts.maxChars })
        assertEquals(4, spans.last().endExclusive)
    }

    @Test
    fun blockCharsReadsEachKind() {
        val code = OpenCodeMarkdownBlock.blocks("```kotlin\nval x = 1\n```", inlineCache = null).single()
        val math = OpenCodeMarkdownBlock(0, Kind.Math(OpenCodeMarkdownBlock.MathBlock("x + y", "\$\$x+y\$\$")))
        val table = OpenCodeMarkdownBlock(
            0,
            Kind.Table(
                header = listOf(InlineText.plain("hh")),
                rows = listOf(listOf(InlineText.plain("cell"), InlineText.plain("x"))),
                alignments = listOf(OpenCodeMarkdownBlock.TableAlignment.Left, OpenCodeMarkdownBlock.TableAlignment.Right),
            ),
        )
        assertEquals(8, MessageParts.blockChars(paragraph(0, 8)))
        assertEquals(8, MessageParts.blockChars(OpenCodeMarkdownBlock(0, Kind.Heading(2, InlineText.plain("heading!")))))
        assertEquals("val x = 1".length, MessageParts.blockChars(code))
        assertEquals("x + y".length, MessageParts.blockChars(math))
        assertEquals(2 + 4 + 1, MessageParts.blockChars(table))
        assertEquals(0, MessageParts.blockChars(OpenCodeMarkdownBlock(0, Kind.Divider)))
        assertEquals(0, MessageParts.blockChars(OpenCodeMarkdownBlock(0, Kind.Image("alt", "source"))))
        assertEquals(0, MessageParts.blockChars(OpenCodeMarkdownBlock(0, Kind.Mermaid("graph TD;"))))
        assertEquals(0, MessageParts.blockChars(OpenCodeMarkdownBlock(0, Kind.Files(emptyList()))))
        assertEquals(0, MessageParts.blockChars(OpenCodeMarkdownBlock(0, Kind.PullRequest("t", "https://github.com/a/b/pull/1"))))
    }

    @Test
    fun sliceTakesThePartsBlocks() {
        val blocks = List(5) { paragraph(it) }
        assertEquals(blocks, MessageParts.slice(blocks, null))
        val part = MessagePart("x", 1, 2, 2, 5)
        assertEquals(blocks.subList(2, 5), MessageParts.slice(blocks, part))
    }

    @Test
    fun aRealReplySplitsEveryPartUnderTheLimits() {
        // Like the worst reply in the database: hundreds of mid-sized paragraphs.
        val blocks = List(200) { paragraph(it, chars = 1_500) }
        val spans = MessageParts.plan(blocks) ?: error("expected a split")
        assertPartition(blocks, spans)
        assertTrue(spans.size > 1)
        for (span in spans) {
            assertTrue(span.endExclusive - span.start <= MessageParts.maxBlocks)
            assertTrue(blocks.subList(span.start, span.endExclusive).sumOf(MessageParts::blockChars) <= MessageParts.maxChars)
        }
        val joined = spans.flatMap { span ->
            MessageParts.slice(blocks, MessagePart("x", span.start, spans.size, span.start, span.endExclusive))
        }
        assertEquals(blocks, joined)
    }
}
