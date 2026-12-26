package ai.opencode.server.live

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.TestClock
import ai.opencode.core.dependencies.withDependenciesSuspending
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServerEvent
import ai.opencode.server.model.OpenCodeDelivery
import ai.opencode.server.testing.WireFixture
import ai.opencode.server.testing.WireFixture.Reply
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * A-4a durable stream identity: optional envelope `id` plus `durable.{aggregateID,seq,version}`
 * decoded apart from `data`, and the stream cursor that drops duplicates and reports gaps per
 * aggregate without assuming server replay.
 */
class DurableEventStreamTests {
    @get:Rule val isolation = TestIsolationRule()

    /** The envelope's durable identity is read out of the frame, never from the event's `data`. */
    @Test
    fun envelopeIdentityIsSeparateFromTheEventPayload() {
        val text = """{"id":"evt_9","type":"shell.exited","data":{"id":"sh_1"},"durable":{"aggregateID":"ses_a","seq":4,"version":2}}"""
        val frame = decodeStreamFrameEnvelope(text)
        assertEquals(OpenCodeServerEvent.ShellEnded("sh_1"), frame?.event)
        assertEquals(DurableEventIdentity(id = "evt_9", aggregateID = "ses_a", seq = 4, version = 2), frame?.durable)
        assertEquals(OpenCodeServerEvent.ShellEnded("sh_1"), decodeStreamFrame(text))
    }

    /** The captured V2 durable frame still decodes its event, and reports its identity. */
    @Test
    fun capturedDurableFrameDecodesItsEventAndIdentity() {
        val text = """{"id":"evt_1","created":1791607104311,"type":"session.inbox.enqueued","location":{"directory":"/tmp/demo"},"data":{"inboxID":"msg_ABC123","sessionID":"ses_demo","item":{"type":"user","payload":{"text":"hello there","metadata":{"displayText":"hi"}},"delivery":"queue"}},"durable":{"aggregateID":"ses_demo","seq":1,"version":1}}"""
        val frame = decodeStreamFrameEnvelope(text)
        val enqueued = frame?.event as? OpenCodeServerEvent.InputEnqueued
        assertEquals("ses_demo", enqueued?.sessionID)
        assertEquals("msg_ABC123", enqueued?.input?.id)
        assertEquals(OpenCodeDelivery.Queue, enqueued?.input?.delivery)
        assertEquals(DurableEventIdentity(id = "evt_1", aggregateID = "ses_demo", seq = 1, version = 1), frame?.durable)
    }

    /** Ephemeral frames carry no identity; a malformed `durable` drops only the identity, not `data`. */
    @Test
    fun ephemeralAndMalformedDurableEnvelopes() {
        val ephemeral = decodeStreamFrameEnvelope("""{"type":"server.connected","data":{}}""")
        assertEquals(OpenCodeServerEvent.Connected, ephemeral?.event)
        assertNull(ephemeral?.durable)

        val malformed = decodeStreamFrameEnvelope(
            """{"id":"evt_1","type":"session.execution.started","data":{"sessionID":"ses_a"},"durable":{"aggregateID":"ses_a","seq":"one"}}""",
        )
        assertEquals(OpenCodeServerEvent.ExecutionStarted("ses_a"), malformed?.event)
        assertNull(malformed?.durable)

        // A `durable` with no `seq` or a non-string `aggregateID` is ignored the same way.
        val missingSeq = decodeStreamFrameEnvelope(
            """{"type":"session.execution.started","data":{"sessionID":"ses_a"},"durable":{"aggregateID":"ses_a"}}""",
        )
        assertEquals(OpenCodeServerEvent.ExecutionStarted("ses_a"), missingSeq?.event)
        assertNull(missingSeq?.durable)
    }

    /** An unhandled type still reports its durable identity (so the cursor advances) without an event. */
    @Test
    fun unhandledDurableFramesReportTheirIdentityWithoutAnEvent() {
        val frame = decodeStreamFrameEnvelope(
            """{"id":"evt_2","type":"future.unknown.event","data":{"sessionID":"ses_a"},"durable":{"aggregateID":"ses_a","seq":2}}""",
        )
        assertNull(frame?.event)
        assertEquals(DurableEventIdentity(id = "evt_2", aggregateID = "ses_a", seq = 2, version = null), frame?.durable)
    }

    /**
     * One stream: per-aggregate cursor advances, duplicate/old frames are dropped before they
     * reach the app, ephemeral frames pass through untouched, and a gap emits [DurableGap]
     * instead of applying the frame after the hole (no replay is assumed).
     */
    @Test
    fun durableFramesTrackEachAggregateAndReplaceGapsWithDurableGap() = runBlocking(Dispatchers.Default) {
        val fixture = WireFixture {
            Reply.Open(
                200,
                sse(
                    """data: {"type":"server.connected","data":{}}""",
                    """data: {"id":"evt_a1","type":"session.execution.started","data":{"sessionID":"ses_a"},"durable":{"aggregateID":"ses_a","seq":1,"version":1}}""",
                    """data: {"id":"evt_a1","type":"session.execution.started","data":{"sessionID":"ses_wrong"},"durable":{"aggregateID":"ses_a","seq":1,"version":1}}""",
                    """data: {"id":"evt_a0","type":"session.execution.started","data":{"sessionID":"ses_wrong"},"durable":{"aggregateID":"ses_a","seq":0,"version":1}}""",
                    """data: {"type":"session.execution.started","data":{"sessionID":"ses_ephemeral"}}""",
                    """data: {"id":"evt_a2","type":"session.execution.succeeded","data":{"sessionID":"ses_a"},"durable":{"aggregateID":"ses_a","seq":2,"version":1}}""",
                    """data: {"id":"evt_b1","type":"session.execution.started","data":{"sessionID":"ses_b"},"durable":{"aggregateID":"ses_b","seq":1,"version":1}}""",
                    """data: {"id":"evt_a5","type":"session.execution.started","data":{"sessionID":"ses_a"},"durable":{"aggregateID":"ses_a","seq":5,"version":1}}""",
                    """data: {"id":"evt_a6","type":"session.execution.succeeded","data":{"sessionID":"ses_a"},"durable":{"aggregateID":"ses_a","seq":6,"version":1}}""",
                    """data: {"id":"evt_b2","type":"future.unknown.event","data":{"sessionID":"ses_b"},"durable":{"aggregateID":"ses_b","seq":2,"version":1}}""",
                    """data: {"id":"evt_b3","type":"session.execution.succeeded","data":{"sessionID":"ses_b"},"durable":{"aggregateID":"ses_b","seq":3,"version":1}}""",
                ),
            )
        }
        try {
            val received = Channel<OpenCodeServerEvent>(Channel.UNLIMITED)
            val collector = launch(Dispatchers.Default) {
                withDependenciesSuspending({ this[Clock] = TestClock() }) {
                    OpenCodeClient.liveValue.events(fixture.server).collect { received.send(it) }
                }
            }
            val events = withTimeout(5_000) { List(8) { received.receive() } }
            assertEquals(
                listOf(
                    OpenCodeServerEvent.Connected,
                    OpenCodeServerEvent.ExecutionStarted("ses_a"),
                    OpenCodeServerEvent.ExecutionStarted("ses_ephemeral"),
                    OpenCodeServerEvent.ExecutionEnded("ses_a"),
                    OpenCodeServerEvent.ExecutionStarted("ses_b"),
                    OpenCodeServerEvent.DurableGap("ses_a"),
                    OpenCodeServerEvent.ExecutionEnded("ses_a"),
                    OpenCodeServerEvent.ExecutionEnded("ses_b"),
                ),
                events,
            )
            assertTrue("The stream stays open across gaps and duplicates", collector.isActive)
            collector.cancelAndJoin()
        } finally {
            fixture.close()
        }
    }

    private fun sse(vararg lines: String): String = lines.joinToString("\n\n") + "\n\n"
}
