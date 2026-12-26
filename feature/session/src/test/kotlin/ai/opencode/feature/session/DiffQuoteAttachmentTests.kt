package ai.opencode.feature.session

import ai.opencode.core.dependencies.UuidClient
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.feature.media.DiffDocument
import ai.opencode.feature.session.SessionFeature.Action
import ai.opencode.feature.session.SessionTestSupport.HapticsRecorder
import ai.opencode.feature.session.SessionTestSupport.LockIsolated
import ai.opencode.feature.session.SessionTestSupport.append
import ai.opencode.feature.session.SessionTestSupport.eventuallyTrue
import ai.opencode.feature.session.SessionTestSupport.sessionTest
import ai.opencode.feature.session.SessionTestSupport.testSession
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.model.OpenCodePendingRequests
import ai.opencode.server.model.OpenCodeQuote
import ai.opencode.server.model.PromptContext
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Test

class DiffQuoteAttachmentTests {
    private data class Captured(val sessionID: String, val text: String, val quotes: List<OpenCodeQuote>, val messageID: String)

    @Test
    fun diffQuoteAttachesCommentsRemovesAndTravelsWithTheSend() = sessionTest { h ->
        val document = DiffDocument.parse("@@ -1,2 +1,2 @@\n ctx\n-old\n+new\n")
        val lineQuote = document.quoteText("src/A.kt", 3..3)!!
        val rangeQuote = document.quoteText("src/A.kt", 2..3)!!
        assertEquals("src/A.kt:2\n+new", lineQuote)
        assertEquals("src/A.kt:2\n-old\n+new", rangeQuote)

        val session = testSession()
        val haptics = HapticsRecorder()
        val captures = LockIsolated<List<Captured>>(emptyList())
        val store = h.store(h.makeState(session = session, draft = "Explain this")) {
            this[HapticsClient] = haptics.client
            this[UuidClient] = UuidClient.incrementing()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                sendPrompt = { _, sessionID, text, _, _, messageID, _ ->
                    captures.append(Captured(sessionID, text, PromptContext.quotes.current(), messageID))
                },
                waitForIdle = { _, _ -> },
                getSession = { _, _ -> session },
                transcript = { _, _, _ -> emptyList() },
                familyPendingRequests = { _, _, _ -> OpenCodePendingRequests(permissions = emptyList()) },
                pendingInputs = { _, _ -> emptyList() },
            )
        }
        store.exhaustive = false

        store.send(Action.QuoteTextTapped(lineQuote))
        store.send(Action.QuoteTextTapped(rangeQuote))
        val first = store.state.pendingQuotes[0]
        val second = store.state.pendingQuotes[1]
        assertEquals(UUID(0, 0).toString(), first.id)
        assertEquals(lineQuote, first.text)
        assertEquals(rangeQuote, second.text)

        store.send(Action.quoteCommented(first.id, "  Why this change?  "))
        store.send(Action.quoteRemoved(second.id))
        assertEquals(listOf(first.copy(comment = "Why this change?")), store.state.pendingQuotes)
        assertEquals(listOf(Haptic.tap, Haptic.tap), haptics.log)

        store.send(Action.SendTapped)
        eventuallyTrue("The send reaches the client with the diff quote") { captures.value.isNotEmpty() }
        val captured = captures.value.single()
        assertEquals(session.id, captured.sessionID)
        assertEquals("Explain this", captured.text)
        assertEquals(listOf(OpenCodeQuote(text = lineQuote, comment = "Why this change?")), captured.quotes)
        store.skipInFlightEffects()
    }
}
