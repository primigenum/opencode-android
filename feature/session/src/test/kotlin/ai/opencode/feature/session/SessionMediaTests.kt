package ai.opencode.feature.session

import ai.opencode.core.dependencies.withDependencies
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.shared
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.media.AgentImageKey
import ai.opencode.feature.media.AgentImagePreviews
import ai.opencode.feature.media.CachedImage
import ai.opencode.feature.media.DecodedImageCache
import ai.opencode.feature.session.SessionFeature.Action
import ai.opencode.feature.session.SessionFeature.State
import ai.opencode.feature.session.SessionMedia.Content
import ai.opencode.feature.session.SessionMedia.Filter
import ai.opencode.feature.session.SessionMedia.Origin
import ai.opencode.feature.session.SessionTestSupport.append
import ai.opencode.feature.session.SessionTestSupport.increment
import ai.opencode.feature.session.SessionTestSupport.receive
import ai.opencode.feature.session.SessionTestSupport.sessionTest
import ai.opencode.server.OpenCodeClient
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
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant

/** Under Robolectric: bare URLs are found with `Patterns.WEB_URL`. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SessionMediaTests {
    @get:Rule val isolation = TestIsolationRule()
    private val server = OpenCodeServer("https://fixture.invalid", "", "")
    private val dir = "/project"
    private val hash = "c".repeat(64)

    private fun tool(id: String, path: String, images: List<OpenCodeImageAttachment> = emptyList(), videos: List<OpenCodeTranscriptFile> = emptyList(), status: OpenCodeToolCall.Status = OpenCodeToolCall.Status.Completed) =
        OpenCodeTranscriptItem.Tool(id, OpenCodeToolCall("call-$id", name = "read", status = status,
            input = OpenCodeJSONValue.Object(mapOf("path" to OpenCodeJSONValue.Str(path))), output = emptyList(), metadata = emptyMap(),
            images = images, videos = videos))

    private fun session(revert: String? = null) = OpenCodeSession(
        id = "ses_media", serverTitle = "Media", projectID = "prj", directory = dir,
        updatedAt = Instant.ofEpochSecond(100), revertMessageID = revert,
    )

    private fun ids(items: List<SessionMedia.Item>) = items.map { it.id }

    @Test fun collectsAttachmentsFilesAndLinksNewestFirstOnceEach() {
        val pasted = "line\n".repeat(40)
        val items = listOf(
            OpenCodeTranscriptItem.UserText("msg_1", "Compare https://example.com/spec and http://localhost:3000/dev"),
            OpenCodeTranscriptItem.UserImages("msg_1-images", listOf(
                OpenCodeImageAttachment("att", byteArrayOf(1, 2), name = "photo.png", mime = "image/png"),
                OpenCodeImageAttachment("gone", isUnavailable = true),
            )),
            OpenCodeTranscriptItem.UserFiles("msg_1-files", listOf(
                OpenCodeTranscriptFile("report", "report.pdf", "application/pdf", "/project/docs/report.pdf"),
                OpenCodeTranscriptFile("paste", "Pasted Text", "text/plain", text = pasted),
                OpenCodeTranscriptFile("lost", "lost.mov", "video/quicktime", mediaHash = hash, isUnavailable = true),
            )),
            tool("tool_1", "media/amber.png", images = listOf(OpenCodeImageAttachment("read-pixels", byteArrayOf(3)))),
            OpenCodeTranscriptItem.AssistantMarkdown(
                "msg_2-text",
                "Here it is:\n\n`docs/report.pdf`\n\n`media/orbit.mp4`\n\nSee [the spec](https://example.com/spec?utm_source=x) and [the **OpenCode** docs](https://opencode.ai/docs). " +
                    "Not https://example.com/reset?token=abc.",
            ),
        )
        val media = SessionMedia.collect(items, dir)
        assertEquals(
            listOf(
                // The reply, newest: what it shared first (report.pdf and the spec were the user's).
                "file:/project/media/orbit.mp4", "link:https://opencode.ai/docs",
                // The image read: one card for the file, not a second for its pixels.
                "file:/project/media/amber.png",
                "file:/project/docs/report.pdf", "pasted:paste",
                "image:att",
                "link:https://example.com/spec",
            ),
            ids(media),
        )
        val origins = media.associate { it.id to it.origin }
        assertEquals(Origin.agent, origins["file:/project/media/orbit.mp4"])
        assertEquals(Origin.agent, origins["link:https://opencode.ai/docs"])
        assertEquals(Origin.user, origins["file:/project/docs/report.pdf"])
        assertEquals(Origin.user, origins["link:https://example.com/spec"])
        assertEquals(Content.Link("https://opencode.ai/docs", "the OpenCode docs"), media[1].content)
        assertEquals(Content.Link("https://example.com/spec", "the spec"), media.last().content)
        assertEquals("the OpenCode docs", SessionMedia.title(media[1].content))
        assertEquals("the spec", SessionMedia.title(media.last().content))
        assertEquals("Spec", SessionMedia.title(Content.Link("https://example.com/spec", null)))
        assertEquals("example.com", SessionMedia.title(Content.Link("https://example.com/", null)))
        assertEquals("report.pdf", SessionMedia.title(media[3].content))
        assertTrue(media[4].content is Content.PastedText)
        assertEquals("read-pixels", (media[2].content as Content.File).thumbnail?.id)
    }

    @Test fun privateLinksAndRunningToolsStayOut() {
        val items = listOf(
            OpenCodeTranscriptItem.UserText("msg_1", "Preview at http://localhost:5173 and https://box.tail1234.ts.net/app, token https://example.com/a?token=secret"),
            tool("tool_running", "/project/docs/spec.pdf", status = OpenCodeToolCall.Status.Running),
            tool("tool_failed", "/project/docs/notes.pdf", status = OpenCodeToolCall.Status.Error),
            OpenCodeTranscriptItem.AssistantMarkdown("msg_2-text", "![code](src/App.kt)"),
        )
        assertEquals(emptyList<SessionMedia.Item>(), SessionMedia.collect(items, dir))
        // Once done, a document or audio a tool read earns a card; a code file it read doesn't.
        val done = listOf(tool("tool_code", "src/App.kt"), tool("tool_spec", "/project/docs/spec.pdf"), tool("tool_note", "/project/notes/memo.m4a"))
        val media = SessionMedia.collect(done, dir)
        assertEquals(listOf("file:/project/notes/memo.m4a"), ids(SessionMedia.filtered(media, Filter.media)))
        assertEquals(listOf("file:/project/docs/spec.pdf"), ids(SessionMedia.filtered(media, Filter.files)))
    }

    @Test fun aToolsPageImagesStayBesideItsDocument() {
        val pages = listOf(OpenCodeImageAttachment("page-1", byteArrayOf(1)), OpenCodeImageAttachment("page-2", byteArrayOf(2)))
        val media = SessionMedia.collect(listOf(tool("tool_report", "/project/docs/report.pdf", images = pages)), dir)
        assertEquals(listOf("image:page-1", "image:page-2"), ids(SessionMedia.filtered(media, Filter.media)))
        assertEquals(listOf("file:/project/docs/report.pdf"), ids(SessionMedia.filtered(media, Filter.files)))
        assertNull((media.last().content as Content.File).thumbnail)
    }

    @Test fun filtersSplitMediaFilesAndLinksWithNoMixedView() {
        val items = listOf(
            OpenCodeTranscriptItem.UserText("msg_1", "https://example.com/a"),
            OpenCodeTranscriptItem.UserImages("msg_1-images", listOf(OpenCodeImageAttachment("att", mediaHash = hash))),
            OpenCodeTranscriptItem.UserFiles("msg_1-files", listOf(OpenCodeTranscriptFile("paste", "Pasted Text", "text/plain", text = "a\nb"))),
            OpenCodeTranscriptItem.AssistantMarkdown("msg_2-text", "`notes/plan.pdf`, `media/memo.m4a`, `media/clip.mp4`, `media/shot.png` and https://example.org/b"),
        )
        val all = SessionMedia.collect(items, dir)
        assertEquals(listOf(Filter.media, Filter.files, Filter.links), Filter.entries)
        assertEquals(
            listOf("file:/project/media/memo.m4a", "file:/project/media/clip.mp4", "file:/project/media/shot.png", "media:$hash"),
            ids(SessionMedia.filtered(all, Filter.media)),
        )
        assertEquals(listOf("file:/project/notes/plan.pdf", "pasted:paste"), ids(SessionMedia.filtered(all, Filter.files)))
        assertEquals(listOf("link:https://example.org/b", "link:https://example.com/a"), ids(SessionMedia.filtered(all, Filter.links)))
        // Every item is in exactly one list.
        assertEquals(all.size, Filter.entries.sumOf { SessionMedia.filtered(all, it).size })
        assertEquals(emptyList<SessionMedia.Item>(), SessionMedia.filtered(SessionMedia.collect(emptyList(), dir), Filter.links))
    }

    @Test fun mediaOpensOnItsCardInAGalleryOfOnlyTheSessionsMedia() {
        val items = listOf(
            OpenCodeTranscriptItem.UserImages("msg_1-images", listOf(OpenCodeImageAttachment("att", byteArrayOf(1, 2), name = "hero.png"))),
            OpenCodeTranscriptItem.UserFiles("msg_1-files", listOf(OpenCodeTranscriptFile("brief", "brief.pdf", "application/pdf", "/project/docs/brief.pdf"))),
            OpenCodeTranscriptItem.AssistantMarkdown("msg_2-text", "`media/memo.m4a`\n\n`media/clip.mp4`\n\nhttps://example.org/b"),
        )
        val all = SessionMedia.collect(items, dir)
        val memo = all.first { it.id == "file:/project/media/memo.m4a" }
        val gallery = SessionMedia.gallery(all, memo, server, dir)!!
        // The Media tab's order, newest first; no PDF, paste or link.
        assertEquals(listOf("file:media/memo.m4a", "file:media/clip.mp4", "att"), gallery.pages.map { it.id })
        assertEquals(SessionMedia.zoomSourceID(memo), gallery.id)
        assertEquals(gallery.id, gallery.pages.first().id)
        assertEquals(SessionMedia.filtered(all, SessionMedia.Filter.media).map { SessionMedia.zoomSourceID(it) }, gallery.pages.map { it.id })
        val audio = gallery.pages.first()
        assertEquals(AgentFileReference.Kind.Audio, audio.file?.reference?.kind)
        assertEquals(dir, audio.file?.directory)
        assertTrue(gallery.pages[1].isVideo)
        assertEquals("hero.png", gallery.pages[2].label)
        assertTrue(gallery.pages[2].original!!.contentEquals(byteArrayOf(1, 2)))
        assertNull(SessionMedia.gallery(all, all.first { it.id == "file:/project/docs/brief.pdf" }, server, dir))
        assertNull(SessionMedia.gallery(all, all.first { it.isLink }, server, dir))
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun aMediaCardOpensOnTheThumbnailItsTileShows() {
        val stream = java.io.ByteArrayOutputStream()
        android.graphics.Bitmap.createBitmap(3200, 1800, android.graphics.Bitmap.Config.ARGB_8888)
            .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, stream)
        val data = stream.toByteArray()
        withDependencies({ this[DecodedImageCache] = DecodedImageCache() }) {
            val shown = CachedImage.thumbnail("att", data)
            val all = SessionMedia.collect(listOf(OpenCodeTranscriptItem.UserImages("msg_1-images", listOf(OpenCodeImageAttachment("att", data)))), dir)
            val page = SessionMedia.gallery(all, all.single(), server, dir)!!.pages.single()
            assertTrue(page.image === shown)
            assertTrue(page.original === data)
            assertEquals(ai.opencode.feature.media.AgentImageSize(3200.0, 1800.0), page.placeholderSize)
        }
    }

    @Test fun replyFileCardsShowOnlyOnceTheirCheckFindsThem() {
        val items = listOf(OpenCodeTranscriptItem.AssistantMarkdown("msg_1-text", "`docs/missing.pdf`\n\n`docs/found.pdf`\n\n`moved.pdf`"))
        assertEquals(
            listOf("docs/missing.pdf", "docs/found.pdf", "moved.pdf"),
            SessionMedia.replyFiles(items).map { it.path },
        )
        val media = SessionMedia.collect(items, dir) { ref ->
            when (ref.path) {
                "docs/missing.pdf" -> null
                "moved.pdf" -> ref.copy(path = "archive/moved.pdf")
                else -> ref
            }
        }
        assertEquals(listOf("file:/project/docs/found.pdf", "file:/project/archive/moved.pdf"), ids(media))
        assertEquals(AgentFileReference("archive/moved.pdf"), (media[1].content as Content.File).reference)
    }

    @Test fun uploadedFilesKeyByTheirBlobAndOpenFromTheServersCopy() {
        val movie = OpenCodeTranscriptFile("clip", "clip.mov", "video/quicktime", mediaHash = hash)
        val items = listOf(
            OpenCodeTranscriptItem.UserFiles("msg_1-files", listOf(movie)),
            tool("tool_1", "notes.md", videos = listOf(movie)),
        )
        val media = SessionMedia.collect(items, dir)
        assertEquals(listOf("media:$hash"), ids(media))
        val file = media.single().content as Content.File
        assertEquals(Origin.user, media.single().origin)
        assertEquals("clip.mov", file.name)
        assertEquals(hash, file.reference.media?.hash)
        assertEquals(file.reference.zoomSourceID, SessionMedia.zoomSourceID(media.single()))
    }

    @Test fun undoneTurnsAndUnconfirmedPromptsStayOut() = sessionTest { h ->
        val items = listOf(
            OpenCodeTranscriptItem.UserText("msg_1", "Kept https://example.com/kept"),
            OpenCodeTranscriptItem.UserImages("msg_1-images", listOf(OpenCodeImageAttachment("kept", byteArrayOf(1)))),
            OpenCodeTranscriptItem.UserText("msg_2", "Undone https://example.com/undone"),
            OpenCodeTranscriptItem.UserFiles("msg_2-files", listOf(OpenCodeTranscriptFile("undone", "secret.pdf", "application/pdf", "/project/secret.pdf"))),
            OpenCodeTranscriptItem.AssistantMarkdown("msg_3-text", "`undone/reply.pdf`"),
        )
        val reverted = h.state { State.session(server, session(revert = "msg_2"), cachedItems = items) }
        assertEquals(listOf("image:kept", "link:https://example.com/kept"), ids(SessionMedia.collect(reverted.sessionMediaItems, dir)))

        val pending = h.state {
            State.session(server, session(), cachedItems = items.take(2) + OpenCodeTranscriptItem.UserText("msg_local", "https://example.com/pending"))
                .copy(optimisticPromptIDs = setOf("msg_local"))
        }
        assertEquals(listOf("image:kept", "link:https://example.com/kept"), ids(SessionMedia.collect(pending.sessionMediaItems, dir)))
    }

    @Test fun pageOpensOnMediaFiltersAndCloses() = sessionTest { h ->
        val store = h.store(h.state { State.session(server, session()) })
        // The window scan's response is skipped: this covers the page's filter transitions.
        store.exhaustive = false
        store.send(Action.SessionMediaFilterPicked(Filter.links))
        store.send(Action.SessionMediaTapped)
        assertEquals(Filter.media, store.state.sessionMediaFilter)
        store.send(Action.SessionMediaFilterPicked(Filter.links))
        assertEquals(Filter.links, store.state.sessionMediaFilter)
        store.send(Action.SessionMediaFilterPicked(Filter.links))
        assertEquals(Filter.links, store.state.sessionMediaFilter)
        store.send(Action.SessionMediaFilterPicked(Filter.files))
        assertEquals(Filter.files, store.state.sessionMediaFilter)
        store.send(Action.SessionMediaDismissed)
        assertNull(store.state.sessionMediaFilter)
        store.send(Action.SessionMediaTapped)
        assertEquals(Filter.media, store.state.sessionMediaFilter)
        store.finish()
    }

    /** An OpenCode ID minted at [at] (`<prefix>_` + 12 hex of `ms × 4096` + 14 characters). */
    private fun minted(prefix: String, at: Instant, counter: Int = 0) =
        prefix + "_" + "%012x".format(((at.toEpochMilli() * 0x1000) + counter) and 0xFFFF_FFFF_FFFFL) + "Abcdefghijklmn"

    @Test fun mediaRunsByMonthNewestFirstWithItsLabels() {
        val zone = java.time.ZoneId.of("UTC")
        val now = Instant.parse("2026-11-17T12:00:00Z")
        val september = minted("msg", Instant.parse("2025-09-03T10:00:00Z"))
        val october = minted("msg", Instant.parse("2026-10-20T10:00:00Z"))
        val november = minted("msg", Instant.parse("2026-11-02T10:00:00Z"))
        val items = listOf(
            OpenCodeTranscriptItem.UserImages("$september-images", listOf(OpenCodeImageAttachment("old", byteArrayOf(1)))),
            OpenCodeTranscriptItem.UserImages("$october-images", listOf(OpenCodeImageAttachment("a", byteArrayOf(1)), OpenCodeImageAttachment("b", byteArrayOf(2)))),
            // The app's own prompt ID carries no time: it takes the October row's.
            OpenCodeTranscriptItem.UserImages("msg_local-images", listOf(OpenCodeImageAttachment("local", byteArrayOf(3)))),
            OpenCodeTranscriptItem.AssistantMarkdown("$november-text", "`media/clip.mp4`"),
        )
        val media = SessionMedia.filtered(SessionMedia.collect(items, dir, now), Filter.media)
        assertEquals(Instant.parse("2026-10-20T10:00:00Z"), media.first { it.id == "image:local" }.date)
        val months = SessionMedia.months(media, now, zone, java.util.Locale.US)
        assertEquals(listOf("November", "October", "September 2025"), months.map { it.label })
        assertEquals(listOf(listOf("file:/project/media/clip.mp4"), listOf("image:local", "image:a", "image:b"), listOf("image:old")), months.map { ids(it.items) })
        // No times at all: one run, no heading.
        val untimed = SessionMedia.months(SessionMedia.collect(listOf(items[2]), dir, now), now, zone, java.util.Locale.US)
        assertEquals(listOf(SessionMedia.Month(null, untimed.single().items)), untimed)
        assertEquals("novembre", SessionMedia.monthLabel(java.time.YearMonth.of(2026, 11), now, zone, java.util.Locale.FRENCH).lowercase())
    }

    @Test fun tileLengthsAndWhichFilesATileMayRead() {
        assertEquals("0:42", SessionMedia.durationText(42_000))
        assertEquals("12:05", SessionMedia.durationText(725_400))
        assertEquals("1:02:09", SessionMedia.durationText(3_729_000))
        assertTrue(ai.opencode.feature.media.MediaPosterClient.reads(AgentFileReference("media/clip.mp4"), dir))
        assertTrue(ai.opencode.feature.media.MediaPosterClient.reads(AgentFileReference("/project/media/memo.m4a"), dir))
        // Outside the session's folder a file is read only once tapped; images and documents have no poster.
        assertFalse(ai.opencode.feature.media.MediaPosterClient.reads(AgentFileReference("/elsewhere/clip.mp4"), dir))
        assertFalse(ai.opencode.feature.media.MediaPosterClient.reads(AgentFileReference("media/shot.png"), dir))
        assertFalse(ai.opencode.feature.media.MediaPosterClient.reads(AgentFileReference("docs/brief.pdf"), dir))
        val upload = OpenCodeTranscriptFile("clip", "clip.mov", "video/quicktime", mediaHash = hash).mediaViewerReference!!
        assertTrue(ai.opencode.feature.media.MediaPosterClient.reads(upload, null))
    }

    @Test fun anImageFileTileShowsTheFileTheViewerOpensNotAnOlderReadOfIt() {
        // The agent read shots/exit.png, wrote it again, and read it again: one tile, at its first read.
        val items = listOf(
            tool("tool_1", "shots/exit.png", images = listOf(OpenCodeImageAttachment("read-1", byteArrayOf(1)))),
            tool("tool_2", "shots/other.png", images = listOf(OpenCodeImageAttachment("read-other", byteArrayOf(2)))),
            tool("tool_3", "shots/exit.png", images = listOf(OpenCodeImageAttachment("read-2", byteArrayOf(3)))),
        )
        val media = SessionMedia.collect(items, dir)
        val exit = media.single { it.id == "file:/project/shots/exit.png" }
        assertEquals("read-1", (exit.content as Content.File).thumbnail?.id)
        // The viewer opens the file as it is now.
        val page = SessionMedia.gallery(media, exit, server, dir)!!.pages.single { it.id == SessionMedia.zoomSourceID(exit) }
        assertNull(page.original)
        assertNull(page.image)
        assertEquals("shots/exit.png", page.file?.reference?.path)
        // The tile reads the same file.
        val key = SessionMedia.imageFileKey(exit.content, server, dir)
        assertEquals(ai.opencode.feature.media.AgentImageKey(server.persistenceID, "/project/shots/exit.png"), key)
        // A tile on screen reads on demand, Data Saver or not.
        assertTrue(SessionMedia.tileImageRequest(okhttp3.Request.Builder().url("http://lab/api/fs/read/exit.png").build()).allowsConstrainedNetworkAccess)
        // Where the file's pixels are shown, a read's never stand in for them.
        assertNull(SessionMedia.tileAttachment(exit.content, showsFile = true))
        assertEquals("read-1", SessionMedia.tileAttachment(exit.content, showsFile = false)?.id)
        // Images held in the transcript have no file to read.
        val held = SessionMedia.collect(listOf(picture("att")), dir).single().content
        assertNull(SessionMedia.imageFileKey(held, server, dir))
        assertEquals("att", SessionMedia.tileAttachment(held, showsFile = true)?.id)
    }

    @Test fun imageFileStatesMapEveryPhaseAndPixelsToANamedState() {
        assertEquals(SessionMedia.ImageFileState.Loaded, SessionMedia.imageFileState(AgentImagePreviews.Phase.Loaded, hasPixels = true))
        assertEquals(SessionMedia.ImageFileState.Loading, SessionMedia.imageFileState(AgentImagePreviews.Phase.Loaded, hasPixels = false))
        assertEquals(SessionMedia.ImageFileState.Loading, SessionMedia.imageFileState(AgentImagePreviews.Phase.Waiting, hasPixels = false))
        assertEquals(SessionMedia.ImageFileState.Loading, SessionMedia.imageFileState(AgentImagePreviews.Phase.Loading, hasPixels = false))
        assertEquals(SessionMedia.ImageFileState.Loading, SessionMedia.imageFileState(null, hasPixels = false))
        assertEquals(SessionMedia.ImageFileState.Missing, SessionMedia.imageFileState(AgentImagePreviews.Phase.Missing, hasPixels = false))
        assertEquals(SessionMedia.ImageFileState.Unavailable, SessionMedia.imageFileState(AgentImagePreviews.Phase.Unavailable, hasPixels = false))
    }

    @Test fun autoLoadFiresOnlyPastTheMarginOnWiderWindows() {
        assertFalse(sessionMediaAutoLoadDue(shownCount = 25, lastVisibleIndex = 24))
        assertTrue(sessionMediaAutoLoadDue(shownCount = 26, lastVisibleIndex = 0))
        assertFalse(sessionMediaAutoLoadDue(shownCount = 75, lastVisibleIndex = 48))
        assertTrue(sessionMediaAutoLoadDue(shownCount = 75, lastVisibleIndex = 49))
        assertTrue(sessionMediaAutoLoadDue(shownCount = 75, lastVisibleIndex = 74))
        assertFalse(sessionMediaAutoLoadDue(shownCount = 125, lastVisibleIndex = 98))
        assertTrue(sessionMediaAutoLoadDue(shownCount = 125, lastVisibleIndex = 99))
        assertFalse(sessionMediaAutoLoadDue(shownCount = 0, lastVisibleIndex = -1))
    }

    @Test fun lastVisibleIndexIgnoresHeadersFooterAndNonItemKeys() {
        val shown = SessionMedia.collect(listOf(media("a"), media("b"), media("c")), dir)
        val ids = shown.map { it.id }
        assertEquals(0, sessionMediaLastVisibleIndex(shown, listOf("month-0-2026", "window-footer", ids[0], 42)))
        assertEquals(1, sessionMediaLastVisibleIndex(shown, listOf(ids[0], ids[1])))
        assertEquals(2, sessionMediaLastVisibleIndex(shown, listOf("month-x", ids[2], ids[0])))
        assertEquals(-1, sessionMediaLastVisibleIndex(shown, listOf("month-0", "window-footer", 7)))
        assertEquals(-1, sessionMediaLastVisibleIndex(emptyList(), listOf("window-footer")))
    }

    private fun prefetchItems(count: Int): List<SessionMedia.Item> = (0 until count).map { index ->
        SessionMedia.Item(
            id = "media:prefetch-$index",
            content = Content.Image(OpenCodeImageAttachment("prefetch-$index", byteArrayOf(1))),
            origin = Origin.agent,
            row = index,
            date = Instant.ofEpochSecond(10_000L - index),
        )
    }

    @Test fun prefetchRangeIsBoundedToVisibleItemsAndMargin() {
        val shown = prefetchItems(75)
        val ids = shown.map { it.id }
        val topKeys = listOf<Any>("month-0-2026", ids[0], ids[11], "window-footer")
        val top = sessionMediaPrefetchRange(shown, topKeys)
        assertEquals("visible plus margin, not the whole window", SessionMediaPrefetchMaximum, top.size)
        assertEquals(ids.take(SessionMediaPrefetchMaximum), top.map { it.id })
        assertFalse(top.any { it.id == ids.last() })

        val wide = prefetchItems(125)
        val wideIds = wide.map { it.id }
        val wideTop = sessionMediaPrefetchRange(wide, wideIds.take(12))
        assertTrue(wideTop.size <= SessionMediaPrefetchMaximum)
        assertEquals(wideIds.take(SessionMediaPrefetchMaximum), wideTop.map { it.id })
        assertFalse("a 125-item window is never prefetched whole", wideTop.any { it.id == wideIds.last() })

        val scrolledKeys = ids.subList(40, 52)
        val scrolled = sessionMediaPrefetchRange(shown, scrolledKeys)
        assertTrue(scrolled.size <= SessionMediaPrefetchMaximum)
        assertNotEquals(top.map { it.id }, scrolled.map { it.id })
        assertTrue(scrolled.map { it.id }.contains(ids[46]))
        assertFalse(scrolled.map { it.id }.contains(ids[0]))
    }

    @Test fun prefetchRangeHandlesShortListsHeadersFootersAndTheHardCap() {
        val short = prefetchItems(3)
        val shortIds = short.map { it.id }
        val keys = listOf<Any>("month-0-2026", "window-footer", 42) + shortIds
        assertEquals(shortIds, sessionMediaPrefetchRange(short, keys).map { it.id })
        assertTrue(sessionMediaPrefetchRange(short, listOf("month-0-2026", "window-footer", 42)).isEmpty())
        assertTrue(sessionMediaPrefetchRange(emptyList(), keys).isEmpty())
        assertEquals(shortIds, sessionMediaPrefetchRange(short, listOf(shortIds[1], "month-x")).map { it.id })

        val long = prefetchItems(75)
        val visible = long.map { it.id }.take(40)
        val capped = sessionMediaPrefetchRange(long, visible)
        assertEquals(SessionMediaPrefetchMaximum, capped.size)
        assertTrue(sessionMediaPrefetchRange(long, visible, maximum = 5).size <= 5)
    }

    @Test fun mediaLayoutDefaultsToTilesAndIsKeptAcrossTabsAndReopening() = sessionTest { h ->
        val store = h.store(h.state { State.session(server, session()) })
        // The window scan's response is skipped: this covers the layout switch.
        store.exhaustive = false
        assertEquals(SessionMedia.Layout.tiles, store.state.sessionMediaLayout)
        // Closed, or on Files or Links, there's no switch to answer.
        store.send(Action.SessionMediaLayoutPicked(SessionMedia.Layout.list))
        assertEquals(SessionMedia.Layout.tiles, store.state.sessionMediaLayout)
        store.send(Action.SessionMediaTapped)
        store.send(Action.SessionMediaLayoutPicked(SessionMedia.Layout.list))
        assertEquals(SessionMedia.Layout.list, store.state.sessionMediaLayout)
        store.send(Action.SessionMediaLayoutPicked(SessionMedia.Layout.list))
        assertEquals(SessionMedia.Layout.list, store.state.sessionMediaLayout)
        store.send(Action.SessionMediaFilterPicked(Filter.files))
        store.send(Action.SessionMediaLayoutPicked(SessionMedia.Layout.tiles))
        assertEquals(SessionMedia.Layout.list, store.state.sessionMediaLayout)
        store.send(Action.SessionMediaFilterPicked(Filter.media))
        store.send(Action.SessionMediaDismissed)
        store.send(Action.SessionMediaTapped)
        assertEquals(SessionMedia.Layout.list, store.state.sessionMediaLayout)
        store.send(Action.SessionMediaLayoutPicked(SessionMedia.Layout.tiles))
        assertEquals(SessionMedia.Layout.tiles, store.state.sessionMediaLayout)
        store.finish()
    }

    @Test fun bothLayoutsShowTheSameMediaInTheSameOrder() {
        val now = Instant.parse("2026-11-17T12:00:00Z")
        val items = listOf(
            OpenCodeTranscriptItem.UserImages("${minted("msg", Instant.parse("2026-10-02T10:00:00Z"))}-images", listOf(OpenCodeImageAttachment("a", byteArrayOf(1)))),
            OpenCodeTranscriptItem.AssistantMarkdown("${minted("msg", Instant.parse("2026-11-03T10:00:00Z"))}-text", "`media/clip.mp4`\n\n`media/memo.m4a`\n\n`docs/brief.pdf`"),
        )
        val media = SessionMedia.filtered(SessionMedia.collect(items, dir, now), Filter.media)
        val months = SessionMedia.months(media, now, java.time.ZoneId.of("UTC"), java.util.Locale.US)
        assertEquals(ids(media), months.flatMap { ids(it.items) })
        assertEquals(listOf("file:/project/media/clip.mp4", "file:/project/media/memo.m4a", "image:a"), ids(media))
    }

    // Load Earlier Messages

    private fun texts(prefix: String, count: Int) = (0 until count).map { OpenCodeTranscriptItem.UserText("$prefix-$it", "Message $it") }
    private fun picture(id: String) = OpenCodeTranscriptItem.UserImages("$id-images", listOf(OpenCodeImageAttachment(id, byteArrayOf(1))))

    /** 120 loaded rows: more than the transcript's window, so a window-only tap would read nothing. */
    private fun SessionTestSupport.Harness.loadedStore(
        page: suspend (cursor: String?) -> ai.opencode.server.model.OpenCodeTranscriptPage,
        requests: SessionTestSupport.LockIsolated<Int>,
    ) = store(makeState(session = session(), cachedItems = texts("loaded", 120))) {
        this[ai.opencode.server.OpenCodeClient] = this[ai.opencode.server.OpenCodeClient].copy(
            historyPage = { _, _, cursor -> requests.increment(); page(cursor) },
        )
    }.also { it.exhaustive = false }

    @Test fun loadEarlierAlwaysReadsAnOlderPageAndTakesOneTapAtATime() = sessionTest { h ->
        val requests = SessionTestSupport.LockIsolated(0)
        // A whole fresh window: opening Media reads no history, so the earlier-history counts stay exact.
        h.seedWindow(session(), server = SessionTestSupport.testServer)
        val gate = SessionFeatureTestsDictation.Gate()
        val store = h.loadedStore({ cursor ->
            gate.await()
            ai.opencode.server.model.OpenCodeTranscriptPage(listOf(picture("older")) + texts("loaded", 120), next = "c1".takeIf { cursor == null })
        }, requests)
        assertTrue(store.state.visibleLimit < store.state.items.size)
        store.send(Action.SessionMediaTapped)
        store.send(Action.SessionMediaLoadEarlierTapped)
        // Loading from the first tap, before the page answers; more taps ask for nothing more.
        assertTrue(store.state.isLoadingEarlier)
        assertEquals(SessionMedia.EarlierSearch(Filter.media, 0, SessionMedia.EARLIER_PAGES_PER_TAP - 1), store.state.sessionMediaEarlier)
        store.send(Action.SessionMediaLoadEarlierTapped)
        store.send(Action.SessionMediaLoadEarlierTapped)
        SessionTestSupport.settle()
        assertEquals(1, requests.value)
        gate.open()
        store.receive(Action.EarlierHistoryResponse::class)
        // The page brought a picture: done after one page.
        assertFalse(store.state.isLoadingEarlier)
        assertNull(store.state.sessionMediaEarlier)
        assertFalse(store.state.sessionMediaNothingNew)
        assertEquals(1, SessionMedia.count(store.state, Filter.media))
        store.finish()
        assertEquals(1, requests.value)
    }

    @Test fun sparsePagesAreReadAtMostThreePerTapThenSaySo() = sessionTest { h ->
        val requests = SessionTestSupport.LockIsolated(0)
        // A whole fresh window: opening Media reads no history, so the earlier-history counts stay exact.
        h.seedWindow(session(), server = SessionTestSupport.testServer)
        val store = h.loadedStore({ cursor ->
            val n = requests.value
            // Every older page is plain text, and there is always more.
            val rows = if (cursor == null) texts("page$n", 80) + texts("loaded", 120) else texts("page$n", 80)
            ai.opencode.server.model.OpenCodeTranscriptPage(rows, next = "c$n")
        }, requests)
        store.send(Action.SessionMediaTapped)
        store.send(Action.SessionMediaLoadEarlierTapped)
        repeat(SessionMedia.EARLIER_PAGES_PER_TAP) { store.receive(Action.EarlierHistoryResponse::class) }
        SessionTestSupport.settle()
        assertEquals(3, requests.value)
        assertFalse(store.state.isLoadingEarlier)
        assertNull(store.state.sessionMediaEarlier)
        assertTrue(store.state.sessionMediaNothingNew)
        // The next tap reads the next three, never more.
        store.send(Action.SessionMediaLoadEarlierTapped)
        assertFalse(store.state.sessionMediaNothingNew)
        repeat(SessionMedia.EARLIER_PAGES_PER_TAP) { store.receive(Action.EarlierHistoryResponse::class) }
        SessionTestSupport.settle()
        assertEquals(6, requests.value)
        assertTrue(store.state.sessionMediaNothingNew)
        // Another tab starts over.
        store.send(Action.SessionMediaFilterPicked(Filter.links))
        assertFalse(store.state.sessionMediaNothingNew)
        store.finish()
    }

    @Test fun theStartOfHistoryEndsTheSearchAndHidesTheButton() = sessionTest { h ->
        val requests = SessionTestSupport.LockIsolated(0)
        // A whole fresh window: opening Media reads no history, so the earlier-history counts stay exact.
        h.seedWindow(session(), server = SessionTestSupport.testServer)
        val store = h.loadedStore({ ai.opencode.server.model.OpenCodeTranscriptPage(texts("first", 10) + texts("loaded", 120), next = null) }, requests)
        store.send(Action.SessionMediaTapped)
        store.send(Action.SessionMediaLoadEarlierTapped)
        store.receive(Action.EarlierHistoryResponse::class)
        SessionTestSupport.settle()
        assertEquals(1, requests.value)
        assertEquals(State.EarlierHistory.Exhausted, store.state.earlierHistory)
        assertFalse(store.state.sessionMediaNothingNew)
        assertNull(store.state.sessionMediaEarlier)
        // Exhausted: Session Media's button is gone, and a stray tap reads nothing.
        assertFalse(store.state.hasEarlierItems && store.state.earlierHistory != State.EarlierHistory.Exhausted)
        store.send(Action.SessionMediaLoadEarlierTapped)
        SessionTestSupport.settle()
        assertEquals(1, requests.value)
        store.finish()
    }

    @Test fun aFailedPageStopsAndTheNextTapRetries() = sessionTest { h ->
        val requests = SessionTestSupport.LockIsolated(0)
        // A whole fresh window: opening Media reads no history, so the earlier-history counts stay exact.
        h.seedWindow(session(), server = SessionTestSupport.testServer)
        val error = ai.opencode.server.OpenCodeClientError(message = "The server returned HTTP 503.", statusCode = 503)
        val store = h.loadedStore({ cursor ->
            if (requests.value == 1) throw error
            ai.opencode.server.model.OpenCodeTranscriptPage(listOf(picture("older")) + texts("loaded", 120), next = "c1".takeIf { cursor == null })
        }, requests)
        store.send(Action.SessionMediaTapped)
        store.send(Action.SessionMediaLoadEarlierTapped)
        store.receive(Action.EarlierHistoryResponse::class)
        SessionTestSupport.settle()
        assertEquals(1, requests.value)
        assertEquals(error.message, store.state.earlierHistoryError)
        assertNull(store.state.sessionMediaEarlier)
        assertFalse(store.state.sessionMediaNothingNew)
        store.send(Action.SessionMediaLoadEarlierTapped)
        assertTrue(store.state.isLoadingEarlier)
        store.receive(Action.EarlierHistoryResponse::class)
        SessionTestSupport.settle()
        assertEquals(2, requests.value)
        assertNull(store.state.earlierHistoryError)
        assertEquals(1, SessionMedia.count(store.state, Filter.media))
        store.finish()
    }

    @Test fun aDraftHasNoSessionMedia() = sessionTest { h ->
        val store = h.store(h.state { State.draft(server, draftProject = null, projects = emptyList()) })
        store.send(Action.SessionMediaTapped)
        assertNull(store.state.sessionMediaFilter)
        store.finish()
    }

    // Media Window

    private fun windowKey(server: String = "server-a", session: String = "ses_media") = "$server|$session"

    private fun windowImage(id: String, at: Long? = null, needsCheck: Boolean = false) = SessionMedia.Item(
        id = id,
        content = Content.Image(OpenCodeImageAttachment(id, byteArrayOf(1, 2, 3), mediaHash = hash, name = "$id.png", mime = "image/png")),
        origin = Origin.agent,
        date = at?.let(Instant::ofEpochMilli),
        needsCheck = needsCheck,
    )

    private fun windowFile(id: String, path: String = "media/clip.mp4", at: Long? = null, needsCheck: Boolean = false) = SessionMedia.Item(
        id = id,
        content = Content.File(
            AgentFileReference(path), path.substringAfterLast('/'), "video/mp4",
            OpenCodeImageAttachment("thumb-$id", byteArrayOf(9), mediaHash = hash),
        ),
        origin = Origin.agent,
        date = at?.let(Instant::ofEpochMilli),
        needsCheck = needsCheck,
    )

    private fun windowRef(id: String, sessionID: String = "ses_media", directory: String? = dir) = SessionMediaRef(
        id = id,
        origin = Origin.agent,
        image = OpenCodeImageAttachment(id, mediaHash = hash, name = "$id.png", mime = "image/png"),
        sessionID = sessionID,
        directory = directory,
    )

    private fun windowSource(
        sessionID: String = "ses_media",
        directory: String? = dir,
        updatedAtMillis: Long = 1_000,
        revertMessageID: String? = null,
    ) = SessionMediaSource(sessionID, directory, updatedAtMillis, revertMessageID)

    private fun windowSnapshot(vararg ids: String) = SessionMediaSnapshot(
        items = ids.map(::windowRef),
        lastAccessedMillis = 1_000,
        version = SessionMediaSnapshot.formatVersion,
        source = windowSource(updatedAtMillis = 0),
    )

    private fun legacyWindowJSON(key: String = windowKey()): String = """
        {
          "entries": {
            "$key": {
              "items": [
                {"id":"img","origin":"agent","image":{"id":"img","mediaHash":"$hash","name":"img.png","mime":"image/png"}}
              ],
              "updatedAtMillis": 5000,
              "newestMessageID": "msg_1",
              "exhausted": true,
              "lastAccessedMillis": 1000
            }
          },
          "order": ["$key"]
        }
    """.trimIndent()

    @Test fun aTwentyFiveItemWindowRoundTripsThroughStorageWithItsIdsAndOrder() = sessionTest { h ->
        val items = (0 until 25).map { index ->
            if (index % 2 == 0) windowImage("img-$index", at = 1_000L + index) else windowFile("file-$index", at = 1_000L + index)
        }
        val snapshot = snapshotOf(
            items,
            source = windowSource(updatedAtMillis = 5_000),
            newestMessageID = "msg_9",
            nextCursor = "cursor-24",
            exhausted = false,
            familySignature = "family-signature",
            oldestReadMillis = 4_000L,
        )
        h.state { shared(SharedKeys.sessionMediaWindows).set(SessionMediaWindows().setting(snapshot, windowKey(), nowMillis = 6_000)) }
        assertTrue(h.sharedStore.contains(SharedKeys.sessionMediaWindows))
        // A cold launch decodes the saved JSON.
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
        val saved = h.state { shared(SharedKeys.sessionMediaWindows).value }
        val read = json.decodeFromString(SessionMediaWindows.serializer(), json.encodeToString(SessionMediaWindows.serializer(), saved))
        assertEquals(listOf(windowKey()), read.order)
        val window = read[windowKey()]!!
        assertEquals(items.map { it.id }, window.items.map { it.id })
        assertEquals(5_000L, window.updatedAtMillis)
        assertEquals("msg_9", window.newestMessageID)
        assertFalse(window.exhausted)
        assertEquals("cursor-24", window.nextCursor)
        assertFalse(window.failed)
        assertEquals("family-signature", window.familySignature)
        assertEquals(4_000L, window.oldestReadMillis)
        assertEquals(6_000L, window.lastAccessedMillis)
        assertEquals(SessionMediaSnapshot.formatVersion, window.version)
        assertEquals(windowSource(updatedAtMillis = 5_000), window.source)
    }

    @Test fun aSessionExposesItsMediaSource() {
        val reverted = SessionMediaSource("ses_media", dir, 100_000, "msg_2", projectID = "prj")
        assertEquals(reverted, session(revert = "msg_2").toMediaSource())
        assertEquals(SessionMediaSource("ses_media", dir, 100_000, projectID = "prj"), session().toMediaSource())
    }

    @Test fun aSourceSnapshotKeepsSessionDirectoryAndRevertMetadataThroughStorage() {
        val source = SessionMediaSource("ses_child", "/other", updatedAtMillis = 7_000, revertMessageID = "msg_4", projectID = "project")
        val snapshot = snapshotOf(
            listOf(windowImage("one", at = 2_000), windowFile("two", at = 1_000)),
            source = source,
            newestMessageID = "msg_9",
            exhausted = true,
        )
        assertEquals(SessionMediaSnapshot.formatVersion, snapshot.version)
        assertEquals(source, snapshot.source)
        assertEquals(7_000L, snapshot.updatedAtMillis)
        assertTrue(snapshot.isSourceAware)
        assertTrue(snapshot.items.all { it.sessionID == "ses_child" && it.directory == "/other" })
        val windows = SessionMediaWindows().setting(snapshot, windowKey("server-a", "ses_child"), nowMillis = 8_000)
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
        val read = json.decodeFromString(SessionMediaWindows.serializer(), json.encodeToString(SessionMediaWindows.serializer(), windows))
        val restored = read.matching(windowKey("server-a", "ses_child"), 8_001)
        assertEquals(snapshot.version, restored?.version)
        assertEquals(source, restored?.source)
        assertTrue(restored!!.items.all { it.sessionID == "ses_child" && it.directory == "/other" })
    }

    @Test fun aLegacyWindowDecodesSafelyButIsNotServed() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
        val windows = json.decodeFromString(SessionMediaWindows.serializer(), legacyWindowJSON())
        assertEquals(listOf(windowKey()), windows.order)
        assertEquals(SessionMediaSnapshot.legacyVersion, windows[windowKey()]?.version)
        assertNull(windows[windowKey()]?.source)
        assertNull(windows.matching(windowKey(), 2_000))
        val upgraded = windows.setting(
            snapshotOf(listOf(windowImage("fresh")), source = windowSource(updatedAtMillis = 6_000)),
            windowKey(),
            nowMillis = 6_000,
        )
        assertNotNull(upgraded.matching(windowKey(), 6_001))
        assertEquals(SessionMediaSnapshot.formatVersion, upgraded[windowKey()]?.version)
    }

    @Test fun aSourceBufferKeepsMoreThanTwentyFiveItemsForLoadMore() {
        val ids = (0 until 26).map { "img-$it" }
        val window = SessionMediaWindows().setting(windowSnapshot(*ids.toTypedArray()), windowKey(), nowMillis = 1_000)[windowKey()]!!
        assertEquals(26, window.items.size)
        assertEquals("img-0", window.items.first().id)
        assertEquals("img-25", window.items.last().id)
        val items = (0 until 30).map { windowImage("buffered-$it", at = it.toLong()) }
        assertEquals(30, snapshotOf(items, source = windowSource()).items.size)
    }

    @Test fun theSameSessionIDOnTwoServersKeepsTwoWindows() {
        val windows = SessionMediaWindows()
            .setting(windowSnapshot("a"), windowKey("server-a", "ses_1"), 1_000)
            .setting(windowSnapshot("b"), windowKey("server-b", "ses_1"), 1_000)
        assertEquals(listOf("server-a|ses_1", "server-b|ses_1"), windows.order)
        assertEquals(listOf("a"), windows[windowKey("server-a", "ses_1")]!!.items.map { it.id })
        assertEquals(listOf("b"), windows[windowKey("server-b", "ses_1")]!!.items.map { it.id })
        assertNotNull(windows.matching(windowKey("server-a", "ses_1"), 1_000))
        assertNull(windows.matching(windowKey("server-c", "ses_1"), 1_000))
    }

    @Test fun aWindowPastItsTtlIsNotServedAndIsPruned() {
        val now = 1_000_000L
        val windows = SessionMediaWindows().setting(windowSnapshot("old"), windowKey(), now)
        assertNotNull(windows.matching(windowKey(), now + SessionMediaWindows.maximumAgeMillis - 1))
        assertNull(windows.matching(windowKey(), now + SessionMediaWindows.maximumAgeMillis))
        val next = windows.setting(windowSnapshot("new"), windowKey("server-b"), now + SessionMediaWindows.maximumAgeMillis)
        assertNull(next[windowKey()])
        assertEquals(listOf(windowKey("server-b")), next.order)
    }

    @Test fun theLeastRecentlyUsedWindowIsEvictedPastMaximumSessions() {
        assertEquals(2048, SessionMediaWindows.maximumSessions)
        val max = SessionMediaWindows.maximumSessions
        var windows = SessionMediaWindows()
        for (index in 0 until max) windows = windows.setting(windowSnapshot("s$index"), "server|ses_$index", 1_000)
        windows = windows.setting(windowSnapshot("s0"), "server|ses_0", 1_001)
        windows = windows.setting(windowSnapshot("s$max"), "server|ses_$max", 1_002)
        assertEquals(max, windows.entries.size)
        assertNotNull(windows["server|ses_0"])
        assertNull(windows["server|ses_1"])
        assertEquals("server|ses_$max", windows.order.last())
        assertEquals("server|ses_2", windows.order.first())
    }

    @Test fun aSnapshotRebuildsItemsOldestFirstRowsAndKeepsNeedsCheck() {
        val items = listOf(
            windowFile("newest", path = "media/b.mp4", at = 3_000, needsCheck = true),
            windowImage("middle", at = 2_000),
            windowFile("oldest", path = "media/a.m4a", at = 1_000),
        )
        val rebuilt = snapshotOf(items, source = windowSource(updatedAtMillis = 4_000)).toItems()
        assertEquals(listOf("newest", "middle", "oldest"), rebuilt.map { it.id })
        assertEquals(listOf(2, 1, 0), rebuilt.map { it.row })
        assertEquals(listOf(Instant.ofEpochMilli(3_000), Instant.ofEpochMilli(2_000), Instant.ofEpochMilli(1_000)), rebuilt.map { it.date })
        assertTrue(rebuilt[0].needsCheck)
        assertFalse(rebuilt[1].needsCheck)
        // Pixels are never persisted: the image and the thumbnail come back empty.
        assertTrue((rebuilt[1].content as Content.Image).attachment.data.isEmpty())
        assertTrue((rebuilt[0].content as Content.File).thumbnail!!.data.isEmpty())
    }

    @Test fun aWindowKeepsOnlyWhatCanBeRebuiltWithoutPixels() {
        val items = listOf(
            SessionMedia.Item("link", Content.Link("https://example.com", null), Origin.user),
            SessionMedia.Item("paste", Content.PastedText("a\nb", ai.opencode.server.model.PastedTextSummary("a\nb")), Origin.user),
            SessionMedia.Item("inline", Content.Image(OpenCodeImageAttachment("inline", byteArrayOf(1))), Origin.user),
            windowImage("hashed"),
        )
        val snapshot = snapshotOf(items, source = windowSource(updatedAtMillis = 1_000))
        assertEquals(listOf("hashed"), snapshot.items.map { it.id })
        assertEquals(listOf("hashed"), snapshot.toItems().map { it.id })
    }

    @Test fun windowItemsKeepTheirSourceSessionAndDirectoryAndLegacyFallsBack() {
        val rootItem = listOf(windowRef("root", sessionID = "ses_root", directory = "/root")).toItems().single()
        val childItem = listOf(windowRef("child", sessionID = "ses_child", directory = "/child")).toItems().single()
        val legacyItem = listOf(
            SessionMediaRef(
                id = "legacy",
                origin = Origin.agent,
                image = OpenCodeImageAttachment("legacy", mediaHash = hash),
            ),
        ).toItems().single()
        assertEquals("ses_root", rootItem.sessionID)
        assertEquals("/root", rootItem.directory)
        assertEquals("/root", rootItem.directoryOr(dir))
        assertEquals("ses_child", childItem.sessionID)
        assertEquals("/child", childItem.directory)
        assertEquals("/child", childItem.directoryOr(dir))
        assertNull(legacyItem.sessionID)
        assertNull(legacyItem.directory)
        assertEquals(dir, legacyItem.directoryOr(dir))
    }

    @Test fun galleryAndImageKeysResolveEachItemsOwnDirectory() {
        fun fileRef(id: String, path: String, mime: String, sessionID: String, directory: String) = SessionMediaRef(
            id = id,
            origin = Origin.agent,
            file = AgentFileReference(path),
            name = path.substringAfterLast('/'),
            mime = mime,
            sessionID = sessionID,
            directory = directory,
        )
        val rootVideo = fileRef("file:/root/media/root.mp4", "media/root.mp4", "video/mp4", "ses_root", "/root")
        val childVideo = fileRef("file:/child/media/child.mp4", "media/child.mp4", "video/mp4", "ses_child", "/child")
        val childImageFile = SessionMediaRef(
            id = "file:/child/shots/exit.png",
            origin = Origin.agent,
            file = AgentFileReference("shots/exit.png"),
            name = "exit.png",
            mime = "image/png",
            sessionID = "ses_child",
            directory = "/child",
        )
        val legacyImageFile = SessionMediaRef(
            id = "file:/project/shots/legacy.png",
            origin = Origin.agent,
            file = AgentFileReference("shots/legacy.png"),
            name = "legacy.png",
            mime = "image/png",
        )
        val items = listOf(rootVideo, childVideo, childImageFile, legacyImageFile).toItems()
        val opening = items.first { it.id == "file:/root/media/root.mp4" }
        val gallery = SessionMedia.gallery(items, opening, server, dir)!!
        val pages = gallery.pages.associateBy { it.id }
        assertEquals("/root", pages.getValue("file:media/root.mp4").file?.directory)
        assertEquals("/child", pages.getValue("file:media/child.mp4").file?.directory)
        val childFile = items.first { it.id == "file:/child/shots/exit.png" }
        assertEquals(AgentImageKey(server.persistenceID, "/child/shots/exit.png"), SessionMedia.imageFileKey(childFile, server, dir))
        val legacyFile = items.first { it.id == "file:/project/shots/legacy.png" }
        assertEquals(AgentImageKey(server.persistenceID, "/project/shots/legacy.png"), SessionMedia.imageFileKey(legacyFile, server, dir))
    }

    @Test fun fileChecksAreGroupedByEachItemsDirectory() {
        val rootReply = AgentFileReference("docs/root.pdf")
        val childCard = SessionMedia.Item(
            id = "child-card",
            content = Content.File(AgentFileReference("secret/child.pdf"), "child.pdf", "application/pdf"),
            origin = Origin.agent,
            needsCheck = true,
            sessionID = "ses_child",
            directory = "/child",
        )
        val legacyCard = SessionMedia.Item(
            id = "legacy-card",
            content = Content.File(AgentFileReference("docs/legacy.pdf"), "legacy.pdf", "application/pdf"),
            origin = Origin.agent,
            needsCheck = true,
        )
        val unchecked = SessionMedia.Item(
            id = "child-no-check",
            content = Content.File(AgentFileReference("secret/no.pdf"), "no.pdf", "application/pdf"),
            origin = Origin.agent,
            needsCheck = false,
            sessionID = "ses_child",
            directory = "/child",
        )
        val groups = sessionMediaCheckGroups(
            rootDirectory = dir,
            replyFiles = listOf(rootReply),
            windowItems = listOf(childCard, legacyCard, unchecked),
            fallbackDirectory = dir,
        )
        assertEquals(listOf("docs/root.pdf", "docs/legacy.pdf"), groups[dir]?.map { it.path })
        assertEquals(listOf("secret/child.pdf"), groups["/child"]?.map { it.path })
        assertEquals(2, groups.size)
    }

    @Test fun filesInTemporaryFoldersAreMarkedForChecking() {
        fun ref(id: String, path: String, directory: String? = dir, needsCheck: Boolean = false) = SessionMediaRef(
            id = id,
            origin = Origin.agent,
            file = AgentFileReference(path),
            name = path.substringAfterLast('/'),
            mime = "image/png",
            needsCheck = needsCheck,
            sessionID = "ses_media",
            directory = directory,
        )
        val marked = listOf(
            ref("tmp-root", "/tmp/x.png"),
            ref("tmp-nested", "/tmp/opencode/glb-review/smooth_00002/front.png"),
            ref("cache-tmp", "/home/u/.cache/tmp/opencode/y.png"),
            ref("project-tmp", "tmp/z.png"),
            ref("upper-tmp", "/project/TMP/z.png"),
            ref("no-directory", "/tmp/x.png", directory = null),
        ).toItems()
        assertTrue(marked.all { it.needsCheck })
        val unchecked = listOf(
            ref("renders", "/project/renders/a.png"),
            ref("tmpfile", "/project/tmpfile.png"),
            ref("tmp-name", "/project/renders/tmp.png"),
            ref("relative", "renders/a.png"),
            ref("relative-no-directory", "renders/a.png", directory = null),
        ).toItems()
        assertTrue(unchecked.none { it.needsCheck })
        val prechecked = listOf(ref("reply", "/project/renders/prechecked.png", needsCheck = true)).toItems().single()
        assertTrue(prechecked.needsCheck)
    }

    @Test fun temporaryFileKeepsNeedsCheckThroughPersistence() {
        val ref = SessionMediaRef(
            id = "file:/tmp/x.png",
            origin = Origin.agent,
            file = AgentFileReference("/tmp/x.png"),
            name = "x.png",
            mime = "image/png",
            sessionID = "ses_media",
            directory = dir,
        )
        val item = listOf(ref).toItems().single()
        assertTrue(item.needsCheck)
        val persisted = item.asRef(windowSource())!!
        assertTrue(persisted.needsCheck)
        assertTrue(listOf(persisted).toItems().single().needsCheck)
    }

    @Test fun temporaryFileChecksAreGroupedUnderItsItemsDirectory() {
        val temporary = SessionMedia.Item(
            id = "file:/tmp/x.png",
            content = Content.File(AgentFileReference("/tmp/x.png"), "x.png", "image/png"),
            origin = Origin.agent,
            needsCheck = true,
            sessionID = "ses_child",
            directory = "/child",
        )
        val groups = sessionMediaCheckGroups(
            rootDirectory = dir,
            replyFiles = emptyList(),
            windowItems = listOf(temporary),
            fallbackDirectory = dir,
        )
        assertEquals(listOf("/tmp/x.png"), groups["/child"]?.map { it.path })
        assertEquals(1, groups.size)
    }

    // Media History

    private fun mediaHash(id: String) = "$id#".padEnd(64, '0')

    private fun media(id: String) = OpenCodeTranscriptItem.UserImages("$id-images", listOf(OpenCodeImageAttachment(id, mediaHash = mediaHash(id))))

    private fun mediaAt(id: String, createdAtMillis: Long) = OpenCodeTranscriptItem.UserImages(
        "$id-images",
        listOf(OpenCodeImageAttachment(id, mediaHash = mediaHash(id))),
        createdAt = Instant.ofEpochMilli(createdAtMillis),
    )

    private fun mediaID(id: String) = "media:${mediaHash(id)}"

    /** Pages in order: page 0 is read with no cursor, page 1 with "c1", and so on. */
    private fun paged(vararg pages: List<OpenCodeTranscriptItem>): suspend (OpenCodeServer, String, String?) -> OpenCodeTranscriptPage = { _, _, cursor ->
        val index = cursor?.removePrefix("c")?.toInt() ?: 0
        OpenCodeTranscriptPage(pages[index], next = "c${index + 1}".takeIf { index + 1 < pages.size })
    }

    /** A persisted window of [ids], newest last, as a finished scan would leave it. */
    private fun cached(
        vararg ids: String,
        nextCursor: String? = null,
        exhausted: Boolean = false,
    ): SessionMediaSnapshot {
        val items = SessionMedia.collect(ids.map(::media), dir)
        val source = windowSource(updatedAtMillis = 100)
        return snapshotOf(
            items,
            source = source,
            newestMessageID = ids.lastOrNull()?.plus("-images"),
            nextCursor = nextCursor,
            exhausted = exhausted,
            familySignature = SessionMediaFamily(source).signature,
        )
    }

    private fun history(vararg pages: List<OpenCodeTranscriptItem>) = SessionMediaHistory(paged(*pages))

    private fun rootSource(updatedAtMillis: Long = 100_000) =
        windowSource(sessionID = "ses_media", updatedAtMillis = updatedAtMillis)

    private fun windowsFor(vararg snapshots: Pair<String, SessionMediaSnapshot>): SessionMediaWindows {
        val keyed = LinkedHashMap<String, SessionMediaSnapshot>()
        for ((sessionID, snapshot) in snapshots) keyed[sessionMediaWindowKey(server.persistenceID, sessionID)] = snapshot
        return SessionMediaWindows().storing(keyed, windowNow.toEpochMilli())
    }

    private fun windowsOf(scan: SessionMediaScan): SessionMediaWindows {
        val keyed = LinkedHashMap<String, SessionMediaSnapshot>()
        for ((sessionID, snapshot) in scan.snapshots) keyed[sessionMediaWindowKey(server.persistenceID, sessionID)] = snapshot
        return SessionMediaWindows().storing(keyed, windowNow.toEpochMilli())
    }

    private val windowNow = Instant.EPOCH

    @Test fun aFirstScanReadsTheNewestPagesUntilTwentyFive() = runBlocking {
        val pages = (0 until 5).map { page ->
            (1..10).map { index -> mediaAt("p$page-$index", 10_000L - page * 1_000 - (10 - index) * 10) }
        }
        val scan = history(*pages.toTypedArray()).refresh(server, rootSource(), now = windowNow)
        assertEquals(25, scan.items.size)
        // The source buffer keeps every ref read so Load More never re-reads a page.
        assertEquals(30, scan.snapshot.items.size)
        assertEquals(mediaID("p0-10"), scan.items.first().id)
        assertEquals(mediaID("p2-6"), scan.items.last().id)
        assertEquals(mediaID("p2-1"), scan.snapshot.items.last().id)
        assertEquals("p0-10-images", scan.snapshot.newestMessageID)
        assertEquals("c3", scan.snapshot.nextCursor)
        assertEquals(1, scan.snapshots.size)
        assertTrue(scan.canLoadMore)
        assertFalse(scan.failed)
        assertFalse(scan.snapshot.exhausted)
    }

    @Test fun mediaScatteredAcrossPagesIsFound() = runBlocking {
        val pages = (0 until 6).map { page ->
            texts("p$page", 80) + if (page % 2 == 0) (1..3).map { media("s$page-$it") } else emptyList()
        }
        val scan = history(*pages.toTypedArray()).refresh(server, rootSource(), now = windowNow)
        assertEquals((0..4 step 2).flatMap { page -> (3 downTo 1).map { mediaID("s$page-$it") } }, scan.items.map { it.id })
        assertEquals(9, scan.snapshot.items.size)
        assertNull(scan.snapshot.nextCursor)
        assertTrue(scan.snapshot.exhausted)
        assertFalse(scan.canLoadMore)
    }

    @Test fun theAnchorCutsTheOverlapAndCachedItemsFillTheWindow() = runBlocking {
        val previous = cached(*Array(16) { "c-${it + 1}" })
        assertEquals("c-16-images", previous.newestMessageID)
        val page = texts("older", 10) + listOf(media("c-16")) + (1..9).map { media("new-$it") }
        val scan = history(page).refresh(server, rootSource(), windowsFor("ses_media" to previous), now = windowNow)
        val expected = (9 downTo 1).map { mediaID("new-$it") } + (16 downTo 1).map { mediaID("c-$it") }
        assertEquals(expected, scan.items.map { it.id })
        assertEquals(25, scan.snapshot.items.size)
        assertEquals("new-9-images", scan.snapshot.newestMessageID)
        assertEquals(16, previous.items.size)
    }

    @Test fun aMissingAnchorRebuildsTheWindow() = runBlocking {
        val previous = cached(*Array(16) { "c-${it + 1}" })
        val scan = history((1..10).map { media("new-$it") }, texts("gone", 80))
            .refresh(server, rootSource(), windowsFor("ses_media" to previous), now = windowNow)
        assertEquals((10 downTo 1).map { mediaID("new-$it") }, scan.items.map { it.id })
        assertTrue(scan.snapshot.exhausted)
    }

    @Test fun thePageCapLeavesAPartialWindowWithTheButton() = runBlocking {
        val pages = paged(*Array(30) { listOf(media("p$it")) })
        var calls = 0
        val counted: suspend (OpenCodeServer, String, String?) -> OpenCodeTranscriptPage = { s, id, cursor ->
            calls++
            pages(s, id, cursor)
        }
        val scan = SessionMediaHistory(counted).refresh(server, rootSource(), now = windowNow)
        assertEquals(SessionMediaHistory.maximumPagesPerSource, calls)
        assertEquals(SessionMediaHistory.maximumPagesPerSource, scan.items.size)
        assertEquals(8, scan.items.size)
        assertEquals("c8", scan.snapshot.nextCursor)
        assertTrue(scan.canLoadMore)
        assertFalse(scan.failed)
        assertFalse(scan.snapshot.exhausted)
    }

    @Test fun loadMoreWidensToSeventyFiveKeepingTheBufferWithoutReReadingPages() = runBlocking {
        val pages = (0 until 3).map { page ->
            (1..40).map { index -> mediaAt("m$page-$index", 100_000L - page * 10_000 - (40 - index) * 10) }
        }
        val cursors = mutableListOf<String?>()
        val pagesFn = paged(*pages.toTypedArray())
        val scanner = SessionMediaHistory({ s, id, cursor ->
            cursors += cursor
            pagesFn(s, id, cursor)
        })
        val first = scanner.refresh(server, rootSource(), now = windowNow)
        assertEquals(listOf<String?>(null), cursors)
        assertEquals(40, first.snapshot.items.size)
        assertEquals("c1", first.snapshot.nextCursor)
        val more = scanner.loadMore(server, rootSource(), windowsOf(first), shown = first.items, now = windowNow)
        // Only the next older page was requested: the page already buffered is not read again.
        assertEquals(listOf(null, "c1"), cursors)
        assertEquals(75, more.items.size)
        assertEquals(75, more.items.map { it.id }.toSet().size)
        assertEquals(first.items.map { it.id }, more.items.take(25).map { it.id })
        assertEquals(mediaID("m1-6"), more.items.last().id)
        assertEquals(80, more.snapshot.items.size)
        assertEquals("c2", more.snapshot.nextCursor)
        assertTrue(more.canLoadMore)
        assertFalse(more.failed)
        // The next widening reads the remaining page: the window takes all 120 items.
        val tail = scanner.loadMore(server, rootSource(), windowsOf(more), shown = more.items, now = windowNow)
        assertEquals(listOf(null, "c1", "c2"), cursors)
        assertEquals(120, tail.items.size)
        assertEquals(first.items.map { it.id }, tail.items.take(25).map { it.id })
        assertFalse(tail.canLoadMore)
    }

    @Test fun aRepeatedCursorFailsWithoutLooping() = runBlocking {
        var calls = 0
        val looping: suspend (OpenCodeServer, String, String?) -> OpenCodeTranscriptPage = { _, _, cursor ->
            calls++
            OpenCodeTranscriptPage(listOf(media("loop-$calls")), next = cursor ?: "c1")
        }
        val scan = SessionMediaHistory(looping).refresh(server, rootSource(), now = windowNow)
        assertEquals(2, calls)
        assertTrue(scan.failed)
        assertEquals(listOf(mediaID("loop-1")), scan.items.map { it.id })
        assertFalse(scan.canLoadMore)
    }

    @Test fun aFailingPageKeepsWhatWasRead() = runBlocking {
        var calls = 0
        val failing: suspend (OpenCodeServer, String, String?) -> OpenCodeTranscriptPage = { _, _, _ ->
            calls++
            if (calls == 2) throw ai.opencode.server.OpenCodeClientError(message = "The server returned HTTP 503.", statusCode = 503)
            OpenCodeTranscriptPage(listOf(media("only")), next = "c1")
        }
        val scan = SessionMediaHistory(failing).refresh(server, rootSource(), now = windowNow)
        assertTrue(scan.failed)
        assertEquals(listOf(mediaID("only")), scan.items.map { it.id })
        assertEquals(2, calls)
    }

    @Test fun aFailedRefreshKeepsTheCachedWindow() = runBlocking {
        val previous = cached("c-1", "c-2", "c-3")
        var calls = 0
        val failing: suspend (OpenCodeServer, String, String?) -> OpenCodeTranscriptPage = { _, _, _ ->
            calls++
            if (calls == 2) throw ai.opencode.server.OpenCodeClientError(message = "The server returned HTTP 503.", statusCode = 503)
            OpenCodeTranscriptPage(listOf(media("only")), next = "c1")
        }
        val scan = SessionMediaHistory(failing)
            .refresh(server, rootSource(), windowsFor("ses_media" to previous), now = windowNow)
        assertTrue(scan.failed)
        assertFalse(scan.canLoadMore)
        assertEquals(previous.items.map { it.id }, scan.items.map { it.id })
    }

    @Test fun aResharedNewestItemKeepsItsFirstChronologicalOccurrence() = runBlocking {
        val previous = cached(*Array(16) { "c-${it + 1}" })
        // The newest page: Y, then the newest cached item shared again under another message.
        val page = listOf(
            media("y"),
            OpenCodeTranscriptItem.UserImages("reshared-images", listOf(OpenCodeImageAttachment("reshared", mediaHash = mediaHash("c-16")))),
        )
        val older = texts("older", 5) + listOf(media("c-16"))
        val scan = history(page, older)
            .refresh(server, rootSource(), windowsFor("ses_media" to previous), now = windowNow)
        assertTrue(scan.items.any { it.id == mediaID("y") })
        // Within one session the first chronological occurrence wins over the newer re-share.
        assertEquals(1, scan.items.count { it.id == mediaID("c-16") })
        assertEquals(listOf(mediaID("y"), mediaID("c-16")), scan.items.take(2).map { it.id })
        assertEquals("c-16", scan.items.first { it.id == mediaID("c-16") }.image?.id)
        assertEquals("reshared-images", scan.snapshot.newestMessageID)
    }

    @Test fun replyFileCardsAreMarkedAndKeptForChecking() = runBlocking {
        val page = listOf(
            OpenCodeTranscriptItem.UserFiles("u1", listOf(OpenCodeTranscriptFile("sent", "memo.m4a", "audio/mp4", "/project/media/memo.m4a"))),
            OpenCodeTranscriptItem.AssistantMarkdown("a1", "`media/clip.mp4`\n\n![shot](media/shot.png)"),
        )
        val scan = history(page).refresh(server, rootSource(), now = windowNow)
        val byID = scan.items.associateBy { it.id }
        assertTrue(byID.getValue("file:/project/media/clip.mp4").needsCheck)
        assertTrue(byID.getValue("file:/project/media/shot.png").needsCheck)
        assertFalse(byID.getValue("file:/project/media/memo.m4a").needsCheck)
        // Kept, not filtered: the window still shows them, and the flag survives persistence.
        assertEquals(3, scan.items.size)
        val rebuilt = scan.snapshot.toItems().associateBy { it.id }
        assertTrue(rebuilt.getValue("file:/project/media/clip.mp4").needsCheck)
        assertTrue(rebuilt.getValue("file:/project/media/shot.png").needsCheck)
        assertFalse(rebuilt.getValue("file:/project/media/memo.m4a").needsCheck)
    }

    // Media Window in the session

    private fun SessionTestSupport.Harness.seedWindow(
        session: OpenCodeSession,
        server: OpenCodeServer = this@SessionMediaTests.server,
        updatedAtMillis: Long = session.updatedAt.toEpochMilli(),
        items: Int = 25,
        exhausted: Boolean = false,
        familySignature: String? = SessionMediaFamily(
            SessionMediaSource(session.id, session.directory, updatedAtMillis, projectID = session.projectID),
        ).signature,
    ) {
        val refs = (1..items).map { windowRef("seed-$it", sessionID = session.id, directory = session.directory) }
        val snapshot = SessionMediaSnapshot(
            items = refs,
            updatedAtMillis = updatedAtMillis,
            exhausted = exhausted,
            version = SessionMediaSnapshot.formatVersion,
            source = SessionMediaSource(session.id, session.directory, updatedAtMillis, projectID = session.projectID),
            familySignature = familySignature,
        )
        state { shared(SharedKeys.sessionMediaWindows).set(SessionMediaWindows().setting(snapshot, "${server.persistenceID}|${session.id}", 0)) }
    }

    private fun SessionTestSupport.Harness.windowStore(
        state: State,
        historyPage: suspend (cursor: String?) -> OpenCodeTranscriptPage,
    ) = store(state) {
        this[OpenCodeClient] = this[OpenCodeClient].copy(historyPage = { _, _, cursor -> historyPage(cursor) })
    }.also { it.exhaustive = false }

    private fun SessionTestSupport.Harness.familyWindowStore(
        state: State,
        descendants: suspend (OpenCodeServer, String, String?) -> OpenCodeSessionDescendants,
        historyPage: suspend (sessionID: String, cursor: String?) -> OpenCodeTranscriptPage,
    ) = store(state) {
        this[OpenCodeClient] = this[OpenCodeClient].copy(
            historyPage = { _, sessionID, cursor -> historyPage(sessionID, cursor) },
            sessionDescendants = { server, rootID, projectID -> descendants(server, rootID, projectID) },
        )
    }.also { it.exhaustive = false }

    private fun storedWindow(
        h: SessionTestSupport.Harness,
        server: OpenCodeServer = this.server,
        sessionID: String = "ses_media",
    ): SessionMediaSnapshot? =
        h.state { shared(SharedKeys.sessionMediaWindows).value["${server.persistenceID}|$sessionID"] }

    private fun familyPages(
        pages: Map<String, List<List<OpenCodeTranscriptItem>>>,
        onCall: (String, String?) -> Unit = { _, _ -> },
    ): suspend (OpenCodeServer, String, String?) -> OpenCodeTranscriptPage = { _, sessionID, cursor ->
        onCall(sessionID, cursor)
        val sessionPages = pages.getValue(sessionID)
        val index = cursor?.removePrefix("c")?.toInt() ?: 0
        OpenCodeTranscriptPage(sessionPages[index], next = "c${index + 1}".takeIf { index + 1 < sessionPages.size })
    }

    @Test fun openingWithAFreshCompleteWindowReadsNoHistory() = sessionTest { h ->
        h.seedWindow(session())
        val reads = SessionTestSupport.LockIsolated(0)
        val store = h.windowStore(h.state { State.session(server, session()) }) { _ ->
            reads.increment()
            OpenCodeTranscriptPage(emptyList(), null)
        }
        store.send(Action.SessionMediaTapped)
        store.receive(Action.SessionMediaWindowResponse::class)
        assertEquals(0, reads.value)
        assertEquals(25, store.state.sessionMediaWindow?.items?.size)
        assertFalse(store.state.sessionMediaWindowLoading)
        store.finish()
    }

    @Test fun aFirstOpenScansUntilTwentyFiveAndSavesThem() = sessionTest { h ->
        val pages = (0 until 3).map { page -> (1..10).map { media("p$page-$it") } }
        val history = paged(*pages.toTypedArray())
        val store = h.windowStore(h.state { State.session(server, session()) }) { cursor -> history(server, "ses_media", cursor) }
        val itemsBefore = store.state.items
        val limitBefore = store.state.visibleLimit
        store.send(Action.SessionMediaTapped)
        store.receive(Action.SessionMediaWindowResponse::class)
        assertEquals(25, store.state.sessionMediaWindow?.items?.size)
        assertEquals(mediaID("p2-6"), store.state.sessionMediaWindow?.items?.last()?.id)
        assertFalse(store.state.sessionMediaWindowLoading)
        // The window is its own state: the transcript's rows and limit stay as they were.
        assertEquals(itemsBefore, store.state.items)
        assertEquals(limitBefore, store.state.visibleLimit)
        val saved = storedWindow(h)!!
        // The source buffer keeps all 30 refs read; the visible window shows 25.
        assertEquals(30, saved.items.size)
        assertNull(saved.nextCursor)
        assertTrue(saved.exhausted)
        assertEquals(session().updatedAt.toEpochMilli(), saved.updatedAtMillis)
        assertEquals("p0-10-images", saved.newestMessageID)
        assertEquals(SessionMediaSnapshot.formatVersion, saved.version)
        assertEquals(SessionMediaSource("ses_media", dir, session().updatedAt.toEpochMilli(), projectID = "prj"), saved.source)
        assertEquals(SessionMediaFamily(session().toMediaSource()).signature, saved.familySignature)
        assertTrue(saved.items.all { it.sessionID == "ses_media" && it.directory == dir })
        store.finish()
    }

    @Test fun aLegacyWindowForcesAScanAndIsUpgradedToTheCurrentFormat() = sessionTest { h ->
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
        val legacy = json.decodeFromString(SessionMediaWindows.serializer(), legacyWindowJSON("${server.persistenceID}|ses_media"))
        h.state { shared(SharedKeys.sessionMediaWindows).set(legacy) }
        val reads = SessionTestSupport.LockIsolated(0)
        val store = h.windowStore(h.state { State.session(server, session()) }) { _ ->
            reads.increment()
            OpenCodeTranscriptPage(listOf(media("fresh")), null)
        }
        store.send(Action.SessionMediaTapped)
        store.receive(Action.SessionMediaWindowResponse::class)
        assertEquals(1, reads.value)
        assertEquals(listOf(mediaID("fresh")), store.state.sessionMediaWindow?.items?.map { it.id })
        val saved = storedWindow(h)!!
        assertEquals(SessionMediaSnapshot.formatVersion, saved.version)
        assertEquals(SessionMediaSource("ses_media", dir, session().updatedAt.toEpochMilli(), projectID = "prj"), saved.source)
        assertEquals(SessionMediaFamily(session().toMediaSource()).signature, saved.familySignature)
        assertTrue(saved.exhausted)
        assertNull(saved.nextCursor)
        assertTrue(saved.items.all { it.sessionID == "ses_media" && it.directory == dir })
        store.finish()
    }

    @Test fun aVersionTwoRootSnapshotIsInvalidatedAndRescannedAsTheCurrentFormat() = sessionTest { h ->
        assertEquals(3, SessionMediaSnapshot.formatVersion)
        assertEquals(1, SessionMediaSnapshot.legacyVersion)
        val previous = cached(*Array(16) { "c-${it + 1}" })
        val v2 = previous.copy(version = 2)
        assertFalse(v2.isSourceAware)
        val key = "${server.persistenceID}|ses_media"
        val windows = SessionMediaWindows().setting(v2, key, 0)
        assertNull(windows.matching(key, 0))
        h.state { shared(SharedKeys.sessionMediaWindows).set(windows) }
        val reads = SessionTestSupport.LockIsolated(0)
        val store = h.windowStore(h.state { State.session(server, session()) }) { _ ->
            reads.increment()
            OpenCodeTranscriptPage(listOf(media("fresh")), null)
        }
        store.send(Action.SessionMediaTapped)
        store.receive(Action.SessionMediaWindowResponse::class)
        assertEquals(1, reads.value)
        val saved = storedWindow(h)!!
        assertEquals(SessionMediaSnapshot.formatVersion, saved.version)
        assertTrue(saved.isSourceAware)
        assertEquals(listOf(mediaID("fresh")), saved.items.map { it.id })
        store.finish()
    }

    @Test fun aChildWithVideoAndAudioPersistsReopensFromCacheAndRebuildsMediaFiles() = sessionTest { h ->
        val child = session().copy(id = "ses_child", directory = "/child", updatedAt = Instant.ofEpochMilli(200_000))
        val pages = mapOf(
            "ses_media" to listOf(listOf(mediaAt("root", 1_000))),
            "ses_child" to listOf(
                listOf(
                    mediaAt("child-img", 2_000),
                    OpenCodeTranscriptItem.UserFiles(
                        "child-media",
                        listOf(
                            OpenCodeTranscriptFile("clip", "clip.mp4", "video/mp4", "/child/media/clip.mp4"),
                            OpenCodeTranscriptFile("memo", "memo.m4a", "audio/mp4", "/child/media/memo.m4a"),
                        ),
                    ),
                    OpenCodeTranscriptItem.UserFiles(
                        "child-docs",
                        listOf(OpenCodeTranscriptFile("doc", "secret.pdf", "application/pdf", "/child/secret.pdf")),
                    ),
                ),
            ),
        )
        val history = familyPages(pages)
        val first = h.familyWindowStore(
            h.state { State.session(server, session()) },
            descendants = { _, _, _ -> OpenCodeSessionDescendants(listOf(child)) },
        ) { sessionID, cursor -> history(server, sessionID, cursor) }
        first.send(Action.SessionMediaTapped)
        first.receive(Action.SessionMediaWindowResponse::class)
        val expected = setOf(
            mediaID("root"),
            mediaID("child-img"),
            "file:/child/media/clip.mp4",
            "file:/child/media/memo.m4a",
        )
        assertEquals(expected, first.state.sessionMediaWindow?.items?.map { it.id }?.toSet())
        assertTrue(first.state.sessionMediaWindow!!.items.none { it.id == "file:/child/secret.pdf" })
        val savedChild = storedWindow(h, sessionID = "ses_child")!!
        assertEquals(SessionMediaSnapshot.formatVersion, savedChild.version)
        assertEquals(child.toMediaSource(), savedChild.source)
        assertTrue(savedChild.isSourceAware)
        assertEquals(
            setOf(mediaID("child-img"), "file:/child/media/clip.mp4", "file:/child/media/memo.m4a"),
            savedChild.items.map { it.id }.toSet(),
        )
        assertTrue(savedChild.items.all { it.sessionID == "ses_child" && it.directory == "/child" })
        first.finish()

        val reads = SessionTestSupport.LockIsolated(0)
        val second = h.familyWindowStore(
            h.state { State.session(server, session()) },
            descendants = { _, _, _ -> OpenCodeSessionDescendants(listOf(child)) },
        ) { sessionID, cursor ->
            reads.increment()
            history(server, sessionID, cursor)
        }
        second.send(Action.SessionMediaTapped)
        second.receive(Action.SessionMediaWindowResponse::class)
        assertEquals(0, reads.value)
        val shown = second.state.sessionMediaWindow!!.items.toItems().associateBy { it.id }
        assertEquals(expected, shown.keys)
        val clip = shown.getValue("file:/child/media/clip.mp4")
        assertEquals("ses_child", clip.sessionID)
        assertEquals("/child", clip.directory)
        assertEquals(Filter.media, clip.filter)
        val clipContent = clip.content as Content.File
        assertEquals(AgentFileReference.Kind.Video, clipContent.reference.kind)
        assertEquals("clip.mp4", clipContent.name)
        assertEquals("video/mp4", clipContent.mime)
        val memo = shown.getValue("file:/child/media/memo.m4a")
        val memoContent = memo.content as Content.File
        assertEquals(AgentFileReference.Kind.Audio, memoContent.reference.kind)
        assertEquals("audio/mp4", memoContent.mime)
        assertEquals(Filter.media, memo.filter)
        assertTrue(shown.values.none { it.id == "file:/child/secret.pdf" })
        assertFalse(second.state.sessionMediaWindow?.failed == true)
        second.finish()
    }

    @Test fun reopeningMergesNineNewWithSixteenCached() = sessionTest { h ->
        val previous = cached(*Array(16) { "c-${it + 1}" })
        h.state { shared(SharedKeys.sessionMediaWindows).set(SessionMediaWindows().setting(previous, "${server.persistenceID}|ses_media", 0)) }
        val page = texts("older", 5) + listOf(media("c-16")) + (1..9).map { media("new-$it") }
        val store = h.windowStore(h.state { State.session(server, session()) }) { OpenCodeTranscriptPage(page, null) }
        store.send(Action.SessionMediaTapped)
        store.receive(Action.SessionMediaWindowResponse::class)
        assertEquals(
            (9 downTo 1).map { mediaID("new-$it") } + (16 downTo 1).map { mediaID("c-$it") },
            store.state.sessionMediaWindow?.items?.map { it.id },
        )
        store.finish()
    }

    @Test fun aPartialWindowScansEvenWhenTheSessionDidNotChange() = sessionTest { h ->
        // A snapshot with no family signature is not a valid root window: it is scanned even when fresh.
        h.seedWindow(session(), items = 10, familySignature = null)
        val reads = SessionTestSupport.LockIsolated(0)
        val store = h.windowStore(h.state { State.session(server, session()) }) { _ ->
            reads.increment()
            OpenCodeTranscriptPage(listOf(media("x")), null)
        }
        store.send(Action.SessionMediaTapped)
        store.receive(Action.SessionMediaWindowResponse::class)
        assertEquals(1, reads.value)
        store.finish()
    }

    @Test fun aShortExhaustedWindowReadsNoHistoryButAStaleUpdatedAtScans() = sessionTest { h ->
        // Under 25 is fine when history is exhausted: there is nothing more to fetch.
        h.seedWindow(session(), items = 24, exhausted = true)
        val reads = SessionTestSupport.LockIsolated(0)
        val quiet = h.windowStore(h.state { State.session(server, session()) }) { _ ->
            reads.increment()
            OpenCodeTranscriptPage(emptyList(), null)
        }
        quiet.send(Action.SessionMediaTapped)
        quiet.receive(Action.SessionMediaWindowResponse::class)
        assertEquals(0, reads.value)
        assertEquals(24, quiet.state.sessionMediaWindow?.items?.size)
        assertEquals(false, quiet.state.sessionMediaWindow?.canLoadMore)
        quiet.finish()
        // The session changed after the window was saved: its cache no longer proves freshness.
        h.seedWindow(session(), updatedAtMillis = 50_000)
        val scanning = h.windowStore(h.state { State.session(server, session()) }) { _ ->
            reads.increment()
            OpenCodeTranscriptPage(listOf(media("late")), null)
        }
        scanning.send(Action.SessionMediaTapped)
        scanning.receive(Action.SessionMediaWindowResponse::class)
        assertEquals(1, reads.value)
        scanning.finish()
    }

    @Test fun aDoubleFailureShowsTheCachedWindow() = sessionTest { h ->
        val previous = cached(*Array(16) { "c-${it + 1}" })
        h.state { shared(SharedKeys.sessionMediaWindows).set(SessionMediaWindows().setting(previous, "${server.persistenceID}|ses_media", 0)) }
        val reads = SessionTestSupport.LockIsolated(0)
        val store = h.windowStore(h.state { State.session(server, session()) }) { _ ->
            reads.increment()
            throw ai.opencode.server.OpenCodeClientError(message = "The server returned HTTP 503.", statusCode = 503)
        }
        store.send(Action.SessionMediaTapped)
        store.receive(Action.SessionMediaWindowResponse::class)
        assertEquals(2, reads.value)
        assertTrue(store.state.sessionMediaWindow?.failed == true)
        assertEquals(previous.items.map { it.id }, store.state.sessionMediaWindow?.items?.map { it.id })
        // The failed scan is not saved over the cache: its snapshot would advance the anchor.
        assertEquals(previous.items.map { it.id }, storedWindow(h)?.items?.map { it.id })
        assertEquals(previous.updatedAtMillis, storedWindow(h)?.updatedAtMillis)
        store.finish()
    }

    @Test fun loadMoreAddsFiftyAndPersistsTheWidenedSourceBuffer() = sessionTest { h ->
        val pages = (0 until 3).map { page ->
            (1..40).map { index -> mediaAt("m$page-$index", 100_000L - page * 10_000 - (40 - index) * 10) }
        }
        val history = paged(*pages.toTypedArray())
        val cursors = SessionTestSupport.LockIsolated<List<String?>>(emptyList())
        val store = h.windowStore(h.state { State.session(server, session()) }) { cursor ->
            cursors.append(cursor)
            history(server, "ses_media", cursor)
        }
        store.send(Action.SessionMediaTapped)
        store.receive(Action.SessionMediaWindowResponse::class)
        val first = store.state.sessionMediaWindow!!.snapshot
        assertEquals(listOf<String?>(null), cursors.value)
        assertEquals(40, first.items.size)
        store.send(Action.SessionMediaLoadMoreTapped)
        store.receive(Action.SessionMediaWindowResponse::class)
        assertEquals(listOf(null, "c1"), cursors.value)
        assertEquals(75, store.state.sessionMediaWindow?.items?.size)
        assertEquals(75, store.state.sessionMediaWindow?.items?.map { it.id }?.toSet()?.size)
        assertEquals(80, store.state.sessionMediaWindow?.snapshot?.items?.size)
        assertEquals(80, storedWindow(h)?.items?.size)
        assertEquals("c2", storedWindow(h)?.nextCursor)
        // Reopening must neither rescan nor skip media: freshness, anchor and the buffer survive.
        assertEquals(first.items.map { it.id }, storedWindow(h)?.items?.take(40)?.map { it.id })
        assertEquals(first.updatedAtMillis, storedWindow(h)?.updatedAtMillis)
        assertEquals(first.newestMessageID, storedWindow(h)?.newestMessageID)
        assertEquals(first.updatedAtMillis, store.state.sessionMediaWindow?.snapshot?.updatedAtMillis)
        assertEquals(first.newestMessageID, store.state.sessionMediaWindow?.snapshot?.newestMessageID)
        store.finish()
    }

    @Test fun closingMediaCancelsTheScan() = sessionTest { h ->
        val gate = SessionFeatureTestsDictation.Gate()
        val store = h.windowStore(h.state { State.session(server, session()) }) { _ ->
            gate.await()
            OpenCodeTranscriptPage(emptyList(), null)
        }
        store.send(Action.SessionMediaTapped)
        assertTrue(store.state.sessionMediaWindowLoading)
        val generation = store.state.sessionMediaWindowGeneration
        store.send(Action.SessionMediaDismissed)
        assertFalse(store.state.sessionMediaWindowLoading)
        gate.open()
        SessionTestSupport.settle()
        assertNull(store.state.sessionMediaWindow)
        // A response already on its way from the cancelled scan is dropped and not saved.
        store.send(
            Action.SessionMediaWindowResponse(
                "ses_media",
                generation,
                SessionMediaScan(emptyList(), SessionMediaSnapshot(), canLoadMore = false, failed = false),
                hadPrevious = false,
            ),
        )
        assertNull(store.state.sessionMediaWindow)
        assertNull(storedWindow(h))
        store.finish()
    }

    @Test fun anUndoneTurnFallsBackToTheTranscriptWithoutScanning() = sessionTest { h ->
        val reads = SessionTestSupport.LockIsolated(0)
        val store = h.windowStore(h.state { State.session(server, session(revert = "msg_2")) }) { _ ->
            reads.increment()
            OpenCodeTranscriptPage(emptyList(), null)
        }
        store.send(Action.SessionMediaTapped)
        assertEquals(Filter.media, store.state.sessionMediaFilter)
        assertNull(store.state.sessionMediaWindow)
        assertEquals(0, reads.value)
        store.finish()
    }

    @Test fun loadMoreIsIgnoredOffTheMediaTab() = sessionTest { h ->
        val pages = (0 until 3).map { page -> (1..40).map { media("m$page-$it") } }
        val history = paged(*pages.toTypedArray())
        val reads = SessionTestSupport.LockIsolated(0)
        val store = h.windowStore(h.state { State.session(server, session()) }) { cursor -> reads.increment(); history(server, "ses_media", cursor) }
        store.send(Action.SessionMediaTapped)
        store.receive(Action.SessionMediaWindowResponse::class)
        val read = reads.value
        val window = store.state.sessionMediaWindow
        store.send(Action.SessionMediaFilterPicked(Filter.files))
        store.send(Action.SessionMediaLoadMoreTapped)
        assertEquals(read, reads.value)
        assertEquals(window, store.state.sessionMediaWindow)
        store.finish()
    }

    @Test fun aMultiSourceScanMergesChildMediaAndPersistsEverySource() = sessionTest { h ->
        val child = session().copy(id = "ses_child", directory = "/child", updatedAt = Instant.ofEpochMilli(200_000))
        val calls = SessionTestSupport.LockIsolated<List<Pair<String, String?>>>(emptyList())
        val pages = mapOf(
            "ses_media" to listOf(listOf(mediaAt("root", 1_000))),
            "ses_child" to listOf(
                listOf(
                    mediaAt("child", 2_000),
                    OpenCodeTranscriptItem.UserText("child-text", "https://example.com/secret"),
                    OpenCodeTranscriptItem.UserFiles(
                        "child-media",
                        listOf(
                            OpenCodeTranscriptFile("clip", "clip.mp4", "video/mp4", "/child/media/clip.mp4"),
                            OpenCodeTranscriptFile("memo", "memo.m4a", "audio/mp4", "/child/media/memo.m4a"),
                        ),
                    ),
                    OpenCodeTranscriptItem.UserFiles(
                        "child-files",
                        listOf(OpenCodeTranscriptFile("doc", "brief.pdf", "application/pdf", "/child/brief.pdf")),
                    ),
                ),
            ),
        )
        val history = familyPages(pages) { sessionID, cursor -> calls.append(sessionID to cursor) }
        val store = h.familyWindowStore(
            h.state { State.session(server, session()) },
            descendants = { _, _, _ -> OpenCodeSessionDescendants(listOf(child)) },
        ) { sessionID, cursor -> history(server, sessionID, cursor) }
        store.send(Action.SessionMediaTapped)
        store.receive(Action.SessionMediaWindowResponse::class)
        val expected = setOf(
            mediaID("root"),
            mediaID("child"),
            "file:/child/media/clip.mp4",
            "file:/child/media/memo.m4a",
        )
        assertEquals(expected, store.state.sessionMediaWindow?.items?.map { it.id }?.toSet())
        assertEquals(setOf("ses_media" to null, "ses_child" to null), calls.value.toSet())
        assertEquals(2, calls.value.size)
        // Each source persists its own Media-only buffer under its key; the root carries the family signature.
        val savedRoot = storedWindow(h)!!
        val savedChild = storedWindow(h, sessionID = "ses_child")!!
        assertEquals(listOf(mediaID("root")), savedRoot.items.map { it.id })
        assertEquals(
            setOf(mediaID("child"), "file:/child/media/clip.mp4", "file:/child/media/memo.m4a"),
            savedChild.items.map { it.id }.toSet(),
        )
        assertEquals(SessionMediaFamily(session().toMediaSource(), listOf(child.toMediaSource())).signature, savedRoot.familySignature)
        assertEquals(child.toMediaSource(), savedChild.source)
        assertTrue(savedChild.items.all { it.sessionID == "ses_child" && it.directory == "/child" })
        assertTrue(savedChild.items.none { it.id.startsWith("link:") || it.id == "file:/child/brief.pdf" })
        assertTrue(store.state.sessionMediaWindow?.items?.none { it.id.startsWith("link:") || it.id == "file:/child/brief.pdf" } == true)
        val shown = store.state.sessionMediaWindow!!.items.toItems()
        assertTrue(shown.all { it.content is Content.Image || it.content is Content.File })
        assertTrue(shown.all { it.filter == Filter.media })
        assertTrue(shown.any { (it.content as? Content.File)?.mime == "video/mp4" })
        assertTrue(shown.any { (it.content as? Content.File)?.mime == "audio/mp4" })
        assertEquals(setOf("ses_media", "ses_child"), shown.map { it.sessionID }.toSet())
        store.finish()
    }

    @Test fun reopeningAMultiSourceWindowServesTheFamilyCacheWithNoHistoryReads() = sessionTest { h ->
        val child = session().copy(id = "ses_child", directory = "/child", updatedAt = Instant.ofEpochMilli(200_000))
        val pages = mapOf(
            "ses_media" to listOf(listOf(mediaAt("root", 1_000))),
            "ses_child" to listOf(listOf(mediaAt("child", 2_000))),
        )
        val history = familyPages(pages)
        val first = h.familyWindowStore(
            h.state { State.session(server, session()) },
            descendants = { _, _, _ -> OpenCodeSessionDescendants(listOf(child)) },
        ) { sessionID, cursor -> history(server, sessionID, cursor) }
        first.send(Action.SessionMediaTapped)
        first.receive(Action.SessionMediaWindowResponse::class)
        assertEquals(listOf(mediaID("child"), mediaID("root")), first.state.sessionMediaWindow?.items?.map { it.id })
        first.finish()
        val reads = SessionTestSupport.LockIsolated(0)
        val second = h.familyWindowStore(
            h.state { State.session(server, session()) },
            descendants = { _, _, _ -> OpenCodeSessionDescendants(listOf(child)) },
        ) { sessionID, cursor ->
            reads.increment()
            history(server, sessionID, cursor)
        }
        second.send(Action.SessionMediaTapped)
        second.receive(Action.SessionMediaWindowResponse::class)
        assertEquals(0, reads.value)
        assertEquals(listOf(mediaID("child"), mediaID("root")), second.state.sessionMediaWindow?.items?.map { it.id })
        assertEquals(false, second.state.sessionMediaWindow?.failed)
        assertEquals(false, second.state.sessionMediaWindow?.canLoadMore)
        assertNotNull(storedWindow(h, sessionID = "ses_child"))
        assertEquals(listOf(mediaID("root")), storedWindow(h)?.items?.map { it.id })
        second.finish()
    }

    @Test fun reopeningAfterAChildUpdateRescansOnlyThatChildAndUpdatesTheAggregate() = sessionTest { h ->
        val child = session().copy(id = "ses_child", directory = "/child", updatedAt = Instant.ofEpochMilli(200_000))
        val pages = mutableMapOf(
            "ses_media" to listOf(listOf(mediaAt("root", 1_000))),
            "ses_child" to listOf(listOf(mediaAt("a-1", 2_000), mediaAt("a-2", 2_100))),
        )
        val history = familyPages(pages)
        val firstCalls = SessionTestSupport.LockIsolated<List<String>>(emptyList())
        val first = h.familyWindowStore(
            h.state { State.session(server, session()) },
            descendants = { _, _, _ -> OpenCodeSessionDescendants(listOf(child)) },
        ) { sessionID, cursor ->
            firstCalls.append(sessionID)
            history(server, sessionID, cursor)
        }
        first.send(Action.SessionMediaTapped)
        first.receive(Action.SessionMediaWindowResponse::class)
        assertEquals(listOf(mediaID("a-2"), mediaID("a-1"), mediaID("root")), first.state.sessionMediaWindow?.items?.map { it.id })
        val firstSignature = storedWindow(h)?.familySignature
        assertEquals(setOf("ses_media", "ses_child"), firstCalls.value.toSet())
        assertEquals(2, firstCalls.value.size)
        first.finish()

        val updated = child.copy(updatedAt = Instant.ofEpochMilli(300_000))
        pages["ses_child"] = listOf(listOf(mediaAt("a-1", 2_000), mediaAt("a-2", 2_100), mediaAt("a-3", 4_000)))
        val secondCalls = SessionTestSupport.LockIsolated<List<String>>(emptyList())
        val second = h.familyWindowStore(
            h.state { State.session(server, session()) },
            descendants = { _, _, _ -> OpenCodeSessionDescendants(listOf(updated)) },
        ) { sessionID, cursor ->
            secondCalls.append(sessionID)
            history(server, sessionID, cursor)
        }
        second.send(Action.SessionMediaTapped)
        second.receive(Action.SessionMediaWindowResponse::class)
        // The root stays cached: only the changed child is read again.
        assertEquals(listOf("ses_child"), secondCalls.value)
        assertEquals(
            listOf(mediaID("a-3"), mediaID("a-2"), mediaID("a-1"), mediaID("root")),
            second.state.sessionMediaWindow?.items?.map { it.id },
        )
        val savedRoot = storedWindow(h)!!
        val savedChild = storedWindow(h, sessionID = "ses_child")!!
        assertEquals(updated.toMediaSource(), savedChild.source)
        assertEquals(listOf(mediaID("a-3"), mediaID("a-2"), mediaID("a-1")), savedChild.items.map { it.id })
        assertEquals(SessionMediaFamily(session().toMediaSource(), listOf(updated.toMediaSource())).signature, savedRoot.familySignature)
        assertFalse(savedRoot.familySignature == firstSignature)
        second.finish()
    }

    @Test fun aNewChildIsScannedAndADeletedChildDropsFromTheAggregateOnReopen() = sessionTest { h ->
        val childA = session().copy(id = "ses_child_a", directory = "/a", updatedAt = Instant.ofEpochMilli(200_000))
        val childB = session().copy(id = "ses_child_b", directory = "/b", updatedAt = Instant.ofEpochMilli(300_000))
        val pages = mutableMapOf(
            "ses_media" to listOf(listOf(mediaAt("root", 1_000))),
            "ses_child_a" to listOf(listOf(mediaAt("a-img", 2_000))),
        )
        val history = familyPages(pages)
        val first = h.familyWindowStore(
            h.state { State.session(server, session()) },
            descendants = { _, _, _ -> OpenCodeSessionDescendants(listOf(childA)) },
        ) { sessionID, cursor -> history(server, sessionID, cursor) }
        first.send(Action.SessionMediaTapped)
        first.receive(Action.SessionMediaWindowResponse::class)
        assertEquals(listOf(mediaID("a-img"), mediaID("root")), first.state.sessionMediaWindow?.items?.map { it.id })
        first.finish()

        pages["ses_child_b"] = listOf(listOf(mediaAt("b-img", 3_000)))
        val addingCalls = SessionTestSupport.LockIsolated<List<String>>(emptyList())
        val second = h.familyWindowStore(
            h.state { State.session(server, session()) },
            descendants = { _, _, _ -> OpenCodeSessionDescendants(listOf(childA, childB)) },
        ) { sessionID, cursor ->
            addingCalls.append(sessionID)
            history(server, sessionID, cursor)
        }
        second.send(Action.SessionMediaTapped)
        second.receive(Action.SessionMediaWindowResponse::class)
        assertEquals(listOf("ses_child_b"), addingCalls.value)
        assertEquals(listOf(mediaID("b-img"), mediaID("a-img"), mediaID("root")), second.state.sessionMediaWindow?.items?.map { it.id })
        assertNotNull(storedWindow(h, sessionID = "ses_child_b"))
        second.finish()

        val deletingCalls = SessionTestSupport.LockIsolated<List<String>>(emptyList())
        val third = h.familyWindowStore(
            h.state { State.session(server, session()) },
            descendants = { _, _, _ -> OpenCodeSessionDescendants(listOf(childA)) },
        ) { sessionID, cursor ->
            deletingCalls.append(sessionID)
            history(server, sessionID, cursor)
        }
        third.send(Action.SessionMediaTapped)
        third.receive(Action.SessionMediaWindowResponse::class)
        // The family signature changed, but both remaining sources are cached: no history read.
        assertTrue(deletingCalls.value.isEmpty())
        assertEquals(listOf(mediaID("a-img"), mediaID("root")), third.state.sessionMediaWindow?.items?.map { it.id })
        assertEquals(
            SessionMediaFamily(session().toMediaSource(), listOf(childA.toMediaSource())).signature,
            storedWindow(h)?.familySignature,
        )
        third.finish()
    }

    @Test fun aRevertedChildHidesItsUndoneMediaWithoutRevertingTheParentWindow() = sessionTest { h ->
        val child = session().copy(
            id = "ses_child",
            directory = "/child",
            updatedAt = Instant.ofEpochMilli(200_000),
            revertMessageID = "msg_revert",
        )
        val pages = mapOf(
            "ses_media" to listOf(listOf(mediaAt("root", 1_000))),
            "ses_child" to listOf(
                listOf(
                    mediaAt("hidden", 3_000),
                    OpenCodeTranscriptItem.UserFiles(
                        "hidden-media",
                        listOf(
                            OpenCodeTranscriptFile("hidden-video", "hidden.mp4", "video/mp4", "/child/hidden.mp4"),
                            OpenCodeTranscriptFile("hidden-audio", "hidden.m4a", "audio/mp4", "/child/hidden.m4a"),
                        ),
                    ),
                ),
                listOf(
                    mediaAt("visible", 1_000),
                    OpenCodeTranscriptItem.UserFiles(
                        "visible-media",
                        listOf(
                            OpenCodeTranscriptFile("visible-video", "visible.mp4", "video/mp4", "/child/visible.mp4"),
                            OpenCodeTranscriptFile("visible-audio", "visible.m4a", "audio/mp4", "/child/visible.m4a"),
                        ),
                    ),
                    OpenCodeTranscriptItem.UserText("msg_revert", "undo", createdAt = Instant.ofEpochMilli(2_000)),
                ),
            ),
        )
        val history = familyPages(pages)
        val store = h.familyWindowStore(
            h.state { State.session(server, session()) },
            descendants = { _, _, _ -> OpenCodeSessionDescendants(listOf(child)) },
        ) { sessionID, cursor -> history(server, sessionID, cursor) }
        store.send(Action.SessionMediaTapped)
        store.receive(Action.SessionMediaWindowResponse::class)
        val visible = setOf(
            mediaID("root"),
            mediaID("visible"),
            "file:/child/visible.mp4",
            "file:/child/visible.m4a",
        )
        assertEquals(visible, store.state.sessionMediaWindow?.items?.map { it.id }?.toSet())
        assertTrue(store.state.sessionMediaWindow?.items?.none { it.id == mediaID("hidden") || it.id.contains("hidden") } == true)
        assertEquals(
            SessionMediaWindowMode.window,
            sessionMediaWindowMode(
                reverted = store.state.session?.revertMessageID != null,
                hasWindow = store.state.sessionMediaWindow != null,
                loading = store.state.sessionMediaWindowLoading,
            ),
        )
        val savedChild = storedWindow(h, sessionID = "ses_child")!!
        assertEquals("msg_revert", savedChild.source?.revertMessageID)
        assertTrue(savedChild.revertBoundaryReached)
        assertEquals(
            setOf(mediaID("visible"), "file:/child/visible.mp4", "file:/child/visible.m4a"),
            savedChild.items.map { it.id }.toSet(),
        )
        assertTrue(savedChild.items.none { it.id == mediaID("hidden") || it.id.contains("hidden") })
        store.finish()
    }

    @Test fun openingAChildSessionScansOnlyItsSubtreeThroughTheReducer() = sessionTest { h ->
        val child = session().copy(id = "ses_child", directory = "/child", updatedAt = Instant.ofEpochMilli(200_000))
        val grandchild = session().copy(id = "ses_grandchild", directory = "/grand", updatedAt = Instant.ofEpochMilli(300_000))
        val pages = mapOf(
            "ses_media" to listOf(listOf(mediaAt("parent-img", 1_000))),
            "ses_sibling" to listOf(listOf(mediaAt("sibling-img", 2_000))),
            "ses_child" to listOf(listOf(mediaAt("child-img", 2_500))),
            "ses_grandchild" to listOf(listOf(mediaAt("grand-img", 3_000))),
        )
        val history = familyPages(pages)
        val descendantsRoots = SessionTestSupport.LockIsolated<List<Pair<String, String?>>>(emptyList())
        val calls = SessionTestSupport.LockIsolated<List<String>>(emptyList())
        val store = h.familyWindowStore(
            h.state { State.session(server, child) },
            descendants = { _, rootID, projectID ->
                descendantsRoots.append(rootID to projectID)
                OpenCodeSessionDescendants(listOf(grandchild))
            },
        ) { sessionID, cursor ->
            calls.append(sessionID)
            history(server, sessionID, cursor)
        }
        store.send(Action.SessionMediaTapped)
        store.receive(Action.SessionMediaWindowResponse::class)
        assertEquals(listOf("ses_child" to "prj"), descendantsRoots.value)
        assertEquals(setOf("ses_child", "ses_grandchild"), calls.value.toSet())
        assertEquals(2, calls.value.size)
        assertEquals(setOf(mediaID("child-img"), mediaID("grand-img")), store.state.sessionMediaWindow?.items?.map { it.id }?.toSet())
        assertTrue(store.state.sessionMediaWindow?.items?.none { it.id == mediaID("parent-img") || it.id == mediaID("sibling-img") } == true)
        store.finish()
    }

    @Test fun openingAChildAsRootAfterTheParentScanListsItsFamilyAndKeepsTheGrandchild() = sessionTest { h ->
        val child = session().copy(id = "ses_child", directory = "/child", updatedAt = Instant.ofEpochMilli(200_000))
        val grandchild = session().copy(id = "ses_grandchild", directory = "/grand", updatedAt = Instant.ofEpochMilli(300_000))
        val pages = mapOf(
            "ses_media" to listOf(listOf(mediaAt("parent-img", 1_000))),
            "ses_child" to listOf(listOf(mediaAt("child-img", 2_000))),
            "ses_grandchild" to listOf(listOf(mediaAt("grand-img", 3_000))),
        )
        val history = familyPages(pages)
        val first = h.familyWindowStore(
            h.state { State.session(server, session()) },
            descendants = { _, _, _ -> OpenCodeSessionDescendants(listOf(child, grandchild)) },
        ) { sessionID, cursor -> history(server, sessionID, cursor) }
        first.send(Action.SessionMediaTapped)
        first.receive(Action.SessionMediaWindowResponse::class)
        assertEquals(
            listOf(mediaID("grand-img"), mediaID("child-img"), mediaID("parent-img")),
            first.state.sessionMediaWindow?.items?.map { it.id },
        )
        val childSnapshot = storedWindow(h, sessionID = "ses_child")!!
        assertNull(childSnapshot.familySignature)
        assertEquals(listOf(mediaID("child-img")), childSnapshot.items.map { it.id })
        first.finish()

        val roots = SessionTestSupport.LockIsolated<List<Pair<String, String?>>>(emptyList())
        val calls = SessionTestSupport.LockIsolated<List<String>>(emptyList())
        val second = h.familyWindowStore(
            h.state { State.session(server, child) },
            descendants = { _, rootID, projectID ->
                roots.append(rootID to projectID)
                OpenCodeSessionDescendants(listOf(grandchild))
            },
        ) { sessionID, cursor ->
            calls.append(sessionID)
            history(server, sessionID, cursor)
        }
        second.send(Action.SessionMediaTapped)
        second.receive(Action.SessionMediaWindowResponse::class)
        assertEquals(listOf("ses_child" to "prj"), roots.value)
        // The grandchild snapshot was cached as a descendant source; only the child root is read.
        assertEquals(listOf("ses_child"), calls.value)
        assertEquals(
            listOf(mediaID("grand-img"), mediaID("child-img")),
            second.state.sessionMediaWindow?.items?.map { it.id },
        )
        assertTrue(second.state.sessionMediaWindow?.items?.none { it.id == mediaID("parent-img") } == true)
        assertEquals(
            SessionMediaFamily(child.toMediaSource(), listOf(grandchild.toMediaSource())).signature,
            storedWindow(h, sessionID = "ses_child")?.familySignature,
        )
        second.finish()
    }

    @Test fun openingAChildAsRootAfterTheParentScanRestoresItsOwnVideoAudioAndMediaFiles() = sessionTest { h ->
        val child = session().copy(id = "ses_child", directory = "/child", updatedAt = Instant.ofEpochMilli(200_000))
        val pages = mapOf(
            "ses_media" to listOf(listOf(mediaAt("parent-img", 1_000))),
            "ses_child" to listOf(
                listOf(
                    mediaAt("child-img", 2_000),
                    OpenCodeTranscriptItem.UserFiles(
                        "child-media",
                        listOf(
                            OpenCodeTranscriptFile("clip", "clip.mp4", "video/mp4", "/child/media/clip.mp4"),
                            OpenCodeTranscriptFile("memo", "memo.m4a", "audio/mp4", "/child/media/memo.m4a"),
                        ),
                    ),
                    OpenCodeTranscriptItem.UserFiles(
                        "child-docs",
                        listOf(OpenCodeTranscriptFile("doc", "brief.pdf", "application/pdf", "/child/brief.pdf")),
                    ),
                ),
            ),
        )
        val history = familyPages(pages)
        val first = h.familyWindowStore(
            h.state { State.session(server, session()) },
            descendants = { _, _, _ -> OpenCodeSessionDescendants(listOf(child)) },
        ) { sessionID, cursor -> history(server, sessionID, cursor) }
        first.send(Action.SessionMediaTapped)
        first.receive(Action.SessionMediaWindowResponse::class)
        val parentExpected = setOf(
            mediaID("child-img"),
            mediaID("parent-img"),
            "file:/child/media/clip.mp4",
            "file:/child/media/memo.m4a",
        )
        assertEquals(parentExpected, first.state.sessionMediaWindow?.items?.map { it.id }?.toSet())
        val descendantSnapshot = storedWindow(h, sessionID = "ses_child")!!
        assertNull(descendantSnapshot.familySignature)
        assertEquals(
            setOf(mediaID("child-img"), "file:/child/media/clip.mp4", "file:/child/media/memo.m4a"),
            descendantSnapshot.items.map { it.id }.toSet(),
        )
        first.finish()

        val second = h.familyWindowStore(
            h.state { State.session(server, child) },
            descendants = { _, _, _ -> OpenCodeSessionDescendants(emptyList()) },
        ) { sessionID, cursor -> history(server, sessionID, cursor) }
        second.send(Action.SessionMediaTapped)
        second.receive(Action.SessionMediaWindowResponse::class)
        val shown = second.state.sessionMediaWindow?.items ?: emptyList()
        val expected = setOf(
            mediaID("child-img"),
            "file:/child/media/clip.mp4",
            "file:/child/media/memo.m4a",
        )
        assertEquals(expected, shown.map { it.id }.toSet())
        assertTrue(shown.none { it.id == mediaID("parent-img") || it.id == "file:/child/brief.pdf" })
        val saved = storedWindow(h, sessionID = "ses_child")!!
        assertEquals(SessionMediaFamily(child.toMediaSource()).signature, saved.familySignature)
        assertEquals(expected, saved.items.map { it.id }.toSet())
        assertEquals(setOf("ses_child"), saved.items.map { it.sessionID }.toSet())
        assertEquals(setOf("/child"), saved.items.map { it.directory }.toSet())
        second.finish()
    }

    @Test fun nestedGrandchildImagesAppearInTheParentWindowThroughTheReducer() = sessionTest { h ->
        val child = session().copy(id = "ses_child", directory = "/child", updatedAt = Instant.ofEpochMilli(200_000))
        val grandchild = session().copy(id = "ses_grandchild", directory = "/grand", updatedAt = Instant.ofEpochMilli(300_000))
        val pages = mapOf(
            "ses_media" to listOf(listOf(mediaAt("root-img", 1_000))),
            "ses_child" to listOf(listOf(mediaAt("child-img", 2_000))),
            "ses_grandchild" to listOf(listOf(mediaAt("grand-img", 3_000))),
        )
        val history = familyPages(pages)
        val store = h.familyWindowStore(
            h.state { State.session(server, session()) },
            descendants = { _, _, _ -> OpenCodeSessionDescendants(listOf(child, grandchild)) },
        ) { sessionID, cursor -> history(server, sessionID, cursor) }
        store.send(Action.SessionMediaTapped)
        store.receive(Action.SessionMediaWindowResponse::class)
        assertEquals(
            listOf(mediaID("grand-img"), mediaID("child-img"), mediaID("root-img")),
            store.state.sessionMediaWindow?.items?.map { it.id },
        )
        val first = store.state.sessionMediaWindow!!.items.toItems().first()
        assertEquals("ses_grandchild" to "/grand", first.sessionID to first.directory)
        store.finish()
    }

    @Test fun filesLinksAndLoadEarlierKeepReadingTheTranscriptWhileTheAggregateWindowIsOpen() = sessionTest { h ->
        val child = session().copy(id = "ses_child", directory = "/child", updatedAt = Instant.ofEpochMilli(200_000))
        val transcript = buildList {
            add(OpenCodeTranscriptItem.UserText("root-links", "https://example.com/root"))
            add(
                OpenCodeTranscriptItem.UserFiles(
                    "root-files",
                    listOf(OpenCodeTranscriptFile("doc", "brief.pdf", "application/pdf", "/project/brief.pdf")),
                ),
            )
            addAll(texts("loaded", 120))
        }
        val pages = mapOf(
            "ses_media" to listOf(listOf(mediaAt("root-img", 1_000))),
            "ses_child" to listOf(
                listOf(
                    mediaAt("child-img", 2_000),
                    OpenCodeTranscriptItem.UserText("child-text", "https://example.com/secret"),
                    OpenCodeTranscriptItem.UserFiles(
                        "child-media",
                        listOf(
                            OpenCodeTranscriptFile("clip", "clip.mp4", "video/mp4", "/child/media/clip.mp4"),
                            OpenCodeTranscriptFile("memo", "memo.m4a", "audio/mp4", "/child/media/memo.m4a"),
                        ),
                    ),
                    OpenCodeTranscriptItem.UserFiles(
                        "child-files",
                        listOf(OpenCodeTranscriptFile("secret", "secret.pdf", "application/pdf", "/child/secret.pdf")),
                    ),
                ),
            ),
        )
        val history = familyPages(pages)
        val earlierRequests = SessionTestSupport.LockIsolated(0)
        val earlier = java.util.concurrent.atomic.AtomicBoolean(false)
        val store = h.familyWindowStore(
            h.state { State.session(server, session(), cachedItems = transcript) },
            descendants = { _, _, _ -> OpenCodeSessionDescendants(listOf(child)) },
        ) { sessionID, cursor ->
            if (earlier.get()) {
                earlierRequests.increment()
                OpenCodeTranscriptPage(
                    listOf(
                        OpenCodeTranscriptItem.UserFiles(
                            "older-files",
                            listOf(OpenCodeTranscriptFile("older-doc", "older.pdf", "application/pdf", "/project/older.pdf")),
                        ),
                    ) + texts("loaded", 120),
                    next = null,
                )
            } else {
                history(server, sessionID, cursor)
            }
        }
        store.send(Action.SessionMediaTapped)
        store.receive(Action.SessionMediaWindowResponse::class)
        val aggregate = setOf(
            mediaID("child-img"),
            mediaID("root-img"),
            "file:/child/media/clip.mp4",
            "file:/child/media/memo.m4a",
        )
        assertEquals(aggregate, store.state.sessionMediaWindow?.items?.map { it.id }?.toSet())
        assertTrue(store.state.sessionMediaWindow?.items?.none { it.id == "file:/child/secret.pdf" } == true)
        val windowBefore = store.state.sessionMediaWindow
        val savedBefore = storedWindow(h)!!
        assertEquals(1, SessionMedia.count(store.state, Filter.files))
        assertEquals(1, SessionMedia.count(store.state, Filter.links))

        store.send(Action.SessionMediaFilterPicked(Filter.files))
        assertEquals(Filter.files, store.state.sessionMediaFilter)
        store.send(Action.SessionMediaLoadMoreTapped)
        assertEquals(windowBefore, store.state.sessionMediaWindow)
        earlier.set(true)
        store.send(Action.SessionMediaLoadEarlierTapped)
        store.receive(Action.EarlierHistoryResponse::class)
        SessionTestSupport.settle()
        assertEquals(1, earlierRequests.value)
        assertEquals(2, SessionMedia.count(store.state, Filter.files))
        assertEquals(1, SessionMedia.count(store.state, Filter.links))
        assertEquals(windowBefore, store.state.sessionMediaWindow)
        assertEquals(savedBefore, storedWindow(h))
        store.send(Action.SessionMediaFilterPicked(Filter.links))
        assertEquals(1, SessionMedia.count(store.state, Filter.links))
        store.send(Action.SessionMediaFilterPicked(Filter.media))
        assertEquals(windowBefore, store.state.sessionMediaWindow)
        store.finish()
    }

    @Test fun mediaUsesTheWindowUnlessATurnIsUndone() {
        assertEquals(SessionMediaWindowMode.window, sessionMediaWindowMode(reverted = false, hasWindow = true, loading = false))
        assertEquals(SessionMediaWindowMode.window, sessionMediaWindowMode(reverted = false, hasWindow = true, loading = true))
        // A window scanned before the revert arrived is ignored.
        assertEquals(SessionMediaWindowMode.fallback, sessionMediaWindowMode(reverted = true, hasWindow = true, loading = false))
        assertEquals(SessionMediaWindowMode.loading, sessionMediaWindowMode(reverted = false, hasWindow = false, loading = true))
        assertEquals(SessionMediaWindowMode.fallback, sessionMediaWindowMode(reverted = false, hasWindow = false, loading = false))
    }
}
