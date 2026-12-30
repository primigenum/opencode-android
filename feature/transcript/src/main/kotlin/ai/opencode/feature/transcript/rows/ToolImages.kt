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
 * At most [ToolImageStrip.MAX_VISIBLE_TILES] show, the last with a +N badge for the rest; the
 * gallery still opens on every image. Tapping a tile opens them all in the viewer at it.
 */
@Composable
fun ToolImageStrip(images: List<OpenCodeImageAttachment>, modifier: Modifier = Modifier, onPreview: (String) -> Unit) {
    // Several images decode as smaller tiles, so a long run of screenshots fits the cache.
    val mosaic = images.size > 1
    val visible = images.take(ToolImageStrip.visibleCount(images.size))
    val decoded by produceState(visible.map { CachedImage.cachedThumbnail(it.id, it.mediaHash, mosaic) }, images) {
        value = withContext(Dispatchers.Default) { visible.map { MediaReferenceResolver.thumbnail(it, mosaic) } }
    }
    val scroll = rememberScrollState()
    Row(
        modifier
            .fillMaxWidth()
            .semantics { testTag = "tool-image-strip" }
            .horizontalScroll(scroll),
        horizontalArrangement = Arrangement.spacedBy(ToolImageStrip.spacing),
    ) {
        visible.forEachIndexed { index, attachment ->
            val isLast = index == visible.lastIndex
            key(attachment.id) {
                ToolImageMosaicTile(
                    attachment = attachment,
                    initialImage = decoded.getOrNull(index),
                    index = index,
                    total = images.size,
                    onPreview = onPreview,
                    modifier = Modifier.size(ToolImageStrip.tileSide),
                    mosaic = mosaic,
                    // The badged tile stands in for the hidden images when the viewer closes on one.
                    mediaIDs = if (isLast) images.drop(index).map { it.id } else listOf(attachment.id),
                )
            }
        }
    }
}

object ToolImageStrip {
    val tileSide: Dp = 88.dp
    val spacing: Dp = TranscriptMetrics.clustered

    /** The most tiles one tool's strip shows; the gallery still opens on every image. */
    const val MAX_VISIBLE_TILES = 12

    /** How many of [total] images get a tile. */
    fun visibleCount(total: Int, limit: Int = MAX_VISIBLE_TILES): Int = minOf(total, limit)
}
