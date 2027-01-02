package ai.opencode.feature.system.notifications

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.withDependencies
import ai.opencode.core.sharing.ExperimentalFeature
import ai.opencode.core.sharing.ExperimentalFeatures
import ai.opencode.core.sharing.SharedStore
import ai.opencode.core.sharing.shared
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.system.R
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.ServerSharedKeys
import ai.opencode.server.model.OpenCodeJSONValue
import ai.opencode.server.model.OpenCodePermissionRequest
import android.app.NotificationManager
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The server's push messages (`specs/v2/push.md` in the opencode repo) as the notifications they become. */
class PushNotificationTests {
    @get:Rule val isolation = TestIsolationRule()

    private fun shown(json: String): PushShown? = PushMessage.parse(json)?.let(PushShown::from)

    private fun question(data: String): String =
        """{"v":1,"type":"form","id":"frm_1","time":1000,"sessionID":"ses_a","title":"Pick a database","body":"Which database?","data":{"formID":"frm_1","replySessionID":"ses_a","kind":"question",""" + data + "}}"

    @Test fun permissionShowsItsCommandsAndTheDecisionsTheServerListed() {
        val shown = shown(
            """{"v":1,"type":"permission","id":"per_1","time":1000,"sessionID":"ses_a","directory":"/work/shop","attention":true,
            "title":"Fix the login redirect","body":"Needs permission: shell","data":{"requestID":"per_1","replySessionID":"ses_a",
            "action":"shell","resources":["git add .","git commit -m \"x\""],"save":["git add *","git commit *"],
            "decisions":["once","always","reject"]}}""",
        )!!
        assertEquals(PushShown.Kind.Permission, shown.kind)
        assertEquals("Fix the login redirect", shown.title)
        assertEquals("Wants to run 2 commands: git add .", shown.text)
        assertEquals("Wants to run 2 commands", shown.expandedText)
        assertEquals(listOf("$ git add .", "$ git commit -m \"x\""), shown.code)
        assertNull(shown.note)
        assertEquals(listOf(PushShown.Action.Deny, PushShown.Action.AlwaysAllow, PushShown.Action.Allow), shown.actions)
    }

    @Test fun permissionWithoutAlwaysOffersOnlyDenyAndAllow() {
        val shown = shown(
            """{"v":1,"type":"permission","id":"per_1","title":"Edit","data":{"requestID":"per_1","replySessionID":"ses_a",
            "action":"edit","resources":["README.md"],"decisions":["once","reject"]}}""",
        )!!
        assertEquals("Wants to edit a file", shown.expandedText)
        assertNull(shown.note)
        assertEquals(listOf(PushShown.Action.Deny, PushShown.Action.Allow), shown.actions)
    }

    @Test fun permissionTooLongToShowInFullCanOnlyBeOpened() {
        val commands = (1..10).joinToString(",") { "\"git push origin branch-$it\"" }
        val many = shown(
            """{"v":1,"type":"permission","id":"per_1","title":"Ship","data":{"requestID":"per_1","replySessionID":"ses_a",
            "action":"shell","resources":[$commands],"save":["git push *"],"decisions":["once","always","reject"]}}""",
        )!!
        assertEquals(8, many.code.size)
        assertEquals("2 more", many.note)
        assertEquals(listOf(PushShown.Action.Open), many.actions)

        val long = shown(
            """{"v":1,"type":"permission","id":"per_1","title":"Ship","data":{"requestID":"per_1","replySessionID":"ses_a",
            "action":"shell","resources":["xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"],"decisions":["once","reject"]}}""",
        )!!
        assertEquals(1, long.code.size)
        assertNull(long.note)
        assertEquals(listOf(PushShown.Action.Open), long.actions)
    }

    @Test fun truncatedPermissionCanOnlyBeOpened() {
        val shown = shown(
            """{"v":1,"type":"permission","id":"per_1","title":"Deploy","data":{"requestID":"per_1","replySessionID":"ses_a",
            "action":"shell","resources":[],"resourceCount":12,"decisions":["once","always","reject"],"truncated":true}}""",
        )!!
        assertEquals("Wants to run 12 commands", shown.text)
        assertTrue(shown.code.isEmpty())
        assertEquals(listOf(PushShown.Action.Open), shown.actions)

        val idsOnly = shown(
            """{"v":1,"type":"permission","id":"per_1","title":"Deploy","data":{"requestID":"per_1","replySessionID":"ses_a","truncated":true}}""",
        )!!
        assertEquals(PushShown.Kind.Permission, idsOnly.kind)
        assertEquals("Needs permission", idsOnly.text)
        assertEquals(listOf(PushShown.Action.Open), idsOnly.actions)
    }

    @Test fun shortQuestionOffersItsFirstOptionsAsRowsAndATypedAnswer() {
        val shown = shown(
            question(
                """"fieldCount":1,"inlineReply":true,"fields":[{"key":"q0","type":"string","title":"Database",
                "description":"Which database should the new service use?","custom":true,"options":[
                {"label":"Use Postgres (Recommended)","value":"pg","description":"Matches production."},
                {"label":"Use SQLite","description":"Simplest to run locally."},{"label":"Use MySQL"},{"label":"Use Redis"}]}]""",
            ),
        )!!
        assertEquals(PushShown.Kind.Question, shown.kind)
        assertEquals("Which database should the new service use?", shown.text)
        assertEquals(
            listOf(
                PushShown.Row("Use Postgres (Recommended)", "Matches production.", "pg"),
                PushShown.Row("Use SQLite", "Simplest to run locally.", "Use SQLite"),
                PushShown.Row("Use MySQL", null, "Use MySQL"),
            ),
            shown.rows,
        )
        assertEquals(1, shown.more)
        assertEquals(listOf(PushShown.Action.AnswerTyped), shown.actions)
    }

    @Test fun questionThatCannotBeAnsweredFromTheNotificationCanOnlyBeOpened() {
        val long = shown(
            question(
                """"fieldCount":1,"inlineReply":true,"fields":[{"key":"q0","type":"string",
                "description":"1. Commit the fix\n2. Commit the test\n\nDoes this look right?","custom":true,
                "options":[{"label":"Yes"},{"label":"No"}]}]""",
            ),
        )!!
        assertEquals("Does this look right?", long.text)
        assertEquals("1. Commit the fix\n2. Commit the test\n\nDoes this look right?", long.expandedText)
        assertEquals("2 options", long.note)
        assertTrue(long.rows.isEmpty())
        assertEquals(listOf(PushShown.Action.Open), long.actions)

        val several = shown(
            question(""""fieldCount":3,"fields":[{"key":"q0","type":"string","description":"Which database?","options":[{"label":"Postgres"}]}]"""),
        )!!
        assertEquals("Question 1 of 3", several.note)
        assertTrue(several.rows.isEmpty())
        assertEquals(listOf(PushShown.Action.Open), several.actions)

        val multiselect = shown(
            question(""""fieldCount":1,"inlineReply":true,"fields":[{"key":"q0","type":"multiselect","description":"Which checks?","options":[{"label":"Lint"}]}]"""),
        )!!
        assertTrue(multiselect.rows.isEmpty())
        assertEquals(listOf(PushShown.Action.Open), multiselect.actions)
    }

    @Test fun finishedTurnShowsTheEndOfTheAnswerAsPlainText() {
        val shown = shown(
            """{"v":1,"type":"turn","id":"ses_a","time":1000,"sessionID":"ses_a","title":"Fix the login redirect","body":"Finished",
            "data":{"outcome":"succeeded","text":"### Summary\n\n- **Fixed** the `login` redirect\n- Added a [test](https://example.com)\n\nLet me know if you want anything else.",
            "background":{"shell":2,"subagent":0}}}""",
        )!!
        assertEquals(PushShown.Kind.Finished, shown.kind)
        assertEquals("Let me know if you want anything else.", shown.text)
        assertEquals("Summary\n• Fixed the login redirect\n• Added a test\nLet me know if you want anything else.", shown.expandedText)
        assertEquals("2 background jobs still running", shown.note)
        assertEquals(listOf(PushShown.Action.ReplyToSession), shown.actions)
    }

    @Test fun finishedTurnKeepsOnlyTheLastLinesThatFit() {
        val paragraphs = (1..12).joinToString("\\n\\n") { "Paragraph " + it }
        val shown = shown("""{"v":1,"type":"turn","id":"ses_a","title":"Long","data":{"outcome":"succeeded","text":"""" + paragraphs + """"}}""")!!
        assertEquals((6..12).joinToString("\n") { "Paragraph " + it }, shown.expandedText)
    }

    @Test fun failedTurnSaysWhy() {
        fun failed(error: String): String =
            shown("""{"v":1,"type":"turn","id":"ses_a","title":"Fix","body":"Failed","data":{"outcome":"failed","error":""" + error + "}}")!!.text
        assertEquals("Rate limited. Try again in 30 seconds.", failed("""{"type":"provider.rate-limit","retryAfterMs":30000}"""))
        assertEquals("Rate limited. Try again in 5 minutes.", failed("""{"type":"provider.rate-limit","retryAfterMs":300000}"""))
        assertEquals("The provider didn’t accept the sign-in", failed("""{"type":"provider.auth","message":"401"}"""))
        assertEquals("Tool crashed", failed("""{"type":"tool.execution","message":"Tool crashed"}"""))
        assertEquals("Failed", failed("""{"type":"tool.execution"}"""))
    }

    @Test fun messageThisAppDoesNotKnowShowsItsTitleAndBodyWithoutActions() {
        val newer = shown(
            """{"v":2,"type":"permission","id":"per_1","title":"Fix","body":"Needs permission: shell","data":{"requestID":"per_1",
            "replySessionID":"ses_a","action":"shell","decisions":["once"]}}""",
        )!!
        assertEquals(PushShown(PushShown.Kind.Other, "Fix", "Needs permission: shell"), newer)
        assertEquals(PushShown(PushShown.Kind.Other, "OpenCode", "Something new"), shown("""{"v":1,"type":"mystery","body":"Something new"}"""))
        assertNull(shown("""{"v":1,"type":"mystery","title":"Fix"}"""))
        assertNull(shown("""{"v":1,"type":"clear","ids":["per_1"],"time":2000}"""))
    }

    @Test fun parsingIgnoresWhatIsNotAPushMessage() {
        assertNull(PushMessage.parse("not json"))
        assertNull(PushMessage.parse("""{"title":"Fix","body":"Finished","sessionID":"ses_a","status":"succeeded"}"""))
        assertNull(PushMessage.parse("""{"type":"turn"}"""))
        val clear = PushMessage.parse("""{"v":1,"type":"clear","ids":["per_1","frm_2",3],"time":2000,"later":true}""")!!
        assertEquals(listOf("per_1", "frm_2"), clear.ids)
        assertEquals(2000L, clear.time)
        assertNull(PushMessage.parse("""{"v":1,"type":"turn","sessionID":"../etc"}""")!!.sessionID)
    }

    @Test fun ledgerKeepsTheNewerOfTwoMessagesWithOneID() {
        val (first, shows) = PushLedger().message("ref:ses_a", time = 200, now = 0)
        assertTrue(shows)
        assertFalse(first.message("ref:ses_a", time = 100, now = 1).second)
        assertTrue(first.message("ref:ses_a", time = 200, now = 1).second)
        assertTrue(first.message("ref:ses_b", time = 100, now = 1).second)
    }

    @Test fun ledgerHidesAMessageThatArrivesAfterItsClear() {
        val (cleared, removes) = PushLedger().clear("ref:per_1", time = 300, now = 0)
        assertTrue(removes)
        assertFalse(cleared.message("ref:per_1", time = 200, now = 1).second)
        assertFalse(cleared.message("ref:per_1", time = 300, now = 1).second)
        assertTrue(cleared.message("ref:per_1", time = 400, now = 1).second)
    }

    @Test fun ledgerKeepsANotificationNewerThanTheClear() {
        val (shown, _) = PushLedger().message("ref:ses_a", time = 500, now = 0)
        val (after, removes) = shown.clear("ref:ses_a", time = 300, now = 1)
        assertFalse(removes)
        assertEquals(500L, after.shown["ref:ses_a"])
        assertTrue(after.clear("ref:ses_a", time = 500, now = 2).second)
    }

    @Test fun ledgerForgetsAClearAfterADay() {
        val (cleared, _) = PushLedger().clear("ref:per_1", time = 300, now = 0)
        val (later, shows) = cleared.message("ref:per_1", time = 200, now = PushLedger.KEEP_MILLISECONDS + 1)
        assertTrue(shows)
        assertTrue(later.cleared.isEmpty())
    }

    @Test fun ledgerForgettingDropsOneServerAndKeepsOthers() {
        val (shown, _) = PushLedger().message("ref_a:ses_1", time = 100, now = 0)
        val (other, _) = shown.message("ref_b:ses_1", time = 100, now = 10)
        val (cleared, _) = other.clear("ref_a:per_1", time = 200, now = 20)
        val forgotten = cleared.forgetting("ref_a")
        assertEquals(setOf("ref_b:ses_1"), forgotten.shown.keys)
        assertEquals(setOf("ref_b:ses_1"), forgotten.written.keys)
        assertTrue(forgotten.cleared.isEmpty())
        // A ref only matches its own `<ref>:` prefix, never another ref that starts with it.
        assertEquals(setOf("ref_b:ses_1"), forgotten.forgetting("ref").shown.keys)
        assertTrue(forgotten.forgetting("ref_b").shown.isEmpty())
    }

    @Test fun pushChannelsAreT3sAlertsAndSilentActivity() {
        assertEquals(SystemNotificationChannels.AGENT_ALERTS, PushNotifications.channel(PushShown.Kind.Permission))
        assertEquals(SystemNotificationChannels.AGENT_ALERTS, PushNotifications.channel(PushShown.Kind.Question))
        assertEquals(SystemNotificationChannels.AGENT_ALERTS, PushNotifications.channel(PushShown.Kind.Failed))
        assertEquals(SystemNotificationChannels.AGENT_ACTIVITY, PushNotifications.channel(PushShown.Kind.Finished))
        assertEquals(SystemNotificationChannels.AGENT_ACTIVITY, PushNotifications.channel(PushShown.Kind.Other))

        val specs = SystemNotificationChannels.specs.associateBy { it.id }
        val alerts = specs.getValue(SystemNotificationChannels.AGENT_ALERTS)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, alerts.importance)
        assertFalse(alerts.silent)
        assertEquals(R.string.system_channel_push_attention, alerts.name)
        val activity = specs.getValue(SystemNotificationChannels.AGENT_ACTIVITY)
        assertEquals(NotificationManager.IMPORTANCE_LOW, activity.importance)
        assertTrue(activity.silent)
        assertEquals(R.string.system_channel_push_finished, activity.name)
        for (legacy in listOf(
            SystemNotificationChannels.SESSIONS,
            SystemNotificationChannels.PUSH_ATTENTION,
            SystemNotificationChannels.PUSH_FINISHED,
            SystemNotificationChannels.PUSH_FAILED,
        )) {
            assertTrue("$legacy stays listed for upgrades", legacy in specs)
        }
    }

    @Test fun threadTagsKeepOneNotificationPerThread() {
        val first = PushNotifications.threadTag("ref", "ses_a", "ref:per_1")
        val second = PushNotifications.threadTag("ref", "ses_a", "ref:frm_2")
        assertEquals("ref:thread:ses_a", first)
        assertEquals(first, second)
        assertNotEquals(first, PushNotifications.threadTag("ref", "ses_b", "ref:per_3"))
        assertNotEquals(first, PushNotifications.threadTag("other", "ses_a", "ref:per_1"))
        assertEquals("ref:turn", PushNotifications.threadTag("ref", null, "ref:turn"))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PushLedgerStorageTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test fun pushSavesItsLedgerWithoutLeavingAWriteForTheMainThread() {
        val applied = mutableListOf<String>()
        val app = RuntimeEnvironment.getApplication()
        val context = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val real = app.getSharedPreferences(name, mode)
                return object : SharedPreferences by real {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = real.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun putString(key: String, value: String?): SharedPreferences.Editor {
                                editor.putString(key, value)
                                return this
                            }

                            override fun apply() {
                                applied.add(name)
                                editor.apply()
                            }
                        }
                    }
                }
            }
        }
        val clear = PushMessage.parse("""{"v":1,"type":"clear","ids":["per_1"],"time":300}""")!!
        PushNotifications.handle(context, "ref", clear)
        assertTrue(app.getSharedPreferences("push-notifications", 0).getString("ledger", null)!!.contains("ref:per_1"))
        assertEquals(emptyList<String>(), applied)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PushAutoAcceptTests {
    @get:Rule val isolation = TestIsolationRule()

    private val app = RuntimeEnvironment.getApplication()
    private val server = OpenCodeServer(url = "http://localhost:9", username = "", password = "")
    private val replies = mutableListOf<String>()
    private val message = PushMessage.parse(
        """{"v":1,"type":"permission","id":"per_1","time":1000,"sessionID":"ses_root","title":"Ship","body":"Needs permission: shell",
        "data":{"requestID":"per_1","replySessionID":"ses_child","action":"shell","resources":["git status"],"decisions":["once","reject"]}}""",
    )!!

    private fun request(id: String = "per_1", required: Boolean = false) = OpenCodePermissionRequest(
        id = id, sessionID = "ses_child", action = "shell", resources = listOf("git status"),
        metadata = if (required) mapOf("required" to OpenCodeJSONValue.Bool(true)) else null,
    )

    private fun push(read: () -> OpenCodePermissionRequest, reply: () -> Unit = {}, pushed: PushMessage = message): Boolean = withDependencies({
        this[AppContext] = app
        this[SharedStore] = SharedStore.inMemory()
        this[ExperimentalFeatures] = ExperimentalFeatures.enabling(setOf(ExperimentalFeature.autoAcceptPermissions))
        this[OpenCodeClient] = OpenCodeClient.testValue.copy(
            getPermission = { _, sessionID, requestID ->
                assertEquals("ses_child" to "per_1", sessionID to requestID)
                read()
            },
            replyPermission = { _, sessionID, requestID, decision, _ ->
                replies += "$sessionID $requestID $decision"
                reply()
            },
        )
    }) {
        shared(ServerSharedKeys.savedServers).set(listOf(server))
        val ref = SessionNotifications.shared.ref(server.persistenceID)
        PushNotifications.handle(app, ref, pushed)
        app.getSystemService(NotificationManager::class.java).activeNotifications.any {
            it.notification.extras.getString(PushNotifications.EXTRA_KEY) == "$ref:${pushed.id}"
        }
    }

    @Test fun anOrdinaryPermissionIsAcceptedWithoutANotification() {
        assertFalse(push(read = { request() }))
        assertEquals(listOf("ses_child per_1 Once"), replies)
    }

    @Test fun aRequiredPermissionShowsItsNotification() {
        assertTrue(push(read = { request(required = true) }))
        assertEquals(emptyList<String>(), replies)
    }

    @Test fun aPermissionThatCannotBeReadShowsItsNotification() {
        assertTrue(push(read = { throw OpenCodeClientError("Unreachable") }))
        assertEquals(emptyList<String>(), replies)
    }

    @Test fun anotherRequestThanThePushedOneIsNotAccepted() {
        assertTrue(push(read = { request(id = "per_2") }))
        assertEquals(emptyList<String>(), replies)
    }

    @Test fun aFailedReplyShowsTheNotification() {
        assertTrue(push(read = { request() }, reply = { throw OpenCodeClientError("Unreachable") }))
        assertEquals(listOf("ses_child per_1 Once"), replies)
    }

    @Test fun anUnexpectedReplyErrorShowsTheNotification() {
        assertTrue(push(read = { request() }, reply = { throw IllegalStateException("broken") }))
    }

    @Test fun aPermissionSettledElsewhereShowsNothing() {
        assertFalse(push(read = { request() }, reply = { throw OpenCodeClientError("Gone", statusCode = 404, requestSettled = true) }))
    }

    @Test fun aPermissionFromAnotherSessionIsNotAccepted() {
        assertTrue(push(read = { request().copy(sessionID = "ses_other") }))
        assertEquals(emptyList<String>(), replies)
    }

    @Test fun aPermissionGoneBeforeItIsReadShowsNothing() {
        assertFalse(push(read = { throw OpenCodeClientError("Gone", statusCode = 404, requestSettled = true) }))
        assertEquals(emptyList<String>(), replies)
    }

    @Test fun aNotFoundThatSettlesNothingShowsTheNotification() {
        assertTrue(push(read = { throw OpenCodeClientError("Not found", statusCode = 404) }))
        assertEquals(emptyList<String>(), replies)
    }

    private suspend fun timedAutoAccept(read: suspend () -> OpenCodePermissionRequest, reply: suspend () -> Unit) =
        PushNotifications.autoAccept(
            OpenCodeClient.testValue.copy(
                getPermission = { _, _, _ -> read() },
                replyPermission = { _, _, requestID, _, _ ->
                    replies += requestID
                    reply()
                },
            ),
            server,
            message.permission!!,
        )

    @Test fun aSlowReadGivesUpBeforeAnyReplyIsSent() = runTest {
        assertEquals(PushNotifications.AutoAcceptOutcome.Failed, timedAutoAccept(read = { awaitCancellation() }, reply = {}))
        assertEquals(4_000L, testScheduler.currentTime)
        assertEquals(emptyList<String>(), replies)
    }

    @Test fun theReplyKeepsItsShareOfTheBudgetAfterASlowRead() = runTest {
        val slowRead: suspend () -> OpenCodePermissionRequest = { delay(3_900); request() }
        assertEquals(PushNotifications.AutoAcceptOutcome.Accepted, timedAutoAccept(slowRead) { delay(5_000) })
        val started = testScheduler.currentTime
        assertEquals(PushNotifications.AutoAcceptOutcome.Failed, timedAutoAccept(slowRead) { awaitCancellation() })
        assertEquals(9_000L, testScheduler.currentTime - started)
    }

    @Test fun aMessageOfAnUnknownVersionIsNotAccepted() {
        assertTrue(push(read = { request() }, pushed = message.copy(version = 2)))
        assertEquals(emptyList<String>(), replies)
    }
}
