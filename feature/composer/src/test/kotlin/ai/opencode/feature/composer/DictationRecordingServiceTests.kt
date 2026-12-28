package ai.opencode.feature.composer

import ai.opencode.core.testing.TestIsolationRule
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The dictation foreground service's sending state: it stays up for a delivery job with a
 * notification that names the session and offers Cancel, updates for a newer job, and stops on
 * Stop.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DictationRecordingServiceTests {
    @get:Rule val isolation = TestIsolationRule()

    @Before fun resetService() {
        DictationRecordingService.resetRunningForTests()
    }

    @Test fun aSendingJobStartsTheServiceWithItsNotificationAndCancel() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val appShadow = shadowOf(app)
        appShadow.grantPermissions(Manifest.permission.RECORD_AUDIO)

        DictationRecordingService.update(app, DictationServiceState.Sending("First", 7))
        val started = requireNotNull(appShadow.nextStartedService)
        val controller = Robolectric.buildService(DictationRecordingService::class.java, started).create()
        val service = controller.get()
        service.onStartCommand(started, 0, 1)

        val serviceShadow = shadowOf(service)
        assertEquals(4102, serviceShadow.lastForegroundNotificationId)
        val first = requireNotNull(serviceShadow.lastForegroundNotification)
        assertEquals("First", first.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(
            app.getString(R.string.composer_request_sending_description),
            first.extras.getCharSequence(Notification.EXTRA_TEXT).toString(),
        )
        val cancel = first.actions.single()
        assertEquals(app.getString(android.R.string.cancel), cancel.title.toString())
        val cancelIntent = shadowOf(cancel.actionIntent).savedIntent
        assertEquals("ai.opencode.dictation.CANCEL", cancelIntent.action)
        assertEquals(7, cancelIntent.getIntExtra("ai.opencode.dictation.RECORDING", -1))
        assertNotNull(cancelIntent.component)

        val delivered = async(start = CoroutineStart.UNDISPATCHED) { DictationServiceCommands.cancels.first() }
        service.onStartCommand(cancelIntent, 0, 2)
        assertEquals(7, withTimeout(5_000) { delivered.await() })
        // Cancel asks Home to discard the job; the service stays up until Home clears the state.
        assertFalse(serviceShadow.isStoppedBySelf)

        DictationRecordingService.update(app, DictationServiceState.Sending("Second", 8))
        val updatedIntent = requireNotNull(appShadow.nextStartedService)
        service.onStartCommand(updatedIntent, 0, 3)
        val manager = shadowOf(app.getSystemService(NotificationManager::class.java))
        val second = requireNotNull(manager.getNotification(4102))
        assertEquals("Second", second.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        val secondCancel = shadowOf(second.actions.single().actionIntent).savedIntent
        assertEquals(8, secondCancel.getIntExtra("ai.opencode.dictation.RECORDING", -1))

        DictationRecordingService.stop(app)
        val stopIntent = requireNotNull(appShadow.nextStartedService)
        service.onStartCommand(stopIntent, 0, 4)
        assertTrue(serviceShadow.isForegroundStopped)
        assertTrue(serviceShadow.isStoppedBySelf)
    }

    /** A new recording over an in-flight delivery job replaces the sending notification, Cancel included. */
    @Test fun switchingFromSendingToRecordingReplacesTheSendingNotification() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val appShadow = shadowOf(app)
        appShadow.grantPermissions(Manifest.permission.RECORD_AUDIO)
        val manager = shadowOf(app.getSystemService(NotificationManager::class.java))

        DictationRecordingService.update(app, DictationServiceState.Sending("First", 7))
        val sendingIntent = requireNotNull(appShadow.nextStartedService)
        val controller = Robolectric.buildService(DictationRecordingService::class.java, sendingIntent).create()
        val service = controller.get()
        service.onStartCommand(sendingIntent, 0, 1)
        requireNotNull(manager.getNotification(4102)).let { sending ->
            assertEquals("First", sending.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertEquals(app.getString(android.R.string.cancel), sending.actions.single().title.toString())
        }

        DictationRecordingService.update(app, DictationServiceState.Recording)
        val recordingIntent = requireNotNull(appShadow.nextStartedService)
        service.onStartCommand(recordingIntent, 0, 2)

        val recording = requireNotNull(manager.getNotification(4102))
        assertEquals("OpenCode", recording.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(
            app.getString(R.string.composer_dictation_notification_text),
            recording.extras.getCharSequence(Notification.EXTRA_TEXT).toString(),
        )
        assertTrue("a recording notification has no Cancel action", recording.actions.isNullOrEmpty())
        assertFalse(shadowOf(service).isStoppedBySelf)
    }

    /** A fresh recording start still adopts the recording Live Update notification already posted. */
    @Test fun aRecordingStartReusesTheLiveUpdateNotificationWhenNotSending() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val appShadow = shadowOf(app)
        appShadow.grantPermissions(Manifest.permission.RECORD_AUDIO)
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel("dictation", "Dictation", NotificationManager.IMPORTANCE_DEFAULT),
        )
        val live = Notification.Builder(app, "dictation")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Live recording")
            .build()
        manager.notify(4102, live)

        DictationRecordingService.update(app, DictationServiceState.Recording)
        val started = requireNotNull(appShadow.nextStartedService)
        val controller = Robolectric.buildService(DictationRecordingService::class.java, started).create()
        val service = controller.get()
        service.onStartCommand(started, 0, 1)

        val foreground = requireNotNull(shadowOf(service).lastForegroundNotification)
        assertEquals("Live recording", foreground.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
    }
}
