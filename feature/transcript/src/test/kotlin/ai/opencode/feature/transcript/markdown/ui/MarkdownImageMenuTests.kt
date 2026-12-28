package ai.opencode.feature.transcript.markdown.ui

import ai.opencode.core.dependencies.DependencyValues
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.core.ui.OpenCodeAppTheme
import ai.opencode.feature.media.DecodedImageCache
import ai.opencode.feature.media.ExportMetadataPolicy
import ai.opencode.feature.media.MediaClipboardClient
import ai.opencode.feature.media.MediaExportItem
import ai.opencode.feature.media.MediaShareClient
import ai.opencode.feature.media.PhotoSaveClient
import ai.opencode.feature.transcript.LocalTranscriptRowContext
import ai.opencode.feature.transcript.TranscriptAction
import ai.opencode.feature.transcript.TranscriptDisclosureState
import ai.opencode.feature.transcript.TranscriptRowContext
import ai.opencode.server.model.AgentFileReference
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import java.time.Duration
import java.util.Collections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MarkdownImageMenuTests {
    @get:Rule val isolation = TestIsolationRule()

    private val actions = mutableListOf<TranscriptAction>()
    private val haptics = mutableListOf<Haptic>()
    private val copiedImages = Collections.synchronizedList(mutableListOf<MediaExportItem>())
    private val copiedPolicies = Collections.synchronizedList(mutableListOf<ExportMetadataPolicy>())
    private val copiedText = Collections.synchronizedList(mutableListOf<String>())
    private val saved = Collections.synchronizedList(mutableListOf<MediaExportItem>())
    private val shared = Collections.synchronizedList(mutableListOf<List<MediaExportItem>>())
    private val savedPolicies = Collections.synchronizedList(mutableListOf<ExportMetadataPolicy>())
    private val sharedPolicies = Collections.synchronizedList(mutableListOf<ExportMetadataPolicy>())

    private var mounted: Mounted? = null

    private class Mounted(val controller: ActivityController<ComponentActivity>, val view: ComposeView) {
        fun dispose() {
            view.disposeComposition()
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun mount(fallbackFile: AgentFileReference? = null, directory: String? = null): Mounted {
        val values = DependencyValues.testing().update {
            this[DecodedImageCache] = DecodedImageCache().also { it.insert(bitmap(), "inline") }
            this[HapticsClient] = HapticsClient(play = { synchronized(haptics) { haptics += it } })
            this[MediaClipboardClient] = MediaClipboardClient(
                copyImage = { item, policy ->
                    copiedImages += item
                    copiedPolicies += policy
                },
                copyText = { text -> copiedText += text },
            )
            this[PhotoSaveClient] = PhotoSaveClient(save = { item, policy ->
                saved += item
                savedPolicies += policy
            })
            this[MediaShareClient] = MediaShareClient(share = { items, policy ->
                shared += items
                sharedPolicies += policy
            })
        }
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val view = ComposeView(controller.get())
        controller.get().setContentView(view)
        DependencyValues.withValues(values) {
            view.setContent {
                OpenCodeAppTheme {
                    CompositionLocalProvider(
                        LocalTranscriptRowContext provides TranscriptRowContext(
                            server = null,
                            sessionID = null,
                            directory = directory,
                            disclosure = TranscriptDisclosureState(),
                            send = { actions += it },
                        ),
                    ) {
                        MarkdownImage(source = "inline", alt = "Photo", server = null, directory = directory, fallbackFile = fallbackFile)
                    }
                }
            }
            pump(view)
        }
        return Mounted(controller, view).also { mounted = it }
    }

    private fun bitmap(): Bitmap = Bitmap.createBitmap(16, 12, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }

    @Test
    fun tapOpensTheViewerAndLongPressPlaysHapticAndShowsTheMenu() {
        try {
            val mounted = mount()
            val image = node(mounted.view, "markdown-image")
            assertNotNull("the loaded image is tagged", image)
            assertTrue("normal taps open the viewer", image!!.config.getOrNull(SemanticsActions.OnClick) != null)
            image.click()
            pump(mounted.view)
            val preview = actions.filterIsInstance<TranscriptAction.PreviewImage>().single()
            assertEquals("inline", preview.preview.id)

            assertTrue("opening the viewer does not open the menu", node(mounted.view, "markdown-image-open") == null)
            val labels = image.config.getOrNull(SemanticsActions.CustomActions)!!.map { it.label }
            assertEquals(listOf("Copy Image", "Save to Photos", "Share"), labels)
            assertNotNull(image.config.getOrNull(SemanticsActions.OnLongClick))

            image.longClick()
            pump(mounted.view)
            assertEquals(listOf(Haptic.tap), haptics)
            assertNotNull("the menu opens with Abrir", nodes(mounted.view).firstOrNull { it.tag() == "markdown-image-open" })
            assertNotNull("the menu offers Copy Image", nodes(mounted.view).firstOrNull { it.tag() == "markdown-image-copy-image" })
            assertNotNull("the menu offers Save", nodes(mounted.view).firstOrNull { it.tag() == "markdown-image-save" })
            assertNotNull("the menu offers Share", nodes(mounted.view).firstOrNull { it.tag() == "markdown-image-share" })
        } finally {
            mounted?.dispose()
        }
    }

    @Test
    fun menuCopySaveShareAndCopyPathUseTheT1Clients() {
        try {
            val mounted = mount(
                fallbackFile = AgentFileReference(path = "shots/photo.png"),
                directory = "/workspace",
            )
            val image = node(mounted.view, "markdown-image")!!
            val labels = image.config.getOrNull(SemanticsActions.CustomActions)!!.map { it.label }
            assertEquals(listOf("Copy Image", "Save to Photos", "Share", "Copy Path"), labels)

            invokeCustom(mounted, "Copy Image")
            eventuallyTrue { copiedImages.isNotEmpty() }
            assertEquals("photo.png", copiedImages.single().name)
            assertEquals(listOf(ExportMetadataPolicy.Sanitized), copiedPolicies)

            invokeCustom(mounted, "Save to Photos")
            eventuallyTrue { saved.isNotEmpty() }
            assertEquals(listOf(ExportMetadataPolicy.Sanitized), savedPolicies)
            eventuallyTrue { node(mounted.view, "markdown-image-notice") != null }
            assertTrue(texts(mounted.view).any { it == "Saved to Photos" })

            invokeCustom(mounted, "Share")
            eventuallyTrue { shared.isNotEmpty() }
            assertEquals(listOf(ExportMetadataPolicy.Sanitized), sharedPolicies)
            assertEquals(1, shared.single().size)

            invokeCustom(mounted, "Copy Path")
            pump(mounted.view)
            assertEquals(listOf("/workspace/shots/photo.png"), copiedText)
        } finally {
            mounted?.dispose()
        }
    }

    private fun invokeCustom(mounted: Mounted, label: String) {
        val node = node(mounted.view, "markdown-image")!!
        val action = node.config.getOrNull(SemanticsActions.CustomActions)!!.first { it.label == label }
        action.action()
        pump(mounted.view)
    }

    private fun SemanticsNode.click() {
        val action = config.getOrNull(SemanticsActions.OnClick)?.action
        assertNotNull("Node $config has OnClick", action)
        action!!.invoke()
    }

    private fun SemanticsNode.longClick() {
        val action = config.getOrNull(SemanticsActions.OnLongClick)?.action
        assertNotNull("Node $config has OnLongClick", action)
        action!!.invoke()
    }

    private fun SemanticsNode.tag(): String? = config.getOrNull(SemanticsProperties.TestTag)

    private fun pump(view: ComposeView) {
        repeat(10) { frame(view) }
    }

    private fun eventuallyTrue(what: String = "condition not reached", condition: () -> Boolean) {
        repeat(200) {
            if (condition()) return
            frame(mounted!!.view)
        }
        assertTrue(what, condition())
    }

    private fun frame(view: ComposeView) {
        Snapshot.sendApplyNotifications()
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofMillis(16))
        main.idle()
        relayout(view)
    }

    private fun relayout(view: ComposeView) {
        if (view.width <= 0 || view.height <= 0) return
        val widthSpec = View.MeasureSpec.makeMeasureSpec(view.width, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(view.height, View.MeasureSpec.EXACTLY)
        view.forceLayout()
        view.measure(widthSpec, heightSpec)
        view.layout(view.left, view.top, view.right, view.bottom)
        val child = view.getChildAt(0) ?: return
        child.forceLayout()
        child.measure(widthSpec, heightSpec)
        child.layout(0, 0, view.width, view.height)
    }

    private fun nodes(view: ComposeView): List<SemanticsNode> {
        val roots = mutableListOf<RootForTest>()
        collectRoots(view, roots)
        collectWindowRoots(roots)
        return roots.distinct().flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false) }
    }

    private fun collectRoots(view: View, roots: MutableList<RootForTest>) {
        if (view is RootForTest) roots += view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) collectRoots(view.getChildAt(index), roots)
        }
    }

    private fun collectWindowRoots(roots: MutableList<RootForTest>) {
        val global = runCatching {
            val cls = Class.forName("android.view.WindowManagerGlobal")
            val instance = cls.getMethod("getInstance").invoke(null)
            val field = cls.getDeclaredField("mViews").apply { isAccessible = true }
            field.get(instance) as List<*>
        }.getOrNull() ?: return
        for (item in global) {
            val view = item as? View ?: continue
            if (view.width > 0 && view.height > 0) collectRoots(view, roots)
        }
    }

    private fun node(view: ComposeView, tag: String): SemanticsNode? =
        nodes(view).firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == tag }

    private fun texts(view: ComposeView): List<String> =
        nodes(view).flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
}
