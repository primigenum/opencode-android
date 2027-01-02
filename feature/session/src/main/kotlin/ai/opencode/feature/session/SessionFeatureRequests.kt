package ai.opencode.feature.session

import ai.opencode.core.store.map
import ai.opencode.server.model.OpenCodePendingRequests
import ai.opencode.feature.composer.DraftState
import ai.opencode.feature.composer.RequestAnswering
import ai.opencode.feature.composer.RequestArrivalGuard
import ai.opencode.feature.composer.RequestReplies
import ai.opencode.feature.composer.RequestBar
import ai.opencode.feature.composer.RequestDockFeature
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.log.AppLog
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.cancellable
import ai.opencode.core.strings.localized
import ai.opencode.feature.session.SessionFeature.Action
import ai.opencode.feature.session.SessionFeature.State
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.model.OpenCodeFormRequest
import ai.opencode.server.model.OpenCodePermissionReply
import ai.opencode.server.model.OpenCodePermissionRequest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.time.Duration.Companion.seconds
import ai.opencode.core.sound.SoundEffect
import ai.opencode.core.experiments.ExperimentalFeature

// Pending requests (permissions, questions, forms).

/**
 * A permission or form awaiting an answer from some session. Kotlin can't add a supertype to
 * `:server` types, so each request is wrapped.
 */
sealed interface PendingRequest {
    val id: String
    val sessionID: String

    data class Permission(val request: OpenCodePermissionRequest) : PendingRequest {
        override val id: String get() = request.id
        override val sessionID: String get() = request.sessionID
    }

    data class Form(val request: OpenCodeFormRequest) : PendingRequest {
        override val id: String get() = request.id
        override val sessionID: String get() = request.sessionID
    }
}

/** The call's session and its title, for renames. */
data class VoiceSessionName(
    val sessionID: String?,
    val title: String?,
)

/** Pending requests. Null: the action passes on. */
internal fun SessionFeature.reduceRequests(state: State, action: Action): Reduced<State, Action>? {
    when (action) {
        is Action.PendingRequestsResponse -> {
            if (state.session?.id != action.sessionID) return Reduced(state)
            val result = action.result
            val requests = result.getOrNull()
            return if (requests != null) {
                pendingRequestsLoaded(action.sessionID, requests, state)
            } else {
                val error = result.exceptionOrNull()
                    ?.let { it as? OpenCodeClientError ?: it.message?.let(::OpenCodeClientError) }
                    ?: OpenCodeClientError.unreachable()
                pendingRequestsFailed(error, state)
            }
        }

        is Action.AutoAcceptFailed -> {
            val inFamily = state.session?.id == action.sessionID || state.familySessions.any { it.id == action.sessionID }
            return if (inFamily) autoAcceptFailed(action.permission, action.arrival, state) else Reduced(state)
        }

        is Action.RequestsConnectionChanged -> {
            // A catalogue failure can land after SSE connected. Even a repeated
            // healthy snapshot earns one retry; the loading guard coalesces it.
            val models = if (action.isAvailable && state.modelsLoadError != null) loadModelsIfNeeded(state) else Reduced(state)
            if (state.requestsConnectionIsAvailable == action.isAvailable) return models
            var next = models.state.withRequestsConnectionIsAvailable(action.isAvailable)
                .copy(streamIsHealthy = action.isAvailable && state.streamIsHealthy)
                .withRequestLoadError(null)
            if (!action.isAvailable) {
                next = next.withRequestLoadAttempt(null).withRequestArrivalsAreLive(false)
                    .withRequestFailureAwaitingReconnect(true).copy(pendingWorkPollSeconds = null)
                // This read may predate the gap (including a local buffer overflow). Do not let
                // reconnect join it or replay its pre-gap deltas over REST.
                next = next.copy(liveText = emptyMap())
                val abandon = abandonRefresh(next)
                // Nothing here asks a server that isn't answering: retrying reads into a dead route
                // can stall a VPN tunnel. Home's connection loop finds it again, and the reconnect
                // re-reads.
                val quiet = quietServerPolling(abandon.state)
                return Reduced(quiet.state, Effect.merge(abandon.effect, quiet.effect))
            }
            val attempt = if (next.requestFailureAwaitingReconnect) {
                RequestDockFeature.State.LoadAttempt.Reconnect
            } else {
                RequestDockFeature.State.LoadAttempt.Initial
            }
            // Whatever failed for lack of a server gets one quiet second chance now that Home has heard from it again.
            val recovery = ArrayList<Effect<Action>>()
            if (next.earlierHistoryRetriesOnReconnect) {
                next = next.copy(earlierHistoryRetriesOnReconnect = false)
                recovery += Effect.send(Action.ShowEarlierTapped)
            }
            if (next.loadError != null && next.items.isEmpty() && next.session != null) {
                next = next.copy(loadError = null, isLoading = true)
                recovery += Effect.send(Action.RefreshRequested(RefreshReason.Reconnect))
            }
            val started = startPendingWork(next, attempt)
            val watched = watchdog(started.state)
            return Reduced(watched.state, Effect.merge(listOf(models.effect, started.effect, watched.effect) + recovery))
        }

        is Action.RequestDock -> return reduceRequestDock(action.action, state)

        else -> return null
    }
}

/** Where an automatic reply to one permission request stands. A failed one is left to the person. */
enum class AutoAcceptAttempt { Sent, Failed }

/** How a request's arrival in the dock is announced. */
enum class RequestArrival { Quiet, Waiting, Live }

private fun SessionFeature.pendingRequestsLoaded(sessionID: String, fetched: OpenCodePendingRequests, state: State): Reduced<State, Action> {
    // Requests dock in the composer's place; nothing opens on its own. A catch-up card's waiting
    // requests were already there.
    val arrival = when {
        !state.readsOnView && !state.hasLoadedPendingRequests -> RequestArrival.Quiet
        state.requestArrivalsAreLive -> RequestArrival.Live
        else -> RequestArrival.Waiting
    }
    var requests = fetched
    var accepting: Effect<Action> = Effect.none()
    var attempts = state.autoAcceptAttempts
    if (attempts.isNotEmpty()) {
        val pending = fetched.permissions.mapTo(HashSet()) { it.id }
        attempts = attempts.filterKeys { it in pending }
    }
    val features = experimentalFeatures
    val autoAccepts = fetched.permissions.isNotEmpty() && features(ExperimentalFeature.autoAcceptPermissions)
    if (!autoAccepts && AutoAcceptAttempt.Sent in attempts.values) {
        attempts = attempts.mapValues { AutoAcceptAttempt.Failed }
        accepting = Effect.cancel(SessionFeature.CancelID.AutoAccept)
    }
    if (autoAccepts) {
        val docked = state.requestDock.permissionRequests.mapTo(HashSet()) { it.id }
        val (asking, accepted) = fetched.permissions.partition {
            it.requiresApproval || it.id in docked || attempts[it.id] == AutoAcceptAttempt.Failed
        }
        requests = fetched.copy(permissions = asking)
        val sending = accepted.filter { it.id !in attempts && it.id !in state.requestDock.completedRequestIDs }
        if (sending.isNotEmpty()) {
            attempts = attempts + sending.associate { it.id to AutoAcceptAttempt.Sent }
            val server = state.server
            accepting = Effect.run<Action> { send ->
                for (permission in sending) {
                    currentCoroutineContext().ensureActive()
                    val failed = if (!features(ExperimentalFeature.autoAcceptPermissions)) {
                        true
                    } else {
                        try {
                            openCodeClient.replyPermission(server, permission.sessionID, permission.id, OpenCodePermissionReply.Once, null)
                            false
                        } catch (error: OpenCodeClientError) {
                            currentCoroutineContext().ensureActive()
                            AppLog.app.notice { "Auto-accept failed: ${error.logSummary}" }
                            !error.requestSettled
                        } catch (error: Exception) {
                            currentCoroutineContext().ensureActive()
                            AppLog.app.notice { "Auto-accept failed: ${error::class.java.simpleName}" }
                            true
                        }
                    }
                    if (failed) send(Action.AutoAcceptFailed(sessionID, permission, arrival))
                }
            }.cancellable(SessionFeature.CancelID.AutoAccept)
        }
    }
    val reconciled = state.requestDock.reconciled(requests, state.familySessions.map { it.id }.toSet()) { dock ->
        restoringPersistedAnswers(dock, state)
    }
    var next = state.copy(requestDock = reconciled.state, autoAcceptAttempts = attempts)
    if (reconciled.clearedSelection && next.activePicker == State.ActivePicker.requests) next = next.copy(activePicker = null)
    if (!next.readsOnView) next = next.copy(hasLoadedPendingRequests = true)
    if (!next.requestArrivalsAreLive) next = next.withRequestArrivalsAreLive(true)
    announceArrival(reconciled.arrived, arrival, next)
    return Reduced(next, accepting)
}

private fun SessionFeature.autoAcceptFailed(
    permission: OpenCodePermissionRequest,
    arrival: RequestArrival,
    state: State,
): Reduced<State, Action> {
    if (state.autoAcceptAttempts[permission.id] != AutoAcceptAttempt.Sent) return Reduced(state)
    val dock = state.requestDock
    val requests = OpenCodePendingRequests(dock.permissionRequests.filter { it.id != permission.id } + permission, dock.formRequests)
    val reconciled = dock.reconciled(requests, state.familySessions.map { it.id }.toSet()) { restoringPersistedAnswers(it, state) }
    var next = state.copy(
        requestDock = reconciled.state.copy(
            requestLoadAttempt = dock.requestLoadAttempt,
            requestFailureAwaitingReconnect = dock.requestFailureAwaitingReconnect,
            requestLoadError = dock.requestLoadError,
        ),
        autoAcceptAttempts = state.autoAcceptAttempts + (permission.id to AutoAcceptAttempt.Failed),
    )
    if (reconciled.clearedSelection && next.activePicker == State.ActivePicker.requests) next = next.copy(activePicker = null)
    announceArrival(reconciled.arrived, arrival, next)
    return Reduced(next)
}

private fun SessionFeature.announceArrival(arrived: Boolean, arrival: RequestArrival, state: State) {
    // A call's bar takes the dock's place and has its own cues.
    val announcesArrivals = arrival != RequestArrival.Quiet
    if (RequestAnswering.announcesArrival(arrived, announcesArrivals, state.callOwnsAudio, state.isCovered, sceneWindow.isFront)) {
        haptics.play(Haptic.attention)
        // Never for what was already waiting when the screen opened or reconnected.
        if (arrival == RequestArrival.Live && state.requestArrivalsAreLive && experimentalFeatures(ExperimentalFeature.soundEffects)) {
            soundEffects.play(SoundEffect.needsInput)
        }
    }
}

private fun SessionFeature.pendingRequestsFailed(error: OpenCodeClientError, state: State): Reduced<State, Action> {
    val attempt = state.requestLoadAttempt
    var next = state.withRequestLoadAttempt(null)
    if (!next.requestsConnectionIsAvailable) return Reduced(next)
    when (attempt) {
        RequestDockFeature.State.LoadAttempt.Initial -> {
            // A first failure while connected may be a warm-up hiccup. Retry once before treating it
            // as settled; a reconnect also retries (below).
            next = next.withRequestFailureAwaitingReconnect(true)
            if (!sessionTimers.requestRetry) return Reduced(next)
            val clock = clock
            return Reduced(
                next,
                Effect.run<Action> { send ->
                    clock.sleep(2.seconds)
                    send(Action.requestsAutoRetry)
                }.cancellable(SessionFeature.CancelID.RequestsRetry, cancelInFlight = true),
            )
        }
        RequestDockFeature.State.LoadAttempt.Reconnect, RequestDockFeature.State.LoadAttempt.Manual -> {
            next = next.withRequestFailureAwaitingReconnect(true).withRequestLoadError(error.message)
        }
        // Periodic projection failures stay quiet. Keep a previously settled failure visible until a
        // successful authoritative snapshot lands.
        null -> Unit
    }
    return Reduced(next)
}

private fun SessionFeature.reduceRequestDock(action: RequestDockFeature.Action, state: State): Reduced<State, Action> = when (action) {
    is RequestDockFeature.Action.ReviewRequestSelected,
    is RequestDockFeature.Action.QuestionPageChanged,
    is RequestDockFeature.Action.CollapseChanged,
    is RequestDockFeature.Action.FormValueChanged,
    -> Reduced(state)

    is RequestDockFeature.Action.SheetTapped -> {
        if (state.formRequests.none { it.id == action.id }) {
            Reduced(state)
        } else {
            Reduced(state.withSelectedRequestID(action.id).copy(activePicker = State.ActivePicker.requests))
        }
    }

    RequestDockFeature.Action.RefreshTapped -> {
        val next = state.withRequestLoadAttempt(RequestDockFeature.State.LoadAttempt.Manual).withRequestLoadError(null)
        Reduced(next, refreshRequests(next))
    }

    RequestDockFeature.Action.AutoRetry -> {
        if (!state.requestsConnectionIsAvailable || state.requestLoadAttempt != null || !state.requestFailureAwaitingReconnect) {
            Reduced(state)
        } else {
            startPendingWork(state, RequestDockFeature.State.LoadAttempt.Reconnect)
        }
    }

    is RequestDockFeature.Action.PermissionReplyTapped ->
        dock(state, RequestReplies.replyPermission(state.requestDock, action.id, action.reply, action.message, state.server))

    is RequestDockFeature.Action.FormSubmitTapped ->
        dock(state, RequestReplies.submitForm(state.requestDock, action.id, state.server, state.effectiveDirectory))

    is RequestDockFeature.Action.FormCancelTapped ->
        dock(state, RequestReplies.cancelForm(state.requestDock, action.id, action.message, state.server, state.effectiveDirectory))

    RequestDockFeature.Action.DismissTapped -> dismissRequest(state)

    is RequestDockFeature.Action.BarSent -> {
        if (!state.isAnsweringRequest || state.dockRequestID != action.requestID) Reduced(state) else sendRequestBar(state)
    }

    // A choice changed: your own words became the answer, or were set aside.
    RequestDockFeature.Action.CustomMarkTapped -> Reduced(state.copy(requestDock = RequestReplies.customMarkTapped(state.requestDock, state.draft)))

    is RequestDockFeature.Action.ResponseFinished -> {
        // A live event stream proves the credentials, so a 401 refused only this reply.
        val error = action.error?.let {
            if (it.statusCode == 401 && state.streamIsHealthy) it.copy(message = localized(R.string.session_request_reply_refused)) else it
        }
        val settled = RequestReplies.responseFinished(
            state.requestDock, action.sessionID, action.requestID, error, state.familySessions.map { it.id }.toSet(),
            dismissal = action.dismissal,
        )
        if (settled == null) {
            Reduced(state)
        } else {
            var next = state.copy(requestDock = settled.state)
            if (settled.clearedSelection && next.activePicker == State.ActivePicker.requests) next = next.copy(activePicker = null)
            Reduced(next, refreshRequests(next))
        }
    }
}

/** A dock reply flow's result, on the session. */
private fun dock(
    state: State,
    reduced: Reduced<RequestDockFeature.State<DraftState>, RequestDockFeature.Action>,
): Reduced<State, Action> = Reduced(state.copy(requestDock = reduced.state), reduced.effect.map(Action::RequestDock))

/** × (or TalkBack escape): cancels the docked form or rejects the docked permission, with the bar's words; a recording into the bar stops. */
private fun SessionFeature.dismissRequest(state: State): Reduced<State, Action> {
    if (state.dockRequestID == null || state.respondingRequestIDs.isNotEmpty()) return Reduced(state)
    // A held mic's words are in its bar until it stops.
    val reason = if (state.isAnsweringRequest) state.dictationHold?.text ?: state.draft else null
    var next = state
    var stop: Effect<Action> = Effect.none()
    if (next.isAnsweringRequest && next.hasLiveDictationHere) {
        val stopped = stopDictation(next)
        next = stopped.state
        stop = stopped.effect
    }
    val responded = dock(next, RequestReplies.dismissRequest(next.requestDock, reason, next.server, next.effectiveDirectory))
    return Reduced(responded.state, Effect.merge(stop, responded.effect))
}

/** Sends the bar while it answers a request: the next page, the answer, or Deny/Dismiss with its words as what to do instead. */
internal fun SessionFeature.sendRequestBar(state: State): Reduced<State, Action> {
    val id = state.dockRequestID
    if (id == null || state.respondingRequestIDs.isNotEmpty() || RequestReplies.holdsAnswer(state.requestDock, id)) return Reduced(state)
    // Deny/Dismiss carries the bar's words, and stops a recording into it, as × does.
    if (state.requestBar is RequestBar.Decline) return dismissRequest(state)
    return dock(state, RequestReplies.sendRequestBar(state.requestDock, state.draft, reason = null, state.server, state.effectiveDirectory))
}

/**
 * Takes the composer for a request, moves the bar's words between pages and requests, and gives
 * the composer back. A recording into an answer never outlives it: it ends with the page or
 * request it was for.
 */
internal fun SessionFeature.reconcileAnswering(old: AnswerContext, state: State): Reduced<State, Action> {
    val new = state.answerContext
    if (new.wants && !state.isAnsweringRequest) return Reduced(guardArrival(state.beginAnswering()))
    if (!state.isAnsweringRequest) return Reduced(state)
    if (!new.wants) {
        var next = state
        var stop: Effect<Action> = Effect.none()
        if (next.hasLiveDictationHere) {
            val stopped = stopDictation(next)
            next = stopped.state
            stop = stopped.effect
        }
        next = next.endAnswering()
        // A message that was waiting on its uploads goes now, if they're done.
        val sent = sendIfUploadsFinished(next)
        return Reduced(sent.state, Effect.merge(stop, sent.effect))
    }
    var next = if (old.requestID == new.requestID) state else guardArrival(state)
    // Compared with what the bar shows, not the last context: a reduce nested in another sees the same change twice.
    if (next.answerShownTarget == new.target) return Reduced(next)
    // A hands-free recording's words so far stay with the page they were said on.
    val hold = next.dictationHold
    if (hold != null && hold.isLocked) next = next.withHeldDictation(hold)
    var stop: Effect<Action> = Effect.none()
    if (next.hasLiveDictationHere) {
        val stopped = stopDictation(next)
        next = stopped.state
        stop = stopped.effect
    }
    return Reduced(next.moveAnswer(), stop)
}

private fun SessionFeature.guardArrival(state: State): State {
    val id = state.dockRequestID ?: return state
    if (!sessionTimers.requestArrivalGuard) return state
    return state.updateRequestDock { it.arrival(RequestArrivalGuard.Event.Docked(id, clock.now())) }
}
