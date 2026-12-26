package ai.opencode.app

import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.shared
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.voice.VoiceSharedKeys
import ai.opencode.feature.voice.VoiceTranscriptRecord
import ai.opencode.feature.voice.voiceServerID
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.ServerSharedKeys
import ai.opencode.server.model.ModelVisibility
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.time.Instant

class A3CleanupVerificationTests {
    @get:Rule val isolation = TestIsolationRule()
    private val shared = AppTestShared()

    @Test
    fun unpairingClearsEveryServerScopedDrawerKey() = runTest {
        val server = OpenCodeServer(url = "https://saved.example", username = "kit", password = "test")
        val other = OpenCodeServer(url = "https://other.example", username = "kit", password = "test")
        val kept = "${server.persistenceID}|ses_kept"
        val dropped = "${other.persistenceID}|ses_dropped"
        shared.run {
            shared(ServerSharedKeys.savedServers).set(listOf(server, other))
            shared(SharedKeys.pinnedSessionKeys).set(listOf(kept, dropped))
            shared(SharedKeys.openSessionKeys).set(listOf(kept, dropped))
            shared(SharedKeys.hiddenSessionKeys).set(setOf(kept, dropped))
            shared(SharedKeys.manuallyUnreadSessionKeys).set(setOf(kept, dropped))
            shared(SharedKeys.sessionReadDates).set(mapOf(kept to Instant.EPOCH, dropped to Instant.EPOCH))
            shared(SharedKeys.initializedInboxServerIDs).set(setOf(server.persistenceID, other.persistenceID))
            shared(SharedKeys.sessionListHiddenServerIDs).set(setOf(server.persistenceID, other.persistenceID))
        }
        val effects = detachedScope(coroutineContext)
        val store = shared.appStore(shared.appState(), effects)
        store.send(AppFeature.Action.ServerDeleted(other))
        store.finish()
        effects.skipInFlightEffects()
        shared.run {
            assertEquals("pins", listOf(kept), shared(SharedKeys.pinnedSessionKeys).value)
            assertEquals("open sessions", listOf(kept), shared(SharedKeys.openSessionKeys).value)
            assertEquals("hidden sessions", setOf(kept), shared(SharedKeys.hiddenSessionKeys).value)
            assertEquals("unread sessions", setOf(kept), shared(SharedKeys.manuallyUnreadSessionKeys).value)
            assertEquals("read dates", setOf(kept), shared(SharedKeys.sessionReadDates).value.keys)
            assertEquals("inbox init", setOf(server.persistenceID), shared(SharedKeys.initializedInboxServerIDs).value)
            assertEquals("hidden servers", setOf(server.persistenceID), shared(SharedKeys.sessionListHiddenServerIDs).value)
        }
    }

    @Test
    fun unpairingClearsVoiceStateAndCachesKeyedToTheServer() = runTest {
        val server = OpenCodeServer(url = "https://voice.example", username = "kit", password = "test")
        val other = OpenCodeServer(url = "https://keep.example", username = "kit", password = "test")
        val record = VoiceTranscriptRecord(Instant.EPOCH, emptyList(), listOf("user: hello"))
        val voiceKey = voiceServerID(server)
        val otherVoiceKey = voiceServerID(other)
        shared.run {
            shared(ServerSharedKeys.savedServers).set(listOf(server, other))
            shared(VoiceSharedKeys.voiceTranscripts).set(
                mapOf("${server.id}:ses_voice" to record, "${other.id}:ses_keep" to record),
            )
            shared(VoiceSharedKeys.voiceDelegatorSessionIDs).set(mapOf(voiceKey to "ses_voice", otherVoiceKey to "ses_keep"))
            shared(ModelVisibility.modelVisibilityByServer).set(
                mapOf(
                    server.persistenceID to ModelVisibility(hiddenModelIDs = setOf("model-1")),
                    other.persistenceID to ModelVisibility(hiddenModelIDs = setOf("model-2")),
                ),
            )
        }
        val effects = detachedScope(coroutineContext)
        val store = shared.appStore(shared.appState(), effects)
        store.send(AppFeature.Action.ServerDeleted(server))
        store.finish()
        effects.skipInFlightEffects()
        shared.run {
            val leftover = listOfNotNull(
                shared(VoiceSharedKeys.voiceTranscripts).value.keys
                    .firstOrNull { it.startsWith("${server.id}:") }
                    ?.let { "voice transcripts: $it" },
                voiceKey.takeIf { it in shared(VoiceSharedKeys.voiceDelegatorSessionIDs).value }
                    ?.let { "voice delegator cache: $it" },
                server.persistenceID.takeIf { it in shared(ModelVisibility.modelVisibilityByServer).value }
                    ?.let { "model visibility: $it" },
            )
            assertEquals("state of the removed server stays on disk", emptyList<String>(), leftover)
            assertEquals(
                "another server's voice transcript survives",
                setOf("${other.id}:ses_keep"),
                shared(VoiceSharedKeys.voiceTranscripts).value.keys,
            )
            assertEquals(
                "another server's voice delegator cache survives",
                mapOf(otherVoiceKey to "ses_keep"),
                shared(VoiceSharedKeys.voiceDelegatorSessionIDs).value,
            )
            assertEquals(
                "another server's model visibility survives",
                setOf(other.persistenceID),
                shared(ModelVisibility.modelVisibilityByServer).value.keys,
            )
        }
    }

    @Test
    fun unpairingAnAddressWithoutPortKeepsASameHostWithPortServersVoiceTranscripts() = runTest {
        val plain = OpenCodeServer(url = "https://voice.example", username = "kit", password = "test")
        val ported = OpenCodeServer(url = "https://voice.example:49374", username = "kit", password = "test")
        val record = VoiceTranscriptRecord(Instant.EPOCH, emptyList(), listOf("user: hello"))
        shared.run {
            shared(ServerSharedKeys.savedServers).set(listOf(plain, ported))
            shared(VoiceSharedKeys.voiceTranscripts).set(
                mapOf("${plain.id}:ses_plain" to record, "${ported.id}:ses_ported" to record),
            )
        }
        val effects = detachedScope(coroutineContext)
        val store = shared.appStore(shared.appState(), effects)
        store.send(AppFeature.Action.ServerDeleted(plain))
        store.finish()
        effects.skipInFlightEffects()
        shared.run {
            assertEquals(
                "another server on the same host with a port keeps its voice transcripts",
                setOf("${ported.id}:ses_ported"),
                shared(VoiceSharedKeys.voiceTranscripts).value.keys,
            )
        }
    }
}
