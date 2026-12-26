package ai.opencode.feature.drawer.list

import ai.opencode.feature.drawer.style.DrawerHeaderScrollState
import ai.opencode.feature.drawer.style.DrawerTunables
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Keeps [headerScroll] following how far the list has scrolled beneath the title: the first
 * item's offset up to [DrawerTunables.fade] in half-dp steps, fully revealed past the first item.
 */
@Composable
internal fun rememberDrawerHeaderScroll(
    listState: LazyListState,
    headerScroll: DrawerHeaderScrollState,
    density: Density,
) {
    LaunchedEffect(listState, headerScroll) {
        snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }.collect { (index, px) ->
            val fade = max(DrawerTunables.fade.value, 1f)
            val scrolled = if (index == 0) min(px / density.density, fade) else fade
            headerScroll.update(((scrolled * 2).roundToInt() / 2f).dp)
        }
    }
}
