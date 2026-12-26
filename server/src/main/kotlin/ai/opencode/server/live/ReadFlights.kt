package ai.opencode.server.live

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.dependency
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlin.time.Duration

/**
 * One in-flight read per key shared by concurrent callers. Each flight runs on [scope] with the
 * first caller's coroutine context minus its [Job] (dependencies and retry scope). What differs
 * between callers lives in [Policy]: how long a flight stays joinable, whether the last waiter
 * leaving cancels it, and what to store when it completes.
 */
internal class ReadFlights<K : Any, V>(
    private val scope: CoroutineScope,
    private val clock: () -> Duration = { dependency(Clock).now() },
) {
    /**
     * [joinWindow]: a flight is joinable while `now - started < joinWindow`; null joins any
     * flight still open. [cancelOnLastWaiter]: cancelling a waiter cancels the read once no
     * waiter remains; otherwise the read finishes for no one. [onResult]: runs in the read's
     * coroutine when it succeeds, before waiters resume.
     */
    class Policy<V>(
        val joinWindow: Duration? = null,
        val cancelOnLastWaiter: Boolean = false,
        val onResult: (V) -> Unit = {},
    )

    private class Flight<V>(val started: Duration, val deferred: Deferred<V>, var waiters: Int)

    private val lock = Any()
    private val flights = HashMap<K, Flight<V>>()
    private var started = 0

    /** Reads started, for tests and diagnostics. */
    val created: Int get() = synchronized(lock) { started }

    suspend fun run(key: K, policy: Policy<V>, read: suspend () -> V): V {
        val now = if (policy.joinWindow != null) clock() else Duration.ZERO
        val inherited = currentCoroutineContext().minusKey(Job)
        val flight = synchronized(lock) {
            val existing = flights[key]
            if (existing != null && (policy.joinWindow == null || now - existing.started < policy.joinWindow)) {
                existing.waiters += 1
                existing
            } else {
                val deferred = scope.async(inherited) { read().also(policy.onResult) }
                val created = Flight(now, deferred, waiters = 1)
                flights[key] = created
                started += 1
                deferred.invokeOnCompletion {
                    synchronized(lock) { if (flights[key] === created) flights.remove(key) }
                }
                created
            }
        }
        try {
            return flight.deferred.await()
        } catch (cancelled: CancellationException) {
            if (policy.cancelOnLastWaiter) {
                synchronized(lock) {
                    flight.waiters -= 1
                    if (flight.waiters == 0) {
                        flight.deferred.cancel()
                        if (flights[key] === flight) flights.remove(key)
                    }
                }
            }
            throw cancelled
        }
    }
}
