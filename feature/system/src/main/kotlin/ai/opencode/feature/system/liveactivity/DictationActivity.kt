package ai.opencode.feature.system.liveactivity

import java.time.Instant

/**
 * A hands-free recording reads on the lock screen and in the status bar while the app is away, so
 * it isn't forgotten. A delivery job finalizing after Send reads there too, titled with its
 * session and offering Cancel. Tapping it opens the app.
 */
data class DictationActivityAttributes(val serverID: String) {
    data class ContentState(
        /** The session the words will be sent in; “New session” on a draft. */
        val title: String,
        /** When the recording went hands-free; the system counts the timer from here. */
        val startedAt: Instant,
        /** The delivery job being finalized, or null while the microphone is recording. */
        val sending: Int? = null,
    )
}

sealed interface DictationCommand {
    data object Stop : DictationCommand

    /** Cancel on the delivery notification: discard this job and its WAV before it posts. */
    data class CancelSending(val recording: Int) : DictationCommand
}
