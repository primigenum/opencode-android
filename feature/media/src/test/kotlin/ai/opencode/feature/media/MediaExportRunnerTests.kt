package ai.opencode.feature.media

import ai.opencode.core.testing.TestIsolationRule
import java.util.Collections
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class MediaExportRunnerTests {
    @get:Rule val isolation = TestIsolationRule()

    private fun item(kind: MediaExportKind, name: String = "item.png") = MediaExportItem(
        name = name,
        mime = when (kind) {
            MediaExportKind.Image -> "image/png"
            MediaExportKind.Video -> "video/mp4"
            MediaExportKind.Document -> "application/pdf"
        },
        kind = kind,
        payload = MediaExportPayload.Bytes(byteArrayOf(1)),
    )

    @Test
    fun saveSkipsDocumentsAndUsesTheSanitizedPolicy() = runTest {
        val saved = Collections.synchronizedList(mutableListOf<MediaExportItem>())
        val policies = Collections.synchronizedList(mutableListOf<ExportMetadataPolicy>())
        val photos = PhotoSaveClient(save = { item, policy ->
            saved += item
            policies += policy
        })
        val message = MediaExportRunner.save(
            listOf(item(MediaExportKind.Image), item(MediaExportKind.Document, "spec.pdf"), item(MediaExportKind.Video, "clip.mp4")),
            photos,
        )
        assertEquals(SaveMessage.Saved, message)
        assertEquals(listOf(MediaExportKind.Image, MediaExportKind.Video), saved.map { it.kind })
        assertEquals(listOf(ExportMetadataPolicy.Sanitized, ExportMetadataPolicy.Sanitized), policies)
    }

    @Test
    fun saveFailsWhenOnlyDocumentsArePickedOrTheClientThrows() = runTest {
        val photos = PhotoSaveClient(save = { _, _ -> })
        val documents = MediaExportRunner.save(listOf(item(MediaExportKind.Document, "spec.pdf")), photos)
        assertTrue(documents is SaveMessage.Failed)

        val denied = MediaExportRunner.save(listOf(item(MediaExportKind.Image)), PhotoSaveClient(save = { _, _ -> throw MediaExportError.Denied }))
        assertEquals(SaveMessage.Failed(MediaExportError.Denied), denied)
    }

    @Test
    fun shareRefusesEmptyAndOversizedBatchesBeforeReachingTheClient() = runTest {
        var calls = 0
        val share = MediaShareClient(share = { _, _ -> calls += 1 })
        assertTrue(MediaExportRunner.share(emptyList(), share) is SaveMessage.Failed)
        val tooMany = List(MAX_SHARE_ITEMS + 1) { item(MediaExportKind.Image, "photo-$it.png") }
        assertEquals(SaveMessage.Failed(MediaExportError.TooMany), MediaExportRunner.share(tooMany, share))
        assertEquals(0, calls)

        val batch = List(MAX_SHARE_ITEMS) { item(MediaExportKind.Image, "photo-$it.png") }
        assertNull(MediaExportRunner.share(batch, share))
        assertEquals(1, calls)
    }

    @Test
    fun shareAndCopyImageMapClientFailures() = runTest {
        val share = MediaShareClient(share = { _, _ -> throw MediaExportError.NoApp })
        assertEquals(SaveMessage.Failed(MediaExportError.NoApp), MediaExportRunner.share(listOf(item(MediaExportKind.Image)), share))

        val copied = Collections.synchronizedList(mutableListOf<MediaExportItem>())
        val clipboard = MediaClipboardClient(copyImage = { export, _ -> copied += export })
        assertTrue(MediaExportRunner.copyImage(null, clipboard) is SaveMessage.Failed)
        assertTrue(MediaExportRunner.copyImage(item(MediaExportKind.Video, "clip.mp4"), clipboard) is SaveMessage.Failed)
        assertTrue(copied.isEmpty())
        assertNull(MediaExportRunner.copyImage(item(MediaExportKind.Image), clipboard))
        assertEquals(1, copied.size)

        val denied = MediaClipboardClient(copyImage = { _, _ -> throw MediaExportError.Denied })
        assertEquals(
            SaveMessage.Failed(MediaExportError.Denied),
            MediaExportRunner.copyImage(item(MediaExportKind.Image), denied),
        )
    }
}
