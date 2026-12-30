package ai.opencode.feature.media

import ai.opencode.core.experiments.ExperimentalGroup
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.sharing.ExperimentalFeature
import ai.opencode.core.sharing.ExperimentalFeatures
import ai.opencode.core.sharing.experimental
import ai.opencode.core.sharing.shared
import ai.opencode.core.store.TestStore
import ai.opencode.core.testing.TestIsolationRule
import android.graphics.Bitmap
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Port of iOS `MediaCarouselTests` (`MediaCarouselTests.swift`). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MediaCarouselTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test fun mediaCarouselFlagIsOffByDefaultAndTogglesCleanly() {
        assertEquals("media-carousel", ExperimentalFeature.mediaCarousel.rawValue)
        assertEquals(ExperimentalGroup.transcript, ExperimentalFeature.mediaCarousel.group)
        assertTrue(ExperimentalFeature.mediaCarousel.joinsAll)
        assertEquals("experimental-media-carousel", experimental(ExperimentalFeature.mediaCarousel).id)
        val enabled = shared(experimental(ExperimentalFeature.mediaCarousel))
        assertFalse(ExperimentalFeatures.liveValue(ExperimentalFeature.mediaCarousel))
        enabled.set(true)
        assertTrue(ExperimentalFeatures.liveValue(ExperimentalFeature.mediaCarousel))
        enabled.set(false)
        assertFalse(ExperimentalFeatures.liveValue(ExperimentalFeature.mediaCarousel))
    }

    @Test fun carouselCardWidthClampsPortraitSquareLandscapeAndInvalidAspects() {
        val viewport = 430f // 0.78 × 430 = 335.4, so the 300 cap holds
        assertEquals(146.25f, MediaCarouselLayout.cardWidth(9f / 16f, viewport), 0.01f)
        assertEquals(140f, MediaCarouselLayout.cardWidth(0.1f, viewport))
        assertEquals(260f, MediaCarouselLayout.cardWidth(1f, viewport))
        assertEquals(300f, MediaCarouselLayout.cardWidth(16f / 9f, viewport))
        assertEquals(300f, MediaCarouselLayout.cardWidth(5f, viewport))
        // A missing or broken shape is square.
        for (aspect in listOf(null, 0f, -1.5f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertEquals(260f, MediaCarouselLayout.cardWidth(aspect, viewport))
        }
    }

    @Test fun carouselCardWidthRespectsNarrowViewportPeekingCap() {
        assertEquals(249.6f, MediaCarouselLayout.cardWidth(16f / 9f, 320f), 0.01f)
        assertEquals(249.6f, MediaCarouselLayout.cardWidth(1f, 320f), 0.01f)
        // Narrower than the smallest card: the bounds never cross.
        assertEquals(78f, MediaCarouselLayout.cardWidth(1f, 100f), 0.01f)
    }

    @Test fun filmstripCenterOffsetsCenterActiveAndSeparateNeighbors() {
        assertEquals(0f, MediaFilmstripMath.centerOffset(2, 2))
        val first = MediaFilmstripMath.ACTIVE_WIDTH / 2 + MediaFilmstripMath.ACTIVE_SIDE_GAP + MediaFilmstripMath.INACTIVE_WIDTH / 2
        assertEquals(first, MediaFilmstripMath.centerOffset(3, 2))
        assertEquals(-first, MediaFilmstripMath.centerOffset(1, 2))
        val second = first + MediaFilmstripMath.SCRUB_STEP
        assertEquals(second, MediaFilmstripMath.centerOffset(4, 2))
        assertEquals(-second, MediaFilmstripMath.centerOffset(0, 2))
    }

    @Test fun filmstripScrubMapsDragTranslationToClampedPageIndices() {
        val step = MediaFilmstripMath.SCRUB_STEP
        assertEquals(2, MediaFilmstripMath.scrubIndex(2, -step * 0.3f, 6))
        assertEquals(3, MediaFilmstripMath.scrubIndex(2, -step, 6))
        assertEquals(0, MediaFilmstripMath.scrubIndex(2, step * 2, 6))
        assertEquals(0, MediaFilmstripMath.scrubIndex(0, step * 3, 6))
        assertEquals(5, MediaFilmstripMath.scrubIndex(5, -step * 3, 6))
    }

    @Test fun filmstripTapHitTestsActiveNeighborsAndEmptyMargin() {
        assertEquals(2, MediaFilmstripMath.hitIndex(0f, 2, 5))
        assertEquals(3, MediaFilmstripMath.hitIndex(MediaFilmstripMath.centerOffset(3, 2), 2, 5))
        assertEquals(0, MediaFilmstripMath.hitIndex(MediaFilmstripMath.centerOffset(0, 2), 2, 5))
        // Past the last thumbnail there's nothing to hit.
        assertNull(MediaFilmstripMath.hitIndex(500f, 2, 5))
        assertNull(MediaFilmstripMath.hitIndex(-500f, 2, 5))
    }

    @Test fun fullscreenViewerFilmstripScrubAndTapUpdateSelectedPageAndPlaySelectionHaptic() = runTest {
        val image = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)
        val preview = TranscriptImagePreview(
            "p1",
            listOf(
                TranscriptImagePreview.Page("p1", image, "One"),
                TranscriptImagePreview.Page("p2", image, "Two"),
                TranscriptImagePreview.Page("p3", image, "Three"),
            ),
        )
        val played = mutableListOf<Haptic>()
        val prepared = mutableListOf<Haptic>()
        val store = TestStore(FullscreenViewerFeature.State(preview, isShowingControls = true), FullscreenViewerFeature(), this) {
            this[HapticsClient] = HapticsClient(play = { played += it }, prepare = { prepared += it })
        }

        store.send(FullscreenViewerFeature.Action.FilmstripScrubBegan)
        assertEquals(listOf(Haptic.selection), prepared)

        store.send(FullscreenViewerFeature.Action.FilmstripScrubbed("p2")) { it.copy(selectedID = "p2") }
        assertEquals(listOf(Haptic.selection), played)

        // Scrubbing onto the page already selected changes nothing and plays nothing.
        store.send(FullscreenViewerFeature.Action.FilmstripScrubbed("p2"))
        assertEquals(listOf(Haptic.selection), played)

        store.send(FullscreenViewerFeature.Action.FilmstripTapped("p3")) { it.copy(selectedID = "p3") }
        assertEquals(listOf(Haptic.selection, Haptic.selection), played)

        store.send(FullscreenViewerFeature.Action.FilmstripTapped("p3"))
        store.send(FullscreenViewerFeature.Action.FilmstripTapped("unknown"))
        assertEquals(listOf(Haptic.selection, Haptic.selection), played)

        // Swiping the pager stays quiet.
        store.send(FullscreenViewerFeature.Action.PageSelected("p1")) { it.copy(selectedID = "p1") }
        assertEquals(listOf(Haptic.selection, Haptic.selection), played)
        store.finish()
    }
}