package ai.opencode.feature.session

import ai.opencode.core.haptics.Haptic
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.map
import ai.opencode.feature.composer.CorrectionCommand
import ai.opencode.feature.composer.CorrectionParser
import ai.opencode.feature.composer.DictationFeature
import ai.opencode.feature.composer.TextSpan
import ai.opencode.feature.session.SessionFeature.Action
import ai.opencode.feature.session.SessionFeature.CancelID
import ai.opencode.feature.session.SessionFeature.State
import kotlin.math.max
import kotlin.math.roundToInt

/** The draft before the last applied voice correction, and where the pen was. */
data class VoiceCorrectionUndo(
    val text: String,
    val lastDictatedSpan: TextSpan?,
    val dictated: Boolean,
)

/** Voice correction's captured selection, last dictated span and one-level undo. */
data class VoiceCorrection(
    val selection: TextSpan? = null,
    val lastDictatedSpan: TextSpan? = null,
    val undo: VoiceCorrectionUndo? = null,
)

private val voiceCorrectionWord = Regex("[\\p{L}\\p{N}]+(?:['’\\-][\\p{L}\\p{N}]+)*")
private val replaceAllWord = Regex("[\\p{L}\\p{N}]+(?:['’\\-.][\\p{L}\\p{N}]+)*")
private const val FUZZY_MIN_LENGTH = 3
private const val FUZZY_TOLERANCE = 0.30

private data class WordSpan(val start: Int, val end: Int, val normalized: String)
private data class Replacement(val start: Int, val end: Int, val text: String)

internal fun State.clearVoiceCorrectionSelection(): State =
    if (voiceCorrection.selection == null) this else copy(voiceCorrection = voiceCorrection.copy(selection = null))

private fun wordSpans(draft: String, scope: TextSpan): List<WordSpan> {
    val text = draft.substring(scope.start, scope.end)
    return voiceCorrectionWord.findAll(text).mapNotNull { match ->
        val normalized = CorrectionParser.normalizeToken(match.value)
        if (normalized.isEmpty()) null else WordSpan(scope.start + match.range.first, scope.start + match.range.last + 1, normalized)
    }.toList()
}

private fun queryTokens(text: String): List<String> =
    voiceCorrectionWord.findAll(text).map { CorrectionParser.normalizeToken(it.value) }.filter { it.isNotEmpty() }.toList()

private fun validSpan(span: TextSpan?, draftLength: Int): TextSpan? =
    span?.takeIf { it.start >= 0 && it.end > it.start && it.end <= draftLength }

private fun editDistance(a: String, b: String): Int {
    var previous = IntArray(b.length + 1) { it }
    var current = IntArray(b.length + 1)
    for (i in 1..a.length) {
        current[0] = i
        for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + cost)
        }
        val swap = previous
        previous = current
        current = swap
    }
    return previous[b.length]
}

private fun findChange(draft: String, scope: TextSpan, from: String, to: String): Replacement? {
    val fromTokens = queryTokens(from)
    if (fromTokens.isEmpty()) return null
    val words = wordSpans(draft, scope)
    if (words.isEmpty()) return null
    val matches = if (fromTokens.size <= words.size) {
        (0..words.size - fromTokens.size).filter { i ->
            fromTokens.indices.all { j -> words[i + j].normalized == fromTokens[j] }
        }
    } else {
        emptyList()
    }
    if (matches.size == 1) {
        val first = matches.single()
        return Replacement(words[first].start, words[first + fromTokens.size - 1].end, to)
    }
    if (matches.size > 1) return null
    if (fromTokens.size != 1) return null
    val query = fromTokens.single()
    if (query.length < FUZZY_MIN_LENGTH) return null
    val scored = words.mapNotNull { word ->
        if (word.normalized.length < FUZZY_MIN_LENGTH) return@mapNotNull null
        val distance = editDistance(query, word.normalized)
        val tolerance = max(1, (max(query.length, word.normalized.length) * FUZZY_TOLERANCE).roundToInt())
        if (distance <= tolerance) word to distance else null
    }
    if (scored.isEmpty()) return null
    val best = scored.minOf { it.second }
    val bestMatches = scored.filter { it.second == best }
    if (bestMatches.size != 1) return null
    val word = bestMatches.single().first
    return Replacement(word.start, word.end, to)
}

private fun lastWordSpan(draft: String, span: TextSpan?): TextSpan? {
    if (span == null) return null
    val last = wordSpans(draft, span).lastOrNull() ?: return null
    return TextSpan(last.start, last.end)
}

private fun SessionFeature.showCorrectionNotice(
    state: State,
    notice: DictationFeature.Notice,
    extra: Effect<Action> = Effect.none(),
    count: Int? = null,
): Reduced<State, Action> {
    val shown = state.withDictationError(null).withDictationNotice(notice, count)
    return Reduced(shown, Effect.merge(extra, scheduleNoticeExpiry(state.dictationRecording)))
}

private fun normalizeReplaceToken(raw: String): String {
    val normalized = CorrectionParser.normalizeToken(raw)
    val parts = normalized.split('-', '.')
    return if (parts.size >= 3 && parts.all { it.length == 1 && it[0].isLetter() }) {
        parts.joinToString("")
    } else {
        normalized
    }
}

private fun findAllReplaceMatches(draft: String, scope: TextSpan, target: String): List<TextSpan> {
    val normalizedTarget = normalizeReplaceToken(target)
    if (normalizedTarget.isEmpty()) return emptyList()
    return replaceAllWord.findAll(draft).mapNotNull { match ->
        val start = match.range.first
        val end = match.range.last + 1
        if (start < scope.start || end > scope.end) return@mapNotNull null
        if (normalizeReplaceToken(match.value) != normalizedTarget) return@mapNotNull null
        TextSpan(start, end)
    }.toList()
}

internal fun SessionFeature.startVoiceCorrection(state: State, selection: TextSpan?): Reduced<State, Action> {
    if (state.hasLiveDictation || state.sendingDictation != null || state.callOwnsAudio) return Reduced(state)
    val captured = validSpan(selection, state.draft.length)
    haptics.play(Haptic.tap)
    val started = DictationFeature.start(
        state.dictation,
        draft = state.draft,
        dictation = dictation,
        origin = DictationFeature.Origin(state.session?.id),
        isCorrection = true,
    )
    val next = state.copy(
        dictation = started.state,
        voiceCorrection = state.voiceCorrection.copy(selection = captured),
    )
    return Reduced(next, Effect.merge(started.effect.map(Action::Dictation), Effect.cancel(CancelID.DictationNotice)))
}

internal fun SessionFeature.voiceCorrectionStopped(
    errorMessage: String?,
    notice: DictationFeature.Notice?,
    state: State,
): Reduced<State, Action> {
    val transcript = state.dictation.correctionTranscript
    if (!state.dictationIsHere) {
        val stopped = stopDictation(
            state.withDictationError(null).withDictationNotice(null).withDictationHold(null).clearVoiceCorrectionSelection(),
        )
        return Reduced(stopped.state, Effect.merge(stopped.effect, Effect.cancel(CancelID.DictationNotice)))
    }
    if (errorMessage != null) haptics.play(Haptic.error)
    val stopped = stopDictation(state.withDictationError(errorMessage).withDictationNotice(null).withDictationHold(null))
    if (errorMessage != null) {
        return Reduced(stopped.state.clearVoiceCorrectionSelection(), Effect.merge(stopped.effect, Effect.cancel(CancelID.DictationNotice)))
    }
    if (notice == DictationFeature.Notice.NoSpeech || transcript.isBlank()) {
        val empty = showCorrectionNotice(
            stopped.state.clearVoiceCorrectionSelection(),
            DictationFeature.Notice.CorrectionEmpty,
            stopped.effect,
        )
        return empty
    }
    val applied = applyVoiceCorrection(stopped.state, CorrectionParser.parse(transcript), stopped.effect)
    return applied
}

internal fun SessionFeature.applyVoiceCorrection(
    state: State,
    command: CorrectionCommand,
    extra: Effect<Action> = Effect.none(),
): Reduced<State, Action> {
    val draft = state.draft
    val selection = validSpan(state.voiceCorrection.selection, draft.length)
    val dictated = validSpan(state.voiceCorrection.lastDictatedSpan, draft.length)
    val cleared = state.clearVoiceCorrectionSelection()
    return when (command) {
        CorrectionCommand.Empty ->
            showCorrectionNotice(cleared, DictationFeature.Notice.CorrectionEmpty, extra)
        CorrectionCommand.Ambiguous ->
            showCorrectionNotice(cleared, DictationFeature.Notice.CorrectionAmbiguous, extra)
        CorrectionCommand.Undo -> undoVoiceCorrection(cleared, extra)
        is CorrectionCommand.Replace -> {
            val range = selection ?: lastWordSpan(draft, dictated)
            if (range == null) {
                showCorrectionNotice(cleared, DictationFeature.Notice.CorrectionNoTarget, extra)
            } else {
                mutateDraft(cleared, range.start, range.end, command.text, extra)
            }
        }
        is CorrectionCommand.ReplaceAll -> {
            val scope = selection ?: dictated
            if (scope == null) {
                showCorrectionNotice(cleared, DictationFeature.Notice.CorrectionNoTarget, extra)
            } else {
                replaceAllInDraft(cleared, scope, command, extra)
            }
        }
        is CorrectionCommand.Literal -> {
            if (selection == null) {
                showCorrectionNotice(cleared, DictationFeature.Notice.CorrectionNoTarget, extra)
            } else {
                mutateDraft(cleared, selection.start, selection.end, command.text, extra)
            }
        }
        is CorrectionCommand.Change -> {
            val scope = selection ?: dictated
            if (scope == null) {
                showCorrectionNotice(cleared, DictationFeature.Notice.CorrectionNoTarget, extra)
            } else {
                val change = findChange(draft, scope, command.from, command.to)
                if (change == null) {
                    showCorrectionNotice(cleared, DictationFeature.Notice.CorrectionAmbiguous, extra)
                } else {
                    mutateDraft(cleared, change.start, change.end, change.text, extra)
                }
            }
        }
    }
}

private fun SessionFeature.replaceAllInDraft(
    state: State,
    scope: TextSpan,
    command: CorrectionCommand.ReplaceAll,
    extra: Effect<Action>,
): Reduced<State, Action> {
    val draft = state.draft
    if (command.target.isEmpty() || command.replacement.isEmpty()) {
        return showCorrectionNotice(state, DictationFeature.Notice.CorrectionAmbiguous, extra)
    }
    if (command.target == command.replacement) {
        return showCorrectionNotice(state, DictationFeature.Notice.CorrectionUnchanged, extra)
    }
    val matches = findAllReplaceMatches(draft, scope, command.target)
    if (matches.isEmpty()) {
        return showCorrectionNotice(state, DictationFeature.Notice.CorrectionUnchanged, extra)
    }
    val updatedBuilder = StringBuilder(draft.length)
    var cursor = 0
    var lastEnd = 0
    for (match in matches) {
        updatedBuilder.append(draft, cursor, match.start)
        updatedBuilder.append(command.replacement)
        cursor = match.end
        lastEnd = updatedBuilder.length
    }
    updatedBuilder.append(draft, cursor, draft.length)
    val updated = updatedBuilder.toString()
    if (updated == draft) {
        return showCorrectionNotice(state, DictationFeature.Notice.CorrectionUnchanged, extra)
    }
    val resultSpanEnd = scope.end + (updated.length - draft.length)
    if (resultSpanEnd <= scope.start) {
        return showCorrectionNotice(state, DictationFeature.Notice.CorrectionAmbiguous, extra)
    }
    val snapshot = VoiceCorrectionUndo(
        text = draft,
        lastDictatedSpan = state.voiceCorrection.lastDictatedSpan,
        dictated = state.draftFromDictation,
    )
    var next = state.withDraft(updated)
        .applyBarEdit()
        .copy(
            draftFromDictation = state.draftFromDictation,
            voiceCorrection = VoiceCorrection(
                selection = null,
                lastDictatedSpan = TextSpan(scope.start, resultSpanEnd),
                undo = snapshot,
            ),
        )
    next = next.copy(
        autocomplete = next.autocomplete.setCaret(
            offset = if (lastEnd < updated.length) lastEnd else null,
            draftLength = updated.length,
        ),
    )
    haptics.play(Haptic.tap)
    return showCorrectionNotice(next, DictationFeature.Notice.CorrectionApplied, extra, count = matches.size)
}

private fun SessionFeature.mutateDraft(
    state: State,
    start: Int,
    end: Int,
    replacement: String,
    extra: Effect<Action>,
): Reduced<State, Action> {
    val draft = state.draft
    if (replacement.isEmpty()) return showCorrectionNotice(state, DictationFeature.Notice.CorrectionAmbiguous, extra)
    if (start < 0 || end <= start || end > draft.length) {
        return showCorrectionNotice(state, DictationFeature.Notice.CorrectionNoTarget, extra)
    }
    val updated = draft.substring(0, start) + replacement + draft.substring(end)
    if (updated == draft) return showCorrectionNotice(state, DictationFeature.Notice.CorrectionUnchanged, extra)
    val insertEnd = start + replacement.length
    val snapshot = VoiceCorrectionUndo(
        text = draft,
        lastDictatedSpan = state.voiceCorrection.lastDictatedSpan,
        dictated = state.draftFromDictation,
    )
    var next = state.withDraft(updated)
        .applyBarEdit()
        .copy(
            draftFromDictation = state.draftFromDictation,
            voiceCorrection = VoiceCorrection(
                selection = null,
                lastDictatedSpan = TextSpan(start, insertEnd),
                undo = snapshot,
            ),
        )
    next = next.copy(
        autocomplete = next.autocomplete.setCaret(
            offset = if (insertEnd < updated.length) insertEnd else null,
            draftLength = updated.length,
        ),
    )
    haptics.play(Haptic.tap)
    return showCorrectionNotice(next, DictationFeature.Notice.CorrectionApplied, extra)
}

internal fun SessionFeature.undoVoiceCorrection(state: State, extra: Effect<Action> = Effect.none()): Reduced<State, Action> {
    val undo = state.voiceCorrection.undo
        ?: return showCorrectionNotice(state.clearVoiceCorrectionSelection(), DictationFeature.Notice.CorrectionNoUndo, extra)
    val restored = undo.text
    var next = state.withDraft(restored)
        .applyBarEdit()
        .copy(
            draftFromDictation = undo.dictated,
            voiceCorrection = VoiceCorrection(
                selection = null,
                lastDictatedSpan = validSpan(undo.lastDictatedSpan, restored.length),
                undo = null,
            ),
        )
    next = next.copy(
        autocomplete = next.autocomplete.setCaret(offset = null, draftLength = restored.length),
    )
    haptics.play(Haptic.tap)
    return showCorrectionNotice(next, DictationFeature.Notice.CorrectionUndone, extra)
}

internal fun SessionFeature.voiceCorrectionUndoTapped(state: State): Reduced<State, Action> {
    if (!state.dictationIsHere || state.hasLiveDictation || state.sendingDictation != null) return Reduced(state)
    return undoVoiceCorrection(state.clearVoiceCorrectionSelection())
}
