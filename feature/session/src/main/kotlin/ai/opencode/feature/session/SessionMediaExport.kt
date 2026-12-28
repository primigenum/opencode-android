package ai.opencode.feature.session

import ai.opencode.core.dependencies.dependency
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.cancellable
import ai.opencode.feature.media.MAX_SHARE_ITEMS
import ai.opencode.feature.media.MediaExportError
import ai.opencode.feature.media.MediaExportRunner
import ai.opencode.feature.media.MediaExportSupport
import ai.opencode.feature.media.MediaShareClient
import ai.opencode.feature.media.PhotoSaveClient
import ai.opencode.feature.media.SaveMessage
import ai.opencode.feature.session.SessionFeature.Action
import ai.opencode.feature.session.SessionFeature.State

private object SessionMediaExportSlot

/** Session Media's selection mode and its share/save exports. Null: the action passes on. */
internal fun SessionFeature.reduceSessionMediaSelection(state: State, action: Action): Reduced<State, Action>? = when (action) {
    is Action.SessionMediaItemLongPressed -> when {
        state.sessionMediaFilter != SessionMedia.Filter.media -> Reduced(state)
        action.id in state.sessionMediaSelection -> {
            haptics.play(Haptic.tap)
            Reduced(state.copy(sessionMediaNotice = null))
        }
        state.sessionMediaSelection.size >= MAX_SHARE_ITEMS -> tooMany(state)
        else -> {
            haptics.play(Haptic.tap)
            Reduced(state.copy(sessionMediaSelection = state.sessionMediaSelection + action.id, sessionMediaNotice = null))
        }
    }

    is Action.SessionMediaItemSelectionToggled -> when {
        state.sessionMediaSelection.isEmpty() -> Reduced(state)
        action.id in state.sessionMediaSelection -> {
            haptics.play(Haptic.selection)
            Reduced(state.copy(sessionMediaSelection = state.sessionMediaSelection - action.id, sessionMediaNotice = null))
        }
        state.sessionMediaSelection.size >= MAX_SHARE_ITEMS -> tooMany(state)
        else -> {
            haptics.play(Haptic.selection)
            Reduced(state.copy(sessionMediaSelection = state.sessionMediaSelection + action.id, sessionMediaNotice = null))
        }
    }

    Action.SessionMediaSelectionCleared ->
        if (state.sessionMediaSelection.isEmpty() && state.sessionMediaNotice == null) {
            Reduced(state)
        } else {
            Reduced(state.copy(sessionMediaSelection = emptyList(), sessionMediaNotice = null))
        }

    is Action.SessionMediaSelectionShareTapped -> shareSelection(state, action.items)

    is Action.SessionMediaSelectionSaveTapped -> saveSelection(state, action.items)

    is Action.SessionMediaSelectionExportFinished -> {
        val message = action.message
        if (message != null) haptics.play(if (message is SaveMessage.Saved) Haptic.success else Haptic.error)
        Reduced(state.copy(sessionMediaNotice = message))
    }

    Action.SessionMediaNoticeDismissed ->
        if (state.sessionMediaNotice == null) Reduced(state) else Reduced(state.copy(sessionMediaNotice = null))

    else -> null
}

private fun SessionFeature.tooMany(state: State): Reduced<State, Action> {
    haptics.play(Haptic.error)
    return Reduced(state.copy(sessionMediaNotice = SaveMessage.Failed(MediaExportError.TooMany)))
}

/** The selected IDs that are among the items the tab shows, in the tab's order. */
private fun selectedItems(state: State, items: List<SessionMedia.Item>): List<SessionMedia.Item> {
    val selected = state.sessionMediaSelection.toSet()
    return items.filter { it.id in selected }
}

private fun SessionFeature.shareSelection(state: State, items: List<SessionMedia.Item>): Reduced<State, Action> {
    val picked = selectedItems(state, items).filter(SessionMedia::isShareable)
    if (picked.isEmpty()) return Reduced(state)
    if (picked.size > MAX_SHARE_ITEMS) return Reduced(state.copy(sessionMediaNotice = SaveMessage.Failed(MediaExportError.TooMany)))
    val share = dependency(MediaShareClient)
    val server = state.server
    val directory = state.session?.directory
    return Reduced(
        state,
        Effect.run<Action>(
            onError = { error, send -> send(Action.SessionMediaSelectionExportFinished(SaveMessage.Failed(MediaExportError.from(error)))) },
        ) { send ->
            val exports = picked.mapNotNull { item ->
                SessionMedia.page(item, item.directoryOr(directory))?.let { page -> MediaExportSupport.itemFor(page, server = server) }
            }
            val message = MediaExportRunner.share(exports, share)
            if (message != null) send(Action.SessionMediaSelectionExportFinished(message))
        }.cancellable(SessionMediaExportSlot, cancelInFlight = true),
    )
}

private fun SessionFeature.saveSelection(state: State, items: List<SessionMedia.Item>): Reduced<State, Action> {
    val picked = selectedItems(state, items).filter(SessionMedia::isSavable)
    if (picked.isEmpty()) return Reduced(state)
    val photos = dependency(PhotoSaveClient)
    val server = state.server
    val directory = state.session?.directory
    return Reduced(
        state,
        Effect.run<Action>(
            onError = { error, send -> send(Action.SessionMediaSelectionExportFinished(SaveMessage.Failed(MediaExportError.from(error)))) },
        ) { send ->
            val exports = picked.filter(SessionMedia::isSavable).mapNotNull { item ->
                SessionMedia.page(item, item.directoryOr(directory))?.let { page -> MediaExportSupport.itemFor(page, server = server) }
            }
            val message = MediaExportRunner.save(exports, photos)
            send(Action.SessionMediaSelectionExportFinished(message))
        }.cancellable(SessionMediaExportSlot, cancelInFlight = true),
    )
}
