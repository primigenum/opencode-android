package ai.opencode.feature.session

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.transcript.TranscriptEntry
import ai.opencode.feature.transcript.rows.TranscriptTimeStamps
import ai.opencode.server.model.OpenCodeTranscriptItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale

/**
 * `projectionCacheTailPathAndConfigurationDiffersOnlyInTailAssistantMarkdown` drops its
 * `TranscriptListViewController.Configuration.differsOnlyInTailAssistantMarkdown` half.
 */
class TranscriptBenchmarkTests {
    @Test
    fun projectionCacheTailPathRebuildsWhenRevertBoundaryChangesTail() {
        val before = listOf(OpenCodeTranscriptItem.UserText(id = "u1", text = "Prompt"), OpenCodeTranscriptItem.AssistantMarkdown(id = "a1-text-0", text = "Hello"))
        val after = listOf(OpenCodeTranscriptItem.UserText(id = "u1", text = "Prompt"), OpenCodeTranscriptItem.AssistantMarkdown(id = "a1-text-0", text = "Hello world"))
        val cache = SessionTranscriptView.ProjectionCache()
        var computeCalls = 0
        cache.resolveVisibleItems(items = before, visibleLimit = 50, browsingWindowStartID = null, revertMessageID = null) {
            computeCalls += 1
            before
        }
        val reverted = cache.resolveVisibleItems(items = after, visibleLimit = 50, browsingWindowStartID = null, revertMessageID = "u1") {
            computeCalls += 1
            after.take(0)
        }
        assertEquals(2, computeCalls)
        assertTrue(reverted.isEmpty())
        val cleared = cache.resolveVisibleItems(items = after, visibleLimit = 50, browsingWindowStartID = null, revertMessageID = null) {
            computeCalls += 1
            after
        }
        assertEquals(3, computeCalls)
        assertEquals(after, cleared)
    }

    @Test
    fun projectionCacheTailPathAndConfigurationDiffersOnlyInTailAssistantMarkdown() {
        val baseTime = Instant.ofEpochSecond(1_760_000_000)
        val items1 = listOf(OpenCodeTranscriptItem.UserText(id = "u1", text = "Prompt"), OpenCodeTranscriptItem.AssistantMarkdown(id = "a1-text-0", text = "Hello"))
        val items2 = listOf(OpenCodeTranscriptItem.UserText(id = "u1", text = "Prompt"), OpenCodeTranscriptItem.AssistantMarkdown(id = "a1-text-0", text = "Hello world"))

        val cache = SessionTranscriptView.ProjectionCache()
        var computeCalls = 0
        val vis1 = cache.resolveVisibleItems(items = items1, visibleLimit = 20, browsingWindowStartID = null, revertMessageID = null) {
            computeCalls += 1
            items1
        }
        val vis2 = cache.resolveVisibleItems(items = items2, visibleLimit = 20, browsingWindowStartID = null, revertMessageID = null) {
            computeCalls += 1
            items2
        }
        assertEquals("In-place tail AssistantMarkdown update must update visibleItems in place without calling compute()", 1, computeCalls)
        assertEquals(2, vis1.size)
        assertEquals(items2, vis2)

        val (entries1, _) = cache.resolveEntries(
            visibleItems = vis1, allItems = items1, showsWorking = true, failedFinale = false, models = emptyList(),
            sentNow = null, mark = null, now = baseTime,
        )
        val (entries2, _) = cache.resolveEntries(
            visibleItems = vis2, allItems = items2, showsWorking = true, failedFinale = false, models = emptyList(),
            sentNow = null, mark = null, now = baseTime,
        )
        // What the dropped `differsOnlyInTailAssistantMarkdown` compared: only the tail reply changed.
        assertEquals(entries1.size, entries2.size)
        assertEquals(entries1.dropLast(1), entries2.dropLast(1))
        assertEquals("a1-text-0", entries2.last().id)
        assertEquals(items2.last(), (entries2.last() as? TranscriptEntry.Single)?.item)
    }

}

/** The stamp half of iOS `TranscriptStreamWorkTests` (Robolectric: stamps format with `android.icu`). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TranscriptStreamWorkTests {
    @get:Rule val isolation = TestIsolationRule()

    /** An OpenCode ID minted at [at]: 12 hex digits of `ms × 4096`, then 14 characters. */
    private fun id(at: Instant, salt: Int): String {
        val value = (at.toEpochMilli() * 0x1000 + salt % 0x1000) and 0xFFFF_FFFF_FFFFL
        return "msg_" + String.format(Locale.ROOT, "%012x", value) + String.format(Locale.ROOT, "%014d", salt)
    }

    /** 50 turns two hours apart, the last one's reply at [lastReply]. */
    private fun history(lastReply: Instant): List<OpenCodeTranscriptItem> {
        val items = ArrayList<OpenCodeTranscriptItem>()
        for (turn in 0 until 50) {
            val time = lastReply.minusSeconds((49 - turn) * 2 * 3600L + 5)
            items += OpenCodeTranscriptItem.UserText(id = id(time, turn * 2), text = "Prompt $turn")
            items += OpenCodeTranscriptItem.AssistantMarkdown(id = id(time.plusSeconds(5), turn * 2 + 1) + "-text-0", text = "Reply $turn")
        }
        return items
    }

    /** Streams a growing reply after [prompt], one batch per call. */
    private class Stream(val history: List<OpenCodeTranscriptItem>, var prompt: String, val reply: String, val sentNow: Boolean?) {
        val cache = SessionTranscriptView.ProjectionCache()
        var text = "Hello"

        fun entries(now: Instant): List<TranscriptEntry> {
            text += " word"
            val items = history + OpenCodeTranscriptItem.UserText(id = prompt, text = "Prompt") +
                OpenCodeTranscriptItem.AssistantMarkdown(id = reply, text = text)
            return cache.resolveEntries(
                visibleItems = items, allItems = items, showsWorking = true, failedFinale = false, models = emptyList(),
                sentNow = sentNow, mark = null, now = now, zone = ZoneOffset.UTC, locale = Locale.US,
            ).first
        }
    }

    /** The seconds in [seconds] whose batch rebuilt the stamps (the first one is a stamp). */
    private fun rebuilds(stream: Stream, start: Instant, seconds: LongRange): List<Long> {
        var previous = stream.entries(start.plusSeconds(seconds.first - 1))
        assertTrue(TranscriptTimeStamps.isStamp(previous.first()))
        val result = ArrayList<Long>()
        for (second in seconds) {
            val entries = stream.entries(start.plusSeconds(second))
            if (entries.first() !== previous.first()) result += second
            previous = entries
        }
        return result
    }

    /** A new minute rebuilds the stamps once; seconds don't. */
    @Test
    fun stampsRebuildOnTheMinuteNotTheSecond() {
        val start = Instant.ofEpochSecond(1_760_000_040)
        val stream = Stream(history(start.minusSeconds(3600)), id(start.minusSeconds(1), 9998), id(start.minusSeconds(1), 9999) + "-text-0", sentNow = null)
        assertEquals(listOf(60L), rebuilds(stream, start, 1L..70L))
    }

    /** An untimed last prompt reads as sent now, so its stamps follow the second until it has a time. */
    @Test
    fun anUntimedLastPromptRebuildsStampsEachSecond() {
        val start = Instant.ofEpochSecond(1_760_000_040)
        val stream = Stream(history(start.minusSeconds(3600)), "msg_local", "msg_reply-text-0", sentNow = true)
        assertEquals((1L..5L).toList(), rebuilds(stream, start, 1L..5L))
        stream.prompt = id(start, 9998)
        assertEquals(emptyList<Long>(), rebuilds(stream, start, 7L..20L))
    }

    /** An untimed last assistant reply from a server clock ahead of the phone's reads as now, so stamps follow the second. */
    @Test
    fun anUntimedAssistantFromAServerAheadRebuildsStampsEachSecond() {
        val start = Instant.ofEpochSecond(1_760_000_040)
        val prompt = id(start.minusSeconds(60), 9998)
        val reply = id(start.plusSeconds(30), 9999) + "-text-0"
        val stream = Stream(history(start.minusSeconds(3600)), prompt, reply, sentNow = null)
        assertEquals((1L..5L).toList(), rebuilds(stream, start, 1L..5L))
    }

    /** A local untimed reply behind a timed prompt does not read as now: stamps stay on the minute. */
    @Test
    fun anUntimedLocalAssistantDoesNotRebuildStampsEachSecond() {
        val start = Instant.ofEpochSecond(1_760_000_040)
        val prompt = id(start.minusSeconds(60), 9998)
        val stream = Stream(history(start.minusSeconds(3600)), prompt, "msg_local-text-0", sentNow = null)
        assertEquals(emptyList<Long>(), rebuilds(stream, start, 1L..5L))
    }

    /** A reply whose createdAt is known does not read as now, even if its server ID is ahead. */
    @Test
    fun anAssistantWithCreatedAtDoesNotRebuildStampsEachSecond() {
        val start = Instant.ofEpochSecond(1_760_000_040)
        val history = history(start.minusSeconds(3600))
        val prompt = OpenCodeTranscriptItem.UserText(id = id(start.minusSeconds(60), 9998), text = "Prompt")
        val serverReply = id(start.plusSeconds(30), 9999)
        val cache = SessionTranscriptView.ProjectionCache()
        var previous: List<TranscriptEntry>? = null
        val rebuilt = ArrayList<Long>()
        for (second in 1L..5L) {
            val items = history + prompt + OpenCodeTranscriptItem.AssistantMarkdown(
                id = "$serverReply-text-0",
                text = "Hello $second",
                messageID = serverReply,
                createdAt = start.minusSeconds(30),
            )
            val entries = cache.resolveEntries(
                visibleItems = items, allItems = items, showsWorking = true, failedFinale = false, models = emptyList(),
                sentNow = null, mark = null, now = start.plusSeconds(second), zone = ZoneOffset.UTC, locale = Locale.US,
            ).first
            previous?.let { if (entries.first() !== it.first()) rebuilt += second }
            previous = entries
        }
        assertEquals(emptyList<Long>(), rebuilt)
    }

    /** Tail metadata changes must leave the streaming fast path and rebuild the stamps. */
    @Test
    fun projectionCacheRebuildsStampsWhenTailAssistantMetadataChanges() {
        val start = Instant.ofEpochSecond(1_760_000_040)
        val history = history(start.minusSeconds(3600))
        val prompt = OpenCodeTranscriptItem.UserText(id = id(start.minusSeconds(60), 9998), text = "Prompt")
        fun items(text: String, createdAt: Instant? = null, messageID: String? = "msg_tail") =
            history + prompt + OpenCodeTranscriptItem.AssistantMarkdown(
                id = "msg_tail-text-0", text = text, messageID = messageID, createdAt = createdAt,
            )
        val cache = SessionTranscriptView.ProjectionCache()
        fun entries(items: List<OpenCodeTranscriptItem>) = cache.resolveEntries(
            visibleItems = items, allItems = items, showsWorking = true, failedFinale = false, models = emptyList(),
            sentNow = null, mark = null, now = start, zone = ZoneOffset.UTC, locale = Locale.US,
        ).first

        val first = entries(items("Hello"))
        assertTrue(TranscriptTimeStamps.isStamp(first.first()))
        val textOnly = entries(items("Hello world"))
        assertSame("text-only streaming keeps the fast path", first.first(), textOnly.first())
        val stamped = entries(items("Hello world", createdAt = start.minusSeconds(30)))
        assertNotSame("a new createdAt must rebuild the stamps", first.first(), stamped.first())
        val renamed = entries(items("Hello world", createdAt = start.minusSeconds(30), messageID = "msg_changed"))
        assertNotSame("a changed messageID must rebuild the stamps", stamped.first(), renamed.first())
    }

    /** A prompt from a server clock ahead of the phone's reads as now, so its stamp follows the second. */
    @Test
    fun aPromptFromAServerAheadGetsItsPauseStampOnTheSecond() {
        val minute = Instant.ofEpochSecond(1_760_000_040)
        val lastReply = minute.plusSeconds(30)
        val prompt = id(minute.plusSeconds(3660), 9998)
        val stream = Stream(history(lastReply), prompt, id(minute.plusSeconds(3665), 9999) + "-text-0", sentNow = null)
        val entries = stream.entries(minute.plusSeconds(3600 + 25))
        assertTrue(entries.any { TranscriptTimeStamps.isStamp(it) && it.id.endsWith(prompt) })
        assertEquals((1L..5L).toList(), rebuilds(stream, minute.plusSeconds(3600), 1L..5L))
    }
}
