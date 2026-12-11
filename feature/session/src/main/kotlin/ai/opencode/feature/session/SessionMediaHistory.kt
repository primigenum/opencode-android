package ai.opencode.feature.session

import ai.opencode.feature.transcript.markdown.OpenCodeMarkdownBlock
import ai.opencode.feature.transcript.markdown.OpenCodeMarkdownBlock.Kind
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.AgentFileReference
import ai.opencode.server.model.OpenCodeTranscriptItem
import ai.opencode.server.model.OpenCodeTranscriptPage
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** What one scan of a session's media history produced. */
data class SessionMediaScan(
    /** Newest first, with the cursors the next scan reads from. */
    val items: List<SessionMediaRef>,
    /** What to persist: at most 25 refs, newest first. */
    val snapshot: SessionMediaSnapshot,
    val canLoadMore: Boolean,
    val failed: Boolean,
) {
    fun toItems(): List<SessionMedia.Item> = items.toItems()
}

/**
 * Fills and widens a session's media window from the server's history pages, newest first:
 * [refresh] cuts the overlap with the cached window at its newest item, [loadMore] reads on from
 * the oldest shown one. Pages are discarded once their media is extracted.
 */
class SessionMediaHistory(
    private val historyPage: suspend (OpenCodeServer, String, String?) -> OpenCodeTranscriptPage,
    private val directory: String?,
) {
    /**
     * The window as of now: reads from the newest page back until it meets [previous]'s newest
     * message, reaches 25 media items, [maximumPages] or the start of history. [updatedAtMillis] is
     * the session's updated time, so a later open can tell whether the window went stale.
     */
    suspend fun refresh(
        server: OpenCodeServer,
        sessionID: String,
        previous: SessionMediaSnapshot? = null,
        updatedAtMillis: Long = previous?.updatedAtMillis ?: 0,
        now: Instant = Instant.now(),
    ): SessionMediaScan {
        val anchor = previous?.newestMessageID
        val read = mutableListOf<SessionMediaRef>()
        val seen = HashSet<String>()
        var anchored = false
        var newestMessageID = previous?.newestMessageID
        var cursor: String? = null
        var pages = 0
        var exhausted = false
        var failed = false
        while (pages < maximumPages) {
            currentCoroutineContext().ensureActive()
            val page = try {
                historyPage(server, sessionID, cursor)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Throwable) {
                failed = true
                break
            }
            pages++
            // The wire lists a page oldest first: its last message is the newest read so far.
            if (pages == 1) newestMessageID = page.items.lastOrNull()?.id
            if (page.next != null && page.next == cursor) {
                failed = true
                break
            }
            if (page.next == null) exhausted = true
            // The anchor is a message, not a media item: a re-share of the newest item must not
            // cut the scan before media that arrived in between.
            val anchorRow = if (anchor != null) page.items.indexOfFirst { it.id == anchor } else -1
            if (anchorRow >= 0) anchored = true
            for (sourced in refsOf(page, cursor, now)) {
                if (anchored && sourced.sourceRow <= anchorRow) continue
                if (seen.add(sourced.ref.id)) read += sourced.ref
            }
            if (anchored || read.size >= SessionMediaWindows.maximumItems || exhausted) break
            cursor = page.next
        }
        val items = when {
            // A page failed midway: what was shown is still the best window.
            failed && previous != null -> previous.items
            anchored -> (read + previous?.items.orEmpty())
                .distinctBy { it.id }.take(SessionMediaWindows.maximumItems)
            read.isNotEmpty() -> read.take(SessionMediaWindows.maximumItems)
            // Nothing left at all: the session has no media any more.
            exhausted -> emptyList()
            // A partial scan that found nothing keeps what was shown rather than wiping it.
            else -> previous?.items.orEmpty().take(SessionMediaWindows.maximumItems)
        }
        val snapshot = SessionMediaSnapshot(
            items = items,
            updatedAtMillis = updatedAtMillis,
            newestMessageID = newestMessageID,
            exhausted = exhausted,
            lastAccessedMillis = now.toEpochMilli(),
        )
        return SessionMediaScan(items = items, snapshot = snapshot, canLoadMore = !failed && !exhausted, failed = failed)
    }

    /**
     * The window widened by 25 past what [shown] holds (newest first), reading on from the page
     * its oldest ref came from. [window] is what was persisted: its newest 25 come back in the
     * snapshot, while the returned items keep the whole tail.
     */
    suspend fun loadMore(
        server: OpenCodeServer,
        sessionID: String,
        window: SessionMediaSnapshot,
        shown: List<SessionMediaRef> = window.items,
        now: Instant = Instant.now(),
    ): SessionMediaScan {
        val target = maxOf(SessionMediaWindows.maximumItems, shown.size + SessionMediaWindows.maximumItems)
        val all = shown.toMutableList()
        val seen = shown.mapTo(HashSet()) { it.id }
        var cursor = shown.lastOrNull()?.pageCursor
        var pages = 0
        var exhausted = window.exhausted
        var failed = false
        while (!exhausted && all.size < target && pages < maximumPages) {
            currentCoroutineContext().ensureActive()
            val page = try {
                historyPage(server, sessionID, cursor)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Throwable) {
                failed = true
                break
            }
            pages++
            if (page.next != null && page.next == cursor) {
                failed = true
                break
            }
            if (page.next == null) exhausted = true
            for (sourced in refsOf(page, cursor, now)) {
                if (all.size >= target) break
                if (seen.add(sourced.ref.id)) all += sourced.ref
            }
            cursor = page.next
        }
        val snapshot = window.copy(
            items = all.take(SessionMediaWindows.maximumItems),
            exhausted = exhausted,
            lastAccessedMillis = now.toEpochMilli(),
        )
        return SessionMediaScan(items = all, snapshot = snapshot, canLoadMore = !failed && !exhausted, failed = failed)
    }

    companion object {
        /** The most history pages one scan reads, so a long session still answers. */
        const val maximumPages = 24
    }

    /** One page's media, newest first, each with the row it came from and the cursor that read its page. */
    private fun refsOf(page: OpenCodeTranscriptPage, cursor: String?, now: Instant): List<SourcedRef> {
        val replies = replyPaths(page.items)
        return SessionMedia.collect(page.items, directory, now) { it }.mapNotNull { item ->
            val ref = item.asRef(cursor) ?: return@mapNotNull null
            SourcedRef(item.row, if (item.isReplyFileCard(replies)) ref.copy(needsCheck = true) else ref)
        }
    }
}

/** A ref and the row of the page it was first shared in, counted from the page's oldest item. */
private data class SourcedRef(val sourceRow: Int, val ref: SessionMediaRef)

/** The paths of files a reply names as cards: Files blocks and showable Image ones. */
private fun replyPaths(items: List<OpenCodeTranscriptItem>): Set<String> = buildSet {
    SessionMedia.replyFiles(items).forEach { add(it.path) }
    for (item in items) {
        if (item !is OpenCodeTranscriptItem.AssistantMarkdown) continue
        for (block in OpenCodeMarkdownBlock.blocks(item.text)) {
            val image = block.kind as? Kind.Image ?: continue
            AgentFileReference.fromLink(image.source)?.takeIf { it.kind.showsCard }?.let { add(it.path) }
        }
    }
}

/** A reply's file card, checked before it shows; a user's or a tool's file is not one. */
private fun SessionMedia.Item.isReplyFileCard(replies: Set<String>): Boolean {
    if (origin != SessionMedia.Origin.agent) return false
    val file = content as? SessionMedia.Content.File ?: return false
    return file.reference.path in replies
}
