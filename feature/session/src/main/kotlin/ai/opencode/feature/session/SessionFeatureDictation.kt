package ai.opencode.feature.session

import ai.opencode.feature.composer.DraftState
import ai.opencode.feature.composer.SharedComposerDraft
import ai.opencode.feature.composer.SharedDraftTarget
import ai.opencode.feature.composer.TextSpan
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.cancellable
import ai.opencode.core.store.map
import ai.opencode.feature.session.SessionFeature.Action
import ai.opencode.feature.session.SessionFeature.CancelID
import ai.opencode.feature.session.SessionFeature.State
import ai.opencode.feature.composer.DictationFeature
import ai.opencode.feature.composer.DictationHoldRelease
import ai.opencode.server.model.OpenCodeDelivery

// The mic and dictation. `:feature:composer`'s `DictationFeature` owns the recording's state; this
// file is the session's glue.

/** The mic and dictation. Null: the action passes on. */
internal fun SessionFeature.reduceDictation(state: State, action: Action): Reduced<State, Action>? {
    if (action == Action.SceneEnteredBackground) return sceneEnteredBackground(state)
    if (action is Action.DeferredSendReady) return sendComposer(action.delivery, isDeferred = true, state = state)
    if (action is Action.VoiceCorrectionTapped) return startVoiceCorrection(state, action.selection)
    if (action == Action.VoiceCorrectionUndoTapped) return voiceCorrectionUndoTapped(state)
    val dictationAction = (action as? Action.Dictation)?.action ?: return null
    return when (dictationAction) {
        DictationFeature.Action.MicTapped -> {
            if (!state.dictationIsHere && (state.hasLiveDictation || state.sendingDictation != null)) {
                Reduced(state)
            } else if (state.isDictating) {
                haptics.play(Haptic.tap)
                finishDictation(state, send = null)
            } else if (state.isFinishingDictation || state.callOwnsAudio) {
                // A tap while the engine is still finalizing is almost always a double-tap on stop;
                // restarting would race the pending teardown. A call owns the audio session while it lasts.
                Reduced(state)
            } else {
                haptics.play(Haptic.tap)
                startDictation(state)
            }
        }

        DictationFeature.Action.MicPressBegan -> micPressBegan(state)

        DictationFeature.Action.MicPressReleased -> micPressReleased(state)

        DictationFeature.Action.MicPressCancelled -> {
            if (!state.dictationIsHere) {
                if (!state.hasLiveDictation) {
                    Reduced(state)
                } else {
                    haptics.play(Haptic.cancel)
                    stopDictation(state)
                }
            } else if (state.dictation.isCorrection) {
                if (!(state.isDictating || state.isFinishingDictation)) {
                    Reduced(state)
                } else {
                    haptics.play(Haptic.cancel)
                    val stopped = stopDictation(state.withDictationHold(null))
                    Reduced(
                        stopped.state.clearVoiceCorrectionSelection(),
                        Effect.merge(stopped.effect, Effect.cancel(CancelID.DictationNotice)),
                    )
                }
            } else if (state.dictationHold == null || !(state.isDictating || state.isFinishingDictation)) {
                Reduced(state)
            } else {
                haptics.play(Haptic.cancel)
                // The draft was never touched, so stopping is the whole cancel.
                stopDictation(state.withDictationHold(null))
            }
        }

        is DictationFeature.Action.MicPressArmed,
        DictationFeature.Action.MicPressInterrupted,
        DictationFeature.Action.MicPressLocked,
        DictationFeature.Action.InsertTapped,
        DictationFeature.Action.StopRequested,
        DictationFeature.Action.SendTapped,
        DictationFeature.Action.QueueTapped,
        DictationFeature.Action.Ready,
        -> Reduced(state)

        DictationFeature.Action.ErrorDismissed -> Reduced(
            state.withDictationError(null).withDictationNotice(null),
            Effect.cancel(CancelID.DictationNotice),
        )

        is DictationFeature.Action.NoticeExpired -> {
            if (dictationAction.recording != state.dictationRecording) {
                Reduced(state)
            } else {
                Reduced(state.withDictationNotice(null))
            }
        }

        is DictationFeature.Action.Updated -> {
            if (dictationAction.recording != state.dictationRecording || !state.hasLiveDictation) {
                Reduced(state)
            } else if (state.dictation.isCorrection) {
                // `DictationFeature` keeps the live transcript; correction words never reach the draft.
                Reduced(state)
            } else {
                var next = state.showDictation(dictationAction.transcript)
                // A held mic's words stay in its bar until it stops, so a cancel leaves the answer
                // exactly as it was.
                if (next.hasLiveDictationHere && next.dictationHold == null) next = next.applyBarEdit()
                Reduced(next)
            }
        }

        is DictationFeature.Action.Stopped ->
            if (dictationAction.recording != state.dictationRecording) {
                sendingDictationStopped(dictationAction.errorMessage, dictationAction.recording, state)
            } else if (state.dictation.isCorrection) {
                voiceCorrectionStopped(dictationAction.errorMessage, dictationAction.notice, state)
            } else {
                dictationStopped(dictationAction.errorMessage, dictationAction.notice, state)
            }
    }
}

/** The quiet notice's auto-dismiss; replacing or clearing the notice cancels it first. */
internal fun SessionFeature.scheduleNoticeExpiry(recording: Int): Effect<Action> {
    val clock = clock
    return Effect.run<Action> { send ->
        clock.sleep(SessionFeature.dictationNoticeDuration)
        send(Action.Dictation(DictationFeature.Action.NoticeExpired(recording)))
    }.cancellable(CancelID.DictationNotice, cancelInFlight = true)
}

private fun SessionFeature.micPressBegan(state: State): Reduced<State, Action> {
    // A call owns the audio session while it lasts.
    if (state.isDictating || state.callOwnsAudio) return Reduced(state)
    if (!state.dictationIsHere && (state.hasLiveDictation || state.sendingDictation != null)) return Reduced(state)
    var next = state
    val phase = next.dictationPhase
    if (phase is DictationFeature.Phase.Finishing) {
        // Let go to send and pressed again before its last words landed: that message finalizes
        // and goes out on its own, with its draft, and this press records the next one into an
        // empty composer.
        val send = phase.send
        val hold = next.dictationHold
        if (send == null || hold == null || next.sendingDictation != null || next.isAnsweringRequest ||
            next.pendingFiles.any { it.isUploading }
        ) {
            return Reduced(next)
        }
        val draft = next.draftState.copy(text = hold.text)
        next = next.withSendingDictation(
            DictationFeature.Sending(
                recording = next.dictationRecording,
                draft = draft,
                delivery = send,
                base = next.dictationBase,
                sessionID = next.session?.id,
            ),
        )
        next = next.withDictationRecording(next.dictationRecording + 1).withDraftState(DraftState())
    }
    haptics.play(Haptic.tap)
    val start = startDictation(next)
    return Reduced(start.state.withDictationHold(DictationFeature.Hold(text = start.state.draft)), start.effect)
}

private fun SessionFeature.micPressReleased(state: State): Reduced<State, Action> {
    if (!state.dictationIsHere) return Reduced(state)
    val hold = state.dictationHold
    if (hold == null || hold.isLocked) return Reduced(state)
    if (!state.isSceneActive) {
        // The app is leaving (or the notification shade came down) and the system ended the touch:
        // that's not letting go to send. Recording carries on hands-free, and the bar waits for
        // Send when the user is back.
        return Reduced(state.withDictationHold(hold.copy(isLocked = true, armed = null)))
    }
    when (hold.armed) {
        DictationFeature.Hold.Arm.Lock -> {
            // Stays armed: the bar knows it was slid open, not tapped.
            haptics.play(Haptic.selection)
            return Reduced(state.withDictationHold(hold.copy(isLocked = true)))
        }
        DictationFeature.Hold.Arm.Cancel -> return Reduced(state, Effect.send(Action.micPressCancelled))
        null -> Unit
    }
    if (state.isPreparingDictation) {
        // Let go before the mic was ready: the permission prompt took the touch, or setup was slow.
        // Stopping now would abort setup, so recording goes on hands-free, as after a tap.
        return Reduced(state.withDictationHold(hold.copy(isLocked = true)))
    }
    if (state.dictationPhase != DictationFeature.Phase.Recording) return Reduced(state)
    haptics.play(Haptic.tap)
    return finishDictation(state, send = OpenCodeDelivery.Steer)
}

private fun SessionFeature.sceneEnteredBackground(state: State): Reduced<State, Action> {
    var next = state
    if (next.hasRenderedFirstContentFrame) next = next.noteLeaving()
    // Stop's request carries on under a background task: people tap Stop and lock the phone. Reads
    // stop here and run again on the return.
    next = next.copy(isBackgrounded = true)
    val quiet = quietServerPolling(next)
    next = quiet.state
    val stopsReads = Effect.merge(
        Effect.cancel(
            listOf(
                CancelID.InterruptSettle(next.runWorkGeneration),
                CancelID.RunEndCheck(next.runWorkGeneration),
            ),
        ),
        quiet.effect,
    )
    // (Send Now's wake read comes back with the return's run-state read.) Background audio keeps
    // the mic and the speech model running, so leaving changes nothing: the words keep collecting
    // and the bar is as it was on return. Only a send can't happen from here: if one was still
    // waiting on its last words, they land in the draft.
    next = next.updateDictation { it.enterBackground() }
    return Reduced(next, Effect.merge(stopsReads, syncAndFlushPersistedComposer(next)))
}

/** A recording let go to send while a newer one records: its last words landed. */
private fun SessionFeature.sendingDictationStopped(errorMessage: String?, recording: Int, state: State): Reduced<State, Action> {
    val sending = state.sendingDictation
    if (sending == null || sending.recording != recording) return Reduced(state)
    var next = state.withSendingDictation(null)
    if (next.isVoiceAvailable) next = next.withDictationEndedAt(date.now())
    if (errorMessage != null) {
        haptics.play(Haptic.error)
        return Reduced(next)
    }
    // Sent only into the session it was sent in, while the user is here to see it; otherwise its
    // words wait as a draft in that session. A request holding the composer can't take a message:
    // it waits as one.
    if (sending.sessionID != next.session?.id || !next.isSceneActive || sending.keepsAsDraft || next.isAnsweringRequest) {
        return keepUnsent(sending, next)
    }
    // Sent through the composer's own path, with the newer recording's composer set aside and left running.
    val composer = next.draftState
    val composerIsDictated = next.draftFromDictation
    val dictated = sending.draft.text.trimEnd() != sending.base.trimEnd()
    val sent = sendComposer(
        sending.delivery, isDeferred = true, keepsDictation = true,
        state = next.withDraftState(sending.draft, dictated = dictated),
    )
    return Reduced(sent.state.withDraftState(composer, dictated = composerIsDictated), sent.effect)
}

/** The live recording ended: its words land, and a send waiting on them goes. */
private fun SessionFeature.dictationStopped(
    errorMessage: String?,
    notice: DictationFeature.Notice?,
    state: State,
): Reduced<State, Action> {
    if (!state.dictation.hasLive) return Reduced(state)
    val transcript = state.dictation.transcript(state.draft)
    val dictatedBase = state.dictationBase
    if (!state.dictationIsHere) {
        // The recording belongs to another session: its words wait there, never in this composer.
        val target = SharedDraftTarget(state.dictation.origin?.sessionID)
        val stop = stopDictation(state.withDictationError(null).withDictationNotice(null))
        val cleared = Effect.cancel(CancelID.DictationNotice)
        if (transcript.isEmpty()) return Reduced(stop.state, Effect.merge(stop.effect, cleared))
        val keep = Effect.send(
            Action.Delegate(
                SessionFeature.Delegate.KeepDraft(target, SharedComposerDraft(composer = DraftState(text = transcript))),
            ),
        )
        return Reduced(stop.state, Effect.merge(stop.effect, cleared, keep))
    }
    val phase = state.dictationPhase
    val delivery = (phase as? DictationFeature.Phase.Finishing)?.send
    // An error wins over a quiet notice, and only an error produces the error haptic.
    var next = if (errorMessage != null) {
        haptics.play(Haptic.error)
        state.withDictationError(errorMessage).withDictationNotice(null)
    } else {
        state.withDictationError(null).withDictationNotice(notice)
    }
    val noticeExpiry = if (errorMessage == null && notice != null) {
        scheduleNoticeExpiry(state.dictationRecording)
    } else {
        Effect.cancel(CancelID.DictationNotice)
    }
    // A held mic's words reach the draft only now: sent on success, kept for editing if the engine failed.
    val hold = next.dictationHold
    if (hold != null) next = next.withDictationHold(null).withHeldDictation(hold)
    next = next.applyBarEdit()
    val stop = stopDictation(next)
    next = stop.state
    if (errorMessage == null && notice == null && transcript.isNotBlank() &&
        next.draft.startsWith(dictatedBase) && next.draft.length > dictatedBase.length
    ) {
        next = next.copy(
            voiceCorrection = next.voiceCorrection.copy(
                selection = null,
                lastDictatedSpan = TextSpan(dictatedBase.length, next.draft.length),
            ),
        )
    }
    val hasPrompt = next.hasPromptContent || next.isAnsweringRequest
    // Never sent from the background: the words wait in the draft.
    if (delivery == null || errorMessage != null || !hasPrompt || !next.isSceneActive) {
        return Reduced(next, Effect.merge(stop.effect, noticeExpiry))
    }
    // Bound to the request it answered: if that one's gone by then, nothing is sent (never a
    // message draft that came back meanwhile).
    val requestID = next.dockRequestID
    if (next.isAnsweringRequest && requestID != null) {
        return Reduced(next, Effect.merge(stop.effect, noticeExpiry, Effect.send(Action.requestBarSent(requestID))))
    }
    next = next.withDictationSendPending(true)
    return Reduced(next, Effect.merge(stop.effect, noticeExpiry, Effect.send(Action.DeferredSendReady(delivery))))
}

private fun SessionFeature.startDictation(state: State): Reduced<State, Action> {
    val started = DictationFeature.start(
        state.dictation,
        draft = state.draft,
        dictation = dictation,
        origin = DictationFeature.Origin(state.session?.id),
    )
    return Reduced(
        state.copy(dictation = started.state),
        Effect.merge(started.effect.map(Action::Dictation), Effect.cancel(CancelID.DictationNotice)),
    )
}

/**
 * Discards dictation. Tears down the mic at once, drops audio not yet transcribed, and cancels the
 * transcript stream so nothing else lands in the draft. For cancels, sends and manual edits, where
 * a late result would clobber what the user committed to. Safe to call unconditionally: a no-op
 * unless dictation is active.
 */
internal fun SessionFeature.stopDictation(state: State): Reduced<State, Action> {
    val endedAt = if (state.dictation.phase != DictationFeature.Phase.Idle && state.isVoiceAvailable) date.now() else null
    val stopped = DictationFeature.stop(state.dictation, endedAt = endedAt, dictation = dictation)
    return Reduced(state.copy(dictation = stopped.state), stopped.effect.map(Action::Dictation))
}

/**
 * Something else takes the mic (a call). Stops at once, keeping the words heard so far in the
 * draft, as an interruption does. Finishes once the recording is discarded and dictation has let go
 * of the audio session.
 */
internal fun SessionFeature.yieldDictation(state: State): Reduced<State, Action> {
    if (!state.dictationIsHere && state.hasLiveDictation) {
        val stop = stopDictation(state.withDictationError(null).withDictationNotice(null))
        if (state.dictation.isCorrection) {
            return Reduced(
                stop.state.clearVoiceCorrectionSelection(),
                Effect.merge(stop.effect, releaseDictationHold(DictationHoldRelease.Call), Effect.cancel(CancelID.DictationNotice)),
            )
        }
        val transcript = state.dictation.transcript(state.draft)
        val target = SharedDraftTarget(state.dictation.origin?.sessionID)
        val keep = if (transcript.isEmpty()) {
            Effect.none()
        } else {
            Effect.send(
                Action.Delegate(
                    SessionFeature.Delegate.KeepDraft(target, SharedComposerDraft(composer = DraftState(text = transcript))),
                ),
            )
        }
        return Reduced(
            stop.state,
            Effect.merge(
                stop.effect,
                keep,
                releaseDictationHold(DictationHoldRelease.Call),
                Effect.cancel(CancelID.DictationNotice),
            ),
        )
    }
    val hold = state.dictationHold
    val kept = if (hold != null) state.withHeldDictation(hold) else state
    val stop = stopDictation(kept)
    if (state.dictation.isCorrection) {
        return Reduced(
            stop.state.clearVoiceCorrectionSelection(),
            Effect.merge(
                Effect.concatenate(stop.effect, releaseDictationHold(DictationHoldRelease.Call)),
                Effect.cancel(CancelID.DictationNotice),
            ),
        )
    }
    return Reduced(stop.state, Effect.concatenate(stop.effect, releaseDictationHold(DictationHoldRelease.Call)))
}

/**
 * Ends a dictation audio session still held ready after a recording, if [reason] applies to it; a
 * recording still running or finalizing isn't held after it.
 */
internal fun SessionFeature.releaseDictationHold(reason: DictationHoldRelease): Effect<Action> {
    val dictation = dictation
    return Effect.run { dictation.releaseHold(reason) }
}

/**
 * Finishes dictation intentionally (mic tap). Stops capture but keeps the transcript stream alive
 * so the engine's finalized text — often the only accurate result — still lands in the draft before
 * the stream ends.
 */
private fun SessionFeature.finishDictation(state: State, send: OpenCodeDelivery?): Reduced<State, Action> {
    val finished = DictationFeature.finish(state.dictation, send = send, dictation = dictation)
    return Reduced(state.copy(dictation = finished.state), finished.effect.map(Action::Dictation))
}
