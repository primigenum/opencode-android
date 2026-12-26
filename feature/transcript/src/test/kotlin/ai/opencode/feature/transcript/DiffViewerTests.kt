package ai.opencode.feature.transcript

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.core.ui.OpenCodeAppTheme
import ai.opencode.feature.media.DiffDocument
import ai.opencode.feature.media.DiffViewerView
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-mdpi")
class DiffViewerTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun viewerShowsCounterModesSearchAndEmitsQuote() {
        val document = DiffDocument.parse("@@ -1,2 +1,2 @@\n ctx\n-old\n+new\n")
        val quoted = mutableListOf<String>()
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val view = ComposeView(controller.get())
        controller.get().setContentView(view)
        try {
            view.setContent {
                OpenCodeAppTheme {
                    DiffViewerView(
                        path = "src/A.kt",
                        document = document,
                        quoteLabel = "Quote",
                        onQuote = { quoted += it },
                    )
                }
            }
            pump()
            assertTrue("+1 counter shown", texts(view).contains("+1"))
            assertTrue("-1 counter shown", texts(view).contains("-1"))
            assertEquals("unified shows one context line", 1, texts(view).count { it == "ctx" })

            node(view, "diff-mode-split").click()
            pump()
            assertTrue("split shows the context on both sides", texts(view).count { it == "ctx" } >= 2)

            node(view, "diff-mode-unified").click()
            pump()
            node(view, "diff-row-3").click()
            pump()
            node(view, "diff-quote").click()
            pump()
            assertEquals(listOf("src/A.kt:2\n+new"), quoted)

            node(view, "diff-search-toggle").click()
            pump()
            node(view, "diff-search-field").setText("zzz")
            pump()
            assertTrue("no matches state shown", texts(view).contains("No matches"))
            node(view, "diff-search-field").setText("new")
            pump()
            assertTrue("match counter shown", texts(view).contains("1/1"))
        } finally {
            view.disposeComposition()
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun emptyAndBinaryStatesRenderWithoutCrashing() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val view = ComposeView(controller.get())
        controller.get().setContentView(view)
        try {
            view.setContent {
                OpenCodeAppTheme {
                    DiffViewerView(
                        path = "a.bin",
                        document = DiffDocument.parse("Binary files a/a.bin and b/a.bin differ\n"),
                        quoteLabel = "Quote",
                        onQuote = {},
                    )
                }
            }
            pump()
            assertTrue("binary notice shown", texts(view).any { it.contains("Binary files") })

            view.setContent {
                OpenCodeAppTheme {
                    DiffViewerView(path = "a.txt", document = DiffDocument.parse(""), quoteLabel = "Quote", onQuote = {})
                }
            }
            pump()
            assertTrue("empty state shown", texts(view).contains("No changes"))
        } finally {
            view.disposeComposition()
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun pump() {
        val main = shadowOf(Looper.getMainLooper())
        repeat(6) {
            main.idleFor(Duration.ofMillis(16))
            main.idle()
        }
    }

    private fun nodes(view: ComposeView): List<SemanticsNode> {
        val root = view.getChildAt(0) as? RootForTest
        assertNotNull("Compose root is attached", root)
        return root!!.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
    }

    private fun node(view: ComposeView, tag: String): SemanticsNode =
        nodes(view).firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == tag }
            ?: error("No semantics node tagged $tag among ${nodes(view).mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }}")

    private fun texts(view: ComposeView): List<String> =
        nodes(view).flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }

    private fun SemanticsNode.click() {
        val action = config.getOrNull(SemanticsActions.OnClick)?.action
        assertNotNull("Node $config has OnClick", action)
        action!!.invoke()
    }

    private fun SemanticsNode.setText(value: String) {
        val action = config.getOrNull(SemanticsActions.SetText)?.action
        assertNotNull("Node $config has SetText", action)
        action!!.invoke(AnnotatedString(value))
    }
}
