package ai.opencode.feature.transcript.rows

import ai.opencode.core.ui.appFormattingLocale
import ai.opencode.feature.media.TranscriptMetrics
import ai.opencode.feature.transcript.TranscriptEntry
import ai.opencode.server.model.OpenCodeJSONValue
import ai.opencode.server.model.OpenCodePromptSource
import ai.opencode.server.model.OpenCodeRunError
import ai.opencode.server.model.OpenCodeRunRetry
import ai.opencode.server.model.OpenCodeToolCall
import ai.opencode.server.model.OpenCodeTranscriptItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import kotlin.math.abs

/**
 * Day and time stamps over every user and assistant message.
 *
 * The stamp text comes from `android.icu` (`DateFormat` skeletons, `RelativeDateTimeFormatter`),
 * which is a stub in plain JVM tests, so the class runs under Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TranscriptTimeStampsTests {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val locale = Locale.US

    private fun at(month: Int, day: Int, hour: Int, minute: Int, zone: ZoneId = this.zone): Instant =
        ZonedDateTime.of(2026, month, day, hour, minute, 0, 0, zone).toInstant()

    private fun Instant.plusSeconds(seconds: Double): Instant = plusNanos((seconds * 1_000_000_000).toLong())

    /** An ID in OpenCode's ascending format, minted at [date]. */
    private fun id(date: Instant, counter: Long = 1): String {
        val milliseconds = date.toEpochMilli()
        val value = (milliseconds * 0x1000 + counter) and 0xFFFF_FFFF_FFFFL
        return "msg_" + String.format(Locale.ROOT, "%012x", value) + "StampsFixture1"
    }

    private fun user(id: String, text: String = "Question", source: OpenCodePromptSource? = null): OpenCodeTranscriptItem =
        OpenCodeTranscriptItem.UserText(id, text, source)

    private fun reply(messageID: String): OpenCodeTranscriptItem = OpenCodeTranscriptItem.AssistantMarkdown("$messageID-text-0", "Answer")

    private fun tool(id: String, name: String = "read", messageID: String? = null): OpenCodeTranscriptItem =
        OpenCodeTranscriptItem.Tool(
            id,
            OpenCodeToolCall(
                callID = "call-$id",
                messageID = messageID,
                name = name,
                status = OpenCodeToolCall.Status.Completed,
                input = OpenCodeJSONValue.Object(emptyMap()),
                output = emptyList(),
                metadata = emptyMap(),
            ),
        )

    private fun turnReplyKey(date: Instant): String = id(date.plusSeconds(40), counter = 2)

    /** A prompt sent at [date] and its reply 40 s later. */
    private fun turn(date: Instant, text: String = "Question"): List<OpenCodeTranscriptItem> =
        listOf(user(id(date), text), reply(id(date.plusSeconds(40), counter = 2)))

    /** Whitespace as the formatter writes it (a narrow space before AM). */
    private fun plain(stamps: Map<String, String>): Map<String, String> = stamps.mapValues { it.value.replace('\u202F', ' ') }

    private fun stamps(items: List<OpenCodeTranscriptItem>, sentNow: Boolean? = null, now: Instant): Map<String, String> =
        plain(TranscriptTimeStamps.stamps(items, sentNow = sentNow, now = now, zone = zone, locale = locale))

    private fun assertClose(expected: Instant, actual: Instant?) {
        assertNotNull(actual)
        assertTrue("$actual is not $expected", abs(Duration.between(expected, actual).toNanos()) < 10_000_000)
    }

    @Test
    fun datesTheFirstMessageOfEachDayAndTimesEachMessage() {
        val now = at(10, 12, 9, 41)
        val times = listOf(
            at(10, 5, 8, 25), at(10, 5, 8, 31), at(10, 6, 8, 18), at(10, 7, 8, 24), at(10, 7, 14, 10),
            at(10, 9, 8, 40), at(10, 11, 21, 5), at(10, 12, 8, 39),
        )
        val result = stamps(times.flatMap { turn(it) }, now = now)
        assertEquals(
            mapOf(
                id(times[0]) to "Mon, Oct 5\t8:25 AM",
                turnReplyKey(times[0]) to "8:25 AM",
                id(times[1]) to "8:31 AM",
                turnReplyKey(times[1]) to "8:31 AM",
                id(times[2]) to "Tuesday\t8:18 AM",
                turnReplyKey(times[2]) to "8:18 AM",
                id(times[3]) to "Wednesday\t8:24 AM",
                turnReplyKey(times[3]) to "8:24 AM",
                id(times[4]) to "2:10 PM",
                turnReplyKey(times[4]) to "2:10 PM",
                id(times[5]) to "Friday\t8:40 AM",
                turnReplyKey(times[5]) to "8:40 AM",
                id(times[6]) to "Yesterday\t9:05 PM",
                turnReplyKey(times[6]) to "9:05 PM",
                id(times[7]) to "Today\t8:39 AM",
                turnReplyKey(times[7]) to "8:39 AM",
            ),
            result,
        )
    }

    /** Every message, prompt or reply, is stamped; a gap no longer switches a separate pause rule. */
    @Test
    fun everyMessageIsStampedAndPausesAreNotASeparateRule() {
        val now = at(10, 12, 18, 0)
        val first = at(10, 12, 8, 0)
        val short = first.plusSeconds(40.0 + 59 * 60)
        val long = first.plusSeconds(40.0 + 60 * 60 + 1)
        val items = turn(first) + turn(short) + turn(long)
        assertEquals(
            mapOf(
                id(first) to "Today\t8:00 AM",
                turnReplyKey(first) to "8:00 AM",
                id(short) to "8:59 AM",
                turnReplyKey(short) to "9:00 AM",
                id(long) to "9:00 AM",
                turnReplyKey(long) to "9:01 AM",
            ),
            stamps(items, now = now),
        )
    }

    @Test
    fun aNewDayIsDatedEvenRightAfterTheLastReply() {
        val now = at(10, 12, 9, 0)
        val late = at(10, 11, 23, 50)
        val replyTime = at(10, 12, 0, 5)
        // The reply ran past midnight; the next message is the new day's first.
        val next = at(10, 12, 0, 20)
        val items = listOf(user(id(late)), reply(id(replyTime))) + turn(next)
        val result = stamps(items, now = now)
        assertEquals("Yesterday\t11:50 PM", result[id(late)])
        assertEquals("Today\t12:05 AM", result[id(replyTime)])
        assertEquals("12:20 AM", result[id(next)])
        assertEquals("12:20 AM", result[turnReplyKey(next)])
    }

    @Test
    fun idsWithoutTimes() {
        val now = at(10, 12, 9, 41)
        // The app's own message IDs (`msg_` and a UUID) and fixture IDs carry no time.
        assertNull(TranscriptTimeStamps.date("msg_E621E1F8C36C495A93FC0C247A3E6E5F", now))
        assertNull(TranscriptTimeStamps.date("msg_00000000000000000000000000000000", now))
        assertNull(TranscriptTimeStamps.date("msg_lab_user", now))
        assertNull(TranscriptTimeStamps.date("u1", now))
        // A part's item ID carries its message's time.
        val sent = at(10, 7, 8, 24)
        assertClose(sent, TranscriptTimeStamps.date(id(sent) + "-tool-call_1", now))
    }

    @Test
    fun idsWithoutTimesStamps() {
        val now = at(10, 12, 9, 41)
        // A message sent from this phone takes its reply's time.
        val yesterday = at(10, 11, 21, 5)
        val phone = "msg_E621E1F8C36C495A93FC0C247A3E6E5F"
        val items = turn(yesterday) + listOf(user(phone), reply(id(at(10, 12, 8, 39), counter = 2)))
        assertEquals("Today\t8:39 AM", stamps(items, now = now)[phone])
        // One still waiting for its reply was sent just now.
        val waiting = turn(yesterday) + listOf(user(phone))
        assertEquals("Today\t9:41 AM", stamps(waiting, now = now)[phone])
        assertNull(stamps(waiting, sentNow = false, now = now)[phone])
        // A fixture with no times at all gets no stamps, unless it's a new session.
        val fixture = listOf(user("msg_lab_user"), reply("msg_lab_reply"), user("msg_lab_next"))
        assertTrue(stamps(fixture, now = now).isEmpty())
        assertEquals(mapOf(phone to "Today\t9:41 AM"), stamps(listOf(user(phone)), sentNow = true, now = now))
    }

    /** A server clock a little ahead of the phone's mints IDs from the phone's future: they read as now, never ~795 days back. */
    @Test
    fun aServerClockAheadOrBehindReadsAsNow() {
        val now = at(10, 12, 9, 41)
        for (skew in listOf(0.05, 40.0, 3600.0)) {
            val ahead = TranscriptTimeStamps.date(id(now.plusSeconds(skew)), now)
            assertEquals("$skew s ahead reads as now", now, ahead)
        }
        assertClose(now.minusSeconds(40), TranscriptTimeStamps.date(id(now.minusSeconds(40)), now))
        // Old IDs still read as old, up to the range's ~795 days.
        val old = now.minusSeconds(700L * 86_400)
        assertClose(old, TranscriptTimeStamps.date(id(old), now))
    }

    @Test
    fun aServerClockAheadOrBehindReadsAsNowStamps() {
        val now = at(10, 12, 9, 41)
        // A message from this phone whose reply the server dated 50 ms (or 40 s) ahead is
        // today's, and the next one isn't a new day.
        val phone = "msg_E621E1F8C36C495A93FC0C247A3E6E5F"
        val second = "msg_0A1B2C3D4E5F60718293A4B5C6D7E8F9"
        val yesterday = at(10, 11, 21, 5)
        for (skew in listOf(0.05, 40.0)) {
            // Read on the phone the moment the reply lands, still ahead of its clock.
            val replyID = id(now.plusSeconds(skew), counter = 2)
            val items = turn(yesterday) + listOf(user(phone), reply(replyID))
            val result = stamps(items, now = now)
            assertEquals("$skew s ahead", "Today\t9:41 AM", result[phone])
            assertEquals("9:41 AM", result[replyID])
            assertEquals("Yesterday\t9:05 PM", result[id(yesterday)])
            assertEquals("9:05 PM", result[turnReplyKey(yesterday)])
            assertEquals(4, result.size)
            // The next message, a minute on, is no new day.
            val nextReplyID = id(now.plusSeconds(60 + skew), counter = 2)
            val more = items + listOf(user(second), reply(nextReplyID))
            val later = stamps(more, now = now.plusSeconds(60))
            assertEquals("No spurious stamp $skew s ahead", "9:42 AM", later[second])
            assertEquals("9:42 AM", later[nextReplyID])
            assertEquals(6, later.size)
        }
    }

    /** Across the 48-bit wrap: an ID minted just before it, read just after. */
    @Test
    fun acrossTheWrap() {
        // 2^36 ms is where `ms × 4096` wraps 48 bits; the 26th wrap falls in 2026.
        val wrap = Instant.ofEpochMilli(26L * (1L shl 36))
        val now = wrap.plusSeconds(0.01)
        val before = wrap.plusSeconds(-1.0)
        assertClose(before, TranscriptTimeStamps.date(id(before), now))
        assertEquals(now, TranscriptTimeStamps.date(id(wrap.plusSeconds(0.03)), now))
        val after = wrap.plusSeconds(-0.5)
        assertClose(after, TranscriptTimeStamps.date(id(after), wrap.plusSeconds(-0.4)))
    }

    /** A message from this phone that never got a reply (stopped, or failed) has no time: it gets no stamp, and never takes a later turn's time. */
    @Test
    fun anUnansweredMessageNeverTakesALaterTurnsTime() {
        val now = at(10, 12, 9, 41)
        val stopped = "msg_0A1B2C3D4E5F60718293A4B5C6D7E8F9"
        val next = "msg_E621E1F8C36C495A93FC0C247A3E6E5F"
        val yesterday = turn(at(10, 11, 21, 5)) + listOf(user(stopped))
        // The next day's message, waiting for its reply: it's the one sent now.
        val waiting = stamps(yesterday + listOf(user(next)), now = now)
        assertNull(waiting[stopped])
        assertEquals("Today\t9:41 AM", waiting[next])
        // Its reply arrives: the stopped one still doesn't take its time.
        val answered = stamps(yesterday + listOf(user(next), reply(id(at(10, 12, 9, 41), counter = 2))), now = now.plusSeconds(60))
        assertNull(answered[stopped])
        assertEquals("Today\t9:41 AM", answered[next])
        // Nor a later prompt's own time (another client's).
        val other = at(10, 12, 8, 0)
        val fromElsewhere = stamps(yesterday + turn(other), now = now)
        assertNull(fromElsewhere[stopped])
        assertEquals("Today\t8:00 AM", fromElsewhere[id(other)])
        // Only the latest unanswered message is sent now: of two, the earlier gets none.
        val yesterdayStart = at(10, 11, 21, 5)
        val two = stamps(turn(yesterdayStart) + listOf(user(stopped), user(next)), now = now)
        assertEquals(
            mapOf(
                id(yesterdayStart) to "Yesterday\t9:05 PM",
                turnReplyKey(yesterdayStart) to "9:05 PM",
                next to "Today\t9:41 AM",
            ),
            two,
        )
    }

    /** A prompt's images and text are one message, dated once, over its first row. */
    @Test
    fun imagesAndTextAreOneMessage() {
        val now = at(10, 12, 9, 41)
        val sent = id(at(10, 12, 8, 0))
        val items = listOf(OpenCodeTranscriptItem.UserImages("$sent-images", emptyList()), user(sent))
        assertEquals(mapOf(sent to "Today\t8:00 AM"), stamps(items, now = now))
        val entries = TranscriptTimeStamps.inserting(stamps(items, now = now), TranscriptEntry.build(items))
        assertEquals(listOf(TranscriptTimeStamps.PREFIX + sent, "user-$sent-images"), entries.map { it.id })
        // `.userText` and `.userImages` with the same item ID derive distinct prompt IDs.
        assertEquals(mapOf("$sent-images" to "Today\t8:00 AM"), stamps(listOf(user("$sent-images")), now = now))
        assertEquals(mapOf(sent to "Today\t8:00 AM"), stamps(listOf(OpenCodeTranscriptItem.UserImages("$sent-images", emptyList())), now = now))
    }

    /** Voice delegations and messages another agent sent are messages in the session like any other. */
    @Test
    fun voiceAndAgentMessagesAreDatedToo() {
        val now = at(10, 12, 9, 41)
        val voice = at(10, 9, 8, 40)
        val agent = at(10, 12, 8, 0)
        val voiceReply = id(voice.plusSeconds(30), counter = 2)
        val agentReply = id(agent.plusSeconds(20), counter = 2)
        val items = listOf(user(id(voice), "Voice delegation (continued).\n\nCheck the build"), reply(voiceReply)) +
            listOf(user(id(agent), "Forwarded", source = OpenCodePromptSource.Session("ses_other")), reply(agentReply))
        assertEquals(
            mapOf(
                id(voice) to "Friday\t8:40 AM",
                voiceReply to "8:40 AM",
                id(agent) to "Today\t8:00 AM",
                agentReply to "8:00 AM",
            ),
            stamps(items, now = now),
        )
    }

    @Test
    fun daylightSavingTime() {
        val newYorkZone = ZoneId.of("America/New_York")
        fun newYork(items: List<OpenCodeTranscriptItem>, now: Instant): Map<String, String> =
            plain(TranscriptTimeStamps.stamps(items, now = now, zone = newYorkZone, locale = locale))
        // Clocks go back at 2:00 on November 1: 1:50 EDT, then 1:20 EST, is 30 minutes.
        val beforeFallBack = Instant.ofEpochSecond(1_793_512_200) // 2026-11-01 05:50 UTC, 1:50 EDT
        val afterFallBack = beforeFallBack.plusSeconds(30L * 60) // 1:20 EST
        val fallNow = beforeFallBack.plusSeconds(8L * 3600)
        val fall = newYork(turn(beforeFallBack) + turn(afterFallBack), fallNow)
        val fallKeys = listOf(
            id(beforeFallBack), id(beforeFallBack.plusSeconds(40), counter = 2),
            id(afterFallBack), id(afterFallBack.plusSeconds(40), counter = 2),
        ).sorted()
        assertEquals(fallKeys, fall.keys.sorted())
        assertEquals("Today\t1:50 AM", fall[id(beforeFallBack)])
        assertEquals("1:50 AM", fall[id(beforeFallBack.plusSeconds(40), counter = 2)])
        assertEquals("1:20 AM", fall[id(afterFallBack)])
        assertEquals("1:20 AM", fall[id(afterFallBack.plusSeconds(40), counter = 2)])
        // Clocks go forward at 2:00 on March 8: 1:50 EST, then 3:10 EDT, is 20 minutes.
        val beforeSpring = Instant.ofEpochSecond(1_772_952_600) // 2026-03-08 06:50 UTC, 1:50 EST
        val afterSpring = beforeSpring.plusSeconds(20L * 60)
        val springNow = at(3, 12, 10, 0, newYorkZone)
        val spring = newYork(turn(beforeSpring) + turn(afterSpring), springNow)
        val springKeys = listOf(
            id(beforeSpring), id(beforeSpring.plusSeconds(40), counter = 2),
            id(afterSpring), id(afterSpring.plusSeconds(40), counter = 2),
        ).sorted()
        assertEquals(springKeys, spring.keys.sorted())
        // Days are counted on the calendar across the change: March 6 is within the week of March 12.
        assertEquals("Sunday\t1:50 AM", spring[id(beforeSpring)])
        assertEquals("1:50 AM", spring[id(beforeSpring.plusSeconds(40), counter = 2)])
        assertEquals("3:10 AM", spring[id(afterSpring)])
        assertEquals("3:10 AM", spring[id(afterSpring.plusSeconds(40), counter = 2)])
        val friday = at(3, 6, 9, 0, newYorkZone)
        val thursday = at(3, 5, 9, 0, newYorkZone)
        assertEquals("Friday\t9:00 AM", newYork(turn(friday), springNow)[id(friday)])
        assertEquals("Thu, Mar 5\t9:00 AM", newYork(turn(thursday), springNow)[id(thursday)])
    }

    /** A week ago today is a date, never the weekday that also names today. */
    @Test
    fun aWeekAgoIsADate() {
        val now = at(10, 12, 9, 41)
        val lastMonday = at(10, 5, 10, 0)
        assertEquals("Mon, Oct 5\t10:00 AM", stamps(turn(lastMonday), now = now)[id(lastMonday)])
    }

    @Test
    fun insertsEachStampAboveItsMessage() {
        val now = at(10, 12, 9, 41)
        val items = turn(at(10, 11, 9, 0)) + turn(at(10, 12, 9, 0))
        val entries = TranscriptTimeStamps.inserting(stamps(items, now = now), TranscriptEntry.build(items))
        val kinds = entries.map { entry ->
            when {
                TranscriptTimeStamps.isStamp(entry) -> "stamp"
                entry is TranscriptEntry.UserGroup -> "user"
                entry is TranscriptEntry.ReplyEnd -> "end"
                else -> "reply"
            }
        }
        assertEquals(
            listOf("stamp", "user", "stamp", "reply", "end", "stamp", "user", "stamp", "reply", "end"),
            kinds,
        )
        // Above the message it dates: 16 over, 4 under.
        val stamps = entries.filter(TranscriptTimeStamps::isStamp)
        assertEquals(4, stamps.size)
        for (stamp in stamps) {
            assertEquals(TranscriptMetrics.sectionHalf, stamp.rowInsets.top)
            assertEquals(TranscriptMetrics.compact, stamp.rowInsets.bottom)
        }
    }

    @Test
    fun stampsUserAndAssistantMessagesByDay() {
        val now = at(10, 12, 12, 0)
        val first = at(10, 11, 23, 50)
        val replyTime = at(10, 12, 0, 5)
        val next = at(10, 12, 8, 0)
        val nextReply = at(10, 12, 8, 1)
        val items = listOf(user(id(first)), reply(id(replyTime))) +
            listOf(user(id(next)), reply(id(nextReply)))
        val result = stamps(items, now = now)
        assertEquals("Yesterday\t11:50 PM", result[id(first)])
        assertEquals("Today\t12:05 AM", result[id(replyTime)])
        assertEquals("8:00 AM", result[id(next)])
        assertEquals("8:01 AM", result[id(nextReply)])
    }

    @Test
    fun createdAtWinsOverTheIdTime() {
        val now = at(10, 12, 9, 41)
        val userIDTime = at(10, 12, 8, 0)
        val userCreated = at(10, 12, 8, 45)
        val replyIDTime = at(10, 12, 8, 1)
        val replyCreated = at(10, 12, 8, 50)
        val items = listOf(
            OpenCodeTranscriptItem.UserText(id(userIDTime), "Question", createdAt = userCreated),
            OpenCodeTranscriptItem.AssistantMarkdown(
                id = id(replyIDTime) + "-text-0",
                text = "Answer",
                messageID = id(replyIDTime),
                createdAt = replyCreated,
            ),
        )
        assertEquals(
            mapOf(id(userIDTime) to "Today\t8:45 AM", id(replyIDTime) to "8:50 AM"),
            stamps(items, now = now),
        )
        val phone = "msg_E621E1F8C36C495A93FC0C247A3E6E5F"
        val local = listOf(
            user(phone),
            OpenCodeTranscriptItem.AssistantMarkdown(
                id = id(replyIDTime) + "-text-1",
                text = "Answer",
                messageID = id(replyIDTime),
                createdAt = replyCreated,
            ),
        )
        assertEquals(
            mapOf(phone to "Today\t8:50 AM", id(replyIDTime) to "8:50 AM"),
            stamps(local, now = now),
        )
    }

    @Test
    fun anUntimedAssistantIsNotStampedAndDoesNotChangeTheDay() {
        val now = at(10, 12, 9, 41)
        val first = at(10, 11, 21, 5)
        val second = at(10, 11, 21, 30)
        val third = at(10, 12, 8, 0)
        val items = listOf(
            user(id(first)),
            reply("msg_live"),
            user(id(second)),
            reply("msg_live_reply"),
            user(id(third)),
        )
        val result = stamps(items, now = now)
        assertNull(result["msg_live"])
        assertNull(result["msg_live_reply"])
        assertEquals(
            mapOf(
                id(first) to "Yesterday\t9:05 PM",
                id(second) to "9:30 PM",
                id(third) to "Today\t8:00 AM",
            ),
            result,
        )
    }

    @Test
    fun aMessageWithSeveralRowsGetsOneStamp() {
        val now = at(10, 12, 9, 41)
        val prompt = id(at(10, 12, 8, 0))
        val replyID = id(at(10, 12, 8, 0).plusSeconds(30), counter = 2)
        val items = listOf(
            OpenCodeTranscriptItem.UserImages("$prompt-images", emptyList()),
            user(prompt),
            OpenCodeTranscriptItem.Reasoning("$replyID-reasoning-0", "Think", messageID = replyID),
            tool("$replyID-tool-1", "read", replyID),
            OpenCodeTranscriptItem.AssistantMarkdown("$replyID-text-0", "Answer", messageID = replyID),
        )
        val result = stamps(items, now = now)
        assertEquals(mapOf(prompt to "Today\t8:00 AM", replyID to "8:00 AM"), result)
        val entries = TranscriptTimeStamps.inserting(result, TranscriptEntry.build(items))
        assertEquals(
            listOf(TranscriptTimeStamps.PREFIX + prompt, TranscriptTimeStamps.PREFIX + replyID),
            entries.filter(TranscriptTimeStamps::isStamp).map { it.id },
        )
    }

    @Test
    fun toolsWithoutMessagesAreNotStamped() {
        val now = at(10, 12, 9, 41)
        val prompt = id(at(10, 12, 8, 0))
        val replyID = id(at(10, 12, 8, 0).plusSeconds(30), counter = 2)
        val items = listOf(
            user(prompt),
            tool("$replyID-tool-1", "shell", messageID = null),
            tool("msg_live-tool-2", "skill", messageID = null),
            OpenCodeTranscriptItem.RunError("msg_live-error", OpenCodeRunError("aborted", "Stopped"), messageID = null),
            OpenCodeTranscriptItem.AssistantMarkdown("$replyID-text-0", "Answer", messageID = replyID),
        )
        assertEquals(
            mapOf(prompt to "Today\t8:00 AM", replyID to "8:00 AM"),
            stamps(items, now = now),
        )
    }

    @Test
    fun insertingKeepsToolsOfOneMessageInOneGroup() {
        val prompt = id(at(10, 12, 8, 0))
        val replyID = id(at(10, 12, 8, 0).plusSeconds(30), counter = 2)
        val items = listOf(
            user(prompt),
            tool("$replyID-tool-1", messageID = replyID),
            tool("$replyID-tool-2", messageID = replyID),
            OpenCodeTranscriptItem.AssistantMarkdown("$replyID-text-0", "Answer", messageID = replyID),
        )
        val map = mapOf(prompt to "Today\t8:00 AM", replyID to "8:00 AM")
        val entries = TranscriptTimeStamps.inserting(map, TranscriptEntry.build(items))
        assertEquals(
            listOf(
                TranscriptTimeStamps.PREFIX + prompt,
                "user-$prompt",
                TranscriptTimeStamps.PREFIX + replyID,
                "group-$replyID-tool-1",
                "$replyID-text-0",
                "reply-end-$replyID-text-0",
            ),
            entries.map { it.id },
        )
        val group = entries.filterIsInstance<TranscriptEntry.ToolGroup>().single()
        assertEquals(listOf("$replyID-tool-1", "$replyID-tool-2"), group.tools.map { it.id })
    }

    @Test
    fun insertingKeepsToolGroupsWholeAcrossStampedMessages() {
        val first = id(at(10, 12, 8, 0))
        val second = id(at(10, 12, 8, 0).plusSeconds(30), counter = 2)
        val items = listOf(
            tool("$first-tool-1", messageID = first),
            OpenCodeTranscriptItem.Notice("notice-1", "Still working"),
            tool("$first-tool-2", messageID = first),
            tool("$second-tool-1", messageID = second),
            tool("$second-tool-2", messageID = second),
        )
        val map = mapOf(first to "Today\t8:00 AM", second to "8:00 AM")
        val entries = TranscriptTimeStamps.inserting(map, TranscriptEntry.build(items))
        assertEquals(
            listOf(
                TranscriptTimeStamps.PREFIX + first,
                "group-$first-tool-1",
            ),
            entries.map { it.id },
        )
        val group = entries.filterIsInstance<TranscriptEntry.ToolGroup>().single()
        assertEquals(
            listOf("$first-tool-1", "notice-1", "$first-tool-2", "$second-tool-1", "$second-tool-2"),
            group.tools.map { it.id },
        )
    }

    @Test
    fun insertingKeepsKeylessToolPrefixInTheSameGroup() {
        val first = id(at(10, 12, 8, 0))
        val second = id(at(10, 12, 8, 0).plusSeconds(30), counter = 2)
        val items = listOf(
            tool("msg_live-tool-prefix", "shell", messageID = null),
            OpenCodeTranscriptItem.Notice("notice-prefix", "Started shell"),
            tool("msg_unstamped-tool-3", messageID = "msg_unstamped"),
            tool("$first-tool-1", messageID = first),
            tool("$second-tool-1", messageID = second),
        )
        val map = mapOf(first to "Today\t8:00 AM", second to "8:00 AM")
        val entries = TranscriptTimeStamps.inserting(map, TranscriptEntry.build(items))
        assertEquals(
            listOf(
                TranscriptTimeStamps.PREFIX + first,
                "group-msg_live-tool-prefix",
            ),
            entries.map { it.id },
        )
        val group = entries.filterIsInstance<TranscriptEntry.ToolGroup>().single()
        assertEquals(
            listOf(
                "msg_live-tool-prefix",
                "notice-prefix",
                "msg_unstamped-tool-3",
                "$first-tool-1",
                "$second-tool-1",
            ),
            group.tools.map { it.id },
        )
    }

    @Test
    fun insertingLeavesToolGroupWithoutStampedMessagesUnchanged() {
        val group = TranscriptEntry.ToolGroup(
            "msg_live-tool-1",
            listOf(
                tool("msg_live-tool-1", "shell", messageID = null),
                OpenCodeTranscriptItem.Notice("notice-1", "Ran shell"),
            ),
        )
        val entries = TranscriptTimeStamps.inserting(mapOf("msg_other" to "8:00 AM"), listOf(group))
        assertEquals(listOf(group), entries)
        assertTrue(entries.single() === group)
    }

    @Test
    fun noDuplicatedStampWhenAssistantTextPrecedesItsTools() {
        val prompt = id(at(10, 12, 8, 0))
        val replyID = id(at(10, 12, 8, 0).plusSeconds(30), counter = 2)
        val items = listOf(
            user(prompt),
            OpenCodeTranscriptItem.AssistantMarkdown("$replyID-text-0", "Answer", messageID = replyID),
            tool("$replyID-tool-1", messageID = replyID),
        )
        val map = mapOf(prompt to "Today\t8:00 AM", replyID to "8:00 AM")
        val entries = TranscriptTimeStamps.inserting(map, TranscriptEntry.build(items))
        assertEquals(
            listOf(
                TranscriptTimeStamps.PREFIX + prompt,
                "user-$prompt",
                TranscriptTimeStamps.PREFIX + replyID,
                "$replyID-text-0",
                "group-$replyID-tool-1",
                "reply-end-$replyID-text-0",
            ),
            entries.map { it.id },
        )
    }

    @Test
    fun insertingKeepsAGroupUnstampedWhenItsFirstStampedKeyAlreadyEmitted() {
        val prompt = id(at(10, 12, 8, 0))
        val replyA = id(at(10, 12, 8, 0).plusSeconds(30), counter = 2)
        val replyB = id(at(10, 12, 8, 1), counter = 3)
        val items = listOf(
            user(prompt),
            OpenCodeTranscriptItem.AssistantMarkdown("$replyA-text-0", "Answer", messageID = replyA),
            tool("$replyA-tool-1", messageID = replyA),
            tool("$replyB-tool-1", messageID = replyB),
            OpenCodeTranscriptItem.AssistantMarkdown("$replyB-text-0", "Answer", messageID = replyB),
        )
        val map = mapOf(prompt to "Today\t8:00 AM", replyA to "8:00 AM", replyB to "8:01 AM")
        val entries = TranscriptTimeStamps.inserting(map, TranscriptEntry.build(items))
        assertEquals(
            listOf(
                TranscriptTimeStamps.PREFIX + prompt,
                "user-$prompt",
                TranscriptTimeStamps.PREFIX + replyA,
                "$replyA-text-0",
                "group-$replyA-tool-1",
                TranscriptTimeStamps.PREFIX + replyB,
                "$replyB-text-0",
                "reply-end-$replyB-text-0",
            ),
            entries.map { it.id },
        )
        val group = entries.filterIsInstance<TranscriptEntry.ToolGroup>().single()
        assertEquals(listOf("$replyA-tool-1", "$replyB-tool-1"), group.tools.map { it.id })
    }

    @Test
    fun changingCreatedAtOrMessageIDInvalidatesTheCache() {
        val now = at(10, 12, 9, 41)
        val prompt = id(at(10, 12, 8, 0))
        assertEquals(
            mapOf(prompt to "Today\t8:00 AM"),
            stamps(listOf(OpenCodeTranscriptItem.UserText(prompt, "Question", createdAt = at(10, 12, 8, 0))), now = now),
        )
        assertEquals(
            mapOf(prompt to "Today\t7:15 AM"),
            stamps(listOf(OpenCodeTranscriptItem.UserText(prompt, "Question", createdAt = at(10, 12, 7, 15))), now = now),
        )

        val replyID = id(at(10, 12, 8, 1), counter = 2)
        val itemID = "$replyID-text-0"
        assertEquals(
            mapOf(replyID to "Today\t8:01 AM"),
            stamps(listOf(OpenCodeTranscriptItem.AssistantMarkdown(itemID, "Answer")), now = now),
        )
        val renamedID = id(at(10, 12, 7, 30), counter = 3)
        assertEquals(
            mapOf(renamedID to "Today\t7:30 AM"),
            stamps(listOf(OpenCodeTranscriptItem.AssistantMarkdown(itemID, "Answer", messageID = renamedID)), now = now),
        )
    }

    @Test
    fun reasoningFallbackAndRunRowsUseTheirMessageIDs() {
        val now = at(10, 12, 9, 41)
        val reasoningMessage = id(at(10, 12, 8, 0), counter = 2)
        val errorMessage = id(at(10, 12, 8, 10), counter = 3)
        val retryMessage = id(at(10, 12, 8, 20), counter = 4)
        val items = listOf(
            OpenCodeTranscriptItem.Reasoning("$reasoningMessage-reasoning-0", "Think"),
            OpenCodeTranscriptItem.RunError("$errorMessage-error", OpenCodeRunError("aborted", "Stopped"), messageID = errorMessage),
            OpenCodeTranscriptItem.RunRetry(
                "$retryMessage-retry",
                OpenCodeRunRetry(1, at(10, 12, 8, 21), OpenCodeRunError("rate", "Limit")),
                messageID = retryMessage,
            ),
            OpenCodeTranscriptItem.Notice("$reasoningMessage-notice", "Working"),
        )
        assertEquals(
            mapOf(
                reasoningMessage to "Today\t8:00 AM",
                errorMessage to "8:10 AM",
                retryMessage to "8:20 AM",
            ),
            stamps(items, now = now),
        )
    }

    @Test
    fun sharedStampHelpersClassifyToolRunRowsAndClockBuckets() {
        val now = at(10, 12, 9, 41)
        val replyID = id(at(10, 12, 8, 0), counter = 2)
        val errorID = id(at(10, 12, 8, 10), counter = 3)
        val retryID = id(at(10, 12, 8, 20), counter = 4)
        val reply = OpenCodeTranscriptItem.AssistantMarkdown("$replyID-text-0", "Answer")
        val legacyReply = OpenCodeTranscriptItem.AssistantMarkdown("$replyID-text-0", "Answer", messageID = null)
        val toolWithMessage = tool("$replyID-tool-1", messageID = replyID)
        val toolWithoutMessage = tool("msg_live-tool-shell", "shell", messageID = null)
        val error = OpenCodeTranscriptItem.RunError("$errorID-error", OpenCodeRunError("aborted", "Stopped"), messageID = null)
        val retry = OpenCodeTranscriptItem.RunRetry(
            "$retryID-retry",
            OpenCodeRunRetry(1, at(10, 12, 8, 21), OpenCodeRunError("rate", "Limit")),
            messageID = retryID,
        )
        assertEquals(replyID, TranscriptTimeStamps.assistantMessageID(reply))
        assertEquals(replyID, TranscriptTimeStamps.assistantMessageID(legacyReply))
        assertEquals(replyID, TranscriptTimeStamps.assistantMessageID(toolWithMessage))
        assertNull(TranscriptTimeStamps.assistantMessageID(toolWithoutMessage))
        assertNull(TranscriptTimeStamps.assistantMessageID(error))
        assertEquals(retryID, TranscriptTimeStamps.assistantMessageID(retry))
        assertEquals(true, TranscriptTimeStamps.isAssistantMessage(error))
        assertEquals(false, TranscriptTimeStamps.isAssistantMessage(toolWithoutMessage))
        assertEquals(replyID, TranscriptTimeStamps.messageKey(reply))
        assertNull(TranscriptTimeStamps.messageKey(error))
        assertNull(TranscriptTimeStamps.itemCreatedAt(reply))

        val localPrompt = OpenCodeTranscriptItem.UserText("msg_local", "Question")
        assertEquals(now.epochSecond / 60, TranscriptTimeStamps.stampClock(listOf(reply), now, sentNow = null))
        assertEquals(now.epochSecond, TranscriptTimeStamps.stampClock(listOf(localPrompt), now, sentNow = true))
        assertEquals(now.epochSecond / 60, TranscriptTimeStamps.stampClock(listOf(localPrompt), now, sentNow = false))
    }

    @Test
    fun insertingDatesRunErrorsByTheirMessageID() {
        val prompt = id(at(10, 12, 8, 0))
        val replyID = id(at(10, 12, 8, 0).plusSeconds(30), counter = 2)
        val items = listOf(
            user(prompt),
            OpenCodeTranscriptItem.RunError("$replyID-error", OpenCodeRunError("aborted", "Stopped"), messageID = replyID),
        )
        val map = stamps(items, now = at(10, 12, 9, 41))
        assertEquals(mapOf(prompt to "Today\t8:00 AM", replyID to "8:00 AM"), map)
        val entries = TranscriptTimeStamps.inserting(map, TranscriptEntry.build(items))
        assertEquals(
            listOf(
                TranscriptTimeStamps.PREFIX + prompt,
                "user-$prompt",
                TranscriptTimeStamps.PREFIX + replyID,
                "$replyID-error",
            ),
            entries.map { it.id },
        )
    }

    @Test
    fun insertingKeepsKeylessToolRowsInOneGroup() {
        val first = id(at(10, 12, 8, 0), counter = 2)
        val second = id(at(10, 12, 8, 30), counter = 3)
        val items = listOf(
            tool("$first-tool-1", messageID = first),
            tool("msg_live-tool-shell", "shell", messageID = null),
            OpenCodeTranscriptItem.Notice("notice-between", "Ran shell"),
            tool("$second-tool-1", messageID = second),
        )
        val map = mapOf(first to "Today\t8:00 AM", second to "8:30 AM")
        val entries = TranscriptTimeStamps.inserting(map, TranscriptEntry.build(items))
        assertEquals(
            listOf(
                TranscriptTimeStamps.PREFIX + first,
                "group-$first-tool-1",
            ),
            entries.map { it.id },
        )
        val group = entries.filterIsInstance<TranscriptEntry.ToolGroup>().single()
        assertEquals(
            listOf("$first-tool-1", "msg_live-tool-shell", "notice-between", "$second-tool-1"),
            group.tools.map { it.id },
        )
    }

    @Test
    fun wireCompletingCreatedAtInvalidatesTheCache() {
        val now = at(10, 12, 9, 41)
        val replyID = id(at(10, 12, 8, 1), counter = 2)
        val itemID = "$replyID-text-0"
        assertEquals(
            mapOf(replyID to "Today\t8:01 AM"),
            stamps(listOf(OpenCodeTranscriptItem.AssistantMarkdown(itemID, "Answer", messageID = replyID)), now = now),
        )
        val completed = at(10, 12, 8, 45)
        assertEquals(
            mapOf(replyID to "Today\t8:45 AM"),
            stamps(listOf(OpenCodeTranscriptItem.AssistantMarkdown(itemID, "Answer", messageID = replyID, createdAt = completed)), now = now),
        )
    }

    @Test
    fun insertingSameDayMessagesAlternatesStampsAndRows() {
        val now = at(10, 12, 9, 41)
        val first = id(at(10, 12, 8, 0))
        val second = id(at(10, 12, 8, 30))
        val items = listOf(user(first), user(second))
        val map = stamps(items, now = now)
        assertEquals(mapOf(first to "Today\t8:00 AM", second to "8:30 AM"), map)
        val entries = TranscriptTimeStamps.inserting(map, TranscriptEntry.build(items))
        assertEquals(
            listOf(
                TranscriptTimeStamps.PREFIX + first,
                "user-$first",
                TranscriptTimeStamps.PREFIX + second,
                "user-$second",
            ),
            entries.map { it.id },
        )
        for (stamp in entries.filter(TranscriptTimeStamps::isStamp)) {
            assertEquals(TranscriptMetrics.sectionHalf, stamp.rowInsets.top)
            assertEquals(TranscriptMetrics.compact, stamp.rowInsets.bottom)
        }
    }

    @Test
    fun readsAsDayCommaTime() {
        assertEquals("Wednesday, 8:24 AM", TranscriptTimeStamps.accessibilityLabel("Wednesday\t8:24 AM"))
        assertEquals("2:10 PM", TranscriptTimeStamps.accessibilityLabel("2:10 PM"))
    }

    @Test
    fun aLimitResetsAtATimeTodayOrADateAndTime() {
        val now = at(12, 3, 19, 0)
        fun reset(at: Instant, hour24: Boolean? = null) = TranscriptTimeStamps.reset(at, now, zone, locale, hour24).replace('\u202F', ' ')
        assertEquals("11:56 PM", reset(at(12, 3, 23, 56)))
        assertEquals("Dec 4, 12:56 AM", reset(at(12, 4, 0, 56)))
        assertEquals("Dec 4, 00:56", reset(at(12, 4, 0, 56), hour24 = true))
    }

    @Test
    fun followsTheLocale() {
        val german = Locale.GERMANY
        val now = at(10, 12, 9, 41)
        val wednesday = at(10, 7, 8, 24)
        val today = at(10, 12, 8, 0)
        val result = TranscriptTimeStamps.stamps(turn(wednesday) + turn(today), now = now, zone = zone, locale = german)
        assertEquals("Mittwoch\t8:24", result[id(wednesday)])
        assertEquals("8:24", result[turnReplyKey(wednesday)])
        assertEquals("Heute\t8:00", result[id(today)])
        assertEquals("8:00", result[turnReplyKey(today)])
    }

    /** English words, the region's formats. */
    @Test
    fun writesEnglishInTheUsersRegion() {
        assertEquals(Locale.forLanguageTag("en-DE"), appFormattingLocale(Locale.GERMANY))
        assertEquals(Locale.forLanguageTag("en-EG"), appFormattingLocale(Locale.forLanguageTag("ar-EG")))
        assertEquals(Locale.forLanguageTag("en"), appFormattingLocale(Locale.forLanguageTag("ar")))
        assertEquals(Locale.forLanguageTag("en-TW-u-hc-h23"), appFormattingLocale(Locale.forLanguageTag("zh-Hant-TW-u-hc-h23")))
        assertEquals(Locale.US, appFormattingLocale(Locale.US))
        val now = at(10, 12, 9, 41)
        val wednesday = at(10, 7, 21, 5)
        val yesterday = at(10, 11, 21, 5)
        val items = turn(wednesday) + turn(yesterday)
        val german = TranscriptTimeStamps.stamps(items, now = now, zone = zone, locale = appFormattingLocale(Locale.GERMANY))
        assertEquals("Wednesday\t21:05", german[id(wednesday)])
        assertEquals("21:05", german[turnReplyKey(wednesday)])
        assertEquals("Yesterday\t21:05", german[id(yesterday)])
        assertEquals("21:05", german[turnReplyKey(yesterday)])
        val arabic = plain(TranscriptTimeStamps.stamps(items, now = now, zone = zone, locale = appFormattingLocale(Locale.forLanguageTag("ar"))))
        assertEquals("Yesterday\t9:05 PM", arabic[id(yesterday)])
        assertEquals("9:05 PM", arabic[turnReplyKey(yesterday)])
    }
}
