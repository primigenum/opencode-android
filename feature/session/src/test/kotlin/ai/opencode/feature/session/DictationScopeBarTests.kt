package ai.opencode.feature.session

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.core.ui.OpenCodeAppTheme
import ai.opencode.feature.composer.DictationDrag
import ai.opencode.feature.composer.DictationFeature
import ai.opencode.feature.composer.MicPressCallbacks
import ai.opencode.feature.composer.micPressGesture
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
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
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun shortTranscriptKeepsTheBarCompactAndLongUsesFiveTitleLines() {
        var transcript by mutableStateOf("Hola")
        val (activity, view) = mount {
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
        val linePx = 24f * activity.resources.configuration.fontScale * activity.resources.displayMetrics.density
        val shortScroll = scrollNode(view)
        assertTrue(
            "short line fits the bar's 48 dp minimum height: ${shortScroll.boundsInRoot.height}",
            shortScroll.boundsInRoot.height < 48f,
        )
        assertTrue("short transcript has nothing to scroll", shortScroll.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() == 0f)

        transcript = LONG_TRANSCRIPT
        pump(view)
        val longScroll = scrollNode(view)
        val expected = 5f * linePx
        assertTrue(
            "viewport holds five title3 lines: ${longScroll.boundsInRoot.height} vs $expected",
            abs(longScroll.boundsInRoot.height - expected) < 2f,
        )
        assertTrue("long transcript scrolls", longScroll.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() > 0f)
    }

    @Test fun longTranscriptFollowsTheEndUntilTheReaderScrollsAwayThenResumesAtTheEnd() {
        var transcript by mutableStateOf(LONG_TRANSCRIPT)
        val (activity, view) = mount {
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
        // Opens at the latest words.
        val first = scrollNode(view)
        val firstMax = first.config[SemanticsProperties.VerticalScrollAxisRange].maxValue()
        assertTrue("transcript overflows the five-line viewport", firstMax > 0f)
        assertNear("opens at the end", firstMax, first.scrollValue())
        val bounds = first.boundsInRoot

        // New words while at the end: the viewport follows with no animation.
        transcript = LONG_TRANSCRIPT + " " + MORE_TRANSCRIPT
        pump(view)
        val grown = scrollNode(view)
        val grownMax = grown.config[SemanticsProperties.VerticalScrollAxisRange].maxValue()
        assertTrue("appended words grow the scroll range", grownMax > firstMax)
        assertNear("auto-followed the end", grownMax, grown.scrollValue())

        // The reader drags down to read earlier words: the bar must keep that place.
        drag(view, Offset(bounds.center.x, bounds.top + 10f), Offset(bounds.center.x, bounds.top + 100f))
        val scrolledBack = scrollNode(view)
        assertTrue(
            "dragging down reveals earlier text: ${scrolledBack.scrollValue()} vs $grownMax",
            scrolledBack.scrollValue() < grownMax,
        )
        val held = scrolledBack.scrollValue()
        transcript = LONG_TRANSCRIPT + " " + MORE_TRANSCRIPT + " " + MORE_TRANSCRIPT
        pump(view)
        val afterMore = scrollNode(view)
        assertTrue(
            "new words grow the range without stealing the reader's place",
            afterMore.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() > grownMax,
        )
        assertNear("kept the reader's place", held, afterMore.scrollValue())

        // Returning to the end resumes the follow.
        repeat(3) {
            if (afterMore.scrollValue() < afterMore.config[SemanticsProperties.VerticalScrollAxisRange].maxValue()) {
                val scroll = scrollNode(view)
                val rect = scroll.boundsInRoot
                drag(view, Offset(rect.center.x, rect.bottom - 10f), Offset(rect.center.x, rect.top + 10f))
            }
        }
        val atEnd = scrollNode(view)
        val resumedMax = atEnd.config[SemanticsProperties.VerticalScrollAxisRange].maxValue()
        assertNear("dragging up returns to the end", resumedMax, atEnd.scrollValue())
        val maxAfterResume = resumedMax
        transcript = LONG_TRANSCRIPT + " " + MORE_TRANSCRIPT + " " + MORE_TRANSCRIPT + " " + MORE_TRANSCRIPT
        pump(view)
        val followed = scrollNode(view)
        val followedMax = followed.config[SemanticsProperties.VerticalScrollAxisRange].maxValue()
        assertTrue("new words grow the range again", followedMax > maxAfterResume)
        assertNear("follow resumed once back at the end", followedMax, followed.scrollValue())
    }

    @Test fun lockedTranscriptTakesDragsAndTapsBeforeTheComposerBelow() {
        var transcript by mutableStateOf(LONG_TRANSCRIPT)
        var composerTaps = 0
        val (activity, view) = mount {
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
        val scroll = scrollNode(view)
        val bounds = scroll.boundsInRoot
        val before = scroll.scrollValue()
        val max = scroll.config[SemanticsProperties.VerticalScrollAxisRange].maxValue()
        assertTrue(max > 0f)
        assertNear("starts at the end", max, before)

        drag(view, Offset(bounds.center.x, bounds.top + 10f), Offset(bounds.center.x, bounds.top + 100f))
        val after = scrollNode(view).scrollValue()
        assertTrue("a locked bar still scrolls on a vertical drag: $after vs $before", after < before)

        tap(view, bounds.center.x, bounds.center.y)
        pump(view)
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
        val (activity, view) = mount {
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
        pump(view)
        val scroll = scrollNode(view)
        val bounds = scroll.boundsInRoot
        val before = scroll.scrollValue()
        val max = scroll.config[SemanticsProperties.VerticalScrollAxisRange].maxValue()
        assertTrue(max > 0f)
        assertNear("starts at the end", max, before)

        val mic = Offset(24f, 24f)
        val downTime = SystemClock.uptimeMillis()
        send(view, pointerEvent(MotionEvent.ACTION_DOWN, downTime, downTime, 0 to mic))
        pump(view)
        pump(view)
        assertTrue("the hold announced its press: $events", events.contains("began"))
        val second = Offset(bounds.center.x, bounds.top + 10f)
        send(view, pointerEvent(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), downTime, downTime + 60, 0 to mic, 1 to second))
        pump(view)
        var time = downTime + 60
        for (step in 1..8) {
            time += 16
            val y = second.y + step * 12f
            send(view, pointerEvent(MotionEvent.ACTION_MOVE, downTime, time, 0 to mic, 1 to Offset(second.x, y)))
            pump(view)
        }
        val after = scrollNode(view).scrollValue()
        assertTrue("the second finger scrolled the transcript during the hold: $after vs $before", after < before)
        assertTrue("the hold was not interrupted", !events.contains("interrupted"))
        assertEquals("the hold is still pressing", listOf("began"), events)

        // Lift the mic's finger while the scrolling finger is still down: its release is a send, not an interruption.
        time += 320
        send(view, pointerEvent(MotionEvent.ACTION_POINTER_UP, downTime, time, 0 to mic, 1 to Offset(second.x, second.y + 96f)))
        pump(view)
        assertTrue("the hold ends as a release: $events", events.contains("released"))
        assertTrue("the release is not an interruption: $events", !events.contains("interrupted"))
        time += 16
        send(view, pointerEvent(MotionEvent.ACTION_UP, downTime, time, 1 to Offset(second.x, second.y + 96f)))
        pump(view)
    }

    private fun pose(locked: Boolean, holding: Boolean = false): DictationBarPose = DictationBarPose(
        hold = DictationFeature.Hold.Pose(isLocked = locked),
        phase = DictationFeature.Phase.Recording,
        drag = DictationDrag(),
        reducedMotion = true,
        visuals = DictationHoldVisuals(showsGuides = holding),
    )

    private fun mount(content: @androidx.compose.runtime.Composable BoxScope.() -> Unit): Pair<ComponentActivity, ComposeView> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val view = ComposeView(activity)
        activity.setContentView(view)
        view.setContent { OpenCodeAppTheme { Box(Modifier.fillMaxSize(), content = content) } }
        mounted += controller to view
        pump(view)
        return activity to view
    }

    /** Lets compositions, pointer coroutines and frames run, then measures and lays out again. */
    private fun pump(view: ComposeView? = null) {
        val main = shadowOf(Looper.getMainLooper())
        repeat(10) {
            main.idleFor(Duration.ofMillis(16))
            main.idle()
            relayout(view)
        }
        main.idle()
        relayout(view)
    }

    private fun relayout(view: ComposeView?) {
        if (view == null || view.width <= 0 || view.height <= 0) return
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

    private fun findRoot(view: ComposeView): RootForTest? {
        val child = view.getChildAt(0) as? RootForTest
        assertNotNull("Compose root is attached", child)
        return child
    }

    private fun scrollNode(view: ComposeView): androidx.compose.ui.semantics.SemanticsNode =
        findRoot(view)!!.semanticsOwner
            .getAllSemanticsNodes(mergingEnabled = false)
            .first { SemanticsProperties.VerticalScrollAxisRange in it.config }

    private fun androidx.compose.ui.semantics.SemanticsNode.scrollValue(): Float =
        config[SemanticsProperties.VerticalScrollAxisRange].value()

    private fun assertNear(message: String, expected: Float, actual: Float) {
        assertTrue("$message: expected $expected but was $actual", abs(expected - actual) < 1f)
    }

    private fun drag(view: ComposeView, from: Offset, to: Offset) {
        val down = SystemClock.uptimeMillis()
        var time = down
        view.dispatchTouchEvent(MotionEvent.obtain(down, time, MotionEvent.ACTION_DOWN, from.x, from.y, 0))
        pump(view)
        for (step in 1..10) {
            time += 16
            val f = step / 10f
            view.dispatchTouchEvent(MotionEvent.obtain(down, time, MotionEvent.ACTION_MOVE, from.x + (to.x - from.x) * f, from.y + (to.y - from.y) * f, 0))
            pump(view)
        }
        repeat(8) {
            time += 16
            view.dispatchTouchEvent(MotionEvent.obtain(down, time, MotionEvent.ACTION_MOVE, to.x, to.y, 0))
            pump(view)
        }
        time += 16
        view.dispatchTouchEvent(MotionEvent.obtain(down, time, MotionEvent.ACTION_UP, to.x, to.y, 0))
        pump(view)
    }

    private fun tap(view: ComposeView, x: Float, y: Float) {
        val down = SystemClock.uptimeMillis()
        var time = down
        view.dispatchTouchEvent(MotionEvent.obtain(down, time, MotionEvent.ACTION_DOWN, x, y, 0))
        pump(view)
        time += 60
        view.dispatchTouchEvent(MotionEvent.obtain(down, time, MotionEvent.ACTION_UP, x, y, 0))
        pump(view)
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
        private const val LONG_TRANSCRIPT =
            "El dictado en vivo escribe cada palabra mientras hablo y la barra muestra las últimas líneas del texto " +
                "con una tipografía más grande y fácil de leer sin perder de vista los controles del micrófono. " +
                "Cuando el texto crece más que la ventana, puedo deslizarlo hacia arriba para releer lo anterior " +
                "y volver al final cuando quiero seguir viendo las palabras nuevas que llegan del reconocimiento."
        private const val MORE_TRANSCRIPT =
            "Esta frase añade más palabras al final para empujar la ventana hacia abajo."
    }
}
