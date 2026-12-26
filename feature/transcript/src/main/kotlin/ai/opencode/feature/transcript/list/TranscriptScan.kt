package ai.opencode.feature.transcript.list

/**
 * The one test-only row-counting seam: [NewMessagesMark] and the session's reducers record the
 * rows their scans walk while a test holds a [NewMessagesMark.Companion.Tally] through
 * [withTally], so the test can prove a refresh works on the rows it touched, not on every row of
 * a long session. The slot lives in [NewMessagesMark.Companion]; both entry points share it.
 */
object TranscriptScan {
    /** Runs [block] with [tally] counting the rows walked. */
    inline fun <T> withTally(tally: NewMessagesMark.Companion.Tally, block: () -> T): T =
        NewMessagesMark.withTally(tally, block)

    /** Counts [rows] walked while a tally is held; a no-op otherwise. Kept public for `:feature:session`. */
    fun record(rows: Int) = NewMessagesMark.recordSpan(rows)
}
