package ai.opencode.feature.composer

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.core.ui.OpenCodeAppTheme
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Insets
import android.graphics.Point
import android.os.DeadObjectException
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.SurfaceControl
import android.view.View
import android.view.accessibility.AccessibilityNodeProvider
import android.view.inputmethod.EditorInfo
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowClipboardManager

/**
 * Android-only: after an app-controlled IME animation, Compose can keep `imeAnimationSource` at the
 * keys' old height while the keys and the target are down; that must not read as an animation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposerKeyboardProgressTests {
    @get:Rule val isolation = TestIsolationRule()

    private fun keyboard(source: Int, target: Int, ime: Int, excluded: Boolean = false) = ComposerKeyboardProgress(
        density = mutableStateOf(Density(1f)),
        isActive = mutableStateOf(true),
        excluded = mutableStateOf(excluded),
        ime = WindowInsets(bottom = ime),
        source = WindowInsets(bottom = source),
        target = WindowInsets(bottom = target),
        navigation = WindowInsets(bottom = 0),
    )

    @Test fun keysRestingOnTheirTargetAreNotAnimatingWhateverTheSourceSays() {
        val gaveBack = keyboard(source = 900, target = 0, ime = 0)
        assertFalse(gaveBack.isAnimating)
        assertEquals(0f, gaveBack.progress)
        assertFalse(keyboard(source = 0, target = 900, ime = 900).isAnimating)
    }

    @Test fun keysOnTheirWayAreAnimating() {
        assertTrue(keyboard(source = 0, target = 900, ime = 0).isAnimating)
        assertTrue(keyboard(source = 0, target = 900, ime = 300).isAnimating)
        assertTrue(keyboard(source = 900, target = 0, ime = 600).isAnimating)
        assertFalse(keyboard(source = 0, target = 900, ime = 300, excluded = true).isAnimating)
    }

    /**
     * A tap on them reaches the field laid out under them in another branch (the composer's input
     * slot), and they still draw.
     */
    @Test fun shutControlsLetTheFieldUnderThemTakeTheTap() {
        for (passes in listOf(true, false)) {
            var fieldTaps = 0
            var chipTaps = 0
            val activityController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            val activity = activityController.get()
            val view = ComposeView(activity)
            activity.setContentView(view)
            try {
                view.setContent {
                    CompositionLocalProvider(LocalDensity provides Density(1f)) {
                        Box(Modifier.size(200.dp, 50.dp)) {
                            // The field, then the controls' row over it, as the composer's layout has them.
                            Box(Modifier.offset(x = 50.dp).size(150.dp, 50.dp).clickable { fieldTaps++ })
                            Row(Modifier.fillMaxWidth()) {
                                Spacer(Modifier.size(50.dp))
                                Box(if (passes) Modifier.passesTouchesThrough() else Modifier) {
                                    Box(Modifier.size(80.dp, 50.dp).background(Color.Red).clickable { chipTaps++ })
                                }
                            }
                        }
                    }
                }
                shadowOf(Looper.getMainLooper()).idle()
                tap(view, x = 90f, y = 25f)
                assertEquals("passes=$passes: the field's taps", if (passes) 1 else 0, fieldTaps)
                assertEquals("passes=$passes: the controls' taps", if (passes) 0 else 1, chipTaps)
                val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                view.draw(Canvas(bitmap))
                assertEquals("passes=$passes: the controls draw in place", android.graphics.Color.RED, bitmap.getPixel(90, 25))
            } finally {
                view.disposeComposition()
                activityController.pause().stop().destroy()
                shadowOf(Looper.getMainLooper()).idle()
            }
        }
    }

    @Test fun twoFieldsSurviveTheWindowGainingControlOfTheKeys() {
        val activityController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = activityController.get()
        val view = ComposeView(activity)
        activity.setContentView(view)
        var shows = 0
        val keys = object : SoftwareKeyboardController {
            override fun show() { shows++ }
            override fun hide() {}
        }
        view.setContent {
            OpenCodeAppTheme {
                CompositionLocalProvider(LocalSoftwareKeyboardController provides keys) {
                    Column {
                        ComposerTextInput(text = "", onTextChange = {}, isFocused = true, onFocusedChange = {}, expanded = false, onImagePaste = {})
                        ComposerTextInput(text = "", onTextChange = {}, isFocused = false, onFocusedChange = {}, expanded = false, onImagePaste = {})
                    }
                }
            }
        }
        try {
            awaitFocused(view)
            val controller = view.windowInsetsController!!
            val listeners = controller.javaClass.getDeclaredField("mControllableInsetsChangedListeners")
            listeners.isAccessible = true
            assertEquals(2, (listeners.get(controller) as List<*>).size)

            val ime = android.view.WindowInsets.Type.ime()
            val imeId = Class.forName("android.view.InsetsSource").getDeclaredField("ID_IME").getInt(null)
            val stateField = controller.javaClass.getDeclaredField("mState")
            stateField.isAccessible = true
            val state = stateField.get(controller)
            state.javaClass.getMethod("getOrCreateSource", Int::class.java, Int::class.java).invoke(state, imeId, ime)
            val controlClass = Class.forName("android.view.InsetsSourceControl")
            val control = controlClass
                .getConstructor(Int::class.java, Int::class.java, SurfaceControl::class.java, Boolean::class.java, Point::class.java, Insets::class.java)
                .newInstance(imeId, ime, null, false, Point(), Insets.NONE)
            val controls = java.lang.reflect.Array.newInstance(controlClass, 1)
            java.lang.reflect.Array.set(controls, 0, control)
            val noControls = java.lang.reflect.Array.newInstance(controlClass, 0)
            val onControlsChanged = controller.javaClass.getMethod("onControlsChanged", controls.javaClass)
            val showsAfterFocus = shows
            onControlsChanged.invoke(controller, controls)
            assertEquals(showsAfterFocus + 1, shows)
            onControlsChanged.invoke(controller, noControls)
            onControlsChanged.invoke(controller, controls)
            assertEquals(showsAfterFocus + 1, shows)

            view.disposeComposition()
            assertEquals(0, (listeners.get(controller) as List<*>).size)
        } finally {
            view.disposeComposition()
            activityController.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    /** Pumps frames until the composed field reports the focus through semantics. */
    private fun awaitFocused(view: ComposeView) {
        repeat(20) {
            if (semanticNodes(view).any { it.config.getOrNull(SemanticsProperties.Focused) == true }) return
            pump(view)
        }
        assertTrue(
            "the focused field took focus",
            semanticNodes(view).any { it.config.getOrNull(SemanticsProperties.Focused) == true },
        )
    }

    private fun semanticNodes(view: ComposeView) =
        (view.getChildAt(0) as RootForTest).semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)

    /** Runs a frame, settles the looper and lays the view out again. */
    private fun pump(view: ComposeView) {
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(java.time.Duration.ofMillis(16))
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
    }

    private fun tap(view: ComposeView, x: Float, y: Float) {
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            view.dispatchTouchEvent(event)
            event.recycle()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    @Config(shadows = [DeadClipboardService::class])
    fun pastingWhileTheClipboardServiceIsDeadDoesNothing() {
        val activityController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = activityController.get()
        val view = ComposeView(activity)
        activity.setContentView(view)
        var text = ""
        view.setContent {
            OpenCodeAppTheme {
                ComposerTextInput(text = text, onTextChange = { text = it }, isFocused = true, onFocusedChange = {}, expanded = false, onImagePaste = {})
            }
        }
        try {
            shadowOf(Looper.getMainLooper()).idle()
            val paste = (view.getChildAt(0) as RootForTest).semanticsOwner
                .getAllSemanticsNodes(mergingEnabled = false)
                .first { SemanticsActions.PasteText in it.config }
                .config[SemanticsActions.PasteText]
            var uncaught: Throwable? = null
            val handler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught = e }
            try {
                paste.action!!.invoke()
                shadowOf(Looper.getMainLooper()).idle()
            } finally {
                Thread.setDefaultUncaughtExceptionHandler(handler)
            }
            assertNull(uncaught)
            assertEquals("", text)
        } finally {
            view.disposeComposition()
            activityController.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    @Config(shadows = [DeadClipboardService::class])
    fun readingTheFocusedFieldWhileTheClipboardServiceIsDeadDoesNotCrash() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val view = ComposeView(activity)
        activity.setContentView(view)
        view.setContent {
            OpenCodeAppTheme {
                ComposerTextInput(text = "", onTextChange = {}, isFocused = true, onFocusedChange = {}, expanded = false, onImagePaste = {})
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
        val root = view.getChildAt(0)
        val field = (root as RootForTest).semanticsOwner
            .getAllSemanticsNodes(mergingEnabled = false)
            .first { SemanticsActions.PasteText in it.config }
        assertTrue(field.config[SemanticsProperties.Focused])
        root.forceAccessibilityForTesting(true)
        assertNull(root.accessibilityNodeProvider.createAccessibilityNodeInfo(field.id))
        assertNotNull(root.accessibilityNodeProvider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID))
    }

    @Test
    fun longTextCommittedByTheKeyboardBecomesAPastedTextAttachment() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val view = ComposeView(activity)
        activity.setContentView(view)
        var text = "before "
        val pasted = mutableListOf<String>()
        val focusedWindow = object : WindowInfo {
            override val isWindowFocused = true
        }
        view.setContent {
            OpenCodeAppTheme {
                CompositionLocalProvider(LocalWindowInfo provides focusedWindow) {
                    ComposerTextInput(
                        text = text,
                        onTextChange = { text = it },
                        isFocused = true,
                        onFocusedChange = {},
                        expanded = true,
                        onImagePaste = {},
                        onLongTextPaste = { pasted += it },
                    )
                }
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
        val connection = view.getChildAt(0).onCreateInputConnection(EditorInfo())
        assertNotNull(connection)
        val longText = (1..13).joinToString("\n") { "line $it" }
        connection!!.commitText(longText, 1)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("before ", text)
        assertEquals(listOf(longText), pasted)

        connection.commitText("ok", 1)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("before ok", text)
        assertEquals(listOf(longText), pasted)
    }

    @Implements(ClipboardManager::class)
    class DeadClipboardService : ShadowClipboardManager() {
        @Implementation
        override fun getPrimaryClip(): ClipData? = throw DeadObjectException().rethrowFromSystemServer()

        @Implementation
        override fun getPrimaryClipDescription(): ClipDescription? = throw DeadObjectException().rethrowFromSystemServer()
    }
}
