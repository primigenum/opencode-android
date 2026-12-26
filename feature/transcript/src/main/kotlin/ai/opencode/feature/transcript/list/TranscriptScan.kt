package ai.opencode.feature.transcript.list

/**
 * Test-only row counting for reconciliation scans: the session's reducers and
 * [NewMessagesMark.firstUnseen] record the rows their scans walk while a test holds a
 * [NewMessagesMark.Companion.Tally] through [withTally], so the test can prove a refresh works on
 * the rows it touched, not on every row of a long session. The slots live in
 * [NewMessagesMark.Companion] beside the mark-span tally, so tests can count either one alone.
 */
object TranscriptScan {
    /** Runs [block] with [tally] counting the rows walked. */
    inline fun <T> withTally(tally: NewMessagesMark.Companion.Tally, block: () -> T): T =
        NewMessagesMark.withScanTally(tally, block)

    /** Counts [rows] walked while a tally is held; a no-op otherwise. Kept public for `:feature:session`. */
    fun record(rows: Int) = NewMessagesMark.recordScan(rows)
}
