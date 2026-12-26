package ai.opencode.feature.settings

import ai.opencode.core.diagnostics.DiagnosticsEvent
import ai.opencode.core.log.AppLog
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.shared
import ai.opencode.core.strings.localized
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Which recognizer dictation would use now; the server's URL never leaves the settings field. */
enum class DictationEngine {
    parla,
    system,
    off,
    ;

    /** The row's value. */
    val label: String
        get() = when (this) {
            parla -> localized(R.string.settings_diagnostics_engine_parla)
            system -> localized(R.string.settings_diagnostics_engine_system)
            off -> localized(R.string.settings_diagnostics_engine_off)
        }
}

/** Settings › Diagnostics: the last few log lines and timeline events, loaded when the page opens. */
data class DiagnosticsPageState(
    val loaded: Boolean = false,
    val appLog: List<String> = emptyList(),
    val events: List<DiagnosticsEvent> = emptyList(),
    val engine: DictationEngine = DictationEngine.system,
    val isExporting: Boolean = false,
    /** A transient confirmation or “Couldn’t …” error, shown under the page's actions. */
    val message: String? = null,
)

/** How many recent lines each listing shows. */
const val DIAGNOSTICS_LISTING_LINES = 20

/** What dictation would use now: Parla with a server, Android's recognizer otherwise, unless it's off. */
fun currentDictationEngine(): DictationEngine = when {
    !shared(SharedKeys.dictation).value -> DictationEngine.off
    shared(SharedKeys.dictationServerURL).value.trim().isNotEmpty() -> DictationEngine.parla
    else -> DictationEngine.system
}

/** The categories this page lists, named by `AppLog`'s own loggers. */
private val diagnosticsLogCategories =
    listOf(AppLog.send.category, AppLog.network.category, AppLog.voice.category, AppLog.app.category)

/** The last [DIAGNOSTICS_LISTING_LINES] `send`, `network`, `voice` and `app` lines, oldest first. */
fun diagnosticsLogLines(lines: List<String>): List<String> =
    lines.filter { line -> diagnosticsLogCategories.any { line.contains(" $it: ") } }.takeLast(DIAGNOSTICS_LISTING_LINES)

private val diagnosticsTime: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneOffset.UTC)

/** One timeline event as the page and the clipboard show it: hour, type, name and state. */
fun DiagnosticsEvent.diagnosticsLine(): String {
    val state = listOfNotNull(
        statusCode?.let { "status=$it" },
        errorCategory?.let { "error=${it.description}" },
        durationMilliseconds?.let { String.format(Locale.ROOT, "%.0fms", it) },
    ).joinToString(" ")
    return "${diagnosticsTime.format(wallDate)} ${kind.rawValue} $name" + if (state.isEmpty()) "" else " $state"
}

/** Everything the page lists as plain text, for the clipboard: timings, counts and statuses only. */
fun DiagnosticsPageState.copyText(): String = buildString {
    appendLine(localized(R.string.settings_diagnostics_title))
    appendLine(AppVersion.current.displayLabel)
    appendLine("${localized(R.string.settings_diagnostics_engine_title)}: ${engine.label}")
    appendLine()
    appendLine(localized(R.string.settings_diagnostics_log_header))
    if (appLog.isEmpty()) appendLine(localized(R.string.settings_diagnostics_log_empty)) else appLog.forEach(::appendLine)
    appendLine()
    appendLine(localized(R.string.settings_diagnostics_events_header))
    if (events.isEmpty()) {
        appendLine(localized(R.string.settings_diagnostics_events_empty))
    } else {
        events.forEach { appendLine(it.diagnosticsLine()) }
    }
}
