package ai.opencode.feature.system

import ai.opencode.core.store.StoreOf
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

/**
 * The system area's public entry-point composable (`<Feature>View`); its body renders the
 * placeholder title `"SystemFeature"`. Nothing in this repo wires it: see [SystemFeature].
 */
@Composable
fun SystemView(store: StoreOf<SystemFeature.State, SystemFeature.Action>, modifier: Modifier = Modifier) {
    LaunchedEffect(store) { store.send(SystemFeature.Action.Task) }
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text("SystemFeature", style = MaterialTheme.typography.titleMedium)
    }
}
