package ai.opencode.feature.session

import ai.opencode.feature.composer.ComposerAttachmentsFeature
import ai.opencode.feature.composer.ComposerAutocompleteState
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
import ai.opencode.feature.composer.RequestDockFeature
import ai.opencode.feature.composer.isConnectText
import ai.opencode.server.model.OpenCodeDelivery
import ai.opencode.server.model.OpenCodeSession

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
            if (!state.dictationIsHere && state.hasLiveDictation) {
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

        DictationFeature.Action.SendTapped -> dictationSendTapped(state, OpenCodeDelivery.Steer)
        DictationFeature.Action.QueueTapped -> dictationSendTapped(state, OpenCodeDelivery.Queue)

        is DictationFeature.Action.MicPressArmed,
        DictationFeature.Action.MicPressInterrupted,
        DictationFeature.Action.MicPressLocked,
        DictationFeature.Action.InsertTapped,
        DictationFeature.Action.StopRequested,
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

        is DictationFeature.Action.Stopped -> {
            val job = state.sendingDictations.firstOrNull { it.recording == dictationAction.recording }
            when {
                job != null -> deliveryStopped(dictationAction.errorMessage, dictationAction.notice, job, state)
                dictationAction.recording != state.dictationRecording -> Reduced(state)
                state.dictation.isCorrection -> voiceCorrectionStopped(dictationAction.errorMessage, dictationAction.notice, state)
                else -> dictationStopped(dictationAction.errorMessage, dictationAction.notice, state)
            }
        }

        is DictationFeature.Action.CancelSending -> cancelDictationSending(state, dictationAction.recording)
    }
}

/**
 * Cancel on the delivery notification: the job leaves state before its last words land, so no
 * prompt is posted, and its press is discarded (the upload stops and the temp WAV is deleted).
 */
private fun SessionFeature.cancelDictationSending(state: State, recording: Int): Reduced<State, Action> {
    val job = state.sendingDictations.firstOrNull { it.recording == recording } ?: return Reduced(state)
    var next = state.removeSendingDictation(recording)
    if (next.isVoiceAvailable) next = next.withDictationEndedAt(date.now())
    return Reduced(next, Effect.run { dictation.cancel(job.press) })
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
    if (!state.dictationIsHere && state.hasLiveDictation) return Reduced(state)
    var next = state
    val phase = next.dictationPhase
    if (phase is DictationFeature.Phase.Finishing) {
        // Let go to send and pressed again before its last words landed: that message finalizes
        // and goes out on its own, as a delivery job with its draft, and this press records the
        // next one into an empty composer.
        val send = phase.send
        if (send == null || next.isAnsweringRequest) return Reduced(next)
        val detached = detachDictationSend(next, send) ?: return Reduced(next)
        next = detached.state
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
    val finishing = finishDictation(state, send = OpenCodeDelivery.Steer)
    val detached = detachDictationSend(finishing.state, OpenCodeDelivery.Steer)
    return if (detached == null) finishing else Reduced(detached.state, Effect.merge(finishing.effect, detached.effect))
}

/** The bar's Send or Queue: a recording let go to send becomes a delivery job and the screen goes idle. */
private fun SessionFeature.dictationSendTapped(state: State, delivery: OpenCodeDelivery): Reduced<State, Action> =
    detachDictationSend(state, delivery) ?: Reduced(state)

/**
 * Takes a recording let go to send out of the composer and bar at once: its delivery job keeps
 * following the origin session, recording and final words on its own. Null when the send stays in
 * place as before: it answers a request, has files uploading or failed, is a connect command,
 * belongs to another screen, or the screen can't send.
 */
private fun SessionFeature.detachDictationSend(state: State, delivery: OpenCodeDelivery): Reduced<State, Action>? {
    val dictation = state.dictation
    if (dictation.phase != DictationFeature.Phase.Finishing(send = delivery)) return null
    if (!state.dictationIsHere || state.isAnsweringRequest || state.isSubagentSession) return null
    if (dictation.isCorrection) return null
    val hold = state.dictationHold
    val draft = state.draftState.copy(text = hold?.text ?: state.draft)
    if (isConnectText(draft.text)) return null
    if (state.pendingFiles.any { it.isUploading || it.isFailed }) return null
    val originID = dictation.origin?.sessionID ?: state.session?.id
    val origin = when {
        originID == null -> null
        state.session?.id == originID -> state.session
        else -> state.familySessions.firstOrNull { it.id == originID }
    }
    // A draft has no session yet: its outbox lane is named before the first prompt exists, so
    // jobs detached from it share one lane and don't each create a session.
    val mintsDraftLane = state.session == null && state.outboxDraftID == null
    val draftLaneID = state.outboxDraftID ?: if (state.session == null) serverID.messageID() else null
    val job = DictationFeature.Sending(
        recording = dictation.recording,
        press = dictation.press,
        draft = draft,
        delivery = delivery,
        base = dictation.base,
        sessionID = originID,
        origin = origin,
        model = state.sendModel,
        agent = if (state.agentSelection.isEnabled.value) state.sendAgent else null,
        draftProject = state.draftProject,
        draftID = draftLaneID,
        mintsDraftLane = mintsDraftLane,
        wasRunning = state.isRunning,
        sharedMessageID = state.sharedMessageID,
        sharedSessionID = state.sharedSessionID,
    )
    val emptied = state.updateDictation {
        it.copy(
            phase = DictationFeature.Phase.Idle,
            hold = null,
            origin = null,
            detachedTranscript = null,
            isCorrection = false,
            correctionTranscript = "",
            base = "",
            error = null,
            notice = null,
            noticeCount = null,
            sendPending = false,
            recording = it.recording + 1,
            sendings = it.sendings + job,
        )
    }.withDraftState(DraftState())
    val next = emptied.copy(
        voiceCorrection = VoiceCorrection(),
        sharedMessageID = null,
        sharedSessionID = null,
        outboxDraftID = if (state.session == null) draftLaneID else state.outboxDraftID,
        composerAttachments = emptied.composerAttachments.copy(sendAfterUploads = null),
    )
    return Reduced(next)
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
    // and the bar is as it was on return. Delivery jobs already sent from the bar keep going to
    // their origin; only a legacy in-place finishing send falls back to the draft.
    next = next.updateDictation { it.enterBackground() }
    return Reduced(next, Effect.merge(stopsReads, syncAndFlushPersistedComposer(next)))
}

/**
 * A delivery job ended: its last words landed or the engine failed. It goes to the session whose
 * job it is, whether that screen is the one on view or another; a failure or a refused send keeps
 * its words in the origin's draft.
 */
private fun SessionFeature.deliveryStopped(
    errorMessage: String?,
    notice: DictationFeature.Notice?,
    job: DictationFeature.Sending,
    state: State,
): Reduced<State, Action> {
    var next = state.removeSendingDictation(job.recording)
    if (next.isVoiceAvailable) next = next.withDictationEndedAt(date.now())
    val originIsHere = next.isDeliveryOrigin(job)
    var effects: Effect<Action> = Effect.none()
    if (originIsHere && !next.dictation.hasLive) {
        if (errorMessage != null) {
            haptics.play(Haptic.error)
            next = next.withDictationError(errorMessage).withDictationNotice(null)
            effects = Effect.merge(effects, Effect.cancel(CancelID.DictationNotice))
        } else if (notice != null) {
            next = next.withDictationError(null).withDictationNotice(notice)
            effects = Effect.merge(effects, scheduleNoticeExpiry(next.dictationRecording))
        }
    }
    val content = job.draft
    val hasContent = content.text.isNotBlank() || content.attachments.isNotEmpty() || content.files.isNotEmpty() ||
        content.location != null || content.quotes.isNotEmpty()
    if (!hasContent) return Reduced(next, effects)
    // No final words (an error, or the engine heard no speech): the typed base goes back to the
    // origin's draft and never posts as if dictated.
    if (errorMessage != null || notice == DictationFeature.Notice.NoSpeech) {
        val kept = keepUnsent(job, next)
        return Reduced(kept.state, Effect.merge(effects, kept.effect))
    }
    val origin = job.origin?.takeIf { it.id == job.sessionID }
        ?: next.familySessions.firstOrNull { it.id == job.sessionID }
    if ((job.sessionID != null && origin == null) || origin?.parentID != null) {
        val kept = keepUnsent(job, next)
        return Reduced(kept.state, Effect.merge(effects, kept.effect))
    }
    if (originIsHere && next.isAnsweringRequest) {
        val kept = keepUnsent(job, next)
        return Reduced(kept.state, Effect.merge(effects, kept.effect))
    }
    val dictated = job.draft.text.trimEnd() != job.base.trimEnd()
    if (originIsHere) {
        val before = next.promptStates.keys
        val composer = next
            .withDraftState(job.draft, dictated = dictated)
            .copy(sharedMessageID = job.sharedMessageID, sharedSessionID = job.sharedSessionID)
        val sent = sendComposer(
            job.delivery, composer, isDeferred = true, keepsDictation = true,
            picks = SendPicks(job.model, job.agent),
        )
        val accepted = sent.state.promptStates.keys.any { it !in before }
        if (!accepted) {
            val kept = keepUnsent(job, next)
            return Reduced(kept.state, Effect.merge(effects, kept.effect))
        }
        // The job's words left the composer; whatever was typed or recorded since stays.
        val merged = sent.state.copy(
            draft = next.draft,
            draftFromDictation = next.draftFromDictation,
            nonSendNewlineDraft = next.nonSendNewlineDraft,
            autocomplete = next.autocomplete,
            composerAttachments = next.composerAttachments,
            voiceCorrection = next.voiceCorrection,
            sharedMessageID = next.sharedMessageID,
            sharedSessionID = next.sharedSessionID,
        )
        return Reduced(merged, Effect.merge(effects, sent.effect))
    }
    // The origin is another screen: a throwaway state of that session sends it, so the live screen
    // keeps its own composer, recording and transcript untouched.
    val shadow = shadowDeliveryState(next, job, origin, dictated)
    val sent = sendComposer(
        job.delivery, shadow, isDeferred = true, keepsDictation = true, shadow = true,
        picks = SendPicks(job.model, job.agent),
    )
    if (sent.state.promptStates.isEmpty()) {
        val kept = keepUnsent(job, next)
        return Reduced(kept.state, Effect.merge(effects, kept.effect))
    }
    return Reduced(next, Effect.merge(effects, sent.effect))
}

/** A minimal state of the job's origin session, so the send runs its normal path without touching this screen. */
private fun SessionFeature.shadowDeliveryState(
    state: State,
    job: DictationFeature.Sending,
    origin: OpenCodeSession?,
    dictated: Boolean,
): State {
    val base = state.copy(
        session = origin,
        familySessions = if (origin != null) listOf(origin) else emptyList(),
        familyRootID = origin?.id,
        items = emptyList(),
        isLoading = false,
        isAwaitingReply = false,
        isExternallyActive = job.wasRunning,
        isUndoingLastMessage = false,
        pendingModel = job.model,
        currentModel = job.model,
        draftProject = job.draftProject,
        outboxDraftID = job.draftID,
        sharedMessageID = job.sharedMessageID,
        sharedSessionID = job.sharedSessionID,
        sharedSend = null,
        requestDock = RequestDockFeature.State(),
        voice = null,
        voiceCorrection = VoiceCorrection(),
        autocomplete = ComposerAutocompleteState(),
        composerAttachments = ComposerAttachmentsFeature.State(),
        dictation = DictationFeature.State(),
        browsingWindowStartID = null,
        promptStates = emptyMap(),
        queuedInputs = emptyList(),
        pendingPromptPositions = emptyMap(),
        queuedInputImages = emptyMap(),
        cancelledInputIDs = emptySet(),
        sentDeliveries = emptyMap(),
        deliveryOverrides = emptyMap(),
        failedSends = emptyList(),
        movingFailedSendID = null,
        optimisticPromptIDs = emptySet(),
        echoedPromptIDs = emptySet(),
        pendingNoticeIDs = emptySet(),
        queuedPicks = emptyMap(),
        callSessionID = null,
        draftBecameSessionID = null,
        promotedPromptIDs = emptyList(),
        agentSelection = state.agentSelection.copy(queuedPicks = emptyMap()),
    ).withDraftState(job.draft, dictated = dictated)
    return base.copy(
        sharedMessageID = job.sharedMessageID,
        sharedSessionID = job.sharedSessionID,
        composerAttachments = base.composerAttachments.copy(sendAfterUploads = null, unstartedUploadIDs = emptyList()),
    )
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
