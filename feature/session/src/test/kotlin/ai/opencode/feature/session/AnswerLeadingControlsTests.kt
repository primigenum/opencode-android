package ai.opencode.feature.session

import ai.opencode.core.store.Reduced
import ai.opencode.core.store.Reducer
import ai.opencode.core.store.Store
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.core.ui.OpenCodeAppTheme
import ai.opencode.feature.composer.DictationFeature
import ai.opencode.feature.composer.RequestBar
import ai.opencode.feature.session.SessionFeature.Action
import ai.opencode.feature.session.SessionFeature.State
import ai.opencode.feature.voice.LocalDotScopeCovered
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeFormRequest
import ai.opencode.server.model.OpenCodeSession
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The recording's × in an answer's bar cancels dictation; the answer's mark never steals its tap. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-mdpi")
class AnswerLeadingControlsTests {
    @get:Rule val isolation = TestIsolationRule()

    private val session = OpenCodeSession(id = "ses_answer", serverTitle = "Answer", projectID = "proj", directory = "/tmp/answer", updatedAt = Instant.EPOCH)
    private val server = OpenCodeServer(url = "http://127.0.0.1:9", username = "opencode", password = "")
    private val json = Json { ignoreUnknownKeys = true }

    @Test fun tappingTheRecordingXInAnAnswerRequestCancelsDictation() {
        val form = json.decodeFromString(
            OpenCodeFormRequest.serializer(),
            """{"id":"frm_answer","sessionID":"ses_answer","title":"Questions","metadata":{"kind":"question"},"fields":[{"key":"q0","type":"string","title":"Send in Slack","description":"May I bring Slack forward?","options":[{"value":"Bring Slack forward","label":"Bring Slack forward"},{"value":"Draft it instead","label":"Draft it instead"}],"custom":true}]}""",
        )
        val state = State.session(server = server, session = session, cachedItems = emptyList())
            .withDraft("")
            .updateRequestDock { dock ->
                dock.copy(
                    formRequests = listOf(form),
                    formAnswers = dock.formAnswers + (form.id to form.defaultAnswers),
                )
            }
            .beginAnswering()
            .withDictationPhase(DictationFeature.Phase.Recording)
            .withDictationHold(DictationFeature.Hold(text = ""))
            .copy(readsOnView = false)
        assertTrue("the answer request shows the bar", state.requestBar is RequestBar.Answer)
        assertTrue("a recording is live", state.dictationHold != null)

        val actions = mutableListOf<Action>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val store = Store(state, Reducer<State, Action> { current, action ->
            actions += action
            Reduced(current)
        }, scope = scope)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val view = ComposeView(controller.get())
        controller.get().setContentView(view)
        try {
            view.setContent {
                OpenCodeAppTheme {
                    CompositionLocalProvider(LocalDotScopeCovered provides true) {
                        Box(Modifier.fillMaxSize()) { SessionComposer(store) }
                    }
                }
            }
            await(view, "the recording x is on screen") { recordingX(view)?.boundsInRoot?.width?.let { it > 0f } == true }
            repeat(40) { frame(view) }
            val bounds = recordingX(view)!!.boundsInRoot
            assertTrue("the recording x has a touch target: $bounds", bounds.width > 0f && bounds.height > 0f)
            tap(view, bounds.center.x, bounds.center.y)
            repeat(4) { frame(view) }
            assertTrue(
                "the tap on the recording x reaches the cancellation: $actions",
                actions.any { it == Action.micPressCancelled },
            )
        } finally {
            view.disposeComposition()
            controller.pause().stop().destroy()
            scope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun recordingX(view: ComposeView): SemanticsNode? {
        val root = view.getChildAt(0) as? RootForTest ?: return null
        return root.semanticsOwner
            .getAllSemanticsNodes(mergingEnabled = false)
            .firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == "attachment-menu-button" }
    }

    private fun tap(view: ComposeView, x: Float, y: Float) {
        val down = SystemClock.uptimeMillis()
        view.dispatchTouchEvent(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0))
        frame(view)
        view.dispatchTouchEvent(MotionEvent.obtain(down, down + 60, MotionEvent.ACTION_UP, x, y, 0))
        frame(view)
    }

    private fun frame(view: ComposeView) {
        Snapshot.sendApplyNotifications()
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofMillis(16))
        main.idle()
        relayout(view)
    }

    private fun await(view: ComposeView, message: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition()) {
            if (System.nanoTime() >= deadline) assertTrue(message, condition())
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
}
