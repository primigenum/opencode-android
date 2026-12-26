package ai.opencode.feature.system.notifications

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.withDependencies
import ai.opencode.core.sharing.SharedStore
import ai.opencode.core.testing.TestIsolationRule
import android.app.NotificationManager
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PushChannelAndTagTests {
    @get:Rule val isolation = TestIsolationRule()

    private val app: Context = RuntimeEnvironment.getApplication()
    private val manager get() = app.getSystemService(NotificationManager::class.java)!!

    private fun <R> withPush(block: () -> R): R = withDependencies({
        this[AppContext] = app
        this[SharedStore] = SharedStore.inMemory()
    }, block)

    private fun <R> withVisible(sessionID: String?, block: () -> R): R {
        val previous = SessionNotifications.shared.visibleSessionID
        SessionNotifications.shared.visibleSessionID = sessionID
        try {
            return block()
        } finally {
            SessionNotifications.shared.visibleSessionID = previous
        }
    }

    private fun handle(ref: String, json: String) {
        PushNotifications.handle(app, ref, PushMessage.parse(json)!!)
    }

    private fun permission(id: String, sessionID: String, directory: String = "/work/app"): String =
        """{"v":1,"type":"permission","id":"$id","time":1000,"sessionID":"$sessionID","directory":"$directory","title":"Fix login",
        "data":{"requestID":"$id","replySessionID":"$sessionID","action":"edit","resources":["README.md"],"decisions":["once","reject"]}}"""

    private fun finished(id: String, sessionID: String, directory: String = "/work/app"): String =
        """{"v":1,"type":"turn","id":"$id","time":2000,"sessionID":"$sessionID","directory":"$directory","title":"Fix login",
        "data":{"outcome":"succeeded","text":"All done"}}"""

    private fun children() = manager.activeNotifications.filter { it.id == SessionPushNotifications.NOTIFICATION_ID }

    @Test fun pushUsesT3ChannelsAndThreadTags() = withPush {
        withVisible(null) {
            handle("ref_a", permission("per_1", "ses_a", "/work/a"))
            val permissionShown = children().single()
            assertEquals("ref_a:thread:ses_a", permissionShown.tag)
            assertEquals("ref_a:per_1", permissionShown.notification.extras.getString(PushNotifications.EXTRA_KEY))
            assertEquals(SystemNotificationChannels.AGENT_ALERTS, permissionShown.notification.channelId)

            val alertsChannel = manager.getNotificationChannel(SystemNotificationChannels.AGENT_ALERTS)!!
            assertEquals(NotificationManager.IMPORTANCE_HIGH, alertsChannel.importance)
            assertEquals("Needs You", alertsChannel.name)
            val activityChannel = manager.getNotificationChannel(SystemNotificationChannels.AGENT_ACTIVITY)!!
            assertEquals(NotificationManager.IMPORTANCE_LOW, activityChannel.importance)
            assertEquals("Finished", activityChannel.name)
            assertTrue(activityChannel.sound == null)
            assertFalse(activityChannel.shouldVibrate())
            assertNotNull(manager.getNotificationChannel(SystemNotificationChannels.PUSH_ATTENTION))

            handle("ref_a", finished("trn_1", "ses_b", "/work/b"))
            val finishedShown = children().single { it.tag == "ref_a:thread:ses_b" }
            assertEquals(SystemNotificationChannels.AGENT_ACTIVITY, finishedShown.notification.channelId)
        }
    }

    @Test fun aThreadReplacesItsOwnNotificationAndAnotherThreadStays() = withPush {
        withVisible(null) {
            handle("ref_a", permission("per_1", "ses_a"))
            handle("ref_a", finished("trn_2", "ses_a"))
            assertEquals(listOf("ref_a:thread:ses_a"), children().map { it.tag })
            assertEquals(
                "ref_a:trn_2",
                children().single().notification.extras.getString(PushNotifications.EXTRA_KEY),
            )

            handle("ref_a", finished("trn_3", "ses_b"))
            assertEquals(setOf("ref_a:thread:ses_a", "ref_a:thread:ses_b"), children().map { it.tag }.toSet())
            val summary = manager.activeNotifications.single { it.id == PushNotifications.SUMMARY_ID }
            assertEquals("ref_a:/work/app", summary.tag)

            // A clear names the ledger key; it still finds the notification whose tag is the thread's.
            handle("ref_a", """{"v":1,"type":"clear","ids":["trn_2"],"time":3000}""")
            assertEquals(listOf("ref_a:thread:ses_b"), children().map { it.tag })
        }
    }

    @Test fun theThreadOnScreenDoesNotNotify() = withPush {
        withVisible("ses_a") {
            handle("ref_a", finished("trn_a", "ses_a"))
            assertTrue(children().isEmpty())
            handle("ref_a", finished("trn_b", "ses_b"))
            assertEquals(listOf("ref_a:thread:ses_b"), children().map { it.tag })
        }
    }

    @Test fun removingAServerClearsItsNotificationsSummaryAndLedger() = withPush {
        withVisible(null) {
            handle("ref_a", permission("per_1", "ses_a"))
            handle("ref_a", finished("trn_2", "ses_b"))
            assertNotNull(manager.activeNotifications.firstOrNull { it.id == PushNotifications.SUMMARY_ID && it.tag == "ref_a:/work/app" })
            handle("ref_b", finished("trn_3", "ses_b", "/work/other"))

            SessionPushNotifications.removeServer(app, "ref_a")

            val active = manager.activeNotifications
            assertTrue(active.none { it.tag?.startsWith("ref_a:") == true })
            assertNull(active.firstOrNull { it.id == PushNotifications.SUMMARY_ID })
            assertEquals(listOf("ref_b:thread:ses_b"), children().map { it.tag })
            val ledger = app.getSharedPreferences("push-notifications", Context.MODE_PRIVATE).getString("ledger", null)!!
            assertFalse(ledger.contains("ref_a:"))
            assertTrue(ledger.contains("ref_b:trn_3"))
        }
    }
}
