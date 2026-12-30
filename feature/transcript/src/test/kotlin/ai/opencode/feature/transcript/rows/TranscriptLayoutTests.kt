package ai.opencode.feature.transcript.rows

import ai.opencode.feature.media.MermaidDiagramMetrics
import ai.opencode.feature.transcript.markdown.ui.MarkdownImage
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.AgentFileReference
import androidx.compose.ui.geometry.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/*
 * Port of iOS `TranscriptLayoutTests.swift`.
 *
 * Dropped with row growth (deliberate Android divergence, see docs/parity/transcript.md: the
 * bottom-anchored list lays rows out at their full height, so no edge fades in what a growth
 * brings): growthSoftEdgeNeverDimsWhatTheRowAlreadyShowed, growthSoftEdgeWidensWithTheRowAndEasesAway,
 * aPromotionThatTakesTheGrowthOverEasesItsEdgeAway.
 *
 * Dropped (`TranscriptLayoutTests`, UIKit layout probes):
 * - layoutDuringScrollCommandDoesNotRecursivelyScroll (content-offset KVO re-entering
 *   `viewDidLayoutSubviews`; Compose layout passes aren't re-entrant)
 * - reconfiguredTableSettlesAtFractionalOffsets (`UIHostingConfiguration` cell self-sizing depth)
 * - hairlineSnapsWithoutMovingItsMeasurement (`HairlineRule.pixelOffset`; Compose places the
 *   one-pixel rule on whole pixels, so Android has no offset to compute)
 *
 * Dropped with the fixed tool image strip (Android divergence): `JustifiedImageRowsTests`'
 * aLoneImageFillsTheWidthAtItsOwnShape, aLoneTallScreenshotStopsAtTheCapWithoutCropping,
 * everyImageKeepsItsShapeAndFullRowsFillTheWidth, aPanoramaTakesARowToItself,
 * aMediaTileWithoutDimensionsTakesItsShapeOnceLoaded and
 * aTilesNewShapeRevisesItsRowOnlyWhenTheLayoutChanges.
 */
class TranscriptLayoutTests {
    @Test
    fun toolImageStripCapsOversizedRunsAndPreservesSmallOnes() {
        assertEquals(0, ToolImageStrip.visibleCount(0))
        assertEquals(1, ToolImageStrip.visibleCount(1))
        assertEquals(4, ToolImageStrip.visibleCount(4))
        assertEquals(12, ToolImageStrip.visibleCount(12))
        assertEquals(12, ToolImageStrip.visibleCount(13))
        assertEquals(12, ToolImageStrip.visibleCount(30))
        assertEquals(3, ToolImageStrip.visibleCount(8, limit = 3))
    }

    @Test
    fun aMarkdownImageOutsideTheFolderWaitsForATap() {
        val server = OpenCodeServer(url = "https://example.invalid", username = "user", password = "secret")
        val directory = "/work/repo"
        val outside = "/tmp/shots/a.png"
        assertEquals("a.png", MarkdownImage.outsideFile(outside, AgentFileReference.fromLink(outside), server, directory)?.name)
        for (inside in listOf("/work/repo/docs/a.png", "docs/a.png")) {
            assertNull(MarkdownImage.outsideFile(inside, AgentFileReference.fromLink(inside), server, directory))
        }
        val remote = "https://example.com/a.png"
        assertNull(MarkdownImage.outsideFile(remote, AgentFileReference.fromLink(remote), server, directory))
    }

    @Test
    fun markdownImageAndMermaidDiagramReviseRowsOnAsyncHeightChanges() {
        // Cached Markdown images laid out on Frame 0 do not revise the row when the load runs.
        assertFalse(MarkdownImage.revisesRow(hadImage = true, wasFailed = false, nextImage = true, nextFailed = false))
        // Cold placeholder (120 dp) -> loaded image or failed card (48 dp) revises the row.
        assertTrue(MarkdownImage.revisesRow(hadImage = false, wasFailed = false, nextImage = true, nextFailed = false))
        assertTrue(MarkdownImage.revisesRow(hadImage = false, wasFailed = false, nextImage = false, nextFailed = true))
        // Retrying from failed card -> loading placeholder revises the row.
        assertTrue(MarkdownImage.revisesRow(hadImage = false, wasFailed = true, nextImage = false, nextFailed = false))

        // Mermaid cards sized from a prepared diagram do not revise when the render confirms the same size.
        val preloaded = Size(320f, 180f)
        assertFalse(MermaidDiagramMetrics.revisesRow(laidOutSize = preloaded, renderedSize = preloaded))
        // Uncached placeholder or changed diagram dimensions revise the row.
        assertTrue(MermaidDiagramMetrics.revisesRow(laidOutSize = null, renderedSize = preloaded))
        assertTrue(MermaidDiagramMetrics.revisesRow(laidOutSize = preloaded, renderedSize = Size(320f, 240f)))
    }
}
