package ai.opencode.feature.composer

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.core.ui.OpenCodeAppTheme
import ai.opencode.core.ui.OpenCodeTheme
import android.graphics.Typeface
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.toTextFieldBuffer
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.PlatformTextInputSession
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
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
import java.time.Duration

/**
 * IME spelling marks: extraction from the payload's `Spanned`, reconciliation across edits, the
 * combined output transformation, and a Robolectric mount of the real field with a captured
 * `PlatformTextInputMethodRequest` driving Compose's own `InputConnection`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposerImeSpansTests {
    @get:Rule val isolation = TestIsolationRule()

    private val danger = Color(0xFFFF4057)
    private val accent = Color(0xFF1565C0)

    private fun marked(
        text: String,
        underline: Boolean = true,
        color: Int = 0xFFFF4057.toInt(),
        start: Int = 0,
        end: Int = text.length,
    ): SpannableStringBuilder = SpannableStringBuilder(text).apply {
        setSpan(ForegroundColorSpan(color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (underline) setSpan(UnderlineSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    @Test fun extractsColorAndUnderlineAtBaseOffset() {
        val payload = marked("helo")
        assertEquals(listOf(ImeMark(2, 6, underline = true)), extractImeMarks(payload, baseOffset = 2, targetText = "abhelo"))
    }

    @Test fun extractsColoredMarksAndIgnoresUnderlineOnly() {
        val colorOnly = marked("hola", underline = false)
        assertEquals(listOf(ImeMark(0, 4, underline = false)), extractImeMarks(colorOnly, baseOffset = 0, targetText = "hola"))

        val underlineOnly = SpannableStringBuilder("hola").apply {
            setSpan(UnderlineSpan(), 1, 3, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        assertTrue(extractImeMarks(underlineOnly, baseOffset = 10, targetText = "0123456789hola").isEmpty())

        // An underline outside the coloured range decorates nothing.
        val mixed = SpannableStringBuilder("uno dos").apply {
            setSpan(UnderlineSpan(), 0, 3, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ForegroundColorSpan(0xFFFF4057.toInt()), 4, 7, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        assertEquals(listOf(ImeMark(4, 7, underline = false)), extractImeMarks(mixed, baseOffset = 0, targetText = "uno dos"))
    }

    @Test fun ignoresUnrecognizedSpansAndMismatchedText() {
        val styleOnly = SpannableStringBuilder("hola").apply {
            setSpan(StyleSpan(Typeface.BOLD), 0, 4, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        assertTrue(extractImeMarks(styleOnly, baseOffset = 0, targetText = "hola").isEmpty())
        assertTrue(extractImeMarks("hola", baseOffset = 0, targetText = "hola").isEmpty())
        // The payload's characters no longer match where its offsets land: drop the mark.
        assertTrue(extractImeMarks(marked("helo"), baseOffset = 2, targetText = "abxxxx").isEmpty())
        // Out of bounds in the target text.
        assertTrue(extractImeMarks(marked("helo"), baseOffset = 4, targetText = "hel").isEmpty())
    }

    @Test fun mergesOverlappingSpansIntoDisjointMarks() {
        val payload = SpannableStringBuilder("uno dos").apply {
            setSpan(ForegroundColorSpan(0xFFFF4057.toInt()), 0, 6, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(UnderlineSpan(), 0, 3, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        assertEquals(
            listOf(ImeMark(0, 3, underline = true), ImeMark(3, 6, underline = false)),
            extractImeMarks(payload, baseOffset = 0, targetText = "uno dos"),
        )
    }

    @Test fun reconcileShiftsMarksAfterInsertionAndKeepsMarksBeforeIt() {
        assertEquals(
            listOf(ImeMark(9, 14, underline = true)),
            reconcileImeMarks("hello world", listOf(ImeMark(6, 11, underline = true)), ">> hello world"),
        )
        assertEquals(
            listOf(ImeMark(6, 11, underline = false)),
            reconcileImeMarks("hello world", listOf(ImeMark(6, 11, underline = false)), "hello world!"),
        )
    }

    @Test fun reconcileDropsMarksTouchedByEdits() {
        val mark = listOf(ImeMark(6, 11, underline = false))
        assertTrue(reconcileImeMarks("hello world", mark, "hello woXrld").isEmpty())
        assertTrue(reconcileImeMarks("hello world", mark, "hello ").isEmpty())
        assertTrue(reconcileImeMarks("hello world", mark, "hello worl").isEmpty())
    }

    @Test fun reconcileShiftsAfterDeletionBeforeTheMark() {
        assertEquals(
            listOf(ImeMark(5, 10, underline = true)),
            reconcileImeMarks("hello world", listOf(ImeMark(6, 11, underline = true)), "helo world"),
        )
    }

    @Test fun reconcileClearsOnFullReplacement() {
        assertTrue(reconcileImeMarks("hello", listOf(ImeMark(0, 5, underline = true)), "xxxxx").isEmpty())
        val unchanged = listOf(ImeMark(0, 5, underline = true))
        assertEquals(unchanged, reconcileImeMarks("hello", unchanged, "hello"))
    }

    @Test fun payloadRangeFindsTheLandedRegionOnly() {
        assertEquals(2..5, imePayloadRange(base = 2, payload = "helo", newText = "abhelo"))
        assertEquals(0..3, imePayloadRange(base = 0, payload = SpannableStringBuilder("hola"), newText = "hola"))
        assertTrue(imePayloadRange(base = 2, payload = "helo", newText = "abxxxx") == null)
        assertTrue(imePayloadRange(base = 4, payload = "helo", newText = "abhe") == null)
        assertTrue(imePayloadRange(base = 1, payload = "", newText = "ab") == null)
        assertTrue(imePayloadRange(base = -1, payload = "helo", newText = "helo") == null)
    }

    @Test fun clearRangeDropsOverlappingMarksAndKeepsOthers() {
        val marks = ImeSpellMarks()
        marks.reconcile("uno helo dos")
        marks.addMarks(listOf(ImeMark(0, 3, underline = true), ImeMark(4, 8, underline = true), ImeMark(9, 12, underline = false)))
        marks.clearRange(4, 8)
        assertEquals(listOf(ImeMark(0, 3, underline = true), ImeMark(9, 12, underline = false)), marks.marks)

        // A mark that only partly overlaps the replaced range is dropped too.
        marks.addMarks(listOf(ImeMark(5, 7, underline = false)))
        marks.clearRange(4, 6)
        assertEquals(listOf(ImeMark(0, 3, underline = true), ImeMark(9, 12, underline = false)), marks.marks)
    }

    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    private fun stylesOf(buffer: TextFieldBuffer, transform: OutputTransformation): List<Triple<SpanStyle, Int, Int>> {
        with(transform) { buffer.transformOutput() }
        return with(buffer) {
            getSpanStyles(TextRange(0, length)).map { Triple(it.spanStyle, it.textRange.start, it.textRange.end) }
        }
    }

    @Test
    fun combinedTransformPaintsMarksAndKeepsAutocompleteStyles() {
        val autocomplete = object : OutputTransformation {
            override fun TextFieldBuffer.transformOutput() {
                addStyle(SpanStyle(color = accent, fontWeight = FontWeight.Bold), 6, 10)
            }
        }
        val state = TextFieldState("hello @kit")
        val transform = ComposerImeOutputTransformation(
            autocomplete = { autocomplete },
            marks = { listOf(ImeMark(0, 5, underline = true), ImeMark(6, 10, underline = false)) },
            danger = danger,
        )
        val styles = stylesOf(state.toTextFieldBuffer(), transform)
        assertEquals(3, styles.size)
        val (mentionStyle, mentionStart, mentionEnd) = styles.single { it.second == 6 && it.third == 10 && it.first.color == accent }
        assertEquals(FontWeight.Bold, mentionStyle.fontWeight)
        assertEquals(6, mentionStart)
        assertEquals(10, mentionEnd)
        val (redFirst, firstStart, firstEnd) = styles.single { it.second == 0 && it.third == 5 }
        assertEquals(danger, redFirst.color)
        assertEquals(TextDecoration.Underline, redFirst.textDecoration)
        assertEquals(0, firstStart)
        assertEquals(5, firstEnd)
        val (redMention, secondStart, secondEnd) = styles.single { it.second == 6 && it.third == 10 && it.first.color == danger }
        assertEquals(danger, redMention.color)
        assertEquals(null, redMention.textDecoration)
        assertEquals(6, secondStart)
        assertEquals(10, secondEnd)
    }

    @Test
    fun transformWithoutAutocompletePaintsOnlyMarksAndSkipsOutOfRangeOnes() {
        val state = TextFieldState("hello")
        val transform = ComposerImeOutputTransformation(
            autocomplete = { null },
            marks = { listOf(ImeMark(0, 3, underline = false), ImeMark(3, 9, underline = true)) },
            danger = danger,
        )
        val styles = stylesOf(state.toTextFieldBuffer(), transform)
        assertEquals(1, styles.size)
        assertEquals(danger, styles[0].first.color)
        assertEquals(null, styles[0].first.textDecoration)
        assertEquals(0, styles[0].second)
        assertEquals(3, styles[0].third)
    }

    @Test
    fun transformWithoutMarksAddsNothing() {
        val state = TextFieldState("hello")
        val transform = ComposerImeOutputTransformation(autocomplete = { null }, marks = { emptyList() }, danger = danger)
        assertTrue(stylesOf(state.toTextFieldBuffer(), transform).isEmpty())
    }

    private class Capture {
        var request: PlatformTextInputMethodRequest? = null
        var danger: Color? = null
        var windowFocus: androidx.compose.runtime.MutableState<Boolean>? = null
    }

    private fun pump(view: ComposeView) {
        Snapshot.sendApplyNotifications()
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofMillis(16))
        main.idle()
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
        main.idleFor(Duration.ofMillis(16))
        main.idle()
    }

    /**
     * Robolectric clears the main looper's queue between tests while AndroidUiDispatcher.Main keeps
     * its "scheduled" flags in static state for the whole sandbox; advance a few frames so teardown
     * dispatches (handler posts and Choreographer frames) run instead of stranding the dispatcher
     * for the next test in this sandbox.
     */
    /**
     * Every test here can write Compose snapshot state (the mounted field, or the marks' own
     * `mutableStateOf` in the unit tests); once Compose is mounted in this Robolectric sandbox its
     * GlobalSnapshotManager wakes on such a write via AndroidUiDispatcher.Main and posts a
     * dispatch to the main looper. Robolectric discards queued messages when it resets the looper
     * between tests, leaving the dispatcher's "scheduled" flags stuck for every later test in this
     * sandbox, so run the due posts and frames after each test.
     */
    @After fun drainComposeDispatch() {
        drainMainLooper()
    }

    private fun drainMainLooper() {
        val main = shadowOf(Looper.getMainLooper())
        repeat(4) {
            Snapshot.sendApplyNotifications()
            main.idleFor(Duration.ofMillis(16))
            main.idle()
        }
    }

    private fun layoutResult(view: ComposeView): TextLayoutResult {
        val nodes = (view.getChildAt(0) as RootForTest).semanticsOwner
            .getAllSemanticsNodes(mergingEnabled = false)
            .filter { SemanticsActions.GetTextLayoutResult in it.config }
        // The composer's hidden selection container also exposes a layout result; the field's is
        // the one carrying the text.
        val results = nodes.mapNotNull { node ->
            val out = mutableListOf<TextLayoutResult>()
            node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(out)
            out.firstOrNull()
        }
        return results.maxByOrNull { it.layoutInput.text.length }
            ?: error("no text layout result was reported")
    }

    private fun dangerSpans(view: ComposeView, expected: Color): List<Pair<Int, Int>> =
        layoutResult(view).layoutInput.text.spanStyles
            .filter { it.item.color == expected }
            .map { it.start to it.end }

    private fun mountComposer(capture: Capture): Pair<ActivityController<ComponentActivity>, ComposeView> {
        val activityController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = activityController.get()
        val view = ComposeView(activity)
        activity.setContentView(view)
        view.setContent {
            OpenCodeAppTheme {
                val currentDanger = OpenCodeTheme.colors.danger
                SideEffect { capture.danger = currentDanger }
                val windowFocus = remember { mutableStateOf(false) }
                capture.windowFocus = windowFocus
                val realWindow = LocalWindowInfo.current
                val windowInfo = remember {
                    object : WindowInfo {
                        override val isWindowFocused: Boolean get() = windowFocus.value
                        override val containerSize get() = realWindow.containerSize
                        override val containerDpSize get() = realWindow.containerDpSize
                    }
                }
                val text = remember { mutableStateOf("") }
                val interceptor = remember {
                    object : PlatformTextInputInterceptor {
                        override suspend fun interceptStartInputMethod(
                            request: PlatformTextInputMethodRequest,
                            nextHandler: PlatformTextInputSession,
                        ): Nothing {
                            capture.request = request
                            return nextHandler.startInputMethod(request)
                        }
                    }
                }
                CompositionLocalProvider(LocalWindowInfo provides windowInfo) {
                    InterceptPlatformTextInput(interceptor) {
                        ComposerTextInput(
                            text = text.value,
                            onTextChange = { text.value = it },
                            isFocused = true,
                            onFocusedChange = {},
                            expanded = false,
                            onImagePaste = {},
                        )
                    }
                }
            }
        }
        return activityController to view
    }

    private fun mountAndConnect(
        capture: Capture,
    ): Triple<ActivityController<ComponentActivity>, ComposeView, InputConnection> {
        val (controller, view) = mountComposer(capture)
        repeat(40) {
            if (capture.request != null) return@repeat
            pump(view)
            capture.windowFocus?.value = true
            focusField(view)
            pump(view)
        }
        if (capture.request == null) {
            val nodes = (view.getChildAt(0) as? RootForTest)?.semanticsOwner
                ?.getAllSemanticsNodes(mergingEnabled = false).orEmpty()
            val focused = nodes.any { it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Focused) == true }
            assertTrue(
                "the composer established a text input session (focused=$focused, size=${view.width}x${view.height}, nodes=${nodes.size})",
                capture.request != null,
            )
        }
        val request = capture.request
        assertNotNull("the composer established a text input session", request)
        val connection = request!!.createInputConnection(EditorInfo())
        assertTrue("the connection is our proxy: ${connection.javaClass.name}", connection is ImeSpanTrackingConnection)
        pump(view)
        return Triple(controller, view, connection)
    }

    private fun focusField(view: ComposeView) {
        val nodes = (view.getChildAt(0) as? RootForTest)?.semanticsOwner
            ?.getAllSemanticsNodes(mergingEnabled = false).orEmpty()
        val node = nodes.firstOrNull {
            SemanticsActions.OnClick in it.config && SemanticsActions.GetTextLayoutResult in it.config
        } ?: return
        node.config[SemanticsActions.OnClick].action?.invoke()
    }

    @Test
    fun composedFieldPaintsSpansFromComposingCommitAndFinish() {
        val capture = Capture()
        val (activityController, view, connection) = mountAndConnect(capture)
        try {
            val payload = marked("helo")
            assertTrue(connection.setComposingText(payload, 1))
            pump(view)
            val layout = layoutResult(view)
            val expected = capture.danger!!
            assertEquals("helo", layout.layoutInput.text.text)
            assertEquals(listOf(0 to 4), dangerSpans(view, expected))
            assertTrue(
                "the IME underline reaches the layout",
                layout.layoutInput.text.spanStyles.any {
                    it.start == 0 && it.end == 4 && it.item.color == expected && it.item.textDecoration == TextDecoration.Underline
                },
            )

            assertTrue(connection.commitText(payload, 1))
            pump(view)
            assertEquals(listOf(0 to 4), dangerSpans(view, expected))

            assertTrue(connection.finishComposingText())
            pump(view)
            assertEquals(listOf(0 to 4), dangerSpans(view, expected))
        } finally {
            view.disposeComposition()
            activityController.pause().stop().destroy()
        }
    }

    @Test
    fun composedFieldLeavesPlainTextUnpaintedAndReconcilesEdits() {
        val capture = Capture()
        val (activityController, view, connection) = mountAndConnect(capture)
        try {
            val expected = capture.danger!!
            assertTrue(connection.setComposingText("hola", 1))
            pump(view)
            assertTrue(dangerSpans(view, expected).isEmpty())
            assertTrue(connection.finishComposingText())
            pump(view)

            // Confirm a marked word at the caret (after "hola"), then insert before it: the mark
            // shifts.
            assertTrue(connection.commitText(marked("helo"), 1))
            pump(view)
            assertEquals("holahelo", layoutResult(view).layoutInput.text.text)
            assertEquals(listOf(4 to 8), dangerSpans(view, expected))

            assertTrue(connection.setSelection(0, 0))
            assertTrue(connection.commitText(">> ", 1))
            repeat(3) { pump(view) }
            assertEquals(">> holahelo", layoutResult(view).layoutInput.text.text)
            assertEquals(listOf(7 to 11), dangerSpans(view, expected))

            // Deleting a character inside the marked word drops the mark (async text reconcile).
            assertTrue(connection.setSelection(9, 9))
            assertTrue(connection.deleteSurroundingText(1, 0))
            repeat(5) { pump(view) }
            assertEquals(">> holahlo", layoutResult(view).layoutInput.text.text)
            assertTrue(dangerSpans(view, expected).isEmpty())
        } finally {
            view.disposeComposition()
            activityController.pause().stop().destroy()
        }
    }

    @Test
    fun composedFieldLeavesUnderlineOnlyPayloadUnpainted() {
        val capture = Capture()
        val (activityController, view, connection) = mountAndConnect(capture)
        try {
            val expected = capture.danger!!
            val underlineOnly = SpannableStringBuilder("helo").apply {
                setSpan(UnderlineSpan(), 0, 4, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            assertTrue(connection.setComposingText(underlineOnly, 1))
            pump(view)
            assertTrue(dangerSpans(view, expected).isEmpty())

            assertTrue(connection.commitText(underlineOnly, 1))
            pump(view)
            assertTrue(dangerSpans(view, expected).isEmpty())

            assertTrue(connection.finishComposingText())
            pump(view)
            assertTrue(dangerSpans(view, expected).isEmpty())
        } finally {
            view.disposeComposition()
            activityController.pause().stop().destroy()
        }
    }

    @Test
    fun composedFieldPlainResendClearsTheMarkOnComposingAndCommit() {
        val capture = Capture()
        val (activityController, view, connection) = mountAndConnect(capture)
        try {
            val expected = capture.danger!!
            assertTrue(connection.setComposingText(marked("helo"), 1))
            pump(view)
            assertEquals(listOf(0 to 4), dangerSpans(view, expected))

            // The IME re-sends the same word plain (corrected): the old red mark must go.
            assertTrue(connection.setComposingText("helo", 1))
            pump(view)
            assertEquals("helo", layoutResult(view).layoutInput.text.text)
            assertTrue(dangerSpans(view, expected).isEmpty())

            assertTrue(connection.setComposingText(marked("helo"), 1))
            pump(view)
            assertEquals(listOf(0 to 4), dangerSpans(view, expected))

            assertTrue(connection.commitText("helo", 1))
            pump(view)
            assertEquals("helo", layoutResult(view).layoutInput.text.text)
            assertTrue(dangerSpans(view, expected).isEmpty())

            assertTrue(connection.finishComposingText())
            pump(view)
            assertTrue(dangerSpans(view, expected).isEmpty())
        } finally {
            view.disposeComposition()
            activityController.pause().stop().destroy()
        }
    }

    @Test
    fun composedFieldUnderlineOnlyResendClearsRegionMarkAndKeepsEarlierMark() {
        val capture = Capture()
        val (activityController, view, connection) = mountAndConnect(capture)
        try {
            val expected = capture.danger!!
            assertTrue(connection.commitText(marked("uno"), 1))
            pump(view)
            assertEquals(listOf(0 to 3), dangerSpans(view, expected))

            assertTrue(connection.commitText(" ", 1))
            assertTrue(connection.setComposingText(marked("helo"), 1))
            pump(view)
            assertEquals("uno helo", layoutResult(view).layoutInput.text.text)
            assertEquals(listOf(0 to 3, 4 to 8), dangerSpans(view, expected))

            // An underline-only re-send over the composing region clears only that region's mark.
            val underlineOnly = SpannableStringBuilder("helo").apply {
                setSpan(UnderlineSpan(), 0, 4, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            assertTrue(connection.setComposingText(underlineOnly, 1))
            pump(view)
            assertEquals("uno helo", layoutResult(view).layoutInput.text.text)
            assertEquals(listOf(0 to 3), dangerSpans(view, expected))

            // A coloured re-send updates the region's mark, without underline here.
            assertTrue(connection.setComposingText(marked("helo", underline = false), 1))
            pump(view)
            assertEquals(listOf(0 to 3, 4 to 8), dangerSpans(view, expected))
            assertTrue(
                "the region's mark carries no underline after a colour-only re-send",
                layoutResult(view).layoutInput.text.spanStyles.any {
                    it.start == 4 && it.end == 8 && it.item.color == expected && it.item.textDecoration == null
                },
            )

            // An underlined coloured re-send restores the underline.
            assertTrue(connection.setComposingText(marked("helo"), 1))
            pump(view)
            assertTrue(
                "the region's mark keeps the IME underline after an underlined re-send",
                layoutResult(view).layoutInput.text.spanStyles.any {
                    it.start == 4 && it.end == 8 && it.item.color == expected && it.item.textDecoration == TextDecoration.Underline
                },
            )
        } finally {
            view.disposeComposition()
            activityController.pause().stop().destroy()
        }
    }
}
