package ai.opencode.feature.system.liveactivity

import ai.opencode.core.testing.TestIsolationRule
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DictationLiveActivityTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test fun theStopIntentSendsItsCommand() = runTest {
        val context = RuntimeEnvironment.getApplication()
        // The manifest's receiver, registered here (library unit tests don't merge manifests).
        val receiver = LiveActivityActionReceiver()
        context.registerReceiver(
            receiver,
            IntentFilter(LiveActivityActionReceiver.ACTION_STOP_DICTATION),
            Context.RECEIVER_NOT_EXPORTED,
        )
        try {
            val command = async(start = CoroutineStart.UNDISPATCHED) { LiveActivityCommands.dictation.stream().first() }
            runCurrent()
            context.sendBroadcast(Intent(LiveActivityActionReceiver.ACTION_STOP_DICTATION).setPackage(context.packageName))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(DictationCommand.Stop, command.await())
        } finally {
            context.unregisterReceiver(receiver)
        }
    }

    @Test fun theCancelIntentSendsItsRecording() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val cancel = LiveActivityActionReceiver.cancelDictation(context, 7)
        val saved = shadowOf(cancel).savedIntent
        assertNotNull(saved)
        assertEquals(LiveActivityActionReceiver.ACTION_CANCEL_DICTATION, saved.action)
        assertEquals(7, saved.getIntExtra("recording", -1))

        val receiver = LiveActivityActionReceiver()
        context.registerReceiver(
            receiver,
            IntentFilter(LiveActivityActionReceiver.ACTION_CANCEL_DICTATION),
            Context.RECEIVER_NOT_EXPORTED,
        )
        try {
            val command = async(start = CoroutineStart.UNDISPATCHED) { LiveActivityCommands.dictation.stream().first() }
            runCurrent()
            context.sendBroadcast(
                Intent(LiveActivityActionReceiver.ACTION_CANCEL_DICTATION)
                    .setPackage(context.packageName)
                    .putExtra("recording", 7),
            )
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(DictationCommand.CancelSending(7), command.await())
        } finally {
            context.unregisterReceiver(receiver)
        }
    }
}
