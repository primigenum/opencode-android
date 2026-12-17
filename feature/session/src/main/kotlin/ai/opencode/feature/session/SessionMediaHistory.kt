package ai.opencode.feature.session

import ai.opencode.feature.transcript.markdown.OpenCodeMarkdownBlock
import ai.opencode.feature.transcript.markdown.OpenCodeMarkdownBlock.Kind
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.AgentFileReference
import ai.opencode.server.model.OpenCodeSessionDescendants
import ai.opencode.server.model.OpenCodeTranscriptItem
import ai.opencode.server.model.OpenCodeTranscriptPage
import java.security.MessageDigest
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** The root and its descendants: the sessions whose Media items feed one window. */
data class SessionMediaFamily(
    val root: SessionMediaSource,
    val descendants: List<SessionMediaSource> = emptyList(),
    val truncated: Boolean = false,
) {
    val sources: List<SessionMediaSource> get() = listOf(root) + descendants

    /** IDs + updatedAt + revertMessageID of root and children + snapshot version. */
    val signature: String get() = sessionMediaFamilySignature(sources)
}

/** Signature of the family, stable against descendant order. */
internal fun sessionMediaFamilySignature(sources: List<SessionMediaSource>): String {
    val root = sources.first()
    val rest = sources.drop(1).distinctBy { it.sessionID }.sortedBy { it.sessionID }
    val text = buildString {
        append(SessionMediaSnapshot.formatVersion)
        for (source in listOf(root) + rest) {
            append('|')
            append(source.sessionID)
            append(':')
            append(source.updatedAtMillis)
            append(':')
            append(source.revertMessageID.orEmpty())
        }
    }
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

/** What one operation on a Media window produced. */
data class SessionMediaScan(
    /** The combined window, newest first (25 by default, 25 more after Load More). */
    val items: List<SessionMediaRef>,
    /** The root source's snapshot, with the family signature set. */
    val snapshot: SessionMediaSnapshot,
    val canLoadMore: Boolean,
    /** The root failed: its previous window is kept rather than replaced. */
    val failed: Boolean,
    /** Every source snapshot touched by this operation, by session ID, to persist together. */
    val snapshots: Map<String, SessionMediaSnapshot> = emptyMap(),
    /** The family this window was merged from. */
    val family: SessionMediaFamily? = null,
) {
    fun toItems(): List<SessionMedia.Item> = items.toItems()
}

private enum class SourceMode { Cached, Incremental, Full }

private enum class RequestKind { Head, Depth }

private data class PageRequest(val kind: RequestKind, val cursor: String?)

private class SourceWork(
    val source: SessionMediaSource,
    val isRoot: Boolean,
    val mode: SourceMode,
    val previous: SessionMediaSnapshot?,
) {
    val items = mutableListOf<SessionMediaRef>()
    var newestMessageID: String? = null
    var nextCursor: String? = null
    var exhausted = false
    var failed = false
    var revertBoundaryReached = false
    var oldestReadMillis: Long? = null
    var headDone = true
    var headFirstPage = false
    var headCursor: String? = null
    var headAnchor: String? = null
    var headNewest: String? = null
    var headBoundaryReached = false
    var headOldestReadMillis: Long? = null
    var headRefs = mutableListOf<SessionMediaRef>()
    var firstPageDone = true
    var started = true
    var pagesRead = 0

    fun nextRequest(): PageRequest? {
        if (failed) return null
        if (mode == SourceMode.Incremental && !headDone) return PageRequest(RequestKind.Head, headCursor)
        if (exhausted) return null
        if (mode == SourceMode.Full && !started) return PageRequest(RequestKind.Depth, null)
        val cursor = nextCursor ?: return null
        return PageRequest(RequestKind.Depth, cursor)
    }

    fun toSnapshot(signature: String, nowMillis: Long): SessionMediaSnapshot = SessionMediaSnapshot(
        items = if (isRoot) items.toList() else items.imagesOnly(),
        updatedAtMillis = source.updatedAtMillis,
        newestMessageID = newestMessageID,
        exhausted = exhausted,
        lastAccessedMillis = nowMillis,
        version = SessionMediaSnapshot.formatVersion,
        source = source,
        nextCursor = nextCursor,
        failed = failed,
        familySignature = if (isRoot) signature else null,
        revertBoundaryReached = revertBoundaryReached,
        oldestReadMillis = oldestReadMillis,
    )
}

private sealed interface PageResult {
    val request: PageRequest

    data class Success(val page: OpenCodeTranscriptPage, override val request: PageRequest) : PageResult
    data class Failure(override val request: PageRequest) : PageResult
}

/**
 * Fills and widens Session Media from the root session and its descendants. Each source keeps an
 * incremental cache (anchor, next older cursor, Media-only buffer); operations fuse their items
 * by real message time, bound pages and concurrency, isolate a failing child and cancel
 * cooperatively.
 */
class SessionMediaHistory(
    private val historyPage: suspend (OpenCodeServer, String, String?) -> OpenCodeTranscriptPage,
    private val descendants: suspend (OpenCodeServer, String) -> OpenCodeSessionDescendants =
        { _, _ -> OpenCodeSessionDescendants(emptyList()) },
) {
    /** Discovers the root and its descendants by `parentID`, root first, capped at 32 descendants. */
    suspend fun family(server: OpenCodeServer, root: SessionMediaSource): SessionMediaFamily {
        val found = descendants(server, root.sessionID)
        val seen = hashSetOf(root.sessionID)
        val all = mutableListOf<SessionMediaSource>()
        for (session in found.sessions) {
            if (!seen.add(session.id)) continue
            all += session.toMediaSource()
        }
        val children = all.take(maximumDescendants)
        return SessionMediaFamily(root, children, found.truncated || children.size < all.size)
    }

    /**
     * Resolves the family for an operation. A failed descendant listing falls back to the root
     * alone: the parent's media still opens, and the next successful listing changes the
     * signature so the aggregate rescans.
     */
    private suspend fun resolveFamily(
        server: OpenCodeServer,
        root: SessionMediaSource,
        explicit: SessionMediaFamily?,
    ): SessionMediaFamily {
        if (explicit != null) return explicit
        return try {
            family(server, root)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            SessionMediaFamily(root, emptyList(), truncated = true)
        }
    }

    /** Opens or refreshes the combined Media window (top 25 by default). */
    suspend fun refresh(
        server: OpenCodeServer,
        root: SessionMediaSource,
        windows: SessionMediaWindows = SessionMediaWindows(),
        now: Instant = Instant.now(),
        family: SessionMediaFamily? = null,
    ): SessionMediaScan = scan(
        server = server,
        family = resolveFamily(server, root, family),
        windows = windows,
        now = now,
        shown = emptyList(),
        loadMore = false,
    )

    /** Widens the combined window by the next 25 items, advancing only needed cursors. */
    suspend fun loadMore(
        server: OpenCodeServer,
        root: SessionMediaSource,
        windows: SessionMediaWindows = SessionMediaWindows(),
        shown: List<SessionMediaRef> = emptyList(),
        now: Instant = Instant.now(),
        family: SessionMediaFamily? = null,
    ): SessionMediaScan = scan(
        server = server,
        family = resolveFamily(server, root, family),
        windows = windows,
        now = now,
        shown = shown,
        loadMore = true,
    )

    private suspend fun scan(
        server: OpenCodeServer,
        family: SessionMediaFamily,
        windows: SessionMediaWindows,
        now: Instant,
        shown: List<SessionMediaRef>,
        loadMore: Boolean,
    ): SessionMediaScan {
        val nowMillis = now.toEpochMilli()
        val signature = family.signature
        val sources = family.sources.distinctBy { it.sessionID }
        val rootSource = sources.first()
        val works = sources.map { source ->
            initWork(server.persistenceID, source, source.sessionID == rootSource.sessionID, windows, nowMillis)
        }
        val rootWork = works.first()
        if (!loadMore && works.all { it.mode == SourceMode.Cached } && rootWork.previous?.familySignature == signature && !rootWork.failed) {
            return cachedScan(family, signature, works, nowMillis)
        }

        var totalPages = 0
        var rootFailed = rootWork.failed

        suspend fun fetch(requests: List<Pair<SourceWork, PageRequest>>) {
            if (requests.isEmpty()) return
            currentCoroutineContext().ensureActive()
            for ((work, _) in requests) {
                work.pagesRead++
                totalPages++
            }
            val results = coroutineScope {
                val pending = requests.map { (work, request) ->
                    val deferred = async {
                        try {
                            PageResult.Success(historyPage(server, work.source.sessionID, request.cursor), request)
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (_: Throwable) {
                            PageResult.Failure(request)
                        }
                    }
                    work to deferred
                }
                pending.map { (work, deferred) -> work to deferred.await() }
            }
            currentCoroutineContext().ensureActive()
            for ((work, result) in results) {
                when (result) {
                    is PageResult.Success -> applySuccess(work, result.request, result.page, now)
                    is PageResult.Failure -> applyFailure(work)
                }
                if (work.isRoot && work.failed) rootFailed = true
            }
        }

        // Every new or changed source gets its first page before any source goes deeper: with at
        // most 33 sources and a 40-page budget that guarantee always fits.
        while (totalPages < maximumPagesPerOperation && !rootFailed) {
            currentCoroutineContext().ensureActive()
            val remaining = works.filter { work ->
                work.mode != SourceMode.Cached &&
                    !work.firstPageDone &&
                    work.nextRequest() != null &&
                    work.pagesRead < maximumPagesPerSource
            }
            if (remaining.isEmpty()) break
            val batchSize = minOf(concurrency, maximumPagesPerOperation - totalPages, remaining.size)
            val batch = remaining.take(batchSize).map { work -> work to work.nextRequest()!! }
            fetch(batch)
        }

        // Deeper pages: only what the target still needs, stopping at the threshold or the budgets.
        while (totalPages < maximumPagesPerOperation && !rootFailed) {
            currentCoroutineContext().ensureActive()
            val target = if (loadMore) {
                maxOf(SessionMediaWindows.maximumItems, shown.size + SessionMediaWindows.maximumItems)
            } else {
                SessionMediaWindows.maximumItems
            }
            val merged = mergeSources(works)
            val candidateDate = merged.getOrNull(target - 1)?.dateMillis
            val eligible = works.mapNotNull { work ->
                val request = work.nextRequest() ?: return@mapNotNull null
                if (work.pagesRead >= maximumPagesPerSource) return@mapNotNull null
                if (request.kind == RequestKind.Depth && merged.size >= target && canPruneByThreshold(work, candidateDate)) {
                    return@mapNotNull null
                }
                work to request
            }.sortedWith(
                compareBy<Pair<SourceWork, PageRequest>> { if (it.second.kind == RequestKind.Head) 0 else 1 }
                    .thenBy { it.first.pagesRead },
            )
            if (eligible.isEmpty()) break
            val batchSize = minOf(concurrency, maximumPagesPerOperation - totalPages, eligible.size)
            fetch(eligible.take(batchSize))
        }

        finalizeIncrementalHeads(works)

        val snapshots = LinkedHashMap<String, SessionMediaSnapshot>()
        for (work in works) {
            if (work.mode == SourceMode.Full && !work.started && !work.isRoot) continue
            snapshots[work.source.sessionID] = work.toSnapshot(signature, nowMillis)
        }
        val rootSnapshot = snapshots.getValue(rootSource.sessionID)
        val merged = mergeSources(works)
        val target = if (loadMore) {
            maxOf(SessionMediaWindows.maximumItems, shown.size + SessionMediaWindows.maximumItems)
        } else {
            SessionMediaWindows.maximumItems
        }
        val items = merged.take(target)
        val failed = rootWork.failed
        return SessionMediaScan(
            items = items,
            snapshot = rootSnapshot,
            canLoadMore = canLoadMore(works, merged, items.size, failed),
            failed = failed,
            snapshots = snapshots,
            family = family,
        )
    }

    private fun initWork(
        serverID: String,
        source: SessionMediaSource,
        isRoot: Boolean,
        windows: SessionMediaWindows,
        nowMillis: Long,
    ): SourceWork {
        val key = sessionMediaWindowKey(serverID, source.sessionID)
        val matched = windows.matching(key, nowMillis)
        // Snapshots are shaped by the role that wrote them: a root window carries a family
        // signature and its own video/audio/files; a descendant window is images only and has no
        // signature. A snapshot of the other kind cannot serve as this role's cache.
        val exact = matched?.takeIf { it.source == source }
        val exactReusable = exact != null && if (isRoot) {
            !exact.failed && exact.familySignature != null
        } else {
            exact.familySignature == null
        }
        if (exact != null && exactReusable) {
            return SourceWork(source, isRoot, SourceMode.Cached, exact).apply {
                items += if (isRoot) exact.items else exact.items.imagesOnly()
                newestMessageID = exact.newestMessageID
                nextCursor = exact.nextCursor
                exhausted = exact.exhausted
                failed = exact.failed
                revertBoundaryReached = exact.revertBoundaryReached
                oldestReadMillis = exact.oldestReadMillis
                headDone = true
                firstPageDone = true
                started = true
            }
        }
        val sameIdentity = matched?.takeIf { candidate ->
            exact == null && candidate.source != null &&
                candidate.source.sessionID == source.sessionID &&
                candidate.source.directory == source.directory &&
                candidate.source.revertMessageID == source.revertMessageID &&
                candidate.newestMessageID != null &&
                if (isRoot) candidate.familySignature != null else candidate.familySignature == null
        }
        if (sameIdentity != null) {
            return SourceWork(source, isRoot, SourceMode.Incremental, sameIdentity).apply {
                newestMessageID = sameIdentity.newestMessageID
                nextCursor = sameIdentity.nextCursor
                exhausted = sameIdentity.exhausted
                failed = false
                revertBoundaryReached = sameIdentity.revertBoundaryReached
                oldestReadMillis = sameIdentity.oldestReadMillis
                headDone = false
                headFirstPage = false
                headCursor = null
                headAnchor = sameIdentity.newestMessageID
                headBoundaryReached = false
                firstPageDone = false
                started = true
            }
        }
        return SourceWork(source, isRoot, SourceMode.Full, null).apply {
            headDone = true
            firstPageDone = false
            started = false
        }
    }

    private fun cachedScan(
        family: SessionMediaFamily,
        signature: String,
        works: List<SourceWork>,
        nowMillis: Long,
    ): SessionMediaScan {
        val snapshots = LinkedHashMap<String, SessionMediaSnapshot>()
        for (work in works) snapshots[work.source.sessionID] = work.toSnapshot(signature, nowMillis)
        val rootSnapshot = snapshots.getValue(family.root.sessionID)
        val merged = mergeSources(works)
        val items = merged.take(SessionMediaWindows.maximumItems)
        return SessionMediaScan(
            items = items,
            snapshot = rootSnapshot,
            canLoadMore = canLoadMore(works, merged, items.size, failed = false),
            failed = false,
            snapshots = snapshots,
            family = family,
        )
    }

    private fun applySuccess(work: SourceWork, request: PageRequest, page: OpenCodeTranscriptPage, now: Instant) {
        if (page.next != null && page.next == request.cursor) {
            applyFailure(work)
            return
        }
        when (request.kind) {
            RequestKind.Head -> applyHeadSuccess(work, page, now)
            RequestKind.Depth -> applyDepthSuccess(work, page, now)
        }
    }

    private fun applyHeadSuccess(work: SourceWork, page: OpenCodeTranscriptPage, now: Instant) {
        if (!work.headFirstPage) {
            work.headNewest = page.items.lastOrNull()?.id ?: work.headAnchor
            work.headFirstPage = true
        }
        work.firstPageDone = true
        val anchor = work.headAnchor
        val anchorRow = if (anchor != null) page.items.indexOfFirst { it.id == anchor } else -1
        val anchored = anchor != null && anchorRow >= 0
        val rows = work.source.revertMessageID?.let(::MessageRows)
        val reachedBefore = work.headBoundaryReached
        val boundaryRow = if (rows != null && !reachedBefore) page.items.indexOfFirst { rows.contains(it) } else -1
        if (boundaryRow >= 0) work.headBoundaryReached = true
        val includeRow: (Int) -> Boolean = { row ->
            val revertVisible = when {
                rows == null || reachedBefore -> true
                boundaryRow >= 0 -> row < boundaryRow
                else -> false
            }
            val anchorVisible = if (anchored) row > anchorRow else true
            revertVisible && anchorVisible
        }
        val refs = refsOf(page, work.source, work.isRoot, now, includeRow)
        work.headRefs = mergeSourceRefs(work.headRefs.toList(), refs)
        oldestRowMillis(page.items, now)?.let { work.headOldestReadMillis = it }
        if (anchored) {
            val previous = work.previous!!
            work.items.clear()
            work.items += mergeSourceRefs(work.headRefs.toList(), previous.retainedItems(work.isRoot))
            work.newestMessageID = work.headNewest
            work.nextCursor = previous.nextCursor
            work.exhausted = previous.exhausted
            work.revertBoundaryReached = previous.revertBoundaryReached
            work.oldestReadMillis = previous.oldestReadMillis
            work.headDone = true
            work.started = true
            work.failed = false
        } else if (page.next == null) {
            work.items.clear()
            work.items += work.headRefs
            work.newestMessageID = work.headNewest
            work.nextCursor = null
            work.exhausted = true
            work.revertBoundaryReached = work.headBoundaryReached
            work.oldestReadMillis = work.headOldestReadMillis
            work.headDone = true
            work.started = true
            work.failed = false
        } else {
            work.headCursor = page.next
        }
    }

    private fun applyDepthSuccess(work: SourceWork, page: OpenCodeTranscriptPage, now: Instant) {
        if (work.mode == SourceMode.Full && !work.started) {
            work.started = true
            work.newestMessageID = page.items.lastOrNull()?.id
        }
        work.firstPageDone = true
        val rows = work.source.revertMessageID?.let(::MessageRows)
        val reachedBefore = work.revertBoundaryReached
        val boundaryRow = if (rows != null && !reachedBefore) page.items.indexOfFirst { rows.contains(it) } else -1
        val includeRow: (Int) -> Boolean = when {
            rows == null || reachedBefore -> { _ -> true }
            boundaryRow >= 0 -> { row -> row < boundaryRow }
            else -> { _ -> false }
        }
        if (boundaryRow >= 0) work.revertBoundaryReached = true
        val refs = refsOf(page, work.source, work.isRoot, now, includeRow)
        val merged = mergeSourceRefs(work.items.toList(), refs)
        work.items.clear()
        work.items += merged
        work.nextCursor = page.next
        if (page.next == null) work.exhausted = true
        oldestRowMillis(page.items, now)?.let { work.oldestReadMillis = it }
        work.failed = false
    }

    private fun applyFailure(work: SourceWork) {
        val previous = work.previous
        if (previous != null) {
            work.items.clear()
            work.items += previous.retainedItems(work.isRoot)
            work.newestMessageID = previous.newestMessageID
            work.nextCursor = previous.nextCursor
            work.exhausted = previous.exhausted
            work.revertBoundaryReached = previous.revertBoundaryReached
            work.oldestReadMillis = previous.oldestReadMillis
        }
        work.failed = true
        work.headDone = true
        work.firstPageDone = true
        work.started = true
    }

    private fun finalizeIncrementalHeads(works: List<SourceWork>) {
        for (work in works) {
            if (work.mode != SourceMode.Incremental || work.headDone || work.failed) continue
            if (!work.headFirstPage) {
                val previous = work.previous!!
                work.items.clear()
                work.items += previous.retainedItems(work.isRoot)
                work.newestMessageID = previous.newestMessageID
                work.nextCursor = previous.nextCursor
                work.exhausted = previous.exhausted
                work.revertBoundaryReached = previous.revertBoundaryReached
                work.oldestReadMillis = previous.oldestReadMillis
                work.headDone = true
                work.firstPageDone = true
                work.started = true
                continue
            }
            val previous = work.previous
            val retained = if (previous != null) {
                mergeSourceRefs(work.headRefs.toList(), previous.retainedItems(work.isRoot))
            } else {
                work.headRefs.toMutableList()
            }
            work.items.clear()
            work.items += retained
            work.newestMessageID = work.headNewest
            work.nextCursor = work.headCursor
            work.exhausted = work.headCursor == null
            work.revertBoundaryReached = work.headBoundaryReached
            work.oldestReadMillis = work.headOldestReadMillis
            work.headDone = true
            work.firstPageDone = true
            work.started = true
        }
    }

    private fun canPruneByThreshold(work: SourceWork, candidateDate: Long?): Boolean {
        // Undated items sort after dated ones: an undated 25th candidate can still be pushed
        // out by older dated pages, so it never proves the source is past the window.
        if (candidateDate == null) return false
        val bound = work.oldestReadMillis ?: work.items.lastOrNull()?.dateMillis ?: return false
        return bound < candidateDate
    }

    private fun canLoadMore(
        works: List<SourceWork>,
        merged: List<SessionMediaRef>,
        shownCount: Int,
        failed: Boolean,
    ): Boolean {
        if (failed) return false
        if (merged.size > shownCount) return true
        return works.any { work ->
            !work.failed && !work.exhausted && (work.nextRequest() != null || (work.mode == SourceMode.Incremental && !work.headDone))
        }
    }

    private fun mergeSourceRefs(newer: List<SessionMediaRef>, older: List<SessionMediaRef>): MutableList<SessionMediaRef> {
        if (newer.isEmpty()) return older.toMutableList()
        if (older.isEmpty()) return newer.toMutableList()
        val olderKeys = older.mapTo(HashSet()) { it.id }
        val result = ArrayList<SessionMediaRef>(newer.size + older.size)
        for (ref in newer) if (ref.id !in olderKeys) result += ref
        result += older
        return result
    }

    private fun mergeSources(works: List<SourceWork>): List<SessionMediaRef> {
        val chosen = LinkedHashMap<String, SessionMediaRef>()
        for (work in works) {
            for (ref in work.items) {
                if (!work.isRoot && ref.image == null) continue
                val existing = chosen[ref.id]
                if (existing == null || isMoreRecent(ref, existing)) chosen[ref.id] = ref
            }
        }
        return chosen.values.sortedWith { a, b ->
            val aDate = a.dateMillis
            val bDate = b.dateMillis
            when {
                aDate == null && bDate == null -> 0
                aDate == null -> 1
                bDate == null -> -1
                else -> bDate.compareTo(aDate)
            }
        }
    }

    private fun isMoreRecent(candidate: SessionMediaRef, existing: SessionMediaRef): Boolean {
        val candidateDate = candidate.dateMillis
        val existingDate = existing.dateMillis
        return when {
            candidateDate == null -> false
            existingDate == null -> true
            else -> candidateDate > existingDate
        }
    }

    private fun oldestRowMillis(items: List<OpenCodeTranscriptItem>, now: Instant): Long? =
        items.firstNotNullOfOrNull { item -> item.timestamp(now)?.toEpochMilli() }

    /** One page's Media refs allowed by [includeRow], newest first, with the source's folder. */
    private fun refsOf(
        page: OpenCodeTranscriptPage,
        source: SessionMediaSource,
        isRoot: Boolean,
        now: Instant,
        includeRow: (Int) -> Boolean,
    ): List<SessionMediaRef> {
        val replies = replyPaths(page.items)
        val items = if (isRoot) {
            SessionMedia.collect(
                items = page.items,
                directory = source.directory,
                now = now,
                includeRow = includeRow,
                shownFile = { it },
            ).filter { it.filter == SessionMedia.Filter.media }
        } else {
            SessionMedia.collectImages(page.items, now, includeRow)
        }
        return items.mapNotNull { item ->
            val ref = item.asRef(source) ?: return@mapNotNull null
            if (item.isReplyFileCard(replies)) ref.copy(needsCheck = true) else ref
        }
    }

    companion object {
        /** Pages one operation may read across the whole family. */
        const val maximumPagesPerOperation = 40

        /** Pages one operation may read from one source. */
        const val maximumPagesPerSource = 8

        /** Descendants one family may include; the rest of the walk is truncated. */
        const val maximumDescendants = 32

        /** Page requests kept in flight; at most this many, and enough to use the 4–6 window. */
        const val concurrency = 6
    }
}

/** Descendant sources only ever contribute images; anything else in their cache is dropped. */
private fun List<SessionMediaRef>.imagesOnly(): List<SessionMediaRef> = filter { it.image != null }

private fun SessionMediaSnapshot.retainedItems(isRoot: Boolean): List<SessionMediaRef> =
    if (isRoot) items else items.imagesOnly()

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
