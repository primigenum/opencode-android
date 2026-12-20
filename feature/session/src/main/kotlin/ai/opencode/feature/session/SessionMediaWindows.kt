package ai.opencode.feature.session

import ai.opencode.core.sharing.FileDirectory
import ai.opencode.core.sharing.SharedKey
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.server.model.AgentFileReference
import ai.opencode.server.model.OpenCodeImageAttachment
import ai.opencode.server.model.OpenCodeSession
import java.time.Instant
import kotlinx.serialization.Serializable

/** One session whose media feeds a window: its identity, folder and stale checks. */
@Serializable
data class SessionMediaSource(
    val sessionID: String,
    val directory: String? = null,
    val updatedAtMillis: Long = 0,
    val revertMessageID: String? = null,
    val projectID: String? = null,
)

/** The source of a session's media window, as stored beside its refs. */
fun OpenCodeSession.toMediaSource(): SessionMediaSource = SessionMediaSource(
    sessionID = id,
    directory = directory,
    updatedAtMillis = updatedAt.toEpochMilli(),
    revertMessageID = revertMessageID,
    projectID = projectID,
)

/**
 * One item of a session's media window, kept without its pixels: an image's [OpenCodeImageAttachment.data]
 * and a file's thumbnail are always empty, so reopening the window reloads them from their hash.
 */
@Serializable
data class SessionMediaRef(
    val id: String,
    val origin: SessionMedia.Origin,
    val dateMillis: Long? = null,
    val image: OpenCodeImageAttachment? = null,
    val file: AgentFileReference? = null,
    /** A file card's title and type; an image's live on its attachment. */
    val name: String? = null,
    val mime: String? = null,
    val thumbnail: OpenCodeImageAttachment? = null,
    /** A reply's file card or a file in a temporary folder, checked before it shows. */
    val needsCheck: Boolean = false,
    /** The session whose message held this item, and its folder; null on legacy refs. */
    val sessionID: String? = null,
    val directory: String? = null,
)

/** One session source's incremental state: its buffered Media items and where its scan stopped. */
@Serializable
data class SessionMediaSnapshot(
    /** This source's buffered Media items, newest first; may exceed the 25-item window tail. */
    val items: List<SessionMediaRef> = emptyList(),
    val updatedAtMillis: Long = 0,
    /** The newest message read in this source: the anchor a refresh pages back to. */
    val newestMessageID: String? = null,
    /** The scan reached the start of the session's history. */
    val exhausted: Boolean = false,
    val lastAccessedMillis: Long = 0,
    /** [formatVersion] for current source-aware snapshots; v2 and older decode but are not served. */
    val version: Int = legacyVersion,
    /** The session this window was scanned from; null on legacy snapshots. */
    val source: SessionMediaSource? = null,
    /** The next older page to read for this source; null when none is known or [exhausted]. */
    val nextCursor: String? = null,
    /** The last attempt on this source failed and must not be retried in a loop. */
    val failed: Boolean = false,
    /** Root source only: signature of the family this window was assembled from. */
    val familySignature: String? = null,
    /** Whether [source]'s revert boundary was already crossed while scanning its history. */
    val revertBoundaryReached: Boolean = false,
    /** Timestamp of the oldest transcript row read for this source, bounding its next page. */
    val oldestReadMillis: Long? = null,
) {
    /** A current-format snapshot whose refs all carry its source's session and folder. */
    val isSourceAware: Boolean
        get() {
            val source = source ?: return false
            return version == formatVersion &&
                items.all { it.sessionID == source.sessionID && it.directory == source.directory }
        }

    companion object {
        /**
         * The family-Media wire format: refs carry their source and every Media kind. Bumped from
         * 2 so descendant snapshots that held images only are rescanned for video and audio.
         */
        const val formatVersion = 3

        /** Snapshots written before refs carried their source: decoded safely, never served. */
        const val legacyVersion = 1
    }
}

/** The key of one session source's cached window. */
internal fun sessionMediaWindowKey(serverID: String, sessionID: String): String = "$serverID|$sessionID"

/**
 * Media windows by `serverID|sessionID`, the most recently used [SessionMediaWindows.maximumSessions]
 * kept: a window past its [SessionMediaWindows.maximumAgeMillis] is fetched again.
 */
@Serializable
data class SessionMediaWindows(
    val entries: Map<String, SessionMediaSnapshot> = emptyMap(),
    val order: List<String> = emptyList(),
) {
    operator fun get(key: String): SessionMediaSnapshot? = entries[key]

    /** The kept window for [key], or null once it is older than [maximumAgeMillis] or a legacy snapshot. */
    fun matching(key: String, nowMillis: Long): SessionMediaSnapshot? =
        entries[key]?.takeIf { it.isFresh(nowMillis) && it.isSourceAware }

    /**
     * Stores [snapshot] for [key] as the most recently used window without dropping its source
     * buffer, marks it accessed at [nowMillis], drops expired windows and evicts all but
     * [maximumSessions].
     */
    fun setting(snapshot: SessionMediaSnapshot, key: String, nowMillis: Long): SessionMediaWindows =
        storing(mapOf(key to snapshot), nowMillis)

    /**
     * Stores every snapshot of one operation in a single pass, in [snapshots] order, touching each
     * at [nowMillis]; used so a multi-source scan persists once.
     */
    fun storing(snapshots: Map<String, SessionMediaSnapshot>, nowMillis: Long): SessionMediaWindows {
        val entries = entries.toMutableMap()
        val order = order.toMutableList()
        for ((key, snapshot) in snapshots) {
            entries[key] = snapshot.copy(lastAccessedMillis = nowMillis)
            order.remove(key)
            order.add(key)
        }
        entries.entries.removeAll { !it.value.isFresh(nowMillis) }
        while (order.size > maximumSessions) entries.remove(order.removeAt(0))
        order.retainAll(entries.keys)
        return SessionMediaWindows(entries, order)
    }

    companion object {
        /** The Media tab's first window and cached scans: 25 items. */
        const val maximumItems = 25

        /** How many items each widening adds to the combined window: 50. */
        const val loadMoreItems = 50

        /** How deep the window grows in the background once the first 25 settle: 75. */
        const val backgroundTarget = maximumItems + loadMoreItems

        /** Items left below the reader that trigger the next widening: 25. */
        const val scrollMargin = 25

        /**
         * Windows kept across sessions, least recently used evicted first. Sized so a family of
         * hundreds of sources keeps its root and every descendant cached without eviction.
         */
        const val maximumSessions = 2048

        /** A window not accessed for this long is fetched again. */
        const val maximumAgeMillis: Long = 14L * 24 * 60 * 60 * 1000
    }
}

private fun SessionMediaSnapshot.isFresh(nowMillis: Long): Boolean =
    nowMillis - lastAccessedMillis < SessionMediaWindows.maximumAgeMillis

/** The same attachment without its pixels: the JSON keeps only what reloads them. */
private fun OpenCodeImageAttachment.withoutData(): OpenCodeImageAttachment = OpenCodeImageAttachment(
    id = id,
    mediaHash = mediaHash,
    name = name,
    mime = mime,
    byteCount = byteCount,
    pixelWidth = pixelWidth,
    pixelHeight = pixelHeight,
    isUnavailable = isUnavailable,
)

/**
 * [items] (newest first) as a persisted source window. Keeps only what can be rebuilt without
 * pixels: media images with a hash and files; a link, a paste or an inline-only image comes back
 * on the next scan. The whole source buffer is kept so Load More never re-reads a page.
 */
fun snapshotOf(
    items: List<SessionMedia.Item>,
    source: SessionMediaSource,
    newestMessageID: String? = null,
    nextCursor: String? = null,
    exhausted: Boolean = false,
    failed: Boolean = false,
    lastAccessedMillis: Long = source.updatedAtMillis,
    familySignature: String? = null,
    revertBoundaryReached: Boolean = false,
    oldestReadMillis: Long? = null,
): SessionMediaSnapshot = SessionMediaSnapshot(
    items = items.mapNotNull { it.asRef(source) },
    updatedAtMillis = source.updatedAtMillis,
    newestMessageID = newestMessageID,
    exhausted = exhausted,
    lastAccessedMillis = lastAccessedMillis,
    version = SessionMediaSnapshot.formatVersion,
    source = source,
    nextCursor = nextCursor,
    failed = failed,
    familySignature = familySignature,
    revertBoundaryReached = revertBoundaryReached,
    oldestReadMillis = oldestReadMillis,
)

/** The window as Media items, newest first, rows renumbered from the oldest (0). */
fun SessionMediaSnapshot.toItems(): List<SessionMedia.Item> = items.toItems()

/** The refs as Media items, newest first, rows renumbered from the oldest (0). */
fun List<SessionMediaRef>.toItems(): List<SessionMedia.Item> = mapIndexedNotNull { index, ref ->
    val content = when {
        ref.image != null -> SessionMedia.Content.Image(ref.image)
        ref.file != null -> SessionMedia.Content.File(ref.file, ref.name ?: ref.file.name, ref.mime ?: ref.file.mime, ref.thumbnail)
        else -> return@mapIndexedNotNull null
    }
    SessionMedia.Item(
        id = ref.id,
        content = content,
        origin = ref.origin,
        row = lastIndex - index,
        date = ref.dateMillis?.let(Instant::ofEpochMilli),
        needsCheck = ref.needsCheck || (ref.file?.let { SessionMedia.isTemporary(it, ref.directory) } == true),
        sessionID = ref.sessionID,
        directory = ref.directory,
    )
}

internal fun SessionMedia.Item.asRef(source: SessionMediaSource): SessionMediaRef? = when (val content = content) {
    is SessionMedia.Content.Image -> {
        val attachment = content.attachment
        if (attachment.mediaHash == null) null else SessionMediaRef(
            id = id,
            origin = origin,
            dateMillis = date?.toEpochMilli(),
            image = attachment.withoutData(),
            needsCheck = needsCheck,
            sessionID = source.sessionID,
            directory = source.directory,
        )
    }
    is SessionMedia.Content.File -> SessionMediaRef(
        id = id,
        origin = origin,
        dateMillis = date?.toEpochMilli(),
        file = content.reference,
        name = content.name,
        mime = content.mime,
        thumbnail = content.thumbnail?.withoutData(),
        needsCheck = needsCheck,
        sessionID = source.sessionID,
        directory = source.directory,
    )
    is SessionMedia.Content.PastedText, is SessionMedia.Content.Link -> null
}

private val sessionMediaWindowsKey = SharedKey.fileStorage(
    FileDirectory.Documents,
    "session-media-windows.json",
    SessionMediaWindows(),
)

/** Media windows kept per session (`serverID|sessionID`), capped and expired by [SessionMediaWindows]. */
val SharedKeys.sessionMediaWindows: SharedKey<SessionMediaWindows> get() = sessionMediaWindowsKey
