package ai.opencode.feature.session

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.core.ui.OpenCodeAppTheme
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.feature.composer.DictationDrag
import ai.opencode.feature.composer.DictationFeature
import ai.opencode.feature.composer.MicPressCallbacks
import ai.opencode.feature.composer.micPressGesture
import ai.opencode.feature.voice.LocalDotScopeCovered
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import java.time.Duration
import kotlin.math.abs
import org.junit.After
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
@Config(sdk = [35], qualifiers = "w411dp-h891dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DictationScopeBarTests {
    @get:Rule val isolation = TestIsolationRule()

    private val mounted = mutableListOf<Pair<ActivityController<ComponentActivity>, ComposeView>>()

    @After fun tearDown() {
        for ((controller, view) in mounted) {
            view.disposeComposition()
            controller.pause().stop().destroy()
        }
        mounted.clear()
        // Robolectric clears the main looper's queue between tests. A dispatch left pending here
        // (a handler post or a Choreographer frame) would leave Compose's process-wide
        // AndroidUiDispatcher.Main stranded with its "scheduled" flag set, stalling every later
        // test in this sandbox; advance a few frames so the teardown work is actually drained.
        val main = shadowOf(Looper.getMainLooper())
        repeat(4) {
            main.idleFor(Duration.ofMillis(16))
            main.idle()
        }
    }

    @Test fun shortTranscriptKeepsTheBarCompactAndLongUsesFiveTitleLines() {
        var transcript by mutableStateOf("Hola")
        var oneLineHeight by mutableFloatStateOf(0f)
        var twoLineHeight by mutableFloatStateOf(0f)
        val view = mount {
            Text(
                "A",
                style = OpenCodeTextStyles.title3,
                onTextLayout = { oneLineHeight = it.size.height.toFloat() },
                modifier = Modifier.alpha(0f),
            )
            Text(
                "A\nB",
                style = OpenCodeTextStyles.title3,
                onTextLayout = { twoLineHeight = it.size.height.toFloat() },
                modifier = Modifier.alpha(0f),
            )
            DictationScopeBar(
                pose = pose(locked = true),
                isRunning = false,
                micCenter = null,
                transcript = transcript,
                onStop = {},
                onSend = {},
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
            )
        }
        await(
            view,
            {
                "layouts are measured: short=${scrollNode(view).boundsInRoot.height} " +
                    "one=$oneLineHeight two=$twoLineHeight"
            },
        ) { scrollNode(view).boundsInRoot.height > 0f && oneLineHeight > 0f && twoLineHeight > oneLineHeight }
        val lineHeight = twoLineHeight - oneLineHeight
        assertTrue("title3 line height is measured: $lineHeight", lineHeight > 0f)
        val shortScroll = scrollNode(view)
        val shortHeight = shortScroll.boundsInRoot.height
        val minBar = 48f * view.resources.displayMetrics.density
        assertTrue("short line fits the bar's 48 dp minimum height: $shortHeight", shortHeight < minBar)
        assertTrue("short transcript has nothing to scroll", shortScroll.rangeMax() == 0f)

        transcript = LONG_TRANSCRIPT
        await(
            view,
            { "long transcript is laid out: height=${scrollNode(view).boundsInRoot.height} max=${scrollNode(view).rangeMax()}" },
        ) {
            scrollNode(view).let { it.rangeMax() > 0f && it.boundsInRoot.height > shortHeight }
        }
        val longScroll = scrollNode(view)
        val longHeight = longScroll.boundsInRoot.height
        val expected = 5f * lineHeight
        assertTrue(
            "viewport holds five title3 lines: $longHeight vs $expected (line $lineHeight)",
            abs(longHeight - expected) < 2f,
        )
        assertTrue("long transcript scrolls", longScroll.rangeMax() > 0f)
    }

    @Test fun longTranscriptFollowsTheEndUntilTheReaderScrollsAwayThenResumesAtTheEnd() {
        var transcript by mutableStateOf(LONG_TRANSCRIPT)
        val view = mount {
            DictationScopeBar(
                pose = pose(locked = true),
                isRunning = false,
                micCenter = null,
                transcript = transcript,
                onStop = {},
                onSend = {},
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
            )
        }
        await(
            view,
            { "long transcript opens at the end: max=${scrollNode(view).rangeMax()} value=${scrollNode(view).scrollValue()}" },
        ) { scrollNode(view).let { it.rangeMax() > 0f && atEnd(it) } }
        val first = scrollNode(view)
        val firstMax = first.rangeMax()
        assertTrue("transcript overflows the five-line viewport", firstMax > 0f)
        assertNear("opens at the end", firstMax, first.scrollValue())

        // New words while at the end: the viewport follows with no animation.
        transcript = LONG_TRANSCRIPT + " " + MORE_TRANSCRIPT
        await(
            view,
            { "appended words follow the end: max=${scrollNode(view).rangeMax()} value=${scrollNode(view).scrollValue()}" },
        ) { scrollNode(view).let { it.rangeMax() > firstMax && atEnd(it) } }
        val grown = scrollNode(view)
        val grownMax = grown.rangeMax()
        assertTrue("appended words grow the scroll range", grownMax > firstMax)
        assertNear("auto-followed the end", grownMax, grown.scrollValue())

        // The reader scrolls up to read earlier words: the bar must keep that place.
        val held = grownMax * 0.25f
        scrollBy(view, held - grown.scrollValue())
        await(
            view,
            { "the reader scrolled up: expected $held but was ${scrollNode(view).scrollValue()} (max $grownMax)" },
        ) { scrollNode(view).let { it.scrollValue() < grownMax && abs(it.scrollValue() - held) < 1f } }
        val scrolledBack = scrollNode(view)
        val kept = scrolledBack.scrollValue()
        assertTrue("scrolling up reveals earlier text: $kept vs $grownMax", kept < grownMax)
        transcript = LONG_TRANSCRIPT + " " + MORE_TRANSCRIPT + " " + MORE_TRANSCRIPT
        await(
            view,
            { "new words grow the range: max=${scrollNode(view).rangeMax()} vs $grownMax" },
        ) { scrollNode(view).rangeMax() > grownMax }
        repeat(2) { frame(view) }
        val afterMore = scrollNode(view)
        assertTrue("new words grow the range without stealing the reader's place", afterMore.rangeMax() > grownMax)
        assertNear("kept the reader's place", kept, afterMore.scrollValue())

        // Returning to the end resumes the follow.
        scrollBy(view, afterMore.rangeMax() - afterMore.scrollValue())
        await(
            view,
            { "returning to the end resumes at the end: max=${scrollNode(view).rangeMax()} value=${scrollNode(view).scrollValue()}" },
        ) { atEnd(scrollNode(view)) }
        val resumed = scrollNode(view)
        val resumedMax = resumed.rangeMax()
        assertNear("returning to the end resumes the follow", resumedMax, resumed.scrollValue())
        transcript = LONG_TRANSCRIPT + " " + MORE_TRANSCRIPT + " " + MORE_TRANSCRIPT + " " + MORE_TRANSCRIPT
        await(
            view,
            { "new words follow the resumed end: max=${scrollNode(view).rangeMax()} value=${scrollNode(view).scrollValue()}" },
        ) { scrollNode(view).let { it.rangeMax() > resumedMax && atEnd(it) } }
        val followed = scrollNode(view)
        val followedMax = followed.rangeMax()
        assertTrue("new words grow the range again", followedMax > resumedMax)
        assertNear("follow resumed once back at the end", followedMax, followed.scrollValue())
    }

    @Test fun lockedTranscriptTakesDragsAndTapsBeforeTheComposerBelow() {
        var transcript by mutableStateOf(LONG_TRANSCRIPT)
        var composerTaps = 0
        val view = mount {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.matchParentSize().clickable { composerTaps++ })
                DictationScopeBar(
                    pose = pose(locked = true),
                    isRunning = false,
                    micCenter = null,
                    transcript = transcript,
                    onStop = {},
                    onSend = {},
                    modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                )
            }
        }
        await(
            view,
            { "locked bar starts at the end: max=${scrollNode(view).rangeMax()} value=${scrollNode(view).scrollValue()}" },
        ) { scrollNode(view).let { it.rangeMax() > 0f && atEnd(it) } }
        val scroll = scrollNode(view)
        val bounds = scroll.boundsInRoot
        val before = scroll.scrollValue()
        val max = scroll.rangeMax()
        assertTrue(max > 0f)
        assertNear("starts at the end", max, before)

        drag(view, Offset(bounds.center.x, bounds.top + 10f), Offset(bounds.center.x, bounds.top + 100f))
        await(
            view,
            { "a locked bar still scrolls on a vertical drag: ${scrollNode(view).scrollValue()} vs $before" },
        ) { scrollNode(view).scrollValue() < before }
        val after = scrollNode(view).scrollValue()
        assertTrue("a locked bar still scrolls on a vertical drag: $after vs $before", after < before)

        tap(view, bounds.center.x, bounds.center.y)
        repeat(2) { frame(view) }
        assertEquals("a tap on the locked transcript never reaches the composer beneath", 0, composerTaps)
    }

    @Test fun secondFingerScrollsTheTranscriptWhileTheMicOwnsItsHold() {
        var transcript by mutableStateOf(LONG_TRANSCRIPT)
        val events = mutableListOf<String>()
        val callbacks = MicPressCallbacks(
            onBegan = { events += "began" },
            onDrag = {},
            onArmed = {},
            onReleased = { events += "released" },
            onLocked = { events += "locked" },
            onInterrupted = { events += "interrupted" },
        )
        val view = mount {
            Box(Modifier.fillMaxSize()) {
                Box(
                    Modifier
                        .align(Alignment.TopStart)
                        .size(48.dp)
                        .micPressGesture(isEnabled = true, callbacks = callbacks),
                )
                DictationScopeBar(
                    pose = pose(locked = false, holding = true),
                    isRunning = false,
                    micCenter = null,
                    transcript = transcript,
                    onStop = {},
                    onSend = {},
                    modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                )
            }
        }
        await(
            view,
            { "starts at the end: max=${scrollNode(view).rangeMax()} value=${scrollNode(view).scrollValue()}" },
        ) { scrollNode(view).let { it.rangeMax() > 0f && atEnd(it) } }
        val scroll = scrollNode(view)
        val bounds = scroll.boundsInRoot
        val before = scroll.scrollValue()
        val max = scroll.rangeMax()
        assertTrue(max > 0f)
        assertNear("starts at the end", max, before)

        val mic = Offset(24f, 24f)
        val downTime = SystemClock.uptimeMillis()
        send(view, pointerEvent(MotionEvent.ACTION_DOWN, downTime, downTime, 0 to mic))
        await(view, { "the hold announced its press: $events" }) { events.contains("began") }
        val second = Offset(bounds.center.x, bounds.top + 10f)
        send(view, pointerEvent(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), downTime, downTime + 60, 0 to mic, 1 to second))
        frame(view)
        var time = downTime + 60
        for (step in 1..8) {
            time += 16
            val y = second.y + step * 12f
            send(view, pointerEvent(MotionEvent.ACTION_MOVE, downTime, time, 0 to mic, 1 to Offset(second.x, y)))
            frame(view)
        }
        await(
            view,
            { "the second finger scrolled the transcript during the hold: ${scrollNode(view).scrollValue()} vs $before" },
        ) { scrollNode(view).scrollValue() < before }
        val after = scrollNode(view).scrollValue()
        assertTrue("the second finger scrolled the transcript during the hold: $after vs $before", after < before)
        assertTrue("the hold was not interrupted", !events.contains("interrupted"))
        assertEquals("the hold is still pressing", listOf("began"), events)

        // Lift the mic's finger while the scrolling finger is still down: its release is a send, not an interruption.
        time += 320
        send(view, pointerEvent(MotionEvent.ACTION_POINTER_UP, downTime, time, 0 to mic, 1 to Offset(second.x, second.y + 96f)))
        await(view, { "the hold ends as a release: $events" }) { events.contains("released") }
        assertTrue("the release is not an interruption: $events", !events.contains("interrupted"))
        time += 16
        send(view, pointerEvent(MotionEvent.ACTION_UP, downTime, time, 1 to Offset(second.x, second.y + 96f)))
        frame(view)
    }

    private fun pose(locked: Boolean, holding: Boolean = false): DictationBarPose = DictationBarPose(
        hold = DictationFeature.Hold.Pose(isLocked = locked),
        phase = DictationFeature.Phase.Recording,
        drag = DictationDrag(),
        reducedMotion = true,
        visuals = DictationHoldVisuals(showsGuides = holding),
    )

    private fun mount(content: @androidx.compose.runtime.Composable BoxScope.() -> Unit): ComposeView {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val view = ComposeView(activity)
        activity.setContentView(view)
        view.setContent {
            OpenCodeAppTheme {
                // The scope's dot-matrix canvas is decorative and runs an endless withFrameNanos loop
                // whose background render can post to Compose's process-wide AndroidUiDispatcher.Main
                // after the test teardown; covering it keeps the loop out of this layout test.
                CompositionLocalProvider(LocalDotScopeCovered provides true) {
                    Box(Modifier.fillMaxSize(), content = content)
                }
            }
        }
        mounted += controller to view
        await(view, { "the transcript scroll node is on screen" }) { scrollNodeOrNull(view) != null }
        return view
    }

    /** Advances one frame deterministically and lays the view out again. */
    private fun frame(view: ComposeView) {
        // Snapshot apply notifications are queued asynchronously; flushing them here keeps the
        // recomposition and its effects in the same deterministic frame before the looper advances.
        Snapshot.sendApplyNotifications()
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofMillis(16))
        main.idle()
        relayout(view)
    }

    private fun await(view: ComposeView, message: () -> String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + AWAIT_TIMEOUT_NANOS
        while (!condition()) {
            if (System.nanoTime() >= deadline) assertTrue(message(), condition())
            frame(view)
        }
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

    private fun scrollNodeOrNull(view: ComposeView): SemanticsNode? {
        val root = view.getChildAt(0) as? RootForTest ?: return null
        return root.semanticsOwner
            .getAllSemanticsNodes(mergingEnabled = false)
            .firstOrNull { SemanticsProperties.VerticalScrollAxisRange in it.config }
    }

    private fun scrollNode(view: ComposeView): SemanticsNode {
        val root = view.getChildAt(0) as? RootForTest
        assertNotNull("Compose root is attached", root)
        return root!!.semanticsOwner
            .getAllSemanticsNodes(mergingEnabled = false)
            .first { SemanticsProperties.VerticalScrollAxisRange in it.config }
    }

    private fun SemanticsNode.rangeMax(): Float =
        config[SemanticsProperties.VerticalScrollAxisRange].maxValue()

    private fun SemanticsNode.scrollValue(): Float =
        config[SemanticsProperties.VerticalScrollAxisRange].value()

    private fun atEnd(node: SemanticsNode): Boolean = abs(node.rangeMax() - node.scrollValue()) < 1f

    private fun scrollBy(view: ComposeView, delta: Float) {
        val action = scrollNode(view).config.getOrNull(SemanticsActions.ScrollBy)?.action
        assertNotNull("the transcript exposes a scroll action", action)
        assertTrue("the transcript accepted the scroll action", action!!.invoke(0f, delta))
    }

    private fun assertNear(message: String, expected: Float, actual: Float) {
        assertTrue("$message: expected $expected but was $actual", abs(expected - actual) < 1f)
    }

    private fun drag(view: ComposeView, from: Offset, to: Offset) {
        val down = SystemClock.uptimeMillis()
        var time = down
        view.dispatchTouchEvent(MotionEvent.obtain(down, time, MotionEvent.ACTION_DOWN, from.x, from.y, 0))
        frame(view)
        for (step in 1..10) {
            time += 16
            val f = step / 10f
            view.dispatchTouchEvent(MotionEvent.obtain(down, time, MotionEvent.ACTION_MOVE, from.x + (to.x - from.x) * f, from.y + (to.y - from.y) * f, 0))
            frame(view)
        }
        repeat(8) {
            time += 16
            view.dispatchTouchEvent(MotionEvent.obtain(down, time, MotionEvent.ACTION_MOVE, to.x, to.y, 0))
            frame(view)
        }
        time += 16
        view.dispatchTouchEvent(MotionEvent.obtain(down, time, MotionEvent.ACTION_UP, to.x, to.y, 0))
        frame(view)
    }

    private fun tap(view: ComposeView, x: Float, y: Float) {
        val down = SystemClock.uptimeMillis()
        var time = down
        view.dispatchTouchEvent(MotionEvent.obtain(down, time, MotionEvent.ACTION_DOWN, x, y, 0))
        frame(view)
        time += 60
        view.dispatchTouchEvent(MotionEvent.obtain(down, time, MotionEvent.ACTION_UP, x, y, 0))
        frame(view)
    }

    private fun pointerEvent(action: Int, downTime: Long, eventTime: Long, vararg pointers: Pair<Int, Offset>): MotionEvent {
        val props = Array(pointers.size) { index ->
            MotionEvent.PointerProperties().apply {
                id = pointers[index].first
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(pointers.size) { index ->
            MotionEvent.PointerCoords().apply {
                x = pointers[index].second.x
                y = pointers[index].second.y
                pressure = 1f
                size = 1f
            }
        }
        return MotionEvent.obtain(
            downTime, eventTime, action, pointers.size, props, coords,
            0, 0, 1f, 1f, 0, 0, 0, 0,
        )
    }

    private fun send(view: ComposeView, event: MotionEvent) {
        try {
            view.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    companion object {
        private const val AWAIT_TIMEOUT_NANOS = 10_000_000_000L
        private const val LONG_TRANSCRIPT =
            "El dictado en vivo escribe cada palabra mientras hablo y la barra muestra las últimas líneas del texto " +
                "con una tipografía más grande y fácil de leer sin perder de vista los controles del micrófono. " +
                "Cuando el texto crece más que la ventana, puedo deslizarlo hacia arriba para releer lo anterior " +
                "y volver al final cuando quiero seguir viendo las palabras nuevas que llegan del reconocimiento."
        private const val MORE_TRANSCRIPT =
            "Esta frase añade más palabras al final para empujar la ventana hacia abajo."
    }
}
