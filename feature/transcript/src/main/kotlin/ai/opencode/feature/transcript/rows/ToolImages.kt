package ai.opencode.feature.transcript.rows

import ai.opencode.feature.media.CachedImage
import ai.opencode.feature.media.MediaReferenceResolver
import ai.opencode.feature.media.TranscriptMetrics
import ai.opencode.feature.transcript.user.ToolImageMosaicTile
import ai.opencode.server.model.OpenCodeImageAttachment
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The images a tool returned, as one scrollable row of fixed square tiles shown below the group.
 * Tapping a tile opens them all in the viewer at it.
 */
@Composable
fun ToolImageStrip(images: List<OpenCodeImageAttachment>, modifier: Modifier = Modifier, onPreview: (String) -> Unit) {
    val decoded by produceState(images.map { CachedImage.cachedThumbnail(it.id, it.mediaHash) }, images) {
        value = withContext(Dispatchers.Default) { images.map(MediaReferenceResolver::thumbnail) }
    }
    val scroll = rememberScrollState()
    Row(
        modifier
            .fillMaxWidth()
            .semantics { testTag = "tool-image-strip" }
            .horizontalScroll(scroll),
        horizontalArrangement = Arrangement.spacedBy(ToolImageStrip.spacing),
    ) {
        images.forEachIndexed { index, attachment ->
            key(attachment.id) {
                ToolImageMosaicTile(
                    attachment = attachment,
                    initialImage = decoded.getOrNull(index),
                    index = index,
                    total = images.size,
                    onPreview = onPreview,
                    modifier = Modifier.size(ToolImageStrip.tileSide),
                )
            }
        }
    }
}

object ToolImageStrip {
    val tileSide: Dp = 88.dp
    val spacing: Dp = TranscriptMetrics.clustered
}
