package ai.opencode.feature.drawer

import ai.opencode.core.dependencies.BackgroundTimeClient
import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.diagnostics.PerfTimeline
import ai.opencode.core.log.AppLog
import ai.opencode.core.log.logDescription
import ai.opencode.core.log.logSummary
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.Reducer
import ai.opencode.core.store.Send
import ai.opencode.core.store.cancellable
import ai.opencode.feature.session.ServerFlowTunables
import ai.opencode.server.ConnectionRoute
import ai.opencode.server.EventStreamOverflow
import ai.opencode.server.LocalNetworkAccess
import ai.opencode.server.LocalNetworkPermission
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeServerEvent
import ai.opencode.server.ServerLinkClient
import ai.opencode.server.ServerLinkReset
import ai.opencode.server.UrlErrorCode
import ai.opencode.server.retry.NetworkPathClient
import ai.opencode.server.retry.NetworkRetry
import ai.opencode.server.retry.RetryPolicy
import ai.opencode.server.retry.RetrySchedule
import ai.opencode.server.retry.RetryVerdict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.yield
import java.time.Duration as JavaDuration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Carries a better address found by a foreground or reroute probe to the running event stream.
 * The stream brings it up beside the live one and swaps once it answers, so the old stream is only
 * closed when the new one is ready.
 */
class HomeConnectionSignals {
    private val swaps = Channel<OpenCodeServer>(Channel.CONFLATED)

    val swapRequests: ReceiveChannel<OpenCodeServer> get() = swaps

    fun requestSwap(server: OpenCodeServer) {
        swaps.trySend(server)
    }

    companion object Key : DependencyKey<HomeConnectionSignals> {
        override val liveValue: HomeConnectionSignals by lazy { HomeConnectionSignals() }
        override val testValue: HomeConnectionSignals get() = HomeConnectionSignals()
    }
}

/**
 * The event-stream lifecycle, retry timers, and last-known activity deadline. Home reconciles REST
 * snapshots into its session list and coordinates requests on open screens; those operations can
 * settle this child's connection state (`HomeFeatureConnection.kt`).
 *
 * Its cancellation identities are Home's ([HomeFeature.CancelID]): Home also cancels retries after
 * an authoritative snapshot settles, so both sides name the same effects.
 */
class HomeConnectionFeature : Reducer<HomeConnectionFeature.State, HomeConnectionFeature.Action> {
    private sealed interface StreamAttemptSignal {
        data class Event(val attempt: Int, val server: OpenCodeServer, val event: OpenCodeServerEvent) : StreamAttemptSignal
        data class Ended(val attempt: Int, val server: OpenCodeServer, val error: Throwable?) : StreamAttemptSignal
        data class Swap(val server: OpenCodeServer) : StreamAttemptSignal
    }

    private data class StreamAttemptEnd(val server: OpenCodeServer, val error: Throwable?)
    data class State(
        val server: OpenCodeServer,
        val connectionStatus: ConnectionStatus = ConnectionStatus.connected,
        /** Why the event stream last failed for good. */
        val connectionErrorMessage: String? = null,
        /**
         * The server refused the credentials with a 401: retrying can't help until they're edited
         * or the server is paired again.
         */
        val credentialsRejected: Boolean = false,
        /** A live stream has connected in this process. */
        val hasConnected: Boolean = false,
        /** The view's task owns the event stream, so foregrounding can restart it. */
        val isStreaming: Boolean = false,
        val isEventStreamLive: Boolean = false,
        /** Bookkeeping, not shown. */
        val snapshotFailures: Int = 0,
        val lastKnownActivityDeadline: Instant? = null,
        /** A reconnect has outlasted `ServerFlowTunables.grace`, or the person asked for it: screens may say so. */
        val showsRecovery: Boolean = false,
        /**
         * Between losing the server (or launching without it) and hearing from it again, timed by
         * [HomeFeature.CancelID.ConnectionGrace].
         */
        val isRecovering: Boolean = false,
        /** Attempts that failed since the reconnect began. */
        val recoveryFailures: Int = 0,
        /** `ServerFlowTunables.offlineGrace` has passed: the next failure, or the second in all, reads as Offline. */
        val offlineGraceElapsed: Boolean = false,
        /** Left for the background and not yet active again. */
        val isInBackground: Boolean = false,
        val backgroundGeneration: Int = 0,
        val liveUpdatesHoldExpired: Boolean = false,
    ) {
        @Suppress("EnumEntryName")
        enum class ConnectionStatus { reconnecting, connected, disconnected }

        val isConnected: Boolean get() = connectionStatus == ConnectionStatus.connected

        /**
         * What screens show. A reconnect stays quiet through its grace, so a handoff, a cold launch
         * or a return to the app that recovers in a moment shows nothing at all.
         */
        val displayedStatus: ConnectionStatus
            get() = if (connectionStatus == ConnectionStatus.reconnecting && !showsRecovery) ConnectionStatus.connected else connectionStatus

        /**
         * Whether becoming active should restart the event stream and read Home again: after the
         * background (the stream may have been cut meanwhile), without a live stream, or after a
         * stream silent long enough ([foregroundSilence]) to have missed its heartbeats. A
         * notification shade or a system dialog over the app leaves a healthy stream alone.
         */
        fun resyncsWhenActive(silence: Duration?): Boolean {
            if (credentialsRejected) return false
            return isInBackground || !isEventStreamLive || (silence ?: Duration.ZERO) >= foregroundSilence
        }

        /** Heard from the server: the reconnect, and its timer, are over. */
        fun settleRecovery(): State =
            copy(isRecovering = false, showsRecovery = false, recoveryFailures = 0, offlineGraceElapsed = false)
    }

    sealed interface Action {
        data object Task : Action
        data object SceneEnteredBackground : Action
        data class LiveUpdatesHoldEnded(val generation: Int) : Action

        /** The app became active again (from the background, or from a brief interruption such as the notification shade). */
        data object SceneBecameActive : Action
        data class ServerConnected(val server: OpenCodeServer) : Action
        data class EventStreamFailed(val error: OpenCodeClientError) : Action
        data object ConnectionLost : Action
        data object SnapshotFailed : Action
        data object SnapshotRetryRequested : Action
        data object LastKnownActivityExpired : Action
        data object NetworkRerouted : Action
        data object RetryConnectionTapped : Action
        data object RetryConnectionAllowed : Action
        data object RetryConnectionBlocked : Action
        data object ReconnectingGraceElapsed : Action

        /** [pathDown]: the phone has had no network path for `ServerFlowTunables.unsatisfiedOfflineGrace`. */
        data class OfflineGraceElapsed(val pathDown: Boolean) : Action
        data class ServerEvent(val event: OpenCodeServerEvent) : Action
    }

    override fun reduce(state: State, action: Action): Reduced<State, Action> = when (action) {
        Action.Task -> {
            var next = state.copy(isStreaming = true)
            val networkPath = dependency(NetworkPathClient)
            var recovery: Effect<Action> = Effect.none()
            if (next.connectionStatus == State.ConnectionStatus.reconnecting) {
                val begun = beginRecovery(next, visible = false)
                next = begun.state
                recovery = begun.effect
            }
            Reduced(
                next,
                Effect.merge(
                    Effect.cancel(HomeFeature.CancelID.LocalNetworkCheck),
                    eventStream(next.server),
                    Effect.run<Action> { send ->
                        networkPath.reroutes().collect { send(Action.NetworkRerouted) }
                    }.cancellable(HomeFeature.CancelID.NetworkPath, cancelInFlight = true),
                    if (next.isConnected) Effect.none() else lastKnownActivityExpiry(next),
                    recovery,
                ),
            )
        }

        Action.SceneEnteredBackground -> {
            // Nothing reads as Offline while nobody is looking; coming back starts the reconnect over.
            val next = state.copy(
                isInBackground = true,
                backgroundGeneration = state.backgroundGeneration + 1,
                liveUpdatesHoldExpired = false,
            ).settleRecovery()
            val grace: Effect<Action> = Effect.cancel(
                listOf(
                    HomeFeature.CancelID.ConnectionGrace,
                    HomeFeature.CancelID.RouteProbe,
                    HomeFeature.CancelID.LocalNetworkCheck,
                ),
            )
            if (!next.isEventStreamLive) {
                Reduced(next, Effect.merge(grace, Effect.cancel(HomeFeature.CancelID.Events)))
            } else {
                // Hold the live stream briefly so a quick return has already caught up.
                val backgroundTime = dependency(BackgroundTimeClient)
                val generation = next.backgroundGeneration
                Reduced(
                    next,
                    Effect.merge(
                        grace,
                        Effect.run<Action> { send ->
                            backgroundTime.hold("Live updates", HomeFeature.liveUpdatesAfterLeaving)
                            currentCoroutineContext().ensureActive()
                            send(Action.LiveUpdatesHoldEnded(generation))
                        }.cancellable(HomeFeature.CancelID.LiveUpdatesAfterLeaving, cancelInFlight = true),
                    ),
                )
            }
        }

        is Action.LiveUpdatesHoldEnded ->
            if (!state.isInBackground || action.generation != state.backgroundGeneration) {
                Reduced(state)
            } else {
                Reduced(state.copy(isEventStreamLive = false), Effect.cancel(listOf(HomeFeature.CancelID.Events, HomeFeature.CancelID.LocalNetworkCheck)))
            }

        Action.SceneBecameActive -> {
            val silence = dependency(ServerLinkClient).streamSilence(state.server.persistenceID)
            val resyncs = state.resyncsWhenActive(silence)
            val next = state.copy(isInBackground = false, liveUpdatesHoldExpired = false)
            if (resyncs) {
                resync(next, visible = false, reason = ServerLinkReset.Foreground)
            } else {
                // A healthy stream stays up, but the route may have changed while the app was
                // covered: probe the addresses beside it instead of restarting it blindly.
                val cancelled = listOf(HomeFeature.CancelID.LiveUpdatesAfterLeaving)
                val cancels = if (state.isInBackground || state.credentialsRejected) cancelled + HomeFeature.CancelID.LocalNetworkCheck else cancelled
                val probe = if (next.isStreaming && next.isEventStreamLive) probeRoute(next.server) else Effect.none()
                Reduced(next, Effect.merge(Effect.cancel(cancels), probe))
            }
        }

        is Action.ServerConnected -> {
            // The stream started before any rename since; the name on screen wins.
            val server = action.server.copy(name = state.server.name)
            // Offline no longer holds; the snapshot that follows says connected.
            val status = if (state.connectionStatus == State.ConnectionStatus.disconnected) {
                State.ConnectionStatus.reconnecting
            } else {
                state.connectionStatus
            }
            PerfTimeline.streamConnected()
            Reduced(
                state.copy(
                    server = server, connectionStatus = status, hasConnected = true, isEventStreamLive = true,
                    connectionErrorMessage = null, credentialsRejected = false,
                ).settleRecovery(),
                Effect.cancel(listOf(HomeFeature.CancelID.ConnectionGrace, HomeFeature.CancelID.LocalNetworkCheck)),
            )
        }

        is Action.EventStreamFailed -> {
            if (state.isEventStreamLive) PerfTimeline.streamLost()
            val offline = goOffline(
                state.copy(
                    connectionErrorMessage = action.error.message,
                    credentialsRejected = action.error.statusCode == HomeFeature.credentialsRejectedStatus,
                    isEventStreamLive = false,
                ),
            )
            Reduced(offline.state, Effect.merge(offline.effect, Effect.cancel(HomeFeature.CancelID.LocalNetworkCheck)))
        }

        Action.ConnectionLost -> {
            val wasConnected = state.isConnected
            if (state.isEventStreamLive) PerfTimeline.streamLost()
            var next = state.copy(isEventStreamLive = false)
            if (wasConnected) {
                val now = dependency(HomeSnapshotDate).now()
                next = next.copy(
                    connectionStatus = State.ConnectionStatus.reconnecting,
                    lastKnownActivityDeadline = now.plusMillis(HomeFeature.lastKnownActivityLifetime.inWholeMilliseconds),
                )
            }
            val expiry = if (wasConnected) lastKnownActivityExpiry(next) else Effect.none()
            if (next.isInBackground) {
                // No reconnect loop in the background: becoming active starts one.
                Reduced(
                    next,
                    Effect.merge(
                        expiry,
                        Effect.cancel(
                            listOf(
                                HomeFeature.CancelID.Events,
                                HomeFeature.CancelID.RouteProbe,
                                HomeFeature.CancelID.LocalNetworkCheck,
                            ),
                        ),
                        Effect.cancel(HomeFeature.CancelID.LiveUpdatesAfterLeaving),
                    ),
                )
            } else {
                val failed = recoveryFailed(next)
                Reduced(failed.state, Effect.merge(expiry, failed.effect, Effect.cancel(HomeFeature.CancelID.RouteProbe)))
            }
        }

        Action.SnapshotFailed -> {
            if (!state.isEventStreamLive) {
                recoveryFailed(state)
            } else {
                val failures = state.snapshotFailures + 1
                val delays = HomeFeature.snapshotRetryDelays
                val delay = delays[minOf(failures, delays.size) - 1]
                val clock = dependency(Clock)
                Reduced(
                    state.copy(snapshotFailures = failures),
                    Effect.run<Action> { send ->
                        clock.sleep(delay.seconds)
                        send(Action.SnapshotRetryRequested)
                    }.cancellable(HomeFeature.CancelID.SnapshotRetry, cancelInFlight = true),
                )
            }
        }

        Action.LastKnownActivityExpired -> Reduced(state.copy(lastKnownActivityDeadline = null))

        Action.NetworkRerouted -> {
            AppLog.stream.info("Network route changed")
            if (!state.isStreaming || state.credentialsRejected) {
                Reduced(state, Effect.cancel(HomeFeature.CancelID.LocalNetworkCheck))
            } else if (state.isInBackground) {
                // A stream on the old route is stranded; reconnecting waits for the app to be
                // active again. What runs meanwhile (a call's requests) still gets fresh pools and
                // races the addresses again.
                startConnectionsOver(state.server, ServerLinkReset.Reroute)
                Reduced(
                    state.copy(isEventStreamLive = false),
                    Effect.merge(
                        Effect.cancel(
                            listOf(
                                HomeFeature.CancelID.Events,
                                HomeFeature.CancelID.RouteProbe,
                                HomeFeature.CancelID.LiveUpdatesAfterLeaving,
                                HomeFeature.CancelID.LocalNetworkCheck,
                            ),
                        ),
                    ),
                )
            } else if (state.isEventStreamLive && state.server.allowedURLs.size > 1) {
                // With another address to try, keep the live stream up: the probe brings a better
                // one beside it and the stream swaps once that one answers, instead of cutting a
                // working connection to reconnect blindly.
                startConnectionsOver(state.server, ServerLinkReset.Reroute)
                Reduced(state, probeRoute(state.server))
            } else {
                val next = state.copy(isEventStreamLive = false)
                startConnectionsOver(next.server, ServerLinkReset.Reroute)
                Reduced(next, Effect.merge(Effect.cancel(HomeFeature.CancelID.LocalNetworkCheck), eventStream(next.server)))
            }
        }

        Action.RetryConnectionTapped -> {
            val localNetwork = dependency(LocalNetworkPermission)
            if (state.credentialsRejected) {
                Reduced(state)
            } else when (val access = localNetwork.access(state.server)) {
                LocalNetworkAccess.Open -> resync(state, visible = true, reason = ServerLinkReset.Retry)
                LocalNetworkAccess.Blocked ->
                    Reduced(state, Effect.merge(Effect.cancel(HomeFeature.CancelID.LocalNetworkCheck), askForLocalNetwork()))
                is LocalNetworkAccess.Unresolved -> Reduced(
                    state,
                    Effect.run<Action> { send ->
                        when (access.resolve()) {
                            LocalNetworkAccess.Open -> send(Action.RetryConnectionAllowed)
                            LocalNetworkAccess.Blocked -> send(Action.RetryConnectionBlocked)
                        }
                    }.cancellable(HomeFeature.CancelID.LocalNetworkCheck, cancelInFlight = true),
                )
            }
        }

        Action.RetryConnectionBlocked ->
            if (state.credentialsRejected || state.isInBackground) Reduced(state) else Reduced(state, askForLocalNetwork())

        Action.RetryConnectionAllowed ->
            if (state.credentialsRejected || state.isInBackground) Reduced(state)
            else resync(state, visible = true, reason = ServerLinkReset.Retry)

        Action.ReconnectingGraceElapsed -> {
            if (!state.isRecovering || state.connectionStatus != State.ConnectionStatus.reconnecting) {
                Reduced(state)
            } else {
                Reduced(state.copy(showsRecovery = true))
            }
        }

        is Action.OfflineGraceElapsed -> {
            if (!state.isRecovering || state.connectionStatus != State.ConnectionStatus.reconnecting) {
                Reduced(state)
            } else {
                val next = state.copy(offlineGraceElapsed = true)
                if (action.pathDown || next.recoveryFailures >= 2) goOffline(next) else Reduced(next)
            }
        }

        // Transport output consumed by Home's snapshot/session coordination.
        Action.SnapshotRetryRequested, is Action.ServerEvent -> Reduced(state)
    }

    /**
     * Android 17 local network access is off: ask again, else open Settings. Never cancelled: the
     * system dialog pauses the app, and closing it resyncs.
     */
    private fun askForLocalNetwork(): Effect<Action> {
        val localNetwork = dependency(LocalNetworkPermission)
        return Effect.run { send -> if (localNetwork.request()) send(Action.RetryConnectionAllowed) else localNetwork.openSettings() }
    }

    /**
     * Restarts the stream and, unless connected, the reconnect. [visible] skips the quiet grace:
     * the person asked (Try Again) and expects to see it.
     */
    private fun resync(state: State, visible: Boolean, reason: ServerLinkReset): Reduced<State, Action> {
        var next = state.copy(isEventStreamLive = false)
        var recovery: Effect<Action> = Effect.none()
        if (!next.isConnected) {
            next = next.copy(connectionStatus = State.ConnectionStatus.reconnecting).settleRecovery()
            val begun = beginRecovery(next, visible)
            next = begun.state
            recovery = begun.effect
        }
        val cancelled = Effect.cancel(
            listOf(
                HomeFeature.CancelID.LiveUpdatesAfterLeaving,
                HomeFeature.CancelID.RouteProbe,
                HomeFeature.CancelID.LocalNetworkCheck,
            ),
        )
        if (!next.isStreaming) return Reduced(next, Effect.merge(cancelled, recovery))
        startConnectionsOver(next.server, reason)
        return Reduced(
            next,
            Effect.merge(
                cancelled,
                recovery,
                eventStream(next.server),
            ),
        )
    }

    /**
     * Probes the server's addresses without cutting the live stream. A different allowed winner is
     * handed to the stream as a swap request: it connects beside the live one and closes the old
     * only when the new is ready. Only multi-address servers need this: with one address there is
     * nothing to pick, and the stream's own reconnect is its probe.
     */
    private fun probeRoute(server: OpenCodeServer): Effect<Action> {
        if (server.allowedURLs.size <= 1) return Effect.none()
        val link = dependency(ServerLinkClient)
        val signals = dependency(HomeConnectionSignals)
        return Effect.run<Action> { _ ->
            val winner = try {
                link.probe(server)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: OpenCodeClientError) {
                AppLog.stream.notice { "Route probe found no address: ${error.logSummary}" }
                return@run
            } catch (error: Throwable) {
                AppLog.stream.notice { "Route probe failed: ${logDescription(error, UrlErrorCode::fromThrowable)}" }
                return@run
            }
            if (winner.url != server.url && winner.url in server.allowedURLs) signals.requestSwap(winner)
        }.cancellable(HomeFeature.CancelID.RouteProbe, cancelInFlight = true)
    }

    /**
     * Fresh pools and the addresses raced again while the action is reduced, so the stream, Home's
     * snapshot and an open screen's resume reads that start after it never go out on the old pool.
     * A reset can be skipped (too soon after another, a short trip away); forgetting the address can't.
     */
    private fun startConnectionsOver(server: OpenCodeServer, reason: ServerLinkReset) {
        val link = dependency(ServerLinkClient)
        link.resetConnections(reason)
        link.invalidate(server, null)
    }

    /**
     * Starts the reconnect's timer unless one is running: quiet until `grace`, Offline once
     * `offlineGrace` has passed with two failed attempts, or `unsatisfiedOfflineGrace` with no
     * network path.
     */
    private fun beginRecovery(state: State, visible: Boolean): Reduced<State, Action> {
        var next = state
        if (visible) next = next.copy(showsRecovery = true)
        if (next.isRecovering) return Reduced(next)
        next = next.copy(isRecovering = true, recoveryFailures = 0, offlineGraceElapsed = false)
        val networkPath = dependency(NetworkPathClient)
        val clock = dependency(Clock)
        val quiet = ServerFlowTunables.grace.seconds
        val pathDown = ServerFlowTunables.unsatisfiedOfflineGrace.seconds
        val offline = ServerFlowTunables.offlineGrace.seconds
        val effect = Effect.run<Action> { send ->
            var elapsed = Duration.ZERO
            if (!visible) {
                clock.sleep(quiet)
                elapsed = quiet
                send(Action.ReconnectingGraceElapsed)
            }
            if (pathDown > elapsed) {
                clock.sleep(pathDown - elapsed)
                elapsed = pathDown
            }
            if (networkPath.isOffline()) {
                send(Action.OfflineGraceElapsed(pathDown = true))
                return@run
            }
            if (offline > elapsed) clock.sleep(offline - elapsed)
            send(Action.OfflineGraceElapsed(pathDown = networkPath.isOffline()))
        }.cancellable(HomeFeature.CancelID.ConnectionGrace, cancelInFlight = true)
        return Reduced(next, effect)
    }

    /** One more attempt failed while reconnecting. */
    private fun recoveryFailed(state: State): Reduced<State, Action> {
        if (state.connectionStatus == State.ConnectionStatus.disconnected || state.isInBackground) return Reduced(state)
        val begun = beginRecovery(state.copy(connectionStatus = State.ConnectionStatus.reconnecting), visible = false)
        val next = begun.state.copy(recoveryFailures = begun.state.recoveryFailures + 1)
        if (!next.offlineGraceElapsed || next.recoveryFailures < 2) return Reduced(next, begun.effect)
        val offline = goOffline(next)
        return Reduced(offline.state, Effect.merge(begun.effect, offline.effect))
    }

    private fun goOffline(state: State): Reduced<State, Action> = Reduced(
        state.copy(connectionStatus = State.ConnectionStatus.disconnected).settleRecovery(),
        Effect.merge(
            Effect.cancel(HomeFeature.CancelID.ConnectionGrace),
            Effect.cancel(HomeFeature.CancelID.RouteProbe),
        ),
    )

    /**
     * The event stream, reconnecting on the stream schedule (sooner when the route changes or the
     * server answers a request), or on the overflow schedule at the same address when the app fell
     * behind. A 401 stops it for good.
     */
    fun eventStream(server: OpenCodeServer): Effect<Action> {
        val events = dependency(OpenCodeClient).events
        val networkPath = dependency(NetworkPathClient)
        val link = dependency(ServerLinkClient)
        val signals = dependency(HomeConnectionSignals)
        val clock = dependency(Clock)
        return Effect.run<Action> { send ->
            val schedule = RetrySchedule(RetryPolicy.stream, clock, networkPath.retryEnvironment)
            val overflowSchedule = RetrySchedule(RetryPolicy.streamOverflow, clock, networkPath.retryEnvironment)
            // Every fresh start races the addresses: the one that answered last may be on a
            // network the phone just left. An overflow reconnects to the same address.
            var races = server.allowedURLs.size > 1
            var target = server
            // Read only after an overflow, so a clean stream never reads the clock.
            var overflowReconnectedAt: Duration? = null
            val operationID = UUID.randomUUID().toString().uppercase()
            val log = AppLog.stream
            val attempts = Channel<StreamAttemptSignal>(Channel.UNLIMITED)
            val nextAttemptID = AtomicInteger(0)
            while (currentCoroutineContext().isActive) {
                var connected = false
                var connectedAt: Duration? = null
                var overflowed = false
                var raceFailed = false
                try {
                    if (races) {
                        target = link.resolve(server)
                        try {
                            target = link.probe(server)
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (error: OpenCodeClientError) {
                            if (!currentCoroutineContext().isActive) return@run
                            if (error.statusCode == 401) {
                                log.error("Stopped: the server rejected the credentials")
                                send(Action.EventStreamFailed(error))
                                return@run
                            }
                            log.notice { "No address answered: ${error.logSummary}" }
                            raceFailed = true
                        } catch (error: Throwable) {
                            if (!currentCoroutineContext().isActive) return@run
                            log.notice { "No address answered: ${logDescription(error, UrlErrorCode::fromThrowable)}" }
                            raceFailed = true
                        }
                    }
                    if (!raceFailed) {
                        val opened = clock.now()
                        val candidate = target
                        try {
                            runStreamAttempt(
                                attempts = attempts,
                                start = candidate,
                                server = server,
                                events = events,
                                link = link,
                                signals = signals,
                                operationID = operationID,
                                nextAttemptID = { nextAttemptID.incrementAndGet() },
                                send = send,
                                onConnected = { connectedServer ->
                                    connected = true
                                    connectedAt = clock.now()
                                    target = connectedServer
                                    link.adopt(connectedServer)
                                    log.info { "Connected over ${ConnectionRoute.of(connectedServer.url).rawValue}" }
                                    send(Action.ServerConnected(connectedServer))
                                },
                            )
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (error: Throwable) {
                            if (!currentCoroutineContext().isActive) return@run
                            overflowed = error is EventStreamOverflow
                            val lasted = (clock.now() - opened).logSummary
                            val outcome = if (connected) "dropped after $lasted" else "failed"
                            if (error is OpenCodeClientError) {
                                val reason = error.statusCode?.let { "HTTP $it" } ?: error.transport?.rawValue ?: "stream ended"
                                log.notice { "Stream $outcome: $reason" }
                            } else {
                                log.notice { "Stream $outcome: ${logDescription(error, UrlErrorCode::fromThrowable)}" }
                            }
                            if (error is OpenCodeClientError && error.statusCode == 401) {
                                log.error("Stopped: the server rejected the credentials")
                                send(Action.EventStreamFailed(error))
                                return@run
                            }
                        }
                    }
                    if (!currentCoroutineContext().isActive) return@run
                    // A connection that ends without local data loss can clear the overload history,
                    // as can one that kept up for a quiet stretch before it fell behind: that overflow
                    // is a new burst, not the last one still draining. Merely receiving `.connected`
                    // cannot.
                    val sinceOverflowReconnect = overflowReconnectedAt?.let { clock.now() - it } ?: Duration.ZERO
                    if (connected && (!overflowed || sinceOverflowReconnect >= overflowQuietStretch)) overflowSchedule.reset()
                    // The stream backoff starts over only after the connection has held for a while:
                    // a stream that opens and drops straight away is the same outage, not a reason to
                    // climb back down to the fastest retries.
                    val heldFor = connectedAt?.let { clock.now() - it } ?: Duration.ZERO
                    if (connected && heldFor >= stableConnection) schedule.reset()
                    // Requests meanwhile race again rather than follow the stream's address into the
                    // same failure (an overflow is local: keep it).
                    if (!overflowed && !raceFailed) link.invalidate(server, target.url)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Throwable) {
                    if (!currentCoroutineContext().isActive) return@run
                    // Any other unexpected failure (resolve, invalidate, the clock) is a failed
                    // attempt too: it must reach ConnectionLost and the backoff, never kill the effect.
                    log.notice { "Stream attempt failed: ${logDescription(error, UrlErrorCode::fromThrowable)}" }
                    raceFailed = true
                }
                try {
                    send(Action.ConnectionLost)
                    if (overflowed) {
                        races = false
                        val pause = overflowSchedule.next(RetryVerdict.Transient(retryAfter = null)) ?: return@run
                        log.notice { "Reconnecting after overflow: ${pause.kind.logSummary}" }
                        if (!pause.run()) return@run
                        overflowReconnectedAt = clock.now()
                        continue
                    }
                    races = server.allowedURLs.size > 1
                    val pause = schedule.next(RetryVerdict.Transient(retryAfter = null)) ?: return@run
                    log.notice { "Reconnecting: ${pause.kind.logSummary}, sooner if the route changes or the server answers" }
                    val cued = AtomicBoolean(false)
                    val resumed = pause.run(wake = {
                        networkPath.nextReconnectCue(server.persistenceID)
                        if (currentCoroutineContext().isActive) cued.set(true)
                    })
                    // A network wait that ran out isn't cancellation: only a cancelled effect stops the loop.
                    if (!resumed && !currentCoroutineContext().isActive) return@run
                    // The route changed, the network came back, or the server answered: whatever kept
                    // it away is gone, so the backoff starts over.
                    if (cued.get() || pause.kind.waitsForNetwork) schedule.reset()
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Throwable) {
                    if (!currentCoroutineContext().isActive) return@run
                    // A broken clock or path dependency can't end the loop either: wait the
                    // shortest retry pause before trying again.
                    log.notice { "Reconnect wait failed: ${logDescription(error, UrlErrorCode::fromThrowable)}" }
                    try {
                        clock.sleep(RetryPolicy.stream.baseDelay)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (waitError: Throwable) {
                        if (!currentCoroutineContext().isActive) return@run
                        yield()
                    }
                }
            }
        }.cancellable(HomeFeature.CancelID.Events, cancelInFlight = true)
    }

    /**
     * One event-stream attempt with a lateral swap: a better address found by a probe while this
     * stream is live comes up beside it and replaces it only once it answers, so the old stream is
     * never cut to make room for an unproven one. Throws whatever ended the live stream (if
     * anything); returns normally when it simply completed.
     */
    private suspend fun runStreamAttempt(
        attempts: Channel<StreamAttemptSignal>,
        start: OpenCodeServer,
        server: OpenCodeServer,
        events: (OpenCodeServer) -> Flow<OpenCodeServerEvent>,
        link: ServerLinkClient,
        signals: HomeConnectionSignals,
        operationID: String,
        nextAttemptID: () -> Int,
        send: Send<Action>,
        onConnected: suspend (OpenCodeServer) -> Unit,
    ) {
        val log = AppLog.stream
        val ended: StreamAttemptEnd = coroutineScope {
            val scope = this
            fun launchStream(target: OpenCodeServer, id: Int): Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    NetworkRetry.streamOperationID.withValue(operationID) {
                        events(target).collect { event ->
                            attempts.send(StreamAttemptSignal.Event(id, target, event))
                        }
                    }
                    attempts.send(StreamAttemptSignal.Ended(id, target, null))
                } catch (error: Throwable) {
                    if (error is CancellationException && !currentCoroutineContext().isActive) throw error
                    attempts.send(StreamAttemptSignal.Ended(id, target, error))
                }
            }
            var liveId = nextAttemptID()
            var liveServer = start
            var liveJob = launchStream(liveServer, liveId)
            var trialId: Int? = null
            var trialServer: OpenCodeServer? = null
            var trialJob: Job? = null
            var outcome: StreamAttemptEnd? = null
            try {
                while (outcome == null) {
                    val signal = select<StreamAttemptSignal> {
                        attempts.onReceive { it }
                        signals.swapRequests.onReceive { StreamAttemptSignal.Swap(it) }
                    }
                    when (signal) {
                        is StreamAttemptSignal.Event -> {
                            if (signal.attempt == trialId) {
                                if (signal.event != OpenCodeServerEvent.Connected) continue
                                val trial = trialJob ?: continue
                                // The trial answered: promote it and close the old stream.
                                liveJob.cancel()
                                liveId = signal.attempt
                                liveServer = signal.server
                                liveJob = trial
                                trialId = null
                                trialServer = null
                                trialJob = null
                                onConnected(liveServer)
                            } else if (signal.attempt == liveId) {
                                if (signal.event == OpenCodeServerEvent.Connected) {
                                    onConnected(signal.server)
                                } else {
                                    send(Action.ServerEvent(signal.event))
                                }
                            }
                        }
                        is StreamAttemptSignal.Ended -> {
                            if (signal.attempt == liveId) {
                                outcome = StreamAttemptEnd(signal.server, signal.error)
                            } else if (signal.attempt == trialId) {
                                trialId = null
                                trialServer = null
                                trialJob = null
                                // The probe had moved the server's active address to the winner;
                                // keep requests on the stream that's still up.
                                link.adopt(liveServer)
                                log.notice { "Trial route failed; keeping the live stream" }
                            }
                        }
                        is StreamAttemptSignal.Swap -> {
                            val winner = signal.server
                            if (winner.url == liveServer.url || winner.url !in server.allowedURLs) continue
                            if (trialServer?.url == winner.url) continue
                            trialJob?.cancel()
                            val id = nextAttemptID()
                            trialId = id
                            trialServer = winner
                            trialJob = launchStream(winner, id)
                        }
                    }
                }
            } finally {
                trialJob?.cancel()
                liveJob.cancel()
            }
            outcome ?: error("Stream attempt ended without an outcome")
        }
        ended.error?.let { throw it }
    }

    /** Ends last-known running state at its deadline. */
    fun lastKnownActivityExpiry(state: State): Effect<Action> {
        val deadline = state.lastKnownActivityDeadline ?: return Effect.cancel(HomeFeature.CancelID.LastKnownActivity)
        val remaining = JavaDuration.between(dependency(HomeSnapshotDate).now(), deadline).toMillis()
        val clock = dependency(Clock)
        return Effect.run<Action> { send ->
            if (remaining > 0) clock.sleep(remaining.milliseconds)
            send(Action.LastKnownActivityExpired)
        }.cancellable(HomeFeature.CancelID.LastKnownActivity, cancelInFlight = true)
    }

    companion object {
        /** How long a connection keeps up before its overflow restarts the overflow backoff from its first, shortest wait. */
        val overflowQuietStretch: Duration = 30.seconds

        /** How long a connection must hold before its end restarts the stream backoff from its first wait. */
        val stableConnection: Duration = 30.seconds

        /** A stream silent this long has missed its heartbeats (every 15 s). */
        val foregroundSilence: Duration = 20.seconds
    }
}
