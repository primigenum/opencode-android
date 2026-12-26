package ai.opencode.feature.transcript.list

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.transcript.NewMessagesPlacement
import ai.opencode.feature.transcript.TranscriptConfiguration
import ai.opencode.feature.transcript.TranscriptEntry
import ai.opencode.feature.transcript.markdown.InlineText
import ai.opencode.feature.transcript.markdown.MarkdownStreamClient
import ai.opencode.feature.transcript.markdown.MarkdownStreamStore
import ai.opencode.feature.transcript.markdown.OpenCodeMarkdownBlock
import ai.opencode.feature.transcript.markdown.ui.TranscriptTextReveal
import ai.opencode.server.model.OpenCodeTranscriptItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class MessagePartsSnapshotTests {
    @get:Rule val isolation = TestIsolationRule()

    private fun markdown(): MarkdownStreamClient = MarkdownStreamClient(MarkdownStreamStore())

    private fun longText(paragraphs: Int, chars: Int = 160): String =
        (1..paragraphs).joinToString("\n\n") { "Paragraph $it " + "w".repeat(chars) }

    private fun assistant(id: String, text: String) = OpenCodeTranscriptItem.AssistantMarkdown(id, text)

    private fun configuration(
        vararg items: OpenCodeTranscriptItem,
        isRunning: Boolean = false,
        mark: NewMessagesPlacement? = null,
    ) = TranscriptConfiguration(
        sessionID = "session",
        entries = TranscriptEntry.build(items.toList()),
        isRunning = isRunning,
        newMessages = mark,
    )

    private fun partKey(stableID: String, index: Int): String =
        if (index == 0) TranscriptItemID.Message(stableID).key else TranscriptItemID.MessagePart(stableID, index).key

    @Test
    fun aHugeReplyBecomesOrderedMessageParts() {
        val builder = TranscriptSnapshotBuilder(markdown())
        val snapshot = builder.build(configuration(assistant("a1", longText(200))), fitGeneration = null, dividerDecision = null)
        val n = snapshot.parts.values.maxOf { it.count }
        assertTrue("split", n > 1)
        val messageRows = snapshot.items.filter { it.key.startsWith("m:a1") }
        assertEquals((0 until n).map { partKey("a1", it) }, messageRows.map { it.key })
        assertTrue(messageRows.all { it.contentType == "message" })
        assertEquals(n, snapshot.parts.size)
        var next = 0
        for (index in 0 until n) {
            val part = snapshot.parts[partKey("a1", index)] ?: error("missing part $index")
            assertEquals("a1", part.stableID)
            assertEquals(index, part.index)
            assertEquals(n, part.count)
            assertEquals("ranges are contiguous", next, part.startBlock)
            next = part.endBlock
        }
        assertEquals(0, snapshot.parts[partKey("a1", 0)]?.startBlock)
        // Rows, props and runs stay keyed by the reply, never per part.
        assertTrue(snapshot.rows.keys.none { '#' in it })
        assertTrue(snapshot.props.keys.none { '#' in it })
        assertTrue(snapshot.runs.keys.none { '#' in it })
        assertEquals("m:a1", builder.messageItemKey("a1"))
        assertEquals("m:a1#${n - 1}", builder.messageTailKey("a1"))
    }

    @Test
    fun aTailChangeMustKeepListsAllHistoryButIgnoresSnapshotRevision() {
        fun config(text: String, listsAllHistory: Boolean, revision: Int? = null) = TranscriptConfiguration(
            sessionID = "session",
            entries = TranscriptEntry.build(listOf(assistant("a1", text)), isRunning = true),
            isRunning = true,
            listsAllHistory = listsAllHistory,
            snapshotRevision = revision,
        )
        assertTrue(config("tail grows", listsAllHistory = false).differsOnlyInTailAssistantMarkdown(config("tail", listsAllHistory = false)))
        assertFalse(config("tail grows", listsAllHistory = true).differsOnlyInTailAssistantMarkdown(config("tail", listsAllHistory = false)))
        assertTrue(config("tail grows", listsAllHistory = false, revision = 2).differsOnlyInTailAssistantMarkdown(config("tail", listsAllHistory = false, revision = 1)))
    }

    @Test
    fun aShortReplyKeepsItsSingleRow() {
        val snapshot = TranscriptSnapshotBuilder(markdown()).build(configuration(assistant("a1", longText(20))), null, null)
        assertTrue(snapshot.parts.isEmpty())
        assertEquals(listOf(TranscriptItemID.Message("a1")), snapshot.items.filter { it.key == "m:a1" || it.key.startsWith("m:a1#") })
    }

    @Test
    fun aLongNonAssistantEntryNeverSplits() {
        val snapshot = TranscriptSnapshotBuilder(markdown()).build(
            configuration(
                OpenCodeTranscriptItem.UserText("u1", "x".repeat(40_000)),
                OpenCodeTranscriptItem.Notice(id = "n1", text = "notice", isError = false),
            ),
            null,
            null,
        )
        assertTrue(snapshot.parts.isEmpty())
        assertTrue(snapshot.items.none { it is TranscriptItemID.MessagePart })
    }

    @Test
    fun pullRequestCardsStayOutOfTheRanges() {
        val blocks = ArrayList<OpenCodeMarkdownBlock>()
        for (index in 0 until 40) {
            blocks += OpenCodeMarkdownBlock(blocks.size, OpenCodeMarkdownBlock.Kind.Paragraph(InlineText.plain("p".repeat(1_000))))
            if (index == 5) blocks += OpenCodeMarkdownBlock(blocks.size, OpenCodeMarkdownBlock.Kind.PullRequest("pr", "https://github.com/a/b/pull/1"))
        }
        val filtered = blocks.filter { it.kind !is OpenCodeMarkdownBlock.Kind.PullRequest }
        val snapshot = TranscriptListSnapshot.build(
            configuration = configuration(assistant("a1", "x".repeat(25_000))),
            entryStableIDs = emptyMap(),
            queuedStableIDs = emptyMap(),
            supersededQueuedIDs = emptySet(),
            sessionLinkIDsByStableID = emptyMap(),
            drawsNewDivider = { false },
            blocksFor = { _, _ -> blocks },
        )
        val n = snapshot.parts.values.maxOf { it.count }
        assertEquals(MessageParts.plan(filtered)?.size, n)
        val joined = ArrayList<OpenCodeMarkdownBlock>()
        for (index in 0 until n) {
            val part = snapshot.parts[partKey("a1", index)] ?: error("missing part $index")
            val slice = MessageParts.slice(filtered, part)
            assertTrue(slice.none { it.kind is OpenCodeMarkdownBlock.Kind.PullRequest })
            joined += slice
        }
        assertEquals(filtered, joined)
    }

    @Test
    fun growingExtendsOnlyTheLastPart() {
        val builder = TranscriptSnapshotBuilder(markdown())
        val text = longText(200)
        val first = builder.build(configuration(assistant("a1", text), isRunning = true), null, null)
        val n = first.parts.values.maxOf { it.count }
        assertTrue(first.props["a1"]?.isGrowing == true)
        val second = builder.build(configuration(assistant("a1", text + "\n\n" + longText(30, chars = 200)), isRunning = true), null, null)
        val n2 = second.parts.values.maxOf { it.count }
        assertTrue(n2 >= n)
        for (index in 0 until n - 1) {
            assertEquals(first.parts[partKey("a1", index)], second.parts[partKey("a1", index)])
        }
        assertEquals(first.parts[partKey("a1", n - 1)]?.startBlock, second.parts[partKey("a1", n - 1)]?.startBlock)
        assertTrue(second.parts[partKey("a1", n - 1)]!!.endBlock >= first.parts[partKey("a1", n - 1)]!!.endBlock)
        assertTrue(second.props["a1"]?.isGrowing == true)
    }

    @Test
    fun crossingTheGateAddsThePartRows() {
        val builder = TranscriptSnapshotBuilder(markdown())
        val under = longText(20)
        val before = builder.build(configuration(assistant("a1", under), isRunning = true), null, null)
        assertTrue(before.parts.isEmpty())
        assertTrue(before.items.none { it is TranscriptItemID.MessagePart })
        val after = builder.build(configuration(assistant("a1", under + "\n\n" + longText(200)), isRunning = true), null, null)
        assertTrue(after.items.any { it is TranscriptItemID.MessagePart })
    }

    @Test
    fun theNewDividerStaysAbovePartZero() {
        val builder = TranscriptSnapshotBuilder(markdown())
        val snapshot = builder.build(
            configuration(assistant("a1", longText(200)), mark = NewMessagesPlacement("a1", generation = 1)),
            fitGeneration = null,
            dividerDecision = "a1" to true,
        )
        val divider = snapshot.items.indexOf(TranscriptItemID.NewDivider)
        assertTrue(divider >= 0)
        assertEquals(TranscriptItemID.Message("a1"), snapshot.items[divider + 1])
    }

    @Test
    fun revealTracksEachPartSeparately() {
        val reveal = TranscriptTextReveal()
        var now = 0.0
        reveal.now = { now }
        reveal.chunkDuration = { 1.0 }
        reveal.chunkStagger = { 0.0 }
        fun block(id: Int, text: String) = OpenCodeMarkdownBlock(id, OpenCodeMarkdownBlock.Kind.Paragraph(InlineText.plain(text)))
        // First render is history: nothing arrives.
        assertTrue(reveal.arrivals("id", listOf(block(0, "aaa")), now).isEmpty())
        assertTrue(reveal.arrivals("id#1", listOf(block(0, "bbb")), now).isEmpty())
        now = 1.0
        val first = reveal.arrivals("id", listOf(block(0, "aaacc")), now)
        assertEquals(listOf(3), first[0]?.map { it.offset })
        assertTrue(reveal.streamed("id", 0))
        assertEquals(5, reveal.length("id", 0))
        val second = reveal.arrivals("id#1", listOf(block(0, "bbbdd")), now)
        assertEquals(listOf(3), second[0]?.map { it.offset })
        assertTrue(reveal.streamed("id#1", 0))
        // Only one item grows at a time: the other part settles.
        assertFalse(reveal.streamed("id", 0))
        assertEquals(5, reveal.length("id#1", 0))
        reveal.settleAll()
        assertFalse(reveal.streamed("id#1", 0))
    }
}
