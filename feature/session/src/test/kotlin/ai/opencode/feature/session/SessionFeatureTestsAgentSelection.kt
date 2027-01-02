package ai.opencode.feature.session

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.DependencyValues
import ai.opencode.core.dependencies.ImmediateClock
import ai.opencode.core.dependencies.UuidClient
import ai.opencode.core.sharing.shared
import ai.opencode.core.store.Store
import ai.opencode.core.store.TestStore
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.core.ui.OpenCodeAppTheme
import ai.opencode.feature.composer.ComposerAutocompleteAction
import ai.opencode.feature.composer.ComposerPersistence
import ai.opencode.feature.composer.PendingPrompt
import ai.opencode.feature.session.FailedSendsSupport.expectOptimisticSend
import ai.opencode.feature.session.FailedSendsSupport.sentID
import ai.opencode.feature.session.SessionFeature.Action
import ai.opencode.feature.session.SessionFeature.State
import ai.opencode.feature.session.SessionTestSupport.Harness
import ai.opencode.feature.session.SessionTestSupport.LockIsolated
import ai.opencode.feature.session.SessionTestSupport.append
import ai.opencode.feature.session.SessionTestSupport.increment
import ai.opencode.feature.session.SessionTestSupport.receive
import ai.opencode.feature.session.SessionTestSupport.sessionTest
import ai.opencode.feature.session.SessionTestSupport.testServer
import ai.opencode.feature.session.SessionTestSupport.testSession
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.StoredAgentPick
import ai.opencode.server.model.OpenCodeAutocompleteAgent
import ai.opencode.server.model.OpenCodeAutocompleteCommand
import ai.opencode.server.model.OpenCodeModel
import ai.opencode.server.model.OpenCodeModelCatalog
import ai.opencode.server.model.OpenCodeModelRef
import ai.opencode.server.model.OpenCodePendingRequests
import ai.opencode.server.model.OpenCodeProject
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.model.OpenCodeTranscriptItem
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ComposeView
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Agent Selection. Each test's shared keys live in its own in-memory store. `Shared`
 * values aren't compared by the store, so their asserts are checked on the shared value after the
 * step.
 */
class SessionFeatureTestsAgentSelection {
    private val agents = listOf(
        OpenCodeAutocompleteAgent(id = "build", name = "build", mode = "primary"),
        OpenCodeAutocompleteAgent(id = "plan", name = "plan", mode = "primary"),
    )

    /**
     * Records each switch and prompt; the reply's wait and reads never end,
     * so only the send itself is under test.
     */
    private fun Harness.agentStore(
        state: State,
        calls: LockIsolated<List<String>>,
        refuseAgent: Boolean = false,
    ): TestStore<State, Action> = store(state) {
        this[UuidClient] = UuidClient.incrementing()
        this[Clock] = ImmediateClock()
        this[OpenCodeClient] = this[OpenCodeClient].copy(
            switchAgent = { _, sessionID, agent ->
                calls.append("agent $sessionID $agent")
                if (refuseAgent) throw OpenCodeClientError("Agent not found", statusCode = 400)
            },
            sendPrompt = { _, _, text, _, _, _, delivery -> calls.append("prompt $text ${delivery.rawValue}") },
            setPendingInputDelivery = { _, _, _, delivery -> calls.append("deliver ${delivery.rawValue}") },
            pendingInputs = { _, _ -> awaitCancellation() },
            waitForIdle = { _, _ -> awaitCancellation() },
            message = { _, _, _ -> awaitCancellation() },
            getSession = { _, _ -> awaitCancellation() },
            transcript = { _, _, _ -> awaitCancellation() },
            familyPendingRequests = { _, _, _ -> awaitCancellation() },
        )
    }

    private fun agentSession(agent: String? = "build", id: String = "ses_1"): OpenCodeSession = testSession(id = id, agent = agent)

    private fun State.applying(agent: String): State = startingAgentApply(AgentApply(AgentApply.Source.Send(sentID), "ses_1", agent))

    /** `$0.session?.agent = x; $0.familySessions[0].agent = x`. */
    private fun State.withAgent(agent: String): State = copy(
        agentSelection = agentSelection.copy(applying = emptyList()),
        session = session?.copy(agent = agent),
        familySessions = familySessions.mapIndexed { index, session -> if (index == 0) session.copy(agent = agent) else session },
    )

    /** `$0.agentSelection.listedDirectory = .init(directory: $0.effectiveDirectory)`. */
    private fun State.listed(): State = copy(agentSelection = agentSelection.copy(listedDirectory = ListedDirectory(effectiveDirectory)))

    /** `$0.promptStates[sentID]?.admission = .admitted`. */
    private fun State.admitted(): State = copy(
        promptStates = promptStates.mapValues { (id, prompt) ->
            if (id == sentID) prompt.copy(admission = State.PromptState.Admission.admitted) else prompt
        },
    )

    @Test fun onlyVisiblePrimaryAgentsAreChoosable() {
        val agents = listOf(
            OpenCodeAutocompleteAgent(id = "build", name = "build", mode = "primary"),
            OpenCodeAutocompleteAgent(id = "general", name = "general", mode = "subagent"),
            OpenCodeAutocompleteAgent(id = "title", name = "title", mode = "primary", hidden = true),
            OpenCodeAutocompleteAgent(id = "reviewer", name = "Reviewer", mode = "all"),
        )
        assertEquals(listOf("build", "reviewer"), OpenCodeAutocompleteAgent.choosable(agents).map { it.id })
        assertEquals("Build", agents[0].displayName)
        assertEquals("Reviewer", agents[3].displayName)
    }

    /**
     * A failed list request retries, so the menu doesn't stay on "Loading
     * Agents…" until the app restarts.
     */
    @Test fun aFailedAgentsRequestRetries() = sessionTest { h ->
        val tries = LockIsolated(0)
        val agents = agents
        val store = h.store(h.makeState(session = agentSession())) {
            this[Clock] = ImmediateClock()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                primaryAgents = { _, _ ->
                    tries.increment()
                    if (tries.value < 3) throw OpenCodeClientError("offline")
                    agents
                },
            )
        }
        store.send(Action.AgentsRequested)
        store.receive({ it is Action.AgentsResponse && it.result.isSuccess }, "agentsResponse.success") {
            it.withPrimaryAgents(agents).listed()
        }
        assertEquals(agents, store.state.knownPrimaryAgents)
        assertEquals(3, tries.value)
    }

    /**
     * The chip mounts each time the composer expands: once its folder's list
     * is in, mounting again asks the server for nothing.
     */
    @Test fun expandingTheComposerAgainDoesNotListAgentsAgain() = sessionTest { h ->
        val asked = LockIsolated(0)
        val agents = agents
        val store = h.store(h.makeState(session = agentSession())) {
            this[Clock] = ImmediateClock()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                primaryAgents = { _, _ ->
                    asked.increment()
                    agents
                },
            )
        }
        store.send(Action.AgentsRequested)
        store.receive({ it is Action.AgentsResponse && it.result.isSuccess }, "agentsResponse.success") {
            it.withPrimaryAgents(agents).listed()
        }
        store.send(Action.AgentsRequested)
        store.send(Action.AgentsRequested)
        assertEquals("Listed once for the folder", 1, asked.value)
    }

    /** A change to the server's agents lists them again, even for a folder already listed. */
    @Test fun anAgentsChangeListsAgentsAgain() = sessionTest { h ->
        val asked = LockIsolated(0)
        val first = agents.take(1)
        val all = agents
        val store = h.store(h.makeState(session = agentSession())) {
            this[Clock] = ImmediateClock()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                primaryAgents = { _, _ -> if (asked.increment() == 1) first else all },
            )
        }
        store.send(Action.AgentsRequested)
        store.receive({ it is Action.AgentsResponse && it.result.isSuccess }, "agentsResponse.success") {
            it.withPrimaryAgents(first).listed()
        }
        store.send(Action.AgentsChanged) { it.copy(agentSelection = it.agentSelection.copy(listedDirectory = null)) }
        store.receive(Action.AgentsRequested)
        store.receive({ it is Action.AgentsResponse && it.result.isSuccess }, "agentsResponse.success") {
            it.withPrimaryAgents(all).listed()
        }
        assertEquals(2, asked.value)
    }

    /** After the last try the failure is reported once, not retried forever. */
    @Test fun agentsRequestGivesUpAfterTheLastTry() = sessionTest { h ->
        val tries = LockIsolated(0)
        val store = h.store(h.makeState(session = agentSession())) {
            this[Clock] = ImmediateClock()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                primaryAgents = { _, _ ->
                    tries.increment()
                    throw OpenCodeClientError("offline")
                },
            )
        }
        store.send(Action.AgentsRequested)
        store.receive({ it is Action.AgentsResponse && it.result.isFailure }, "agentsResponse.failure")
        assertEquals(agentsAttempts, tries.value)
    }

    /**
     * Moving a new session's draft to another project lists that project's
     * agents, not the ones of the project it started in.
     */
    @Test fun aDraftMovedToAnotherProjectListsThatProjectsAgents() = sessionTest { h ->
        val first = OpenCodeProject(id = "p1", name = "one", directory = "/srv/one")
        val second = OpenCodeProject(id = "p2", name = "two", directory = "/srv/two")
        val manager = listOf(OpenCodeAutocompleteAgent(id = "manager", name = "Manager", mode = "primary"))
        val asked = LockIsolated(listOf<String?>())
        val agents = agents
        val state = h.state {
            State.draft(server = testServer, draftProject = first, projects = listOf(first, second)).withPrimaryAgents(agents)
        }
        val store = h.store(state) {
            this[Clock] = ImmediateClock()
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                primaryAgents = { _, directory ->
                    asked.append(directory)
                    manager
                },
            )
        }
        store.send(Action.DraftProjectTapped(second)) {
            it.copy(draftProject = second).withPrimaryAgents(emptyList())
        }
        store.receive(Action.AgentsRequested)
        store.receive({ it is Action.AgentsResponse && it.result.isSuccess }, "agentsResponse.success") {
            it.withPrimaryAgents(manager).listed()
        }
        assertEquals(listOf<String?>("/srv/two"), asked.value)
    }

    /** The list is kept for Settings; a pick is remembered for its session. */
    @Test fun aPickIsRememberedForItsSession() = sessionTest { h ->
        val store = h.agentStore(h.makeState(session = agentSession()), calls = LockIsolated(emptyList()))
        store.send(Action.AgentsResponse(Result.success(agents))) { it.withPrimaryAgents(agents).listed() }
        assertEquals(agents, store.state.knownPrimaryAgents)
        assertEquals("Build", store.state.currentAgentName)
        store.send(Action.AgentPicked("plan"))
        assertEquals(stored("plan"), store.state.sessionAgents)
        assertEquals("Plan", store.state.currentAgentName)
        assertEquals("plan", store.state.sendAgent)
        // The one already chosen is no change.
        store.send(Action.AgentPicked("plan"))
    }

    /**
     * A pick is applied just before the prompt; once the session has it,
     * the next send switches nothing.
     */
    @Test fun aPickedAgentIsAppliedOnceBeforeThePrompt() = sessionTest { h ->
        val calls = LockIsolated(listOf<String>())
        val store = h.agentStore(h.makeState(session = agentSession(), draft = "hello"), calls = calls)
        store.send(Action.AgentPicked("plan"))
        assertEquals(stored("plan"), store.state.sessionAgents)
        store.send(Action.SendTapped) { it.expectOptimisticSend().applying("plan") }
        store.receive(Action.AgentApplied(sessionID = "ses_1", agent = "plan")) { it.withAgent("plan") }
        store.receive(Action.PromptAdmitted(sessionID = "ses_1", messageID = sentID, requestEpoch = 1)) { it.admitted() }
        assertEquals(listOf("agent ses_1 plan", "prompt hello steer"), calls.value)
        assertNull("The session has it now", store.state.sendAgent)
        h.skipInFlightEffects()
    }

    @Test fun aPickedAgentIsAppliedBeforeACommand() = sessionTest { h ->
        val calls = LockIsolated(listOf<String>())
        val state = h.makeState(session = agentSession(), draft = "/review check main")
        val commands = listOf(OpenCodeAutocompleteCommand(name = "review", description = "Review changes"))
        val store = h.agentStore(state.copy(autocomplete = state.autocomplete.copy(commands = commands)), calls = calls)
        store.updateDependencies {
            this[OpenCodeClient] = this[OpenCodeClient].copy(sendCommand = { _, _, name, _, _, _ -> calls.append("command $name") })
        }
        store.exhaustive = false
        store.send(Action.AgentPicked("plan"))
        store.send(Action.SendTapped)
        store.receive({ (it as? Action.Autocomplete)?.action is ComposerAutocompleteAction.CommandFinished }, "autocomplete.commandFinished")
        assertEquals(listOf("agent ses_1 plan", "command review"), calls.value)
        assertNull(store.state.sendAgent)
        h.skipInFlightEffects()
    }

    /**
     * Back to the session's first agent: it's switched again, never left on
     * the one picked in between.
     */
    @Test fun switchingBackToTheInitialAgentAppliesIt() = sessionTest { h ->
        val calls = LockIsolated(listOf<String>())
        val state = h.makeState(session = agentSession("plan"), draft = "hello")
        val store = h.agentStore(state, calls = calls)
        assertNull(store.state.sendAgent)
        store.send(Action.AgentPicked("build"))
        assertEquals(stored("build", over = "plan"), store.state.sessionAgents)
        store.send(Action.SendTapped) { it.expectOptimisticSend().applying("build") }
        store.receive(Action.AgentApplied(sessionID = "ses_1", agent = "build")) { it.withAgent("build") }
        store.receive(Action.PromptAdmitted(sessionID = "ses_1", messageID = sentID, requestEpoch = 1)) { it.admitted() }
        assertEquals(listOf("agent ses_1 build", "prompt hello steer"), calls.value)
        h.skipInFlightEffects()
    }

    /**
     * A refused agent fails the send, saying why, rather than posting it to
     * the old agent. The pick keeps waiting.
     */
    @Test fun aRefusedAgentFailsTheSendWithoutPostingIt() = sessionTest { h ->
        val calls = LockIsolated(listOf<String>())
        val state = h.makeState(session = agentSession(), draft = "hello")
        state.agentSelection.sessionAgents.set(stored("plan"))
        val store = h.agentStore(state, calls = calls, refuseAgent = true)
        store.send(Action.SendTapped) { it.expectOptimisticSend().applying("plan") }
        store.receive(Action.PromptFailed::class) {
            it.copy(
                agentSelection = it.agentSelection.copy(applying = emptyList()),
                promptStates = emptyMap(),
                isAwaitingReply = false,
                failedSends = listOf(
                    FailedSend(
                        pending = PendingPrompt(messageID = sentID, text = "hello", attachments = emptyList(), requestEpoch = 1, agent = "plan"),
                        reason = "Couldn’t switch agent: Agent not found",
                    ),
                ),
            )
        }
        store.receive(Action.AcceptedTranscriptUpdated(sessionID = "ses_1", items = emptyList()))
        assertEquals("Never posted", listOf("agent ses_1 plan"), calls.value)
        assertEquals("build", store.state.session?.agent)
        assertEquals("plan", store.state.sendAgent)
    }

    /** Off, nothing changes: even a remembered pick sends no switch. */
    @Test fun agentSelectionOffSendsNoAgent() = sessionTest { h ->
        val calls = LockIsolated(listOf<String>())
        val state = h.makeState(session = agentSession(), draft = "hello")
        state.agentSelection.sessionAgents.set(stored("plan"))
        state.agentSelection.isEnabled.set(false)
        val store = h.agentStore(state, calls = calls)
        store.send(Action.AgentsRequested)
        store.send(Action.SendTapped) { it.expectOptimisticSend() }
        store.receive(Action.PromptAdmitted(sessionID = "ses_1", messageID = sentID, requestEpoch = 1)) { it.admitted() }
        assertEquals(listOf("prompt hello steer"), calls.value)
        h.skipInFlightEffects()
    }

    /**
     * A queued send never switches the run it waits behind: its agent applies
     * when its message starts.
     */
    @Test fun aQueuedSendAppliesItsAgentWhenItStarts() = sessionTest { h ->
        val calls = LockIsolated(listOf<String>())
        val state = h.makeState(session = agentSession(), draft = "Do this afterwards").copy(isExternallyActive = true)
        state.agentSelection.sessionAgents.set(stored("plan"))
        val store = h.agentStore(state, calls = calls)
        store.exhaustive = false
        store.send(Action.QueueTapped)
        store.receive(Action.PromptAdmitted::class)
        store.exhaustive = true
        assertEquals("The running turn keeps its agent", listOf("prompt Do this afterwards queue"), calls.value)
        assertEquals(mapOf(sentID to "plan"), store.state.queuedAgentPicks)

        // The run ends and the queued message starts: history has it.
        val epoch = store.state.promptStates[sentID]?.requestEpoch ?: store.state.pendingPromptPositions[sentID]?.requestEpoch
        store.exhaustive = false
        store.send(
            Action.PromptEchoResponse(
                sessionID = "ses_1", messageID = sentID, requestEpoch = epoch ?: -1,
                items = listOf(OpenCodeTranscriptItem.UserText(id = sentID, text = "Do this afterwards")),
            ),
        )
        store.exhaustive = true
        assertTrue(store.state.queuedAgentPicks.isEmpty())
        store.receive(Action.AgentApplied(sessionID = "ses_1", agent = "plan")) { it.withAgent("plan") }
        assertEquals("agent ses_1 plan", calls.value.last())
        h.skipInFlightEffects()
    }

    /**
     * Send Now makes a queued send a steer, which applies its agent at once;
     * Move to Queue makes a waiting pick wait with the message again.
     */
    @Test fun sendNowAppliesAndMoveToQueueKeepsTheQueuedAgent() = sessionTest { h ->
        val calls = LockIsolated(listOf<String>())
        val state = h.makeState(session = agentSession(), draft = "Do this afterwards").copy(isExternallyActive = true)
        state.agentSelection.sessionAgents.set(stored("plan"))
        val store = h.agentStore(state, calls = calls)
        store.exhaustive = false
        store.send(Action.QueueTapped)
        store.receive(Action.PromptAdmitted::class)
        store.send(Action.PendingInputSendNowTapped(sentID))
        store.exhaustive = true
        assertTrue(store.state.queuedAgentPicks.isEmpty())
        store.receive(Action.PendingInputsRequested(sessionID = "ses_1"))
        store.receive(Action.AgentApplied(sessionID = "ses_1", agent = "plan")) { it.withAgent("plan") }
        assertTrue(calls.value.contains("agent ses_1 plan"))

        // A newer pick waits; Move to Queue takes it along.
        store.send(Action.AgentPicked("build"))
        assertEquals(stored("build", over = "plan"), store.state.sessionAgents)
        store.exhaustive = false
        store.send(Action.PendingInputMoveToQueueTapped(sentID))
        store.exhaustive = true
        assertEquals(mapOf(sentID to "build"), store.state.queuedAgentPicks)
        store.receive(Action.PendingInputsRequested(sessionID = "ses_1"))
        h.skipInFlightEffects()
    }

    private fun pageRead(id: Int, observed: OpenCodeSession, isRead: Boolean = true) = Action.RefreshResponse(
        sessionID = observed.id,
        requestID = id,
        result = Result.success(
            SessionFeature.AuthoritativeRefresh(
                observed = observed,
                items = emptyList(),
                scope = SessionFeature.AuthoritativeRefresh.Scope.Page,
                observedIsRead = isRead,
            ),
        ),
    )

    private fun State.reading(id: Int): State = copy(refresh = State.Refresh(id = id, reason = RefreshReason.Invalidation), nextRefreshID = id)

    @Test fun aLaterServerSwitchWinsOverAnAppliedPick() = sessionTest { h ->
        val calls = LockIsolated(listOf<String>())
        val store = h.agentStore(h.makeState(session = agentSession("plan"), draft = "hello"), calls = calls)
        store.exhaustive = false
        store.send(Action.AgentPicked("build"))
        store.send(Action.SendTapped)
        store.receive(Action.PromptAdmitted::class)
        assertEquals(emptyMap<String, StoredAgentPick>(), store.state.sessionAgents)

        store.send(Action.PreviewStateReplaced(store.state.reading(1)))
        store.send(pageRead(1, agentSession("plan")))
        assertEquals("plan", store.state.currentAgentID)
        assertNull(store.state.sendAgent)

        store.send(Action.PreviewStateReplaced(store.state.withDraft("again")))
        store.send(Action.SendTapped)
        store.receive(Action.PromptAdmitted::class)
        assertEquals(listOf("agent ses_1 build", "prompt hello steer", "prompt again steer"), calls.value)
        h.skipInFlightEffects()
    }

    @Test fun aPickTheServerReportsIsSettled() = sessionTest { h ->
        val state = h.makeState(session = agentSession("build")).reading(1)
        state.agentSelection.sessionAgents.set(stored("plan") + stored("plan", id = "ses_2"))
        val store = h.agentStore(state, calls = LockIsolated(emptyList()))
        store.exhaustive = false
        store.send(pageRead(1, agentSession("plan")))
        assertEquals(stored("plan", id = "ses_2"), store.state.sessionAgents)
        store.send(Action.SessionSnapshotUpdated(agentSession("build")))
        assertEquals("build", store.state.currentAgentID)
        assertNull(store.state.sendAgent)

        store.send(Action.AgentPicked("plan"))
        store.send(Action.SessionSnapshotUpdated(agentSession("plan")))
        assertEquals(stored("plan", id = "ses_2"), store.state.sessionAgents)
        h.skipInFlightEffects()
    }

    private fun stored(agent: String, over: String? = "build", id: String = "ses_1") = mapOf(id to StoredAgentPick(agent = agent, over = over))

    private fun observed(agent: String?, vararg applying: String) = SessionAgentChoice.Event.Observed(agent, applying.toList())

    @Test fun aWaitingAgentPickEndsWhenAppliedOrSwitchedElsewhere() {
        val pick = SessionAgentChoice.picking("plan", over = "build")
        assertEquals(StoredAgentPick(agent = "plan", over = "build"), pick.stored)
        assertEquals(pick, SessionAgentChoice.stored(pick.stored))
        assertEquals(SessionAgentChoice.Server, SessionAgentChoice.picking("build", over = "build"))
        assertEquals(SessionAgentChoice.Server, SessionAgentChoice.stored(null))
        assertEquals(SessionAgentChoice.Server, pick.after(SessionAgentChoice.Event.Applied("plan")))
        assertEquals(SessionAgentChoice.picking("plan", over = "ask"), pick.after(SessionAgentChoice.Event.Applied("ask")))
        assertEquals(pick, pick.after(observed("build")))
        assertEquals(pick, pick.after(observed(null)))
        assertEquals(SessionAgentChoice.Server, pick.after(observed("plan")))
        assertEquals(SessionAgentChoice.Server, pick.after(observed("review")))
        assertEquals(SessionAgentChoice.Server, SessionAgentChoice.picking("plan", over = null).after(observed("review")))
    }

    @Test fun aMalformedStoredAgentPickIsNoPick() = sessionTest { h ->
        assertEquals(SessionAgentChoice.Server, SessionAgentChoice.stored(StoredAgentPick(agent = "", over = "build")))
        assertEquals(SessionAgentChoice.Server, SessionAgentChoice.stored(StoredAgentPick(agent = "")))
        assertEquals(SessionAgentChoice.Server, SessionAgentChoice.stored(StoredAgentPick(agent = "plan", over = "plan")))
        assertEquals(SessionAgentChoice.Server, SessionAgentChoice.picking("", over = "build"))
        assertEquals(StoredAgentPick(agent = "plan"), SessionAgentChoice.stored(StoredAgentPick(agent = "plan", over = "")).stored)

        val state = h.makeState(session = agentSession("build"))
        state.agentSelection.sessionAgents.set(stored(""))
        assertNull(state.sendAgent)
        assertEquals("build", state.currentAgentID)
    }

    @Test fun aStoredAgentPickKeepsTheAgentItWasPickedOver() {
        val serializer = StoredAgentPick.serializer()
        val pick = StoredAgentPick(agent = "plan", over = "build")
        val encoded = Json.encodeToString(serializer, pick)
        assertEquals("""{"agent":"plan","over":"build"}""", encoded)
        assertEquals(pick, Json.decodeFromString(serializer, encoded))
        assertEquals(StoredAgentPick(agent = "plan"), Json.decodeFromString(serializer, """{"agent":"plan"}"""))
    }

    @Test fun aSwitchOnItsWayCountsAsAppliedWhenSeenFirst() {
        val pick = SessionAgentChoice.picking("ask", over = "build")
        assertEquals(SessionAgentChoice.picking("ask", over = "plan"), pick.after(observed("plan", "plan")))
        assertEquals(SessionAgentChoice.Server, pick.after(observed("ask", "ask")))
        assertEquals(SessionAgentChoice.Server, pick.after(observed("review", "plan")))

        val back = SessionAgentChoice.picking("build", over = "build", applying = listOf("plan"))
        assertEquals(StoredAgentPick(agent = "build", over = "plan"), back.stored)
        assertEquals(back, back.after(observed("build", "plan")))
        assertEquals(SessionAgentChoice.Server, back.after(observed("build")))
        assertEquals(SessionAgentChoice.Server, back.after(SessionAgentChoice.Event.Dropped("build")))
    }

    @Test fun aSwitchElsewhereReplacesAWaitingPickWhileOpen() {
        for (fromHome in listOf(false, true)) sessionTest { h ->
            val calls = LockIsolated(listOf<String>())
            val store = h.agentStore(h.makeState(session = agentSession("build"), draft = "hello").reading(1), calls = calls)
            store.exhaustive = false
            store.send(Action.AgentPicked("plan"))
            assertEquals(stored("plan", over = "build"), store.state.sessionAgents)

            val review = agentSession("review")
            store.send(if (fromHome) Action.SessionSnapshotUpdated(review) else pageRead(1, review))
            assertEquals(emptyMap<String, StoredAgentPick>(), store.state.sessionAgents)
            assertEquals("review", store.state.currentAgentID)
            assertNull(store.state.sendAgent)

            store.send(Action.SendTapped)
            store.receive(Action.PromptAdmitted::class)
            assertEquals(listOf("prompt hello steer"), calls.value)
            h.skipInFlightEffects()
        }
    }

    @Test fun aSwitchElsewhereWhileClosedReplacesAWaitingPick() {
        for (revisited in listOf(false, true)) sessionTest { h ->
            val left = h.agentStore(h.makeState(session = agentSession("build")), calls = LockIsolated(emptyList()))
            left.send(Action.AgentPicked("plan"))
            assertEquals(stored("plan", over = "build"), left.state.sessionAgents)

            val review = agentSession("review")
            val fresh = h.makeState(session = review, draft = "hello")
            val reopened = if (revisited) checkNotNull(SessionFeature.SwitchSnapshot.from(left.state)).restore(fresh) else fresh
            assertEquals("review", reopened.currentAgentID)
            assertNull(reopened.sendAgent)

            val calls = LockIsolated(listOf<String>())
            val store = h.agentStore(reopened.reading(1), calls = calls)
            store.exhaustive = false
            store.send(pageRead(1, review))
            assertEquals(emptyMap<String, StoredAgentPick>(), store.state.sessionAgents)
            assertEquals("review", store.state.currentAgentID)
            assertNull(store.state.sendAgent)

            store.send(Action.SendTapped)
            store.receive(Action.PromptAdmitted::class)
            assertEquals(listOf("prompt hello steer"), calls.value)
            h.skipInFlightEffects()
        }
    }

    @Test fun aSendBeforeAReopenedSessionsFirstReadKeepsTheSwitchElsewhere() = sessionTest { h ->
        val left = h.agentStore(h.makeState(session = agentSession("build")), calls = LockIsolated(emptyList()))
        left.send(Action.AgentPicked("plan"))

        val calls = LockIsolated(listOf<String>())
        val store = h.agentStore(h.makeState(session = agentSession("review"), draft = "hello"), calls = calls)
        store.exhaustive = false
        store.send(Action.SendTapped)
        store.receive(Action.PromptAdmitted::class)
        assertEquals(listOf("prompt hello steer"), calls.value)
        assertEquals("review", store.state.currentAgentID)

        store.send(Action.PreviewStateReplaced(store.state.reading(1)))
        store.send(pageRead(1, agentSession("review")))
        assertEquals(emptyMap<String, StoredAgentPick>(), store.state.sessionAgents)
        h.skipInFlightEffects()
    }

    @Test fun aWaitingPickStaysWhileTheServerKeepsTheAgentItWasPickedOver() = sessionTest { h ->
        val left = h.agentStore(h.makeState(session = agentSession("build")).reading(1), calls = LockIsolated(emptyList()))
        left.exhaustive = false
        left.send(Action.AgentPicked("plan"))
        left.send(pageRead(1, agentSession("build")))
        left.send(Action.SessionSnapshotUpdated(agentSession("build")))
        assertEquals(stored("plan", over = "build"), left.state.sessionAgents)
        assertEquals("plan", left.state.currentAgentID)
        assertEquals("plan", left.state.sendAgent)

        val reopened = h.makeState(session = agentSession("build"), draft = "hello")
        assertEquals("plan", reopened.currentAgentID)
        assertEquals("plan", reopened.sendAgent)
        val calls = LockIsolated(listOf<String>())
        val store = h.agentStore(reopened.reading(1), calls = calls)
        store.exhaustive = false
        store.send(pageRead(1, agentSession("build")))
        assertEquals(stored("plan", over = "build"), store.state.sessionAgents)
        assertEquals("plan", store.state.currentAgentID)
        assertEquals("plan", store.state.sendAgent)

        store.send(Action.SendTapped)
        store.receive(Action.PromptAdmitted::class)
        assertEquals(listOf("agent ses_1 plan", "prompt hello steer"), calls.value)
        assertEquals(emptyMap<String, StoredAgentPick>(), store.state.sessionAgents)
        h.skipInFlightEffects()
    }

    @Test fun aNewerPickOutlivesAnEarlierSwitchSeenBeforeItsAnswer() {
        for (fromHome in listOf(false, true)) sessionTest { h ->
            val gate = CompletableDeferred<Unit>()
            val store = h.agentStore(h.makeState(session = agentSession("build"), draft = "hello"), calls = LockIsolated(emptyList()))
            store.holdPrompts(gate)
            store.exhaustive = false
            store.send(Action.AgentPicked("plan"))
            store.send(Action.SendTapped)
            store.send(Action.AgentPicked("ask"))

            val plan = agentSession("plan")
            if (fromHome) {
                store.send(Action.SessionSnapshotUpdated(plan))
            } else {
                store.send(Action.PreviewStateReplaced(store.state.reading(1)))
                store.send(pageRead(1, plan))
            }
            assertEquals("plan", store.state.session?.agent)
            assertEquals("ask", store.state.sendAgent)

            gate.complete(Unit)
            store.receive(Action.AgentApplied(sessionID = "ses_1", agent = "plan"))
            assertEquals(stored("ask", over = "plan"), store.state.sessionAgents)
            assertEquals("ask", store.state.sendAgent)
            h.skipInFlightEffects()
        }
    }

    @Test fun aReadWithoutAnAgentKeepsTheOneAppliedHere() = sessionTest { h ->
        val store = h.agentStore(h.makeState(session = agentSession(null)), calls = LockIsolated(emptyList()))
        store.exhaustive = false
        store.send(Action.AgentPicked("build"))
        assertEquals(stored("build", over = null), store.state.sessionAgents)
        store.send(Action.AgentApplied(sessionID = "ses_1", agent = "build"))
        store.send(Action.AgentPicked("plan"))
        store.send(Action.PreviewStateReplaced(store.state.reading(1)))
        store.send(pageRead(1, agentSession(null)))
        assertEquals("build", store.state.session?.agent)
        assertEquals(stored("plan", over = "build"), store.state.sessionAgents)
        assertEquals("plan", store.state.sendAgent)
        h.skipInFlightEffects()
    }
    @Test fun pickingTheSessionsOwnAgentBackLeavesNothingWaiting() = sessionTest { h ->
        val store = h.agentStore(h.makeState(session = agentSession("build")), calls = LockIsolated(emptyList()))
        store.send(Action.AgentPicked("plan"))
        store.send(Action.AgentPicked("build"))
        assertEquals(emptyMap<String, StoredAgentPick>(), store.state.sessionAgents)
        store.exhaustive = false
        store.send(Action.SessionSnapshotUpdated(agentSession("plan")))
        assertEquals("plan", store.state.currentAgentID)
        assertNull(store.state.sendAgent)
        h.skipInFlightEffects()
    }

    private fun TestStore<State, Action>.holdPrompts(gate: CompletableDeferred<Unit>, failure: OpenCodeClientError? = null) = updateDependencies {
        this[OpenCodeClient] = this[OpenCodeClient].copy(
            sendPrompt = { _, _, _, _, _, _, _ ->
                gate.await()
                if (failure != null) throw failure
            },
            message = { _, _, _ -> throw OpenCodeClientError("Missing", statusCode = 404) },
            pendingInputs = { _, _ -> emptyList() },
            cancelPendingInput = { _, _, _ -> },
        )
    }

    private val State.applyingAgents: List<String> get() = agentSelection.applying.map { it.agent }

    @Test fun anUnsentPickOutlivesAnEarlierOneLanding() = sessionTest { h ->
        val gate = CompletableDeferred<Unit>()
        val store = h.agentStore(h.makeState(session = agentSession("build"), draft = "hello"), calls = LockIsolated(emptyList()))
        store.holdPrompts(gate)
        store.exhaustive = false
        store.send(Action.AgentPicked("plan"))
        store.send(Action.SendTapped)
        assertEquals(listOf("plan"), store.state.applyingAgents)
        store.send(Action.AgentPicked("build"))

        store.send(Action.SessionSnapshotUpdated(agentSession("build")))
        store.send(Action.PreviewStateReplaced(store.state.reading(1)))
        store.send(pageRead(1, agentSession("build")))
        assertEquals(stored("build", over = "plan"), store.state.sessionAgents)
        assertEquals("build", store.state.sendAgent)

        gate.complete(Unit)
        store.receive(Action.AgentApplied(sessionID = "ses_1", agent = "plan"))
        assertEquals(emptyList<String>(), store.state.applyingAgents)
        assertEquals("plan", store.state.session?.agent)
        assertEquals(stored("build", over = "plan"), store.state.sessionAgents)
        assertEquals("build", store.state.sendAgent)
        h.skipInFlightEffects()
    }

    @Test fun aPickKeptForAnApplyThatFailsIsDropped() = sessionTest { h ->
        val gate = CompletableDeferred<Unit>()
        val store = h.agentStore(h.makeState(session = agentSession("build"), draft = "hello"), calls = LockIsolated(emptyList()))
        store.updateDependencies {
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                switchAgent = { _, _, _ ->
                    gate.await()
                    throw OpenCodeClientError("Agent not found", statusCode = 400)
                },
            )
        }
        store.exhaustive = false
        store.send(Action.AgentPicked("plan"))
        store.send(Action.SendTapped)
        store.send(Action.AgentPicked("build"))
        assertEquals(stored("build", over = "plan"), store.state.sessionAgents)
        gate.complete(Unit)
        store.receive(Action.PromptFailed::class)
        assertEquals(emptyList<String>(), store.state.applyingAgents)
        assertEquals(emptyMap<String, StoredAgentPick>(), store.state.sessionAgents)
        h.skipInFlightEffects()
    }

    @Test fun aWithdrawnSendStopsApplyingItsAgent() = sessionTest { h ->
        val gate = CompletableDeferred<Unit>()
        val state = h.makeState(session = agentSession("build"), draft = "hello").copy(isExternallyActive = true)
        val store = h.agentStore(state, calls = LockIsolated(emptyList()))
        store.updateDependencies {
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                switchAgent = { _, _, _ ->
                    gate.await()
                    throw OpenCodeClientError("Agent not found", statusCode = 400)
                },
            )
        }
        store.exhaustive = false
        store.send(Action.AgentPicked("plan"))
        store.send(Action.SendTapped)
        store.send(Action.AgentPicked("build"))
        store.send(Action.PendingInputCancelTapped(sentID))
        gate.complete(Unit)
        store.receive(Action.AgentApplyDropped(AgentApply.Source.Send(sentID)))
        assertEquals(emptyList<String>(), store.state.applyingAgents)
        assertEquals(emptyMap<String, StoredAgentPick>(), store.state.sessionAgents)
        h.skipInFlightEffects()
    }

    @Test fun aRestoredSendIsStillApplyingItsAgent() = sessionTest { h ->
        val store = h.agentStore(h.makeState(session = agentSession("build"), draft = "hello"), calls = LockIsolated(emptyList()))
        store.holdPrompts(CompletableDeferred())
        store.exhaustive = false
        store.send(Action.AgentPicked("plan"))
        store.send(Action.SendTapped)
        val snapshot = checkNotNull(SessionFeature.SwitchSnapshot.from(store.state))
        val restored = snapshot.restore(h.makeState(session = agentSession("build")))
        assertEquals(emptyList<String>(), restored.applyingAgents)
        store.send(Action.PreviewStateReplaced(restored))
        store.send(Action.Task)
        assertEquals(listOf("plan"), store.state.applyingAgents)
        h.skipInFlightEffects()
    }

    @Test fun aRefusedCommandOrQueuedApplyStopsApplying() = sessionTest { h ->
        val state = h.makeState(session = agentSession(), draft = "/review check main")
        val commands = listOf(OpenCodeAutocompleteCommand(name = "review", description = "Review changes"))
        val store = h.agentStore(state.copy(autocomplete = state.autocomplete.copy(commands = commands)), calls = LockIsolated(emptyList()), refuseAgent = true)
        store.exhaustive = false
        store.send(Action.AgentPicked("plan"))
        store.send(Action.SendTapped)
        assertEquals(listOf("plan"), store.state.applyingAgents)
        store.receive({ (it as? Action.Autocomplete)?.action is ComposerAutocompleteAction.CommandFinished }, "autocomplete.commandFinished")
        assertEquals(emptyList<String>(), store.state.applyingAgents)

        store.send(Action.PreviewStateReplaced(store.state.withQueuedAgentPickDue("plan")))
        assertEquals(listOf("plan"), store.state.applyingAgents)
        store.receive(Action.AgentApplyDropped(AgentApply.Source.Queued("ses_1", "plan")))
        assertEquals(emptyList<String>(), store.state.applyingAgents)
        assertEquals("plan", store.state.sendAgent)
        h.skipInFlightEffects()
    }

    @Test fun anAgentAppliedBeforeItsSendFailedIsSettled() {
        for (failsModel in listOf(false, true)) sessionTest { h ->
            val gate = CompletableDeferred<Unit>()
            val refused = OpenCodeClientError("Refused", statusCode = 400)
            val store = h.agentStore(h.modelSession(), calls = LockIsolated(emptyList()))
            store.holdPrompts(gate, failure = refused)
            store.updateDependencies {
                this[OpenCodeClient] = this[OpenCodeClient].copy(switchModel = { _, _, _ -> if (failsModel) { gate.await(); throw refused } })
            }
            store.exhaustive = false
            store.send(Action.AgentPicked("plan"))
            store.send(Action.SendTapped)
            store.send(Action.PreviewStateReplaced(store.state.reading(1)))
            gate.complete(Unit)
            store.receive(Action.PromptFailed::class)
            assertEquals("plan", store.state.session?.agent)
            assertEquals(true, store.state.refresh?.agentChanged)
            assertEquals(emptyMap<String, StoredAgentPick>(), store.state.sessionAgents)
            assertEquals(emptyList<String>(), store.state.applyingAgents)
            h.skipInFlightEffects()
        }
    }

    @Test fun anAgentAppliedBeforeItsSendWasWithdrawnIsSettled() = sessionTest { h ->
        val gate = CompletableDeferred<Unit>()
        val posting = CompletableDeferred<Unit>()
        val state = h.makeState(session = agentSession("build"), draft = "hello").copy(isExternallyActive = true)
        val store = h.agentStore(state, calls = LockIsolated(emptyList()))
        store.holdPrompts(gate)
        store.updateDependencies {
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                sendPrompt = { _, _, _, _, _, _, _ ->
                    posting.complete(Unit)
                    gate.await()
                },
            )
        }
        store.exhaustive = false
        store.send(Action.AgentPicked("plan"))
        store.send(Action.SendTapped)
        posting.await()
        store.send(Action.PendingInputCancelTapped(sentID))
        gate.complete(Unit)
        store.receive(Action.AgentApplied(sessionID = "ses_1", agent = "plan"))
        store.receive(Action.AgentApplyDropped(AgentApply.Source.Send(sentID)))
        assertEquals("plan", store.state.session?.agent)
        assertEquals(emptyMap<String, StoredAgentPick>(), store.state.sessionAgents)
        h.skipInFlightEffects()
    }

    @Test fun aDraftsAgentItsSessionAlreadyHasDoesNotWait() = sessionTest { h ->
        val created = testSession(id = "ses_new", directory = "/tmp/demo").copy(agent = "build")
        val state = h.modelDraft().withDraft("hello")
        state.agentSelection.defaultAgentID.set("build")
        val store = h.agentStore(state, calls = LockIsolated(emptyList()), refuseAgent = true)
        store.updateDependencies {
            this[OpenCodeClient] = this[OpenCodeClient].copy(createSession = { _, _, _ -> created })
        }
        store.exhaustive = false
        store.send(Action.SendTapped)
        store.receive(Action.PromptFailed::class)
        assertEquals("ses_new", store.state.session?.id)
        assertEquals(emptyMap<String, StoredAgentPick>(), store.state.sessionAgents)
        h.skipInFlightEffects()
    }

    @Test fun aReadThatPredatesAnAppliedAgentKeepsIt() = sessionTest { h ->
        val store = h.agentStore(h.makeState(session = agentSession("build")).reading(1), calls = LockIsolated(emptyList()))
        store.exhaustive = false
        store.send(Action.AgentPicked("plan"))
        store.send(Action.AgentApplied(sessionID = "ses_1", agent = "plan"))
        store.send(pageRead(1, agentSession("build")))
        assertEquals("plan", store.state.currentAgentID)

        store.send(Action.PreviewStateReplaced(store.state.reading(2)))
        store.send(pageRead(2, agentSession("build"), isRead = false))
        assertEquals("plan", store.state.currentAgentID)
        assertEquals(listOf("plan"), store.state.familySessions.map { it.agent })
        h.skipInFlightEffects()
    }

    @Test fun aReadThatPredatesASwitchSeenBeforeItsAnswerKeepsIt() = sessionTest { h ->
        val gate = CompletableDeferred<Unit>()
        val store = h.agentStore(h.makeState(session = agentSession("build"), draft = "hello"), calls = LockIsolated(emptyList()))
        store.updateDependencies {
            this[OpenCodeClient] = this[OpenCodeClient].copy(switchAgent = { _, _, _ -> gate.await() })
        }
        store.exhaustive = false
        store.send(Action.AgentPicked("plan"))
        store.send(Action.SendTapped)
        store.send(Action.PreviewStateReplaced(store.state.reading(1)))
        assertEquals(listOf("plan"), store.state.applyingAgents)

        store.send(Action.SessionSnapshotUpdated(agentSession("plan")))
        assertEquals("plan", store.state.session?.agent)
        assertEquals(true, store.state.refresh?.agentChanged)

        store.send(pageRead(1, agentSession("build")))
        assertNull(store.state.refresh)
        assertEquals("plan", store.state.session?.agent)
        assertEquals("plan", store.state.currentAgentID)

        gate.complete(Unit)
        store.receive(Action.AgentApplied(sessionID = "ses_1", agent = "plan"))
        assertEquals("plan", store.state.currentAgentID)
        assertEquals(emptyList<String>(), store.state.applyingAgents)
        h.skipInFlightEffects()
    }

    @Test fun aDefaultAgentTheProjectLacksIsNotSent() = sessionTest { h ->
        val calls = LockIsolated(listOf<String>())
        val created = testSession(id = "ses_new", directory = "/tmp/demo").copy(agent = "build")
        val state = h.modelDraft().withDraft("hello")
        state.agentSelection.defaultAgentID.set("retired")
        val store = h.agentStore(state, calls = calls)
        store.updateDependencies {
            this[OpenCodeClient] = this[OpenCodeClient].copy(createSession = { _, _, _ -> created })
        }
        store.exhaustive = false
        store.send(Action.AgentsResponse(Result.success(agents)))
        assertEquals(DefaultAgent.Server, store.state.defaultAgent)
        assertEquals("build", store.state.currentAgentID)
        assertNull(store.state.sendAgent)

        store.send(Action.SendTapped)
        store.receive(Action.PromptAdmitted::class)
        assertEquals(listOf("prompt hello steer"), calls.value)
        assertEquals(emptyMap<String, StoredAgentPick>(), store.state.sessionAgents)
        assertEquals("retired", store.state.defaultAgentID)
        h.skipInFlightEffects()
    }

    @Test fun aDefaultAgentIsCheckedAgainstTheListedAgents() {
        assertEquals(DefaultAgent.Server, DefaultAgent.parse("", agents))
        assertEquals(DefaultAgent.Offered(agents[1]), DefaultAgent.parse("plan", agents))
        assertEquals(DefaultAgent.Server, DefaultAgent.parse("plan", agents.take(1)))
        assertEquals(DefaultAgent.Unchecked("plan"), DefaultAgent.parse("plan", emptyList()))
    }

    /** A draft starts with the Settings default, which its session then keeps. */
    @Test fun aDraftStartsWithTheDefaultAgent() = sessionTest { h ->
        val project = OpenCodeProject(id = "proj_1", name = "demo", directory = "/tmp/demo")
        val created = testSession(id = "ses_new", title = "Untitled session", directory = "/tmp/demo").copy(agent = "build")
        val state = h.state { State.draft(server = testServer, draftProject = project, projects = listOf(project)) }.withDraft("hello")
        state.agentSelection.defaultAgentID.set("plan")
        val calls = LockIsolated(listOf<String>())
        val store = h.agentStore(state, calls = calls)
        store.updateDependencies {
            this[OpenCodeClient] = this[OpenCodeClient].copy(createSession = { _, _, _ -> created })
        }
        assertEquals("plan", store.state.currentAgentID)
        store.exhaustive = false
        store.send(Action.SendTapped)
        store.receive(Action.SessionCreated::class)
        store.exhaustive = true
        assertEquals(stored("plan", id = "ses_new"), store.state.sessionAgents)
        assertNull(store.state.draftAgent)
        store.receive(Action.AgentApplied(sessionID = "ses_new", agent = "plan")) { it.withAgent("plan") }
        store.receive(Action.PromptAdmitted(sessionID = "ses_new", messageID = sentID, requestEpoch = 1)) { it.admitted() }
        store.receive(Action.PendingInputsRequested(sessionID = "ses_new"))
        assertEquals(listOf("agent ses_new plan", "prompt hello steer"), calls.value)
        assertEquals(emptyMap<String, StoredAgentPick>(), store.state.sessionAgents)
        h.skipInFlightEffects()
    }

    private val zen = OpenCodeModel(modelID = "big-pickle", providerID = "opencode", name = "Big Pickle")
    private val flash = OpenCodeModel(modelID = "flash", providerID = "opencode", name = "Flash", variants = listOf("high", "max"))
    private val opus = OpenCodeModel(modelID = "opus", providerID = "opencode", name = "Opus")
    private val mini = OpenCodeModel(modelID = "mini", providerID = "opencode", name = "Mini")
    private val catalog = OpenCodeModelCatalog(models = listOf(zen, flash, opus, mini), defaultModel = zen)
    private val modelAgents = listOf(
        OpenCodeAutocompleteAgent(id = "build", name = "build", mode = "primary", model = flash.ref("max")),
        OpenCodeAutocompleteAgent(id = "plan", name = "plan", mode = "primary", model = opus.ref),
        OpenCodeAutocompleteAgent(id = "ask", name = "ask", mode = "primary"),
    )

    private fun Harness.modelDraft(): State = state {
        val project = OpenCodeProject(id = "proj_1", name = "demo", directory = "/tmp/demo")
        State.draft(server = testServer, draftProject = project, projects = listOf(project))
    }

    private fun State.catalogued(): State = copy(models = catalog.models, agentSelection = agentSelection.copy(defaultModel = zen))

    /** On a model the draft took by itself, not one picked by hand. */
    private fun State.startingOn(model: OpenCodeModelRef): State =
        copy(currentModel = model, agentSelection = agentSelection.copy(automaticModel = model))

    /** A new session starts on its agent's model, whether the agents or the catalog arrive first. */
    @Test fun aDraftStartsOnItsAgentsModel() {
        for (agentsFirst in listOf(true, false)) sessionTest { h ->
            val store = h.store(h.modelDraft())
            if (agentsFirst) {
                store.send(Action.AgentsResponse(Result.success(modelAgents))) { it.withPrimaryAgents(modelAgents).listed() }
                store.send(Action.ModelsResponse(Result.success(catalog))) { it.catalogued().startingOn(flash.ref("max")) }
            } else {
                store.send(Action.ModelsResponse(Result.success(catalog))) { it.catalogued().startingOn(zen.ref) }
                store.send(Action.AgentsResponse(Result.success(modelAgents))) {
                    it.copy(agentSelection = it.agentSelection.copy(primaryAgents = modelAgents)).startingOn(flash.ref("max")).listed()
                }
            }
        }
    }

    /** The level last picked for the agent's model wins over the agent's own. */
    @Test fun aSavedLevelWinsOverTheAgentsLevel() = sessionTest { h ->
        val state = h.modelDraft().withPrimaryAgents(modelAgents)
        state.modelVariants.set(mapOf(flash.id to "high"))
        val store = h.store(state)
        store.send(Action.ModelsResponse(Result.success(catalog))) { it.catalogued().startingOn(flash.ref("high")) }
    }

    /** A level the agent's model doesn't offer is dropped. */
    @Test fun anAgentsLevelTheModelDoesNotOfferIsDropped() = sessionTest { h ->
        val build = OpenCodeAutocompleteAgent(id = "build", name = "build", mode = "primary", model = opus.ref("max"))
        val store = h.store(h.modelDraft().withPrimaryAgents(listOf(build)))
        store.send(Action.ModelsResponse(Result.success(catalog))) { it.catalogued().startingOn(opus.ref) }
    }

    /** An agent's model the server doesn't offer leaves the draft on the server's default. */
    @Test fun anAgentsModelTheServerDoesNotOfferFallsBackToTheDefault() = sessionTest { h ->
        val missing = OpenCodeAutocompleteAgent(id = "build", name = "build", mode = "primary", model = OpenCodeModelRef(id = "gone", providerID = "opencode"))
        val store = h.store(h.modelDraft().withPrimaryAgents(listOf(missing)))
        store.send(Action.ModelsResponse(Result.success(catalog))) { it.catalogued().startingOn(zen.ref) }
    }

    /** Switching a draft's agent switches its model; a model picked by hand comes back with its agent. */
    @Test fun switchingADraftsAgentSwitchesItsModelAndKeepsAHandPick() = sessionTest { h ->
        val state = h.modelDraft().withPrimaryAgents(modelAgents).catalogued().startingOn(flash.ref("max"))
        val store = h.store(state)
        store.send(Action.AgentPicked("plan")) { it.withDraftAgent("plan").startingOn(opus.ref) }
        store.send(Action.AgentPicked("build")) { it.withDraftAgent("build").startingOn(flash.ref("max")) }
        store.send(Action.ModelPickedWithLevel(mini, level = null)) { it.copy(currentModel = mini.ref, agentSelection = it.agentSelection.copy(automaticModel = null)) }
        store.send(Action.AgentPicked("ask")) {
            // Ask names no model: it stays on the one last picked by hand.
            it.copy(agentSelection = it.agentSelection.copy(draftAgent = "ask", draftModelPicks = mapOf("build" to mini.ref))).startingOn(mini.ref)
        }
        store.send(Action.AgentPicked("build")) {
            it.copy(currentModel = mini.ref, agentSelection = it.agentSelection.copy(draftAgent = "build", automaticModel = null))
        }
    }

    /**
     * An agent with no model of its own takes the configured model, else the last one picked by
     * hand, in a draft and in an open session. Only the hand pick is a recent model.
     */
    @Test fun anAgentWithoutAModelTakesTheConfiguredOneThenTheLastPicked() {
        val plain = listOf("build", "plan").map { OpenCodeAutocompleteAgent(id = it, name = it, mode = "primary") }
        for (configured in listOf(null, opus.ref)) for (isDraft in listOf(true, false)) sessionTest { h ->
            val start = if (isDraft) h.modelDraft() else h.makeState(session = agentSession().copy(model = zen.ref))
            val store = h.store(start.withPrimaryAgents(plain))
            store.exhaustive = false
            store.send(Action.ModelsResponse(Result.success(catalog.copy(configuredModel = configured))))
            store.send(Action.ModelPickedWithLevel(mini, level = null))
            store.send(Action.AgentPicked("plan"))
            assertEquals(configured ?: mini.ref, store.state.currentModel)
            assertEquals(listOf(mini.id), store.state.recentModelIDs.value)
        }
    }

    /** A session on Build and Mini that has read [catalog] and [modelAgents]. */
    private fun Harness.modelSession(parentID: String? = null): State =
        makeState(session = agentSession().copy(model = mini.ref, parentID = parentID), draft = "hello")
            .withPrimaryAgents(modelAgents).catalogued()

    /**
     * In an open session the model follows the agent too. It waits for the next send, and
     * switching back leaves nothing waiting.
     */
    @Test fun switchingAnOpenSessionsAgentSwitchesItsModel() = sessionTest { h ->
        val calls = LockIsolated(listOf<String>())
        val store = h.agentStore(h.modelSession(), calls = calls)
        store.updateDependencies {
            this[OpenCodeClient] = this[OpenCodeClient].copy(
                switchModel = { _, sessionID, model -> calls.append("model $sessionID ${model.id}") },
            )
        }
        store.exhaustive = false
        store.send(Action.AgentPicked("plan"))
        assertEquals(opus.ref, store.state.currentModel)
        assertEquals(opus.ref, store.state.pendingModel)
        store.send(Action.AgentPicked("build"))
        assertEquals("What Build was on here, not its configured model", mini.ref, store.state.currentModel)
        assertNull(store.state.pendingModel)
        assertNull(store.state.sendAgent)

        store.send(Action.AgentPicked("plan"))
        assertTrue("Nothing is sent by picking", calls.value.isEmpty())
        assertTrue(store.state.recentModelIDs.value.isEmpty())
        assertTrue(store.state.modelVariants.value.isEmpty())
        store.send(Action.SendTapped)
        store.receive(Action.PromptAdmitted::class)
        assertEquals(listOf("agent ses_1 plan", "model ses_1 opus", "prompt hello steer"), calls.value)
        assertNull(store.state.pendingModel)
        h.skipInFlightEffects()
    }

    /** Leaving a session and coming back keeps each agent's model, and a queued send's agent. */
    @Test fun aRevisitedSessionKeepsEachAgentsModel() = sessionTest { h ->
        val left = h.store(h.modelSession().withQueuedAgentPicks(mapOf("queued" to "plan")))
        left.exhaustive = false
        left.send(Action.AgentPicked("plan"))
        val snapshot = checkNotNull(SessionFeature.SwitchSnapshot.from(left.state))
        val store = h.store(snapshot.restore(h.makeState(session = agentSession())))
        store.exhaustive = false
        assertEquals(mapOf("queued" to "plan"), store.state.queuedAgentPicks)
        store.send(Action.AgentPicked("build"))
        assertEquals(mini.ref, store.state.currentModel)
    }

    /** Each agent's model comes back after a relaunch, with only the waiting pick restored. */
    @Test fun aRelaunchedAppKeepsEachAgentsModel() = sessionTest { h ->
        val before = h.store(h.modelSession())
        before.exhaustive = false
        before.send(Action.AgentPicked("plan"))
        before.send(Action.ModelPicked(zen))

        val restored = h.makeState(session = agentSession().copy(model = mini.ref)).withPrimaryAgents(modelAgents).catalogued()
        val store = h.store(restored.copy(currentModel = zen.ref, pendingModel = zen.ref))
        store.exhaustive = false
        assertEquals("plan", store.state.sendAgent)
        store.send(Action.AgentPicked("build"))
        assertEquals(mini.ref, store.state.currentModel)
        store.send(Action.AgentPicked("plan"))
        assertEquals(zen.ref, store.state.currentModel)
    }

    /** An app killed right after a pick must not bring the agent back without its model. */
    @Test fun anAgentPickSavesItsModelAtOnce() = sessionTest { h ->
        var scheduled: OpenCodeModelRef? = null
        var saved: OpenCodeModelRef? = null
        val store = h.store(h.modelSession()) {
            this[ComposerPersistence] = ComposerPersistence(
                scheduleSessionState = { _, _, update -> scheduled = update.pendingModel },
                flush = { saved = scheduled },
            )
        }
        store.exhaustive = false
        store.send(Action.AgentPicked("plan"))
        assertEquals(opus.ref.id, saved?.id)
        store.finish()
    }

    /** A draft's hand picks go with the session it becomes. */
    @Test fun aDraftsHandPicksGoWithItsSession() = sessionTest { h ->
        val state = h.modelDraft().withPrimaryAgents(modelAgents).catalogued().copy(currentModel = mini.ref)
        val store = h.agentStore(state, calls = LockIsolated(emptyList()))
        store.exhaustive = false
        store.send(Action.AgentPicked("plan"))
        store.send(Action.SessionCreated(testSession(id = "ses_new", directory = "/tmp/demo")))
        store.send(Action.AgentPicked("build"))
        assertEquals(mini.ref, store.state.currentModel)
        h.skipInFlightEffects()
    }

    /** A subagent keeps the model it was given until its agent is switched; then the model follows. */
    @Test fun aSubagentsModelFollowsItsAgent() = sessionTest { h ->
        val store = h.store(h.modelSession(parentID = "ses_0"))
        store.exhaustive = false
        store.send(Action.AgentsResponse(Result.success(modelAgents)))
        store.send(Action.ModelsResponse(Result.success(catalog)))
        assertEquals(mini.ref, store.state.currentModel)
        assertNull(store.state.pendingModel)
        store.send(Action.AgentPicked("plan"))
        assertEquals("plan", store.state.sendAgent)
        assertEquals(opus.ref, store.state.pendingModel)
    }

    /**
     * With Agent Selection off a draft still lists agents, and starts on the model of the
     * server's default agent, which it lists first.
     */
    @Test fun agentSelectionOffStartsADraftOnTheServersDefaultAgentsModel() = sessionTest { h ->
        val state = h.modelDraft().catalogued().startingOn(zen.ref)
        state.agentSelection.isEnabled.set(false)
        state.agentSelection.defaultAgentID.set("build")
        val planFirst = listOf(modelAgents[1], modelAgents[0])
        val store = h.store(state) {
            this[Clock] = ImmediateClock()
            this[OpenCodeClient] = this[OpenCodeClient].copy(primaryAgents = { _, _ -> planFirst })
        }
        store.send(Action.AgentsRequested)
        store.receive({ it is Action.AgentsResponse && it.result.isSuccess }, "agentsResponse.success") {
            it.copy(agentSelection = it.agentSelection.copy(primaryAgents = planFirst)).startingOn(opus.ref).listed()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentSelectionComposerTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test fun switchingServersFromADraftListsTheNewServersAgents() {
        val values = DependencyValues.testing().update {
            this[OpenCodeClient] = this[OpenCodeClient].copy(primaryAgents = { server, _ ->
                val id = if (server == testServer) "build" else "review"
                listOf(OpenCodeAutocompleteAgent(id = id, name = id, mode = "primary"))
            })
        }
        DependencyValues.withValues(values) {
            val draft = State.draft(testServer, null, emptyList(), visit = 1)
            val store = Store(draft, SessionFeature(), dependencies = values)
            val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            try {
                val view = ComposeView(activity.get())
                activity.get().setContentView(view)
                view.setContent { OpenCodeAppTheme { SessionComposer(store) } }
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
                assertEquals("Build", store.state.currentAgentName)

                // Home replaced its initial draft in place: same visit and no session ID on either server.
                store.send(Action.PreviewStateReplaced(draft.copy(server = testServer.copy(url = "http://localhost:10"))))
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
                assertEquals("Review", store.state.currentAgentName)
            } finally {
                activity.pause().stop().destroy()
                store.close()
                // Drain the composition's teardown from the process-wide `AndroidUiDispatcher.Main`:
                // Robolectric drops the main looper's messages between tests, which would strand its
                // scheduled dispatch and stall the next test's effects.
                shadowOf(Looper.getMainLooper()).idle()
            }
        }
    }
}
