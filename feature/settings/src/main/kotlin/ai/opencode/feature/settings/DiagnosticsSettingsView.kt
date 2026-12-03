package ai.opencode.feature.settings

import ai.opencode.core.store.observe
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/**
 * Settings › Diagnostics, reachable without Developer Mode: the app's version, what dictation would
 * use, the last telling `AppLog` lines and timeline events, and the two actions. It never records
 * or shows conversation text or the dictation server's address.
 */
@Composable
fun DiagnosticsSettingsView(store: SettingsStore) {
    val diagnostics by store.observe { it.diagnostics }
    val message = diagnostics.message
    val statusHeader = stringResource(R.string.settings_diagnostics_status_header)
    val logHeader = stringResource(R.string.settings_diagnostics_log_header)
    val eventsHeader = stringResource(R.string.settings_diagnostics_events_header)
    SettingsPageScaffold(
        title = stringResource(R.string.settings_diagnostics_title),
        store = store,
    ) {
        if (!diagnostics.loaded) {
            settingsSection(key = "loading") {
                DiagnosticsProgressRow()
            }
            return@SettingsPageScaffold
        }
        settingsSection(
            key = "status",
            header = statusHeader,
            footer = message?.let(::footerText),
        ) {
            SettingsValueRow(stringResource(R.string.settings_diagnostics_app_title), AppVersion.current.displayLabel)
            SettingsDivider(inset = true)
            SettingsValueRow(stringResource(R.string.settings_diagnostics_engine_title), diagnostics.engine.label)
            SettingsDivider(inset = true)
            SettingsButtonRow(stringResource(R.string.settings_diagnostics_copy), onClick = { store.send(SettingsFeature.Action.DiagnosticsCopyTapped) })
            SettingsDivider(inset = true)
            SettingsButtonRow(
                title = stringResource(R.string.settings_diagnostics_share),
                onClick = { store.send(SettingsFeature.Action.DiagnosticsShareTapped) },
                enabled = !diagnostics.isExporting,
            )
        }
        settingsSection(key = "app-log", header = logHeader) {
            if (diagnostics.appLog.isEmpty()) {
                DiagnosticsEmptyRow(stringResource(R.string.settings_diagnostics_log_empty))
            } else {
                DiagnosticsLines(diagnostics.appLog)
            }
        }
        settingsSection(key = "events", header = eventsHeader) {
            if (diagnostics.events.isEmpty()) {
                DiagnosticsEmptyRow(stringResource(R.string.settings_diagnostics_events_empty))
            } else {
                val lines = remember(diagnostics.events) { diagnostics.events.map { it.diagnosticsLine() } }
                DiagnosticsLines(lines)
            }
        }
    }
}

@Composable
private fun DiagnosticsProgressRow() {
    SettingsRowFrame {
        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        Text(stringResource(R.string.settings_diagnostics_loading), style = SettingsText.title, color = OpenCodeTheme.colors.secondaryText)
    }
}

@Composable
private fun DiagnosticsEmptyRow(text: String) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        SettingsFooterText(text)
    }
}

/** A listing's lines in the code face, selectable so a line can be copied by hand. */
@Composable
private fun DiagnosticsLines(lines: List<String>) {
    SelectionContainer {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            lines.forEach { line ->
                Text(
                    line,
                    style = OpenCodeTextStyles.caption1.copy(fontFamily = OpenCodeFonts.monospace),
                    color = OpenCodeTheme.colors.text,
                )
            }
        }
    }
}
