package ai.opencode.feature.system.notifications

import ai.opencode.core.strings.localized
import ai.opencode.feature.system.R
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context

/**
 * Android notification channels for Live Updates and notifications. Created on first use
 * (idempotent). One per kind, so each can be silenced on its own.
 *
 * Push notifications use the two T3 channel ids, [AGENT_ALERTS] and [AGENT_ACTIVITY]. The older
 * `push-*` and `sessions` ids stay listed: Android keeps channel settings and posted notifications
 * per id, so removing them would orphan existing notifications and forget the user's overrides.
 */
object SystemNotificationChannels {
    /** A voice call's Live Update. */
    const val VOICE_CALL = "voice-call"
    /** A hands-free recording's Live Update. */
    const val DICTATION = "dictation"
    /** A run sent from this phone, while the app is away. */
    const val SESSION_RUN = "session-run"
    /** A push of a kind this app doesn't know; kept for notifications posted before [AGENT_ACTIVITY]. */
    const val SESSIONS = "sessions"
    /** A session waits on a permission or a question; kept before [AGENT_ALERTS]. */
    const val PUSH_ATTENTION = "push-attention"
    /** A session finished; kept before [AGENT_ACTIVITY]. */
    const val PUSH_FINISHED = "push-finished"
    /** A session failed; kept before [AGENT_ALERTS]. */
    const val PUSH_FAILED = "push-failed"
    /** The share sheet's “sent” and “continue” notices. */
    const val SHARE = "share"
    /** T3's high-priority alert channel: approvals, questions and failures. */
    const val AGENT_ALERTS = "agent-alerts"
    /** T3's low-importance activity channel: finished threads and progress, silent. */
    const val AGENT_ACTIVITY = "agent-activity"

    /**
     * One channel created by [ensure]. The name reuses an existing translated string: a new string
     * would have to land in every locale, and these names already read right on the system screen.
     */
    data class Spec(val id: String, val name: Int, val importance: Int, val silent: Boolean = false, val badges: Boolean = true)

    internal val specs: List<Spec> = listOf(
        Spec(VOICE_CALL, R.string.system_channel_voice_calls, NotificationManager.IMPORTANCE_DEFAULT, silent = true, badges = false),
        Spec(DICTATION, R.string.system_channel_recording, NotificationManager.IMPORTANCE_DEFAULT, silent = true, badges = false),
        Spec(SESSION_RUN, R.string.system_channel_session_runs, NotificationManager.IMPORTANCE_DEFAULT, silent = true, badges = false),
        Spec(SESSIONS, R.string.system_channel_session_updates, NotificationManager.IMPORTANCE_HIGH),
        Spec(PUSH_ATTENTION, R.string.system_channel_push_attention, NotificationManager.IMPORTANCE_HIGH),
        Spec(PUSH_FINISHED, R.string.system_channel_push_finished, NotificationManager.IMPORTANCE_DEFAULT),
        Spec(PUSH_FAILED, R.string.system_channel_push_failed, NotificationManager.IMPORTANCE_HIGH),
        Spec(SHARE, R.string.system_channel_shared_items, NotificationManager.IMPORTANCE_DEFAULT, badges = false),
        Spec(AGENT_ALERTS, R.string.system_channel_push_attention, NotificationManager.IMPORTANCE_HIGH),
        Spec(AGENT_ACTIVITY, R.string.system_channel_push_finished, NotificationManager.IMPORTANCE_LOW, silent = true),
    )

    fun ensure(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannels(
            specs.map { spec ->
                NotificationChannel(spec.id, localized(spec.name), spec.importance).apply {
                    if (spec.silent) {
                        setSound(null, null)
                        enableVibration(false)
                    }
                    if (!spec.badges) setShowBadge(false)
                }
            },
        )
    }
}
