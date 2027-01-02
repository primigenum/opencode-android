package ai.opencode.feature.session

import ai.opencode.core.haptics.Haptic
import ai.opencode.core.log.AppLog
import ai.opencode.core.sharing.Shared
import ai.opencode.core.sharing.shared
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.cancellable
import ai.opencode.core.strings.localized
import ai.opencode.feature.session.SessionFeature.Action
import ai.opencode.feature.session.SessionFeature.State
import ai.opencode.feature.composer.AgentPickerSharedKeys
import ai.opencode.feature.composer.PendingPrompt
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.StoredAgentPick
import ai.opencode.server.model.AgentDisplayName
import ai.opencode.server.model.OpenCodeAutocompleteAgent
import ai.opencode.server.model.OpenCodeModel
import ai.opencode.server.model.OpenCodeModelCatalog
import ai.opencode.server.model.OpenCodeModelRef
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.model.offered
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlin.time.Duration.Companion.seconds

// Agent Selection (`SharedKeys.agentSelection`): the composer's agent menu. A pick waits
// per session (`sessionAgents`, with each agent's model in `sessionAgentModels`) and, like a model pick, is applied (`POST …/agent`) just
// before the next send; a draft starts with its pick, else the Settings default (`defaultAgentID`).

/** Agent Selection's part of the session's state. */
data class AgentSelectionState(
    /** The server's primary agents, as last listed. */
    val primaryAgents: List<OpenCodeAutocompleteAgent> = emptyList(),
    /** The agent a draft starts with, when picked before its first send. */
    val draftAgent: String? = null,
    /** The agent each queued send was sent with, applied when its message starts or Send Now makes it a steer (as `queuedPicks`). */
    val queuedPicks: Map<String, String> = emptyMap(),
    val queuedPickDue: String? = null,
    val applying: List<AgentApply> = emptyList(),
    /**
     * The folder `primaryAgents` were listed from: the chip mounting again (each time the
     * composer expands) asks only for another folder's.
     */
    val listedDirectory: ListedDirectory? = null,
    /** The server's default model. */
    val defaultModel: OpenCodeModel? = null,
    /** The `model` the person's OpenCode config sets. */
    val configuredModel: OpenCodeModelRef? = null,
    /** The model a draft took by itself (`agentDefaultModel`): any other on it was picked by hand. */
    val automaticModel: OpenCodeModelRef? = null,
    /** The hand-picked model each agent left in a draft goes back to. A session's are in `sessionAgentModels`. */
    val draftModelPicks: Map<String, OpenCodeModelRef> = emptyMap(),
    val isEnabled: Shared<Boolean> = shared(SharedKeys.agentSelection),
    val sessionAgents: Shared<Map<String, StoredAgentPick>> = shared(AgentPickerSharedKeys.sessionAgents),
    val sessionAgentModels: Shared<Map<String, Map<String, OpenCodeModelRef>>> = shared(AgentPickerSharedKeys.sessionAgentModels),
    val defaultAgentID: Shared<String> = shared(AgentPickerSharedKeys.defaultAgentID),
    val knownPrimaryAgents: Shared<List<OpenCodeAutocompleteAgent>> = shared(AgentPickerSharedKeys.knownPrimaryAgents),
)

/** The folder an agents list came from (null: the server's own). */
data class ListedDirectory(val directory: String?)

/** A session's agent as the composer holds it: the server's, or a pick waiting for the next send. */
internal sealed interface SessionAgentChoice {
    val waiting: String?
    val stored: StoredAgentPick?

    fun after(event: Event): SessionAgentChoice

    sealed interface Event {
        /** This phone switched the session to [agent]; [applying] are its switches still on their way. */
        data class Applied(val agent: String, val applying: List<String> = emptyList()) : Event
        data class Observed(val agent: String?, val applying: List<String> = emptyList()) : Event
        data class Dropped(val agent: String?, val applying: List<String> = emptyList()) : Event
    }

    data object Server : SessionAgentChoice {
        override val waiting: String? get() = null
        override val stored: StoredAgentPick? get() = null
        override fun after(event: Event): SessionAgentChoice = this
    }

    @ConsistentCopyVisibility
    data class Waiting private constructor(val agent: String, val over: String?) : SessionAgentChoice {
        override val waiting: String get() = agent
        override val stored: StoredAgentPick get() = StoredAgentPick(agent, over)

        override fun after(event: Event): SessionAgentChoice = when (event) {
            is Event.Applied -> picking(agent, event.agent, event.applying)
            is Event.Observed -> when (val observed = event.agent) {
                null, over -> this
                agent -> picking(agent, observed, event.applying)
                in event.applying -> picking(agent, observed, event.applying)
                else -> Server
            }
            is Event.Dropped -> if (event.agent == agent) picking(agent, agent, event.applying) else this
        }

        companion object {
            fun of(agent: String?, over: String?, applying: List<String> = emptyList()): SessionAgentChoice {
                if (agent.isNullOrEmpty()) return Server
                val base = over?.takeIf { it.isNotEmpty() }
                if (agent != base) return Waiting(agent, base)
                val other = applying.lastOrNull { it != agent && it.isNotEmpty() } ?: return Server
                return Waiting(agent, other)
            }
        }
    }

    companion object {
        fun stored(pick: StoredAgentPick?): SessionAgentChoice = Waiting.of(pick?.agent, pick?.over)

        fun picking(agent: String?, over: String?, applying: List<String> = emptyList()): SessionAgentChoice = Waiting.of(agent, over, applying)
    }
}
/** The Settings default agent, checked against the agents the project lists. */
internal sealed interface DefaultAgent {
    val id: String?

    data object Server : DefaultAgent {
        override val id: String? get() = null
    }

    data class Offered(val agent: OpenCodeAutocompleteAgent) : DefaultAgent {
        override val id: String get() = agent.id
    }

    data class Unchecked(override val id: String) : DefaultAgent

    companion object {
        fun parse(saved: String, agents: List<OpenCodeAutocompleteAgent>): DefaultAgent = when {
            saved.isEmpty() -> Server
            agents.isEmpty() -> Unchecked(saved)
            else -> agents.firstOrNull { it.id == saved }?.let(::Offered) ?: Server
        }
    }
}

/** An agent switch a send has started and not yet reported back. */
data class AgentApply(val source: Source, val sessionID: String?, val agent: String) {
    sealed interface Source {
        data class Send(val messageID: String) : Source
        data class Queued(val sessionID: String, val agent: String) : Source
        data object Command : Source
    }
}

internal fun List<AgentApply>.of(sessionID: String?): List<String> = filter { it.sessionID == sessionID }.map { it.agent }

/** Tries for the agents list, the first, then retries after 1 s and 2 s. */
internal const val agentsAttempts = 3

/** The agent menu's list, picks and applications. */
internal fun SessionFeature.reduceAgents(state: State, action: Action): Reduced<State, Action> = when (action) {
    Action.AgentsRequested -> {
        // A draft lists agents even with Agent Selection off: its model follows the agent it runs as.
        if (!state.agentSelection.isEnabled.value && state.session != null) {
            Reduced(state)
        } else if (state.primaryAgents.isNotEmpty() && state.agentSelection.listedDirectory == ListedDirectory(state.effectiveDirectory)) {
            // Already listed for this folder: the chip shows that list.
            Reduced(state)
        } else {
            val directory = state.effectiveDirectory
            val server = state.server
            val clock = clock
            val client = openCodeClient
            Reduced(
                state,
                Effect.run<Action> { send ->
                    // The chip asks once, when it mounts: a dropped request would leave the menu on
                    // "Loading Agents…" until the app restarts, so a failure retries a few times
                    // before giving up.
                    var attempt = 0
                    while (true) {
                        try {
                            send(Action.AgentsResponse(Result.success(client.primaryAgents(server, directory))))
                            return@run
                        } catch (error: OpenCodeClientError) {
                            attempt += 1
                            if (attempt >= agentsAttempts || !currentCoroutineContext().isActive) {
                                send(Action.AgentsResponse(Result.failure(error)))
                                return@run
                            }
                            clock.sleep((1 shl (attempt - 1)).seconds)
                        }
                    }
                }.cancellable(SessionFeature.CancelID.Agents, cancelInFlight = true),
            )
        }
    }

    Action.AgentsChanged ->
        if (!state.agentSelection.isEnabled.value) {
            Reduced(state)
        } else {
            Reduced(state.copy(agentSelection = state.agentSelection.copy(listedDirectory = null)), Effect.send(Action.AgentsRequested))
        }

    is Action.AgentsResponse -> {
        val agents = action.result.getOrNull()
        if (agents != null) {
            // A momentarily empty answer never replaces a list already shown.
            if (agents.isEmpty() && state.primaryAgents.isNotEmpty()) {
                Reduced(state)
            } else {
                var next = state
                if (next.primaryAgents != agents) next = next.withPrimaryAgents(agents)
                val listed = ListedDirectory(next.effectiveDirectory)
                if (agents.isNotEmpty() && next.agentSelection.listedDirectory != listed) {
                    next = next.copy(agentSelection = next.agentSelection.copy(listedDirectory = listed))
                }
                if (agents.isNotEmpty() && next.knownPrimaryAgents != agents) {
                    next.agentSelection.knownPrimaryAgents.set(agents)
                }
                Reduced(next)
            }
        } else {
            val error = action.result.exceptionOrNull()
            val summary = (error as? OpenCodeClientError)?.logSummary ?: error?.let { it::class.java.simpleName } ?: "client error"
            AppLog.network.notice("Couldn’t load agents: $summary")
            Reduced(state)
        }
    }

    is Action.AgentPicked -> {
        val id = action.agent
        if (id == state.currentAgentID) {
            Reduced(state)
        } else {
            haptics.play(Haptic.selection)
            // The agent is saved at once, so its waiting model is too: a killed app brings both back.
            val persistence = composerPersistence
            Reduced(state.pickingAgent(id), Effect.run { persistence.flush() })
        }
    }

    is Action.AgentApplied -> Reduced(state.agentApplied(action.agent, action.sessionID))

    is Action.AgentApplyDropped -> Reduced(state.droppingAgentApply(action.source))

    else -> Reduced(state)
}

/** A queued send's message started with its agent still waiting. */
internal fun SessionFeature.applyDueAgentPick(state: State): Reduced<State, Action> {
    val agent = state.queuedAgentPickDue ?: return Reduced(state)
    val next = state.withQueuedAgentPickDue(null)
    val session = next.session ?: return Reduced(next)
    return applyQueuedAgentPick(agent, session.id, next)
}

/**
 * Applies a queued send's agent once its message starts or becomes a steer. A refusal leaves the
 * pick waiting, so the next send applies it (and fails, saying why, if it's still refused).
 */
internal fun SessionFeature.applyQueuedAgentPick(agent: String, sessionID: String, state: State): Reduced<State, Action> {
    val client = openCodeClient
    val server = state.server
    val source = AgentApply.Source.Queued(sessionID, agent)
    return Reduced(
        state.startingAgentApply(AgentApply(source, sessionID, agent)),
        Effect.run { send ->
            try {
                client.switchAgent(server, sessionID, agent)
                send(Action.AgentApplied(sessionID, agent))
            } catch (error: OpenCodeClientError) {
                AppLog.send.notice("Queued agent pick not applied: ${error.logSummary}")
                send(Action.AgentApplyDropped(source))
            }
        },
    )
}

/** A draft's pick (or the default it started with) and its agents' models become its session's. */
internal fun SessionFeature.adoptDraftAgent(sessionID: String, state: State): State {
    val picked = state.draftAgent
    val models = state.agentSelection.draftModelPicks
    if (models.isNotEmpty()) state.agentSelection.sessionAgentModels.update { it + (sessionID to models) }
    val applying = state.agentSelection.applying.map { if (it.sessionID == null) it.copy(sessionID = sessionID) else it }
    val next = state.copy(agentSelection = state.agentSelection.copy(draftAgent = null, draftModelPicks = emptyMap(), applying = applying))
    if (!next.agentSelection.isEnabled.value) return next
    val agent = picked ?: next.defaultAgent.id ?: return next
    next.setAgentChoice(SessionAgentChoice.picking(agent, next.session?.agent, applying.of(sessionID)), sessionID)
    return next
}

// region `SessionFeature.State` members

val State.primaryAgents: List<OpenCodeAutocompleteAgent> get() = agentSelection.primaryAgents
fun State.withPrimaryAgents(value: List<OpenCodeAutocompleteAgent>): State =
    copy(agentSelection = agentSelection.copy(primaryAgents = value)).choosingDraftModel()

val State.draftAgent: String? get() = agentSelection.draftAgent
fun State.withDraftAgent(value: String?): State = copy(agentSelection = agentSelection.copy(draftAgent = value))

val State.queuedAgentPicks: Map<String, String> get() = agentSelection.queuedPicks
fun State.withQueuedAgentPicks(value: Map<String, String>): State = copy(agentSelection = agentSelection.copy(queuedPicks = value))

val State.queuedAgentPickDue: String? get() = agentSelection.queuedPickDue

fun State.withQueuedAgentPickDue(value: String?): State = copy(agentSelection = agentSelection.copy(queuedPickDue = value))

val State.sessionAgents: Map<String, StoredAgentPick> get() = agentSelection.sessionAgents.value
val State.defaultAgentID: String get() = agentSelection.defaultAgentID.value
val State.knownPrimaryAgents: List<OpenCodeAutocompleteAgent> get() = agentSelection.knownPrimaryAgents.value

internal val State.defaultAgent: DefaultAgent get() = DefaultAgent.parse(defaultAgentID, primaryAgents)

private fun State.knownSession(sessionID: String): OpenCodeSession? =
    session?.takeIf { it.id == sessionID } ?: familySessions.firstOrNull { it.id == sessionID }

private fun Map<String, StoredAgentPick>.with(sessionID: String, choice: SessionAgentChoice): Map<String, StoredAgentPick> {
    val stored = choice.stored ?: return this - sessionID
    return this + (sessionID to stored)
}

private fun State.setAgentChoice(choice: SessionAgentChoice, sessionID: String) {
    agentSelection.sessionAgents.update { it.with(sessionID, choice) }
}

private fun State.reconcileAgentChoice(event: SessionAgentChoice.Event, sessionID: String) {
    if (sessionID !in sessionAgents) return
    agentSelection.sessionAgents.update { it.with(sessionID, SessionAgentChoice.stored(it[sessionID]).after(event)) }
}

/**
 * Reconciles the waiting pick with the agent the server reports. Returns the state, whose read in
 * flight keeps a switch seen before its answer, and [observed] with the agent to keep.
 */
internal fun State.adoptServerAgent(observed: OpenCodeSession): Pair<State, OpenCodeSession> {
    val current = session?.takeIf { it.id == observed.id } ?: return this to observed
    val applying = agentSelection.applying.of(current.id)
    val agent = observed.agent
    reconcileAgentChoice(SessionAgentChoice.Event.Observed(agent, applying), current.id)
    val next = if (agent != null && agent != current.agent && agent in applying) {
        copy(refresh = refresh?.copy(agentChanged = true))
    } else {
        this
    }
    // Switching to the agent a session already ran as stores nothing on the server.
    return next to if (agent == null && current.agent != null) observed.copy(agent = current.agent) else observed
}

internal fun State.keepAgentWaiting(agent: String, sessionID: String) {
    if (SessionAgentChoice.stored(sessionAgents[sessionID]).waiting == agent) return
    setAgentChoice(SessionAgentChoice.picking(agent, knownSession(sessionID)?.agent, agentSelection.applying.of(sessionID)), sessionID)
}
private fun State.withAgentApplies(value: List<AgentApply>): State =
    if (value == agentSelection.applying) this else copy(agentSelection = agentSelection.copy(applying = value))

internal fun State.startingAgentApply(apply: AgentApply): State =
    withAgentApplies(agentSelection.applying.filterNot { it.source == apply.source } + apply)

internal fun State.trackingAgentApply(pending: PendingPrompt): State {
    val agent = pending.agent
    if (agent == null || pending.waitsBehindRun) return this
    return startingAgentApply(AgentApply(AgentApply.Source.Send(pending.messageID), session?.id, agent))
}

internal fun State.droppingAgentApply(source: AgentApply.Source): State {
    val dropped = agentSelection.applying.firstOrNull { it.source == source } ?: return this
    val next = withAgentApplies(agentSelection.applying - dropped)
    val sessionID = dropped.sessionID ?: return next
    next.reconcileAgentChoice(SessionAgentChoice.Event.Dropped(next.knownSession(sessionID)?.agent, next.agentSelection.applying.of(sessionID)), sessionID)
    return next
}

/** The server has [agent] for [sessionID]: a pick it matches no longer waits. */
fun State.agentApplied(agent: String, sessionID: String): State {
    val landed = agentSelection.applying.firstOrNull { it.agent == agent && (it.sessionID == sessionID || it.sessionID == null) }
    var next = if (landed == null) this else withAgentApplies(agentSelection.applying - landed)
    next.reconcileAgentChoice(SessionAgentChoice.Event.Applied(agent, next.agentSelection.applying.of(sessionID)), sessionID)
    val index = familySessions.indexOfFirst { it.id == sessionID }
    if (index >= 0 && familySessions[index].agent != agent) {
        next = next.copy(familySessions = familySessions.toMutableList().also { it[index] = it[index].copy(agent = agent) })
    }
    val session = next.session
    if (session != null && session.id == sessionID) {
        if (session.agent != agent) next = next.copy(session = session.copy(agent = agent))
        if (next.refresh != null) next = next.copy(refresh = next.refresh.copy(agentChanged = true))
    }
    // A call on a family member off screen holds its own copy.
    val voice = next.voice
    if (voice != null && voice.target.sessionID == sessionID && voice.pendingAgent == agent) {
        next = next.copy(voice = voice.copy(pendingAgent = null))
    }
    return next
}

internal val State.agentChoice: SessionAgentChoice
    get() {
        val session = session ?: return SessionAgentChoice.Server
        val stored = sessionAgents[session.id] ?: return SessionAgentChoice.Server
        return SessionAgentChoice.stored(stored).after(SessionAgentChoice.Event.Observed(session.agent, agentSelection.applying.of(session.id)))
    }

private val State.chosenDraftAgent: String? get() = draftAgent ?: defaultAgent.id

/**
 * The agent the composer shows: this session's pick, else the agent the server reports for it; a
 * draft's pick, else the Settings default.
 */
val State.currentAgentID: String?
    get() {
        val session = session ?: return chosenDraftAgent ?: primaryAgents.firstOrNull()?.id
        return agentChoice.waiting ?: session.agent ?: primaryAgents.firstOrNull()?.id
    }
val State.currentAgentName: String
    get() {
        val id = currentAgentID
        return primaryAgents.firstOrNull { it.id == id }?.displayName ?: AgentDisplayName.of(id) ?: localized(R.string.session_agent_fallback_name)
    }

/**
 * The agent the next send runs as. With Agent Selection off a draft sends none, so it's the
 * server's default, which the server lists first.
 */
private val State.modelAgent: OpenCodeAutocompleteAgent?
    get() {
        val id = if (agentSelection.isEnabled.value) currentAgentID else primaryAgents.firstOrNull()?.id
        return primaryAgents.firstOrNull { it.id == id }
    }

/** The agent's model until a hand pick: its own when the server offers it, else the one a new session starts on. */
private val State.agentDefaultModel: OpenCodeModelRef?
    get() {
        val levels = modelVariants.value
        val own = models.offered(modelAgent?.model, levels)
        if (own != null) return own
        return OpenCodeModelCatalog(models, agentSelection.defaultModel, agentSelection.configuredModel).newSessionModel(levels, recentModelIDs.value)
    }

/** A draft without a hand pick follows its agent, the catalog and the recents as they arrive. */
internal fun State.choosingDraftModel(): State {
    if (session != null || currentModel != agentSelection.automaticModel) return this
    val model = agentDefaultModel
    return copy(currentModel = model, agentSelection = agentSelection.copy(automaticModel = model))
}

/**
 * The model follows the agent: the last agent's is kept for it (a draft's only when picked by
 * hand), and the new agent's comes back. In a session it waits for the next send, as a hand pick does.
 */
private fun State.pickingAgent(id: String): State {
    val session = session
    var picks = if (session == null) agentSelection.draftModelPicks else agentSelection.sessionAgentModels.value[session.id].orEmpty()
    val previous = currentAgentID
    val model = currentModel
    if (previous != null) {
        val keepsModel = model != null && (session != null || model != agentSelection.automaticModel)
        picks = if (keepsModel) picks + (previous to model) else picks - previous
    }
    // A model saved for the agent may have gone from the server since.
    val saved = picks[id]?.takeIf { models.isEmpty() || SessionFeature.catalog(models, offers = it) }
    if (session == null) {
        val draft = copy(currentModel = saved, agentSelection = agentSelection.copy(draftAgent = id, draftModelPicks = picks, automaticModel = null))
        return if (saved == null) draft.choosingDraftModel() else draft
    }
    val applying = agentSelection.applying.of(session.id)
    setAgentChoice(SessionAgentChoice.picking(id, session.agent, applying), session.id)
    agentSelection.sessionAgentModels.update { it + (session.id to picks) }
    val picked = saved ?: agentDefaultModel ?: return this
    return copy(currentModel = picked, pendingModel = if (picked == session.model) null else picked)
}

/** The agent a send applies first, or null when the session already has it. */
val State.sendAgent: String? get() = if (session == null) chosenDraftAgent else agentChoice.waiting

/** The pick a send or a call's request would apply now, while Agent Selection is on. */
val State.waitingAgent: String? get() = if (agentSelection.isEnabled.value) sendAgent else null

// endregion
