package ai.opencode.server.live

/**
 * The identity a durable stream frame carries in its envelope: top-level `id` plus
 * `durable.{aggregateID,seq,version}`. Kept outside [ai.opencode.server.live.EventPayload] so a
 * semantic `data.id` (a shell's or project's id) can never be mistaken for the event id.
 */
internal data class DurableEventIdentity(
    val id: String?,
    val aggregateID: String,
    val seq: Long,
    val version: Int? = null,
)

/**
 * Tracks the last durable sequence seen per aggregate on one stream connection. A durable frame's
 * `seq` is contiguous per aggregate: the first frame sets the base, `seq == last + 1` advances,
 * anything at or below [Position.seq] is a duplicate delivery, and anything beyond the next
 * expected sequence is a gap the caller settles with a bounded REST resync. Ephemeral frames
 * carry no identity and never touch the cursor. Not thread-safe: use from one stream loop.
 */
internal class DurableEventCursor {
    data class Position(val seq: Long, val eventID: String?, val version: Int?)

    sealed interface Observation {
        data object Accepted : Observation
        data object Duplicate : Observation
        data class Gap(val expectedSeq: Long, val observedSeq: Long) : Observation
    }

    private val lock = Any()
    private val positions = HashMap<String, Position>()

    fun position(aggregateID: String): Position? = synchronized(lock) { positions[aggregateID] }

    fun observe(identity: DurableEventIdentity): Observation = synchronized(lock) {
        val current = positions[identity.aggregateID]
        when {
            current == null -> {
                positions[identity.aggregateID] = Position(identity.seq, identity.id, identity.version)
                Observation.Accepted
            }
            identity.seq <= current.seq -> Observation.Duplicate
            identity.seq == current.seq + 1 -> {
                positions[identity.aggregateID] = Position(identity.seq, identity.id, identity.version)
                Observation.Accepted
            }
            else -> {
                // Skip the missing frames for good: the REST resync settles what the stream lost,
                // and the next contiguous frame after this one is accepted without a second gap.
                positions[identity.aggregateID] = Position(identity.seq, identity.id, identity.version)
                Observation.Gap(expectedSeq = current.seq + 1, observedSeq = identity.seq)
            }
        }
    }
}
