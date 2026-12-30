package ai.opencode.feature.settings

import ai.opencode.core.R as CoreR
import ai.opencode.core.experiments.key
import ai.opencode.core.sharing.ExperimentalFeature
import ai.opencode.core.sharing.NewSessionStart
import ai.opencode.core.sharing.SessionListGrouping
import ai.opencode.core.sharing.OpenAtLaunch
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.TranscriptVerbosity
import ai.opencode.core.sharing.shared
import ai.opencode.core.store.observe
import ai.opencode.core.ui.OpenCodeTextField
import ai.opencode.server.ServerSharedKeys
import ai.opencode.server.TransportSecurity
import ai.opencode.server.friendlyName
import ai.opencode.server.model.AgentDisplayName
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

/**
 * Settings › Sessions: Composer (Return Key Sends, Agent Selection, Dictation), Transcript (Verbosity, Show Thinking),
 * New Sessions (Start In and the default agent), and Session List (Group By, Open Sessions) and Show Sessions From (a switch per saved
 * server, the first five until Show All) while Session List Options is on. Replaces Settings › Composer.
 */
@Composable
fun SessionsSettingsView(store: SettingsStore) {
    val returnKeySends by remember { shared(SharedKeys.returnKeySends).flow }.collectAsState()
    val agentSelection by remember { shared(SharedKeys.agentSelection).flow }.collectAsState()
    val dictation by remember { shared(SharedKeys.dictation).flow }.collectAsState()
    val dictationServerURL by remember { shared(SharedKeys.dictationServerURL).flow }.collectAsState()
    val showThinking by remember { shared(SharedKeys.showThinking).flow }.collectAsState()
    val verbosity by remember { shared(SharedKeys.transcriptVerbosity).flow }.collectAsState()
    val defaultAgent by remember { shared(SharedKeys.defaultAgentID).flow }.collectAsState()
    val newSessionStart by remember { shared(SharedKeys.newSessionStart).flow }.collectAsState()
    val defaultDirectory by store.observe { it.defaultDirectory }
    val agents by remember { shared(ServerSharedKeys.knownPrimaryAgents).flow }.collectAsState()
    val sessionList by remember { shared(ExperimentalFeature.sessionList.key).flow }.collectAsState()
    val showsOpen by remember { shared(SharedKeys.sessionListShowsOpen).flow }.collectAsState()
    val grouping by remember { shared(SharedKeys.sessionListGrouping).flow }.collectAsState()
    val send = { action: HomeSettingsFeature.Action -> store.send(SettingsFeature.Action.Settings(action)) }
    val composerHeader = stringResource(R.string.settings_sessions_composer_header)
    val dictationServerHeader = stringResource(R.string.settings_sessions_dictation_server_header)
    val dictationServerHint = stringResource(R.string.settings_sessions_dictation_server_hint)
    val transcriptHeader = stringResource(R.string.settings_sessions_transcript_header)
    val newSessionsHeader = stringResource(R.string.settings_sessions_new_sessions_header)
    val serverDefault = stringResource(R.string.settings_sessions_server_default)
    val sessionListHeader = stringResource(R.string.settings_sessions_list_header)
    val openSessionsFooter = stringResource(R.string.settings_sessions_open_sessions_footer)
    val savedServers by remember { shared(ServerSharedKeys.savedServers).flow }.collectAsState()
    val hiddenServerIDs by remember { shared(SharedKeys.sessionListHiddenServerIDs).flow }.collectAsState()
    val currentServerID by store.observe { it.server?.persistenceID }
    val serversHeader = stringResource(R.string.settings_sessions_servers_header)
    val serversFooter = stringResource(R.string.settings_sessions_servers_footer)
    var showsAllServers by rememberSaveable { mutableStateOf(false) }
    val startFooter = when (newSessionStart) {
        NewSessionStart.DefaultDirectory -> {
            val directory = defaultDirectory
            if (directory != null) {
                stringResource(R.string.settings_sessions_start_in_default_directory_footer, directory)
            } else {
                stringResource(R.string.settings_sessions_start_in_default_directory_unknown_footer)
            }
        }
        NewSessionStart.RecentProject -> stringResource(R.string.settings_sessions_start_in_recent_project_footer)
    }
    val openAtLaunchChoices by remember { shared(SharedKeys.openAtLaunchChoices).flow }.collectAsState()
    val openAtLaunchTitle by store.observe { it.openAtLaunchTitle }
    val openAtLaunchFooter = stringResource(R.string.settings_sessions_open_at_launch_footer)
    val newSession = stringResource(R.string.settings_sessions_open_at_launch_new_session)
    val lastSession = stringResource(R.string.settings_sessions_open_at_launch_last_session)

    SettingsPageScaffold(title = stringResource(R.string.settings_sessions_title), store = store) {
        val serverID = currentServerID
        if (serverID != null) {
            settingsSection(key = "open-at-launch", footer = footerText(openAtLaunchFooter)) {
                val choice = OpenAtLaunch.resolve(serverID, openAtLaunchChoices)
                val options = buildList {
                    add(SettingsMenuOption<OpenAtLaunch>(OpenAtLaunch.NewSession, newSession))
                    add(SettingsMenuOption<OpenAtLaunch>(OpenAtLaunch.LastSession, lastSession))
                    if (choice is OpenAtLaunch.Session) add(SettingsMenuOption<OpenAtLaunch>(choice, openAtLaunchTitle ?: stringResource(R.string.settings_sessions_open_at_launch)))
                }
                SettingsMenuRow(
                    title = stringResource(R.string.settings_sessions_open_at_launch),
                    value = options.first { it.value == choice }.title,
                    selection = choice,
                    options = options,
                    onSelect = { send(HomeSettingsFeature.Action.OpenAtLaunchChanged(serverID, it)) },
                )
            }
        }
        settingsSection(key = "return", header = composerHeader) {
            SettingsToggleRow(
                stringResource(R.string.settings_sessions_return_key_sends),
                checked = returnKeySends,
                onCheckedChange = { send(HomeSettingsFeature.Action.ReturnKeySendsChanged(it)) },
            )
            SettingsToggleRow(
                stringResource(CoreR.string.core_experiment_agent_selection_title),
                checked = agentSelection,
                onCheckedChange = { send(HomeSettingsFeature.Action.AgentSelectionChanged(it)) },
            )
            SettingsToggleRow(
                stringResource(R.string.settings_sessions_dictation),
                checked = dictation,
                onCheckedChange = { send(HomeSettingsFeature.Action.DictationChanged(it)) },
            )
        }
        if (dictation) {
            val serverURLIsInvalid = dictationServerURL.trim().isNotEmpty() &&
                TransportSecurity.dictationBaseURL(dictationServerURL) == null
            settingsSection(
                key = "dictation-server",
                header = dictationServerHeader,
                description = dictationServerHint,
            ) {
                SettingsRowFrame {
                    OpenCodeTextField(
                        value = dictationServerURL,
                        onValueChange = { send(HomeSettingsFeature.Action.DictationServerChanged(it)) },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = "https://…",
                        isError = serverURLIsInvalid,
                        supportingText = if (serverURLIsInvalid) {
                            stringResource(R.string.settings_sessions_dictation_server_invalid)
                        } else {
                            null
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    )
                }
            }
        }
        settingsSection(key = "transcript", header = transcriptHeader) {
            VerbosityRow(verbosity) { send(HomeSettingsFeature.Action.TranscriptVerbosityChanged(it)) }
            SettingsDivider()
            SettingsToggleRow(
                stringResource(R.string.settings_sessions_show_thinking),
                checked = showThinking,
                onCheckedChange = { send(HomeSettingsFeature.Action.ShowThinkingChanged(it)) },
            )
        }
        if (ExperimentalFeature.sessionList.isActive(sessionList)) {
            settingsSection(key = "session-list", header = sessionListHeader, footer = footerText(openSessionsFooter)) {
                SettingsMenuRow(
                    title = stringResource(R.string.settings_sessions_group_by),
                    value = grouping.title,
                    selection = grouping,
                    options = SessionListGrouping.entries.map { SettingsMenuOption(it, it.title) },
                    onSelect = { send(HomeSettingsFeature.Action.SessionListGroupingChanged(it)) },
                )
                SettingsToggleRow(
                    stringResource(R.string.settings_sessions_open_sessions),
                    checked = showsOpen,
                    onCheckedChange = { send(HomeSettingsFeature.Action.SessionListShowsOpenChanged(it)) },
                )
            }
            if (savedServers.size > 1) {
                settingsSection(key = "session-list-servers", header = serversHeader, footer = footerText(serversFooter)) {
                    val shownServers = if (showsAllServers) savedServers else savedServers.take(FOLDED_SERVER_ROWS)
                    for (server in shownServers) {
                        val id = server.persistenceID
                        SettingsToggleRow(
                            server.friendlyName(among = savedServers),
                            checked = id == currentServerID || id !in hiddenServerIDs,
                            onCheckedChange = { send(HomeSettingsFeature.Action.SessionListServerShownChanged(id, it)) },
                            enabled = id != currentServerID,
                        )
                    }
                    if (shownServers.size < savedServers.size) {
                        SettingsButtonRow(
                            pluralStringResource(R.plurals.settings_sessions_servers_show_all, savedServers.size, savedServers.size),
                            onClick = { showsAllServers = true },
                        )
                    }
                }
            }
        }
        settingsSection(key = "new-sessions", header = newSessionsHeader, footer = footerText(startFooter)) {
            SettingsMenuRow(
                title = stringResource(R.string.settings_sessions_start_in),
                value = newSessionStart.title,
                selection = newSessionStart,
                options = NewSessionStart.entries.map { SettingsMenuOption(it, it.title) },
                onSelect = { send(HomeSettingsFeature.Action.NewSessionStartChanged(it)) },
            )
            if (agentSelection) {
                val options = buildList {
                    add(SettingsMenuOption("", serverDefault))
                    agents.forEach { add(SettingsMenuOption(it.id, it.displayName)) }
                    // A saved agent this server doesn't list stays choosable.
                    if (defaultAgent.isNotEmpty() && agents.none { it.id == defaultAgent }) {
                        add(SettingsMenuOption(defaultAgent, AgentDisplayName.titleCased(defaultAgent)))
                    }
                }
                SettingsMenuRow(
                    title = stringResource(R.string.settings_sessions_default_agent),
                    value = options.firstOrNull { it.value == defaultAgent }?.title ?: serverDefault,
                    selection = defaultAgent,
                    options = options,
                    onSelect = { send(HomeSettingsFeature.Action.DefaultAgentChanged(it)) },
                )
            }
        }
    }
}

private const val FOLDED_SERVER_ROWS = 5

@Composable
private fun VerbosityRow(verbosity: TranscriptVerbosity, onSelect: (TranscriptVerbosity) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SettingsRowText(stringResource(R.string.settings_sessions_verbosity), null)
        val low = stringResource(R.string.settings_sessions_verbosity_low)
        val medium = stringResource(R.string.settings_sessions_verbosity_medium)
        val high = stringResource(R.string.settings_sessions_verbosity_high)
        SettingsSegmentedControl(
            options = TranscriptVerbosity.entries,
            selected = verbosity,
            title = {
                when (it) {
                    TranscriptVerbosity.Low -> low
                    TranscriptVerbosity.Medium -> medium
                    TranscriptVerbosity.High -> high
                }
            },
            onSelect = onSelect,
        )
        SettingsFooterText(
            when (verbosity) {
                TranscriptVerbosity.Low -> stringResource(R.string.settings_sessions_verbosity_low_summary)
                TranscriptVerbosity.Medium -> stringResource(R.string.settings_sessions_verbosity_medium_summary)
                TranscriptVerbosity.High -> stringResource(R.string.settings_sessions_verbosity_high_summary)
            },
        )
    }
}
