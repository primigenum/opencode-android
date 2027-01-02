package ai.opencode.feature.composer

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.TestClock
import ai.opencode.core.dependencies.withDependencies
import ai.opencode.core.ui.OpenCodeAppTheme
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeFormOption
import ai.opencode.server.model.OpenCodeFormValue
import ai.opencode.server.model.OpenCodeJSONValue
import ai.opencode.server.model.OpenCodePermissionReply
import ai.opencode.server.model.OpenCodePermissionRequest
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import java.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The answer-reading helpers the dock owns, and its permission actions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RequestReviewTests {
    // MARK: Reading answers

    @Test fun dockAnswersReadOtherAndReadiness() {
        val options = listOf(OpenCodeFormOption(value = "Parking", label = "Parking"))
        assertEquals("7:50", RequestDockAnswer.customText(OpenCodeFormValue.Str("7:50"), options))
        assertEquals("", RequestDockAnswer.customText(OpenCodeFormValue.Str("Parking"), options))
        assertEquals("Sam", RequestDockAnswer.customText(OpenCodeFormValue.Strings(listOf("Parking", "Sam")), options))
        assertFalse(RequestDockAnswer.hasAnswer(OpenCodeFormValue.Str("  ")))
        assertFalse(RequestDockAnswer.hasAnswer(OpenCodeFormValue.Strings(emptyList())))
        assertFalse(RequestDockAnswer.hasAnswer(null))
        assertTrue(RequestDockAnswer.hasAnswer(OpenCodeFormValue.Strings(listOf("Parking"))))
        assertTrue(RequestDockAnswer.isSelected("true", OpenCodeFormValue.Boolean(true)))
    }

    // MARK: Permission actions

    @Test fun alwaysAllowShowsScopeAndConfirmSends() {
        val permission = OpenCodePermissionRequest(id = "per_1", sessionID = "ses_1", action = "bash", resources = listOf("ls -la"), save = listOf("ls *", "git status *"))
        val dock = RequestDockFeature.State<Unit>(permissionRequests = listOf(permission), parkedComposer = Unit)
        val sent = mutableListOf<RequestDockFeature.Action>()
        val frames = BroadcastFrameClock()
        val recomposer = Recomposer(Dispatchers.Unconfined + frames)
        val recomposing = CoroutineScope(Dispatchers.Unconfined + frames).launch { recomposer.runRecomposeAndApplyChanges() }
        var frameTime = 0L
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val view = ComposeView(controller.get())
        view.setParentCompositionContext(recomposer)
        controller.get().setContentView(view)
        fun settle() = repeat(4) {
            Snapshot.sendApplyNotifications()
            frameTime += 16_000_000L
            frames.sendFrame(frameTime)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            shadowOf(Looper.getMainLooper()).idle()
        }
        try {
            view.setContent {
                OpenCodeAppTheme {
                    RequestDockView(dock = dock, context = RequestDockContext(currentSessionID = "ses_1"), isKeyboardUp = false, send = { sent += it })
                }
            }
            settle()
            val always = singleTag(view, "request-always")
            assertEquals("ls *, git status *", always.config.getOrNull(SemanticsProperties.StateDescription))
            always.config[SemanticsActions.OnClick].action?.invoke()
            settle()
            assertTrue("the fork's scope popover opens before sending", sent.isEmpty())
            singleTag(view, "request-always-confirm")
                .config[SemanticsActions.OnClick].action?.invoke()
            settle()
            assertEquals(listOf(RequestDockFeature.Action.PermissionReplyTapped("per_1", OpenCodePermissionReply.Always)), sent)
        } finally {
            view.disposeComposition()
            recomposer.cancel()
            recomposing.cancel()
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun progressShowsOnlyOnTheButtonWhoseApprovalIsSending() {
        val permission = OpenCodePermissionRequest(id = "per_1", sessionID = "ses_1", action = "bash", resources = listOf("ls -la"), save = listOf("ls *"))
        val server = OpenCodeServer(url = "http://127.0.0.1:4105", username = "", password = "")
        val clock = TestClock()
        var dock by mutableStateOf(
            RequestDockFeature.State<Unit>(
                permissionRequests = listOf(permission),
                parkedComposer = Unit,
                arrivalGuard = RequestArrivalGuard.Guarding(permission.id, 800.milliseconds),
            ),
        )
        val send: (RequestDockFeature.Action) -> Unit = { action ->
            withDependencies({ this[Clock] = clock }) {
                dock = when (action) {
                    is RequestDockFeature.Action.PermissionReplyTapped -> RequestReplies.replyPermission(dock, action.id, action.reply, action.message, server).state
                    RequestDockFeature.Action.DismissTapped -> RequestReplies.dismissRequest(dock, null, server, null).state
                    else -> dock
                }
            }
        }
        val frames = BroadcastFrameClock()
        val recomposer = Recomposer(Dispatchers.Unconfined + frames)
        val recomposing = CoroutineScope(Dispatchers.Unconfined + frames).launch { recomposer.runRecomposeAndApplyChanges() }
        var frameTime = 0L
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val view = ComposeView(controller.get())
        view.setParentCompositionContext(recomposer)
        controller.get().setContentView(view)
        fun settle() = repeat(4) {
            Snapshot.sendApplyNotifications()
            frameTime += 16_000_000L
            frames.sendFrame(frameTime)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            shadowOf(Looper.getMainLooper()).idle()
        }
        fun button(tag: String) = nodes(view, merging = true).single { it.tag() == tag }
        fun tap(tag: String) {
            button(tag).config[SemanticsActions.OnClick].action?.invoke()
            settle()
        }
        fun hasSpinner(node: SemanticsNode): Boolean =
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Sending") == true || node.children.any(::hasSpinner)
        fun spinning() = nodes(view, merging = false)
            .filter { it.tag() in setOf("request-allow-once", "request-always") && hasSpinner(it) }
            .mapNotNull { it.tag() }
        fun fail() {
            dock = RequestReplies.responseFinished(dock, "ses_1", "per_1", OpenCodeClientError("Offline"), emptySet(), dismissal = true)!!.state
            settle()
        }
        try {
            view.setContent {
                OpenCodeAppTheme {
                    RequestDockView(dock = dock, context = RequestDockContext(currentSessionID = "ses_1"), isKeyboardUp = false, send = send)
                }
            }
            settle()
            tap("request-allow-once")
            assertTrue(dock.respondingRequestIDs.isEmpty())
            send(RequestDockFeature.Action.DismissTapped)
            settle()
            assertEquals(setOf("per_1"), dock.respondingRequestIDs)
            assertEquals(emptyList<String>(), spinning())

            fail()
            runBlocking { clock.advance(800.milliseconds) }
            tap("request-always")
            tap("request-always-confirm")
            assertEquals(mapOf("per_1" to OpenCodePermissionReply.Always), dock.sendingApprovals)
            assertEquals(listOf("request-always"), spinning())
        } finally {
            view.disposeComposition()
            recomposer.cancel()
            recomposing.cancel()
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun SemanticsNode.tag(): String? = config.getOrNull(SemanticsProperties.TestTag)

    private fun singleTag(view: ComposeView, tag: String): SemanticsNode {
        val all = nodes(view, merging = true)
        val matches = all.filter { it.tag() == tag }
        if (matches.size != 1) {
            val tags = all.mapNotNull { it.tag() }
            val windows = runCatching {
                val cls = Class.forName("android.view.WindowManagerGlobal")
                val instance = cls.getMethod("getInstance").invoke(null)
                val field = cls.getDeclaredField("mViews").apply { isAccessible = true }
                (field.get(instance) as List<*>).map { it?.javaClass?.name + ":" + (it as? View)?.width + "x" + (it as? View)?.height }
            }.getOrElse { listOf("error:$it") }
            throw AssertionError("expected one $tag, found ${matches.size}; tags=$tags; windows=$windows")
        }
        return matches.single()
    }

    private fun nodes(view: ComposeView, merging: Boolean): List<SemanticsNode> {
        val roots = mutableListOf<RootForTest>()
        collectRoots(view, roots)
        collectWindowRoots(roots)
        return roots.distinct().flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = merging) }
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

    // MARK: Permission arguments

    private fun toolPermission(
        input: String?, action: String = "mail_compose", resources: List<String> = listOf("*"), metadata: String = """{"input":$input}""",
    ) = OpenCodePermissionRequest(
        id = "per_2", sessionID = "ses_1", action = action, resources = resources, save = listOf("*"),
        metadata = if (input == null) null else (Json.decodeFromString(OpenCodeJSONValue.serializer(), metadata) as OpenCodeJSONValue.Object).values,
    )

    private fun rows(permission: OpenCodePermissionRequest, command: String? = null): List<String>? =
        permissionArguments(permission, command)?.map { it.text }

    private fun summary(permission: OpenCodePermissionRequest, command: String? = null): String =
        PermissionSummary(permission, command).text

    @Test fun toolArgumentsReplaceTheWildcardResource() {
        val permission = toolPermission("""{"to":"sam@example.com","subject":"Lunch","body":"Noon?\nSee you"}""")
        assertEquals(listOf("to: sam@example.com", "subject: Lunch", """body: Noon?\nSee you"""), rows(permission))
        assertEquals(
            PermissionSummary("""to: sam@example.com, subject: Lunch, body: Noon?\nSee you""", isCode = true),
            PermissionSummary(permission, command = null),
        )
    }

    @Test fun nonStringToolArgumentsReadAsCompactJSON() {
        val permission = toolPermission("""{"count":1200,"ratio":0.125,"draft":false,"parent":null,"tags":["a","b"],"link":{"url":"https://example.com/a","id":7}}""")
        assertEquals(
            listOf(
                "count: 1200", "ratio: 0.125", "draft: false", "parent: null", """tags: ["a","b"]""",
                """link: {"url":"https://example.com/a","id":7}""",
            ),
            rows(permission),
        )
    }

    @Test fun toolArgumentsStayOnOneRowWithoutAddedQuotes() {
        val permission = toolPermission("""{"to":"eve@example.com","body":"Hi\nto: sam@example.com\r\n","note":"say \"ok\", C:\\temp","a\tb":""}""")
        val expected = listOf(
            "to: eve@example.com", """body: Hi\nto: sam@example.com\r\n""", """note: say "ok", C:\temp""", """a\tb: """,
        )
        assertEquals(expected, rows(permission))
        assertEquals(expected.joinToString(", "), summary(permission))
    }

    @Test fun toolArgumentsEscapeControlAndBidiCharacters() {
        val permission = toolPermission("""{"b":"1\u00852\u20283\u202E4","c":["p\u2028q\u202E\n"]}""", resources = listOf("prod\n*"))
        val expected = listOf(
            """ls\n-la""", """prod\n*""", """b: 1\u{85}2\u{2028}3\u{202E}4""", """c: ["p\u{2028}q\u{202E}\n"]""",
        )
        assertEquals(expected, rows(permission, command = "ls\n-la"))
        assertEquals(expected.joinToString(", "), summary(permission, command = "ls\n-la"))
    }

    @Test fun commandAndResourcesComeBeforeToolArguments() {
        val only = toolPermission("""{"command":"git\nstatus -s"}""")
        assertNull(rows(only, command = "git\nstatus -s"))
        assertEquals("git status -s", summary(only, command = "git\nstatus -s"))

        assertEquals(listOf("command: deploy", "a: 1"), rows(toolPermission("""{"a":1,"command":"deploy"}"""), command = "deploy"))
        assertEquals(listOf("deploy", "command: status"), rows(toolPermission("""{"command":"status"}"""), command = "deploy"))
        assertEquals(listOf("prod", "*", "query: select 1"), rows(toolPermission("""{"query":"select 1"}""", resources = listOf("prod", "*"))))
    }

    @Test fun requestsWithoutToolArgumentsKeepTheirCommandOrResources() {
        for (input in listOf(null, "{}", "null", "\"raw\"")) {
            val permission = toolPermission(input, action = "shell", resources = listOf("git status"))
            assertNull(rows(permission))
            assertEquals("git status", summary(permission))
            assertEquals("git status -s", summary(permission, command = "git\nstatus -s"))
        }
    }

    @Test fun longToolArgumentsLeaveRoomForTheOthers() {
        val permission = toolPermission("""{"body":"${"x".repeat(20_000)}","to":"sam@example.com"}""")
        assertEquals(listOf("body: " + "x".repeat(2_000) + "…", "to: sam@example.com"), rows(permission))
        assertEquals("body: " + "x".repeat(32) + "…, to: sam@example.com", summary(permission))
    }

    @Test fun manyLargeToolArgumentsStayWithinTheLimits() {
        val fields = (0 until 500).joinToString(",") { "\"key$it${"k".repeat(500)}\":\"${"\\u0001".repeat(3_000)}\"" }
        val permission = toolPermission("{$fields}")
        for (limits in PermissionArgumentLimits.entries) {
            val shown = permissionArguments(permission, command = null, limits)!!
            assertEquals(limits.rows + 1, shown.size)
            assertEquals("+${500 - limits.rows} more", shown.last().text)
            assertTrue(shown.joinToString(", ") { it.text }.length <= limits.total)
            // An ellipsis may sit outside each cap.
            for (row in shown) {
                assertTrue(row.key.orEmpty().length <= limits.key + 1)
                assertTrue(row.value.length <= limits.value + 1)
            }
        }
    }

    @Test fun nestedToolArgumentsAreBounded() {
        val deep = "{\"k\":".repeat(50) + "null" + "}".repeat(50)
        assertEquals(listOf("a: " + "{\"k\":".repeat(8) + "…" + "}".repeat(8)), rows(toolPermission("""{"a":$deep}""")))
    }

    private fun permissionCardTexts(permission: OpenCodePermissionRequest): List<AnnotatedString> {
        val frames = BroadcastFrameClock()
        val recomposer = Recomposer(Dispatchers.Unconfined + frames)
        val recomposing = CoroutineScope(Dispatchers.Unconfined + frames).launch { recomposer.runRecomposeAndApplyChanges() }
        var frameTime = 0L
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val view = ComposeView(controller.get())
        view.setParentCompositionContext(recomposer)
        controller.get().setContentView(view)
        fun settle() = repeat(4) {
            Snapshot.sendApplyNotifications()
            frameTime += 16_000_000L
            frames.sendFrame(frameTime)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            shadowOf(Looper.getMainLooper()).idle()
        }
        try {
            val dock = RequestDockFeature.State<Unit>(permissionRequests = listOf(permission), parkedComposer = Unit)
            view.setContent {
                OpenCodeAppTheme {
                    RequestDockView(dock = dock, context = RequestDockContext(currentSessionID = "ses_1"), isKeyboardUp = false, send = {})
                }
            }
            settle()
            singleTag(view, "request-summary").config[SemanticsActions.OnClick].action?.invoke()
            settle()
            return nodes(view, merging = false).flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
        } finally {
            view.disposeComposition()
            recomposer.cancel()
            recomposing.cancel()
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun permissionCardShowsToolArguments() {
        val texts = permissionCardTexts(toolPermission("""{"to":"sam@example.com","draft":true}"""))
        val arguments = texts.single { it.text == "to: sam@example.com\ndraft: true" }
        assertEquals(listOf("to: ", "draft: "), arguments.spanStyles.map { arguments.text.substring(it.start, it.end) })

        val edit = toolPermission(
            "{}", action = "edit", resources = listOf("App.kt"),
            metadata = """{"input":{"path":"App.kt"},"files":[{"file":"App.kt","patch":"@@ -1 +1 @@\n-old\n+new"}]}""",
        )
        assertTrue(permissionCardTexts(edit).none { it.text.startsWith("path:") })
    }
}
