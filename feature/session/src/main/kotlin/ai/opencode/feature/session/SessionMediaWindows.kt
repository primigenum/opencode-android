package ai.opencode.feature.session

import ai.opencode.core.sharing.FileDirectory
import ai.opencode.core.sharing.SharedKey
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.server.model.AgentFileReference
import ai.opencode.server.model.OpenCodeImageAttachment
import java.time.Instant
import kotlinx.serialization.Serializable

/**
 * One item of a session's media window, kept without its pixels: an image's [OpenCodeImageAttachment.data]
 * and a file's thumbnail are always empty, so reopening the window reloads them from their hash.
 */
@Serializable
data class SessionMediaRef(
    val id: String,
    val origin: SessionMedia.Origin,
    /** The history cursor of the page this item was read from, for "Load more" after the oldest kept. */
    val pageCursor: String? = null,
    val dateMillis: Long? = null,
    val image: OpenCodeImageAttachment? = null,
    val file: AgentFileReference? = null,
    /** A file card's title and type; an image's live on its attachment. */
    val name: String? = null,
    val mime: String? = null,
    val thumbnail: OpenCodeImageAttachment? = null,
    /** A reply's file card, checked before it shows. */
    val needsCheck: Boolean = false,
)

/** The newest items of a session's Media tab and where the scan that filled them stopped. */
@Serializable
data class SessionMediaSnapshot(
    /** At most [SessionMediaWindows.maximumItems], newest first. */
    val items: List<SessionMediaRef> = emptyList(),
    val updatedAtMillis: Long = 0,
    val newestMessageID: String? = null,
    /** The scan reached the start of the session's history. */
    val exhausted: Boolean = false,
    val lastAccessedMillis: Long = 0,
)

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

    /** The kept window for [key], or null once it is older than [maximumAgeMillis]. */
    fun matching(key: String, nowMillis: Long): SessionMediaSnapshot? =
        entries[key]?.takeIf { it.isFresh(nowMillis) }

    /**
     * Stores [snapshot] for [key] as the most recently used window: trims it to [maximumItems],
     * marks it accessed at [nowMillis], drops expired windows and evicts all but [maximumSessions].
     */
    fun setting(snapshot: SessionMediaSnapshot, key: String, nowMillis: Long): SessionMediaWindows {
        val entries = entries.toMutableMap()
        entries[key] = snapshot.copy(items = snapshot.items.take(maximumItems), lastAccessedMillis = nowMillis)
        val order = (order - key + key).toMutableList()
        entries.entries.removeAll { !it.value.isFresh(nowMillis) }
        while (order.size > maximumSessions) entries.remove(order.removeAt(0))
        order.retainAll(entries.keys)
        return SessionMediaWindows(entries, order)
    }

    companion object {
        /** The Media tab works on a window this many items deep. */
        const val maximumItems = 25

        /** Windows kept across sessions, least recently used evicted first. */
        const val maximumSessions = 32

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
 * [items] (newest first) as a persisted window. Keeps only what can be rebuilt without pixels:
 * media images with a hash and files; a link, a paste or an inline-only image comes back on the
 * next scan. [pageCursor] is the history cursor each item was read from.
 */
fun snapshotOf(
    items: List<SessionMedia.Item>,
    updatedAtMillis: Long,
    newestMessageID: String? = null,
    exhausted: Boolean = false,
    lastAccessedMillis: Long = updatedAtMillis,
    pageCursor: (SessionMedia.Item) -> String? = { null },
): SessionMediaSnapshot = SessionMediaSnapshot(
    items = items.mapNotNull { it.asRef(pageCursor(it)) }.take(SessionMediaWindows.maximumItems),
    updatedAtMillis = updatedAtMillis,
    newestMessageID = newestMessageID,
    exhausted = exhausted,
    lastAccessedMillis = lastAccessedMillis,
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
        needsCheck = ref.needsCheck,
    )
}

internal fun SessionMedia.Item.asRef(pageCursor: String?): SessionMediaRef? = when (val content = content) {
    is SessionMedia.Content.Image -> {
        val attachment = content.attachment
        if (attachment.mediaHash == null) null else SessionMediaRef(
            id = id,
            origin = origin,
            pageCursor = pageCursor,
            dateMillis = date?.toEpochMilli(),
            image = attachment.withoutData(),
            needsCheck = needsCheck,
        )
    }
    is SessionMedia.Content.File -> SessionMediaRef(
        id = id,
        origin = origin,
        pageCursor = pageCursor,
        dateMillis = date?.toEpochMilli(),
        file = content.reference,
        name = content.name,
        mime = content.mime,
        thumbnail = content.thumbnail?.withoutData(),
        needsCheck = needsCheck,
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
