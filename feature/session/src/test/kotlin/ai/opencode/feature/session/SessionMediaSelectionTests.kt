package ai.opencode.feature.session

import ai.opencode.core.dependencies.DependencyValues
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.store.TestStore
import ai.opencode.feature.media.ExportMetadataPolicy
import ai.opencode.feature.media.MAX_SHARE_ITEMS
import ai.opencode.feature.media.MediaExportError
import ai.opencode.feature.media.MediaExportItem
import ai.opencode.feature.media.MediaShareClient
import ai.opencode.feature.media.PhotoSaveClient
import ai.opencode.feature.media.SaveMessage
import ai.opencode.feature.session.SessionFeature.Action
import ai.opencode.feature.session.SessionFeature.State
import ai.opencode.feature.session.SessionMedia.Content
import ai.opencode.feature.session.SessionMedia.Filter
import ai.opencode.feature.session.SessionTestSupport.HapticsRecorder
import ai.opencode.feature.session.SessionTestSupport.Harness
import ai.opencode.feature.session.SessionTestSupport.eventuallyTrue
import ai.opencode.feature.session.SessionTestSupport.receive
import ai.opencode.feature.session.SessionTestSupport.sessionTest
import ai.opencode.feature.session.SessionTestSupport.settle
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeImageAttachment
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.model.OpenCodeTranscriptFile
import ai.opencode.server.model.OpenCodeTranscriptItem
import java.time.Instant
import java.util.Collections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionMediaSelectionTests {
    private val server = OpenCodeServer("https://fixture.invalid", "", "")
    private val dir = "/project"
    private val session = OpenCodeSession(
        id = "ses_media", serverTitle = "Media", projectID = "prj", directory = dir,
        updatedAt = Instant.ofEpochSecond(100),
    )

    private fun attachments(count: Int): List<OpenCodeTranscriptItem> = listOf(
        OpenCodeTranscriptItem.UserImages(
            "msg_images",
            List(count) { index ->
                OpenCodeImageAttachment("att-$index", byteArrayOf(index.toByte()), name = "photo-$index.png", mime = "image/png")
            },
        ),
    )

    private fun mediaItems(cached: List<OpenCodeTranscriptItem>): List<SessionMedia.Item> =
        SessionMedia.filtered(SessionMedia.collect(cached, dir), Filter.media)

    private fun Harness.mediaStore(
        cached: List<OpenCodeTranscriptItem>,
        haptics: HapticsRecorder,
        dependencies: DependencyValues.Builder.() -> Unit = {},
    ): TestStore<State, Action> {
        val state = state { State.session(server, session, cachedItems = cached).copy(sessionMediaFilter = Filter.media) }
        val store = store(state) {
            this[HapticsClient] = haptics.client
            dependencies()
        }
        store.exhaustive = false
        return store
    }

    @Test fun longPressEntersSelectionTogglesAndBackOrTabChangeClearsIt() = sessionTest { h ->
        val haptics = HapticsRecorder()
        val cached = attachments(3)
        val ids = mediaItems(cached).map { it.id }
        val store = h.mediaStore(cached, haptics)

        store.send(Action.SessionMediaItemLongPressed(ids[0]))
        assertEquals(listOf(ids[0]), store.state.sessionMediaSelection)
        assertEquals(listOf(Haptic.tap), haptics.log)

        store.send(Action.SessionMediaItemSelectionToggled(ids[1]))
        assertEquals(listOf(ids[0], ids[1]), store.state.sessionMediaSelection)
        store.send(Action.SessionMediaItemSelectionToggled(ids[1]))
        assertEquals(listOf(ids[0]), store.state.sessionMediaSelection)
        assertEquals(listOf(Haptic.tap, Haptic.selection, Haptic.selection), haptics.log)

        store.send(Action.SessionMediaSelectionCleared)
        assertTrue(store.state.sessionMediaSelection.isEmpty())
        store.send(Action.SessionMediaItemSelectionToggled(ids[1]))
        assertTrue("nothing starts selecting without a held tile", store.state.sessionMediaSelection.isEmpty())

        store.send(Action.SessionMediaItemLongPressed(ids[0]))
        store.send(Action.SessionMediaFilterPicked(Filter.files))
        assertTrue("a tab change leaves selection", store.state.sessionMediaSelection.isEmpty())
        store.send(Action.SessionMediaFilterPicked(Filter.media))
        store.send(Action.SessionMediaItemLongPressed(ids[0]))
        store.send(Action.SessionMediaTapped)
        assertTrue("opening Media starts clean", store.state.sessionMediaSelection.isEmpty())
        store.send(Action.SessionMediaItemLongPressed(ids[0]))
        store.send(Action.SessionMediaDismissed)
        assertTrue("closing clears selection", store.state.sessionMediaSelection.isEmpty())
        store.finish()
    }

    @Test fun selectionStopsAtFiftyItemsWithATooManyNotice() = sessionTest { h ->
        val haptics = HapticsRecorder()
        val cached = attachments(MAX_SHARE_ITEMS + 2)
        val items = mediaItems(cached)
        assertEquals(MAX_SHARE_ITEMS + 2, items.size)
        val store = h.mediaStore(cached, haptics)

        store.send(Action.SessionMediaItemLongPressed(items[0].id))
        for (item in items.subList(1, MAX_SHARE_ITEMS)) {
            store.send(Action.SessionMediaItemSelectionToggled(item.id))
        }
        assertEquals(MAX_SHARE_ITEMS, store.state.sessionMediaSelection.size)
        assertNull(store.state.sessionMediaNotice)

        val since = haptics.log.size
        store.send(Action.SessionMediaItemSelectionToggled(items[MAX_SHARE_ITEMS].id))
        assertEquals("the 51st item is refused", MAX_SHARE_ITEMS, store.state.sessionMediaSelection.size)
        assertEquals(SaveMessage.Failed(MediaExportError.TooMany), store.state.sessionMediaNotice)
        assertEquals(listOf(Haptic.error), haptics.log.drop(since))

        store.send(Action.SessionMediaItemLongPressed(items[MAX_SHARE_ITEMS].id))
        assertEquals(MAX_SHARE_ITEMS, store.state.sessionMediaSelection.size)
        assertEquals(SaveMessage.Failed(MediaExportError.TooMany), store.state.sessionMediaNotice)

        store.send(Action.SessionMediaSelectionCleared)
        assertTrue(store.state.sessionMediaSelection.isEmpty())
        assertNull("leaving selection dismisses the notice", store.state.sessionMediaNotice)

        store.send(Action.SessionMediaSelectionExportFinished(SaveMessage.Failed(MediaExportError.Denied)))
        assertEquals(SaveMessage.Failed(MediaExportError.Denied), store.state.sessionMediaNotice)
        store.send(Action.SessionMediaNoticeDismissed)
        assertNull(store.state.sessionMediaNotice)
        store.finish()
    }

    @Test fun shareAndSaveUseTheT1ClientsWithTheSanitizedPolicy() = sessionTest { h ->
        val haptics = HapticsRecorder()
        val cached = attachments(2) + listOf(
            OpenCodeTranscriptItem.UserFiles(
                "msg_files",
                listOf(OpenCodeTranscriptFile("memo", "memo.m4a", "audio/mp4", "$dir/media/memo.m4a")),
            ),
        )
        val items = mediaItems(cached)
        val images = items.filter { it.content is Content.Image }
        val audio = items.single { it.id == "file:$dir/media/memo.m4a" }
        assertTrue(SessionMedia.isShareable(audio))
        assertFalse(SessionMedia.isSavable(audio))
        assertTrue(images.all(SessionMedia::isSavable))

        val shared = Collections.synchronizedList(mutableListOf<List<MediaExportItem>>())
        val sharedPolicies = Collections.synchronizedList(mutableListOf<ExportMetadataPolicy>())
        val saved = Collections.synchronizedList(mutableListOf<MediaExportItem>())
        val savedPolicies = Collections.synchronizedList(mutableListOf<ExportMetadataPolicy>())
        val store = h.mediaStore(cached, haptics) {
            this[PhotoSaveClient] = PhotoSaveClient(save = { item, policy ->
                saved += item
                savedPolicies += policy
            })
            this[MediaShareClient] = MediaShareClient(share = { exports, policy ->
                shared += exports
                sharedPolicies += policy
            })
        }

        store.send(Action.SessionMediaItemLongPressed(images[0].id))
        store.send(Action.SessionMediaItemSelectionToggled(images[1].id))
        store.send(Action.SessionMediaSelectionShareTapped(images))
        eventuallyTrue { shared.isNotEmpty() }
        assertEquals(listOf("photo-0.png", "photo-1.png"), shared.first().map { it.name }.sorted())
        assertEquals(listOf(ExportMetadataPolicy.Sanitized), sharedPolicies)
        store.send(Action.SessionMediaSelectionShareTapped(emptyList()))
        settle()
        assertEquals(1, shared.size)

        // Audio is in the selection too, but Save only hands Photos the images.
        store.send(Action.SessionMediaItemSelectionToggled(audio.id))
        assertEquals(3, store.state.sessionMediaSelection.size)
        store.send(Action.SessionMediaSelectionSaveTapped(images + audio))
        store.receive(Action.SessionMediaSelectionExportFinished(SaveMessage.Saved)) {
            it.copy(sessionMediaNotice = SaveMessage.Saved)
        }
        assertEquals(2, saved.size)
        assertEquals(listOf(ExportMetadataPolicy.Sanitized, ExportMetadataPolicy.Sanitized), savedPolicies)
        assertEquals(SaveMessage.Saved, store.state.sessionMediaNotice)
        assertEquals(Haptic.success, haptics.log.last())

        store.send(Action.SessionMediaSelectionExportFinished(SaveMessage.Failed(MediaExportError.Denied)))
        assertEquals(SaveMessage.Failed(MediaExportError.Denied), store.state.sessionMediaNotice)
        assertEquals(Haptic.error, haptics.log.last())
        store.finish()
    }

    @Test fun aShareThatFailsShowsItsErrorNotice() = sessionTest { h ->
        val haptics = HapticsRecorder()
        val cached = attachments(1)
        val image = mediaItems(cached).single()
        val store = h.mediaStore(cached, haptics) {
            this[MediaShareClient] = MediaShareClient(share = { _, _ -> throw MediaExportError.NoApp })
        }
        store.send(Action.SessionMediaItemLongPressed(image.id))
        store.send(Action.SessionMediaSelectionShareTapped(listOf(image)))
        store.receive(Action.SessionMediaSelectionExportFinished(SaveMessage.Failed(MediaExportError.NoApp))) {
            it.copy(sessionMediaNotice = SaveMessage.Failed(MediaExportError.NoApp))
        }
        assertEquals(SaveMessage.Failed(MediaExportError.NoApp), store.state.sessionMediaNotice)
        assertEquals(Haptic.error, haptics.log.last())
        store.finish()
    }
}
