package ai.opencode.feature.media

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.provider.Settings
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.withContext

/** APK detection reads the file name alone, as the platform's MIME lookup does. */
internal fun isApkFileName(name: String): Boolean = name.endsWith(".apk", ignoreCase = true)

/** Where Android sends this app to allow installing unknown apps. */
internal fun installPermissionSettingsIntent(packageName: String): Intent =
    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))

/** What a generic install asks PackageInstaller for: a full install of an APK of any package. */
internal fun installSessionParams(sizeBytes: Long): PackageInstaller.SessionParams =
    PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setSize(sizeBytes) }

/** How starting an install ended. */
sealed interface AgentFileInstallResult {
    /** The session was committed; the system shows its own confirmation and result. */
    data object Started : AgentFileInstallResult

    /** The app may not install unknown apps yet: the caller opens the permission settings. */
    data object PermissionRequired : AgentFileInstallResult

    /** No session could be started or its bytes couldn't be copied. */
    data object Failed : AgentFileInstallResult
}

/** Why PackageInstaller refused an install after the user confirmed it. */
enum class ApkInstallFailureReason { Blocked, Aborted, Invalid, Conflict, Storage, Incompatible, Unknown }

/** The system's answer to a confirmed install. */
sealed interface AgentFileInstallOutcome {
    data object Success : AgentFileInstallOutcome
    data class Failure(val reason: ApkInstallFailureReason, val systemMessage: String? = null) : AgentFileInstallOutcome
}

/** What a PackageInstaller failure status means for the person. */
internal fun apkInstallFailureReason(status: Int): ApkInstallFailureReason = when (status) {
    PackageInstaller.STATUS_FAILURE_BLOCKED -> ApkInstallFailureReason.Blocked
    PackageInstaller.STATUS_FAILURE_ABORTED -> ApkInstallFailureReason.Aborted
    PackageInstaller.STATUS_FAILURE_INVALID -> ApkInstallFailureReason.Invalid
    PackageInstaller.STATUS_FAILURE_CONFLICT -> ApkInstallFailureReason.Conflict
    PackageInstaller.STATUS_FAILURE_STORAGE -> ApkInstallFailureReason.Storage
    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> ApkInstallFailureReason.Incompatible
    else -> ApkInstallFailureReason.Unknown
}

/** The outcome a status broadcast carries once the user's confirmation is done. */
internal fun installOutcome(status: Int, statusMessage: String?): AgentFileInstallOutcome = when (status) {
    PackageInstaller.STATUS_SUCCESS -> AgentFileInstallOutcome.Success
    else -> {
        val reason = apkInstallFailureReason(status)
        AgentFileInstallOutcome.Failure(
            reason = reason,
            // A user cancellation is already explained by its reason; the raw PackageInstaller
            // wording ("User rejected permissions") shouldn't reach the UI.
            systemMessage = statusMessage?.trim()?.takeIf { it.isNotEmpty() && reason != ApkInstallFailureReason.Aborted },
        )
    }
}

/**
 * Installs an APK through PackageInstaller without pinning its package (the updater does that
 * for its own releases): the system confirms it and reports the outcome to
 * [AgentFileInstallReceiver].
 */
class AgentFileInstallClient(
    val canRequestPackageInstalls: () -> Boolean = { false },
    val openInstallPermissionSettings: () -> Unit = {},
    val install: suspend (File) -> AgentFileInstallResult = { AgentFileInstallResult.Failed },
    val launchPendingConfirmation: () -> Boolean = { false },
    /** Results PackageInstaller reported while the viewer is open. */
    val outcomes: SharedFlow<AgentFileInstallOutcome> = MutableSharedFlow(),
    /** Takes the result left by the receiver, if any, so a resume can show it. */
    val takeOutcome: () -> AgentFileInstallOutcome? = { null },
) {
    companion object Key : DependencyKey<AgentFileInstallClient> {
        override val liveValue: AgentFileInstallClient by lazy { live(dependency(AppContext)) }

        override val testValue: AgentFileInstallClient = AgentFileInstallClient()
    }
}

/** A confirmation dialog the receiver couldn't open, for the viewer to launch on its next resume. */
internal object AgentFileInstallConfirmation {
    @Volatile var intent: Intent? = null
}

/** Where the receiver leaves the system's result for the viewer, which it can't reach directly. */
internal object AgentFileInstallOutcomes {
    private val reported = MutableSharedFlow<AgentFileInstallOutcome>(extraBufferCapacity = 1)
    @Volatile private var pending: AgentFileInstallOutcome? = null

    val outcomes: SharedFlow<AgentFileInstallOutcome> get() = reported

    fun report(outcome: AgentFileInstallOutcome) {
        pending = outcome
        reported.tryEmit(outcome)
    }

    fun take(): AgentFileInstallOutcome? = pending.also { pending = null }
}

private fun live(context: Context): AgentFileInstallClient = AgentFileInstallClient(
    canRequestPackageInstalls = { context.packageManager.canRequestPackageInstalls() },
    openInstallPermissionSettings = {
        try {
            context.startActivity(installPermissionSettingsIntent(context.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            AppLog.app.notice { "Agent file install: no activity for install permission settings" }
        }
    },
    install = { file -> installApk(context, file) },
    launchPendingConfirmation = { launchPendingConfirmation(context) },
    outcomes = AgentFileInstallOutcomes.outcomes,
    takeOutcome = { AgentFileInstallOutcomes.take() },
)

private suspend fun installApk(context: Context, file: File): AgentFileInstallResult {
    val packageManager = context.packageManager
    if (!packageManager.canRequestPackageInstalls()) return AgentFileInstallResult.PermissionRequired
    val installer = packageManager.packageInstaller
    val size = file.length()
    val sessionId = try {
        installer.createSession(installSessionParams(size))
    } catch (error: Exception) {
        AppLog.app.error { "Agent file install: session failed (${error::class.java.simpleName})" }
        return AgentFileInstallResult.Failed
    }
    return try {
        withContext(Dispatchers.IO) {
            installer.openSession(sessionId).use { session ->
                file.inputStream().use { input ->
                    session.openWrite("base.apk", 0, size).use { output ->
                        input.copyTo(output)
                        session.fsync(output)
                    }
                }
                val statusIntent = Intent(context, AgentFileInstallReceiver::class.java).setPackage(context.packageName)
                val pendingIntent = PendingIntent.getBroadcast(
                    context,
                    sessionId,
                    statusIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session.commit(pendingIntent.intentSender)
            }
        }
        AgentFileInstallResult.Started
    } catch (cancelled: CancellationException) {
        runCatching { installer.abandonSession(sessionId) }
        throw cancelled
    } catch (error: Exception) {
        AppLog.app.error { "Agent file install: failed (${error::class.java.simpleName})" }
        runCatching { installer.abandonSession(sessionId) }
        AgentFileInstallResult.Failed
    }
}

/** Receives a PackageInstaller session result and opens the system's confirmation dialog. */
class AgentFileInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirmation = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            when {
                confirmation == null -> AppLog.app.notice { "Agent file install: pending user action without a confirmation" }
                !startConfirmation(context, confirmation) -> {
                    AgentFileInstallConfirmation.intent = confirmation
                    AppLog.app.notice { "Agent file install: confirmation deferred" }
                }
            }
            return
        }
        val outcome = installOutcome(status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
        AgentFileInstallOutcomes.report(outcome)
        when (outcome) {
            AgentFileInstallOutcome.Success -> AppLog.app.notice { "Agent file install: success" }
            is AgentFileInstallOutcome.Failure -> AppLog.app.notice { "Agent file install: status $status" }
        }
    }
}

private fun startConfirmation(context: Context, intent: Intent): Boolean = try {
    context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    true
} catch (error: RuntimeException) {
    AppLog.app.notice { "Agent file install: confirmation not launched (${error::class.java.simpleName})" }
    false
}

private fun launchPendingConfirmation(context: Context): Boolean {
    val pending = AgentFileInstallConfirmation.intent ?: return false
    if (!startConfirmation(context, pending)) return false
    AgentFileInstallConfirmation.intent = null
    return true
}
