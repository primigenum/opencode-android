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
    /** The combined window, newest first (25 initially, 50 more per Load More by default). */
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
        items = items.filter { it.isMedia() },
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
 * Fills and widens Session Media from the root session and every descendant, collecting images,
 * video and audio from each source. Each source keeps an incremental cache (anchor, next older
 * cursor, Media-only buffer); operations walk one best-first frontier (incremental Heads first,
 * then sources by their newest known bound, using a session's updatedAt for unstarted sources),
 * prune sources that can't reach the target window, fuse items by real message time, bound pages
 * with a family-sized budget and concurrency, isolate a failing child and cancel cooperatively.
 */
class SessionMediaHistory(
    private val historyPage: suspend (OpenCodeServer, String, String?) -> OpenCodeTranscriptPage,
    private val descendants: suspend (OpenCodeServer, String, String?) -> OpenCodeSessionDescendants =
        { _, _, _ -> OpenCodeSessionDescendants(emptyList()) },
) {
    /** Discovers the root and all its transitive descendants, root first, with no cap. */
    suspend fun family(server: OpenCodeServer, root: SessionMediaSource): SessionMediaFamily {
        val found = descendants(server, root.sessionID, root.projectID)
        val seen = hashSetOf(root.sessionID)
        val all = mutableListOf<SessionMediaSource>()
        for (session in found.sessions) {
            if (!seen.add(session.id)) continue
            all += session.toMediaSource()
        }
        return SessionMediaFamily(root, all, found.truncated)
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

    /** Opens or refreshes the combined Media window (top 25). */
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
        addItems = SessionMediaWindows.loadMoreItems,
    )

    /**
     * The open window's live pass: reads only changed sources' new heads (and brand-new sources)
     * and prepends genuinely new refs above [shown]. Cached sources and all buffers behind them
     * are never read, the window keeps its size ([shown]), and a failed root leaves [shown] as is.
     */
    suspend fun refreshLive(
        server: OpenCodeServer,
        root: SessionMediaSource,
        windows: SessionMediaWindows = SessionMediaWindows(),
        shown: List<SessionMediaRef>,
        now: Instant = Instant.now(),
        family: SessionMediaFamily? = null,
        forceRootHead: Boolean = false,
    ): SessionMediaScan = scan(
        server = server,
        family = resolveFamily(server, root, family),
        windows = windows,
        now = now,
        shown = shown,
        loadMore = false,
        addItems = 0,
        live = true,
        forceRootHead = forceRootHead,
    )

    /** Widens the combined window by the next 50 items by default, advancing only needed cursors. */
    suspend fun loadMore(
        server: OpenCodeServer,
        root: SessionMediaSource,
        windows: SessionMediaWindows = SessionMediaWindows(),
        shown: List<SessionMediaRef> = emptyList(),
        now: Instant = Instant.now(),
        family: SessionMediaFamily? = null,
        addItems: Int = SessionMediaWindows.loadMoreItems,
    ): SessionMediaScan = scan(
        server = server,
        family = resolveFamily(server, root, family),
        windows = windows,
        now = now,
        shown = shown,
        loadMore = true,
        addItems = addItems,
    )

    /**
     * Runs one best-first frontier: incremental Heads go first and are never pruned, the rest are
     * ordered by their newest known bound; once [target] dated items are merged, Depth requests
     * whose bound is strictly older than the target's last dated item are skipped. Pruned Full
     * sources never started keep no snapshot and stay pending for a later load more.
     */
    private suspend fun scan(
        server: OpenCodeServer,
        family: SessionMediaFamily,
        windows: SessionMediaWindows,
        now: Instant,
        shown: List<SessionMediaRef>,
        loadMore: Boolean,
        addItems: Int,
        live: Boolean = false,
        forceRootHead: Boolean = false,
    ): SessionMediaScan {
        val nowMillis = now.toEpochMilli()
        val signature = family.signature
        val sources = family.sources.distinctBy { it.sessionID }
        val rootSource = sources.first()
        val works = sources.map { source ->
            initWork(
                server.persistenceID,
                source,
                source.sessionID == rootSource.sessionID,
                windows,
                nowMillis,
                forceRootHead = forceRootHead,
            )
        }
        val rootWork = works.first()
        val allCached = works.all { it.mode == SourceMode.Cached }
        if (live && allCached && rootWork.previous?.familySignature == signature && !rootWork.failed) {
            return cachedScan(family, signature, works, nowMillis, shown = shown, live = true)
        }
        if (!live && !loadMore && allCached && rootWork.previous?.familySignature == signature && !rootWork.failed) {
            return cachedScan(family, signature, works, nowMillis)
        }

        var totalPages = 0
        var rootFailed = rootWork.failed
        val pageBudget = pagesPerOperation(works.size)
        val target = when {
            loadMore -> maxOf(SessionMediaWindows.maximumItems, shown.size + addItems)
            live -> maxOf(SessionMediaWindows.maximumItems, shown.size)
            else -> SessionMediaWindows.maximumItems
        }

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

        // Best-first frontier: Heads first, then sources by their newest known bound. Once the
        // target has dated items, sources that can only add older ones are pruned until loadMore.
        while (totalPages < pageBudget && !rootFailed) {
            currentCoroutineContext().ensureActive()
            val merged = mergeSources(works)
            val eligible = works.mapNotNull { work ->
                val request = work.nextRequest() ?: return@mapNotNull null
                if (work.pagesRead >= maximumPagesPerSource) return@mapNotNull null
                // Live reads changed sources' new heads and brand-new sources only: cached
                // sources and deeper pages are reused from their snapshots, never re-read.
                if (live && (work.mode == SourceMode.Cached || (work.mode == SourceMode.Incremental && request.kind != RequestKind.Head))) {
                    return@mapNotNull null
                }
                if (canPruneFrontier(work, request, merged, target)) return@mapNotNull null
                work to request
            }.sortedWith(
                compareBy<Pair<SourceWork, PageRequest>> { if (it.second.kind == RequestKind.Head) 0 else 1 }
                    .thenByDescending { (work, request) ->
                        if (request.kind == RequestKind.Head) 0L else frontierBound(work) ?: Long.MIN_VALUE
                    }
                    .thenByDescending { (work, _) -> if (work.isRoot) 1 else 0 }
                    .thenBy { (work, _) -> work.pagesRead },
            )
            if (eligible.isEmpty()) break
            val batchSize = minOf(concurrency, pageBudget - totalPages, eligible.size)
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
        val failed = rootWork.failed
        val items = if (live) liveWindowItems(works, merged, shown, failed) else merged.take(target)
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
        forceRootHead: Boolean = false,
    ): SourceWork {
        val key = sessionMediaWindowKey(serverID, source.sessionID)
        val matched = windows.matching(key, nowMillis)
        // Snapshots are shaped by the role that wrote them: a root window carries a family
        // signature; a descendant window has none. Both hold every Media kind of their source. A
        // snapshot of the other role cannot serve as this role's cache.
        val exact = matched?.takeIf { it.source == source }
        val exactReusable = exact != null && if (isRoot) {
            !exact.failed && exact.familySignature != null
        } else {
            exact.familySignature == null
        }
        if (exact != null && exactReusable) {
            // A root event can arrive before the session's updatedAt is refreshed in state: walk
            // only the new head back to the cached anchor instead of trusting the cache as fresh.
            // An empty cached snapshot has no anchor, but its head still has to be read.
            if (isRoot && forceRootHead) {
                return incrementalWork(source, isRoot, exact)
            }
            return SourceWork(source, isRoot, SourceMode.Cached, exact).apply {
                items += exact.retainedItems()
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
            return incrementalWork(source, isRoot, sameIdentity)
        }
        return SourceWork(source, isRoot, SourceMode.Full, null).apply {
            headDone = true
            firstPageDone = false
            started = false
        }
    }

    private fun incrementalWork(source: SessionMediaSource, isRoot: Boolean, previous: SessionMediaSnapshot): SourceWork =
        SourceWork(source, isRoot, SourceMode.Incremental, previous).apply {
            newestMessageID = previous.newestMessageID
            nextCursor = previous.nextCursor
            exhausted = previous.exhausted
            failed = false
            revertBoundaryReached = previous.revertBoundaryReached
            oldestReadMillis = previous.oldestReadMillis
            headDone = false
            headFirstPage = false
            headCursor = null
            headAnchor = previous.newestMessageID
            headBoundaryReached = false
            firstPageDone = false
            started = true
        }

    private fun cachedScan(
        family: SessionMediaFamily,
        signature: String,
        works: List<SourceWork>,
        nowMillis: Long,
        shown: List<SessionMediaRef> = emptyList(),
        live: Boolean = false,
    ): SessionMediaScan {
        val snapshots = LinkedHashMap<String, SessionMediaSnapshot>()
        for (work in works) snapshots[work.source.sessionID] = work.toSnapshot(signature, nowMillis)
        val rootSnapshot = snapshots.getValue(family.root.sessionID)
        val merged = mergeSources(works)
        val items = if (live) liveWindowItems(works, merged, shown, rootFailed = false) else merged.take(SessionMediaWindows.maximumItems)
        return SessionMediaScan(
            items = items,
            snapshot = rootSnapshot,
            canLoadMore = canLoadMore(works, merged, items.size, failed = false),
            failed = false,
            snapshots = snapshots,
            family = family,
        )
    }

    /**
     * Live fusion: genuinely new refs (not in [shown] nor in any source's previous buffer) go on
     * top in merged newest-first order; [shown] stays untouched below so existing ids, order and
     * rows survive. A failed root leaves the previous window as it was.
     */
    private fun liveWindowItems(
        works: List<SourceWork>,
        merged: List<SessionMediaRef>,
        shown: List<SessionMediaRef>,
        rootFailed: Boolean,
    ): List<SessionMediaRef> {
        if (rootFailed) return shown
        val shownIDs = shown.mapTo(HashSet()) { it.id }
        val previousIDs = HashSet<String>()
        for (work in works) work.previous?.items?.forEach { previousIDs += it.id }
        val fresh = merged.filter { it.id !in shownIDs && it.id !in previousIDs }
        return fresh + shown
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
        val refs = refsOf(page, work.source, now, includeRow)
        work.headRefs = mergeSourceRefs(work.headRefs.toList(), refs)
        oldestRowMillis(page.items, now)?.let { work.headOldestReadMillis = it }
        if (anchored) {
            val previous = work.previous!!
            work.items.clear()
            work.items += mergeSourceRefs(work.headRefs.toList(), previous.retainedItems())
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
        val refs = refsOf(page, work.source, now, includeRow)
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
            work.items += previous.retainedItems()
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
                work.items += previous.retainedItems()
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
                mergeSourceRefs(work.headRefs.toList(), previous.retainedItems())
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

    /**
     * The newest date [work] can still contribute: a Full source not yet started can only hold
     * rows at or before its session's updatedAt (unknown when 0 or less); a started or cached
     * source is bounded by its oldest read row, or the last buffered ref when no row time was
     * recorded. Null means unknown and never prunes.
     */
    private fun frontierBound(work: SourceWork): Long? = when {
        work.mode == SourceMode.Full && !work.started -> work.source.updatedAtMillis.takeIf { it > 0 }
        else -> work.oldestReadMillis ?: work.items.lastOrNull()?.dateMillis
    }

    /**
     * Whether [work]'s Depth request can't reach the current window: once [merged] holds [target]
     * items and the target's last one is dated, a known bound strictly older than that date can
     * only add items past the window. Heads are never pruned (they carry a session's new media);
     * the root Full source not yet started is never pruned (its snapshot anchors the family);
     * unknown bounds never prune. Undated items sort after dated ones, so an undated target
     * candidate never proves a source is past the window either.
     */
    private fun canPruneFrontier(
        work: SourceWork,
        request: PageRequest,
        merged: List<SessionMediaRef>,
        target: Int,
    ): Boolean {
        if (request.kind != RequestKind.Depth) return false
        if (work.mode == SourceMode.Full && !work.started && work.isRoot) return false
        if (merged.size < target) return false
        val candidateDate = merged[target - 1].dateMillis ?: return false
        val bound = frontierBound(work) ?: return false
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
        // Canonical source order (root, then session ID) keeps equal-timestamp ties deterministic
        // regardless of the order the family listed descendants in. The sort below is stable, so
        // each source's own newest-first order still wins within it.
        val ordered = works.sortedWith(compareBy<SourceWork> { if (it.isRoot) 0 else 1 }.thenBy { it.source.sessionID })
        val chosen = LinkedHashMap<String, SessionMediaRef>()
        for (work in ordered) {
            for (ref in work.items) {
                if (!ref.isMedia()) continue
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

    /**
     * One page's Media refs allowed by [includeRow], newest first, with the source's folder:
     * images, video and audio only, so documents, pastes, links and text stay out for every source.
     */
    private fun refsOf(
        page: OpenCodeTranscriptPage,
        source: SessionMediaSource,
        now: Instant,
        includeRow: (Int) -> Boolean,
    ): List<SessionMediaRef> {
        val replies = replyPaths(page.items)
        val items = SessionMedia.collect(
            items = page.items,
            directory = source.directory,
            now = now,
            includeRow = includeRow,
            shownFile = { it },
        ).filter { it.filter == SessionMedia.Filter.media }
        return items.mapNotNull { item ->
            val ref = item.asRef(source) ?: return@mapNotNull null
            if (item.isReplyFileCard(replies)) ref.copy(needsCheck = true) else ref
        }
    }

    companion object {
        /** Floor for the pages one operation may read across the whole family. */
        const val minimumPagesPerOperation = 40

        /**
         * Pages one operation may read across the whole family: always enough for the first page
         * of every source plus the floor, so a large family is never skipped for lack of budget.
         */
        fun pagesPerOperation(sourceCount: Int): Int = maxOf(minimumPagesPerOperation, sourceCount + 40)

        /** Pages one operation may read from one source. */
        const val maximumPagesPerSource = 8

        /** Page requests kept in flight; at most this many, and enough to use the 4–6 window. */
        const val concurrency = 6
    }
}

/** A ref the Media tab can show and persist: an image or a video/audio file. */
private fun SessionMediaRef.isMedia(): Boolean = image != null || file?.kind?.isMedia == true

private fun SessionMediaSnapshot.retainedItems(): List<SessionMediaRef> = items.filter { it.isMedia() }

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
