package ai.opencode.feature.media

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlin.math.min

/**
 * Experimental Media Carousel (iOS `MediaCarouselLayout`): a run of two or more images as one
 * horizontal row of cards at the same height, each as wide as its shape allows, so the next
 * card peeks in from the edge.
 */
object MediaCarouselLayout {
    const val CARD_HEIGHT = 260f
    const val CORNER_RADIUS = 12f
    const val SPACING = 8f
    const val MIN_WIDTH = 140f
    const val MAX_WIDTH = 300f
    /** A card never takes more of the screen than this, so the next one peeks. */
    const val PEEK_FRACTION = 0.78f

    /** A card's width in dp for an image of [aspect] (width / height); a missing or broken shape is square. */
    fun cardWidth(aspect: Float?, viewportWidth: Float): Float {
        var shape = 1f
        if (aspect != null && aspect.isFinite() && aspect > 0f) shape = aspect
        val upper = min(viewportWidth * PEEK_FRACTION, MAX_WIDTH)
        val lower = min(MIN_WIDTH, upper)
        return (CARD_HEIGHT * shape).coerceIn(lower, upper)
    }
}

/**
 * The carousel's row, within the text column (iOS bleeds it to the screen's edges). [card] fills
 * the card it's given.
 */
@Composable
fun MediaCarouselStrip(
    aspects: List<Float>,
    keys: List<Any>,
    modifier: Modifier = Modifier,
    card: @Composable (index: Int) -> Unit,
) {
    BoxWithConstraints(modifier) {
        val viewport = maxWidth.value
        LazyRow(
            Modifier.fillMaxWidth().height(MediaCarouselLayout.CARD_HEIGHT.dp),
            horizontalArrangement = Arrangement.spacedBy(MediaCarouselLayout.SPACING.dp),
        ) {
            items(aspects.size, key = { keys[it] }) { index ->
                val width = MediaCarouselLayout.cardWidth(aspects[index], viewport)
                Box(Modifier.width(width.dp).fillMaxHeight()) { card(index) }
            }
        }
    }
}