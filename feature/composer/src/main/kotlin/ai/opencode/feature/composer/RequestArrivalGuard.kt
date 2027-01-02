package ai.opencode.feature.composer

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** Holds back answers meant for whatever was on screen before a request took the dock. */
sealed interface RequestArrivalGuard {
    data object Open : RequestArrivalGuard
    data class Guarding(val requestID: String, val until: Duration) : RequestArrivalGuard

    sealed interface Event {
        data class Docked(val requestID: String, val now: Duration) : Event
        data class Interacted(val requestID: String) : Event
        data object Left : Event
    }

    fun blocks(requestID: String, now: Duration): Boolean = this is Guarding && this.requestID == requestID && now < until

    fun step(event: Event): RequestArrivalGuard = when (event) {
        is Event.Docked -> if (this is Guarding && requestID == event.requestID) this else Guarding(event.requestID, event.now + WINDOW)
        is Event.Interacted -> if (this is Guarding && requestID == event.requestID) Open else this
        Event.Left -> Open
    }

    companion object {
        val WINDOW: Duration = 800.milliseconds
    }
}
