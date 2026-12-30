package ai.opencode.feature.settings

import ai.opencode.core.experiments.key
import ai.opencode.core.dependencies.Dependency
import ai.opencode.core.experiments.ExperimentalFeature
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.sharing.AllExperiments
import ai.opencode.core.sharing.NewSessionStart
import ai.opencode.core.sharing.SharedKey
import ai.opencode.core.sharing.SessionListGrouping
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.OpenAtLaunch
import ai.opencode.core.sharing.TranscriptVerbosity
import ai.opencode.core.sharing.allExperimentsSkips
import ai.opencode.core.sharing.restoreFromAll
import ai.opencode.core.sharing.shared
import ai.opencode.core.sharing.switchAllOn
import ai.opencode.core.sound.SoundEffect
import ai.opencode.core.sound.SoundEffectsClient
import ai.opencode.core.sound.soundEffectsSend
import ai.opencode.core.sound.soundEffectsVolume
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.Reducer
import ai.opencode.core.store.map
import ai.opencode.core.ui.AppTheme
import ai.opencode.core.ui.AppearanceColorScheme
import ai.opencode.core.ui.ThemeSharedKeys
import ai.opencode.feature.voice.ServerVoiceModelsAnswer
import ai.opencode.feature.voice.ServerVoiceSupport
import ai.opencode.server.OpenCodeServer
import java.util.Locale

/**
 * Moved down to `:feature:settings`: preferences and their platform effects. Every write goes
 * through [setShared], which skips unchanged values. Voice's shared keys belong to
 * [VoiceSettingsFeature]; Home's voice support actions only delegate to it.
 *
 * Developer Mode and Demo Call Audio are written by `:devtools`' `DevToolsFeature` instead.
 */
class HomeSettingsFeature : Reducer<HomeSettingsFeature.State, HomeSettingsFeature.Action> {
    /** Home's server, for the voice broker check; the sidebar flag is a shared key. */
    data class State(val server: OpenCodeServer? = null)

    sealed interface Action {
        data object SidebarToggled : Action
        data class ExperimentalFeatureChanged(val feature: ExperimentalFeature, val on: Boolean) : Action
        /** Settings › Experimental › All Experiments. */
        data class AllExperimentsChanged(val on: Boolean) : Action
        /** All Experiments switched this experiment; its side effects run here. */
        data class ExperimentalFeatureApplied(val feature: ExperimentalFeature, val on: Boolean) : Action
        /** Settings › Experimental › Sound Effects › Volume (0…1). */
        data class SoundEffectsVolumeChanged(val volume: Double) : Action
        /** Settings › Experimental › Sound Effects › Send Sound. */
        data class SoundEffectsSendChanged(val on: Boolean) : Action
        /** Asks the server that brokers calls whether it offers the voice routes. */
        data object CheckServerVoiceSupport : Action
        data class ServerVoiceSupportLoaded(val serverID: String, val support: ServerVoiceSupport) : Action
        /**
         * The connected server's voice models, so Automatic knows before a call whether it can take
         * one or this phone's key should.
         */
        data class VoiceModelsLoaded(val serverID: String, val asked: Int, val answer: ServerVoiceModelsAnswer) : Action
        data class AppThemeChanged(val theme: AppTheme) : Action
        data class AppearanceColorSchemeChanged(val scheme: AppearanceColorScheme) : Action
        /** Settings › Language: null follows the system. */
        data class AppLanguageChanged(val locale: Locale?) : Action
        data class ReturnKeySendsChanged(val on: Boolean) : Action
        data class ShowThinkingChanged(val on: Boolean) : Action
        data class TranscriptVerbosityChanged(val verbosity: TranscriptVerbosity) : Action
        data class AgentSelectionChanged(val on: Boolean) : Action
        data class DictationChanged(val on: Boolean) : Action
        /** Settings › Sessions › Dictation Server: "" uses the system recognizer. */
        data class DictationServerChanged(val url: String) : Action
        /** Agent Selection: the agent new sessions start with ("" is the server's). */
        data class DefaultAgentChanged(val id: String) : Action
        data class NewSessionStartChanged(val start: NewSessionStart) : Action
        data class SessionListShowsOpenChanged(val on: Boolean) : Action
        data class SessionListGroupingChanged(val grouping: SessionListGrouping) : Action
        data class SessionListServerShownChanged(val serverID: String, val on: Boolean) : Action
        /** Settings › Sessions › Open at Launch for the server [serverID]. */
        data class OpenAtLaunchChanged(val serverID: String, val next: OpenAtLaunch) : Action
    }

    private val haptics by Dependency(HapticsClient)
    private val appLanguage by Dependency(AppLanguageClient)
    private val soundEffects by Dependency(SoundEffectsClient)

    private fun <T> setShared(key: SharedKey<T>, next: T): Boolean {
        val current = shared(key)
        if (current.value == next) return false
        current.set(next)
        return true
    }

    /**
     * What switching one experiment does beyond its saved switch: switching Sound Effects on
     * prepares its audio.
     */
    private fun experimentalFeatureApplied(feature: ExperimentalFeature, on: Boolean): Effect<Action> {
        if (feature == ExperimentalFeature.soundEffects) {
            if (ExperimentalFeature.soundEffects.isActive(on)) soundEffects.prepare()
        }
        return Effect.none()
    }

    override fun reduce(state: State, action: Action): Reduced<State, Action> {
        when (action) {
            Action.SidebarToggled -> shared(SharedKeys.sidebarShown).update { !it }
            is Action.ExperimentalFeatureChanged -> {
                if (!setShared(action.feature.key, action.on)) return Reduced(state)
                // Switched by hand while All Experiments is on: off is a skip, kept for next time.
                if (shared(AllExperiments.key).value && action.feature.joinsAll) {
                    setShared(allExperimentsSkips(action.feature), !action.on)
                }
                return Reduced(state, experimentalFeatureApplied(action.feature, action.on))
            }
            is Action.AllExperimentsChanged -> {
                if (!setShared(AllExperiments.key, action.on)) return Reduced(state)
                val changed = if (action.on) ExperimentalFeature.switchAllOn() else ExperimentalFeature.restoreFromAll()
                val effects = mutableListOf<Effect<Action>>()
                for (change in changed) effects.add(Effect.send(Action.ExperimentalFeatureApplied(change.feature, change.on)))
                return Reduced(state, Effect.merge(effects))
            }
            is Action.ExperimentalFeatureApplied ->
                return Reduced(state, experimentalFeatureApplied(action.feature, action.on))
            is Action.SoundEffectsVolumeChanged ->
                // Each new level plays a sample at it.
                if (setShared(SharedKeys.soundEffectsVolume, action.volume.coerceIn(0.0, 1.0))) {
                    soundEffects.play(SoundEffect.replyDone)
                }
            is Action.SoundEffectsSendChanged -> setShared(SharedKeys.soundEffectsSend, action.on)
            Action.CheckServerVoiceSupport -> {
                val reduced = VoiceSettingsFeature().reduce(
                    VoiceSettingsFeature.State(server = state.server),
                    VoiceSettingsFeature.Action.CheckServerVoiceSupport,
                )
                return Reduced(
                    state,
                    reduced.effect.map { action ->
                        when (action) {
                            is VoiceSettingsFeature.Action.VoiceModelsLoaded ->
                                Action.VoiceModelsLoaded(action.serverID, action.asked, action.answer)
                            is VoiceSettingsFeature.Action.ServerVoiceSupportLoaded ->
                                Action.ServerVoiceSupportLoaded(action.serverID, action.support)
                            else -> error("unexpected voice support effect: $action")
                        }
                    },
                )
            }
            is Action.VoiceModelsLoaded -> {
                VoiceSettingsFeature().reduce(
                    VoiceSettingsFeature.State(server = state.server),
                    VoiceSettingsFeature.Action.VoiceModelsLoaded(action.serverID, action.asked, action.answer),
                )
            }
            is Action.ServerVoiceSupportLoaded -> {
                VoiceSettingsFeature().reduce(
                    VoiceSettingsFeature.State(server = state.server),
                    VoiceSettingsFeature.Action.ServerVoiceSupportLoaded(action.serverID, action.support),
                )
            }
            is Action.AppThemeChanged ->
                // The theme cross-fades in place: OpenCodeAppTheme observes the key.
                if (setShared(ThemeSharedKeys.appTheme, action.theme)) haptics.play(Haptic.selection)
            is Action.AppearanceColorSchemeChanged ->
                if (setShared(ThemeSharedKeys.appearanceColorScheme, action.scheme)) haptics.play(Haptic.selection)
            is Action.AppLanguageChanged -> {
                val client = appLanguage
                if (client.current() == action.locale) return Reduced(state)
                haptics.play(Haptic.selection)
                return Reduced(state, Effect.run { client.set(action.locale) })
            }
            is Action.ReturnKeySendsChanged -> setShared(SharedKeys.returnKeySends, action.on)
            is Action.ShowThinkingChanged -> setShared(SharedKeys.showThinking, action.on)
            is Action.TranscriptVerbosityChanged -> setShared(SharedKeys.transcriptVerbosity, action.verbosity)
            is Action.AgentSelectionChanged -> setShared(SharedKeys.agentSelection, action.on)
            is Action.DictationChanged -> setShared(SharedKeys.dictation, action.on)
            is Action.DictationServerChanged -> setShared(SharedKeys.dictationServerURL, action.url)
            is Action.DefaultAgentChanged -> setShared(SharedKeys.defaultAgentID, action.id)
            is Action.NewSessionStartChanged ->
                if (setShared(SharedKeys.newSessionStart, action.start)) haptics.play(Haptic.selection)
            is Action.SessionListShowsOpenChanged -> setShared(SharedKeys.sessionListShowsOpen, action.on)
            is Action.SessionListGroupingChanged ->
                if (setShared(SharedKeys.sessionListGrouping, action.grouping)) haptics.play(Haptic.selection)
            is Action.OpenAtLaunchChanged -> {
                val choices = shared(SharedKeys.openAtLaunchChoices)
                if (OpenAtLaunch.resolve(action.serverID, choices.value) != action.next) {
                    choices.update { it + (action.serverID to action.next) }
                    haptics.play(Haptic.selection)
                }
            }
            is Action.SessionListServerShownChanged -> {
                val hidden = shared(SharedKeys.sessionListHiddenServerIDs).value
                setShared(SharedKeys.sessionListHiddenServerIDs, if (action.on) hidden - action.serverID else hidden + action.serverID)
            }
        }
        return Reduced(state, Effect.none())
    }
}
