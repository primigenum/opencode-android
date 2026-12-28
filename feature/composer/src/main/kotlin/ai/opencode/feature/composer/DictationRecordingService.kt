package ai.opencode.feature.composer

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import ai.opencode.core.ui.SFSymbol
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.IBinder
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow

/** What the dictation foreground service is showing: a recording's mic, or a delivery job being finalized. */
sealed interface DictationServiceState {
    /** A recording owns the microphone. */
    data object Recording : DictationServiceState

    /** A delivery job is finalizing or uploading its WAV; [title] names the session it belongs to. */
    data class Sending(val title: String?, val recording: Int) : DictationServiceState
}

/** Cancel taps from the dictation notification (a recording id), delivered to the store that owns the job. */
object DictationServiceCommands {
    private val stream = MutableSharedFlow<Int>(extraBufferCapacity = 8)
    val cancels: Flow<Int> = stream

    fun cancel(recording: Int) {
        stream.tryEmit(recording)
    }
}

/** Start/update/stop of the dictation foreground service, and its notification's cancel commands. */
class DictationRecordingServiceClient(
    val update: suspend (DictationServiceState?) -> Unit,
    val cancels: () -> Flow<Int>,
) {
    companion object Key : DependencyKey<DictationRecordingServiceClient> {
        override val liveValue: DictationRecordingServiceClient by lazy {
            val context = dependency(AppContext)
            DictationRecordingServiceClient(
                update = { state ->
                    if (state == null) DictationRecordingService.stop(context) else DictationRecordingService.update(context, state)
                },
                cancels = { DictationServiceCommands.cancels },
            )
        }

        override val testValue = DictationRecordingServiceClient(update = {}, cancels = { emptyFlow() })
    }
}

/**
 * Keeps a recording's microphone alive while the app is away, and stays up while a delivery job is
 * finalizing or uploading its WAV: Android silences a background app's microphone and may stop a
 * backgrounded app unless a foreground service speaks for it.
 *
 * Its notification is the dictation Live Update slot: it posts under the id and channel the system
 * area's `LiveUpdateNotifications.dictation` uses (`DICTATION_ID` 4102, channel `dictation`), so
 * when the Live Update shows it becomes this notification and there is never a second one. While a
 * recording is live the copy is quiet; while a delivery job finalizes the notification names its
 * session and offers Cancel, which discards the job and its temp WAV without posting. The ids are
 * repeated here because `:feature:system` sits beside this module, not under it.
 */
class DictationRecordingService : Service() {
    private var isForeground = false
    private var state: DictationServiceState? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            STOP -> stop()
            CANCEL -> {
                val recording = intent.getIntExtra(EXTRA_RECORDING, -1)
                if (recording >= 0) DictationServiceCommands.cancel(recording)
            }
            else -> {
                val next = intent?.serviceState() ?: DictationServiceState.Recording
                if (!isForeground) {
                    // A microphone service may only start with RECORD_AUDIO granted; the recording
                    // itself reports the denial.
                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        AppLog.voice.notice("dictation_service_skipped reason=microphone_denied")
                        stopSelf()
                        return START_NOT_STICKY
                    }
                    try {
                        startForeground(NOTIFICATION_ID, notification(next), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                        isForeground = true
                        state = next
                        AppLog.voice.info("dictation_service_started")
                    } catch (error: Exception) {
                        // Started too late (the app already left): the recording goes on until
                        // Android silences it, which ends it like an interruption.
                        AppLog.voice.notice("dictation_service_failed error=${error.javaClass.simpleName}")
                        stopSelf()
                    }
                } else if (next != state) {
                    state = next
                    // Already foreground: a plain notification update avoids a second FG admission.
                    getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(next))
                }
            }
        }
        // Never resurrect a microphone after process death.
        return START_NOT_STICKY
    }

    private fun stop() {
        isForeground = false
        state = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        isForeground = false
        state = null
        synchronized(lock) { isRunning = false }
        super.onDestroy()
    }

    /** The Live Update already showing when a recording service comes up, or a quiet “Recording”. */
    private fun notification(state: DictationServiceState): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (state == DictationServiceState.Recording) {
            val active = runCatching { manager.activeNotifications }.getOrNull()
                ?.firstOrNull { it.id == NOTIFICATION_ID }?.notification
            // Reuse the Live Update's recording notification, but never a delivery job's sending
            // notification: a new recording over an in-flight job must replace its title and Cancel.
            if (active != null && active.extras?.getBoolean(EXTRA_SENDING_NOTIFICATION, false) != true) return active
        }
        if (manager.getNotificationChannel(CHANNEL) == null) {
            // Same channel the system area creates (`SystemNotificationChannels.DICTATION`).
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.composer_dictation_channel_name), NotificationManager.IMPORTANCE_DEFAULT).apply {
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                },
            )
        }
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(SFSymbol.MicFill.drawable)
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_DEFERRED)
        when (state) {
            DictationServiceState.Recording -> builder
                .setContentTitle("OpenCode")
                .setContentText(getString(R.string.composer_dictation_notification_text))
            is DictationServiceState.Sending -> builder
                .setContentTitle(state.title?.takeIf { it.isNotEmpty() } ?: getString(R.string.composer_autocomplete_new_session))
                .setContentText(getString(R.string.composer_request_sending_description))
                .setShowWhen(false)
                .addExtras(Bundle().apply { putBoolean(EXTRA_SENDING_NOTIFICATION, true) })
                .addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(this, SFSymbol.Xmark.drawable),
                        getString(android.R.string.cancel),
                        cancelIntent(state.recording),
                    ).build(),
                )
        }
        packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            builder.setContentIntent(PendingIntent.getActivity(this, 0, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        return builder.build()
    }

    private fun cancelIntent(recording: Int): PendingIntent {
        val intent = Intent(this, DictationRecordingService::class.java)
            .setAction(CANCEL)
            .putExtra(EXTRA_RECORDING, recording)
        // The request code keeps separate recordings' cancel buttons distinct.
        return PendingIntent.getService(this, recording, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun Intent.serviceState(): DictationServiceState? = when (getStringExtra(EXTRA_KIND)) {
        KIND_RECORDING -> DictationServiceState.Recording
        KIND_SENDING -> DictationServiceState.Sending(
            title = getStringExtra(EXTRA_TITLE),
            recording = getIntExtra(EXTRA_RECORDING, -1),
        )
        else -> null
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        /** `LiveUpdateNotifications.DICTATION_ID` (`:feature:system`). */
        private const val NOTIFICATION_ID = 4102
        /** `SystemNotificationChannels.DICTATION` (`:feature:system`). */
        private const val CHANNEL = "dictation"
        private const val STOP = "ai.opencode.dictation.STOP"
        private const val CANCEL = "ai.opencode.dictation.CANCEL"
        private const val EXTRA_KIND = "ai.opencode.dictation.KIND"
        private const val EXTRA_TITLE = "ai.opencode.dictation.TITLE"
        private const val EXTRA_RECORDING = "ai.opencode.dictation.RECORDING"
        /** Shared with `LiveUpdateNotifications` so a sending notification is never reused as recording. */
        private const val EXTRA_SENDING_NOTIFICATION = "ai.opencode.dictation.SENDING_NOTIFICATION"
        private const val KIND_RECORDING = "recording"
        private const val KIND_SENDING = "sending"

        private val lock = Any()
        private var isRunning = false

        private fun intent(context: Context, state: DictationServiceState): Intent {
            val intent = Intent(context, DictationRecordingService::class.java)
            when (state) {
                DictationServiceState.Recording -> intent.putExtra(EXTRA_KIND, KIND_RECORDING)
                is DictationServiceState.Sending -> intent
                    .putExtra(EXTRA_KIND, KIND_SENDING)
                    .putExtra(EXTRA_TITLE, state.title)
                    .putExtra(EXTRA_RECORDING, state.recording)
            }
            return intent
        }

        /** A recording's microphone went live. Call while the app is on screen. */
        fun start(context: Context) {
            update(context, DictationServiceState.Recording)
        }

        /** Shows [state], starting the service foreground when it isn't up yet. */
        fun update(context: Context, state: DictationServiceState) {
            synchronized(lock) {
                if (!isRunning) {
                    try {
                        context.startForegroundService(intent(context, state))
                        isRunning = true
                    } catch (error: Exception) {
                        AppLog.voice.notice("dictation_service_failed error=${error.javaClass.simpleName}")
                    }
                } else {
                    try {
                        context.startService(intent(context, state))
                    } catch (error: Exception) {
                        AppLog.voice.notice("dictation_service_update_failed error=${error.javaClass.simpleName}")
                    }
                }
            }
        }

        /** The recording and every delivery job ended: the service goes, in order after its updates. */
        fun stop(context: Context) {
            synchronized(lock) {
                if (!isRunning) return
                isRunning = false
                try {
                    context.startService(Intent(context, DictationRecordingService::class.java).setAction(STOP))
                } catch (_: Exception) {
                    // Not allowed to start from the background: the foreground service is gone already.
                    context.stopService(Intent(context, DictationRecordingService::class.java))
                }
            }
        }

        internal fun resetRunningForTests() {
            synchronized(lock) { isRunning = false }
        }
    }
}
