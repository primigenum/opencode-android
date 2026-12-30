package ai.opencode.feature.composer

import ai.opencode.core.dependencies.Dependency
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.log.AppLog
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.Reducer
import ai.opencode.core.store.cancellable
import ai.opencode.core.strings.localized
import ai.opencode.server.model.OpenCodeDelivery
import ai.opencode.server.model.OpenCodeModelRef
import ai.opencode.server.model.OpenCodeProject
import ai.opencode.server.model.OpenCodeSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import java.time.Duration
import java.time.Instant

/**
 * The composer's dictation: press tokens, tap vs hold decided at the lift, lock, cancel, and where
 * the words land. The session reducer embeds it and owns the draft: the helpers ([start], [stop],
 * [finish], [ends], [discardPending]) take the draft's text and return the next state with their
 * effect.
 */
object DictationFeature : Reducer<DictationFeature.State, DictationFeature.Action> {
    sealed interface Phase {
        data object Idle : Phase

        /** Mic is on but the engine is still setting up (possibly installing the language): no words yet. */
        data object Preparing : Phase
        data object Recording : Phase

        /**
         * The mic was stopped intentionally and the engine is finalizing; its last
         * (often only) transcript is still welcome in the draft. With a delivery,
         * the draft is sent that way once it lands.
         */
        data class Finishing(val send: OpenCodeDelivery?) : Phase
    }

    data class Sending(
        val recording: Int,
        /** The client press that produced the WAV, so Cancel can discard it before the POST. */
        val press: Int = 0,
        /** The draft it sends; this reducer only rewrites its text. */
        val draft: DraftState,
        val delivery: OpenCodeDelivery,
        val base: String = "",
        /** The session it was sent in; null for a draft. It goes out only there. */
        val sessionID: String? = null,
        /**
         * The origin screen's session, copied when the job leaves its screen: sends from another
         * screen build a throwaway origin state from it, so the job follows the origin immutably.
         */
        val origin: OpenCodeSession? = null,
        /** The model and agent the send applies, captured with the job. */
        val model: OpenCodeModelRef? = null,
        val agent: String? = null,
        /** A draft origin's project and outbox lane, when it has no session yet. */
        val draftProject: OpenCodeProject? = null,
        val draftID: String? = null,
        /** [draftID] was minted at detach for a plain new-session draft, not an existing unsent lane. */
        val mintsDraftLane: Boolean = false,
        /** Whether the origin was running when the job was created (a shadow send's run state). */
        val wasRunning: Boolean = false,
        /** A share sheet's IDs for this send, kept off the composer once the job takes them. */
        val sharedMessageID: String? = null,
        val sharedSessionID: String? = null,
    )

    data class Hold(
        /** The draft as it will read with the words so far, typed text first. */
        val text: String,
        /** Slid up or tapped: recording continues hands-free until Send or Cancel. */
        val isLocked: Boolean = false,
        /**
         * What letting go will do instead of sending, while the finger is still
         * down: sliding only arms; releasing commits. A recording locked by
         * sliding keeps [Arm.Lock]; a tap leaves it null.
         */
        val armed: Arm? = null,
    ) {
        enum class Arm { Lock, Cancel }

        /** What the screen draws of a hold: everything but its words. */
        data class Pose(val isLocked: Boolean = false, val armed: Arm? = null)

        val pose: Pose get() = Pose(isLocked, armed)
    }

    data class Discarded(val recording: Int, val press: Int)

    /** Which session a recording belongs to; a draft is null. */
    data class Origin(val sessionID: String?)

    /** A quiet, non-error outcome of a finished recording; the UI resolves the text. */
    enum class Notice {
        NoSpeech,
        CorrectionApplied,
        CorrectionUndone,
        CorrectionAmbiguous,
        CorrectionNoTarget,
        CorrectionEmpty,
        CorrectionNoUndo,
        CorrectionUnchanged,
    }

    data class Carried(
        val phase: Phase,
        val recording: Int,
        val press: Int,
        val hold: Hold?,
        val transcript: String,
        /** Earlier recordings still finalizing for the session they were sent in. */
        val sendings: List<Sending> = emptyList(),
        /** It was answering a pending request here: it ends with this screen instead of following to the next. */
        val isAnswer: Boolean = false,
        /** A voice-correction recording: it never lands in the draft and is dropped across screens. */
        val isCorrection: Boolean = false,
        /** The session the recording belongs to; a draft is null. */
        val origin: Origin = Origin(sessionID = null),
        /** The typed text before the recording, spaced for its words. */
        val base: String = "",
    )

    data class State(
        val phase: Phase = Phase.Idle,
        val error: String? = null,
        /** A quiet notice after the last recording (e.g. no speech detected); cleared like the error. */
        val notice: Notice? = null,
        /** What was typed before the recording, spaced for its words to follow. */
        val base: String = "",
        /**
         * Which recording the dictation events belong to. A recording let go to send leaves
         * its delivery job in [sendings] and bumps this, so the next recording starts a new one.
         */
        val recording: Int = 0,
        /** The client's token for the live recording's press, so a late stop or cancel only ends its own press. */
        val press: Int = 0,
        /** Recordings let go to send whose last words are still finalizing; each goes out on its own. */
        val sendings: List<Sending> = emptyList(),
        /** When the last recording ended (sent, stopped, cancelled or yielded), for Raise to Talk's grace after it. */
        val endedAt: Instant? = null,
        /**
         * Recording a message by voice, Telegram style: the mic was held (and maybe
         * locked), words collect here instead of in the draft, and they are sent
         * when recording ends. Null for TalkBack's tap-to-dictate, which streams
         * into the draft.
         */
        val hold: Hold? = null,
        /** `stopped` scheduled `deferredSendReady`; meanwhile the draft edit observer must not strip the attachments. */
        val sendPending: Boolean = false,
        /** An answer's recording carried from the last screen, to be discarded when this screen's task starts. */
        val discarded: Discarded? = null,
        /**
         * The session the recording belongs to; null in the state means whichever screen holds it.
         * A recording hidden on another session carries its origin so only that session's screen
         * shows it and its words land there.
         */
        val origin: Origin? = null,
        /** A tap-to-dictate recording's words while hidden from the screen's draft. */
        val detachedTranscript: String? = null,
        /** A correction recording: its words go to the deterministic parser, never into the draft. */
        val isCorrection: Boolean = false,
        /** The live correction recording's latest transcript, kept off the draft. */
        val correctionTranscript: String = "",
        val noticeCount: Int? = null,
    ) {
        /** The latest delivery job, for callers that only expect one. */
        val sending: Sending? get() = sendings.lastOrNull()

        fun withSendings(value: List<Sending>): State = copy(sendings = value)

        /** Whether this recording is shown on [sessionID]'s screen (a draft is null). */
        fun visibleOn(sessionID: String?): Boolean = origin == null || origin.sessionID == sessionID

        val isDictating: Boolean get() = phase == Phase.Preparing || phase == Phase.Recording
        val isPreparing: Boolean get() = phase == Phase.Preparing
        val isFinishing: Boolean get() = phase is Phase.Finishing

        /** Recording, or finalizing its last words. */
        val hasLive: Boolean get() = isDictating || isFinishing

        /**
         * Raise to Talk never starts a call while the mic records or finalizes a
         * message, nor within [RAISE_TO_TALK_GRACE] after one ends.
         */
        fun blocksRaise(now: () -> Instant): Boolean {
            if (hasLive || sendings.isNotEmpty()) return true
            val ended = endedAt ?: return false
            return Duration.between(ended, now()).toMillis() < RAISE_TO_TALK_GRACE.toMillis()
        }

        /** The words heard so far, without what was typed before them. */
        fun transcript(draft: String): String {
            detachedTranscript?.let { return it }
            val text = hold?.text ?: draft
            return if (text.startsWith(base)) text.substring(base.length) else ""
        }

        /**
         * Shows the words after what was typed: in the hold while the mic is held
         * or locked (the returned text is null), otherwise the updated draft text.
         */
        fun show(transcript: String): Pair<State, String?> {
            val text = base + transcript
            if (hold != null) return copy(hold = hold.copy(text = text)) to null
            return this to text
        }

        /**
         * The typed text changed under a running recording (something shared, Catch
         * Up's composer coming back): its words follow the new text. Returns the
         * next state and the draft text to set, if any.
         */
        fun rebase(typed: String, draft: String): Pair<State, String?> {
            val current = transcript(draft)
            val rebased = copy(base = base(after = typed))
            if (rebased.hold != null) return rebased.show(current).first to typed
            return rebased.show(current)
        }

        fun enterBackground(): State {
            val phase = phase
            // Delivery jobs belong to their origin and keep going; only the legacy in-place
            // finalizing (a request's answer) stays a draft.
            return if (phase is Phase.Finishing && phase.send != null) copy(phase = Phase.Finishing(send = null)) else this
        }

        companion object {
            /**
             * How long after a recording ends Raise to Talk stays quiet: lifting the
             * phone to read what was just dictated often covers the proximity
             * sensor. 3 s outlasts that.
             */
            val RAISE_TO_TALK_GRACE: Duration = Duration.ofSeconds(3)

            fun base(after: String): String =
                if (after.isEmpty() || after.endsWith(" ") || after.endsWith("\n")) after else "$after "
        }
    }

    sealed interface Action {
        data object MicTapped : Action

        /** Touch down on the mic: dictate while held. */
        data object MicPressBegan : Action

        /** Finger slid onto or off the lock or cancel zone while holding the mic. */
        data class MicPressArmed(val arm: Hold.Arm?) : Action

        /** Let go of a held mic: lock or cancel if armed, otherwise finish and send. */
        data object MicPressReleased : Action

        /** Tapped the mic (didn't hold): lock into hands-free recording. */
        data object MicPressLocked : Action

        /** The system took a held mic's touch (a call, the app leaving): lock so the words wait for Stop or Send. */
        data object MicPressInterrupted : Action

        /** Tapped Cancel in the locked dictation bar, or released on Slide to cancel. */
        data object MicPressCancelled : Action

        /** Tapped Stop in the dictation bar: finish and place the words in the draft. */
        data object InsertTapped : Action

        /** Tapped Send in the dictation bar: finish, then send the draft with the default delivery (steer). */
        data object SendTapped : Action

        /** Chose Queue from Send's menu in the dictation bar mid-run. */
        data object QueueTapped : Action

        /** Stop on the dictation notification: finish into the draft, never send. */
        data object StopRequested : Action

        /** Cancel on the delivery notification: discard this job before it posts. */
        data class CancelSending(val recording: Int) : Action

        /** Tapped × on the composer's error or notice. */
        data object ErrorDismissed : Action

        /** A quiet notice's timer ran out; a stale timer never clears a newer recording's notice. */
        data class NoticeExpired(val recording: Int = 0) : Action
        data object Ready : Action
        data class Updated(val transcript: String, val recording: Int = 0) : Action
        data class Stopped(val errorMessage: String?, val recording: Int = 0, val notice: Notice? = null) : Action
    }

    data class CancelID(val recording: Int)

    private val dictation by Dependency(DictationClient)
    private val haptics by Dependency(HapticsClient)

    override fun reduce(state: State, action: Action): Reduced<State, Action> {
        when (action) {
            is Action.MicPressArmed -> {
                val hold = state.hold
                if (hold == null || hold.isLocked || hold.armed == action.arm || !state.isDictating) return Reduced(state)
                // The same for lock and cancel: a tap arming, a tick disarming.
                haptics.play(if (action.arm == null) Haptic.selection else Haptic.threshold)
                return Reduced(state.copy(hold = hold.copy(armed = action.arm)))
            }

            Action.MicPressInterrupted, Action.MicPressLocked -> {
                // The permission prompt, a banner, another finger, or the app leaving:
                // none of them is a choice to stop or send, so recording carries on
                // locked and the user picks Stop or Send.
                val hold = state.hold
                if (hold == null || hold.isLocked || !state.isDictating) return Reduced(state)
                if (action == Action.MicPressLocked) haptics.play(Haptic.selection)
                return Reduced(state.copy(hold = hold.copy(isLocked = true, armed = null)))
            }

            Action.InsertTapped -> {
                if (!state.isDictating) return Reduced(state)
                haptics.play(Haptic.tap)
                return finish(state, send = null, dictation = dictation)
            }

            Action.StopRequested -> {
                // Stop on the notification: like the bar's Stop, the words go to the
                // draft. Delivery jobs already sent aren't touched.
                val phase = state.phase
                if (phase is Phase.Finishing && phase.send != null) {
                    return Reduced(state.copy(phase = Phase.Finishing(send = null)), ends(state.press, DictationEnd.Insert, dictation))
                }
                return finish(state, send = null, dictation = dictation)
            }

            Action.SendTapped, Action.QueueTapped -> {
                val delivery = if (action == Action.QueueTapped) OpenCodeDelivery.Queue else OpenCodeDelivery.Steer
                if (state.phase == Phase.Finishing(send = null)) {
                    // Send after Stop, while the last words are still landing: they go
                    // out with the draft instead.
                    haptics.play(Haptic.tap)
                    return Reduced(state.copy(phase = Phase.Finishing(send = delivery)), ends(state.press, DictationEnd.Send, dictation))
                }
                if (!state.isDictating) return Reduced(state)
                haptics.play(Haptic.tap)
                return finish(state, send = delivery, dictation = dictation)
            }

            Action.ErrorDismissed -> return Reduced(state.copy(error = null, notice = null, noticeCount = null))

            is Action.NoticeExpired -> return Reduced(
                if (action.recording == state.recording) state.copy(notice = null, noticeCount = null) else state,
            )

            Action.Ready -> {
                if (state.phase != Phase.Preparing) return Reduced(state)
                return Reduced(state.copy(phase = Phase.Recording))
            }

            is Action.Updated -> {
                if (action.recording != state.recording) {
                    val index = state.sendings.indexOfFirst { it.recording == action.recording }
                    if (index >= 0) {
                        val sending = state.sendings[index]
                        return Reduced(state.withSendings(state.sendings.toMutableList().also {
                            it[index] = sending.copy(draft = sending.draft.copy(text = sending.base + action.transcript))
                        }))
                    }
                }
                if (action.recording == state.recording && state.isCorrection) {
                    return Reduced(state.copy(correctionTranscript = action.transcript))
                }
                // The live recording's words: the session reducer places them.
                return Reduced(state)
            }

            is Action.Stopped -> {
                if (action.recording != state.recording) return Reduced(state)
                return Reduced(state.copy(notice = action.notice, noticeCount = null))
            }

            Action.MicTapped, Action.MicPressBegan, Action.MicPressReleased, Action.MicPressCancelled ->
                return Reduced(state)

            // Delivery jobs live in the session's state; this reducer only mirrors their text.
            is Action.CancelSending -> return Reduced(state)
        }
    }

    /**
     * Starts a recording after [draft]'s typed text. The mic starts now, from the
     * touch (`DictationClient.begin`); the effect only adopts the press's recording.
     */
    fun start(
        state: State,
        draft: String,
        dictation: DictationClient,
        origin: Origin = Origin(sessionID = null),
        isCorrection: Boolean = false,
    ): Reduced<State, Action> {
        // The engine streams whole-session transcripts; they land after whatever
        // was already typed. The base lives in state: the recording keeps it while
        // hidden on another screen.
        val recording = state.recording
        val press = dictation.begin()
        val next = state.copy(
            error = null,
            notice = null,
            noticeCount = null,
            phase = Phase.Preparing,
            base = State.base(after = draft),
            press = press,
            origin = origin,
            detachedTranscript = null,
            isCorrection = isCorrection,
            correctionTranscript = "",
        )
        val effect = Effect.run<Action>(
            onError = { error, send ->
                dictationErrorLog(error)?.let { line ->
                    if (error is DictationNoSpeech) AppLog.voice.notice(line) else AppLog.voice.error(line)
                }
                val stopped = when {
                    error is CancellationException -> Action.Stopped(errorMessage = null, recording = recording)
                    error is DictationNoSpeech ->
                        Action.Stopped(errorMessage = null, recording = recording, notice = Notice.NoSpeech)
                    error is DictationError -> Action.Stopped(errorMessage = error.errorDescription, recording = recording)
                    else -> {
                        // Never the system's own text: it goes to the log.
                        AppLog.voice.error("Dictation failed (${error::class.java.name})")
                        Action.Stopped(
                            errorMessage = localized(R.string.composer_dictation_recognizer_failed),
                            recording = recording,
                        )
                    }
                }
                send(stopped)
            },
        ) { send ->
            DictationLatency.mark("effect_start")
            val transcripts = try {
                dictation.start(press)
            } catch (cancellation: CancellationException) {
                // A cancelled effect sends nothing.
                if (!currentCoroutineContext().isActive) throw cancellation
                // Stopped before it reached the mic, or it yielded the audio to a
                // call: over, with no words.
                send(Action.Stopped(errorMessage = null, recording = recording))
                return@run
            }
            send(Action.Ready)
            // Leaving the effect (cancelled) cancels the channel: capture stops.
            transcripts.consumeEach { send(Action.Updated(it, recording = recording)) }
            send(Action.Stopped(errorMessage = null, recording = recording))
        }.cancellable(CancelID(recording), cancelInFlight = true)
        return Reduced(next, effect)
    }

    /**
     * Discards dictation: tears down the mic at once, drops audio not yet
     * transcribed, and cancels the transcript stream so nothing else lands in the
     * draft. For cancels, sends and manual edits. Safe to call unconditionally.
     */
    fun stop(state: State, endedAt: Instant?, dictation: DictationClient): Reduced<State, Action> {
        val phase = state.phase
        var next = state.copy(
            phase = Phase.Idle,
            hold = null,
            origin = null,
            detachedTranscript = null,
            isCorrection = false,
            correctionTranscript = "",
        )
        if (phase == Phase.Idle) return Reduced(next)
        if (endedAt != null) next = next.copy(endedAt = endedAt)
        val press = state.press
        return Reduced(
            next,
            Effect.merge(
                Effect.cancel(CancelID(state.recording)),
                Effect.run { dictation.cancel(press) },
            ),
        )
    }

    /**
     * Finishes dictation intentionally: stops capture but keeps the transcript
     * stream alive so the engine's finalized text still lands in the draft.
     */
    fun finish(state: State, send: OpenCodeDelivery?, dictation: DictationClient): Reduced<State, Action> {
        if (!state.isDictating) return Reduced(state)
        val press = state.press
        val end = if (send == null) DictationEnd.Insert else DictationEnd.Send
        return Reduced(
            state.copy(phase = Phase.Finishing(send = send)),
            Effect.run {
                dictation.ends(press, end)
                dictation.stop(press)
            },
        )
    }

    /** Tells the client how [press] ends now, for the audio hold after it. */
    fun ends(press: Int, end: DictationEnd, dictation: DictationClient): Effect<Action> =
        Effect.run { dictation.ends(press, end) }

    fun discardPending(state: State, dictation: DictationClient): Reduced<State, Action> {
        val discarded = state.discarded ?: return Reduced(state)
        return Reduced(
            state.copy(discarded = null),
            Effect.merge(
                Effect.cancel(CancelID(discarded.recording)),
                Effect.run { dictation.cancel(discarded.press) },
            ),
        )
    }
}
