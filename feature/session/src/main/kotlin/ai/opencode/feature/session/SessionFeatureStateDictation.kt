package ai.opencode.feature.session

import ai.opencode.feature.composer.DraftState
import ai.opencode.core.dependencies.DateClient
import ai.opencode.core.dependencies.dependency
import ai.opencode.feature.session.SessionFeature.State
import ai.opencode.feature.composer.DictationFeature
import ai.opencode.feature.composer.SharedComposerDraft
import ai.opencode.server.model.OpenCodeSession
import java.time.Instant

// The composer's dictation. `raiseToTalkGrace` stays in `State`'s companion (`SessionFeature.kt`).

/** Whether this screen's composer and bar show the recording (a draft is its own screen). */
val State.dictationIsHere: Boolean get() = dictation.visibleOn(session?.id)

val State.isDictating: Boolean get() = dictationIsHere && dictation.isDictating
val State.isPreparingDictation: Boolean get() = dictationIsHere && dictation.isPreparing
val State.isFinishingDictation: Boolean get() = dictationIsHere && dictation.isFinishing
/** A voice-correction recording is live on this screen: no partial or transcript reaches the draft. */
val State.isVoiceCorrecting: Boolean get() = dictationIsHere && dictation.isCorrection && dictation.hasLive
/** The correction recording is heard and its final transcript is being computed. */
val State.isFinishingVoiceCorrection: Boolean get() = dictationIsHere && dictation.isCorrection && dictation.isFinishing

/**
 * The words the dictation bar paints: a held or locked recording's provisional transcript (without
 * the typed base), or the words it just landed while the bar fades out. Empty with nothing to draw.
 */
val State.dictationBarTranscript: String
    get() {
        if (!dictationIsHere || dictation.isCorrection) return ""
        // A tap-to-dictate recording shows its words in the field, not in a bar.
        if (dictation.hold == null && dictation.isDictating) return ""
        return dictation.transcript(draft)
    }

/** Recording, or finalizing its last words, on this screen or another. */
val State.hasLiveDictation: Boolean get() = dictation.hasLive

/** Recording, or finalizing its last words, in this screen's composer. */
val State.hasLiveDictationHere: Boolean get() = dictationIsHere && dictation.hasLive

/** Whether [sending]'s delivery origin is this screen: its session, or for a draft the lane it sent from. */
fun State.isDeliveryOrigin(sending: DictationFeature.Sending): Boolean {
    val sessionID = sending.sessionID
    if (sessionID != null) return sessionID == session?.id
    if (session != null) return false
    // A draft holds its sending only while it has that lane: a new draft with no lane yet is not
    // the origin of a job another draft minted for its own.
    return sending.draftID == null || outboxDraftID == sending.draftID
}

/** A draft lane's open jobs become the created session's: they deliver and keep their words there. */
fun State.migratingDraftSendings(draftID: String?, session: OpenCodeSession): State {
    if (draftID == null || dictation.sendings.none { it.sessionID == null && it.draftID == draftID }) return this
    return withSendingDictations(
        dictation.sendings.map { sending ->
            if (sending.sessionID == null && sending.draftID == draftID) {
                sending.copy(
                    sessionID = session.id,
                    // The shadow send builds the origin screen from this; without it a job from another
                    // screen has no origin to deliver to and its words would fall back to a draft.
                    origin = sending.origin?.takeIf { it.id == session.id } ?: session,
                )
            } else {
                sending
            }
        },
    )
}

/** The latest send from another recording whose session is this screen's. */
val State.sendingDictationHere: DictationFeature.Sending?
    get() = sendingDictations.lastOrNull { isDeliveryOrigin(it) }

/** Raise to Talk never starts a call while the mic records or finalizes a message, nor within the grace after one ends. */
fun State.dictationBlocksRaise(now: () -> Instant = { dependency(DateClient).now() }): Boolean = dictation.blocksRaise(now)

/** Shows the words after what was typed: in the hold while the mic is held or locked, otherwise in the draft. */
fun State.showDictation(transcript: String): State {
    if (!dictationIsHere) {
        val hold = dictation.hold
        return if (hold != null) {
            updateDictation { it.copy(hold = hold.copy(text = it.base + transcript)) }
        } else {
            withDictationDetachedTranscript(transcript)
        }
    }
    val (updated, text) = dictation.show(transcript)
    val next = copy(dictation = updated.copy(detachedTranscript = null))
    if (text == null || text == draft) return next
    // The words land at the end: the caret the reader left mid-draft goes.
    // Only real words make the draft dictated; an empty result just re-shows the typed base.
    val shown = if (transcript.isEmpty()) next.withDraft(text) else next.withDictatedDraft(text)
    return shown.copy(autocomplete = shown.autocomplete.setCaret(offset = null, draftLength = text.length))
}

/** The composer as typed, without the running recording's words. */
val State.composerWithoutDictation: DraftState
    get() {
        val composer = draftState
        if (hasLiveDictationHere && dictationHold == null) {
            return composer.copy(text = if (dictationBase.endsWith(" ")) dictationBase.dropLast(1) else dictationBase)
        }
        return composer
    }

/** The typed text changed under a running recording: its words follow the new text. */
fun State.rebaseDictation(typed: String): State {
    if (!dictationIsHere) return withDraft(typed)
    val (dictation, text) = dictation.rebase(typed, draft)
    val next = copy(dictation = dictation)
    // Typing over live words rewrites them, so the draft keeps the origin it had.
    return if (text != null) next.withDraft(text).copy(draftFromDictation = draftFromDictation) else next
}

val State.carriedDictation: DictationFeature.Carried?
    get() {
        if (!dictation.hasLive && dictation.sendings.isEmpty()) return null
        return DictationFeature.Carried(
            phase = dictation.phase,
            recording = dictationRecording,
            press = dictationPress,
            hold = dictation.hold,
            transcript = dictation.transcript(draft),
            sendings = dictation.sendings,
            isAnswer = isAnsweringRequest && hasLiveDictationHere,
            isCorrection = dictation.isCorrection,
            origin = dictation.origin ?: DictationFeature.Origin(session?.id),
            base = dictation.base,
        )
    }

/** Text typed into the composer by the app: a running recording's words follow it. */
fun State.setTyped(text: String): State = if (hasLiveDictationHere) rebaseDictation(text) else withDraft(text)

/** Text the app adds below what's already typed, never over it, and once. */
fun State.typeBelow(text: String): State {
    val added = text.trim()
    return when {
        draft.isEmpty() -> setTyped(text)
        !hasLiveDictationHere && added.isNotEmpty() && !draft.contains(added) -> withDraft(SharedComposerDraft.joined(draft, text))
        else -> this
    }
}

/** Words that won't be sent after all land in this composer, after what's there, with their attachments. */
fun State.keepAsDraft(kept: DraftState): State {
    val next = applySessionComposer { it.appending(kept) }
    return if (next.parkedComposer == null) next.clearEditedUndoDraft() else next
}

/** Takes over a recording from the screen this one replaces. */
fun State.adoptDictation(carried: DictationFeature.Carried): State {
    var next = withDictationRecording(carried.recording)
        .withDictationPress(carried.press)
        .withSendingDictations(carried.sendings)
    if (carried.isCorrection) next = next.withDictationIsCorrection(false).withDictationCorrectionTranscript("")
    if (carried.phase == DictationFeature.Phase.Idle) return next
    if (carried.isAnswer || carried.isCorrection) {
        // An answer's or a correction's words never land in another session: the mic stops when this screen's task starts.
        return next.withDictationPhase(DictationFeature.Phase.Idle)
            .withDictationHold(null)
            .withDictationOrigin(null)
            .withDictationDetachedTranscript(null)
            .withDictationIsCorrection(false)
            .withDictationCorrectionTranscript("")
            .withDiscardedDictation(DictationFeature.Discarded(carried.recording, carried.press))
            .withDictationRecording(next.dictationRecording + 1)
    }
    val origin = carried.origin
    val phase = carried.phase.let { if (it is DictationFeature.Phase.Finishing && it.send != null) DictationFeature.Phase.Finishing(send = null) else it }
    if (origin.sessionID != next.session?.id) {
        // The recording belongs to another session: it stays alive out of this composer.
        next = next.withDictationOrigin(origin)
            .withDictationPhase(phase)
            .withDictationBase(carried.base)
        val carriedHold = carried.hold
        if (carriedHold != null) {
            val hold = if (carriedHold.isLocked) carriedHold else carriedHold.copy(isLocked = true, armed = null)
            return next.withDictationHold(hold).withDictationDetachedTranscript(null)
        }
        return next.withDictationHold(null).withDictationDetachedTranscript(carried.transcript)
    }
    // A message's recording is never an answer: the request waits for it.
    if (next.isAnsweringRequest) next = next.endAnswering()
    next = next.withDictationOrigin(origin)
        .withDictationPhase(phase)
        .withDictationBase(carried.base)
        .withDictationDetachedTranscript(null)
    carried.hold?.let { carriedHold ->
        val hold = if (carriedHold.isLocked) carriedHold else carriedHold.copy(isLocked = true, armed = null)
        next = next.withDictationHold(hold.copy(text = next.draft))
    } ?: run { next = next.withDictationHold(null) }
    return next.showDictation(carried.transcript)
}

/** A dictated message on its way to Send: a request arriving meanwhile waits for it. */
val State.dictationSendPending: Boolean
    get() = dictation.sendPending || dictation.sendings.any { isDeliveryOrigin(it) }
fun State.withDictationSendPending(value: Boolean): State = updateDictation { it.copy(sendPending = value) }
/** An answer's recording carried here from the screen it answered on, to stop as this screen's task starts. */
val State.discardedDictation: DictationFeature.Discarded? get() = dictation.discarded
fun State.withDiscardedDictation(value: DictationFeature.Discarded?): State = updateDictation { it.copy(discarded = value) }
