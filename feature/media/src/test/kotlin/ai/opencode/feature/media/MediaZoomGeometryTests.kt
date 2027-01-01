package ai.opencode.feature.media

import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.store.TestStore
import ai.opencode.core.strings.localized
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.model.AgentFileReference
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.math.abs

/** Android passes pixel sizes with `displayScale = 1`; the geometry is unit-free. */
class MediaZoomGeometryTests {
    @get:Rule val isolation = TestIsolationRule()

    private val page = Size(440f, 956f)

    /** CGPoint equality: `-0` equals `0` (Compose's `Offset` compares bits). */
    private fun assertPoint(expected: Offset, actual: Offset) {
        assertTrue("expected $expected but was $actual", expected.x == actual.x && expected.y == actual.y)
    }

    private fun close(a: Size, b: Size): Boolean = abs(a.width - b.width) < 0.001f && abs(a.height - b.height) < 0.001f

    @Test
    fun movieSurfaceAndItsReportedFrameStayTogetherThroughZoomAndRotation() {
        // No poster/Bitmap is needed to lay out the decoded 16:9 surface.
        val zoom = MediaZoomState(Size(1920f, 1080f))
        val frames = mutableListOf<Rect>()
        zoom.onFrame = { frames.add(it) }
        zoom.layout(Size(320f, 640f))
        assertTrue(close(Size(320f, 180f), frames.last().size))
        assertPoint(Offset(160f, 320f), frames.last().center)

        zoom.pinch(2f, Offset(160f, 320f), Offset.Zero)
        assertTrue(close(Size(640f, 360f), frames.last().size))
        zoom.layout(Size(640f, 320f))
        assertEquals(2f, zoom.zoomScale, 0f)
        assertEquals(zoom.imageFrame, frames.last())
        assertPoint(Offset(320f, 160f), frames.last().center)
    }

    @Test
    fun fitsTheWholeImageInsideThePage() {
        // Landscape: as wide as the page.
        assertTrue(close(MediaZoomGeometry.fittedSize(Size(120f, 90f), page), Size(440f, 330f)))
        // A tall screenshot: as tall as the page.
        assertTrue(close(MediaZoomGeometry.fittedSize(Size(1000f, 4000f), page), Size(239f, 956f)))
        assertEquals(Size.Zero, MediaZoomGeometry.fittedSize(Size.Zero, page))
        assertEquals(Size.Zero, MediaZoomGeometry.fittedSize(Size(10f, 10f), Size.Zero))
    }

    @Test
    fun centresContentSmallerThanThePage() {
        val insets = MediaZoomGeometry.centeringInsets(content = Size(440f, 330f), bounds = page)
        assertEquals(MediaInsets(top = 313f, left = 0f, bottom = 313f, right = 0f), insets)
        // Zoomed past the page along both axes: no insets, the edges are the image's.
        assertEquals(MediaInsets.Zero, MediaZoomGeometry.centeringInsets(content = Size(1300f, 1000f), bounds = page))
        // Pinched below fit, it stays centred.
        val pinched = MediaZoomGeometry.centeringInsets(content = Size(220f, 165f), bounds = page)
        assertEquals(MediaInsets(top = 395.5f, left = 110f, bottom = 395.5f, right = 110f), pinched)
    }

    @Test
    fun zoomsFarEnoughToSeeThePixels() {
        // A 12 MP photo on a 3× screen: one image pixel per screen pixel at
        // about 3×, so it zooms to twice that.
        val fitted = Size(440f, 330f)
        assertTrue(abs(MediaZoomGeometry.maximumScale(pixelSize = Size(4032f, 3024f), fitted = fitted, displayScale = 3f) - 6.109f) < 0.01f)
        // A small image still zooms a useful way.
        assertEquals(MediaZoomGeometry.smallestMaximumScale, MediaZoomGeometry.maximumScale(pixelSize = Size(120f, 90f), fitted = fitted, displayScale = 3f))
        assertEquals(MediaZoomGeometry.smallestMaximumScale, MediaZoomGeometry.maximumScale(pixelSize = Size(120f, 90f), fitted = Size.Zero, displayScale = 3f))
    }

    @Test
    fun doubleTapFillsThePageOrZoomsFurther() {
        // Bars above and below: zoom until it fills the page's height.
        val landscape = MediaZoomGeometry.doubleTapScale(fitted = Size(440f, 330f), bounds = page, maximum = 6f)
        assertTrue(abs(landscape - 956f / 330f) < 0.001f)
        // Already fills it: zoom in a set amount.
        assertEquals(MediaZoomGeometry.doubleTapScale, MediaZoomGeometry.doubleTapScale(fitted = Size(440f, 900f), bounds = page, maximum = 6f))
        // Never past the maximum.
        assertEquals(6f, MediaZoomGeometry.doubleTapScale(fitted = Size(440f, 40f), bounds = page, maximum = 6f))
    }

    @Test
    fun doubleTapZoomsAboutTheTapKeptInsideTheImage() {
        val content = Size(440f, 900f)
        // In the middle: centred on the tap.
        val middle = MediaZoomGeometry.zoomRect(Offset(220f, 450f), scale = 2f, bounds = page, content = content)
        assertEquals(Rect(Offset(110f, 211f), Size(220f, 478f)), middle)
        // Near a corner: slid back inside, so no empty space shows.
        val corner = MediaZoomGeometry.zoomRect(Offset(10f, 890f), scale = 2f, bounds = page, content = content)
        assertEquals(Rect(Offset(0f, 422f), Size(220f, 478f)), corner)
        // Taller than the image at that scale: centred on the image vertically.
        val short = MediaZoomGeometry.zoomRect(Offset(400f, 10f), scale = 2f, bounds = page, content = Size(440f, 330f))
        assertEquals(Rect(Offset(220f, -74f), Size(220f, 478f)), short)
    }

    @Test
    fun keepsAPointCentredWithinTheEdges() {
        val content = Size(1320f, 990f)
        val offset = MediaZoomGeometry.contentOffset(Offset(660f, 495f), bounds = page, content = content, insets = MediaInsets.Zero)
        assertPoint(Offset(440f, 17f), offset)
        // A point near an edge can't pull empty space in.
        val edge = MediaZoomGeometry.contentOffset(Offset(1300f, 0f), bounds = page, content = content, insets = MediaInsets.Zero)
        assertPoint(Offset(880f, 0f), edge)
        // Narrower than the page: held by its centring inset.
        val narrow = MediaZoomGeometry.contentOffset(
            Offset(0f, 500f),
            bounds = page,
            content = Size(300f, 1200f),
            insets = MediaInsets(top = 0f, left = 70f, bottom = 0f, right = 70f),
        )
        assertPoint(Offset(-70f, 22f), narrow)
    }

    @Test
    fun handsOffToThePagerOnlyFromTheEdgeItIsAt() {
        val content = Size(1320f, 990f)
        fun handsOff(x: Float, translation: Offset): Boolean =
            MediaZoomGeometry.handsOffToPager(offset = Offset(x, 0f), content = content, bounds = page, insets = MediaInsets.Zero, translation = translation)
        // At the left edge, dragging right turns back a page; dragging left pans.
        assertTrue(handsOff(0f, Offset(12f, 2f)))
        assertFalse(handsOff(0f, Offset(-12f, 2f)))
        // At the right edge, the other way round.
        assertTrue(handsOff(880f, Offset(-12f, 0f)))
        assertFalse(handsOff(880f, Offset(12f, 0f)))
        // In between, or mostly vertical, it pans.
        assertFalse(handsOff(400f, Offset(12f, 0f)))
        assertFalse(handsOff(0f, Offset(4f, 12f)))
        // Narrower than the page, it's at both edges.
        val narrow = MediaInsets(top = 0f, left = 70f, bottom = 0f, right = 70f)
        assertTrue(MediaZoomGeometry.handsOffToPager(offset = Offset(-70f, 0f), content = Size(300f, 1200f), bounds = page, insets = narrow, translation = Offset(-10f, 0f)))
        assertTrue(MediaZoomGeometry.handsOffToPager(offset = Offset(-70f, 0f), content = Size(300f, 1200f), bounds = page, insets = narrow, translation = Offset(10f, 0f)))
    }
}

class FullscreenViewerFeatureTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun apkDoesNotRequestInstallation() = runTest {
        val reference = AgentFileReference(path = "build.APK")
        val page = TranscriptImagePreview.Page(AgentFileDestination(reference, "/fixture"))
        val preview = TranscriptImagePreview(page.id, listOf(page))
        val file = File(reference.name)
        var saved: File? = null
        val store = TestStore(FullscreenViewerFeature.State(preview), FullscreenViewerFeature(), this) {
            this[AgentFileShareClient] = AgentFileShareClient(
                share = { _, _ -> false },
                view = { _, _ -> error("An APK must not launch the installer") },
                saveToDownloads = { copy, _ -> saved = copy },
            )
        }

        store.send(FullscreenViewerFeature.Action.ExternalOpenTapped(file)) { it.copy(documentStatus = DocumentStatus.Saving) }
        store.receive(FullscreenViewerFeature.Action.DownloadFinished(true)) { it.copy(documentStatus = DocumentStatus.Saved) }
        assertEquals(file, saved)
        store.finish()
    }

    @Test
    fun controlsStartShownAndToggleOnTap() = runTest {
        val preview = TranscriptImagePreview(id = "img-1", image = stubBitmap(), label = "Tool image 1 of 1")
        val haptics = Locked(listOf<Haptic>())
        val store = TestStore(FullscreenViewerFeature.State(preview), FullscreenViewerFeature(), this) {
            this[HapticsClient] = HapticsClient(play = { haptic -> haptics.update { it + haptic } })
        }

        assertTrue(store.state.isShowingControls)
        store.send(FullscreenViewerFeature.Action.ImageTapped) { it.copy(isShowingControls = false) }
        store.send(FullscreenViewerFeature.Action.ImageTapped) { it.copy(isShowingControls = true) }
        store.send(FullscreenViewerFeature.Action.CloseTapped) { it.copy(isDismissed = true) }
        store.finish()
        assertTrue(haptics.current.isEmpty())
    }

    @Test
    fun savingPlaysSuccessOrErrorHaptics() = runTest {
        val first = stubBitmap()
        val second = stubBitmap()
        val preview = TranscriptImagePreview(
            id = "img-1",
            pages = listOf(
                TranscriptImagePreview.Page(id = "img-1", image = first, label = "Tool image 1 of 2"),
                TranscriptImagePreview.Page(id = "img-2", image = second, label = "Tool image 2 of 2"),
            ),
        )
        val savedItems = Locked(listOf<MediaExportItem>())
        val savedPolicies = Locked(listOf<ExportMetadataPolicy>())
        val sharedItems = Locked(listOf<List<MediaExportItem>>())
        val sharedPolicies = Locked(listOf<ExportMetadataPolicy>())
        val haptics = Locked(listOf<Haptic>())
        val shouldFail = Locked(false)

        val store = TestStore(FullscreenViewerFeature.State(preview), FullscreenViewerFeature(), this) {
            this[HapticsClient] = HapticsClient(play = { haptic -> haptics.update { it + haptic } })
            this[PhotoSaveClient] = PhotoSaveClient(save = { item, policy ->
                if (shouldFail.current) throw MediaExportError.Denied
                savedItems.update { it + item }
                savedPolicies.update { it + policy }
            })
            this[MediaShareClient] = MediaShareClient(share = { items, policy ->
                sharedItems.update { it + listOf(items) }
                sharedPolicies.update { it + policy }
            })
        }

        assertEquals(null, store.state.selectedPage?.displayTitle)
        store.send(FullscreenViewerFeature.Action.PageSelected("img-2")) { it.copy(selectedID = "img-2") }
        assertEquals("lab-iso.png", TranscriptImagePreview.Page(id = "file-1", image = first, label = "lab-iso.png").displayTitle)
        assertEquals(null, TranscriptImagePreview.Page(id = "diag-1", image = first, label = "Diagram, Flowchart").displayTitle)

        store.send(FullscreenViewerFeature.Action.SaveTapped()) { it.copy(isSaving = true) }
        store.receive(FullscreenViewerFeature.Action.SaveFinished(true)) {
            it.copy(isSaving = false, saveMessage = SaveMessage.Saved)
        }
        assertEquals(1, savedItems.current.size)
        assertTrue(savedItems.current.first().fallback === second)
        assertEquals(listOf(ExportMetadataPolicy.Sanitized), savedPolicies.current)
        assertEquals(listOf(Haptic.success), haptics.current)

        shouldFail.set(true)
        store.send(FullscreenViewerFeature.Action.SaveTapped()) { it.copy(isSaving = true, saveMessage = null) }
        store.receive(FullscreenViewerFeature.Action.SaveFinished(false, MediaExportError.Denied)) {
            it.copy(isSaving = false, saveMessage = SaveMessage.Failed(MediaExportError.Denied))
        }
        assertEquals(listOf(Haptic.success, Haptic.error), haptics.current)

        store.send(FullscreenViewerFeature.Action.ShareTapped())
        assertTrue(ai.opencode.core.testing.eventually(wallClock = true) { sharedItems.current.isNotEmpty() })
        assertEquals(1, sharedItems.current.size)
        assertTrue(sharedItems.current.first().first().fallback === second)
        assertEquals(listOf(ExportMetadataPolicy.Sanitized), sharedPolicies.current)
        store.finish()
    }

    @Test
    fun copyAndOriginalActionsUseTheExpectedPolicyAndDismissNotices() = runTest {
        val image = stubBitmap()
        val preview = TranscriptImagePreview(
            id = "img-1",
            pages = listOf(TranscriptImagePreview.Page(id = "img-1", image = image, label = "Photo", mediaHash = "abc")),
        )
        val savedPolicies = Locked(listOf<ExportMetadataPolicy>())
        val sharedPolicies = Locked(listOf<ExportMetadataPolicy>())
        val copiedImages = Locked(listOf<Pair<MediaExportKind, ExportMetadataPolicy>>())
        val copiedText = Locked(listOf<String>())
        val store = TestStore(FullscreenViewerFeature.State(preview), FullscreenViewerFeature(), this) {
            this[PhotoSaveClient] = PhotoSaveClient(save = { _, policy -> savedPolicies.update { it + policy } })
            this[MediaShareClient] = MediaShareClient(share = { _, policy -> sharedPolicies.update { it + policy } })
            this[MediaClipboardClient] = MediaClipboardClient(
                copyImage = { item, policy -> copiedImages.update { it + (item.kind to policy) } },
                copyText = { text -> copiedText.update { it + text } },
            )
        }

        assertEquals("media:abc", MediaExportSupport.copyPathFor(store.state.selectedPage!!))
        store.send(FullscreenViewerFeature.Action.CopyPathTapped("media:abc"))
        assertTrue(ai.opencode.core.testing.eventually(wallClock = true) { copiedText.current == listOf("media:abc") })

        store.send(FullscreenViewerFeature.Action.CopyImageTapped(original = true))
        assertTrue(ai.opencode.core.testing.eventually(wallClock = true) { copiedImages.current.isNotEmpty() })
        store.send(FullscreenViewerFeature.Action.SaveTapped(original = true)) { it.copy(isSaving = true) }
        store.receive(FullscreenViewerFeature.Action.SaveFinished(true)) {
            it.copy(isSaving = false, saveMessage = SaveMessage.Saved)
        }
        store.send(FullscreenViewerFeature.Action.ShareTapped(original = true))
        assertTrue(ai.opencode.core.testing.eventually(wallClock = true) { sharedPolicies.current.isNotEmpty() })

        assertEquals(
            listOf(MediaExportKind.Image to ExportMetadataPolicy.OriginalWithMetadata),
            copiedImages.current,
        )
        assertEquals(listOf(ExportMetadataPolicy.OriginalWithMetadata), savedPolicies.current)
        assertEquals(listOf(ExportMetadataPolicy.OriginalWithMetadata), sharedPolicies.current)

        store.send(FullscreenViewerFeature.Action.ShareFailed(MediaExportError.NoApp)) {
            it.copy(shareError = MediaExportError.NoApp)
        }
        store.send(FullscreenViewerFeature.Action.ShareErrorDismissed) { it.copy(shareError = null) }
        store.send(FullscreenViewerFeature.Action.SaveMessageDismissed) { it.copy(saveMessage = null) }
        store.finish()
    }

    @Test
    fun unavailablePagesDoNotOfferShareOrCopyImage() {
        assertFalse(MediaExportSupport.canSharePage(
            TranscriptImagePreview.Page(id = "missing", image = null, label = "Photo", mediaHash = "abc", isUnavailable = true)
        ))
        assertFalse(MediaExportSupport.canSharePage(
            TranscriptImagePreview.Page(id = "failed", image = null, label = "Photo", mediaHash = "abc", loadFailed = true)
        ))
        assertFalse(MediaExportSupport.canSharePage(
            TranscriptImagePreview.Page(id = "broken", image = null, label = "Broken", original = byteArrayOf(0), originalFailed = true)
        ))
        // A reference still loading can succeed, and a decoded bitmap is worth a share; a failure reports an error.
        assertTrue(MediaExportSupport.canSharePage(
            TranscriptImagePreview.Page(id = "loading", image = null, label = "Photo", mediaHash = "abc")
        ))
        assertTrue(MediaExportSupport.canSharePage(
            TranscriptImagePreview.Page(id = "broken-image", image = stubBitmap(), label = "Broken", original = byteArrayOf(0), originalFailed = true)
        ))
    }

    @Test
    fun unavailablePagesReportShareAndCopyErrorsInsteadOfDoingNothing() = runTest {
        val missing = TranscriptImagePreview.Page(id = "missing", image = null, label = "Photo", mediaHash = "abc", isUnavailable = true)
        val failed = TranscriptImagePreview.Page(id = "failed", image = null, label = "Photo", mediaHash = "def", loadFailed = true)
        val preview = TranscriptImagePreview(id = missing.id, pages = listOf(missing, failed))
        val shared = Locked(listOf<List<MediaExportItem>>())
        val copied = Locked(listOf<MediaExportItem>())
        val haptics = Locked(listOf<Haptic>())
        val store = TestStore(FullscreenViewerFeature.State(preview), FullscreenViewerFeature(), this) {
            this[MediaShareClient] = MediaShareClient(share = { items, _ -> shared.update { it + listOf(items) } })
            this[MediaClipboardClient] = MediaClipboardClient(copyImage = { item, _ -> copied.update { it + item } })
            this[HapticsClient] = HapticsClient(play = { haptic -> haptics.update { it + haptic } })
        }
        val shareTitle = store.withDependencies { localized(R.string.media_share_failed_title) }
        val exportTitle = store.withDependencies { localized(R.string.media_export_failed_title) }
        val detail = store.withDependencies { localized(R.string.media_export_failed_detail) }

        var error: MediaExportError? = null
        store.send(FullscreenViewerFeature.Action.ShareTapped())
        store.receive(
            matches = { action ->
                (action as? FullscreenViewerFeature.Action.ShareFailed)?.let { error = it.error; true } ?: false
            },
            description = "ShareFailed",
        ) { it.copy(shareError = requireNotNull(error)) }
        assertEquals(MediaExportError.Failed(shareTitle, detail), error)
        store.send(FullscreenViewerFeature.Action.ShareErrorDismissed) { it.copy(shareError = null) }

        store.send(FullscreenViewerFeature.Action.PageSelected(failed.id)) { it.copy(selectedID = failed.id) }
        store.send(FullscreenViewerFeature.Action.CopyImageTapped())
        error = null
        store.receive(
            matches = { action ->
                (action as? FullscreenViewerFeature.Action.ShareFailed)?.let { error = it.error; true } ?: false
            },
            description = "ShareFailed",
        ) { it.copy(shareError = requireNotNull(error)) }
        assertEquals(MediaExportError.Failed(exportTitle, detail), error)
        store.finish()
        assertTrue(shared.current.isEmpty())
        assertTrue(copied.current.isEmpty())
        assertEquals(listOf(Haptic.error, Haptic.error), haptics.current)
    }

    private fun documentPage(path: String): TranscriptImagePreview.Page =
        TranscriptImagePreview.Page(AgentFileDestination(AgentFileReference(path = path), "/fixture"))

    private fun documentPreview(vararg pages: TranscriptImagePreview.Page) =
        TranscriptImagePreview(pages.first().id, pages.toList())

    @Test
    fun installingFromANonApkDocumentDoesNothing() = runTest {
        val page = documentPage("report.pdf")
        val calls = Locked(0)
        val store = TestStore(FullscreenViewerFeature.State(documentPreview(page)), FullscreenViewerFeature(), this) {
            this[AgentFileInstallClient] = AgentFileInstallClient(
                canRequestPackageInstalls = { calls.update { it + 1 }; true },
                openInstallPermissionSettings = { calls.update { it + 1 } },
                install = { calls.update { it + 1 }; AgentFileInstallResult.Started },
                launchPendingConfirmation = { calls.update { it + 1 }; true },
            )
        }

        store.send(FullscreenViewerFeature.Action.InstallApkTapped(File("report.pdf")))
        assertEquals(ApkInstallState.Idle, store.state.apkInstall)
        assertEquals(0, calls.current)
        store.finish()
    }

    @Test
    fun anApkWithoutPermissionOpensSettingsAndRetriesOnlyOnceGranted() = runTest {
        val page = documentPage("build.APK")
        val apk = File("build.APK")
        var allowed = false
        val settings = Locked(0)
        val installs = Locked(listOf<File>())
        val store = TestStore(FullscreenViewerFeature.State(documentPreview(page)), FullscreenViewerFeature(), this) {
            this[AgentFileInstallClient] = AgentFileInstallClient(
                canRequestPackageInstalls = { allowed },
                openInstallPermissionSettings = { settings.update { it + 1 } },
                install = { file -> installs.update { it + file }; AgentFileInstallResult.Started },
            )
        }

        store.send(FullscreenViewerFeature.Action.InstallApkTapped(apk)) {
            it.copy(apkInstall = ApkInstallState.PermissionRequired(apk))
        }
        assertTrue(ai.opencode.core.testing.eventually(wallClock = true) { settings.current == 1 })
        assertEquals(emptyList<File>(), installs.current)

        // Still denied: resuming leaves the same state and neither opens Settings again nor installs.
        store.send(FullscreenViewerFeature.Action.ApkInstallResumed)
        assertTrue(ai.opencode.core.testing.eventually(wallClock = true) { settings.current == 1 })
        assertEquals(ApkInstallState.PermissionRequired(apk), store.state.apkInstall)

        allowed = true
        store.send(FullscreenViewerFeature.Action.ApkInstallResumed) {
            it.copy(apkInstall = ApkInstallState.Installing(apk))
        }
        store.receive(FullscreenViewerFeature.Action.ApkInstallFinished(AgentFileInstallResult.Started))
        assertEquals(listOf(apk), installs.current)
        assertEquals(1, settings.current)

        // A second tap while the session runs is ignored.
        store.send(FullscreenViewerFeature.Action.InstallApkTapped(apk))
        assertEquals(listOf(apk), installs.current)
        store.finish()
    }

    @Test
    fun aFailedInstallShowsTheFailure() = runTest {
        val page = documentPage("build.apk")
        val apk = File("build.apk")
        val store = TestStore(FullscreenViewerFeature.State(documentPreview(page)), FullscreenViewerFeature(), this) {
            this[AgentFileInstallClient] = AgentFileInstallClient(
                canRequestPackageInstalls = { true },
                install = { AgentFileInstallResult.Failed },
            )
        }

        store.send(FullscreenViewerFeature.Action.InstallApkTapped(apk)) {
            it.copy(apkInstall = ApkInstallState.Installing(apk))
        }
        store.receive(FullscreenViewerFeature.Action.ApkInstallFinished(AgentFileInstallResult.Failed)) {
            it.copy(apkInstall = ApkInstallState.Failed())
        }
        store.finish()
    }

    @Test
    fun onlyIdlePermissionRequiredAndFailedAllowAnInstallAttempt() {
        val apk = File("build.apk")
        assertTrue(ApkInstallState.Idle.allowsInstallAttempt())
        assertTrue(ApkInstallState.PermissionRequired(apk).allowsInstallAttempt())
        assertTrue(ApkInstallState.Failed().allowsInstallAttempt())
        assertFalse(ApkInstallState.Installing(apk).allowsInstallAttempt())
        assertFalse(ApkInstallState.AwaitingOutcome(apk).allowsInstallAttempt())
        assertFalse(ApkInstallState.Succeeded.allowsInstallAttempt())
    }

    @Test
    fun aConfirmedInstallReportsItsOutcomeThroughTheClient() = runTest {
        val page = documentPage("build.apk")
        val apk = File("build.apk")
        var pending: AgentFileInstallOutcome? = null
        val installs = Locked(0)
        val store = TestStore(FullscreenViewerFeature.State(documentPreview(page)), FullscreenViewerFeature(), this) {
            this[AgentFileInstallClient] = AgentFileInstallClient(
                canRequestPackageInstalls = { true },
                install = { installs.update { it + 1 }; AgentFileInstallResult.Started },
                takeOutcome = { pending.also { pending = null } },
            )
        }

        // An outcome with no install running is consumed and changes nothing.
        pending = AgentFileInstallOutcome.Success
        store.send(FullscreenViewerFeature.Action.ApkInstallOutcomeReported(AgentFileInstallOutcome.Success))
        assertNull(pending)

        store.send(FullscreenViewerFeature.Action.InstallApkTapped(apk)) {
            it.copy(apkInstall = ApkInstallState.Installing(apk))
        }
        store.receive(FullscreenViewerFeature.Action.ApkInstallFinished(AgentFileInstallResult.Started))

        pending = AgentFileInstallOutcome.Success
        store.send(FullscreenViewerFeature.Action.ApkInstallOutcomeReported(AgentFileInstallOutcome.Success)) {
            it.copy(apkInstall = ApkInstallState.Succeeded)
        }
        assertNull(pending)
        assertEquals(1, installs.current)

        // Succeeded blocks another attempt: the tap starts no session and leaves the state alone.
        pending = AgentFileInstallOutcome.Success
        store.send(FullscreenViewerFeature.Action.InstallApkTapped(apk))
        assertEquals(1, installs.current)
        assertEquals(ApkInstallState.Succeeded, store.state.apkInstall)
        assertEquals(AgentFileInstallOutcome.Success, pending)
        store.finish()

        // The failure mapping still lands in Failed with the reason and the system's message.
        var failed: AgentFileInstallOutcome? = null
        val failing = TestStore(FullscreenViewerFeature.State(documentPreview(page)), FullscreenViewerFeature(), this) {
            this[AgentFileInstallClient] = AgentFileInstallClient(
                canRequestPackageInstalls = { true },
                install = { AgentFileInstallResult.Started },
                takeOutcome = { failed.also { failed = null } },
            )
        }
        failing.send(FullscreenViewerFeature.Action.InstallApkTapped(apk)) {
            it.copy(apkInstall = ApkInstallState.Installing(apk))
        }
        failing.receive(FullscreenViewerFeature.Action.ApkInstallFinished(AgentFileInstallResult.Started))

        val failure = AgentFileInstallOutcome.Failure(ApkInstallFailureReason.Incompatible, "INSTALL_FAILED_NO_MATCHING_ABIS")
        failed = failure
        failing.send(FullscreenViewerFeature.Action.ApkInstallOutcomeReported(failure)) {
            it.copy(apkInstall = ApkInstallState.Failed(ApkInstallFailureReason.Incompatible, "INSTALL_FAILED_NO_MATCHING_ABIS"))
        }
        assertNull(failed)
        failing.finish()
    }

    @Test
    fun anOutcomeArrivingAfterResumeIsStillShown() = runTest {
        val page = documentPage("build.apk")
        val apk = File("build.apk")
        var pending: AgentFileInstallOutcome? = null
        val store = TestStore(FullscreenViewerFeature.State(documentPreview(page)), FullscreenViewerFeature(), this) {
            this[AgentFileInstallClient] = AgentFileInstallClient(
                canRequestPackageInstalls = { true },
                install = { AgentFileInstallResult.Started },
                launchPendingConfirmation = { false },
                takeOutcome = { pending.also { pending = null } },
            )
        }

        store.send(FullscreenViewerFeature.Action.InstallApkTapped(apk)) {
            it.copy(apkInstall = ApkInstallState.Installing(apk))
        }
        store.receive(FullscreenViewerFeature.Action.ApkInstallFinished(AgentFileInstallResult.Started))

        // The app resumes before the system's broadcast reaches the receiver.
        store.send(FullscreenViewerFeature.Action.ApkInstallResumed) {
            it.copy(apkInstall = ApkInstallState.Installing(apk))
        }
        store.receive(FullscreenViewerFeature.Action.ApkInstallResumeFinished(false)) {
            it.copy(apkInstall = ApkInstallState.AwaitingOutcome(apk))
        }

        pending = AgentFileInstallOutcome.Success
        store.send(FullscreenViewerFeature.Action.ApkInstallOutcomeReported(AgentFileInstallOutcome.Success)) {
            it.copy(apkInstall = ApkInstallState.Succeeded)
        }
        assertNull(pending)
        store.finish()
    }

    @Test
    fun resumingAfterAConfirmedInstallShowsItsFailureInsteadOfGoingIdle() = runTest {
        val page = documentPage("build.apk")
        val apk = File("build.apk")
        var pending: AgentFileInstallOutcome? = null
        val launches = Locked(0)
        val store = TestStore(FullscreenViewerFeature.State(documentPreview(page)), FullscreenViewerFeature(), this) {
            this[AgentFileInstallClient] = AgentFileInstallClient(
                canRequestPackageInstalls = { true },
                install = { AgentFileInstallResult.Started },
                launchPendingConfirmation = { launches.update { it + 1 }; true },
                takeOutcome = { pending.also { pending = null } },
            )
        }

        store.send(FullscreenViewerFeature.Action.InstallApkTapped(apk)) {
            it.copy(apkInstall = ApkInstallState.Installing(apk))
        }
        store.receive(FullscreenViewerFeature.Action.ApkInstallFinished(AgentFileInstallResult.Started))

        val failure = AgentFileInstallOutcome.Failure(ApkInstallFailureReason.Incompatible, "INSTALL_FAILED_NO_MATCHING_ABIS")
        pending = failure
        store.send(FullscreenViewerFeature.Action.ApkInstallResumed) {
            it.copy(apkInstall = ApkInstallState.Failed(ApkInstallFailureReason.Incompatible, "INSTALL_FAILED_NO_MATCHING_ABIS"))
        }
        assertEquals(0, launches.current)
        assertNull(pending)

        // Retrying drops a stale result and starts a fresh session.
        pending = failure
        store.send(FullscreenViewerFeature.Action.InstallApkTapped(apk)) {
            it.copy(apkInstall = ApkInstallState.Installing(apk))
        }
        assertNull(pending)
        store.receive(FullscreenViewerFeature.Action.ApkInstallFinished(AgentFileInstallResult.Started))
        store.finish()
    }

    @Test
    fun aPermissionRefusalFromTheInstallerOpensSettingsAndKeepsTheFile() = runTest {
        val page = documentPage("build.apk")
        val apk = File("build.apk")
        val settings = Locked(0)
        val store = TestStore(FullscreenViewerFeature.State(documentPreview(page)), FullscreenViewerFeature(), this) {
            this[AgentFileInstallClient] = AgentFileInstallClient(
                canRequestPackageInstalls = { true },
                openInstallPermissionSettings = { settings.update { it + 1 } },
                install = { AgentFileInstallResult.PermissionRequired },
            )
        }

        store.send(FullscreenViewerFeature.Action.InstallApkTapped(apk)) {
            it.copy(apkInstall = ApkInstallState.Installing(apk))
        }
        store.receive(FullscreenViewerFeature.Action.ApkInstallFinished(AgentFileInstallResult.PermissionRequired)) {
            it.copy(apkInstall = ApkInstallState.PermissionRequired(apk))
        }
        assertTrue(ai.opencode.core.testing.eventually(wallClock = true) { settings.current == 1 })
        store.finish()
    }

    @Test
    fun resumingWhileInstallingLaunchesADeferredConfirmation() = runTest {
        val page = documentPage("build.apk")
        val apk = File("build.apk")
        val launches = Locked(0)
        val store = TestStore(FullscreenViewerFeature.State(documentPreview(page)), FullscreenViewerFeature(), this) {
            this[AgentFileInstallClient] = AgentFileInstallClient(
                canRequestPackageInstalls = { true },
                install = { AgentFileInstallResult.Started },
                launchPendingConfirmation = { launches.update { it + 1 }; true },
            )
        }

        store.send(FullscreenViewerFeature.Action.ApkInstallResumed)
        assertEquals(0, launches.current)

        store.send(FullscreenViewerFeature.Action.InstallApkTapped(apk)) {
            it.copy(apkInstall = ApkInstallState.Installing(apk))
        }
        store.receive(FullscreenViewerFeature.Action.ApkInstallFinished(AgentFileInstallResult.Started))
        store.send(FullscreenViewerFeature.Action.ApkInstallResumed)
        store.receive(FullscreenViewerFeature.Action.ApkInstallResumeFinished(true))
        assertEquals(1, launches.current)
        assertEquals(ApkInstallState.Installing(apk), store.state.apkInstall)
        store.finish()
    }

    @Test
    fun aDismissedSystemDialogWaitsForItsOutcomeBeforeAllowingRetry() = runTest {
        val page = documentPage("build.apk")
        val apk = File("build.apk")
        var pending = true
        var outcome: AgentFileInstallOutcome? = null
        val installs = Locked(listOf<File>())
        val store = TestStore(FullscreenViewerFeature.State(documentPreview(page)), FullscreenViewerFeature(), this) {
            this[AgentFileInstallClient] = AgentFileInstallClient(
                canRequestPackageInstalls = { true },
                install = { file -> installs.update { it + file }; AgentFileInstallResult.Started },
                launchPendingConfirmation = { pending },
                takeOutcome = { outcome.also { outcome = null } },
            )
        }

        store.send(FullscreenViewerFeature.Action.InstallApkTapped(apk)) {
            it.copy(apkInstall = ApkInstallState.Installing(apk))
        }
        store.receive(FullscreenViewerFeature.Action.ApkInstallFinished(AgentFileInstallResult.Started))

        // A deferred confirmation did launch: still installing.
        store.send(FullscreenViewerFeature.Action.ApkInstallResumed)
        store.receive(FullscreenViewerFeature.Action.ApkInstallResumeFinished(true)) {
            it.copy(apkInstall = ApkInstallState.Installing(apk))
        }
        assertEquals(ApkInstallState.Installing(apk), store.state.apkInstall)

        // The system dialog is gone (dismissed or finished) before the result arrives.
        pending = false
        store.send(FullscreenViewerFeature.Action.ApkInstallResumed) {
            it.copy(apkInstall = ApkInstallState.Installing(apk))
        }
        store.receive(FullscreenViewerFeature.Action.ApkInstallResumeFinished(false)) {
            it.copy(apkInstall = ApkInstallState.AwaitingOutcome(apk))
        }
        assertEquals(ApkInstallState.AwaitingOutcome(apk), store.state.apkInstall)

        // While the system's result is on its way, a tap is ignored: no new session, no state
        // change and the pending outcome stays untouched.
        outcome = AgentFileInstallOutcome.Success
        store.send(FullscreenViewerFeature.Action.InstallApkTapped(apk))
        assertEquals(listOf(apk), installs.current)
        assertEquals(ApkInstallState.AwaitingOutcome(apk), store.state.apkInstall)
        assertEquals(AgentFileInstallOutcome.Success, outcome)

        // The system reports cancellation: the button is enabled again and a tap retries.
        val aborted = AgentFileInstallOutcome.Failure(ApkInstallFailureReason.Aborted)
        outcome = aborted
        store.send(FullscreenViewerFeature.Action.ApkInstallOutcomeReported(aborted)) {
            it.copy(apkInstall = ApkInstallState.Failed(ApkInstallFailureReason.Aborted))
        }
        assertNull(outcome)
        store.send(FullscreenViewerFeature.Action.InstallApkTapped(apk)) {
            it.copy(apkInstall = ApkInstallState.Installing(apk))
        }
        store.receive(FullscreenViewerFeature.Action.ApkInstallFinished(AgentFileInstallResult.Started))
        assertEquals(listOf(apk, apk), installs.current)
        store.finish()
    }

    @Test
    fun changingThePageOrClosingClearsTheApkInstallState() = runTest {
        val apkPage = documentPage("build.apk")
        val pdfPage = documentPage("report.pdf")
        val apk = File("build.apk")
        val settings = Locked(0)
        val store = TestStore(FullscreenViewerFeature.State(documentPreview(apkPage, pdfPage)), FullscreenViewerFeature(), this) {
            this[AgentFileInstallClient] = AgentFileInstallClient(
                canRequestPackageInstalls = { false },
                openInstallPermissionSettings = { settings.update { it + 1 } },
            )
        }

        store.send(FullscreenViewerFeature.Action.InstallApkTapped(apk)) {
            it.copy(apkInstall = ApkInstallState.PermissionRequired(apk))
        }
        assertTrue(ai.opencode.core.testing.eventually(wallClock = true) { settings.current == 1 })
        store.send(FullscreenViewerFeature.Action.PageSelected(pdfPage.id)) {
            it.copy(selectedID = pdfPage.id, apkInstall = ApkInstallState.Idle)
        }
        store.send(FullscreenViewerFeature.Action.PageSelected(apkPage.id)) {
            it.copy(selectedID = apkPage.id)
        }
        store.send(FullscreenViewerFeature.Action.InstallApkTapped(apk)) {
            it.copy(apkInstall = ApkInstallState.PermissionRequired(apk))
        }
        store.send(FullscreenViewerFeature.Action.CloseTapped) {
            it.copy(isDismissed = true, apkInstall = ApkInstallState.Idle)
        }
        store.finish()
    }
}
