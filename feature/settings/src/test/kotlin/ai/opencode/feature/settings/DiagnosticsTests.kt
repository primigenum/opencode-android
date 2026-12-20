package ai.opencode.feature.settings

import ai.opencode.core.dependencies.DateClient
import ai.opencode.core.dependencies.PasteboardClient
import ai.opencode.core.dependencies.UuidClient
import ai.opencode.core.diagnostics.DiagnosticsRecorder
import ai.opencode.core.diagnostics.ProblemReportBundle
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.SharedStore
import ai.opencode.core.store.TestStore
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.devtools.DevToolsClient
import ai.opencode.feature.settings.SettingsFeature.Action
import ai.opencode.feature.settings.SettingsFeature.State
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.time.Instant

/**
 * Settings › Diagnostics: it loads the last telling `AppLog` lines and timeline events when the
 * page opens, copies them, and shares the existing report bundle without Developer Mode.
 */
class DiagnosticsTests {
    @get:Rule val isolation = TestIsolationRule()

    private val sendLine = "2026-12-03T10:15:30Z info send: prompt chars=12 dictated=true status=ok ms=34"
    private val streamLine = "2026-12-03T10:15:31Z info stream: sse_connected"
    private val networkLine = "2026-12-03T10:15:32Z error network: request failed status=502"

    @Test fun openingThePageLoadsAnExplicitEmptyState() = runTest {
        val shared = SettingsTestShared()
        val store = TestStore(State(), SettingsFeature(), this) {
            this[SharedStore] = shared.store
            this[DiagnosticsRecorder] = DiagnosticsRecorder(enabled = false)
        }
        store.send(Action.PagePushed(SettingsPage.Diagnostics)) {
            it.copy(path = listOf(SettingsPage.Diagnostics))
        }
        store.receive(Action.DiagnosticsLoaded(emptyList(), emptyList(), DictationEngine.system)) {
            it.copy(diagnostics = it.diagnostics.copy(loaded = true))
        }
        assertTrue(store.state.diagnostics.loaded)
        assertTrue(store.state.diagnostics.appLog.isEmpty())
        assertTrue(store.state.diagnostics.events.isEmpty())
        store.finish()
    }

    @Test fun thePageListsOnlyItsLogCategoriesAndLoadsTheTimeline() = runTest {
        val shared = SettingsTestShared()
        shared.set(SharedKeys.dictation, true)
        shared.set(SharedKeys.dictationServerURL, "https://stt.example")
        val instant = Instant.parse("2026-12-03T10:15:30Z")
        val recorder = DiagnosticsRecorder(enabled = true, monotonicNow = { 42.0 }, wallNow = { instant })
        recorder.recordMark("dictation_start", sessionID = null)
        val events = recorder.snapshot()
        val lines = listOf(sendLine, streamLine, networkLine)
        val listed = listOf(sendLine, networkLine)
        val store = TestStore(State(), SettingsFeature(), this) {
            this[SharedStore] = shared.store
            this[DiagnosticsRecorder] = recorder
            this[DevToolsClient] = DevToolsClient(appLog = { lines })
        }
        store.send(Action.PagePushed(SettingsPage.Diagnostics)) {
            it.copy(path = listOf(SettingsPage.Diagnostics))
        }
        store.receive(Action.DiagnosticsLoaded(listed, events, DictationEngine.parla)) {
            it.copy(diagnostics = it.diagnostics.copy(loaded = true, appLog = listed, events = events, engine = DictationEngine.parla))
        }
        assertEquals(listed, store.state.diagnostics.appLog)
        assertEquals(events, store.state.diagnostics.events)
        assertEquals("10:15:30 mark dictation_start", events.single().diagnosticsLine())
        assertFalse("The dictation server's URL stays out of the page", store.state.toString().contains("stt.example"))
        store.finish()
    }

    @Test fun theEngineFollowsTheDictationSettings() = runTest {
        val shared = SettingsTestShared()

        suspend fun load(dictation: Boolean, url: String, expected: DictationEngine) {
            shared.set(SharedKeys.dictation, dictation)
            shared.set(SharedKeys.dictationServerURL, url)
            val store = TestStore(State(), SettingsFeature(), this) {
                this[SharedStore] = shared.store
                this[DiagnosticsRecorder] = DiagnosticsRecorder(enabled = false)
            }
            store.send(Action.PagePushed(SettingsPage.Diagnostics)) {
                it.copy(path = listOf(SettingsPage.Diagnostics))
            }
            val loaded = Action.DiagnosticsLoaded(emptyList(), emptyList(), expected)
            store.receive(loaded) {
                it.copy(diagnostics = it.diagnostics.copy(loaded = true, appLog = loaded.appLog, events = loaded.events, engine = loaded.engine))
            }
            assertEquals(expected, store.state.diagnostics.engine)
            store.finish()
        }

        load(dictation = true, url = "", expected = DictationEngine.system)
        load(dictation = true, url = "https://stt.example", expected = DictationEngine.parla)
        load(dictation = false, url = "https://stt.example", expected = DictationEngine.off)
    }

    @Test fun copyingWritesTheListingToThePasteboard() = runTest {
        val shared = SettingsTestShared()
        val copied = Locked<String?>(null)
        val store = TestStore(State(), SettingsFeature(), this) {
            this[SharedStore] = shared.store
            this[DiagnosticsRecorder] = DiagnosticsRecorder(enabled = false)
            this[DevToolsClient] = DevToolsClient(appLog = { listOf(sendLine) })
            this[PasteboardClient] = PasteboardClient(
                setURL = { throw AssertionError("Unused") },
                setString = { copied.set(it) },
            )
        }
        store.send(Action.PagePushed(SettingsPage.Diagnostics)) {
            it.copy(path = listOf(SettingsPage.Diagnostics))
        }
        store.receive(Action.DiagnosticsLoaded(listOf(sendLine), emptyList(), DictationEngine.system)) {
            it.copy(diagnostics = it.diagnostics.copy(loaded = true, appLog = listOf(sendLine)))
        }
        store.send(Action.DiagnosticsCopyTapped) {
            it.copy(diagnostics = it.diagnostics.copy(message = "Copied"))
        }
        store.finish()
        val text = copied.value ?: error("Nothing was copied")
        assertTrue(text.startsWith("Diagnostics"))
        assertTrue(text.contains("Dictation Engine: System"))
        assertTrue(text.contains("App Log"))
        assertTrue(text.contains(sendLine))
        assertTrue(text.contains("No recorded events."))
    }

    @Test fun sharingBuildsAndHandsTheBundleToTheSystem() = runTest {
        val shared = SettingsTestShared()
        val bundles = Locked(listOf<ProblemReportBundle>())
        val sharedFiles = Locked(listOf<Pair<File, String>>())
        val file = File("opencode-diagnostics.zip")
        val store = TestStore(State(), SettingsFeature(), this) {
            this[SharedStore] = shared.store
            this[DiagnosticsRecorder] = DiagnosticsRecorder(enabled = false)
            this[DevToolsClient] = DevToolsClient(
                appLog = { listOf(sendLine) },
                writeBundle = { bundle -> bundles.update { it + bundle }; file },
                shareFile = { written, mimeType -> sharedFiles.update { it + (written to mimeType) } },
            )
            this[DateClient] = DateClient.constant(Instant.parse("2026-12-03T10:15:30Z"))
            this[UuidClient] = UuidClient.incrementing()
        }
        store.send(Action.DiagnosticsShareTapped) {
            it.copy(diagnostics = it.diagnostics.copy(isExporting = true, message = null))
        }
        store.receive(Action.DiagnosticsExported(null)) {
            it.copy(diagnostics = it.diagnostics.copy(isExporting = false))
        }
        assertEquals(1, bundles.value.size)
        assertEquals("Settings › Diagnostics", bundles.value.single().report.context.screen)
        assertEquals(listOf(file to "application/zip"), sharedFiles.value)
        store.finish()
    }

    @Test fun aFailedShareStopsExportingAndSaysWhy() = runTest {
        val shared = SettingsTestShared()
        val store = TestStore(State(), SettingsFeature(), this) {
            this[SharedStore] = shared.store
            this[DiagnosticsRecorder] = DiagnosticsRecorder(enabled = false)
            this[DevToolsClient] = DevToolsClient(writeBundle = { error("No cache") })
            this[DateClient] = DateClient.constant(Instant.parse("2026-12-03T10:15:30Z"))
            this[UuidClient] = UuidClient.incrementing()
        }
        store.send(Action.DiagnosticsShareTapped) {
            it.copy(diagnostics = it.diagnostics.copy(isExporting = true))
        }
        store.receive(Action.DiagnosticsExported("IllegalStateException")) {
            it.copy(diagnostics = it.diagnostics.copy(isExporting = false, message = "Couldn’t create the diagnostics file."))
        }
        assertEquals("Couldn’t create the diagnostics file.", store.state.diagnostics.message)
        store.finish()
    }

    @Test fun sharingNeverAttachesVoiceExcerpts() = runTest {
        val shared = SettingsTestShared()
        val excerpt = "excerpto-privado-123"
        val instant = Instant.parse("2026-12-03T10:15:30Z")
        val recorder = DiagnosticsRecorder(enabled = true, monotonicNow = { 42.0 }, wallNow = { instant })
        recorder.setIncludesTranscripts(true)
        recorder.recordVoice("voice_turn", sessionID = null, excerpt = excerpt)
        assertEquals("The fixture carries the excerpt", excerpt, recorder.snapshot().single().excerpt)
        val bundles = Locked(listOf<ProblemReportBundle>())
        val store = TestStore(State(), SettingsFeature(), this) {
            this[SharedStore] = shared.store
            this[DiagnosticsRecorder] = recorder
            this[DevToolsClient] = DevToolsClient(
                writeBundle = { bundle -> bundles.update { it + bundle }; File("opencode-diagnostics.zip") },
            )
            this[DateClient] = DateClient.constant(instant)
            this[UuidClient] = UuidClient.incrementing()
        }
        store.send(Action.DiagnosticsShareTapped) {
            it.copy(diagnostics = it.diagnostics.copy(isExporting = true, message = null))
        }
        store.receive(Action.DiagnosticsExported(null)) {
            it.copy(diagnostics = it.diagnostics.copy(isExporting = false))
        }
        val bundle = bundles.value.single()
        val timelineText = bundle.files.getValue(ProblemReportBundle.File.TIMELINE_TEXT).decodeToString()
        val timelineJSON = bundle.files.getValue(ProblemReportBundle.File.TIMELINE_JSON).decodeToString()
        assertFalse("timeline.txt carries voice excerpts", timelineText.contains(excerpt))
        assertFalse("timeline.json carries voice excerpts", timelineJSON.contains(excerpt))
        assertFalse("The report's highlights carry voice excerpts", bundle.report.highlights.toString().contains(excerpt))
        store.finish()
    }

    @Test fun theLogListingKeepsTheLastTwentyLines() {
        val lines = (1..25).map { index -> "2026-12-03T10:15:30Z info send: prompt chars=$index" }
        val listed = diagnosticsLogLines(lines)
        assertEquals(DIAGNOSTICS_LISTING_LINES, listed.size)
        assertEquals(lines.takeLast(DIAGNOSTICS_LISTING_LINES), listed)
        assertEquals(lines.drop(5), listed)
    }

    @Test fun theCopiedTextNeverIncludesTheDictationServerURL() {
        val shared = SettingsTestShared()
        shared.set(SharedKeys.dictation, true)
        shared.set(SharedKeys.dictationServerURL, "https://stt.example")
        val engine = shared.read { currentDictationEngine() }
        assertEquals(DictationEngine.parla, engine)
        val state = DiagnosticsPageState(loaded = true, appLog = listOf(sendLine), engine = engine)
        val text = shared.read { state.copyText() }
        assertFalse(text.contains("stt.example"))
    }

    @Test fun voiceDictationErrorsStayInTheListingAndCopyWithoutLeakingTheServerURL() {
        val shared = SettingsTestShared()
        shared.set(SharedKeys.dictation, true)
        shared.set(SharedKeys.dictationServerURL, "https://stt.example/private-path")
        val noSpeechLine = "2026-12-03T10:15:30Z notice voice: dictation_error kind=no_speech"
        val networkLine = "2026-12-03T10:15:31Z error voice: dictation_error kind=network"
        val listed = diagnosticsLogLines(listOf(sendLine, streamLine, noSpeechLine, networkLine))
        assertTrue(listed.contains(noSpeechLine))
        assertTrue(listed.contains(networkLine))
        val state = DiagnosticsPageState(loaded = true, appLog = listed, engine = shared.read { currentDictationEngine() })
        val text = shared.read { state.copyText() }
        assertTrue(text.contains(noSpeechLine))
        assertTrue(text.contains(networkLine))
        assertFalse("The diagnostics copy never carries the dictation server URL", text.contains("stt.example"))
        assertFalse("The diagnostics copy never carries the dictation server path", text.contains("private-path"))
    }

    @Test fun theCopiedTextCarriesTheAppVersion() {
        val state = DiagnosticsPageState(loaded = true, appLog = listOf(sendLine), engine = DictationEngine.system)
        val version = AppVersion.current.displayLabel
        val lines = state.copyText().lines()
        assertEquals("The second line is the app version", version, lines[1])
        assertEquals("The version appears once", 1, lines.count { it == version })
    }
}
