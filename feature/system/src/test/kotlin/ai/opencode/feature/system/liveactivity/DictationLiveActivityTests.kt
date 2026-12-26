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
}
