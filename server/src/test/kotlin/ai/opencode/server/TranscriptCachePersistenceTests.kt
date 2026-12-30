package ai.opencode.server

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.model.OpenCodeCompaction
import ai.opencode.server.model.OpenCodeImageAttachment
import ai.opencode.server.model.OpenCodeJSONValue
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.model.OpenCodeToolBounds
import ai.opencode.server.model.OpenCodeToolCall
import ai.opencode.server.model.OpenCodeTranscriptItem
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.Executor
import java.time.Instant

class TranscriptCachePersistenceTests {
    @get:Rule val isolation = TestIsolationRule()

    private val decoder = Json { ignoreUnknownKeys = true; explicitNulls = false }

    private val distantPast: Instant = Instant.parse("0001-01-01T00:00:00Z")

    /** `Date(timeIntervalSince1970:)`. */
    private fun date(seconds: Number): Instant = Instant.ofEpochMilli(Math.round(seconds.toDouble() * 1_000))

    @Test
    fun splicedEnvelopeMatchesASingleFullEncode() {
        val entries = (0 until 3).map { index ->
            CachedTranscriptSnapshots.Entry(
                serverID = "server",
                sessionID = "ses_$index",
                updatedAt = date(index),
                items = listOf(
                    OpenCodeTranscriptItem.UserText(id = "u_$index", text = "Hello \"$index\""),
                    OpenCodeTranscriptItem.AssistantMarkdown(id = "a_$index", text = "**Hi**\n\n```swift\nlet n = $index\n```"),
                    OpenCodeTranscriptItem.Compaction(id = "c_$index", info = OpenCodeCompaction(status = OpenCodeCompaction.Status.Completed, summary = "## Kept")),
                ),
            )
        }
        for (snapshot in listOf(CachedTranscriptSnapshots(), CachedTranscriptSnapshots(entries = entries))) {
            val data = requireNotNull(snapshot.encodedForPersistence())
            val full = CachedTranscriptSnapshots.persistenceJson.encodeToString(CachedTranscriptSnapshots.serializer(), snapshot).toByteArray()
            assertEquals(full.size, data.size)
            assertEquals(
                decoder.decodeFromString(CachedTranscriptSnapshots.serializer(), full.decodeToString()),
                decoder.decodeFromString(CachedTranscriptSnapshots.serializer(), data.decodeToString()),
            )
        }
    }

    @Test
    fun transcriptSnapshotRoundTripsAndInvalidatesWhenSessionChanges() {
        val server = OpenCodeServer(url = "https://saved.example", username = "", password = "")
        val updatedAt = date(1_000)
        val session = OpenCodeSession(id = "ses_cached", serverTitle = "Cached", projectID = "p", directory = "/p", updatedAt = updatedAt)
        val items = listOf(
            OpenCodeTranscriptItem.UserText(id = "m1", text = "hello"),
            OpenCodeTranscriptItem.AssistantMarkdown(id = "m2", text = "**Hi**\n\n```swift\nlet n = 1\n```"),
            OpenCodeTranscriptItem.Compaction(id = "m3"),
        )
        val cache = CachedTranscriptSnapshots().replaceEntries(
            server.persistenceID,
            listOf(CachedTranscriptSnapshots.Entry(serverID = server.persistenceID, sessionID = session.id, updatedAt = updatedAt, items = items)),
        )
        val restored = decoder.decodeFromString(CachedTranscriptSnapshots.serializer(), requireNotNull(cache.encodedForPersistence()).decodeToString())
        val restoredItems = requireNotNull(restored.validItems(server.persistenceID, listOf(session))[session.id])
        assertEquals(items.map { it.id }, restoredItems.map { it.id })
        assertEquals(listOf("hello"), restoredItems.mapNotNull { (it as? OpenCodeTranscriptItem.UserText)?.text })

        val changed = session.copy(updatedAt = updatedAt.plusSeconds(1))
        assertEquals(items.map { it.id }, restored.validItems(server.persistenceID, listOf(changed))[session.id]?.map { it.id })
        assertTrue(restored.validItems(server.persistenceID, emptyList()).isEmpty())
        assertTrue(restored.validItems("another-server", listOf(session)).isEmpty())
    }

    @Test
    fun noticesWithoutBodyOrChildIDStillDecodeAndKeepTheOnesTheyHave() {
        val legacy = """
            {"version":1,"entries":[{"serverID":"server","sessionID":"ses_notice","updatedAt":"2026-12-05T00:00:00Z",
            "items":[{"type":"notice","id":"n1","text":"General finished · Review","isError":false}]}]}
        """.trimIndent()
        val restored = decoder.decodeFromString(CachedTranscriptSnapshots.serializer(), legacy)
        val legacyNotice = restored.entries.single().items.single() as OpenCodeTranscriptItem.Notice
        assertEquals("General finished · Review", legacyNotice.text)
        assertNull("An old snapshot has no body", legacyNotice.body)
        assertNull("An old snapshot has no child session", legacyNotice.childID)

        val notice = OpenCodeTranscriptItem.Notice(
            id = "n2", text = "General finished · Review",
            body = "The baseline run is still going.", childID = "ses_child",
        )
        val snapshot = CachedTranscriptSnapshots(
            entries = listOf(
                CachedTranscriptSnapshots.Entry(serverID = "server", sessionID = "ses_notice", updatedAt = distantPast, items = listOf(notice)),
            ),
        )
        val decoded = decoder.decodeFromString(CachedTranscriptSnapshots.serializer(), requireNotNull(snapshot.encodedForPersistence()).decodeToString())
        assertEquals(listOf(notice), decoded.entries.single().items)
    }

    @Test
    fun transcriptPersistenceCoalescesAndKeepsProtectedFormat() {
        val memory = TranscriptCachePersistence.Storage.Memory()
        val storage = TranscriptCachePersistence.Storage.inMemory(memory)
        val persistence = TranscriptCachePersistence.make(storage)
        val first = CachedTranscriptSnapshots(entries = listOf(CachedTranscriptSnapshots.Entry(serverID = "server", sessionID = "first", updatedAt = distantPast, items = emptyList())))
        val second = CachedTranscriptSnapshots(entries = listOf(CachedTranscriptSnapshots.Entry(serverID = "server", sessionID = "second", updatedAt = date(1_000), items = emptyList())))

        persistence.schedule(first)
        persistence.schedule(second)
        persistence.flush()

        assertEquals(second, persistence.load())
        assertEquals(second, decoder.decodeFromString(CachedTranscriptSnapshots.serializer(), requireNotNull(storage.data()).decodeToString()))
    }

    @Test
    fun transcriptPersistenceBoundsLargeSnapshotsBeforeItsSingleFinalEncode() {
        val payload = "x".repeat(600_000)
        val entries = (0 until CachedTranscriptSnapshots.MAXIMUM_ENTRIES).map { index ->
            CachedTranscriptSnapshots.Entry(
                serverID = "server",
                sessionID = "ses_$index",
                updatedAt = date(index),
                items = listOf(OpenCodeTranscriptItem.UserText(id = "m_$index", text = payload)),
            )
        }
        val snapshot = CachedTranscriptSnapshots(entries = entries)
        val data = requireNotNull(snapshot.encodedForPersistence())
        val decoded = decoder.decodeFromString(CachedTranscriptSnapshots.serializer(), data.decodeToString())

        assertTrue(data.size <= CachedTranscriptSnapshots.MAXIMUM_BYTES)
        assertTrue(decoded.entries.size < entries.size)
        assertEquals(entries.first().sessionID, decoded.entries.firstOrNull()?.sessionID)
    }

    @Test
    fun transcriptPersistenceKeepsSmallerEntriesAfterAnOversizedOne() {
        fun entry(sessionID: String, text: String) = CachedTranscriptSnapshots.Entry(
            serverID = "server",
            sessionID = sessionID,
            updatedAt = date(1),
            items = listOf(OpenCodeTranscriptItem.UserText(id = "m_$sessionID", text = text)),
        )
        val entries = listOf(
            entry("ses_small_first", "first"),
            entry("ses_big", "x".repeat(CachedTranscriptSnapshots.MAXIMUM_BYTES)),
            entry("ses_small_last", "last"),
        )
        val data = requireNotNull(CachedTranscriptSnapshots(entries = entries).encodedForPersistence())
        val decoded = decoder.decodeFromString(CachedTranscriptSnapshots.serializer(), data.decodeToString())

        assertEquals(listOf("ses_small_first", "ses_small_last"), decoded.entries.map { it.sessionID })
    }

    @Test
    fun transcriptPersistenceSkipsAnOversizedEntryWithoutEncodingAllOfIt() {
        val text = "x".repeat(16_000_000)
        val items = (0 until 64).map { index -> OpenCodeTranscriptItem.Info(id = "m_$index", text = text) }
        val entry = CachedTranscriptSnapshots.Entry(serverID = "server", sessionID = "ses_big", updatedAt = date(1), items = items)
        val data = requireNotNull(CachedTranscriptSnapshots(entries = listOf(entry)).encodedForPersistence())
        val decoded = decoder.decodeFromString(CachedTranscriptSnapshots.serializer(), data.decodeToString())

        assertTrue(decoded.entries.isEmpty())
    }

    @Test
    fun transcriptPersistenceSkipsAnOversizedImageWithoutEncodingIt() {
        val image = OpenCodeImageAttachment(id = "img", data = ByteArray(120_000_000), mime = "image/png")
        val items = listOf(OpenCodeTranscriptItem.UserImages(id = "m_images", images = listOf(image)))
        val entry = CachedTranscriptSnapshots.Entry(serverID = "server", sessionID = "ses_big", updatedAt = date(1), items = items)
        val data = requireNotNull(CachedTranscriptSnapshots(entries = listOf(entry)).encodedForPersistence())
        val decoded = decoder.decodeFromString(CachedTranscriptSnapshots.serializer(), data.decodeToString())

        assertTrue(decoded.entries.isEmpty())
    }

    @Test
    fun transcriptPersistenceCutsARealisticWindowAtTheBudgetAndKeepsTheRestExact() {
        val serverID = "server"
        val image = OpenCodeImageAttachment(
            id = "img_small",
            data = ByteArray(4_096) { (it % 251).toByte() },
            name = "shot.png",
            mime = "image/png",
            byteCount = 4_096,
            pixelWidth = 64,
            pixelHeight = 64,
        )
        val markdown = markdownText(2_000)
        val toolOutput = toolOutputText()
        val hugeMarkdown = markdownText(250_000)
        val base = Instant.parse("2026-12-20T00:00:00Z")

        // Index 0 is the oldest and deliberately oversized; upsertEntries orders newest first, so
        // the oversized entry is last in the list encodedForPersistence walks.
        val updates = (0 until CachedTranscriptSnapshots.MAXIMUM_ENTRIES).map { index ->
            val huge = index == 0
            realisticTranscriptEntry(
                index = index,
                updatedAt = base.plusSeconds(index * 86_400L),
                markdown = if (huge) hugeMarkdown else markdown,
                toolOutput = toolOutput,
                image = image,
            )
        }
        val snapshot = CachedTranscriptSnapshots().upsertEntries(serverID, updates)
        assertEquals(CachedTranscriptSnapshots.MAXIMUM_ENTRIES, snapshot.entries.size)
        assertTrue(snapshot.entries.all { it.items.size == 30 })
        assertEquals(updates.last().sessionID, snapshot.entries.first().sessionID)
        assertEquals(updates.first().sessionID, snapshot.entries.last().sessionID)

        val expected = retainedWithinBudget(snapshot)
        assertEquals(CachedTranscriptSnapshots.MAXIMUM_ENTRIES - 1, expected.size)
        assertTrue("the budget must cut the oversized oldest entry", expected.size < snapshot.entries.size)
        assertEquals(updates.last().sessionID, expected.first().sessionID)
        assertTrue(expected.none { it.sessionID == updates.first().sessionID })

        val data = requireNotNull(snapshot.encodedForPersistence())
        assertTrue("encoded ${data.size} bytes exceeds MAXIMUM_BYTES", data.size <= CachedTranscriptSnapshots.MAXIMUM_BYTES)
        val decoded = CachedTranscriptSnapshots.persistenceJson.decodeFromString(
            CachedTranscriptSnapshots.serializer(),
            data.decodeToString(),
        )
        assertEquals(expected, decoded.entries)
        assertEquals(snapshot.entries.take(expected.size), decoded.entries)
        assertEquals(data.decodeToString(), CachedTranscriptSnapshots.persistenceJson.encodeToString(decoded))
        val keptTool = decoded.entries.first().items.filterIsInstance<OpenCodeTranscriptItem.Tool>().first()
        assertEquals(toolOutput, keptTool.call.output.single())
    }

    private fun toolOutputText(fill: Int = OpenCodeToolBounds.TEXT_LIMIT - 64): String = buildString {
        var line = 0
        while (length < fill) {
            append("line ${line++}: the check reported a mismatch in the rendered transcript row.\n")
        }
    }.take(fill)

    private fun markdownText(target: Int): String = buildString {
        append("# Result summary\n\n")
        var section = 0
        while (length < target) {
            append("## Section ${section++}\n\n")
            append("- The transcript row keeps its **Markdown** and list structure.\n")
            append("- Values stay exact through the JSON cache.\n\n")
            append("```kotlin\nval step = $section\n```\n\n")
        }
    }.take(target)

    private fun realisticTranscriptEntry(
        index: Int,
        updatedAt: Instant,
        markdown: String,
        toolOutput: String,
        image: OpenCodeImageAttachment,
    ): CachedTranscriptSnapshots.Entry {
        val items = mutableListOf<OpenCodeTranscriptItem>()
        for (turn in 0 until 10) {
            val messageID = "msg_${index}_$turn"
            val at = updatedAt.minusSeconds((10 - turn) * 60L)
            items += OpenCodeTranscriptItem.UserText(
                id = "${messageID}_user",
                text = "Prompt $turn for session $index: summarize the failing check and the next step.",
                createdAt = at,
            )
            items += OpenCodeTranscriptItem.AssistantMarkdown(
                id = "${messageID}_assistant",
                text = markdown,
                messageID = messageID,
                createdAt = at.plusSeconds(5),
            )
            items += OpenCodeTranscriptItem.Tool(
                id = "${messageID}_tool",
                call = OpenCodeToolCall(
                    callID = "call_${index}_$turn",
                    messageID = messageID,
                    name = "shell",
                    status = OpenCodeToolCall.Status.Completed,
                    input = OpenCodeJSONValue.Object(mapOf("command" to OpenCodeJSONValue.Str("bun run check"))),
                    output = listOf(toolOutput),
                    metadata = mapOf("exit" to OpenCodeJSONValue.Number(0.0)),
                    images = if (turn == 0) listOf(image) else null,
                    startedAt = at.plusSeconds(6),
                    completedAt = at.plusSeconds(9),
                ),
                createdAt = at.plusSeconds(10),
            )
        }
        return CachedTranscriptSnapshots.Entry(
            serverID = "server",
            sessionID = "ses_$index",
            updatedAt = updatedAt,
            items = items,
        )
    }

    /** The prefix `encodedForPersistence` retains: entries whose joined bytes stay within the cap. */
    private fun retainedWithinBudget(snapshot: CachedTranscriptSnapshots): List<CachedTranscriptSnapshots.Entry> {
        val empty = CachedTranscriptSnapshots.persistenceJson.encodeToString(
            CachedTranscriptSnapshots.serializer(),
            CachedTranscriptSnapshots(entries = emptyList()),
        ).toByteArray()
        var bytes = empty.size.toLong()
        val retained = mutableListOf<CachedTranscriptSnapshots.Entry>()
        for (entry in snapshot.entries.take(CachedTranscriptSnapshots.MAXIMUM_ENTRIES)) {
            val separator = if (retained.isEmpty()) 0L else 1L
            val encoded = CachedTranscriptSnapshots.persistenceJson.encodeToString(
                CachedTranscriptSnapshots.Entry.serializer(),
                entry,
            ).toByteArray().size.toLong()
            if (bytes + separator + encoded > CachedTranscriptSnapshots.MAXIMUM_BYTES) break
            retained += entry
            bytes += separator + encoded
        }
        return retained
    }

    private fun prefetchSnapshot(text: String) = CachedTranscriptSnapshots(
        entries = listOf(
            CachedTranscriptSnapshots.Entry(
                serverID = "server",
                sessionID = "open",
                updatedAt = date(1_800_000_000),
                items = listOf(OpenCodeTranscriptItem.UserText(id = "m", text = text)),
            ),
        ),
    )

    /** Holds the prefetch's read until the test runs it, so each case reads at a known moment. */
    private class HeldReads : Executor {
        val pending = mutableListOf<Runnable>()

        override fun execute(command: Runnable) {
            pending += command
        }

        fun runAll() {
            val runs = pending.toList()
            pending.clear()
            for (run in runs) run.run()
        }
    }

    @Test
    fun aPrefetchedReadMatchesADirectOneAndIsTakenOnce() {
        val memory = TranscriptCachePersistence.Storage.Memory()
        memory.value = prefetchSnapshot("first").encodedForPersistence()
        val reads = HeldReads()
        val persistence = TranscriptCachePersistence.make(TranscriptCachePersistence.Storage.inMemory(memory), prefetchOn = reads)
        persistence.prefetch()
        reads.runAll()
        memory.value = prefetchSnapshot("second").encodedForPersistence()
        assertEquals("The first load takes the prefetched read", prefetchSnapshot("first"), persistence.load())
        assertEquals("Later loads read the file again", prefetchSnapshot("second"), persistence.load())
        persistence.prefetch()
        assertTrue("Only the first load is prefetched", reads.pending.isEmpty())
        assertEquals(prefetchSnapshot("second"), persistence.load())
    }

    @Test
    fun aPrefetchNeverHandsBackAnOlderOrEmptierCache() {
        val written = TranscriptCachePersistence.Storage.Memory()
        written.value = prefetchSnapshot("old").encodedForPersistence()
        val writtenReads = HeldReads()
        val rewritten = TranscriptCachePersistence.make(TranscriptCachePersistence.Storage.inMemory(written), prefetchOn = writtenReads)
        rewritten.prefetch()
        writtenReads.runAll()
        rewritten.schedule(prefetchSnapshot("new"))
        rewritten.flush()
        assertEquals(prefetchSnapshot("new"), rewritten.load())

        val removed = TranscriptCachePersistence.Storage.Memory()
        removed.value = prefetchSnapshot("old").encodedForPersistence()
        val removedReads = HeldReads()
        val cleared = TranscriptCachePersistence.make(TranscriptCachePersistence.Storage.inMemory(removed), prefetchOn = removedReads)
        cleared.prefetch()
        removedReads.runAll()
        cleared.remove()
        assertNull(cleared.load())

        val late = TranscriptCachePersistence.Storage.Memory()
        val lateReads = HeldReads()
        val unlocked = TranscriptCachePersistence.make(TranscriptCachePersistence.Storage.inMemory(late), prefetchOn = lateReads)
        unlocked.prefetch()
        lateReads.runAll()
        late.value = prefetchSnapshot("readable").encodedForPersistence()
        assertEquals(prefetchSnapshot("readable"), unlocked.load())
    }
}
