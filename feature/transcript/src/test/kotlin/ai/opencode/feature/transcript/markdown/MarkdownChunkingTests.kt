package ai.opencode.feature.transcript.markdown

import ai.opencode.core.testing.TestIsolationRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Robolectric: grapheme clusters come from android.icu, as on device (java.text's iterator
// splits ZWJ emoji).
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MarkdownChunkingTests {
    @get:Rule val isolation = TestIsolationRule()

    private fun lines(text: String): Int = 1 + text.count { it == '\n' }

    private fun assertContiguous(source: String, chunks: List<Chunk>) {
        var offset = 0
        for (chunk in chunks) {
            assertEquals("chunk starts where the previous ended", offset, chunk.start)
            assertTrue("chunks are never empty", chunk.end > chunk.start)
            assertEquals(source.substring(chunk.start, chunk.end), chunk.text.text)
            offset = chunk.end
        }
        assertEquals(source.length, offset)
        assertEquals(source, chunks.joinToString("") { it.text.text })
    }

    /** Text of [length] chars made of words, a newline every [lineEvery] words. */
    private fun paragraph(length: Int, lineEvery: Int = 12): String {
        val words = listOf("alpha", "bravo", "charlie", "delta", "echo")
        val builder = StringBuilder()
        var index = 0
        while (builder.length < length) {
            builder.append(words[index % words.size])
            index++
            builder.append(if (index % lineEvery == 0) '\n' else ' ')
        }
        return builder.toString()
    }

    private fun assertBoundariesOutside(chunks: List<Chunk>, clusterStart: Int, clusterEnd: Int) {
        for (chunk in chunks) {
            for (boundary in listOf(chunk.start, chunk.end)) {
                assertTrue("boundary $boundary splits the cluster $clusterStart..$clusterEnd", boundary <= clusterStart || boundary >= clusterEnd)
            }
        }
    }

    @Test
    fun aShortTextStaysOneChunk() {
        val inline = InlineText.plain("hello world")
        val chunks = MarkdownChunking.chunks(inline)
        assertEquals(1, chunks.size)
        assertSame("the normal path is not rewritten", inline, chunks[0].text)
        assertEquals(0, chunks[0].start)
        assertEquals(inline.text.length, chunks[0].end)
    }

    @Test
    fun aLongParagraphSplitsOnItsWordsAndLines() {
        val source = paragraph(20_000)
        val chunks = MarkdownChunking.chunks(InlineText.plain(source))
        assertTrue(chunks.size > 1)
        assertContiguous(source, chunks)
        for (chunk in chunks) {
            assertTrue(chunk.text.text.length <= MarkdownChunking.Default.maxChars)
            assertTrue(lines(chunk.text.text) <= MarkdownChunking.Default.maxLines)
        }
        for (chunk in chunks.dropLast(1)) {
            val last = source[chunk.end - 1]
            assertTrue("ends after whitespace or a newline, was $last", last == '\n' || last.isWhitespace())
        }
    }

    @Test
    fun maxLinesBoundsEachChunk() {
        val source = (1..300).joinToString("\n") { "line $it" }
        val policy = Policy(maxChars = 1_000_000, maxLines = 40)
        val chunks = MarkdownChunking.chunks(InlineText.plain(source), policy)
        assertTrue(chunks.size > 1)
        assertContiguous(source, chunks)
        for (chunk in chunks) assertTrue(lines(chunk.text.text) <= policy.maxLines)
    }

    @Test
    fun clustersAreNeverSplit() {
        val family = "👨‍👩‍👧‍👦"
        val source = "a".repeat(7_998) + family + "b".repeat(10_000)
        val chunks = MarkdownChunking.chunks(InlineText.plain(source), Policy(maxLines = 1_000))
        assertContiguous(source, chunks)
        assertBoundariesOutside(chunks, 7_998, 7_998 + family.length)

        // A combining mark joins the letter before it: no boundary between them.
        val combining = "a".repeat(7_999) + "e\u0301" + "b".repeat(10_000)
        val combiningChunks = MarkdownChunking.chunks(InlineText.plain(combining), Policy(maxLines = 1_000))
        assertContiguous(combining, combiningChunks)
        assertBoundariesOutside(combiningChunks, 7_999, 8_001)
    }

    @Test
    fun aProtectedGroupIsNeverSplit() {
        val before = "before ".repeat(10)
        val link = "https://example.com/" + "a".repeat(9_000)
        val after = " after".repeat(10)
        val inline = InlineText(listOf(InlineRun(before), InlineRun(link, link = "https://example.com/long"), InlineRun(after)))
        val chunks = MarkdownChunking.chunks(inline)
        assertContiguous(inline.text, chunks)
        val linkStart = before.length
        val linkEnd = linkStart + link.length
        val holders = chunks.filter { it.start < linkEnd && it.end > linkStart }
        assertEquals("the link lives in exactly one chunk", 1, holders.size)
        assertEquals(linkStart, holders[0].start)
        assertEquals(linkEnd, holders[0].end)
        // Larger than maxChars only because it is one indivisible group.
        assertTrue(holders[0].end - holders[0].start > MarkdownChunking.Default.maxChars)
        assertTrue("slice keeps the run's link", holders[0].text.runs.all { it.link == "https://example.com/long" })
        for (chunk in chunks - holders[0]) {
            assertTrue(chunk.end - chunk.start <= MarkdownChunking.Default.maxChars)
        }

        // A formula is one group too.
        val math = InlineRun("m".repeat(9_000), languageIdentifier = "x-math-inline")
        val mathChunks = MarkdownChunking.chunks(InlineText(listOf(math)))
        assertEquals(1, mathChunks.size)
        assertEquals(0, mathChunks[0].start)
        assertEquals(9_000, mathChunks[0].end)

        // So is a session chip.
        val chip = InlineRun("chip".repeat(2_500), sessionChip = SessionChip("ses_x", muted = false, isSubagent = false))
        val chipChunks = MarkdownChunking.chunks(InlineText(listOf(chip)))
        assertEquals(1, chipChunks.size)
        assertEquals(0, chipChunks[0].start)
        assertEquals(10_000, chipChunks[0].end)

        // A group smaller than the window still stays whole inside a bounded chunk.
        val small = InlineText(
            listOf(
                InlineRun("x".repeat(7_989) + " "),
                InlineRun("the link", link = "https://example.com"),
                InlineRun("y".repeat(2_000)),
            ),
        )
        val smallChunks = MarkdownChunking.chunks(small)
        assertContiguous(small.text, smallChunks)
        val smallLinkStart = 7_990
        val smallHolder = smallChunks.single { it.start < smallLinkStart + 8 && it.end > smallLinkStart }
        assertTrue(smallHolder.start <= smallLinkStart)
        assertTrue(smallHolder.end >= smallLinkStart + 8)
        for (chunk in smallChunks) assertTrue(chunk.end - chunk.start <= MarkdownChunking.Default.maxChars)
    }

    @Test
    fun sliceKeepsRunAttributesAndText() {
        val inline = InlineText(
            listOf(
                InlineRun("bold", strong = true),
                InlineRun("plain"),
                InlineRun("link", link = "https://example.com"),
                InlineRun("math", languageIdentifier = "x-math-inline"),
            ),
        )
        val sliced = MarkdownChunking.slice(inline, 2, 12)
        assertEquals("ldplainlin", sliced.text)
        assertEquals(listOf(true, false, false), sliced.runs.map { it.strong })
        assertEquals("https://example.com", sliced.runs[2].link)
        assertTrue(sliced.runs.none { it.text.isEmpty() })
        assertSame("a whole slice is the text itself", inline, MarkdownChunking.slice(inline, 0, inline.text.length))
        assertThrows(IllegalArgumentException::class.java) { MarkdownChunking.slice(inline, 3, 2) }
    }

    @Test
    fun growingTextKeepsTheChunksAlreadyComplete() {
        val full = paragraph(30_000)
        val prefix = full.substring(0, 17_000)
        val before = MarkdownChunking.chunks(InlineText.plain(prefix))
        val after = MarkdownChunking.chunks(InlineText.plain(full))
        assertTrue(before.size > 2)
        for (index in 0 until before.size - 1) {
            assertEquals(before[index].start, after[index].start)
            assertEquals(before[index].end, after[index].end)
        }
        // The last chunk in progress only grows from the same start.
        assertEquals(before.last().start, after[before.size - 1].start)
        assertTrue(after[before.size - 1].end > before.last().end)
    }

    @Test
    fun emptyWhitespaceAndTinyTexts() {
        val empty = MarkdownChunking.chunks(InlineText.empty)
        assertEquals(1, empty.size)
        assertEquals(0, empty[0].start)
        assertEquals(0, empty[0].end)

        val spaces = " ".repeat(20_000)
        val spaceChunks = MarkdownChunking.chunks(InlineText.plain(spaces))
        assertTrue(spaceChunks.size > 1)
        assertContiguous(spaces, spaceChunks)

        val one = InlineText.plain("x")
        assertEquals(listOf(Chunk(0, 1, one)), MarkdownChunking.chunks(one))
    }

    @Test
    fun aPolicyNeedsPositiveLimits() {
        assertThrows(IllegalArgumentException::class.java) { Policy(maxChars = 0) }
        assertThrows(IllegalArgumentException::class.java) { Policy(maxLines = 0) }
    }

    @Test
    fun aClusterCrossingALinkEndStaysWhole() {
        val inline = InlineText(
            listOf(
                InlineRun("a".repeat(7_999) + "e", link = "https://example.com/huge"),
                InlineRun("\u0301" + "b".repeat(1_000)),
            ),
        )
        val chunks = MarkdownChunking.chunks(inline, Policy(maxLines = 1_000))
        assertContiguous(inline.text, chunks)
        assertBoundariesOutside(chunks, 7_999, 8_001)
        val linkStart = 0
        val linkEnd = 8_000
        val holders = chunks.filter { it.start < linkEnd && it.end > linkStart }
        assertEquals("the link lives in one chunk", 1, holders.size)
        assertTrue(holders[0].start <= linkStart && holders[0].end >= 8_001)
        assertTrue("slice keeps the link", holders[0].text.runs.filter { it.link != null }.all { it.link == "https://example.com/huge" })
    }

    @Test
    fun aClusterCrossingALinkStartStaysWhole() {
        val inline = InlineText(
            listOf(
                InlineRun("e"),
                InlineRun("\u0301" + "x".repeat(9_000), link = "https://example.com/huge"),
            ),
        )
        val chunks = MarkdownChunking.chunks(inline, Policy(maxLines = 1_000))
        assertContiguous(inline.text, chunks)
        assertBoundariesOutside(chunks, 0, 2)
        val linkStart = 1
        val linkEnd = 9_001
        val holders = chunks.filter { it.start < linkEnd && it.end > linkStart }
        assertEquals("the link lives in one chunk", 1, holders.size)
        assertTrue(holders[0].start <= 0 && holders[0].end >= linkEnd)
    }

    @Test
    fun overlappingGroupsMergeIntoOneChunk() {
        val inline = InlineText(
            listOf(
                InlineRun("a".repeat(4_000) + "e", link = "https://example.com/one"),
                InlineRun("\u0301" + "b".repeat(4_000), link = "https://example.com/two"),
            ),
        )
        val chunks = MarkdownChunking.chunks(inline, Policy(maxLines = 1_000))
        assertContiguous(inline.text, chunks)
        assertBoundariesOutside(chunks, 4_000, 4_002)
        // Both links share the cluster: one atomic chunk holding them whole.
        assertEquals(1, chunks.size)
        assertEquals(0, chunks[0].start)
        assertEquals(inline.text.length, chunks[0].end)
    }
}
