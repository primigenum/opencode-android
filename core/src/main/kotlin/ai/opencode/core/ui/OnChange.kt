package ai.opencode.core.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState

/**
 * Runs [action] with the old and new value when [value] changes, never on first composition.
 *
 * The callback runs after the composition that changed [value] has been applied, in a
 * [LaunchedEffect] keyed on [value]: changes replaced before it runs coalesce into one old-to-last
 * call, and it runs asynchronously rather than synchronously like a `SideEffect`. Callers that
 * depend on that synchronous timing keep their own side-effect helper.
 */
@Composable
fun <T> OnChange(value: T, action: (old: T, new: T) -> Unit) {
    val previous = remember { arrayOfNulls<Any?>(1).also { it[0] = value } }
    val latest by rememberUpdatedState(action)
    LaunchedEffect(value) {
        @Suppress("UNCHECKED_CAST")
        val old = previous[0] as T
        previous[0] = value
        if (old != value) latest(old, value)
    }
}
