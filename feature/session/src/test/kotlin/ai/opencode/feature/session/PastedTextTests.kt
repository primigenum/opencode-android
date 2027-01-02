package ai.opencode.feature.session

import ai.opencode.core.dependencies.DependencyValues
import ai.opencode.core.dependencies.PasteboardClient
import ai.opencode.core.dependencies.UuidClient
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.store.TestStore
import ai.opencode.feature.composer.ComposerPersistence
import ai.opencode.feature.composer.ComposerPersistenceStorage
import ai.opencode.feature.composer.ComposerQuote
import ai.opencode.feature.composer.UndoSnapshot
import ai.opencode.feature.session.SessionFeature.Action
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import ai.opencode.feature.session.SessionTestSupport.Harness
import ai.opencode.feature.session.SessionTestSupport.HapticsRecorder
import ai.opencode.feature.session.SessionTestSupport.LockIsolated
import ai.opencode.feature.session.SessionTestSupport.append
import ai.opencode.feature.session.SessionTestSupport.receive
import ai.opencode.feature.session.SessionTestSupport.sessionTest
import ai.opencode.feature.transcript.TranscriptEntry
import ai.opencode.feature.transcript.user.TranscriptUserMessage
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeDelivery
import ai.opencode.server.model.OpenCodeOutgoingAttachment
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.model.OpenCodeTranscriptFile
import ai.opencode.server.model.OpenCodeTranscriptItem
import ai.opencode.server.model.PastedText
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.time.Duration.Companion.seconds

private val pasteServer = OpenCodeServer(url = "http://localhost:4096", username = "", password = "")
private val pasteSession = OpenCodeSession(id = "ses_1", serverTitle = "Paste", projectID = "p", directory = "/project", updatedAt = Instant.EPOCH)

/** A big paste's summary is computed once, when it's pasted. */
class PastedTextOnceTests {
    @Test fun aMessageTakesPasteAttachmentsUntilRequestDockBMakesTheComposerAnAnswer() = sessionTest { h ->
        val state = h.state { SessionFeature.State.session(server = pasteServer, session = pasteSession, cachedItems = emptyList()) }
        assertFalse(state.isAnsweringRequest)
        assertTrue(state.takesPasteAttachments)
        val answering = h.state { state.beginAnswering() }
        assertFalse("A paste never becomes part of an answer", answering.takesPasteAttachments)
    }
}

/** Send → server echo → card: what the app posts is what V2 stores, and what it reads back renders as the same card. */
class PastedTextRoundTripTests {
    private val log = (1..30).joinToString("\n") { "2026-10-09 12:00:${"%02d".format(it)} worker[$it] retrying upload" }

    @Test fun theComposersRowsMatchTheEcho() {
        val paste = PastedText.attachment(log)
        val image = OpenCodeOutgoingAttachment(data = byteArrayOf(0x89.toByte(), 0x50), mime = "image/png")
        // Indices count images too, as the server's files do, so the card keeps its ID.
        assertEquals(
            listOf(OpenCodeTranscriptFile(id = "msg_1-file-inline-1", name = "Pasted Text", mime = "text/plain", text = log)),
            SessionFeature.inlineFiles("msg_1", listOf(image, paste)),
        )
    }
}

class PastedTextOutboxTests {
    private val log = (1..20).joinToString("\n") { "frame $it" }

    private fun Harness.store(state: SessionFeature.State, sent: LockIsolated<List<List<OpenCodeOutgoingAttachment>>>): TestStore<SessionFeature.State, Action> {
        val store = store(state) {
            this[UuidClient] = UuidClient.incrementing()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                sendPrompt = { _, _, _, attachments, _, _, _ -> sent.append(attachments) },
                waitForIdle = { _, _ -> awaitCancellation() },
                transcript = { _, _, _ -> emptyList() },
                pendingInputs = { _, _ -> emptyList() },
                message = { _, _, _ -> throw OpenCodeClientError(message = "Missing", statusCode = 404) },
            )
        }
        store.exhaustive = false
        return store
    }

    @Test fun anIdleSendShowsTheCardAndPostsTheWholeText() = sessionTest { h ->
        val sent = LockIsolated(listOf<List<OpenCodeOutgoingAttachment>>())
        val state = h.state { SessionFeature.State.session(server = pasteServer, session = pasteSession, cachedItems = emptyList()).withDraft("Why?") }
        val store = h.store(state, sent)

        store.send(Action.attachmentAdded(PastedText.attachment(log)))
        store.send(Action.SendTapped)

        val id = store.state.items.lastOrNull()?.id ?: ""
        assertTrue(id.startsWith("msg_"))
        assertEquals(
            listOf(
                OpenCodeTranscriptItem.UserFiles(
                    id = "$id-files",
                    files = listOf(OpenCodeTranscriptFile(id = "$id-file-inline-0", name = "Pasted Text", mime = "text/plain", text = log)),
                ),
                OpenCodeTranscriptItem.UserText(id = id, text = "Why?"),
            ),
            store.state.items,
        )
        assertTrue(store.state.pendingAttachments.isEmpty())
        store.receive(Action.PromptAdmitted::class, timeout = 2.seconds)
        assertEquals(listOf(listOf(log)), sent.value.map { list -> list.map { it.pastedText } })
        h.skipInFlightEffects()
    }

    @Test fun aSteeringSendKeepsItsCardWhilePending() = sessionTest { h ->
        val sent = LockIsolated(listOf<List<OpenCodeOutgoingAttachment>>())
        val state = h.state {
            SessionFeature.State.session(
                server = pasteServer,
                session = pasteSession,
                cachedItems = listOf(OpenCodeTranscriptItem.UserText(id = "msg_earlier", text = "Earlier")),
            ).copy(isExternallyActive = true)
        }
        val store = h.store(state, sent)

        store.send(Action.attachmentAdded(PastedText.attachment(log)))
        store.send(Action.SendTapped)

        val pending = store.state.queuedInputRows.firstOrNull()?.let { TranscriptUserMessage.from(it) }
        assertEquals(listOf(log), pending?.files?.map { it.text })
        assertEquals(OpenCodeDelivery.Steer, pending?.pending)
        h.skipInFlightEffects()
    }
}

/** Past 12 lines a user bubble shows 8 and Show More; copying still copies all of it. */
class UserBubbleFoldTests {
    private fun lines(count: Int) = (1..count).joinToString("\n") { "Line $it" }

    @Test fun copyingASentUserMessageCopiesItsFullText() = sessionTest { h ->
        val foldedText = lines(30)
        val entries = TranscriptEntry.build(
            listOf(
                OpenCodeTranscriptItem.UserText(id = "msg_1", text = "Check the upload retry schedule."),
                OpenCodeTranscriptItem.UserFiles(
                    id = "msg_2-files",
                    files = listOf(OpenCodeTranscriptFile(id = "msg_2-file-0", name = "Pasted Text", mime = "text/plain", text = "stack trace")),
                ),
                OpenCodeTranscriptItem.UserText(id = "msg_2", text = foldedText),
            ),
        )
        val messages = entries.mapNotNull { TranscriptUserMessage.from(it) }
        assertEquals(listOf("Check the upload retry schedule.", foldedText), messages.map { it.displayText })
        assertEquals(1, messages.last().files.size)

        val copied = LockIsolated(listOf<String>())
        val haptics = HapticsRecorder()
        val store = h.store(h.state { SessionFeature.State.session(server = pasteServer, session = pasteSession.copy(serverTitle = "Copy"), cachedItems = emptyList()) }) {
            this[PasteboardClient] = PasteboardClient(setURL = {}, setString = { copied.append(it) })
            this[HapticsClient] = haptics.client
        }

        for (message in messages) store.send(Action.CopyTextTapped(message.displayText))
        store.finish()
        assertEquals(listOf("Check the upload retry schedule.", foldedText), copied.value)
        assertEquals("Each copy plays .tap", listOf("tap", "tap"), haptics.log.map { it.name })
    }
}

class PastedTextEditingTests {
    private val original = (1..15).joinToString("\n") { "line $it" }
    private val pasteID = "00000000-0000-0000-0000-000000000111"

    @Test fun editingReplacesInPlaceWithFreshIDNormalizesLineEndingsAndKeepsNeighbours() = sessionTest { h ->
        val before = OpenCodeOutgoingAttachment(id = "00000000-0000-0000-0000-000000000101", data = byteArrayOf(1), mime = "image/png")
        val paste = PastedText.attachment(original, id = pasteID).let {
            OpenCodeOutgoingAttachment(
                id = it.id, data = it.data, mime = it.mime, name = it.name,
                pastedText = it.pastedText, pasted = it.pasted, mediaHash = "stale-hash", byteCount = 999,
            )
        }
        val after = OpenCodeOutgoingAttachment(id = "00000000-0000-0000-0000-000000000102", data = byteArrayOf(2), mime = "image/png")
        val quote = ComposerQuote(id = "q1", text = "quoted line", comment = "note")
        val state = h.state {
            SessionFeature.State.session(server = pasteServer, session = pasteSession, cachedItems = emptyList())
                .withPendingAttachments(listOf(before, paste, after))
                .withPendingQuotes(listOf(quote))
        }
        val store = h.store(state) { this[UuidClient] = UuidClient.incrementing() }
        store.exhaustive = false

        store.send(Action.pastedTextUpdated(pasteID, "short\r\nedit\rnow"))

        val attachments = store.state.pendingAttachments
        assertEquals(3, attachments.size)
        assertEquals(before, attachments[0])
        assertEquals(after, attachments[2])
        assertNotEquals(pasteID, attachments[1].id)
        assertEquals("short\nedit\nnow", attachments[1].pastedText)
        assertEquals(3, attachments[1].pasted?.lineCount)
        assertNull(attachments[1].mediaHash)
        assertNull(attachments[1].byteCount)
        assertEquals(listOf(quote), store.state.pendingQuotes)
    }

    @Test fun savingUnchangedTextAndMissingOrNonPastedAttachmentsAreNoOps() = sessionTest { h ->
        val paste = PastedText.attachment(original, id = pasteID)
        val image = OpenCodeOutgoingAttachment(id = "00000000-0000-0000-0000-000000000102", data = byteArrayOf(1), mime = "image/png")
        val state = h.state {
            SessionFeature.State.session(server = pasteServer, session = pasteSession, cachedItems = emptyList())
                .withPendingAttachments(listOf(paste, image))
        }
        val store = h.store(state) { this[UuidClient] = UuidClient.incrementing() }

        store.send(Action.pastedTextUpdated(pasteID, original.replace("\n", "\r\n")))
        store.send(Action.pastedTextUpdated("00000000-0000-0000-0000-000000000999", "new"))
        store.send(Action.pastedTextUpdated(image.id, "new"))
        store.finish()
        assertEquals(listOf(paste, image), store.state.pendingAttachments)
    }

    @Test fun clearingAllTextRemovesTheAttachment() = sessionTest { h ->
        val paste = PastedText.attachment(original, id = pasteID)
        val image = OpenCodeOutgoingAttachment(id = "00000000-0000-0000-0000-000000000102", data = byteArrayOf(1), mime = "image/png")
        val state = h.state {
            SessionFeature.State.session(server = pasteServer, session = pasteSession, cachedItems = emptyList())
                .withPendingAttachments(listOf(paste, image))
        }
        val store = h.store(state)
        store.send(Action.pastedTextUpdated(pasteID, "")) { it.withPendingAttachments(listOf(image)) }
        store.finish()
    }

    @Test fun editingWhileParkedUpdatesParkedDraftAndClearsUndoSnapshot() = sessionTest { h ->
        val paste = PastedText.attachment(original, id = pasteID)
        val snapshot = UndoSnapshot(restoredDraft = "why?", attachmentIDs = setOf(UUID.fromString(pasteID)))
        val state = h.state {
            SessionFeature.State.session(server = pasteServer, session = pasteSession, cachedItems = emptyList())
                .withDraft("why?")
                .withPendingAttachments(listOf(paste))
                .withUndoSnapshot(snapshot)
                .beginAnswering()
        }
        val store = h.store(state) { this[UuidClient] = UuidClient.incrementing() }
        store.exhaustive = false

        store.send(Action.pastedTextUpdated(pasteID, "updated while parked"))

        val parked = store.state.parkedComposer
        assertNotNull(parked)
        assertEquals(listOf("updated while parked"), parked?.attachments?.map { it.pastedText })
        assertNull(parked?.undoSnapshot)
        assertTrue(store.state.pendingAttachments.isEmpty())

        val newID = parked!!.attachments.single().id
        store.send(Action.pastedTextUpdated(newID, ""))
        assertEquals(emptyList<OpenCodeOutgoingAttachment>(), store.state.parkedComposer?.attachments)
    }

    @Test fun editingIsRejectedWhileWaitingForUploadsOrWhenRemoved() = sessionTest { h ->
        val paste = PastedText.attachment(original, id = pasteID)
        val waiting = h.state {
            SessionFeature.State.session(server = pasteServer, session = pasteSession, cachedItems = emptyList())
                .withPendingAttachments(listOf(paste))
                .withSendAfterUploads(OpenCodeDelivery.Steer)
        }
        val testStore = h.store(waiting) { this[UuidClient] = UuidClient.incrementing() }
        testStore.send(Action.pastedTextUpdated(pasteID, "changed"))
        testStore.finish()

        val deps = DependencyValues.testing().update { this[UuidClient] = UuidClient.incrementing() }
        val reducer = DependencyValues.withValues(deps) { SessionFeature() }
        fun syncStore(initial: SessionFeature.State, dropActions: Boolean = false) = object : ai.opencode.core.store.StoreOf<SessionFeature.State, Action> {
            override var state: SessionFeature.State = initial
            override val states = kotlinx.coroutines.flow.flowOf(initial)
            override fun send(action: Action) {
                if (!dropActions) state = DependencyValues.withValues(deps) { reducer.reduce(state, action).state }
            }
        }

        val waitingStore = syncStore(waiting)
        assertFalse(applyPastedTextEdit(pasteID, "changed", waitingStore))
        assertFalse(applyPastedTextEdit("00000000-0000-0000-0000-000000000999", "changed", waitingStore))

        val editable = waiting.withSendAfterUploads(null)
        assertFalse(applyPastedTextEdit(pasteID, "changed", syncStore(editable, dropActions = true)))

        val editableStore = syncStore(editable)
        assertTrue(applyPastedTextEdit(pasteID, original, editableStore))
        assertEquals(pasteID, editableStore.state.pendingAttachments.single().id)
        assertTrue(applyPastedTextEdit(pasteID, "changed", editableStore))
        assertEquals("changed", editableStore.state.pendingAttachments.single().pastedText)
        assertNotEquals(pasteID, editableStore.state.pendingAttachments.single().id)
    }

    @Test fun editedPastePersistsWithFreshBlobAcrossReload() = sessionTest { h ->
        val dir = Files.createTempDirectory("pasted-edit-persist").toFile()
        try {
            val storage = ComposerPersistenceStorage.live(dir)
            val first = ComposerPersistence.make(storage, debounce = 60.seconds)
            val paste = PastedText.attachment(original, id = pasteID)
            val state = h.state {
                SessionFeature.State.session(server = pasteServer, session = pasteSession, cachedItems = emptyList())
            }
            val store = h.store(state) {
                this[UuidClient] = UuidClient.incrementing()
                this[ComposerPersistence] = first
            }
            store.exhaustive = false

            store.send(Action.attachmentAdded(paste))
            first.flush()
            assertNotNull(storage.readAttachment(UUID.fromString(pasteID)))

            // Same line count and byte length as original, still persisted under a fresh ID.
            val sameSize = original.replace("line 1\n", "LINE 1\n")
            store.send(Action.pastedTextUpdated(pasteID, sameSize))
            first.flush()

            val updated = store.state.pendingAttachments.single()
            assertNotEquals(pasteID, updated.id)
            val reloaded = ComposerPersistence.make(ComposerPersistenceStorage.live(dir), debounce = 60.seconds)
            val restored = reloaded.loadDraft(pasteServer.persistenceID, pasteSession.id)
            assertEquals(listOf(updated), restored?.draft?.attachments)
            assertNull(storage.readAttachment(UUID.fromString(pasteID)))
            assertTrue(storage.readAttachment(UUID.fromString(updated.id))!!.contentEquals(updated.data))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun sendingAfterEditingPostsTheEditedText() = sessionTest { h ->
        val sent = LockIsolated(listOf<List<OpenCodeOutgoingAttachment>>())
        val paste = PastedText.attachment(original, id = pasteID).let {
            OpenCodeOutgoingAttachment(
                id = it.id, data = it.data, mime = it.mime, name = it.name,
                pastedText = it.pastedText, pasted = it.pasted, mediaHash = "stale-hash",
            )
        }
        val state = h.state {
            SessionFeature.State.session(server = pasteServer, session = pasteSession, cachedItems = emptyList())
                .withPendingAttachments(listOf(paste))
        }
        val store = h.store(state) {
            this[UuidClient] = UuidClient.incrementing()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                sendPrompt = { _, _, _, attachments, _, _, _ -> sent.append(attachments) },
                waitForIdle = { _, _ -> awaitCancellation() },
                transcript = { _, _, _ -> emptyList() },
                pendingInputs = { _, _ -> emptyList() },
                message = { _, _, _ -> throw OpenCodeClientError(message = "Missing", statusCode = 404) },
            )
        }
        store.exhaustive = false

        val edited = "edited prompt\nwith fresh bytes"
        store.send(Action.pastedTextUpdated(pasteID, edited))
        store.send(Action.SendTapped)
        store.receive(Action.PromptAdmitted::class, timeout = 2.seconds)

        val posted = sent.value.single().single()
        assertEquals(edited, posted.pastedText)
        assertNull(posted.mediaHash)
        assertEquals("data:text/plain;base64," + Base64.getEncoder().encodeToString(edited.toByteArray()), posted.promptURI)
        h.skipInFlightEffects()
    }
}
