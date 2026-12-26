package ai.opencode.feature.voice

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.cancellable
import ai.opencode.server.clienttools.ClientToolCall
import ai.opencode.server.clienttools.ClientToolResult
import ai.opencode.server.clienttools.ClientToolsClient
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Lifecycle shared by client-tool cards above the composer (screen request, open link, call
 * audio): the answer timeout and the replies they answer with. Each feature keeps its own state
 * and effects.
 */
internal object VoiceClientToolCard {
    /** How long a card waits for an answer. */
    val TIMEOUT: Duration = 60.seconds

    fun <A> timeout(clock: Clock, cancelId: Any, timedOut: A): Effect<A> =
        Effect.run<A> { send ->
            clock.sleep(TIMEOUT)
            send(timedOut)
        }.cancellable(cancelId, cancelInFlight = true)

    fun <A> reply(clientTools: ClientToolsClient, call: ClientToolCall, message: String): Effect<A> =
        Effect.run { clientTools.reply(call, ClientToolResult.failure(message)) }

    fun <A> text(clientTools: ClientToolsClient, call: ClientToolCall, text: String): Effect<A> =
        Effect.run { clientTools.reply(call, ClientToolResult(listOf(ClientToolResult.Content.Text(text)))) }

    /** Cancels the pending timeout (when [cancelId] is given) and refuses the call with [message]. */
    fun <A> refuse(clientTools: ClientToolsClient, call: ClientToolCall, message: String, cancelId: Any? = null): Effect<A> =
        Effect.merge(listOfNotNull(cancelId?.let { Effect.cancel(it) }, reply<A>(clientTools, call, message)))

    /**
     * The call is over: a request still on the card is refused now, in the same pass, so the reply
     * leaves before the socket does, and [withoutPending] clears the card state. A capture already
     * shared finishes: the person said yes.
     */
    fun <S, A> endCall(
        state: S,
        pending: ClientToolCall?,
        withoutPending: (S) -> S,
        message: String,
        cancelId: Any,
    ): Reduced<S, A> {
        val call = pending ?: return Reduced(state)
        val clientTools = dependency(ClientToolsClient)
        return Reduced(withoutPending(state), refuse(clientTools, call, message, cancelId))
    }
}
