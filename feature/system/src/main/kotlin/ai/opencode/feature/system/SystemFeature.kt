package ai.opencode.feature.system

import ai.opencode.core.store.Reduced
import ai.opencode.core.store.Reducer

/**
 * The system area's public entry-point reducer name (`<Feature>`). Nothing in this repo wires it:
 * `AppFeature` and `HomeFeature` drive the area's clients and system entry points directly. Kept
 * as the area's public name for a later wiring or a fork.
 */
class SystemFeature : Reducer<SystemFeature.State, SystemFeature.Action> {
    data class State(
        val placeholder: Boolean = true,
    )

    sealed interface Action {
        /** The view appeared. */
        data object Task : Action
    }

    override fun reduce(state: State, action: Action): Reduced<State, Action> = when (action) {
        Action.Task -> Reduced(state)
    }
}
