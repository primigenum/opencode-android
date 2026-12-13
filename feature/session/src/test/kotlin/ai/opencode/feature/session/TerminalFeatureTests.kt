package ai.opencode.feature.session

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.DependencyValues
import ai.opencode.core.dependencies.PasteboardClient
import ai.opencode.core.dependencies.TestClock
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.store.TestStore
import ai.opencode.feature.session.SessionTestSupport.HapticsRecorder
import ai.opencode.feature.session.SessionTestSupport.Harness
import ai.opencode.feature.session.SessionTestSupport.LockIsolated
import ai.opencode.feature.session.SessionTestSupport.receive
import ai.opencode.feature.session.SessionTestSupport.sessionTest
import ai.opencode.feature.session.SessionTestSupport.settle
import ai.opencode.feature.session.SessionTestSupport.testServer
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.model.OpenCodePty
import ai.opencode.server.model.OpenCodePtyCreateInput
import ai.opencode.server.model.OpenCodePtyEvent
import ai.opencode.server.model.OpenCodePtySession
import ai.opencode.server.model.OpenCodePtyStatus
import ai.opencode.server.model.OpenCodeProject
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.time.Duration.Companion.milliseconds

private const val directory = "/project"

private fun pty(
    id: String = "pty_1",
    title: String = "shell",
    command: String = "bash",
    status: OpenCodePtyStatus = OpenCodePtyStatus.Running,
) = OpenCodePty(id = id, title = title, command = command, cwd = directory, status = status, pid = 100)

/** What a connected PTY carries: the events it emits, what it was sent, and whether it was closed. */
private class PtyStream {
    val events = MutableSharedFlow<OpenCodePtyEvent>(replay = 32, extraBufferCapacity = 32)

    /** Every frame handed to [OpenCodePtySession.send], accepted or not. */
    val sent = LockIsolated(listOf<String>())
    val closed = LockIsolated(false)

    /** Whether the socket accepts a frame; a dead socket answers false. */
    val accepts = LockIsolated(true)
    val session = OpenCodePtySession(
        events = events,
        send = { text ->
            sent.update { it + text }
            accepts.value
        },
        close = { closed.setValue(true) },
    )
}

/** The folder's PTY endpoints, recording what the reducer asked of them. */
private class PtyServer(
    private val listed: List<OpenCodePty> = emptyList(),
    private val created: OpenCodePty = pty("pty_new"),
) {
    val streams = LockIsolated(listOf<PtyStream>())
    val connects = LockIsolated(listOf<Pair<String, Long?>>())
    val creates = LockIsolated(listOf<OpenCodePtyCreateInput>())
    val removes = LockIsolated(listOf<String>())
    val resizes = LockIsolated(listOf<Triple<Int, Int, String?>>())

    fun install(client: OpenCodeClient): OpenCodeClient = client.copy(
        listPtys = { _, requested ->
            assertEquals(directory, requested)
            listed
        },
        createPty = { _, requested, input ->
            assertEquals(directory, requested)
            creates.update { it + input }
            created
        },
        updatePty = { _, requested, id, title, rows, cols ->
            assertEquals(directory, requested)
            resizes.update { it + Triple(rows ?: 0, cols ?: 0, title) }
            listed.firstOrNull { it.id == id } ?: pty(id)
        },
        removePty = { _, requested, id ->
            assertEquals(directory, requested)
            removes.update { it + id }
        },
        connectPty = { _, requested, id, cursor ->
            assertEquals(directory, requested)
            connects.update { it + (id to cursor) }
            nextStream().session
        },
    )

    private fun nextStream(): PtyStream = PtyStream().also { stream -> streams.update { it + stream } }
}

private fun exportClient(onShareText: (String, String) -> Unit) = SessionExportClient(
    write = { _, _, _, _ -> "" },
    remove = {},
    share = {},
    shareText = { text, subject -> onShareText(text, subject) },
)

private fun Harness.terminal(
    state: TerminalFeature.State = TerminalFeature.State(server = testServer, directory = directory),
    dependencies: DependencyValues.Builder.() -> Unit = {},
): TestStore<TerminalFeature.State, TerminalFeature.Action> =
    store(state, { TerminalFeature() }, dependencies)

/** Runs the task and waits for the first connection to report connected. */
private suspend fun TestStore<TerminalFeature.State, TerminalFeature.Action>.openTerminal(server: PtyServer): PtyStream {
    send(TerminalFeature.Action.Task)
    receive(TerminalFeature.Action.PtysLoaded::class)
    settle()
    val stream = server.streams.value.single()
    stream.events.tryEmit(OpenCodePtyEvent.Connected)
    receive(TerminalFeature.Action.StreamConnected::class)
    return stream
}

/** The reducer that lists, connects, renders, drives and closes a folder's PTYs. */
class TerminalFeatureTests {
    @Test fun openingConnectsToARunningPty() = sessionTest { h ->
        val running = pty("pty_1")
        val server = PtyServer(listed = listOf(running))
        val store = h.terminal { this[OpenCodeClient] = server.install(this[OpenCodeClient]) }
        store.exhaustive = false

        store.send(TerminalFeature.Action.Task)
        store.receive(TerminalFeature.Action.PtysLoaded::class)
        settle()

        assertEquals(listOf(running), store.state.ptys)
        assertEquals("pty_1", store.state.selectedPtyID)
        assertTrue(store.state.isConnecting)
        assertFalse(store.state.isConnected)
        assertEquals(listOf("pty_1" to null), server.connects.value)

        server.streams.value.single().events.tryEmit(OpenCodePtyEvent.Connected)
        store.receive(TerminalFeature.Action.StreamConnected::class)
        assertTrue(store.state.isConnected)
        assertFalse(store.state.isConnecting)
        store.finish()
    }

    @Test fun openingCreatesAPTtyWhenNoneRuns() = sessionTest { h ->
        val exited = pty("pty_old", status = OpenCodePtyStatus.Exited)
        val created = pty("pty_new")
        val server = PtyServer(listed = listOf(exited), created = created)
        val store = h.terminal { this[OpenCodeClient] = server.install(this[OpenCodeClient]) }
        store.exhaustive = false

        store.send(TerminalFeature.Action.Task)
        store.receive(TerminalFeature.Action.PtysLoaded::class)
        store.receive(TerminalFeature.Action.PtyCreated::class)
        settle()

        assertEquals(listOf(exited, created), store.state.ptys)
        assertEquals("pty_new", store.state.selectedPtyID)
        assertEquals(listOf(OpenCodePtyCreateInput()), server.creates.value)
        assertEquals(listOf("pty_new" to null), server.connects.value)
        store.finish()
    }

    @Test fun outputIsRenderedThroughTheTerminalBuffer() = sessionTest { h ->
        val server = PtyServer(listed = listOf(pty("pty_1")))
        val store = h.terminal { this[OpenCodeClient] = server.install(this[OpenCodeClient]) }
        store.exhaustive = false
        store.send(TerminalFeature.Action.Task)
        store.receive(TerminalFeature.Action.PtysLoaded::class)
        settle()
        val stream = server.streams.value.single()
        stream.events.tryEmit(OpenCodePtyEvent.Connected)
        store.receive(TerminalFeature.Action.StreamConnected::class)

        stream.events.tryEmit(OpenCodePtyEvent.Output("hello\u001B[31m world\u001B[0m\n"))
        store.receive(TerminalFeature.Action.OutputReceived::class)
        stream.events.tryEmit(OpenCodePtyEvent.Cursor(42))
        store.receive(TerminalFeature.Action.CursorReceived::class)

        assertEquals("hello world\n", store.state.output)
        assertEquals(mapOf("pty_1" to 42L), store.state.cursors)
        store.finish()
    }

    @Test fun inputAndQuickKeysReachThePty() = sessionTest { h ->
        val haptics = HapticsRecorder()
        val server = PtyServer(listed = listOf(pty("pty_1")))
        val store = h.terminal {
            this[OpenCodeClient] = server.install(this[OpenCodeClient])
            this[HapticsClient] = haptics.client
        }
        store.exhaustive = false
        store.send(TerminalFeature.Action.Task)
        store.receive(TerminalFeature.Action.PtysLoaded::class)
        settle()
        val stream = server.streams.value.single()
        stream.events.tryEmit(OpenCodePtyEvent.Connected)
        store.receive(TerminalFeature.Action.StreamConnected::class)

        store.send(TerminalFeature.Action.InputChanged("ls -la")) { it.copy(input = "ls -la") }
        store.send(TerminalFeature.Action.SendInputTapped)
        settle()
        store.skipReceivedActions()
        assertEquals(listOf("ls -la\n"), stream.sent.value)
        assertEquals("", store.state.input)

        store.send(TerminalFeature.Action.QuickKeyTapped("\u0003"))
        settle()
        assertEquals(listOf("ls -la\n", "\u0003"), stream.sent.value)
        assertEquals(listOf(Haptic.selection), haptics.log)
        store.finish()
    }

    @Test fun newTabCreatesAndSelectsAnotherPty() = sessionTest { h ->
        val old = pty("pty_old")
        val created = pty("pty_new")
        val server = PtyServer(listed = listOf(old), created = created)
        val state = TerminalFeature.State(
            server = testServer,
            directory = directory,
            ptys = listOf(old),
            selectedPtyID = old.id,
            outputs = mapOf(old.id to ""),
            isLoading = false,
            isConnected = true,
        )
        val store = h.terminal(state) { this[OpenCodeClient] = server.install(this[OpenCodeClient]) }
        store.exhaustive = false
        store.send(TerminalFeature.Action.NewTabTapped)
        store.receive(TerminalFeature.Action.PtyCreated::class)
        settle()

        assertEquals(listOf(old, created), store.state.ptys)
        assertEquals("pty_new", store.state.selectedPtyID)
        assertTrue(store.state.isConnecting)
        assertEquals(listOf("pty_new" to null), server.connects.value)
        store.finish()
    }

    @Test fun stoppingTheCurrentPtyFallsBackToTheNeighbour() = sessionTest { h ->
        val first = pty("pty_a")
        val second = pty("pty_b")
        val server = PtyServer(listed = listOf(first, second))
        val state = TerminalFeature.State(
            server = testServer,
            directory = directory,
            ptys = listOf(first, second),
            selectedPtyID = first.id,
            outputs = mapOf(first.id to "", second.id to ""),
            isLoading = false,
            isConnected = true,
        )
        val store = h.terminal(state) { this[OpenCodeClient] = server.install(this[OpenCodeClient]) }
        store.exhaustive = false
        store.send(TerminalFeature.Action.StopCurrentTapped)
        store.receive(TerminalFeature.Action.PtyRemoved::class)
        settle()

        assertEquals(listOf("pty_a"), server.removes.value)
        assertEquals(listOf(second), store.state.ptys)
        assertEquals("pty_b", store.state.selectedPtyID)
        assertEquals(listOf("pty_b" to null), server.connects.value)
        store.finish()
    }

    @Test fun reconnectingResumesFromTheLastCursorAndDropsStaleFrames() = sessionTest { h ->
        val server = PtyServer(listed = listOf(pty("pty_1")))
        val store = h.terminal { this[OpenCodeClient] = server.install(this[OpenCodeClient]) }
        store.exhaustive = false
        store.send(TerminalFeature.Action.Task)
        store.receive(TerminalFeature.Action.PtysLoaded::class)
        settle()
        val first = server.streams.value.single()
        first.events.tryEmit(OpenCodePtyEvent.Connected)
        store.receive(TerminalFeature.Action.StreamConnected::class)
        first.events.tryEmit(OpenCodePtyEvent.Output("hello\n"))
        store.receive(TerminalFeature.Action.OutputReceived::class)
        first.events.tryEmit(OpenCodePtyEvent.Cursor(42))
        store.receive(TerminalFeature.Action.CursorReceived::class)
        first.events.tryEmit(OpenCodePtyEvent.Failed("lost"))
        store.receive(TerminalFeature.Action.StreamFailed::class)
        assertFalse(store.state.isConnected)
        assertNotNull(store.state.error)

        store.send(TerminalFeature.Action.ReconnectTapped)
        settle()
        assertEquals(listOf("pty_1" to null, "pty_1" to 42L), server.connects.value)

        val second = server.streams.value[1]
        second.events.tryEmit(OpenCodePtyEvent.Connected)
        store.receive(TerminalFeature.Action.StreamConnected::class)
        second.events.tryEmit(OpenCodePtyEvent.Output("more"))
        store.receive(TerminalFeature.Action.OutputReceived::class)
        assertEquals("hello\nmore", store.state.output)

        // The first connection's frames carry its generation and are dropped.
        store.send(TerminalFeature.Action.OutputReceived("pty_1", 1, "stale"))
        assertEquals("hello\nmore", store.state.output)
        store.finish()
    }

    @Test fun resizingUpdatesTheSelectedPty() = sessionTest { h ->
        val running = pty("pty_1")
        val server = PtyServer(listed = listOf(running))
        val state = TerminalFeature.State(
            server = testServer,
            directory = directory,
            ptys = listOf(running),
            selectedPtyID = running.id,
            outputs = mapOf(running.id to ""),
            isLoading = false,
            isConnected = true,
        )
        val store = h.terminal(state) { this[OpenCodeClient] = server.install(this[OpenCodeClient]) }
        store.exhaustive = false
        store.send(TerminalFeature.Action.ResizeRequested(rows = 24, cols = 80))
        store.receive(TerminalFeature.Action.ResizeFinished::class)

        assertEquals(listOf(Triple(24, 80, null)), server.resizes.value)
        store.finish()
    }

    @Test fun copyingAndSharingUseTheRenderedOutput() = sessionTest { h ->
        val running = pty("pty_1", title = "build")
        val clock = TestClock()
        val copied = LockIsolated(listOf<String>())
        val shared = LockIsolated(listOf<Pair<String, String>>())
        val state = TerminalFeature.State(
            server = testServer,
            directory = directory,
            ptys = listOf(running),
            selectedPtyID = running.id,
            outputs = mapOf(running.id to "build ok"),
            isLoading = false,
            isConnected = true,
        )
        val store = h.terminal(state) {
            this[Clock] = clock
            this[PasteboardClient] = PasteboardClient(setURL = {}, setString = { text -> copied.update { it + text } })
            this[SessionExportClient] = exportClient { text, subject -> shared.update { it + (text to subject) } }
        }
        store.send(TerminalFeature.Action.CopyOutputTapped) { it.copy(hasCopiedOutput = true) }
        settle()
        assertEquals(listOf("build ok"), copied.value)

        clock.advance(TerminalFeature.copiedFeedback)
        store.receive(TerminalFeature.Action.CopiedFeedbackEnded) { it.copy(hasCopiedOutput = false) }

        store.send(TerminalFeature.Action.ShareOutputTapped)
        settle()
        assertEquals(listOf("build ok" to "build"), shared.value)
        store.finish()
    }

    @Test fun endingTheTaskClosesTheSocket() = sessionTest { h ->
        val server = PtyServer(listed = listOf(pty("pty_1")))
        val store = h.terminal { this[OpenCodeClient] = server.install(this[OpenCodeClient]) }
        store.exhaustive = false
        store.send(TerminalFeature.Action.Task)
        store.receive(TerminalFeature.Action.PtysLoaded::class)
        settle()
        val stream = server.streams.value.single()
        stream.events.tryEmit(OpenCodePtyEvent.Connected)
        store.receive(TerminalFeature.Action.StreamConnected::class)

        store.send(TerminalFeature.Action.TaskEnded) { it.copy(isConnecting = false, isConnected = false) }
        settle()
        assertTrue(stream.closed.value)
        store.finish()
    }

    @Test fun aSendAfterTheStreamClosedReconnectsAndSendsOnceTheSocketIsBack() = sessionTest { h ->
        val server = PtyServer(listed = listOf(pty("pty_1")))
        val store = h.terminal { this[OpenCodeClient] = server.install(this[OpenCodeClient]) }
        store.exhaustive = false
        val first = store.openTerminal(server)
        first.events.tryEmit(OpenCodePtyEvent.Cursor(42))
        store.receive(TerminalFeature.Action.CursorReceived::class)
        first.events.tryEmit(OpenCodePtyEvent.Closed(1000, "done"))
        store.receive(TerminalFeature.Action.StreamClosed::class)
        assertFalse(store.state.isConnected)

        store.send(TerminalFeature.Action.InputChanged("ls"))
        store.send(TerminalFeature.Action.SendInputTapped)
        settle()

        assertEquals(listOf("pty_1" to null, "pty_1" to 42L), server.connects.value)
        val second = server.streams.value[1]
        second.events.tryEmit(OpenCodePtyEvent.Connected)
        store.receive(TerminalFeature.Action.StreamConnected::class)
        settle()
        store.skipReceivedActions()

        assertEquals(listOf("ls\n"), second.sent.value)
        assertEquals("", store.state.input)
        store.finish()
    }

    @Test fun aRejectedFrameKeepsTheTextAndSurfacesTheFailure() = sessionTest { h ->
        val server = PtyServer(listed = listOf(pty("pty_1")))
        val store = h.terminal { this[OpenCodeClient] = server.install(this[OpenCodeClient]) }
        store.exhaustive = false
        val stream = store.openTerminal(server)
        stream.accepts.setValue(false)

        store.send(TerminalFeature.Action.InputChanged("ls"))
        store.send(TerminalFeature.Action.SendInputTapped)
        settle()
        store.skipReceivedActions()

        assertEquals("ls", store.state.input)
        assertNotNull(store.state.error)
        assertEquals(listOf("ls\n"), stream.sent.value)
        assertEquals(1, server.connects.value.size)
        store.finish()
    }

    @Test fun aSecondTapWhileTheSocketComesBackSendsOneFrame() = sessionTest { h ->
        val server = PtyServer(listed = listOf(pty("pty_1")))
        val store = h.terminal { this[OpenCodeClient] = server.install(this[OpenCodeClient]) }
        store.exhaustive = false
        val first = store.openTerminal(server)
        first.events.tryEmit(OpenCodePtyEvent.Cursor(7))
        store.receive(TerminalFeature.Action.CursorReceived::class)
        first.events.tryEmit(OpenCodePtyEvent.Closed(1001, "gone"))
        store.receive(TerminalFeature.Action.StreamClosed::class)

        store.send(TerminalFeature.Action.InputChanged("ls"))
        store.send(TerminalFeature.Action.SendInputTapped)
        store.send(TerminalFeature.Action.SendInputTapped)
        settle()

        assertEquals(listOf("pty_1" to null, "pty_1" to 7L), server.connects.value)
        val second = server.streams.value[1]
        second.events.tryEmit(OpenCodePtyEvent.Connected)
        store.receive(TerminalFeature.Action.StreamConnected::class)
        settle()
        store.skipReceivedActions()

        assertEquals(listOf("ls\n"), second.sent.value)
        store.finish()
    }

    @Test fun twoSendsReachThePtyInOrder() = sessionTest { h ->
        val server = PtyServer(listed = listOf(pty("pty_1")))
        val store = h.terminal { this[OpenCodeClient] = server.install(this[OpenCodeClient]) }
        store.exhaustive = false
        val stream = store.openTerminal(server)

        store.send(TerminalFeature.Action.InputChanged("a"))
        store.send(TerminalFeature.Action.SendInputTapped)
        settle()
        store.skipReceivedActions()
        store.send(TerminalFeature.Action.InputChanged("b"))
        store.send(TerminalFeature.Action.SendInputTapped)
        settle()
        store.skipReceivedActions()

        assertEquals(listOf("a\n", "b\n"), stream.sent.value)
        assertEquals("", store.state.input)
        store.finish()
    }

    @Test fun aSendAfterTheStreamFailedRetriesOnTheNextTap() = sessionTest { h ->
        val server = PtyServer(listed = listOf(pty("pty_1")))
        val store = h.terminal { this[OpenCodeClient] = server.install(this[OpenCodeClient]) }
        store.exhaustive = false
        val first = store.openTerminal(server)
        first.events.tryEmit(OpenCodePtyEvent.Cursor(42))
        store.receive(TerminalFeature.Action.CursorReceived::class)
        first.events.tryEmit(OpenCodePtyEvent.Closed(1002, "gone"))
        store.receive(TerminalFeature.Action.StreamClosed::class)

        store.send(TerminalFeature.Action.InputChanged("ls"))
        store.send(TerminalFeature.Action.SendInputTapped)
        settle()
        assertEquals(listOf("pty_1" to null, "pty_1" to 42L), server.connects.value)
        val second = server.streams.value[1]
        second.events.tryEmit(OpenCodePtyEvent.Failed("boom"))
        store.receive(TerminalFeature.Action.StreamFailed::class)
        assertFalse(store.state.sendOnConnect)
        assertFalse(store.state.isConnected)

        store.send(TerminalFeature.Action.SendInputTapped)
        settle()
        assertEquals(listOf("pty_1" to null, "pty_1" to 42L, "pty_1" to 42L), server.connects.value)
        assertEquals(3, server.streams.value.size)

        server.streams.value[2].events.tryEmit(OpenCodePtyEvent.Connected)
        store.receive(TerminalFeature.Action.StreamConnected::class)
        settle()
        store.skipReceivedActions()

        assertEquals(listOf("ls\n"), server.streams.value[2].sent.value)
        assertEquals("", store.state.input)
        store.finish()
    }

    @Test fun tappingTerminalOpensItOnTheSessionsFolder() = sessionTest { h ->
        val store = h.store(h.makeState())
        store.exhaustive = false
        store.send(SessionFeature.Action.TerminalTapped)

        assertEquals(TerminalFeature.State(server = testServer, directory = directory), store.state.terminal)
        assertTrue(store.state.presentsOverSession)
        store.finish()
    }

    @Test fun tappingTerminalOnADraftUsesTheDraftProject() = sessionTest { h ->
        val project = OpenCodeProject(id = "p", name = "project", directory = directory)
        val store = h.store(h.state { SessionFeature.State.draft(server = testServer, draftProject = project, projects = listOf(project)) })
        store.exhaustive = false
        store.send(SessionFeature.Action.TerminalTapped)

        assertEquals(TerminalFeature.State(server = testServer, directory = directory), store.state.terminal)
        store.finish()
    }

    @Test fun theTerminalLabelIsUntranslatedInEveryLocale() {
        val resources = File("src/main/res")
        val locales = resources.listFiles().orEmpty()
            .filter { it.isDirectory && it.name.startsWith("values") }
            .sortedBy { it.name }
        assertEquals("Every locale keeps its strings file", 57, locales.size)
        val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()

        for (locale in locales) {
            val file = File(locale, "strings.xml")
            assertTrue("${locale.name} ships strings.xml", file.isFile)
            val keys = mutableSetOf<String>()
            val strings = builder.parse(file).documentElement.getElementsByTagName("string")
            for (index in 0 until strings.length) {
                val element = strings.item(index) as Element
                val name = element.getAttribute("name")
                assertTrue("duplicate $name in ${locale.name}", keys.add(name))
                if (name == "session_terminal_title") {
                    assertEquals("The terminal label lives only in the default locale", "values", locale.name)
                    assertEquals("false", element.getAttribute("translatable"))
                }
            }
        }
    }
}
