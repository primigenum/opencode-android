package ai.opencode.feature.session

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.AgentFileReference
import ai.opencode.server.model.OpenCodeImageAttachment
import ai.opencode.server.model.OpenCodeJSONValue
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.model.OpenCodeSessionDescendants
import ai.opencode.server.model.OpenCodeToolCall
import ai.opencode.server.model.OpenCodeTranscriptFile
import ai.opencode.server.model.OpenCodeTranscriptItem
import ai.opencode.server.model.OpenCodeTranscriptPage
import java.time.Instant
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Multi-source Media history: Media-only counting, k-way fusion, budgets and per-source cache. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SessionMediaFamilyTests {
    @get:Rule val isolation = TestIsolationRule()
    private val server = OpenCodeServer("https://fixture.invalid", "", "")
    private val now = Instant.EPOCH

    private fun session(
        id: String = "ses_root",
        directory: String = "/root",
        updatedAtMillis: Long = 1_000,
        revertMessageID: String? = null,
    ) = OpenCodeSession(
        id = id,
        serverTitle = id,
        projectID = "prj",
        directory = directory,
        updatedAt = Instant.ofEpochMilli(updatedAtMillis),
        revertMessageID = revertMessageID,
    )

    private fun mediaHash(id: String) = "$id#".padEnd(64, '0')
    private fun mediaID(id: String) = "media:${mediaHash(id)}"

    private fun userImage(itemID: String, attachmentID: String, hashID: String = attachmentID, at: Long? = null) =
        OpenCodeTranscriptItem.UserImages(
            itemID,
            listOf(OpenCodeImageAttachment(attachmentID, mediaHash = mediaHash(hashID))),
            createdAt = at?.let(Instant::ofEpochMilli),
        )

    private fun media(id: String, at: Long? = null) = userImage("$id-images", id, at = at)

    private fun tool(
        id: String,
        path: String,
        images: List<OpenCodeImageAttachment> = emptyList(),
        videos: List<OpenCodeTranscriptFile> = emptyList(),
    ) = OpenCodeTranscriptItem.Tool(
        id,
        OpenCodeToolCall(
            callID = "call-$id",
            name = "read",
            status = OpenCodeToolCall.Status.Completed,
            input = OpenCodeJSONValue.Object(mapOf("path" to OpenCodeJSONValue.Str(path))),
            output = emptyList(),
            metadata = emptyMap(),
            images = images,
            videos = videos,
        ),
    )

    private fun descendantsOf(children: List<OpenCodeSession>): suspend (OpenCodeServer, String, String?) -> OpenCodeSessionDescendants =
        { _, _, _ -> OpenCodeSessionDescendants(children) }

    private fun pagesBySession(
        pages: Map<String, List<List<OpenCodeTranscriptItem>>>,
        onCall: (String, String?) -> Unit = { _, _ -> },
    ): suspend (OpenCodeServer, String, String?) -> OpenCodeTranscriptPage = { _, sessionID, cursor ->
        onCall(sessionID, cursor)
        val sessionPages = pages.getValue(sessionID)
        val index = cursor?.removePrefix("c")?.toInt() ?: 0
        OpenCodeTranscriptPage(sessionPages[index], next = "c${index + 1}".takeIf { index + 1 < sessionPages.size })
    }

    private fun windowsOf(scan: SessionMediaScan): SessionMediaWindows {
        val keyed = LinkedHashMap<String, SessionMediaSnapshot>()
        for ((sessionID, snapshot) in scan.snapshots) keyed[sessionMediaWindowKey(server.persistenceID, sessionID)] = snapshot
        return SessionMediaWindows().storing(keyed, 0)
    }

    private fun ConcurrentHashMap<String, AtomicInteger>.hit(sessionID: String) {
        getOrPut(sessionID) { AtomicInteger(0) }.incrementAndGet()
    }

    private fun ConcurrentHashMap<String, AtomicInteger>.count(sessionID: String): Int = this[sessionID]?.get() ?: 0

    private fun ConcurrentHashMap<String, AtomicInteger>.total(): Int = values.sumOf { it.get() }

    @Test fun familySignatureCoversIdentityUpdatedRevertAndIsOrderStable() {
        val root = session("ses_root", "/root", 1_000).toMediaSource()
        val childA = session("ses_a", "/a", 2_000).toMediaSource()
        val childB = session("ses_b", "/b", 3_000, revertMessageID = "msg_2").toMediaSource()
        val family = SessionMediaFamily(root, listOf(childA, childB))
        assertEquals(family.signature, SessionMediaFamily(root, listOf(childB, childA)).signature)
        assertNotEquals(family.signature, SessionMediaFamily(root, listOf(childA)).signature)
        assertNotEquals(family.signature, family.copy(descendants = listOf(childA.copy(updatedAtMillis = 2_001), childB)).signature)
        assertNotEquals(family.signature, family.copy(descendants = listOf(childA, childB.copy(revertMessageID = "msg_3"))).signature)
        assertNotEquals(family.signature, family.copy(root = root.copy(updatedAtMillis = 1_001)).signature)
        assertNotEquals(family.signature, family.copy(root = root.copy(revertMessageID = "msg_1")).signature)
        assertEquals(64, family.signature.length)
    }

    @Test fun rootCountsOnlyVisibleMediaAndKeepsVideoAndAudio() = runBlocking {
        val root = session()
        val items = (1..25).map { media("img-$it") } + listOf(
            OpenCodeTranscriptItem.UserFiles(
                "sounds",
                listOf(
                    OpenCodeTranscriptFile("clip", "clip.mp4", "video/mp4", "/root/media/clip.mp4"),
                    OpenCodeTranscriptFile("memo", "memo.m4a", "audio/mp4", "/root/media/memo.m4a"),
                ),
            ),
            OpenCodeTranscriptItem.UserText("links", "https://example.com/one https://example.com/two"),
            OpenCodeTranscriptItem.UserFiles(
                "docs",
                listOf(
                    OpenCodeTranscriptFile("doc1", "brief.pdf", "application/pdf", "/root/brief.pdf"),
                    OpenCodeTranscriptFile("paste", "Pasted Text", "text/plain", text = "line\n"),
                ),
            ),
        )
        val scan = SessionMediaHistory(pagesBySession(mapOf(root.id to listOf(items))))
            .refresh(server, root.toMediaSource(), now = now)
        assertEquals(25, scan.items.size)
        assertEquals(27, scan.snapshot.items.size)
        assertTrue(scan.items.any { it.id == "file:/root/media/clip.mp4" })
        assertTrue(scan.items.any { it.id == "file:/root/media/memo.m4a" })
        // Documents, links and pastes never consume the 25 slots, and are not persisted either.
        assertTrue(scan.items.none { it.id.startsWith("link:") || it.id.startsWith("pasted:") || it.id == "file:/root/brief.pdf" })
        assertTrue(scan.snapshot.items.none { it.id.startsWith("link:") || it.id.startsWith("pasted:") || it.id == "file:/root/brief.pdf" })
        assertTrue(scan.snapshot.exhausted)
        assertNull(scan.snapshot.nextCursor)
        assertTrue(scan.canLoadMore)
    }

    @Test fun descendantsContributeAllMediaTypesWithTheirOwnDirectory() = runBlocking {
        val root = session("ses_root", "/root", 1_000)
        val child = session("ses_child", "/child-dir", 2_000)
        val grand = session("ses_grandchild", "/grand-dir", 3_000)
        fun files(id: String, vararg files: OpenCodeTranscriptFile) = OpenCodeTranscriptItem.UserFiles(id, files.toList())
        val childPage = listOf(
            OpenCodeTranscriptItem.UserText("secret-text", "https://example.com/secret"),
            files(
                "secret-files",
                OpenCodeTranscriptFile("pdf", "secret.pdf", "application/pdf", "secret.pdf"),
                OpenCodeTranscriptFile("paste", "Pasted Text", "text/plain", text = "a\nb"),
            ),
            OpenCodeTranscriptItem.AssistantMarkdown("secret-reply", "`secret.pdf`\n\n![shot](secret.png) https://example.com/secret"),
            OpenCodeTranscriptItem.UserImages(
                "child-user-images",
                listOf(OpenCodeImageAttachment("user-img", mediaHash = mediaHash("user-img"))),
            ),
            files(
                "child-media",
                OpenCodeTranscriptFile("child-video", "clip.mp4", "video/mp4", "/child-dir/clip.mp4"),
                OpenCodeTranscriptFile("child-audio", "memo.m4a", "audio/mp4", "/child-dir/memo.m4a"),
            ),
            tool(
                "read",
                "secret.pdf",
                images = listOf(OpenCodeImageAttachment("tool-img", mediaHash = mediaHash("tool-img"))),
                videos = listOf(OpenCodeTranscriptFile("v", "tool.mp4", "video/mp4", "/child-dir/tool.mp4")),
            ),
        )
        val grandPage = listOf(
            OpenCodeTranscriptItem.UserText("grand-secret", "https://example.com/grand-secret"),
            files(
                "grand-media",
                OpenCodeTranscriptFile("grand-video", "grand.mp4", "video/mp4", "/grand-dir/grand.mp4"),
                OpenCodeTranscriptFile("grand-audio", "grand.m4a", "audio/mp4", "/grand-dir/grand.m4a"),
                OpenCodeTranscriptFile("grand-pdf", "secret.pdf", "application/pdf", "/grand-dir/secret.pdf"),
            ),
            media("grand-img"),
        )
        val pages = mapOf(
            root.id to listOf(listOf(media("root-img"))),
            child.id to listOf(childPage),
            grand.id to listOf(grandPage),
        )
        val scan = SessionMediaHistory(pagesBySession(pages), descendantsOf(listOf(child, grand)))
            .refresh(server, root.toMediaSource(), now = now)
        val expected = setOf(
            mediaID("root-img"),
            mediaID("user-img"),
            mediaID("tool-img"),
            mediaID("grand-img"),
            "file:/child-dir/clip.mp4",
            "file:/child-dir/memo.m4a",
            "file:/child-dir/tool.mp4",
            "file:/grand-dir/grand.mp4",
            "file:/grand-dir/grand.m4a",
        )
        assertEquals(expected, scan.items.map { it.id }.toSet())
        // Documents, pastes, text and links from descendants never enter the Media window.
        assertTrue(
            scan.items.none {
                it.id.startsWith("link:") || it.id.startsWith("pasted:") || it.id.endsWith(".pdf") || it.id.contains("secret")
            },
        )
        val childSnapshot = scan.snapshots.getValue("ses_child")
        assertEquals(child.toMediaSource(), childSnapshot.source)
        assertTrue(childSnapshot.isSourceAware)
        assertEquals(
            setOf(
                mediaID("user-img"),
                mediaID("tool-img"),
                "file:/child-dir/clip.mp4",
                "file:/child-dir/memo.m4a",
                "file:/child-dir/tool.mp4",
            ),
            childSnapshot.items.map { it.id }.toSet(),
        )
        assertTrue(childSnapshot.items.all { it.sessionID == "ses_child" && it.directory == "/child-dir" })
        val grandSnapshot = scan.snapshots.getValue("ses_grandchild")
        assertEquals(grand.toMediaSource(), grandSnapshot.source)
        assertTrue(grandSnapshot.isSourceAware)
        assertEquals(
            setOf(mediaID("grand-img"), "file:/grand-dir/grand.mp4", "file:/grand-dir/grand.m4a"),
            grandSnapshot.items.map { it.id }.toSet(),
        )
        assertTrue(grandSnapshot.items.all { it.sessionID == "ses_grandchild" && it.directory == "/grand-dir" })
        val rootSnapshot = scan.snapshots.getValue("ses_root")
        assertEquals(root.toMediaSource(), rootSnapshot.source)
        assertTrue(rootSnapshot.items.all { it.sessionID == "ses_root" && it.directory == "/root" })

        // Snapshot round-trip rebuilds images as images and video/audio as media files of their source.
        val rebuiltChild = childSnapshot.toItems().associateBy { it.id }
        assertEquals(2, rebuiltChild.values.count { it.content is SessionMedia.Content.Image })
        val childFiles = rebuiltChild.values.filter { it.content is SessionMedia.Content.File }
            .map { it.content as SessionMedia.Content.File }
        assertEquals(
            setOf(AgentFileReference.Kind.Video, AgentFileReference.Kind.Audio),
            childFiles.map { it.reference.kind }.toSet(),
        )
        assertTrue(childFiles.all { it.reference.kind.isMedia && it.reference.path.startsWith("/child-dir/") })
        assertTrue(rebuiltChild.values.all { it.sessionID == "ses_child" && it.directory == "/child-dir" })
        val rebuiltWindow = scan.toItems().associateBy { it.id }
        val toolVideo = rebuiltWindow.getValue("file:/child-dir/tool.mp4")
        assertEquals("ses_child", toolVideo.sessionID)
        assertEquals("/child-dir", toolVideo.directory)
        assertEquals(SessionMedia.Filter.media, toolVideo.filter)
        val grandAudio = rebuiltWindow.getValue("file:/grand-dir/grand.m4a")
        assertEquals("ses_grandchild", grandAudio.sessionID)
        assertEquals("/grand-dir", grandAudio.directory)
        assertEquals(SessionMedia.Filter.media, grandAudio.filter)
    }

    @Test fun crossSourceDedupeKeepsTheMostRecentOccurrence() = runBlocking {
        val root = session("ses_root", "/root", 1_000)
        val child = session("ses_child", "/child", 2_000)
        val pages = mapOf(
            root.id to listOf(
                listOf(
                    userImage("root-shared-images", "shared-root", "shared", at = 1_000),
                    media("root-only", 2_000),
                ),
            ),
            child.id to listOf(
                listOf(
                    userImage("child-shared-images", "shared-child", "shared", at = 3_000),
                    media("child-new", 4_000),
                ),
            ),
        )
        val scan = SessionMediaHistory(pagesBySession(pages), descendantsOf(listOf(child)))
            .refresh(server, root.toMediaSource(), now = now)
        assertEquals(listOf(mediaID("child-new"), mediaID("shared"), mediaID("root-only")), scan.items.map { it.id })
        val shared = scan.items.single { it.id == mediaID("shared") }
        assertEquals("shared-child", shared.image?.id)
        assertEquals("ses_child", shared.sessionID)
        assertEquals("/child", shared.directory)
        assertEquals(3_000L, shared.dateMillis)
        assertEquals("ses_child", scan.items.first { it.id == mediaID("child-new") }.sessionID)
        assertEquals("/root", scan.items.first { it.id == mediaID("root-only") }.directory)
    }

    @Test fun samePageReshareKeepsItsFirstChronologicalOccurrence() = runBlocking {
        val root = session()
        val page = listOf(
            userImage("first-images", "old-share", "same", at = 1_000),
            userImage("second-images", "new-share", "same", at = 2_000),
        )
        val scan = SessionMediaHistory(pagesBySession(mapOf(root.id to listOf(page))))
            .refresh(server, root.toMediaSource(), now = now)
        val item = scan.items.single()
        assertEquals(mediaID("same"), item.id)
        assertEquals("old-share", item.image?.id)
        assertEquals(1_000L, item.dateMillis)
    }

    @Test fun acrossPagesReshareKeepsItsFirstChronologicalOccurrence() = runBlocking {
        val root = session()
        val pages = listOf(
            listOf(
                userImage("p0-images", "dup-new", "dup", at = 2_500),
                media("newer", 3_000),
            ),
            listOf(
                media("older", 1_000),
                userImage("p1-images", "dup-old", "dup", at = 1_500),
            ),
        )
        val scan = SessionMediaHistory(pagesBySession(mapOf(root.id to pages)))
            .refresh(server, root.toMediaSource(), now = now)
        assertEquals(listOf(mediaID("newer"), mediaID("dup"), mediaID("older")), scan.items.map { it.id })
        val duplicate = scan.items.single { it.id == mediaID("dup") }
        assertEquals("dup-old", duplicate.image?.id)
        assertEquals(1_500L, duplicate.dateMillis)
    }

    @Test fun undatedMessagesSortAfterDatedOnes() = runBlocking {
        val root = session("ses_root", "/root", 1_000)
        val child = session("ses_child", "/child", 2_000)
        val pages = mapOf(
            root.id to listOf(listOf(media("undated"))),
            child.id to listOf(listOf(media("dated", 1_000))),
        )
        val scan = SessionMediaHistory(pagesBySession(pages), descendantsOf(listOf(child)))
            .refresh(server, root.toMediaSource(), now = now)
        assertEquals(listOf(mediaID("dated"), mediaID("undated")), scan.items.map { it.id })
        assertNull(scan.items.last().dateMillis)
    }

    @Test fun loadMoreAdvancesEachSourceCursorWithoutReReadingPages() = runBlocking {
        val root = session("ses_root", "/root", 1_000)
        val child = session("ses_child", "/child", 2_000)
        fun page(prefix: String, start: Long) = (0 until 15).map { media("$prefix-$it", start + it * 10L) }
        val pages = mapOf(
            root.id to listOf(page("r0", 1_000), page("r1", 800)),
            child.id to listOf(page("c0", 2_000), page("c1", 1_600), page("c2", 1_350)),
        )
        val calls = Collections.synchronizedList(mutableListOf<Pair<String, String?>>())
        val history = SessionMediaHistory(
            pagesBySession(pages) { sessionID, cursor -> calls.add(sessionID to cursor) },
            descendantsOf(listOf(child)),
        )
        val first = history.refresh(server, root.toMediaSource(), now = now)
        assertEquals(25, first.items.size)
        assertEquals(mediaID("c1-5"), first.items.last().id)
        assertTrue(first.canLoadMore)
        assertEquals(15, first.snapshots.getValue("ses_root").items.size)
        assertEquals(30, first.snapshots.getValue("ses_child").items.size)
        assertEquals("c1", first.snapshots.getValue("ses_root").nextCursor)
        assertEquals("c2", first.snapshots.getValue("ses_child").nextCursor)
        assertEquals(1, calls.count { it.first == "ses_root" })
        assertEquals(2, calls.count { it.first == "ses_child" })
        assertTrue(calls.contains("ses_child" to "c1"))

        calls.clear()
        val second = history.loadMore(server, root.toMediaSource(), windowsOf(first), shown = first.items, now = now)
        // Only the next older page of each source is requested: the first pages are not re-read.
        assertEquals(2, calls.size)
        assertTrue(calls.contains("ses_root" to "c1"))
        assertTrue(calls.contains("ses_child" to "c2"))
        assertEquals(75, second.items.size)
        assertEquals(first.items.map { it.id }, second.items.take(25).map { it.id })
        assertEquals(mediaID("r1-0"), second.items.last().id)
        assertFalse(second.canLoadMore)
        assertEquals(30, second.snapshots.getValue("ses_root").items.size)
        assertEquals(45, second.snapshots.getValue("ses_child").items.size)
        assertNull(second.snapshots.getValue("ses_root").nextCursor)
        assertTrue(second.snapshots.getValue("ses_root").exhausted)
        assertNull(second.snapshots.getValue("ses_child").nextCursor)
        assertTrue(second.snapshots.getValue("ses_child").exhausted)

        calls.clear()
        val third = history.loadMore(server, root.toMediaSource(), windowsOf(second), shown = second.items, now = now)
        // With every source exhausted there is nothing left to read: the window keeps all 75.
        assertTrue(calls.isEmpty())
        assertEquals(75, third.items.size)
        assertEquals(second.items.map { it.id }, third.items.map { it.id })
        assertFalse(third.canLoadMore)
    }

    @Test fun thresholdStopsWhenTheNextPageIsOlderThanTheCurrentTwentyFifth() = runBlocking {
        val root = session()
        val page0 = (0 until 30).map { media("m-$it", 1_000 + it * 10L) }
        val calls = AtomicInteger(0)
        val pages = mapOf(root.id to listOf(page0, listOf(media("older", 500))))
        val scan = SessionMediaHistory(pagesBySession(pages) { _, _ -> calls.incrementAndGet() })
            .refresh(server, root.toMediaSource(), now = now)
        assertEquals(1, calls.get())
        assertEquals(25, scan.items.size)
        assertEquals(mediaID("m-5"), scan.items.last().id)
        assertEquals(30, scan.snapshot.items.size)
        assertEquals("c1", scan.snapshot.nextCursor)
        assertTrue(scan.items.none { it.id == mediaID("older") })
        assertTrue(scan.canLoadMore)
    }

    @Test fun thresholdKeepsReadingWhileTheNextPageCouldEnterTheTopTwentyFive() = runBlocking {
        val root = session()
        val page0 = (0 until 25).map { media("k-$it", 1_000 + it * 10L) }
        val pages = listOf(page0, listOf(media("older", 900)), listOf(media("much-older", 800)))
        val calls = AtomicInteger(0)
        val scan = SessionMediaHistory(pagesBySession(mapOf(root.id to pages)) { _, _ -> calls.incrementAndGet() })
            .refresh(server, root.toMediaSource(), now = now)
        // The 25th candidate equals the oldest row read, so the next page is not proven older yet.
        assertEquals(2, calls.get())
        assertEquals(25, scan.items.size)
        assertEquals(mediaID("k-0"), scan.items.last().id)
        assertEquals(26, scan.snapshot.items.size)
        assertEquals("c2", scan.snapshot.nextCursor)
        assertTrue(scan.items.none { it.id == mediaID("older") })
        assertTrue(scan.canLoadMore)
    }

    @Test fun thresholdKeepsReadingWhenTheTwentyFifthCandidateHasNoDate() = runBlocking {
        val root = session()
        val page0 = listOf(media("undated")) + (0 until 24).map { media("dated-$it", 1_000L + it * 10) }
        val page1 = listOf(media("older-dated", 500))
        val calls = AtomicInteger(0)
        val pages = mapOf(root.id to listOf(page0, page1))
        val scan = SessionMediaHistory(pagesBySession(pages) { _, _ -> calls.incrementAndGet() })
            .refresh(server, root.toMediaSource(), now = now)
        // An undated 25th candidate cannot prune: the older dated page still enters the window.
        assertEquals(2, calls.get())
        assertEquals(25, scan.items.size)
        assertEquals(mediaID("older-dated"), scan.items.last().id)
        assertTrue(scan.items.none { it.id == mediaID("undated") })
        assertTrue(scan.snapshot.exhausted)
        assertEquals(26, scan.snapshot.items.size)
    }

    @Test fun bestFirstRefreshPrunesOldChildAndLoadMoreReadsIt() = runBlocking {
        val root = session("ses_root", "/root", 500)
        val recent = session("ses_child_recent", "/recent", 100_000)
        val fillers = (1..5).map { index -> session("ses_filler_$index", "/filler$index", 3_000L + index) }
        val old = session("ses_child_old", "/old", 2_000)
        val recentPage = (0 until 30).map { index -> media("recent-$index", 10_000L + index * 10) }
        val oldPages = listOf(
            (0 until 5).map { index -> media("old-0-$index", 1_000L + index * 10) },
            (0 until 5).map { index -> media("old-1-$index", 900L + index * 10) },
        )
        val fillerPages = fillers.associate { child ->
            val ordinal = child.id.removePrefix("ses_filler_").toInt()
            child.id to listOf(listOf(media("${child.id}-img", 2_500L + ordinal)))
        }
        val pages = mapOf(
            root.id to listOf(listOf(media("root-img", 400))),
            recent.id to listOf(recentPage),
            old.id to oldPages,
        ) + fillerPages
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val history = SessionMediaHistory(
            pagesBySession(pages) { sessionID, _ -> counts.hit(sessionID) },
            descendantsOf(listOf(recent, old) + fillers),
        )
        val first = history.refresh(server, root.toMediaSource(), now = now)
        // The recent child and five recent siblings fill the first concurrency batch, so the old
        // child isn't requested before 25 dated items are merged and its bound proves it older.
        // The root is read after them even with a lower bound: it anchors the family snapshot.
        assertEquals(0, counts.count(old.id))
        assertEquals(1, counts.count(recent.id))
        assertEquals(1, counts.count(root.id))
        fillers.forEach { assertEquals(1, counts.count(it.id)) }
        val expectedTop = (29 downTo 5).map { mediaID("recent-$it") }
        assertEquals(expectedTop, first.items.map { it.id })
        assertTrue(first.canLoadMore)
        assertNull(first.snapshots[old.id])
        assertEquals(setOf(root.id, recent.id) + fillers.map { it.id }, first.snapshots.keys)

        counts.clear()
        val more = history.loadMore(server, root.toMediaSource(), windowsOf(first), shown = first.items, now = now)
        assertTrue(counts.count(old.id) >= 1)
        val oldSnapshot = more.snapshots.getValue(old.id)
        assertEquals(10, oldSnapshot.items.size)
        assertTrue(oldSnapshot.items.all { it.sessionID == old.id && it.directory == "/old" })
        val oldIDs = ((0 until 5).map { "old-0-$it" } + (0 until 5).map { "old-1-$it" }).map(::mediaID)
        assertEquals(46, more.items.size)
        assertEquals(first.items.map { it.id }, more.items.take(25).map { it.id })
        assertTrue(more.items.map { it.id }.containsAll(oldIDs))
        assertFalse(more.canLoadMore)
    }

    @Test fun incrementalChildHeadIsAlwaysReadEvenWithALowBound() = runBlocking {
        val root = session("ses_root", "/root", 500)
        val recent = session("ses_child_recent", "/recent", 100_000)
        val childAtTwo = session("ses_child_inc", "/inc", 2_000)
        val childAtTwelve = session("ses_child_inc", "/inc", 12_000)
        val pages = mutableMapOf(
            root.id to listOf(listOf(media("root-img", 400))),
            recent.id to listOf((0 until 30).map { index -> media("recent-$index", 10_000L + index * 10) }),
            childAtTwo.id to listOf(listOf(media("inc-old-1", 600), media("inc-old-2", 700))),
        )
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        var children = listOf(recent, childAtTwo)
        val history = SessionMediaHistory(
            pagesBySession(pages) { sessionID, _ -> counts.hit(sessionID) },
            { _, _, _ -> OpenCodeSessionDescendants(children) },
        )
        val first = history.refresh(server, root.toMediaSource(), now = now)
        assertEquals(1, counts.count(childAtTwo.id))
        counts.clear()

        pages[childAtTwo.id] = listOf(
            listOf(media("inc-old-1", 600), media("inc-old-2", 700), media("inc-new", 11_000)),
        )
        children = listOf(recent, childAtTwelve)
        val second = history.refresh(server, root.toMediaSource(), windowsOf(first), now = now)
        // The incremental child's Head runs first although its cached oldest bound (600) is older
        // than the window's 25th item: skipping it would lose the session's new media.
        assertEquals(1, counts.count(childAtTwelve.id))
        assertEquals(1, counts.total())
        val expectedTop = listOf(mediaID("inc-new")) + (29 downTo 6).map { mediaID("recent-$it") }
        assertEquals(expectedTop, second.items.map { it.id })
        val childSnapshot = second.snapshots.getValue(childAtTwelve.id)
        assertEquals(childAtTwelve.toMediaSource(), childSnapshot.source)
        assertEquals(
            setOf(mediaID("inc-new"), mediaID("inc-old-1"), mediaID("inc-old-2")),
            childSnapshot.items.map { it.id }.toSet(),
        )
    }

    @Test fun unstartedChildWithUnknownUpdatedAtIsNeverPruned() = runBlocking {
        val root = session("ses_root", "/root", 5_000)
        val recent = session("ses_child_recent", "/recent", 100_000)
        val fillers = (1..4).map { index -> session("ses_filler_$index", "/filler$index", 3_000L + index) }
        val unknown = session("ses_child_unknown", "/unknown", 0)
        val pages = mapOf(
            root.id to listOf(listOf(media("root-img", 2_400))),
            recent.id to listOf((0 until 30).map { index -> media("recent-$index", 10_000L + index * 10) }),
            unknown.id to listOf(listOf(media("unknown-1", 11_000), media("unknown-2", 11_010))),
        ) + fillers.associate { child ->
            val ordinal = child.id.removePrefix("ses_filler_").toInt()
            child.id to listOf(listOf(media("${child.id}-img", 2_500L + ordinal)))
        }
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val scan = SessionMediaHistory(
            pagesBySession(pages) { sessionID, _ -> counts.hit(sessionID) },
            descendantsOf(listOf(recent, unknown) + fillers),
        ).refresh(server, root.toMediaSource(), now = now)
        // updatedAt 0 means unknown: the child sorts last but is never pruned, so it is read after
        // the first batch and its newer media enters the window.
        assertEquals(1, counts.count(unknown.id))
        assertEquals(listOf(mediaID("unknown-2"), mediaID("unknown-1")), scan.items.take(2).map { it.id })
        assertEquals(
            setOf(mediaID("unknown-1"), mediaID("unknown-2")),
            scan.snapshots.getValue(unknown.id).items.map { it.id }.toSet(),
        )
    }

    @Test fun operationBudgetReadsEightPagesPerSourceAndResetsPerOperation() = runBlocking {
        val root = session("ses_root", "/root", 1_000)
        val children = (1..4).map { session("ses_child_$it", "/c$it", 2_000L + it) }
        val ids = listOf(root.id) + children.map { it.id }
        // Equal timestamps keep the threshold from pruning, so only the page budgets stop the scan.
        val pages = ids.associateWith { id -> (0 until 10).map { page -> listOf(media("$id-$page", 1_000)) } }
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val history = SessionMediaHistory(
            pagesBySession(pages) { sessionID, _ -> counts.hit(sessionID) },
            descendantsOf(children),
        )
        val first = history.refresh(server, root.toMediaSource(), now = now)
        assertEquals(40, counts.total())
        ids.forEach { id ->
            assertEquals(8, counts.count(id))
            val snapshot = first.snapshots.getValue(id)
            assertEquals(8, snapshot.items.size)
            assertEquals("c8", snapshot.nextCursor)
            assertFalse(snapshot.exhausted)
        }
        assertEquals(25, first.items.size)
        assertTrue(first.canLoadMore)

        counts.clear()
        val second = history.loadMore(server, root.toMediaSource(), windowsOf(first), shown = first.items, now = now)
        // A new operation gets a fresh budget: it reads the next two pages of every source.
        assertEquals(10, counts.total())
        ids.forEach { id ->
            assertEquals(2, counts.count(id))
            val snapshot = second.snapshots.getValue(id)
            assertEquals(10, snapshot.items.size)
            assertTrue(snapshot.exhausted)
            assertNull(snapshot.nextCursor)
        }
        assertEquals(50, second.items.size)
        assertFalse(second.canLoadMore)
    }

    @Test fun scalableBudgetCoversEveryFirstPageAndGrowsPastTheOldFortyPageCap() = runBlocking {
        val root = session("ses_root", "/root", 1_000)
        val children = (1..59).map { session("ses_child_$it", "/c$it", 2_000L + it) }
        val pages = (listOf(root) + children).associate { member ->
            member.id to listOf(listOf(media("${member.id}-img", 1_000)))
        }
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val scan = SessionMediaHistory(
            pagesBySession(pages) { sessionID, _ -> counts.hit(sessionID) },
            descendantsOf(children),
        ).refresh(server, root.toMediaSource(), now = now)
        assertEquals(60, counts.total())
        (listOf(root) + children).forEach { assertEquals(1, counts.count(it.id)) }
        assertEquals(60, scan.snapshots.size)
        assertEquals(100, SessionMediaHistory.pagesPerOperation(60))
        assertEquals(25, scan.items.size)
        assertTrue(scan.canLoadMore)

        val deepRoot = session("ses_deep_root", "/deep", 1_000)
        val deepChildren = (1..10).map { session("ses_deep_$it", "/d$it", 2_000L + it) }
        val deepIds = listOf(deepRoot.id) + deepChildren.map { it.id }
        // Equal timestamps keep the threshold from pruning, so only the page budgets stop the scan.
        val deepPages = deepIds.associateWith { id -> (0 until 10).map { page -> listOf(media("$id-$page", 1_000)) } }
        val deepCounts = ConcurrentHashMap<String, AtomicInteger>()
        val deep = SessionMediaHistory(
            pagesBySession(deepPages) { sessionID, _ -> deepCounts.hit(sessionID) },
            descendantsOf(deepChildren),
        ).refresh(server, deepRoot.toMediaSource(), now = now)
        // 11 sources get maxOf(40, 11 + 40) = 51 pages: above the old 40 cap, below 8 per source.
        assertEquals(51, SessionMediaHistory.pagesPerOperation(deepIds.size))
        assertEquals(51, deepCounts.total())
        deepIds.forEach { id ->
            assertTrue("${deepCounts.count(id)} pages for $id", deepCounts.count(id) in 1..SessionMediaHistory.maximumPagesPerSource)
            val snapshot = deep.snapshots.getValue(id)
            assertEquals(deepCounts.count(id), snapshot.items.size)
            assertFalse(snapshot.exhausted)
            assertNotNull(snapshot.nextCursor)
        }
        assertEquals(25, deep.items.size)
        assertTrue(deep.canLoadMore)
    }

    @Test fun threeHundredChildrenAndRootAreScannedPersistedAndServedFromCache() = runBlocking {
        val root = session("ses_root", "/root", 1_000)
        val children = (1..300).map { session("ses_child_$it", "/c$it", 2_000L + it) }
        val pages = (listOf(root) + children).associate { member ->
            member.id to listOf(listOf(media("${member.id}-img", member.updatedAt.toEpochMilli())))
        }
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val history = SessionMediaHistory(
            pagesBySession(pages) { sessionID, _ -> counts.hit(sessionID) },
            descendantsOf(children),
        )
        val first = history.refresh(server, root.toMediaSource(), now = now)
        // Five batches of the most recent children reach the 25 dated items; the older children
        // are then pruned, while the root is still read as the family snapshot anchor.
        val readChildren = children.takeLast(30)
        val expectedSources = setOf(root.id) + readChildren.map { it.id }
        assertEquals(31, counts.total())
        assertEquals(1, counts.count(root.id))
        readChildren.forEach { assertEquals(1, counts.count(it.id)) }
        assertEquals(0, counts.count(children.first().id))
        val family = checkNotNull(first.family)
        assertEquals(300, family.descendants.size)
        assertFalse(family.truncated)
        assertEquals(expectedSources, first.snapshots.keys)
        assertEquals(25, first.items.size)
        assertTrue(first.canLoadMore)
        assertTrue(first.snapshots.values.all { it.version == SessionMediaSnapshot.formatVersion })
        val windows = windowsOf(first)
        assertEquals(expectedSources.size, windows.entries.size)
        val rootKey = sessionMediaWindowKey(server.persistenceID, root.id)
        assertNotNull(windows[rootKey])
        assertTrue(readChildren.all { windows[sessionMediaWindowKey(server.persistenceID, it.id)] != null })
        assertNull(windows[sessionMediaWindowKey(server.persistenceID, children.first().id)])

        counts.clear()
        val reopened = history.refresh(server, root.toMediaSource(), windows, now = now)
        // Read sources are cached and older children stay pruned: reopening serves the family
        // window with no /message pages.
        assertEquals(0, counts.total())
        assertEquals(first.items.map { it.id }, reopened.items.map { it.id })
        assertEquals(first.snapshot.familySignature, reopened.snapshot.familySignature)
        assertEquals(expectedSources, reopened.snapshots.keys)
        assertFalse(reopened.failed)
        assertTrue(windows.order.containsAll(expectedSources.map { sessionMediaWindowKey(server.persistenceID, it) }))
    }

    @Test fun thirtyThreeChildrenAllGetAFirstPageWithoutADescendantCap() = runBlocking {
        val root = session("ses_root", "/root", 1_000)
        val children = (1..33).map { session("ses_child_$it", "/c$it", 2_000L + it) }
        val ids = listOf(root.id) + children.map { it.id }
        val pages = ids.associateWith { id -> listOf(listOf(media("$id-img"))) }
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val history = SessionMediaHistory(
            pagesBySession(pages) { sessionID, _ -> counts.hit(sessionID) },
            descendantsOf(children),
        )
        val scan = history.refresh(server, root.toMediaSource(), now = now)
        assertEquals(34, counts.total())
        ids.forEach { assertEquals(1, counts.count(it)) }
        val family = checkNotNull(scan.family)
        assertEquals(33, family.descendants.size)
        assertFalse(family.truncated)
        assertEquals(34, scan.snapshots.size)
        assertEquals(25, scan.items.size)
        assertTrue(scan.canLoadMore)
    }

    @Test fun familyDiscoveryReceivesTheRootProjectIDAndKeepsAllDescendantsEvenWithManySources() = runBlocking {
        val root = session("ses_root", "/root", 1_000)
        val children = (1..45).map { session("ses_child_$it", "/c$it", 2_000L + it) }
        val pages = (listOf(root) + children).associate { id ->
            id.id to listOf(listOf(media("${id.id}-img")))
        }
        val seenProjectIDs = Collections.synchronizedList(mutableListOf<String?>())
        val scan = SessionMediaHistory(pagesBySession(pages)) { _, _, projectID ->
            seenProjectIDs.add(projectID)
            OpenCodeSessionDescendants(children)
        }.refresh(server, root.toMediaSource(), now = now)
        assertEquals(listOf<String?>("prj"), seenProjectIDs.toList())
        val family = checkNotNull(scan.family)
        assertEquals(45, family.descendants.size)
        assertFalse(family.truncated)
    }

    @Test fun pageRequestsStayWithinTheConcurrencyWindow() = runBlocking {
        val root = session("ses_root", "/root", 1_000)
        val children = (1..7).map { session("ses_child_$it", "/c$it", 2_000L + it) }
        val ids = listOf(root.id) + children.map { it.id }
        val pages = ids.associateWith { id -> listOf(listOf(media("$id-img"))) }
        val base = pagesBySession(pages)
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val history = SessionMediaHistory(
            { server, sessionID, cursor ->
                val current = active.incrementAndGet()
                synchronized(peak) { if (current > peak.get()) peak.set(current) }
                try {
                    repeat(5) { yield() }
                    base(server, sessionID, cursor)
                } finally {
                    active.decrementAndGet()
                }
            },
            descendantsOf(children),
        )
        val scan = history.refresh(server, root.toMediaSource(), now = now)
        assertEquals(8, scan.snapshots.size)
        assertTrue("peak ${peak.get()}", peak.get() in 4..SessionMediaHistory.concurrency)
        assertTrue(peak.get() <= SessionMediaHistory.concurrency)
    }

    @Test fun cancellationStopsTheScanAndPropagates() = runBlocking {
        val root = session()
        val gate = CompletableDeferred<Unit>()
        val calls = AtomicInteger(0)
        val history = SessionMediaHistory({ _, _, cursor ->
            calls.incrementAndGet()
            if (cursor == null) {
                OpenCodeTranscriptPage(listOf(media("first")), next = "c1")
            } else {
                gate.await()
                OpenCodeTranscriptPage(listOf(media("never")), next = null)
            }
        })
        val job = async { history.refresh(server, root.toMediaSource(), now = now) }
        SessionTestSupport.settle()
        assertEquals(2, calls.get())
        job.cancel()
        try {
            job.await()
            fail("the scan should be cancelled")
        } catch (_: CancellationException) {
            // Expected cooperation: the cancellation is propagated, never swallowed.
        }
        gate.complete(Unit)
        yield()
        assertEquals(2, calls.get())
    }

    @Test fun failingChildrenAreIsolatedAndNotRetriedOnReopen() = runBlocking {
        val root = session("ses_root", "/root", 1_000)
        val good = session("ses_good", "/good", 2_000)
        val missing = session("ses_missing", "/missing", 3_000)
        val forbidden = session("ses_forbidden", "/forbidden", 4_000)
        val pages = mapOf(
            "ses_root" to listOf(listOf(media("root-img", 1_000))),
            "ses_good" to listOf(listOf(media("good-img", 2_000))),
        )
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val base = pagesBySession(pages) { sessionID, _ -> counts.hit(sessionID) }
        val history = SessionMediaHistory(
            { server, sessionID, cursor ->
                when (sessionID) {
                    "ses_missing" -> {
                        counts.hit(sessionID)
                        throw OpenCodeClientError(message = "The server returned HTTP 404.", statusCode = 404)
                    }
                    "ses_forbidden" -> {
                        counts.hit(sessionID)
                        throw OpenCodeClientError(message = "The server returned HTTP 403.", statusCode = 403)
                    }
                    else -> base(server, sessionID, cursor)
                }
            },
            descendantsOf(listOf(good, missing, forbidden)),
        )
        val scan = history.refresh(server, root.toMediaSource(), now = now)
        assertFalse(scan.failed)
        assertEquals(setOf(mediaID("good-img"), mediaID("root-img")), scan.items.map { it.id }.toSet())
        assertEquals(1, counts.count("ses_root"))
        assertEquals(1, counts.count("ses_good"))
        assertEquals(1, counts.count("ses_missing"))
        assertEquals(1, counts.count("ses_forbidden"))
        assertTrue(scan.snapshots.getValue("ses_missing").failed)
        assertTrue(scan.snapshots.getValue("ses_forbidden").failed)
        assertTrue(scan.snapshots.getValue("ses_missing").items.isEmpty())
        assertFalse(scan.snapshots.getValue("ses_good").failed)
        assertFalse(scan.canLoadMore)

        val reopened = history.refresh(server, root.toMediaSource(), windowsOf(scan), now = now)
        // The failed children stay marked and are not retried by reopening with the same family.
        assertEquals(4, counts.total())
        assertEquals(1, counts.count("ses_missing"))
        assertEquals(1, counts.count("ses_forbidden"))
        assertEquals(setOf(mediaID("good-img"), mediaID("root-img")), reopened.items.map { it.id }.toSet())
        assertTrue(reopened.snapshots.getValue("ses_missing").failed)
        assertTrue(reopened.snapshots.getValue("ses_forbidden").failed)
    }

    @Test fun reopeningARootWithTheSameSignatureReadsNoPages() = runBlocking {
        val root = session("ses_root", "/root", 1_000)
        val child = session("ses_child", "/child", 2_000)
        val pages = mapOf(
            root.id to listOf(listOf(media("root-img", 1_000))),
            child.id to listOf(listOf(media("child-img", 2_000))),
        )
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val history = SessionMediaHistory(
            pagesBySession(pages) { sessionID, _ -> counts.hit(sessionID) },
            descendantsOf(listOf(child)),
        )
        val first = history.refresh(server, root.toMediaSource(), now = now)
        assertEquals(2, counts.total())
        counts.clear()
        val reopened = history.refresh(server, root.toMediaSource(), windowsOf(first), now = now)
        assertEquals(0, counts.total())
        assertEquals(first.items.map { it.id }, reopened.items.map { it.id })
        assertEquals(first.snapshot.familySignature, reopened.snapshot.familySignature)
        assertFalse(reopened.failed)
    }

    @Test fun aCachedChildSnapshotIsNotServedAsARootWindow() = runBlocking {
        val parent = session("ses_parent", "/parent", 1_000)
        val child = session("ses_child", "/child", 2_000)
        val grand = session("ses_grand", "/grand", 3_000)
        val pages = mapOf(
            parent.id to listOf(listOf(media("parent-img", 1_000))),
            child.id to listOf(
                listOf(
                    media("child-img", 2_000),
                    OpenCodeTranscriptItem.UserFiles(
                        "child-media",
                        listOf(
                            OpenCodeTranscriptFile("clip", "clip.mp4", "video/mp4", "/child/media/clip.mp4"),
                            OpenCodeTranscriptFile("memo", "memo.m4a", "audio/mp4", "/child/media/memo.m4a"),
                        ),
                    ),
                ),
            ),
            grand.id to listOf(listOf(media("grand-img", 3_000))),
        )
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val base = pagesBySession(pages) { sessionID, _ -> counts.hit(sessionID) }
        val history = SessionMediaHistory(base) { _, rootID, _ ->
            when (rootID) {
                parent.id -> OpenCodeSessionDescendants(listOf(child, grand))
                child.id -> OpenCodeSessionDescendants(listOf(grand))
                else -> OpenCodeSessionDescendants(emptyList())
            }
        }
        val parentScan = history.refresh(server, parent.toMediaSource(), now = now)
        val cachedChild = parentScan.snapshots.getValue(child.id)
        assertNull(cachedChild.familySignature)
        assertEquals(
            setOf("file:/child/media/clip.mp4", "file:/child/media/memo.m4a", mediaID("child-img")),
            cachedChild.items.map { it.id }.toSet(),
        )
        counts.clear()

        val childScan = history.refresh(server, child.toMediaSource(), windowsOf(parentScan), now = now)
        // Root semantics: the child is read again and contributes its own video/audio plus its
        // own family (the grandchild), not just the images-only snapshot cached as a descendant.
        assertEquals(1, counts.count(child.id))
        assertEquals(0, counts.count(grand.id))
        assertEquals(0, counts.count(parent.id))
        assertEquals(
            setOf(
                mediaID("grand-img"),
                mediaID("child-img"),
                "file:/child/media/clip.mp4",
                "file:/child/media/memo.m4a",
            ),
            childScan.items.map { it.id }.toSet(),
        )
        assertTrue(childScan.items.none { it.id == mediaID("parent-img") })
        val savedChild = childScan.snapshots.getValue(child.id)
        assertEquals(
            SessionMediaFamily(child.toMediaSource(), listOf(grand.toMediaSource())).signature,
            savedChild.familySignature,
        )
        assertEquals(
            setOf(mediaID("child-img"), "file:/child/media/clip.mp4", "file:/child/media/memo.m4a"),
            savedChild.items.map { it.id }.toSet(),
        )
    }

    @Test fun aChildRootSnapshotIsNotReusedByTheParentAsADescendantSource() = runBlocking {
        val parent = session("ses_parent", "/parent", 1_000)
        val child = session("ses_child", "/child", 2_000)
        val pages = mapOf(
            parent.id to listOf(listOf(media("parent-img", 3_000))),
            child.id to listOf(
                listOf(
                    media("child-img", 2_000),
                    OpenCodeTranscriptItem.UserFiles(
                        "child-media",
                        listOf(
                            OpenCodeTranscriptFile("clip", "clip.mp4", "video/mp4", "/child/media/clip.mp4"),
                            OpenCodeTranscriptFile("memo", "memo.m4a", "audio/mp4", "/child/media/memo.m4a"),
                        ),
                    ),
                ),
            ),
        )
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val base = pagesBySession(pages) { sessionID, _ -> counts.hit(sessionID) }
        val history = SessionMediaHistory(base) { _, rootID, _ ->
            if (rootID == parent.id) OpenCodeSessionDescendants(listOf(child))
            else OpenCodeSessionDescendants(emptyList())
        }
        val parentScan = history.refresh(server, parent.toMediaSource(), now = now)
        assertEquals(
            setOf(mediaID("parent-img"), mediaID("child-img"), "file:/child/media/clip.mp4", "file:/child/media/memo.m4a"),
            parentScan.items.map { it.id }.toSet(),
        )
        val cachedChild = parentScan.snapshots.getValue(child.id)
        assertNull(cachedChild.familySignature)
        assertEquals(
            setOf("file:/child/media/clip.mp4", "file:/child/media/memo.m4a", mediaID("child-img")),
            cachedChild.items.map { it.id }.toSet(),
        )
        counts.clear()

        val childScan = history.refresh(server, child.toMediaSource(), windowsOf(parentScan), now = now)
        assertEquals(
            setOf(mediaID("child-img"), "file:/child/media/clip.mp4", "file:/child/media/memo.m4a"),
            childScan.items.map { it.id }.toSet(),
        )
        val childRootSnapshot = childScan.snapshots.getValue(child.id)
        assertEquals(SessionMediaFamily(child.toMediaSource()).signature, childRootSnapshot.familySignature)
        assertTrue(childRootSnapshot.items.any { it.file != null })
        counts.clear()

        // The persisted store keeps the parent window and replaces the child's with its root-shaped one.
        val mixed = windowsOf(parentScan).setting(
            childRootSnapshot,
            sessionMediaWindowKey(server.persistenceID, child.id),
            0,
        )
        val parentAgain = history.refresh(server, parent.toMediaSource(), mixed, now = now)
        assertEquals(1, counts.count(child.id))
        assertEquals(0, counts.count(parent.id))
        assertEquals(
            setOf(mediaID("parent-img"), mediaID("child-img"), "file:/child/media/clip.mp4", "file:/child/media/memo.m4a"),
            parentAgain.items.map { it.id }.toSet(),
        )
        val childSnapshot = parentAgain.snapshots.getValue(child.id)
        assertNull(childSnapshot.familySignature)
        assertEquals(
            setOf("file:/child/media/clip.mp4", "file:/child/media/memo.m4a", mediaID("child-img")),
            childSnapshot.items.map { it.id }.toSet(),
        )
        assertTrue(childSnapshot.items.any { it.file != null })

        counts.clear()
        val reopened = history.refresh(server, parent.toMediaSource(), windowsOf(parentAgain), now = now)
        assertEquals(0, counts.total())
        assertEquals(
            setOf(mediaID("parent-img"), mediaID("child-img"), "file:/child/media/clip.mp4", "file:/child/media/memo.m4a"),
            reopened.items.map { it.id }.toSet(),
        )
    }

    @Test fun aChildRootSnapshotCannotFeedIncrementalDescendantUpdates() = runBlocking {
        val parent = session("ses_parent", "/parent", 1_000)
        val childAtTwo = session("ses_child", "/child", 2_000)
        val childAtThree = session("ses_child", "/child", 3_000)
        val pages = mapOf(
            parent.id to listOf(listOf(media("parent-img", 3_000))),
            childAtTwo.id to listOf(
                listOf(
                    media("child-img", 2_000),
                    OpenCodeTranscriptItem.UserFiles(
                        "child-media",
                        listOf(
                            OpenCodeTranscriptFile("clip", "clip.mp4", "video/mp4", "/child/media/clip.mp4"),
                            OpenCodeTranscriptFile("memo", "memo.m4a", "audio/mp4", "/child/media/memo.m4a"),
                        ),
                    ),
                ),
            ),
        )
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val base = pagesBySession(pages) { sessionID, _ -> counts.hit(sessionID) }
        // The child scanned as root first: root snapshot with a family signature and video/audio.
        val childRoot = SessionMediaHistory(base, descendantsOf(emptyList()))
            .refresh(server, childAtTwo.toMediaSource(), now = now)
        val rootSnapshot = childRoot.snapshots.getValue(childAtTwo.id)
        assertEquals(SessionMediaFamily(childAtTwo.toMediaSource()).signature, rootSnapshot.familySignature)
        assertNotNull(rootSnapshot.newestMessageID)
        assertTrue(rootSnapshot.items.any { it.file != null })
        counts.clear()

        // The child's updatedAt moved on: only the sameIdentity (Incremental) path could reuse it.
        val windows = SessionMediaWindows().setting(
            rootSnapshot,
            sessionMediaWindowKey(server.persistenceID, childAtTwo.id),
            0,
        )
        val scan = SessionMediaHistory(base, descendantsOf(listOf(childAtThree)))
            .refresh(server, parent.toMediaSource(), windows, now = now)
        assertEquals(1, counts.count(parent.id))
        assertEquals(1, counts.count(childAtTwo.id))
        assertEquals(
            setOf(mediaID("parent-img"), mediaID("child-img"), "file:/child/media/clip.mp4", "file:/child/media/memo.m4a"),
            scan.items.map { it.id }.toSet(),
        )
        assertTrue(scan.items.any { it.file != null })
        val childSnapshot = scan.snapshots.getValue(childAtTwo.id)
        assertNull(childSnapshot.familySignature)
        assertEquals(childAtThree.toMediaSource(), childSnapshot.source)
        assertEquals(
            setOf("file:/child/media/clip.mp4", "file:/child/media/memo.m4a", mediaID("child-img")),
            childSnapshot.items.map { it.id }.toSet(),
        )
        assertTrue(childSnapshot.items.any { it.file != null })
    }

    @Test fun aCorruptChildSnapshotCannotLeakNonMediaItemsIntoTheParentWindow() = runBlocking {
        val parent = session("ses_parent", "/parent", 1_000)
        val child = session("ses_child", "/child", 2_000)
        val pages = mapOf(
            parent.id to listOf(listOf(media("parent-img", 3_000))),
            child.id to listOf(listOf(media("child-img", 2_000))),
        )
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val history = SessionMediaHistory(
            pagesBySession(pages) { sessionID, _ -> counts.hit(sessionID) },
            descendantsOf(listOf(child)),
        )
        val first = history.refresh(server, parent.toMediaSource(), now = now)
        val childSnapshot = first.snapshots.getValue(child.id)
        val corruptFile = SessionMediaRef(
            id = "file:/child/media/secret.pdf",
            origin = SessionMedia.Origin.agent,
            file = AgentFileReference("/child/media/secret.pdf"),
            name = "secret.pdf",
            mime = "application/pdf",
            sessionID = child.id,
            directory = child.directory,
        )
        val windows = windowsOf(first).setting(
            childSnapshot.copy(items = childSnapshot.items + corruptFile),
            sessionMediaWindowKey(server.persistenceID, child.id),
            0,
        )
        counts.clear()
        val scan = history.refresh(server, parent.toMediaSource(), windows, now = now)
        assertEquals(0, counts.total())
        assertEquals(listOf(mediaID("parent-img"), mediaID("child-img")), scan.items.map { it.id })
        assertEquals(listOf(mediaID("child-img")), scan.snapshots.getValue(child.id).items.map { it.id })
        assertTrue(scan.snapshots.getValue(child.id).items.none { it.file != null })
    }

    @Test fun familyCacheHitReadsNoPagesAndChangedChildIsRescannedAlone() = runBlocking {
        val root = session("ses_root", "/root", 1_000)
        val childA = session("ses_child_a", "/a", 2_000)
        val childB = session("ses_child_b", "/b", 3_000)
        val pages = mutableMapOf(
            "ses_root" to listOf(listOf(media("root-img", 1_000))),
            "ses_child_a" to listOf(listOf(media("a-1", 2_000), media("a-2", 2_100))),
            "ses_child_b" to listOf(listOf(media("b-1", 3_000))),
        )
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val base = pagesBySession(pages) { sessionID, _ -> counts.hit(sessionID) }
        var familyOrder = listOf(childA, childB)
        val history = SessionMediaHistory(base, { _, _, _ -> OpenCodeSessionDescendants(familyOrder) })
        val first = history.refresh(server, root.toMediaSource(), now = now)
        assertEquals(3, counts.total())
        assertEquals(1, counts.count("ses_root"))
        assertEquals(1, counts.count("ses_child_a"))
        assertEquals(1, counts.count("ses_child_b"))
        val firstIDs = listOf(mediaID("b-1"), mediaID("a-2"), mediaID("a-1"), mediaID("root-img"))
        assertEquals(firstIDs, first.items.map { it.id })

        familyOrder = listOf(childB, childA)
        val cached = history.refresh(server, root.toMediaSource(), windowsOf(first), now = now)
        assertEquals(3, counts.total())
        assertEquals(firstIDs, cached.items.map { it.id })

        val updatedA = childA.copy(updatedAt = Instant.ofEpochMilli(4_000))
        familyOrder = listOf(updatedA, childB)
        pages["ses_child_a"] = listOf(listOf(media("a-1", 2_000), media("a-2", 2_100), media("a-3", 4_000)))
        val refreshed = history.refresh(server, root.toMediaSource(), windowsOf(first), now = now)
        assertEquals(4, counts.total())
        assertEquals(1, counts.count("ses_root"))
        assertEquals(2, counts.count("ses_child_a"))
        assertEquals(1, counts.count("ses_child_b"))
        assertEquals(
            listOf(mediaID("a-3"), mediaID("b-1"), mediaID("a-2"), mediaID("a-1"), mediaID("root-img")),
            refreshed.items.map { it.id },
        )
        val snapshotA = refreshed.snapshots.getValue("ses_child_a")
        assertEquals(updatedA.toMediaSource(), snapshotA.source)
        assertEquals(listOf(mediaID("a-3"), mediaID("a-2"), mediaID("a-1")), snapshotA.items.map { it.id })
        assertTrue(snapshotA.exhausted)
        assertEquals(1, refreshed.snapshots.getValue("ses_child_b").items.size)
        assertEquals(1, refreshed.snapshots.getValue("ses_root").items.size)
        assertNotEquals(first.snapshot.familySignature, refreshed.snapshot.familySignature)
        assertEquals(
            SessionMediaFamily(root.toMediaSource(), listOf(updatedA.toMediaSource(), childB.toMediaSource())).signature,
            refreshed.snapshot.familySignature,
        )
    }

    @Test fun deletingAChildDropsItsSnapshotWithoutMessageRequests() = runBlocking {
        val root = session("ses_root", "/root", 1_000)
        val child = session("ses_child", "/child", 2_000)
        val pages = mapOf(
            "ses_root" to listOf((0 until 30).map { media("root-$it") }),
            "ses_child" to listOf(listOf(media("child-1"))),
        )
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val base = pagesBySession(pages) { sessionID, _ -> counts.hit(sessionID) }
        var children = listOf(child)
        val history = SessionMediaHistory(base, { _, _, _ -> OpenCodeSessionDescendants(children) })
        val first = history.refresh(server, root.toMediaSource(), now = now)
        assertEquals(2, counts.total())
        assertEquals(30, first.snapshots.getValue("ses_root").items.size)
        assertEquals(1, first.snapshots.getValue("ses_child").items.size)

        children = emptyList()
        val after = history.refresh(server, root.toMediaSource(), windowsOf(first), now = now)
        assertEquals(2, counts.total())
        assertEquals(setOf("ses_root"), after.snapshots.keys)
        assertNull(after.snapshots["ses_child"])
        assertEquals(30, after.snapshot.items.size)
        assertEquals(25, after.items.size)
        assertTrue(after.items.none { it.id == mediaID("child-1") })
        assertNotEquals(first.snapshot.familySignature, after.snapshot.familySignature)
    }

    @Test fun aNewChildIsScannedWhileCachedSourcesStayUntouched() = runBlocking {
        val root = session("ses_root", "/root", 1_000)
        val childA = session("ses_child_a", "/a", 2_000)
        val childB = session("ses_child_b", "/b", 3_000)
        val pages = mutableMapOf(
            "ses_root" to listOf(listOf(media("root-img", 1_000))),
            "ses_child_a" to listOf(listOf(media("a-img", 2_000))),
        )
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val base = pagesBySession(pages) { sessionID, _ -> counts.hit(sessionID) }
        var children = listOf(childA)
        val history = SessionMediaHistory(base, { _, _, _ -> OpenCodeSessionDescendants(children) })
        val first = history.refresh(server, root.toMediaSource(), now = now)
        assertEquals(2, counts.total())

        children = listOf(childA, childB)
        pages["ses_child_b"] = listOf(listOf(media("b-img", 3_000)))
        val second = history.refresh(server, root.toMediaSource(), windowsOf(first), now = now)
        assertEquals(3, counts.total())
        assertEquals(1, counts.count("ses_root"))
        assertEquals(1, counts.count("ses_child_a"))
        assertEquals(1, counts.count("ses_child_b"))
        assertNotNull(second.snapshots["ses_child_b"])
        assertEquals(setOf("ses_root", "ses_child_a", "ses_child_b"), second.snapshots.keys)
        assertEquals(listOf(mediaID("b-img"), mediaID("a-img"), mediaID("root-img")), second.items.map { it.id })
        assertNotEquals(first.snapshot.familySignature, second.snapshot.familySignature)
    }

    @Test fun aChildRevertHidesItsUndoneImagesVideoAndAudioAndRecordsTheBoundary() = runBlocking {
        val root = session("ses_root", "/root", 1_000)
        val child = session("ses_child", "/child", 2_000, revertMessageID = "msg_revert")
        fun files(id: String, vararg files: OpenCodeTranscriptFile) = OpenCodeTranscriptItem.UserFiles(id, files.toList())
        val pages = mapOf(
            "ses_root" to listOf(listOf(media("root-img", 1_000))),
            "ses_child" to listOf(
                listOf(
                    media("hidden", 3_000),
                    files(
                        "hidden-media",
                        OpenCodeTranscriptFile("hidden-video", "hidden.mp4", "video/mp4", "/child/hidden.mp4"),
                        OpenCodeTranscriptFile("hidden-audio", "hidden.m4a", "audio/mp4", "/child/hidden.m4a"),
                    ),
                ),
                listOf(
                    media("visible", 1_000),
                    files(
                        "visible-media",
                        OpenCodeTranscriptFile("visible-video", "visible.mp4", "video/mp4", "/child/visible.mp4"),
                        OpenCodeTranscriptFile("visible-audio", "visible.m4a", "audio/mp4", "/child/visible.m4a"),
                    ),
                    OpenCodeTranscriptItem.UserText("msg_revert", "undo", createdAt = Instant.ofEpochMilli(2_000)),
                ),
            ),
        )
        val scan = SessionMediaHistory(pagesBySession(pages), descendantsOf(listOf(child)))
            .refresh(server, root.toMediaSource(), now = now)
        val visible = setOf(
            mediaID("root-img"),
            mediaID("visible"),
            "file:/child/visible.mp4",
            "file:/child/visible.m4a",
        )
        assertEquals(visible, scan.items.map { it.id }.toSet())
        assertTrue(scan.items.none { it.id == mediaID("hidden") || it.id.contains("hidden") })
        val childSnapshot = scan.snapshots.getValue("ses_child")
        assertEquals("msg_revert", childSnapshot.source?.revertMessageID)
        assertTrue(childSnapshot.revertBoundaryReached)
        assertEquals(
            setOf(mediaID("visible"), "file:/child/visible.mp4", "file:/child/visible.m4a"),
            childSnapshot.items.map { it.id }.toSet(),
        )
        assertTrue(childSnapshot.items.all { it.sessionID == "ses_child" && it.directory == "/child" })
        assertTrue(childSnapshot.exhausted)
    }

    @Test fun aVersionTwoChildSnapshotIsNotServedAndIsRescannedWithVideoAndAudio() = runBlocking {
        val parent = session("ses_parent", "/parent", 1_000)
        val child = session("ses_child", "/child", 2_000)
        val pages = mapOf(
            parent.id to listOf(listOf(media("parent-img", 3_000))),
            child.id to listOf(
                listOf(
                    media("child-img", 2_000),
                    OpenCodeTranscriptItem.UserFiles(
                        "child-media",
                        listOf(
                            OpenCodeTranscriptFile("clip", "clip.mp4", "video/mp4", "/child/media/clip.mp4"),
                            OpenCodeTranscriptFile("memo", "memo.m4a", "audio/mp4", "/child/media/memo.m4a"),
                        ),
                    ),
                ),
            ),
        )
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val history = SessionMediaHistory(
            pagesBySession(pages) { sessionID, _ -> counts.hit(sessionID) },
            descendantsOf(listOf(child)),
        )
        val first = history.refresh(server, parent.toMediaSource(), now = now)
        val v3 = first.snapshots.getValue(child.id)
        assertEquals(SessionMediaSnapshot.formatVersion, v3.version)
        assertTrue(v3.items.any { it.file != null })
        // A v2 descendant window: source-aware and fresh, but written when descendants held images only.
        val v2 = v3.copy(version = 2, items = v3.items.filter { it.image != null })
        assertFalse(v2.isSourceAware)
        val childKey = sessionMediaWindowKey(server.persistenceID, child.id)
        assertNull(SessionMediaWindows().setting(v2, childKey, 0).matching(childKey, 0))
        val windows = windowsOf(first).setting(v2, childKey, 0)
        counts.clear()
        val second = history.refresh(server, parent.toMediaSource(), windows, now = now)
        assertEquals(0, counts.count(parent.id))
        assertEquals(1, counts.count(child.id))
        val saved = second.snapshots.getValue(child.id)
        assertEquals(SessionMediaSnapshot.formatVersion, saved.version)
        assertTrue(saved.isSourceAware)
        assertEquals(
            setOf(mediaID("child-img"), "file:/child/media/clip.mp4", "file:/child/media/memo.m4a"),
            saved.items.map { it.id }.toSet(),
        )
        assertEquals(
            setOf(
                mediaID("parent-img"),
                mediaID("child-img"),
                "file:/child/media/clip.mp4",
                "file:/child/media/memo.m4a",
            ),
            second.items.map { it.id }.toSet(),
        )
    }

    @Test fun openingAChildSessionScansOnlyItsSubtree() = runBlocking {
        val parent = session("ses_parent", "/parent", 1_000)
        val child = session("ses_child", "/child", 2_000)
        val sibling = session("ses_sibling", "/sibling", 3_000)
        val grandchild = session("ses_grandchild", "/grand", 4_000)
        val pages = mapOf(
            "ses_parent" to listOf(listOf(media("parent-img", 1_000))),
            "ses_sibling" to listOf(listOf(media("sibling-img", 3_000))),
            "ses_child" to listOf(listOf(media("child-img", 2_000))),
            "ses_grandchild" to listOf(listOf(media("grand-img", 4_000))),
        )
        val requested = ConcurrentHashMap<String, AtomicInteger>()
        val history = SessionMediaHistory(
            pagesBySession(pages) { sessionID, _ -> requested.hit(sessionID) },
            descendantsOf(listOf(grandchild)),
        )
        val scan = history.refresh(server, child.toMediaSource(), now = now)
        assertEquals(setOf(mediaID("child-img"), mediaID("grand-img")), scan.items.map { it.id }.toSet())
        assertEquals(setOf("ses_child", "ses_grandchild"), requested.keys)
        assertEquals(1, requested.count("ses_child"))
        assertEquals(1, requested.count("ses_grandchild"))
        assertEquals(setOf("ses_child", "ses_grandchild"), scan.snapshots.keys)
        assertEquals(listOf(grandchild.toMediaSource()), scan.family!!.descendants)
    }

    @Test fun nestedDescendantsMergeWithTheirOwnSessionAndDirectory() = runBlocking {
        val root = session("ses_root", "/root", 1_000)
        val child = session("ses_child", "/child", 2_000)
        val grandchild = session("ses_grandchild", "/grand", 3_000)
        val pages = mapOf(
            "ses_root" to listOf(listOf(media("root-img", 1_000))),
            "ses_child" to listOf(listOf(media("child-img", 2_000))),
            "ses_grandchild" to listOf(listOf(media("grand-img", 3_000))),
        )
        val scan = SessionMediaHistory(pagesBySession(pages), descendantsOf(listOf(child, grandchild)))
            .refresh(server, root.toMediaSource(), now = now)
        assertEquals(listOf(mediaID("grand-img"), mediaID("child-img"), mediaID("root-img")), scan.items.map { it.id })
        assertEquals(
            listOf("/grand" to "ses_grandchild", "/child" to "ses_child", "/root" to "ses_root"),
            scan.items.map { it.directory to it.sessionID },
        )
        assertEquals(listOf("/root", "/child", "/grand"), scan.snapshots.values.map { it.source?.directory })
        assertEquals(setOf("ses_root", "ses_child", "ses_grandchild"), scan.snapshots.keys)
    }

    @Test fun aFailedDescendantListingFallsBackToTheRootAndRescansWhenItRecovers() = runBlocking {
        val root = session("ses_root", "/root", 1_000)
        val child = session("ses_child", "/child", 2_000)
        val pages = mapOf(
            "ses_root" to listOf(listOf(media("root-img", 1_000))),
            "ses_child" to listOf(listOf(media("child-img", 2_000))),
        )
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val base = pagesBySession(pages) { sessionID, _ -> counts.hit(sessionID) }
        var failing = true
        val history = SessionMediaHistory(base, { _, _, _ ->
            if (failing) throw OpenCodeClientError(message = "The server returned HTTP 500.", statusCode = 500)
            OpenCodeSessionDescendants(listOf(child))
        })
        val first = history.refresh(server, root.toMediaSource(), now = now)
        assertFalse(first.failed)
        assertEquals(listOf(mediaID("root-img")), first.items.map { it.id })
        val family = checkNotNull(first.family)
        assertTrue(family.truncated)
        assertTrue(family.descendants.isEmpty())
        assertEquals(1, counts.count("ses_root"))

        failing = false
        val second = history.refresh(server, root.toMediaSource(), windowsOf(first), now = now)
        assertEquals(1, counts.count("ses_root"))
        assertEquals(1, counts.count("ses_child"))
        assertEquals(listOf(mediaID("child-img"), mediaID("root-img")), second.items.map { it.id })
        assertEquals(1, second.family!!.descendants.size)
        assertNotEquals(first.snapshot.familySignature, second.snapshot.familySignature)
    }
}
