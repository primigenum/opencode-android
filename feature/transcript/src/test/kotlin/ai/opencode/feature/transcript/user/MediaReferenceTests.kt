package ai.opencode.feature.transcript.user

import ai.opencode.server.OpenCodeServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * `toolMosaicTakesALoadedShapeRevisesItsRowAndKeepsItThroughAPurge` hosted the justified mosaic;
 * the fixed tool image strip keeps only the tile load key.
 */
class MediaReferenceTests {
    private val hashA = "a1".repeat(32)

    @Test
    fun failedOverflowTileOpensTheFirstHiddenImage() {
        val ids = listOf("12", "13", "14")
        assertEquals("12", ToolImageMosaicTile.previewID(ids, failed = false))
        assertEquals("13", ToolImageMosaicTile.previewID(ids, failed = true))
        assertNull(ToolImageMosaicTile.previewID(listOf("12"), failed = true))
    }

    @Test
    fun loadKeyChangesWhenTheImageGoes() {
        val server = OpenCodeServer(url = "https://example.invalid", username = "user", password = "secret")
        val shown = ToolImageMosaicTile.loadKey(server, hashA, attempt = 0, hasImage = true)
        val purged = ToolImageMosaicTile.loadKey(server, hashA, attempt = 0, hasImage = false)
        val retried = ToolImageMosaicTile.loadKey(server, hashA, attempt = 1, hasImage = false)
        assertNotEquals("a purge under a warm tile starts its load again", shown, purged)
        assertNotEquals(purged, retried)
    }
}
