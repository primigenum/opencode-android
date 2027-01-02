package ai.opencode.feature.media

import ai.opencode.core.R as CoreR
import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import ai.opencode.core.ui.SFSymbol
import ai.opencode.server.OpenCodeServer
import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request

/** Thrown to awaiting viewers when the user cancels an active download. */
class AgentFileDownloadCancelled : Exception()

/**
 * Runs viewer file downloads in an app-scoped coroutine so leaving the viewer or app does not
 * cancel them, and attaches a background job for large, slow, or backgrounded transfers.
 */
class AgentFileDownloads internal constructor(
    private val keeper: Keeper = Keeper.None,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val promoteBytes: Long = PROMOTE_BYTES,
    private val promoteDelayMs: Long = PROMOTE_DELAY_MS,
) {
    data class Progress(val received: Long, val expected: Long?)
    data class Result(val file: File, val status: Int)

    internal interface Keeper {
        fun start(id: Int, name: String, progress: Progress)
        fun update(id: Int, name: String, progress: Progress)
        fun stop(id: Int)

        object None : Keeper {
            override fun start(id: Int, name: String, progress: Progress) = Unit
            override fun update(id: Int, name: String, progress: Progress) = Unit
            override fun stop(id: Int) = Unit
        }
    }

    private class Entry(
        val id: Int,
        val key: String,
        val name: String,
        val progress: MutableStateFlow<Progress>,
        val result: CompletableDeferred<Result> = CompletableDeferred(),
    ) {
        var job: Job? = null
        var promoteJob: Job? = null
        var promoted: Boolean = false
        var cancelledByUser: Boolean = false
    }

    private val lock = Any()
    private val entries = HashMap<String, Entry>()
    private var nextOffset = 0

    fun active(destination: File): Progress? = synchronized(lock) {
        entries[destination.path]?.progress?.value
    }

    internal fun snapshot(id: Int): Pair<String, Progress>? = synchronized(lock) {
        for (entry in entries.values) {
            if (entry.id == id) return entry.name to entry.progress.value
        }
        null
    }

    suspend fun download(
        request: Request,
        destination: File,
        name: String,
        server: OpenCodeServer? = null,
        expectedBytes: Long? = null,
        maxBytes: Long = Long.MAX_VALUE,
        images: AgentImageCache? = null,
        client: OkHttpClient = AgentFileLoader.client(),
        onProgress: (received: Long, expected: Long?) -> Unit,
    ): Result {
        val entry = obtainOrStart(request, destination, name, server, expectedBytes, maxBytes, images, client)
        return coroutineScope {
            val collector = launch {
                entry.progress.collect { current ->
                    onProgress(current.received, current.expected)
                }
            }
            try {
                entry.result.await()
            } finally {
                collector.cancel()
            }
        }
    }

    fun cancel(id: Int) {
        val job = synchronized(lock) {
            var target: Entry? = null
            for (entry in entries.values) {
                if (entry.id == id) {
                    target = entry
                    break
                }
            }
            if (target == null) return
            target.cancelledByUser = true
            target.promoteJob?.cancel()
            target.promoteJob = null
            target.job
        }
        job?.cancel()
    }

    /** Promotes every active download while the app is still allowed to schedule user-initiated jobs. */
    fun promoteAll() {
        synchronized(lock) {
            for (entry in entries.values) {
                promoteLocked(entry)
            }
        }
    }

    private fun obtainOrStart(
        request: Request,
        destination: File,
        name: String,
        server: OpenCodeServer?,
        expectedBytes: Long?,
        maxBytes: Long,
        images: AgentImageCache?,
        client: OkHttpClient,
    ): Entry {
        val key = destination.path
        synchronized(lock) {
            entries[key]?.let { return it }
            val entry = Entry(
                id = nextIdLocked(),
                key = key,
                name = name,
                progress = MutableStateFlow(Progress(0L, expectedBytes)),
            )
            entries[key] = entry
            if (expectedBytes != null && expectedBytes >= promoteBytes) {
                promoteLocked(entry)
            } else {
                entry.promoteJob = scope.launch {
                    delay(promoteDelayMs)
                    synchronized(lock) { promoteLocked(entry) }
                }
            }
            entry.job = scope.launch {
                runEntry(entry, request, destination, server, expectedBytes, maxBytes, images, client)
            }
            return entry
        }
    }

    private suspend fun runEntry(
        entry: Entry,
        request: Request,
        destination: File,
        server: OpenCodeServer?,
        expectedBytes: Long?,
        maxBytes: Long,
        images: AgentImageCache?,
        client: OkHttpClient,
    ) {
        try {
            var status = 0
            val transfer: suspend () -> File = {
                AgentFileLoader.download(
                    request = request,
                    destination = destination,
                    server = server,
                    client = client,
                    maxBytes = maxBytes,
                    onStatus = { status = it },
                ) { received, expected ->
                    val current = Progress(received, expected ?: expectedBytes)
                    entry.progress.value = current
                    synchronized(lock) {
                        if (entry.promoted && entries[entry.key] === entry) {
                            keeper.update(entry.id, entry.name, current)
                        }
                    }
                }
            }
            val file = if (images != null) images.exclusive(destination.path, transfer) else transfer()
            finishEntry(entry)
            entry.result.complete(Result(file, status))
        } catch (error: CancellationException) {
            val byUser = finishEntry(entry)
            if (byUser) {
                entry.result.completeExceptionally(AgentFileDownloadCancelled())
            } else {
                entry.result.cancel(error)
            }
        } catch (error: Throwable) {
            finishEntry(entry)
            entry.result.completeExceptionally(error)
        }
    }

    private fun finishEntry(entry: Entry): Boolean = synchronized(lock) {
        if (entries[entry.key] === entry) entries.remove(entry.key)
        entry.promoteJob?.cancel()
        entry.promoteJob = null
        if (entry.promoted) {
            entry.promoted = false
            keeper.stop(entry.id)
        }
        entry.cancelledByUser
    }

    private fun promoteLocked(entry: Entry) {
        if (entry.promoted || entries[entry.key] !== entry) return
        entry.promoted = true
        entry.promoteJob?.cancel()
        entry.promoteJob = null
        keeper.start(entry.id, entry.name, entry.progress.value)
    }

    private fun nextIdLocked(): Int {
        for (offset in 0 until ID_COUNT) {
            val candidate = BASE_ID + ((nextOffset + offset) % ID_COUNT)
            var inUse = false
            for (entry in entries.values) {
                if (entry.id == candidate) {
                    inUse = true
                    break
                }
            }
            if (!inUse) {
                nextOffset = (nextOffset + offset + 1) % ID_COUNT
                return candidate
            }
        }
        val fallback = BASE_ID + nextOffset
        nextOffset = (nextOffset + 1) % ID_COUNT
        return fallback
    }

    companion object Key : DependencyKey<AgentFileDownloads> {
        internal const val PROMOTE_BYTES = 2L * 1024 * 1024
        internal const val PROMOTE_DELAY_MS = 1_000L
        private const val BASE_ID = 430_000
        private const val ID_COUNT = 1_000

        @Volatile
        private var liveInstance: AgentFileDownloads? = null

        internal fun liveOrNull(): AgentFileDownloads? = liveInstance

        override val liveValue: AgentFileDownloads by lazy {
            val context = dependency(AppContext).applicationContext
            val downloads = AgentFileDownloads(keeper = JobSchedulerDownloadKeeper(context))
            liveInstance = downloads
            (context as? Application)?.registerActivityLifecycleCallbacks(
                object : Application.ActivityLifecycleCallbacks {
                    override fun onActivityPaused(activity: Activity) = downloads.promoteAll()
                    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
                    override fun onActivityStarted(activity: Activity) = Unit
                    override fun onActivityResumed(activity: Activity) = Unit
                    override fun onActivityStopped(activity: Activity) = Unit
                    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
                    override fun onActivityDestroyed(activity: Activity) = Unit
                },
            )
            downloads
        }

        override val testValue: AgentFileDownloads get() = AgentFileDownloads()
    }
}

private class JobSchedulerDownloadKeeper(private val context: Context) : AgentFileDownloads.Keeper {
    private val lastUpdated = HashMap<Int, Long>()

    override fun start(id: Int, name: String, progress: AgentFileDownloads.Progress) {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        try {
            val info = AgentFileDownloadJobService.buildJobInfo(context, id, progress.expected)
            val result = scheduler.schedule(info)
            if (result != JobScheduler.RESULT_SUCCESS) {
                AppLog.network.notice { "download_job_refused id=$id" }
            }
        } catch (error: Exception) {
            AppLog.network.notice { "download_job_failed id=$id error=${error.javaClass.simpleName}" }
        }
    }

    override fun update(id: Int, name: String, progress: AgentFileDownloads.Progress) {
        val now = SystemClock.elapsedRealtime()
        val done = progress.expected != null && progress.received >= progress.expected
        val previous = lastUpdated[id] ?: 0L
        if (!done && now - previous < UPDATE_INTERVAL_MS) return
        lastUpdated[id] = now
        AgentFileDownloadJobService.updateNotification(id, name, progress)
    }

    override fun stop(id: Int) {
        lastUpdated.remove(id)
        AgentFileDownloadJobService.finish(context, id)
    }

    private companion object {
        const val UPDATE_INTERVAL_MS = 250L
    }
}

/** Keeps an active viewer download alive in the background (UIDT on API 34+, expedited job on API 33). */
class AgentFileDownloadJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val id = params.jobId
        val downloads = AgentFileDownloads.liveOrNull() ?: return false
        synchronized(runningLock) { running[id] = this to params }
        val snapshot = downloads.snapshot(id)
        if (snapshot == null) {
            synchronized(runningLock) { running.remove(id) }
            return false
        }
        postNotification(this, params, id, snapshot.first, snapshot.second)
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val id = params.jobId
        synchronized(runningLock) { running.remove(id) }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            getSystemService(NotificationManager::class.java)?.cancel(id)
        }
        AppLog.network.notice { "download_job_stopped id=$id reason=${params.stopReason}" }
        if (params.stopReason == JobParameters.STOP_REASON_USER) {
            AgentFileDownloads.liveOrNull()?.cancel(id)
        }
        return false
    }

    companion object {
        private const val CHANNEL = "downloads"
        private const val PROGRESS_MAX = 1_000
        private val runningLock = Any()
        private val running = HashMap<Int, Pair<AgentFileDownloadJobService, JobParameters>>()

        internal fun buildJobInfo(context: Context, id: Int, expectedBytes: Long?): JobInfo {
            // Omit INTERNET and VALIDATED so LAN-only Wi-Fi works, and drop NOT_VPN for Tailscale/VPNs.
            val network = NetworkRequest.Builder()
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                .build()
            val builder = JobInfo.Builder(id, ComponentName(context, AgentFileDownloadJobService::class.java))
                .setRequiredNetwork(network)
            if (expectedBytes != null && expectedBytes > 0) {
                builder.setEstimatedNetworkBytes(expectedBytes, 0L)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                builder.setUserInitiated(true)
            } else {
                builder.setExpedited(true)
            }
            return builder.build()
        }

        internal fun updateNotification(id: Int, name: String, progress: AgentFileDownloads.Progress) {
            val active = synchronized(runningLock) { running[id] } ?: return
            postNotification(active.first, active.second, id, name, progress)
        }

        internal fun finish(context: Context, id: Int) {
            val active = synchronized(runningLock) { running.remove(id) }
            if (active != null) {
                active.first.jobFinished(active.second, false)
            } else {
                context.getSystemService(JobScheduler::class.java)?.cancel(id)
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                context.getSystemService(NotificationManager::class.java)?.cancel(id)
            }
        }

        private fun postNotification(
            service: AgentFileDownloadJobService,
            params: JobParameters,
            id: Int,
            name: String,
            progress: AgentFileDownloads.Progress,
        ) {
            val manager = service.getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL) == null) {
                val channel = NotificationChannel(
                    CHANNEL,
                    service.getString(R.string.media_file_downloads_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply { setShowBadge(false) }
                manager.createNotificationChannel(channel)
            }
            val notification = buildNotification(service, id, name, progress)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                try {
                    service.setNotification(params, id, notification, JOB_END_NOTIFICATION_POLICY_REMOVE)
                } catch (error: Exception) {
                    AppLog.network.notice { "download_notification_failed id=$id error=${error.javaClass.simpleName}" }
                }
            } else if (
                manager.areNotificationsEnabled() &&
                ContextCompat.checkSelfPermission(service, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            ) {
                manager.notify(id, notification)
            }
        }

        private fun buildNotification(
            context: Context,
            id: Int,
            name: String,
            progress: AgentFileDownloads.Progress,
        ): Notification {
            val builder = Notification.Builder(context, CHANNEL)
                .setSmallIcon(SFSymbol.SquareAndArrowDown.drawable)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setContentTitle(name)
                .setContentText(progressText(progress.received, progress.expected))
            val expected = progress.expected
            if (expected != null && expected > 0) {
                val value = (progress.received.toDouble() / expected * PROGRESS_MAX).toInt().coerceIn(0, PROGRESS_MAX)
                builder.setProgress(PROGRESS_MAX, value, false)
            } else {
                builder.setProgress(0, 0, true)
            }
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { launch ->
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                val open = PendingIntent.getActivity(
                    context,
                    0,
                    launch,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                builder.setContentIntent(open)
            }
            val cancelIntent = PendingIntent.getBroadcast(
                context,
                id,
                Intent(context, AgentFileDownloadCancelReceiver::class.java)
                    .setAction(AgentFileDownloadCancelReceiver.ACTION_CANCEL)
                    .putExtra(AgentFileDownloadCancelReceiver.EXTRA_ID, id),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(
                Notification.Action.Builder(null, context.getString(CoreR.string.common_cancel), cancelIntent).build(),
            )
            return builder.build()
        }
    }
}

class AgentFileDownloadCancelReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_CANCEL) return
        val id = intent.getIntExtra(EXTRA_ID, -1)
        if (id != -1) AgentFileDownloads.liveOrNull()?.cancel(id)
    }

    companion object {
        const val ACTION_CANCEL = "ai.opencode.feature.media.CANCEL_DOWNLOAD"
        const val EXTRA_ID = "id"
    }
}
