package ai.opencode.feature.transcript.rows

import ai.opencode.core.strings.localized
import ai.opencode.core.ui.appFormattingLocale
import ai.opencode.feature.transcript.R
import ai.opencode.feature.transcript.TranscriptEntry
import ai.opencode.server.model.OpenCodeTranscriptItem
import android.icu.text.DateFormat
import android.icu.text.DisplayContext
import android.icu.text.RelativeDateTimeFormatter
import android.icu.text.SimpleDateFormat
import android.icu.util.TimeZone
import android.icu.util.ULocale
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.Locale
import kotlin.math.roundToLong

/**
 * Centred times over each user and assistant message: the day and time over the first stamped
 * message and the first message of each local day (“Wednesday 8:24 AM”), and the time alone
 * (“2:10 PM”) over every other message.
 *
 * Times come from the message's `createdAt` when the wire carries one, else from OpenCode's
 * ascending IDs. A prompt this phone sent has a client-made ID that carries no time, so it takes
 * the first timed row of its own turn (its reply, seconds later); only the last prompt still
 * waiting for its reply counts as sent now. The clock ([now]), zone and locale are parameters,
 * so callers inject them (`DateClient`) instead of reading the system's.
 */
object TranscriptTimeStamps {
    /** Rows of centred times; their text is "<day>\t<time>", or the time alone. */
    const val PREFIX = "stamp-"

    private data class StampsCacheKey(
        val itemIDs: List<String>,
        val messageKeys: List<String?>,
        val createdAts: List<Instant?>,
        val sentNow: Boolean?,
        val nowBucket: Long,
        val zoneID: String,
        val localeID: String,
        val hour24: Boolean?,
    )

    private class Message(val key: String, val isPrompt: Boolean) {
        val indices = mutableListOf<Int>()
        var firstIndex = -1
        var createdAt: Instant? = null
    }

    private val lock = Any()
    private var lastStamps: Pair<StampsCacheKey, Map<String, String>>? = null

    /**
     * A stamp's text by message key (prompt ID or assistant message ID), for every user and
     * assistant message in [items] that has a resolvable time. A prompt with no `createdAt` or
     * timed ID (`msg_<UUID>`) takes the first timed row of its own turn before the next prompt;
     * only the last prompt, with nothing timed after it, may count as sent now where [sentNow]
     * allows it (false blocks that fallback, true forces it, null enables it when any item has an
     * explicit time). An assistant message takes its `createdAt` or its message ID's time. A
     * message without a resolvable time gets no stamp and doesn't move the day reference.
     * [hour24] is the device's 24-hour setting (null: the locale's).
     */
    fun stamps(
        items: List<OpenCodeTranscriptItem>,
        sentNow: Boolean? = null,
        now: Instant = Instant.now(),
        zone: ZoneId = ZoneId.systemDefault(),
        locale: Locale = appFormattingLocale(),
        hour24: Boolean? = null,
    ): Map<String, String> {
        val itemKeys = items.map(::messageKey)
        val createdAts = items.map(::itemCreatedAt)
        // A last message whose time follows `now` (an unanswered local prompt or a server clock
        // ahead) needs second resolution; the rest only changes on the minute.
        val nowBucket = if (dependsOnNow(items, sentNow, now)) now.epochSecond else now.epochSecond / 60
        val cacheKey = StampsCacheKey(
            itemIDs = items.map { it.id },
            messageKeys = itemKeys,
            createdAts = createdAts,
            sentNow = sentNow,
            nowBucket = nowBucket,
            zoneID = zone.id,
            localeID = locale.toLanguageTag(),
            hour24 = hour24,
        )
        synchronized(lock) { lastStamps?.let { if (it.first == cacheKey) return it.second } }

        val messages = LinkedHashMap<String, Message>()
        for ((index, item) in items.withIndex()) {
            val key = itemKeys[index] ?: continue
            val message = messages.getOrPut(key) {
                Message(key, isPrompt = TranscriptEntry.promptID(item) != null).also { it.firstIndex = index }
            }
            message.indices += index
            if (message.createdAt == null) message.createdAt = createdAts[index]
        }
        val assistantTimes = mutableMapOf<String, Instant>()
        for (message in messages.values) {
            if (message.isPrompt) continue
            (message.createdAt ?: date(message.key, now))?.let { assistantTimes[message.key] = it }
        }
        val prompts = messages.values.filter { it.isPrompt }.sortedBy { it.firstIndex }
        val resolvedSentNow = sentNow ?: items.any { explicitTime(it, now) != null }
        val result = mutableMapOf<String, String>()
        var lastStamped: Instant? = null
        var promptPosition = 0
        for (message in messages.values) {
            val time: Instant? = if (message.isPrompt) {
                val position = promptPosition++
                val nextPromptIndex = prompts.getOrNull(position + 1)?.firstIndex ?: items.size
                val turnStart = message.indices.last() + 1
                message.createdAt
                    ?: date(message.key, now)
                    ?: (turnStart until nextPromptIndex).firstNotNullOfOrNull { index ->
                        val key = itemKeys[index]
                        if (key != null && !messages.getValue(key).isPrompt) {
                            assistantTimes[key]
                        } else {
                            itemCreatedAt(items[index]) ?: date(items[index].id, now)
                        }
                    }
                    ?: if (resolvedSentNow && position == prompts.lastIndex) now else null
            } else {
                assistantTimes[message.key]
            }
            if (time == null) continue
            val showsDay = lastStamped == null ||
                time.atZone(zone).toLocalDate() != lastStamped.atZone(zone).toLocalDate()
            result[message.key] = text(time, showsDay, now, zone, locale, hour24)
            lastStamped = time
        }
        synchronized(lock) { lastStamps = cacheKey to result }
        return result
    }

    /**
     * Whether the last message's stamp follows `now` at second precision, matching the session
     * projection's clock.
     */
    private fun dependsOnNow(items: List<OpenCodeTranscriptItem>, sentNow: Boolean?, now: Instant): Boolean {
        val lastPromptIndex = items.indexOfLast { TranscriptEntry.promptID(it) != null }
        val lastAssistantIndex = items.indexOfLast(::isAssistantMessage)
        val promptDepends = lastPromptIndex >= 0 && run {
            val prompt = items[lastPromptIndex]
            if (itemCreatedAt(prompt) != null) return@run false
            val promptID = TranscriptEntry.promptID(prompt)!!
            val time = date(promptID, now)
            val readsAsNow = time == null || !time.isBefore(now)
            val laterResolvable = (lastPromptIndex + 1 until items.size).any { resolvableTime(items[it], now) != null }
            readsAsNow && !laterResolvable && sentNow != false
        }
        val assistantDepends = lastAssistantIndex > lastPromptIndex && run {
            val item = items[lastAssistantIndex]
            if (itemCreatedAt(item) != null) return@run false
            val time = assistantMessageID(item)?.let { date(it, now) }
            time != null && !time.isBefore(now)
        }
        return promptDepends || assistantDepends
    }

    /** A later row's time only pins a prompt's stamp when it doesn't itself read as `now`. */
    private fun resolvableTime(item: OpenCodeTranscriptItem, now: Instant): Instant? {
        itemCreatedAt(item)?.let { return it }
        if (!isAssistantMessage(item)) return null
        val key = assistantMessageID(item) ?: return null
        val time = date(key, now) ?: return null
        return time.takeIf { it.isBefore(now) }
    }

    private fun explicitTime(item: OpenCodeTranscriptItem, now: Instant): Instant? {
        itemCreatedAt(item)?.let { return it }
        val assistantKey = assistantMessageID(item)
        if (assistantKey != null) return date(assistantKey, now)
        return date(item.id, now)
    }

    private fun itemCreatedAt(item: OpenCodeTranscriptItem): Instant? = when (item) {
        is OpenCodeTranscriptItem.UserText -> item.createdAt
        is OpenCodeTranscriptItem.UserImages -> item.createdAt
        is OpenCodeTranscriptItem.UserFiles -> item.createdAt
        is OpenCodeTranscriptItem.AssistantMarkdown -> item.createdAt
        is OpenCodeTranscriptItem.Reasoning -> item.createdAt
        is OpenCodeTranscriptItem.Tool -> item.createdAt
        is OpenCodeTranscriptItem.RunError -> item.createdAt
        is OpenCodeTranscriptItem.RunRetry -> item.createdAt
        else -> null
    }

    private fun isAssistantMessage(item: OpenCodeTranscriptItem): Boolean = when (item) {
        is OpenCodeTranscriptItem.AssistantMarkdown,
        is OpenCodeTranscriptItem.Reasoning,
        is OpenCodeTranscriptItem.RunError,
        is OpenCodeTranscriptItem.RunRetry,
        -> true
        is OpenCodeTranscriptItem.Tool -> item.call.messageID != null
        else -> false
    }

    /** Assistant messages group by their wire message ID, deriving it from part IDs for old fixtures. */
    private fun assistantMessageID(item: OpenCodeTranscriptItem): String? = when (item) {
        is OpenCodeTranscriptItem.AssistantMarkdown -> item.messageID ?: item.id.derivedMessageID("-text-")
        is OpenCodeTranscriptItem.Reasoning -> item.messageID ?: item.id.derivedMessageID("-reasoning-")
        is OpenCodeTranscriptItem.Tool -> item.call.messageID
        is OpenCodeTranscriptItem.RunError -> item.messageID
        is OpenCodeTranscriptItem.RunRetry -> item.messageID
        else -> null
    }

    private fun String.derivedMessageID(marker: String): String {
        val index = lastIndexOf(marker)
        return if (index > 0) substring(0, index) else this
    }

    private fun messageKey(item: OpenCodeTranscriptItem): String? =
        TranscriptEntry.promptID(item) ?: assistantMessageID(item)

    /** Puts each stamp just above the message it dates, splitting tool groups at stamped messages. */
    fun inserting(stamps: Map<String, String>, entries: List<TranscriptEntry>): List<TranscriptEntry> {
        if (stamps.isEmpty()) return entries
        val result = ArrayList<TranscriptEntry>(entries.size + stamps.size)
        val emitted = mutableSetOf<String>()
        fun emitStamp(key: String): Boolean {
            val text = stamps[key] ?: return false
            if (!emitted.add(key)) return false
            result += TranscriptEntry.Single(OpenCodeTranscriptItem.Info(PREFIX + key, text))
            return true
        }
        for (entry in entries) {
            when (entry) {
                is TranscriptEntry.UserGroup -> {
                    entry.userMessageID?.let { emitStamp(it) }
                    result += entry
                }
                is TranscriptEntry.Single -> {
                    messageKey(entry.item)?.let { emitStamp(it) }
                    result += entry
                }
                is TranscriptEntry.ToolGroup -> appendToolGroup(entry, stamps, { emitStamp(it) }, result)
                is TranscriptEntry.ReplyEnd -> result += entry
            }
        }
        return result
    }

    private fun appendToolGroup(
        entry: TranscriptEntry.ToolGroup,
        stamps: Map<String, String>,
        emitStamp: (String) -> Boolean,
        result: MutableList<TranscriptEntry>,
    ) {
        if (entry.tools.none { item -> messageKey(item)?.let { it in stamps } == true }) {
            result += entry
            return
        }
        var segment = mutableListOf<OpenCodeTranscriptItem>()
        var segmentKey: String? = null
        var segmentIsFirst = true
        fun flushSegment() {
            if (segment.isEmpty()) return
            val groupID = if (segmentIsFirst) entry.groupID else segment.first().id
            result += TranscriptEntry.ToolGroup(groupID, segment.toList())
            segment = mutableListOf()
            segmentIsFirst = false
        }
        for (item in entry.tools) {
            val key = messageKey(item)?.takeIf { it in stamps }
            if (key == null) {
                segment += item
                continue
            }
            if (segmentKey == null) {
                // A Notice/shell prefix stays in its own group before the stamped message.
                if (segment.isNotEmpty()) flushSegment()
                emitStamp(key)
                segmentKey = key
                segment += item
            } else if (key == segmentKey) {
                segment += item
            } else {
                flushSegment()
                emitStamp(key)
                segmentKey = key
                segment += item
            }
        }
        flushSegment()
    }

    fun isStamp(entry: TranscriptEntry): Boolean {
        val item = (entry as? TranscriptEntry.Single)?.item as? OpenCodeTranscriptItem.Info ?: return false
        return item.id.startsWith(PREFIX)
    }

    // Times

    /** How far ahead of the phone a server's clock may be: a day, in ID units. */
    private const val maximumSkew: Long = 24L * 60 * 60 * 1000 * 0x1000
    private const val mask: Long = 0xFFFF_FFFF_FFFFL

    /**
     * When an OpenCode ID was minted. After the prefix, the server's IDs are 12 lowercase hex
     * digits holding the low 48 bits of `milliseconds × 4096 + counter` and 14 random characters
     * (a part's item ID adds a `-` suffix). They wrap every ~795 days, so the time is recovered
     * relative to [now]: up to a day ahead of it (a server clock ahead of the phone's) reads as
     * now rather than wrapping ~795 days back, and anything else as that far in the past. Other
     * IDs, such as the app's own `msg_<UUID>`, have no time.
     */
    fun date(id: String, now: Instant): Instant? {
        val value = parsedValue(id) ?: return null
        return recoveredDate(value, now)
    }

    /** Whether [id] carries an OpenCode timestamp minted at or before [milliseconds]. */
    fun isAtOrBefore(milliseconds: Long, id: String): Boolean? {
        val ahead = millisecondsAhead(milliseconds, id) ?: return null
        return ahead == 0L || ahead > HALF_RANGE
    }

    /** Whether [id] carries an OpenCode timestamp minted strictly before [milliseconds]. */
    fun isBefore(milliseconds: Long, id: String): Boolean? {
        val ahead = millisecondsAhead(milliseconds, id) ?: return null
        return ahead > HALF_RANGE
    }

    /** The 36 bits of milliseconds an ID holds, and half of them: more than that ahead is really behind. */
    private const val MS_MASK: Long = 0xF_FFFF_FFFFL
    private const val HALF_RANGE: Long = MS_MASK shr 1

    /** How far [id]'s milliseconds are ahead of [milliseconds], wrapped to the ID's 36 bits. */
    private fun millisecondsAhead(milliseconds: Long, id: String): Long? {
        if (milliseconds <= 0) return null
        val value = parsedValue(id) ?: return null
        val itemMS = (value ushr 12) and MS_MASK
        val cutoffMS = milliseconds and MS_MASK
        return (itemMS - cutoffMS) and MS_MASK
    }

    private fun parsedValue(id: String): Long? {
        val underscore = id.indexOf('_')
        if (underscore < 0) return null
        val bodyStart = underscore + 1
        var bodyEnd = bodyStart
        while (bodyEnd < id.length && id[bodyEnd] != '-') bodyEnd++
        if (bodyEnd - bodyStart != 26) return null
        var value = 0L
        for (i in bodyStart until bodyStart + 12) {
            val c = id[i]
            val digit = when (c) {
                in '0'..'9' -> c - '0'
                in 'a'..'f' -> c - 'a' + 10
                else -> return null
            }
            value = (value shl 4) or digit.toLong()
        }
        for (i in bodyStart + 12 until bodyEnd) {
            val c = id[i]
            if (c !in '0'..'9' && c !in 'A'..'Z' && c !in 'a'..'z') return null
        }
        return value
    }

    private fun recoveredDate(value: Long, now: Instant): Instant {
        val nowValue = (maxOf(0L, now.toEpochMilli()) * 0x1000) and mask
        // A server clock ahead of the phone's: its IDs are from the phone's future, by up to a
        // day of skew, and read as now.
        val ahead = (value - nowValue) and mask
        if (ahead <= maximumSkew) return now
        val distance = (nowValue - value) and mask
        return now.minusNanos((distance.toDouble() / 0x1000 * 1_000_000).roundToLong())
    }

    // Text

    private val texts = MinuteTimestampCache()

    /**
     * "Today\t2:41 PM", "Yesterday\t…", a weekday within the week, else a short date; the time
     * alone when [showsDay] is false. Locale-aware.
     */
    fun text(
        time: Instant,
        showsDay: Boolean,
        now: Instant,
        zone: ZoneId = ZoneId.systemDefault(),
        locale: Locale = appFormattingLocale(),
        hour24: Boolean? = null,
    ): String {
        // The transcript asks on every update; the same minute reads the same until the day it
        // falls on moves (Today becomes Yesterday at midnight).
        val days = daysBetween(time, now, zone)
        return texts.text(time, if (showsDay) days else -1, zone, locale, hour24) {
            uncachedText(time, showsDay, now, zone, locale, hour24)
        }
    }

    private fun daysBetween(time: Instant, now: Instant, zone: ZoneId): Int =
        ChronoUnit.DAYS.between(time.atZone(zone).toLocalDate(), now.atZone(zone).toLocalDate()).toInt()

    private fun format(skeleton: String, zone: ZoneId, locale: Locale, context: DisplayContext): DateFormat =
        DateFormat.getInstanceForSkeleton(skeleton, locale).apply {
            timeZone = TimeZone.getTimeZone(zone.id)
            setContext(context)
        }

    private fun uncachedText(time: Instant, showsDay: Boolean, now: Instant, zone: ZoneId, locale: Locale, hour24: Boolean?): String {
        // The locale's hour cycle unless the device overrides it.
        val skeleton = when (hour24) {
            true -> "Hm"
            false -> "hm"
            null -> "jm"
        }
        val clockFormat = format(skeleton, zone, locale, DisplayContext.CAPITALIZATION_FOR_STANDALONE)
        // Writes the hour at its default digits (“8:24”, never “08:24”), where ICU's best pattern
        // for some locales pads it (de: “HH:mm”).
        (clockFormat as? SimpleDateFormat)?.let { it.applyPattern(it.toPattern().replace("HH", "H").replace("hh", "h")) }
        val clock = clockFormat.format(Date.from(time))
        if (!showsDay) return clock
        return "${day(time, now, zone, locale)}\t$clock"
    }

    /** Today and Yesterday by calendar day, the weekday for the rest of the week, else “Mon, Oct 5”. */
    fun day(time: Instant, now: Instant, zone: ZoneId = ZoneId.systemDefault(), locale: Locale = appFormattingLocale()): String {
        val days = daysBetween(time, now, zone)
        val context = DisplayContext.CAPITALIZATION_FOR_BEGINNING_OF_SENTENCE
        return when (days) {
            0, 1 -> relativeDay(days, locale)
            in 2 until 7 -> format("EEEE", zone, locale, context).format(Date.from(time))
            else -> format("EEEMMMd", zone, locale, context).format(Date.from(time))
        }
    }

    private val relativeDays = mutableMapOf<String, String>()

    /** The locale's own word for today or yesterday. */
    private fun relativeDay(daysAgo: Int, locale: Locale): String {
        val key = "${locale.toLanguageTag()}|$daysAgo"
        synchronized(relativeDays) { relativeDays[key]?.let { return it } }
        val formatter = RelativeDateTimeFormatter.getInstance(
            ULocale.forLocale(locale),
            null,
            RelativeDateTimeFormatter.Style.LONG,
            DisplayContext.CAPITALIZATION_FOR_BEGINNING_OF_SENTENCE,
        )
        val direction = if (daysAgo == 0) RelativeDateTimeFormatter.Direction.THIS else RelativeDateTimeFormatter.Direction.LAST
        val word = formatter.format(direction, RelativeDateTimeFormatter.AbsoluteUnit.DAY)
        synchronized(relativeDays) { relativeDays[key] = word }
        return word
    }

    /** What TalkBack reads: “Wednesday, 8:24 AM”. */
    fun accessibilityLabel(text: String): String {
        val parts = text.split("\t", limit = 2)
        if (parts.size < 2) return text
        return localized(R.string.transcript_spoken_pair, parts[0], parts[1])
    }
}

/** Bounded minute-and-day string cache shared by transcript and drawer timestamps. */
class MinuteTimestampCache {
    private val storage = HashMap<String, String>()

    fun text(date: Instant, dayBucket: Int, zone: ZoneId, locale: Locale, hour24: Boolean? = null, make: () -> String): String {
        val key = "${date.epochSecond / 60}|$dayBucket|${locale.toLanguageTag()}|${zone.id}|$hour24"
        synchronized(storage) { storage[key]?.let { return it } }
        val formatted = make()
        synchronized(storage) {
            if (storage.size > 2_000) storage.clear()
            storage[key] = formatted
        }
        return formatted
    }
}
