package ai.opencode.feature.media

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * The experimental filmstrip's geometry (iOS `MediaFilmstripMath`), in dp: the selected page is a
 * larger thumbnail in the middle, the others small ones either side of it.
 */
object MediaFilmstripMath {
    const val INACTIVE_WIDTH = 28f
    const val INACTIVE_HEIGHT = 40f
    const val INACTIVE_RADIUS = 5f
    const val INACTIVE_OPACITY = 0.55f
    const val SPACING = 3f
    const val ACTIVE_WIDTH = 42f
    const val ACTIVE_HEIGHT = 46f
    const val ACTIVE_RADIUS = 7f
    const val ACTIVE_BORDER = 1.75f
    /** The gap either side of the selected thumbnail. */
    const val ACTIVE_SIDE_GAP = 10f
    /** How far a drag moves to reach the next page: one small thumbnail and its gap. */
    const val SCRUB_STEP = INACTIVE_WIDTH + SPACING
    const val HEIGHT = 54f

    /** Where page [index]'s thumbnail is centred, from the strip's middle. */
    fun centerOffset(index: Int, selectedIndex: Int): Float {
        val delta = index - selectedIndex
        if (delta == 0) return 0f
        val distance = ACTIVE_WIDTH / 2 + ACTIVE_SIDE_GAP + INACTIVE_WIDTH / 2 + (abs(delta) - 1) * SCRUB_STEP
        return delta.sign * distance
    }

    /** The page a drag of [translationX] dp from [startIndex] lands on: dragging left moves on. */
    fun scrubIndex(startIndex: Int, translationX: Float, count: Int): Int {
        val index = (startIndex - translationX / SCRUB_STEP).roundToInt()
        return index.coerceIn(0, count - 1)
    }

    /** The page whose thumbnail is under [x] dp from the strip's middle, or null in a gap or past the ends. */
    fun hitIndex(x: Float, selectedIndex: Int, count: Int): Int? {
        for (index in 0 until count) {
            val width = if (index == selectedIndex) ACTIVE_WIDTH else INACTIVE_WIDTH
            if (abs(x - centerOffset(index, selectedIndex)) <= width / 2 + SPACING / 2) return index
        }
        return null
    }
}

/**
 * The full-screen viewer's experimental filmstrip (iOS `MediaFilmstripScrubber`): thumbnails of
 * every page, the selected one larger in the middle. A drag scrubs through the pages and a tap
 * jumps to one; both follow the finger with no animation. TalkBack pages with the pager instead.
 */
@Composable
internal fun MediaFilmstrip(
    pages: List<TranscriptImagePreview.Page>,
    selectedIndex: Int,
    onScrubBegan: () -> Unit,
    onScrubbed: (String) -> Unit,
    onTapped: (String) -> Unit,
) {
    val current by rememberUpdatedState(selectedIndex)
    val latestPages by rememberUpdatedState(pages)
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .height(MediaFilmstripMath.HEIGHT.dp)
            .clearAndSetSemantics { }
            .testTag("image-gallery-filmstrip")
            .pointerInput(Unit) {
                var start = 0
                var translation = 0f
                detectHorizontalDragGestures(
                    onDragStart = {
                        start = current
                        translation = 0f
                        onScrubBegan()
                    },
                ) { change, amount ->
                    change.consume()
                    translation += amount / density
                    val index = MediaFilmstripMath.scrubIndex(start, translation, latestPages.size)
                    if (index != current) onScrubbed(latestPages[index].id)
                }
            }
            .pointerInput(Unit) {
                detectTapGestures { position ->
                    val x = (position.x - size.width / 2f) / density
                    val index = MediaFilmstripMath.hitIndex(x, current, latestPages.size) ?: return@detectTapGestures
                    onTapped(latestPages[index].id)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        // Only the thumbnails that fit, however long the gallery.
        val reach = ceil(maxWidth.value / 2 / MediaFilmstripMath.SCRUB_STEP).toInt() + 1
        val first = (selectedIndex - reach).coerceAtLeast(0)
        val last = (selectedIndex + reach).coerceAtMost(pages.size - 1)
        for (index in first..last) {
            val page = pages[index]
            val active = index == selectedIndex
            val width = if (active) MediaFilmstripMath.ACTIVE_WIDTH else MediaFilmstripMath.INACTIVE_WIDTH
            val height = if (active) MediaFilmstripMath.ACTIVE_HEIGHT else MediaFilmstripMath.INACTIVE_HEIGHT
            val shape = RoundedCornerShape(if (active) MediaFilmstripMath.ACTIVE_RADIUS.dp else MediaFilmstripMath.INACTIVE_RADIUS.dp)
            var thumbnail = Modifier
                .offset(x = MediaFilmstripMath.centerOffset(index, selectedIndex).dp)
                .size(width.dp, height.dp)
                .clip(shape)
                .background(Color.White.copy(alpha = 0.16f))
            thumbnail = if (active) {
                thumbnail.border(MediaFilmstripMath.ACTIVE_BORDER.dp, Color.White, shape)
            } else {
                thumbnail.alpha(MediaFilmstripMath.INACTIVE_OPACITY)
            }
            Box(thumbnail) {
                val image = page.image
                if (image != null) {
                    Image(image.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize())
                }
            }
        }
    }
}