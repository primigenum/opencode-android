package ai.opencode.feature.transcript.user

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.core.ui.OpenCodeAppTheme
import ai.opencode.feature.transcript.TranscriptEntry
import ai.opencode.server.model.OpenCodePromptSource
import ai.opencode.server.model.OpenCodeTranscriptItem
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * The inner glow half (`AgentMessageReveal`, `TranscriptAgentMessageReveal`,
 * `TranscriptUserMessage.isFromAgent`).
 */
class AgentRevealAndOrbModelTests {
    // MARK: Inner glow

    @Test fun onlyAgentsMessagesReveal() {
        fun message(text: String, source: OpenCodePromptSource? = null) =
            TranscriptUserMessage(id = "msg", text = text, images = emptyList(), files = emptyList(), pending = null, source = source)
        // The header line, then the JSON body.
        val voice = "Voice delegation. The user is on a voice call with a voice agent, which hands their requests to you.\n" +
            """{"instruction":"check the build","transcript_delta":["user: check the build"]}"""
        assertTrue(message(voice).isFromAgent)
        assertTrue(message("Rerun the tests", source = OpenCodePromptSource.Session("ses_other")).isFromAgent)
        assertTrue(message("Audit the spacing", source = OpenCodePromptSource.ParentAgent).isFromAgent)
        assertFalse(message("Typed or dictated on this phone").isFromAgent)

        val entry = TranscriptEntry.UserGroup(
            groupID = "msg_forwarded",
            items = listOf(OpenCodeTranscriptItem.UserText(id = "msg_forwarded", text = "Rerun the tests", source = OpenCodePromptSource.Session("ses_other"))),
            startsTurn = true,
        )
        assertEquals(true, TranscriptUserMessage.from(entry)?.isFromAgent)
    }

    @Test fun onlyAnotherSessionsMessagesCarryThePersistentLabel() {
        fun message(source: OpenCodePromptSource? = null) =
            TranscriptUserMessage(id = "msg", text = "Hello", images = emptyList(), files = emptyList(), pending = null, source = source)
        assertTrue(message(source = OpenCodePromptSource.Session("ses_other")).isFromAnotherSession)
        assertFalse(message(source = OpenCodePromptSource.ParentAgent).isFromAnotherSession)
        assertFalse(message().isFromAnotherSession)

        val entry = TranscriptEntry.UserGroup(
            groupID = "msg_origin",
            items = listOf(OpenCodeTranscriptItem.UserText(id = "msg_origin", text = "Hello", source = OpenCodePromptSource.Session("ses_other"))),
            startsTurn = true,
        )
        assertEquals(true, TranscriptUserMessage.from(entry)?.isFromAnotherSession)
    }

    @Test fun revealRisesDecaysAndEndsOnThePlainBubble() {
        val peak = AgentMessageReveal.frame(AgentMessageReveal.rise)
        assertTrue(peak.light > 0.99)
        assertEquals(0.0, AgentMessageReveal.frame(0.0).body, 0.0)
        assertTrue(AgentMessageReveal.frame(0.4).light < 0.5)
        assertTrue(abs(AgentMessageReveal.duration - 1.39) < 0.02)
        assertEquals(AgentMessageReveal.Frame.rest, AgentMessageReveal.frame(AgentMessageReveal.duration))
        // The light eases to exactly nothing before the reveal ends.
        assertTrue(AgentMessageReveal.frame(AgentMessageReveal.duration - 0.001).light < 0.001)
    }

    @Test fun reduceMotionRevealOnlyFades() {
        var t = 0.0
        while (t < AgentMessageReveal.duration) {
            val frame = AgentMessageReveal.frame(t, reduceMotion = true)
            assertEquals(0.0, frame.light, 0.0)
            assertEquals(AgentMessageReveal.frame(t).body, frame.body, 0.0)
            t += 0.05
        }
    }

    @Test fun arrivalsAreRecordedOnce() {
        val reveal = TranscriptAgentMessageReveal()
        assertTrue(reveal.arrive("msg", 10.0))
        assertFalse(reveal.arrive("msg", 20.0))
        assertEquals(10.0, reveal.arrival("msg")!!, 0.0)
        assertNull(reveal.arrival("other"))
    }

    // analyticalInnerGlowShaderMatchesExponentialFalloffAndCorners: dropped. It samples the Metal
    // `agentMessageRevealGlow` shader through a CPU reference; Android's port is an AGSL
    // `RuntimeShader`, which only a device's GPU can evaluate (not a JVM unit test).
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SessionOriginLabelTests {
    @get:Rule val isolation = TestIsolationRule()

    private fun shownTexts(message: TranscriptUserMessage): List<String> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val view = ComposeView(activity)
        activity.setContentView(view)
        try {
            view.setContent { OpenCodeAppTheme { TranscriptUserMessageView(message = message) } }
            val main = shadowOf(Looper.getMainLooper())
            repeat(10) {
                main.idleFor(Duration.ofMillis(16))
                main.idle()
            }
            val root = view.getChildAt(0) as? RootForTest
            assertNotNull("Compose root is attached", root)
            return root!!.semanticsOwner
                .getAllSemanticsNodes(mergingEnabled = false)
                .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                .map { it.text }
        } finally {
            view.disposeComposition()
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun message(source: OpenCodePromptSource?) = TranscriptUserMessage(
        id = "msg_origin",
        text = "Hola, es una prueba.",
        images = emptyList(),
        files = emptyList(),
        pending = null,
        source = source,
    )

    @Test fun anotherSessionsMessageShowsThePersistentLabelInHistory() {
        val texts = shownTexts(message(OpenCodePromptSource.Session("ses_d9337e568ffeTFU2tB5DKBwCwv")))
        assertTrue(texts.toString(), texts.contains("From Another Session"))
        assertTrue(texts.toString(), texts.contains("Hola, es una prueba."))
    }

    @Test fun ownMessageHasNoSessionOriginLabel() {
        val texts = shownTexts(message(null))
        assertFalse(texts.toString(), texts.contains("From Another Session"))
        assertTrue(texts.toString(), texts.contains("Hola, es una prueba."))
    }

    @Test fun parentAgentMessageHasNoSessionOriginLabel() {
        val texts = shownTexts(message(OpenCodePromptSource.ParentAgent))
        assertFalse(texts.toString(), texts.contains("From Another Session"))
        assertTrue(texts.toString(), texts.contains("Hola, es una prueba."))
    }
}
