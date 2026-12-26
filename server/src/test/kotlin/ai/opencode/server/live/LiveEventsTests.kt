package ai.opencode.server.live

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.TestClock
import ai.opencode.core.dependencies.withDependenciesSuspending
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServerEvent
import ai.opencode.server.testing.WireFixture
import ai.opencode.server.testing.WireFixture.Reply
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * The `/api/event` stream behavior the app depends on: the documented timeout contract, unknown
 * event types, and per-session execution ends that must not close the shared stream.
 */
class LiveEventsTests {
    @get:Rule val isolation = TestIsolationRule()

    /**
     * Frames from a newer server are skipped, and the stream keeps delivering the events after
     * them instead of failing or closing.
     */
    @Test
    fun unknownEventTypesAreIgnoredWithoutBreakingTheStream() = runBlocking(Dispatchers.Default) {
        val fixture = WireFixture {
            Reply.Open(
                200,
                sse(
                    """data: {"type":"server.connected","data":{}}""",
                    """data: {"type":"future.unknown.event","data":{"sessionID":"ses_a","nested":{"x":1}}}""",
                    """data: {"type":"session.execution.started","data":{"sessionID":"ses_a"}}""",
                    ": heartbeat",
                    """data: {"type":"another.unknown.event","data":"not-an-object"}""",
                    """data: {"type":"session.execution.started","data":{"sessionID":"ses_b"}}""",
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
            assertEquals(OpenCodeServerEvent.Connected, withTimeout(5_000) { received.receive() })
            assertEquals(OpenCodeServerEvent.ExecutionStarted("ses_a"), withTimeout(5_000) { received.receive() })
            assertEquals(OpenCodeServerEvent.ExecutionStarted("ses_b"), withTimeout(5_000) { received.receive() })
            assertTrue("The stream must stay open after unknown event types", collector.isActive)
            collector.cancelAndJoin()
        } finally {
            fixture.close()
        }
    }

    /**
     * `ExecutionEnded` carries the envelope's `sessionID` and only ends that session's run: the
     * shared stream stays open and other sessions keep receiving events.
     */
    @Test
    fun executionEndsCarryTheirSessionAndDoNotCloseTheStream() = runBlocking(Dispatchers.Default) {
        val fixture = WireFixture {
            Reply.Open(
                200,
                sse(
                    """data: {"type":"server.connected","data":{}}""",
                    """data: {"type":"session.execution.started","data":{"sessionID":"ses_a"}}""",
                    """data: {"type":"session.execution.succeeded","data":{"sessionID":"ses_a"}}""",
                    """data: {"type":"session.execution.started","data":{"sessionID":"ses_b"}}""",
                    """data: {"type":"session.execution.failed","data":{"sessionID":"ses_b","error":{"message":"boom"}}}""",
                    """data: {"type":"session.execution.interrupted","data":{"sessionID":"ses_a","reason":"cancelled"}}""",
                    """data: {"type":"session.execution.started","data":{"sessionID":"ses_a"}}""",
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
            val events = withTimeout(5_000) { List(7) { received.receive() } }
            assertEquals(
                listOf(
                    OpenCodeServerEvent.Connected,
                    OpenCodeServerEvent.ExecutionStarted("ses_a"),
                    OpenCodeServerEvent.ExecutionEnded("ses_a"),
                    OpenCodeServerEvent.ExecutionStarted("ses_b"),
                    OpenCodeServerEvent.ExecutionEnded("ses_b"),
                    OpenCodeServerEvent.ExecutionEnded("ses_a"),
                    OpenCodeServerEvent.ExecutionStarted("ses_a"),
                ),
                events,
            )
            assertTrue("An execution end must not close the shared stream", collector.isActive)
            collector.cancelAndJoin()
        } finally {
            fixture.close()
        }
    }

    /**
     * The watchdog deadlines keep the documented SSE contract: the subscription opens within the
     * 10 s budget (the 4.5 s connect deadline is stricter), and 45 s of silence is three missed
     * 15 s heartbeats. The timing itself is exercised in `ServerLinkTests`.
     */
    @Test
    fun theWatchdogDeadlinesKeepTheDocumentedSseContract() {
        assertTrue(
            "The connect deadline must fit the 10 s subscription timeout",
            EventStreamWatchdog.CONNECT_DEADLINE <= 10.seconds,
        )
        assertEquals(45.seconds, EventStreamWatchdog.IDLE_DEADLINE)
    }

    private fun sse(vararg lines: String): String = lines.joinToString("\n\n") + "\n\n"
}
