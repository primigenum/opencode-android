package ai.opencode.feature.transcript.rows

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.core.ui.OpenCodeAppTheme
import ai.opencode.feature.transcript.LocalTranscriptRowContext
import ai.opencode.feature.transcript.RowProps
import ai.opencode.feature.transcript.TranscriptAction
import ai.opencode.feature.transcript.TranscriptDisclosureState
import ai.opencode.feature.transcript.TranscriptEntry
import ai.opencode.feature.transcript.TranscriptRowContext
import ai.opencode.server.model.OpenCodeImageAttachment
import ai.opencode.server.model.OpenCodeJSONValue
import ai.opencode.server.model.OpenCodeToolCall
import ai.opencode.server.model.OpenCodeTranscriptItem
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import android.view.View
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
import java.io.ByteArrayOutputStream
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
@Config(sdk = [35], qualifiers = "w411dp-h891dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ToolImageStripTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun toolImagesShowAsATightStripOutsideTheGroup() {
        val images = listOf(attachment("img-1"), attachment("img-2"))
        val mounted = mount(toolGroup(images = images))
        try {
            val strip = node(mounted.view, stripTag)
            assertNotNull("the strip is shown", strip)
            val tiles = tileNodes(mounted.view)
            assertEquals("one tile per tool image", images.size, tiles.size)
            val density = mounted.view.resources.displayMetrics.density
            for (tile in tiles) {
                val bounds = tile.boundsInRoot
                assertNear("tile width", 88f, bounds.width / density)
                assertNear("tile height", 88f, bounds.height / density)
                assertTrue("a tile never spans the column", bounds.width / density < mounted.view.width / density * 0.5f)
            }
            assertTrue("the tiles share one row", tiles.maxOf { it.boundsInRoot.top } - tiles.minOf { it.boundsInRoot.top } <= density)
            assertTrue("the strip is one tile tall", strip!!.boundsInRoot.height / density <= 88f + 1f)
            assertNull("a collapsed group has no band", bandNode(mounted.view))
            val header = headerNode(mounted.view)
            assertNotNull("the group header is visible", header)
            assertTrue("the strip sits below the header", strip.boundsInRoot.top >= header!!.boundsInRoot.bottom - 0.5f)
        } finally {
            mounted.dispose()
        }
    }

    @Test
    fun aGroupWithoutImagesHasNoStrip() {
        val mounted = mount(toolGroup(images = emptyList()))
        try {
            assertNull("no strip without images", node(mounted.view, stripTag))
            assertTrue("no tile without images", tileNodes(mounted.view).isEmpty())
            assertNotNull("the header still shows", headerNode(mounted.view))
        } finally {
            mounted.dispose()
        }
    }

    @Test
    fun expandingKeepsTheStripOutsideTheBandAndUnchanged() {
        val images = listOf(attachment("img-1"), attachment("img-2"))
        val disclosure = TranscriptDisclosureState()
        val mounted = mount(toolGroup(images = images), disclosure)
        try {
            val collapsedStrip = node(mounted.view, stripTag)
            assertNotNull("the strip shows while collapsed", collapsedStrip)
            val collapsedSize = collapsedStrip!!.boundsInRoot
            assertNull("no band while collapsed", bandNode(mounted.view))

            headerNode(mounted.view)!!.click()
            pumpUntil(mounted.view) { bandNode(mounted.view) != null && texts(mounted.view).contains("Read") }

            val band = bandNode(mounted.view)
            assertNotNull("the band opens with the group", band)
            val row = nodes(mounted.view).first { node -> node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Read" } == true }
            val strip = node(mounted.view, stripTag)
            assertNotNull("the strip stays visible when expanded", strip)
            assertFalse("the strip is not inside the band", isDescendant(strip!!, band!!))
            assertNear("strip height does not change", collapsedSize.height, strip.boundsInRoot.height)
            assertNear("strip width does not change", collapsedSize.width, strip.boundsInRoot.width)
            assertTrue("rows come before the strip", row.boundsInRoot.bottom <= strip.boundsInRoot.top + 0.5f)
            assertTrue("the strip stays below the band", band.boundsInRoot.bottom <= strip.boundsInRoot.top + 0.5f)

            headerNode(mounted.view)!!.click()
            pumpUntil(mounted.view) { bandNode(mounted.view) == null }
            assertNull("the band closes with the group", bandNode(mounted.view))
            val collapsedAgain = node(mounted.view, stripTag)
            assertNotNull("the strip stays visible while collapsed", collapsedAgain)
            assertNear("collapsed strip size is unchanged", collapsedSize.height, collapsedAgain!!.boundsInRoot.height)
            assertFalse("the collapsed strip is not a band descendant", isDescendant(collapsedAgain, band))
        } finally {
            mounted.dispose()
        }
    }

    @Test
    fun tappingATilePreviewsTheGroupAtThatImage() {
        val images = listOf(attachment("img-1"), attachment("img-2"), attachment("img-3"))
        val mounted = mount(toolGroup(images = images))
        try {
            val tile = tileNodes(mounted.view).first { node ->
                node.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it == "Open tool image 2 of 3" } == true
            }
            tile.click()
            pump(mounted.view)
            val preview = mounted.actions.filterIsInstance<TranscriptAction.PreviewImage>().single()
            assertEquals("img-2", preview.preview.id)
            assertEquals("the gallery carries every image in order", listOf("img-1", "img-2", "img-3"), preview.preview.pages.map { it.id })
        } finally {
            mounted.dispose()
        }
    }

    @Test
    fun manyImagesStayInOneScrollableRow() {
        val images = (1..8).map { attachment("img-$it") }
        val mounted = mount(toolGroup(images = images))
        try {
            val tiles = tileNodes(mounted.view)
            assertEquals("every image has a tile", images.size, tiles.size)
            val density = mounted.view.resources.displayMetrics.density
            val strip = node(mounted.view, stripTag)!!
            val visible = tiles.filter { it.boundsInRoot.width > 0f }
            assertTrue("the first tiles are on screen", visible.size >= 3)
            val tops = visible.map { it.boundsInRoot.top }
            assertTrue("tiles stay in a single row", tops.maxOrNull()!! - tops.minOrNull()!! <= density)
            assertTrue("the strip is one tile tall", strip.boundsInRoot.height / density <= 88f + 1f)
            val scroll = strip.config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange)
            assertNotNull("the strip scrolls horizontally", scroll)
            assertTrue("more images than fit make it scroll", scroll!!.maxValue() > 0f)
            val whole = visible.filter { tile -> tile.boundsInRoot.width / density >= 88f - 1f }
            assertTrue("at least three whole tiles fit at phone width", whole.size >= 3)
            for (tile in whole) assertNear("tile width", 88f, tile.boundsInRoot.width / density)
        } finally {
            mounted.dispose()
        }
    }

    private class Mounted(
        val controller: ActivityController<ComponentActivity>,
        val view: ComposeView,
        val actions: List<TranscriptAction>,
    ) {
        fun dispose() {
            view.disposeComposition()
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun mount(entry: TranscriptEntry, disclosure: TranscriptDisclosureState = TranscriptDisclosureState()): Mounted {
        val actions = mutableListOf<TranscriptAction>()
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val view = ComposeView(controller.get())
        controller.get().setContentView(view)
        view.setContent {
            OpenCodeAppTheme {
                CompositionLocalProvider(
                    LocalTranscriptRowContext provides TranscriptRowContext(
                        server = null,
                        sessionID = null,
                        directory = null,
                        disclosure = disclosure,
                        send = { actions += it },
                    ),
                ) {
                    TranscriptEntryView(entry, rowID = "row-1", props = RowProps())
                }
            }
        }
        pump(view)
        return Mounted(controller, view, actions)
    }

    private fun toolGroup(images: List<OpenCodeImageAttachment>): TranscriptEntry.ToolGroup {
        val call = OpenCodeToolCall(
            callID = "call-1",
            name = "read",
            status = OpenCodeToolCall.Status.Completed,
            input = OpenCodeJSONValue.Object(mapOf("path" to OpenCodeJSONValue.Str("/tmp/shot.png"))),
            output = emptyList(),
            metadata = emptyMap(),
            images = images,
        )
        return TranscriptEntry.ToolGroup("group-1", listOf(OpenCodeTranscriptItem.Tool("tool-1", call)))
    }

    private fun attachment(id: String): OpenCodeImageAttachment {
        val bitmap = Bitmap.createBitmap(12, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        val data = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        return OpenCodeImageAttachment(id = id, data = data, name = "$id.png")
    }

    private fun pump(view: ComposeView) {
        repeat(10) { frame(view) }
    }

    private fun pumpUntil(view: ComposeView, condition: () -> Boolean) {
        repeat(200) {
            if (condition()) return
            frame(view)
        }
        assertTrue("condition not reached", condition())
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
        val root = view.getChildAt(0) as? RootForTest
        assertNotNull("Compose root is attached", root)
        return root!!.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
    }

    private fun node(view: ComposeView, tag: String): SemanticsNode? =
        nodes(view).firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == tag }

    private fun bandNode(view: ComposeView): SemanticsNode? = node(view, bandTag)

    private fun headerNode(view: ComposeView): SemanticsNode? = nodes(view).firstOrNull { node ->
        node.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it == "Used 1 tool" } == true
    }

    private fun tileNodes(view: ComposeView): List<SemanticsNode> = nodes(view).filter { node ->
        node.config.getOrNull(SemanticsProperties.ContentDescription)?.any { TILE_DESCRIPTION.matches(it) } == true
    }

    private fun texts(view: ComposeView): List<String> =
        nodes(view).flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }

    private fun isDescendant(node: SemanticsNode, possibleAncestor: SemanticsNode): Boolean {
        var parent = node.parent
        while (parent != null) {
            if (parent.id == possibleAncestor.id) return true
            parent = parent.parent
        }
        return false
    }

    private fun assertNear(message: String, expected: Float, actual: Float) {
        assertTrue("$message: expected $expected but was $actual", kotlin.math.abs(expected - actual) <= 1f)
    }

    private fun SemanticsNode.click() {
        val action = config.getOrNull(SemanticsActions.OnClick)?.action
        assertNotNull("Node $config has OnClick", action)
        action!!.invoke()
    }

    private companion object {
        const val stripTag = "tool-image-strip"
        const val bandTag = "tool-group-band"
        val TILE_DESCRIPTION = Regex("""Open tool image \d+ of \d+""")
    }
}
