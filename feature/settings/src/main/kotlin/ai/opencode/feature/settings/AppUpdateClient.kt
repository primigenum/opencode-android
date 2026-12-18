package ai.opencode.feature.settings

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.dependency
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.TimeUnit

/** The release the in-app updater offers: a SemVer tag `vX.Y.Z` and its mapped `versionCode`. */
data class AppUpdateRelease(
    val tag: String,
    val version: String,
    val versionCode: Long,
    val notes: String,
    val downloadUrl: String,
) {
    fun isNewerThan(installedCode: Long): Boolean = versionCode > installedCode
}

/** The release asset the updater installs; any other APK in the release is ignored. */
internal const val UPDATE_ASSET_NAME = "opencode-android.apk"

/**
 * Maps a SemVer tag `vX.Y.Z` to a monotonic versionCode:
 * `100_000 + X * 1_000_000 + Y * 1_000 + Z`, with X <= 2000 and Y, Z in 0..999.
 * Tags below `v0.3.0` are rejected: the legacy `v0.2.N` codes are not monotonic with this
 * formula, so they are outside the contract.
 */
internal fun expectedVersionCode(tag: String): Long? {
    val match = Regex("""^v?(\d+)\.(\d+)\.(\d+)$""").find(tag) ?: return null
    val major = match.groupValues[1].toLongOrNull() ?: return null
    val minor = match.groupValues[2].toLongOrNull() ?: return null
    val patch = match.groupValues[3].toLongOrNull() ?: return null
    if (major > 2_000L || minor !in 0L..999L || patch !in 0L..999L) return null
    if (major == 0L && minor < 3L) return null
    return 100_000L + major * 1_000_000L + minor * 1_000L + patch
}

/**
 * Builds the update offer from a GitHub release: the tag maps to a versionCode and the exact
 * asset [UPDATE_ASSET_NAME] is the one that installs. Null when either is missing.
 */
internal fun appUpdateRelease(
    tag: String,
    notes: String?,
    assets: Map<String, String>,
): AppUpdateRelease? {
    val code = expectedVersionCode(tag) ?: return null
    val downloadUrl = assets[UPDATE_ASSET_NAME] ?: return null
    return AppUpdateRelease(
        tag = tag,
        version = tag.removePrefix("v"),
        versionCode = code,
        notes = notes.orEmpty(),
        downloadUrl = downloadUrl,
    )
}

private const val UPDATE_REPO = "primigenum/opencode-android"
private const val UPDATE_API_URL = "https://api.github.com/repos/$UPDATE_REPO/releases/latest"
private const val UPDATE_WEB_URL = "https://github.com/$UPDATE_REPO/releases/latest"
private const val UPDATE_DOWNLOAD_BASE = "https://github.com/$UPDATE_REPO/releases/download"
private const val GITHUB_HOST = "github.com"

internal const val UPDATE_CHECK_INTERVAL_MILLIS = 15 * 60 * 1000L
private const val UPDATE_PREFERENCES_NAME = "app_update"
private const val LAST_CHECK_AT_MILLIS_KEY = "last_check_at_millis"

/** Whether an automatic check is due: no valid record or at least the interval since the last attempt. */
internal fun isUpdateCheckDue(
    now: Long,
    lastCheckAtMillis: Long?,
    intervalMillis: Long = UPDATE_CHECK_INTERVAL_MILLIS,
): Boolean = lastCheckAtMillis == null ||
    lastCheckAtMillis <= 0L ||
    now < lastCheckAtMillis ||
    now - lastCheckAtMillis >= intervalMillis

/**
 * Throttles automatic update checks. [claimAutomaticCheck] records the attempt before returning
 * true, so a failed request still counts and the next launch waits the interval; [recordManualCheck]
 * records a manual attempt without consulting the gate.
 */
internal class UpdateCheckGate(
    private val now: () -> Long,
    private val lastCheck: () -> Long?,
    private val recordCheck: (Long) -> Unit,
) {
    fun claimAutomaticCheck(): Boolean {
        val instant = now()
        if (!isUpdateCheckDue(instant, lastCheck())) return false
        recordCheck(instant)
        return true
    }

    fun recordManualCheck() {
        recordCheck(now())
    }
}

/** Persists the last update-check attempt across launches in the dedicated `app_update` prefs. */
internal class UpdateCheckStore(context: Context) {
    private val preferences: SharedPreferences =
        context.getSharedPreferences(UPDATE_PREFERENCES_NAME, Context.MODE_PRIVATE)

    fun lastCheckAtMillis(): Long? =
        if (preferences.contains(LAST_CHECK_AT_MILLIS_KEY)) {
            preferences.getLong(LAST_CHECK_AT_MILLIS_KEY, 0L)
        } else {
            null
        }

    fun recordCheckAtMillis(instant: Long) {
        preferences.edit().putLong(LAST_CHECK_AT_MILLIS_KEY, instant).apply()
    }
}

private val UPDATE_JSON = Json { ignoreUnknownKeys = true }
private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

/**
 * Extracts the release tag from the web `releases/latest` redirect `Location`.
 * Only a `github.com` URL to this repository's `/releases/tag/<tag>` path with a valid SemVer tag
 * is accepted; relative locations resolve against `https://github.com`.
 */
internal fun webReleaseTag(location: String?): String? {
    val value = location?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val parsed = try {
        URI("https://$GITHUB_HOST").resolve(URI(value))
    } catch (_: URISyntaxException) {
        return null
    } catch (_: IllegalArgumentException) {
        return null
    }
    if (parsed.scheme != "https" || parsed.host != GITHUB_HOST) return null
    if (parsed.port != -1 && parsed.port != 443) return null
    val prefix = "/$UPDATE_REPO/releases/tag/"
    val path = parsed.rawPath.orEmpty()
    if (!path.startsWith(prefix)) return null
    val tag = path.removePrefix(prefix).removeSuffix("/")
    if (tag.isEmpty() || '/' in tag) return null
    return tag.takeIf { expectedVersionCode(it) != null }
}

/** The release the updater offers when only the web redirect is available: no notes, direct asset URL. */
internal fun webFallbackRelease(tag: String): AppUpdateRelease? {
    val code = expectedVersionCode(tag) ?: return null
    return AppUpdateRelease(
        tag = tag,
        version = tag.removePrefix("v"),
        versionCode = code,
        notes = "",
        downloadUrl = "$UPDATE_DOWNLOAD_BASE/$tag/$UPDATE_ASSET_NAME",
    )
}

private class GitHubApiHttpException(val code: Int, cause: Throwable? = null) :
    IOException("GitHub answered $code", cause)

private class WebFallbackException(message: String) : IOException(message)

/** Whether the downloaded APK is this app at the version the release advertises. */
internal fun isValidUpdateApk(
    packageName: String?,
    versionCode: Long,
    expectedPackageName: String,
    expectedVersionCode: Long,
): Boolean = packageName == expectedPackageName && versionCode == expectedVersionCode

/** Unstamped local builds use `versionCode = 1`; only release-stamped builds auto-update at launch. */
internal fun shouldAutoUpdateInstalledCode(installedCode: Long): Boolean = installedCode >= 100_000L

/**
 * The Update row's badge: the release version only when it is newer than the installed build.
 * The row is the trigger to check, so an equal version would read as an offer to update to what
 * already runs.
 */
internal fun updateBadge(release: AppUpdateRelease?, installedCode: Long): String? =
    release?.takeIf { it.isNewerThan(installedCode) }?.version

/**
 * Resolves the latest release of `primigenum/opencode-android`: the GitHub API first, and when the
 * API is rate-limited, failing or unreachable, the web `releases/latest` redirect with the direct
 * asset URL for the tag it points to.
 */
internal suspend fun latestGitHubRelease(http: OkHttpClient): AppUpdateRelease? = withContext(Dispatchers.IO) {
    try {
        fetchApiRelease(http)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (apiError: IOException) {
        try {
            fetchWebRelease(http)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (webError: IOException) {
            throw when {
                apiError is GitHubApiHttpException -> GitHubApiHttpException(apiError.code, webError)
                webError is WebFallbackException -> apiError.apply { addSuppressed(webError) }
                else -> webError
            }
        }
    }
}

private fun fetchApiRelease(http: OkHttpClient): AppUpdateRelease? {
    val request = Request.Builder()
        .url(UPDATE_API_URL)
        .header("Accept", "application/vnd.github+json")
        .header("User-Agent", "opencode-android")
        .build()
    http.newCall(request).execute().use { response ->
        // No release on the fork yet: nothing to offer, not an error.
        if (response.code == 404) return null
        if (!response.isSuccessful) throw GitHubApiHttpException(response.code)
        val release = UPDATE_JSON.decodeFromString(GitHubRelease.serializer(), response.body.string())
        return appUpdateRelease(
            tag = release.tagName,
            notes = release.body,
            assets = release.assets.associate { it.name to it.downloadUrl },
        )
    }
}

private fun fetchWebRelease(http: OkHttpClient): AppUpdateRelease {
    val noRedirects = http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    val request = Request.Builder()
        .url(UPDATE_WEB_URL)
        .header("User-Agent", "opencode-android")
        .build()
    noRedirects.newCall(request).execute().use { response ->
        if (response.code !in REDIRECT_CODES) {
            throw WebFallbackException("GitHub web release answered ${response.code}")
        }
        val tag = webReleaseTag(response.header("Location"))
            ?: throw WebFallbackException("GitHub web release redirected to an invalid location")
        return webFallbackRelease(tag)
            ?: throw WebFallbackException("GitHub web release has an invalid tag")
    }
}

/**
 * Reads `primigenum/opencode-android`'s latest GitHub release, downloads its APK to
 * `cacheDir/updates/`, and installs it through a `PackageInstaller` session.
 * Unauthenticated GitHub calls: the automatic launch check is throttled to once every 15 minutes
 * across app launches (the last attempt is persisted), the manual check is immediate; never
 * polled.
 */
class AppUpdateClient(private val context: Context) {
    private val checkGate: UpdateCheckGate by lazy {
        val store = UpdateCheckStore(context)
        UpdateCheckGate(
            now = System::currentTimeMillis,
            lastCheck = store::lastCheckAtMillis,
            recordCheck = store::recordCheckAtMillis,
        )
    }

    /** Whether an automatic launch check is due, recording the attempt before the request goes out. */
    internal fun claimAutomaticUpdateCheck(): Boolean = checkGate.claimAutomaticCheck()

    /** Records a manual check attempt so the following automatic launch check waits the interval. */
    internal fun recordUpdateCheck() = checkGate.recordManualCheck()

    /** The latest release this app can install, or null when there is none (yet) for it. */
    suspend fun latestRelease(): AppUpdateRelease? = latestGitHubRelease(http)

    /** Downloads [release]'s APK, replacing any earlier one, and reports `bytesRead / contentLength`. */
    suspend fun download(release: AppUpdateRelease, onProgress: (Float) -> Unit): File =
        withContext(Dispatchers.IO) {
            val directory = File(context.cacheDir, "updates").apply { mkdirs() }
            directory.listFiles()?.forEach { it.delete() }
            val apk = File(directory, "opencode-update.apk")
            try {
                val request = Request.Builder()
                    .url(release.downloadUrl)
                    .header("User-Agent", "opencode-android")
                    .build()
                http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("GitHub answered ${response.code}")
                    val total = response.body.contentLength()
                    response.body.byteStream().use { input ->
                        apk.outputStream().use { output ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            var read = 0L
                            var reported = -1
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                                read += count
                                // One state write per percent, not per read: the dialog redraws at most 100 times.
                                if (total > 0) {
                                    val percent = ((read * 100) / total).toInt().coerceIn(0, 100)
                                    if (percent != reported) {
                                        reported = percent
                                        onProgress(percent / 100f)
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (error: Throwable) {
                apk.delete()
                throw error
            }
            // The installer trusts this file: it must be this app, at the version the release says.
            val info = context.packageManager.getPackageArchiveInfo(apk.path, PackageManager.PackageInfoFlags.of(0))
            val valid = info != null &&
                isValidUpdateApk(info.packageName, info.longVersionCode, context.packageName, release.versionCode)
            if (!valid) {
                apk.delete()
                throw IOException("Invalid update APK")
            }
            onProgress(1f)
            apk
        }

    /** Whether Android lets this app request installs ("install unknown apps"). */
    fun canInstallPackages(): Boolean = context.packageManager.canRequestPackageInstalls()

    /** Where the user grants this app the install permission Android requires. */
    fun openInstallPermissionSettings() {
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Installs [apk] through a package installer session; the result goes to [AppUpdateInstallReceiver]. */
    fun install(apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        try {
            installer.openSession(sessionId).use { session ->
                apk.inputStream().use { input ->
                    session.openWrite("base.apk", 0, apk.length()).use { output ->
                        input.copyTo(output)
                        session.fsync(output)
                    }
                }
                val statusIntent = Intent(context, AppUpdateInstallReceiver::class.java)
                    .setPackage(context.packageName)
                val mutableFlag =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                val pendingIntent = PendingIntent.getBroadcast(
                    context,
                    sessionId,
                    statusIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag,
                )
                session.commit(pendingIntent.intentSender)
            }
        } catch (error: Throwable) {
            runCatching { installer.abandonSession(sessionId) }
            throw error
        }
    }

    /** Deletes the downloaded APK after Android installs it. */
    fun clearDownloadedUpdate() {
        clearDownloadedUpdates(context)
    }

    /** Shows the confirmation dialog PackageInstaller asked for with `STATUS_PENDING_USER_ACTION`. */
    fun startInstallerConfirmation(intent: Intent) {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private companion object {
        val http: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}

/** The FileProvider declared in this module's manifest for the downloaded APK (`.updates`). */
class AppUpdateFileProvider : FileProvider()

/** What PackageInstaller reported, freed of Android types so it is unit-testable. */
internal sealed interface PackageInstallerOutcome {
    data object Success : PackageInstallerOutcome
    data object PendingUserAction : PackageInstallerOutcome
    data class Failure(val message: String) : PackageInstallerOutcome
}

internal fun resolvePackageInstallerStatus(
    status: Int,
    message: String?,
    hasConfirmIntent: Boolean,
): PackageInstallerOutcome = when (status) {
    PackageInstaller.STATUS_SUCCESS -> PackageInstallerOutcome.Success
    PackageInstaller.STATUS_PENDING_USER_ACTION -> if (hasConfirmIntent) {
        PackageInstallerOutcome.PendingUserAction
    } else {
        PackageInstallerOutcome.Failure("PackageInstaller requires user action but sent no confirmation intent")
    }
    else -> PackageInstallerOutcome.Failure(
        message?.trim()?.takeIf { it.isNotEmpty() } ?: packageInstallerFailureMessage(status),
    )
}

private fun packageInstallerFailureMessage(status: Int): String = when (status) {
    PackageInstaller.STATUS_FAILURE_ABORTED -> "Installation aborted"
    PackageInstaller.STATUS_FAILURE_BLOCKED -> "Installation blocked"
    PackageInstaller.STATUS_FAILURE_CONFLICT -> "Installation conflict"
    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "Installation incompatible"
    PackageInstaller.STATUS_FAILURE_INVALID -> "Installation invalid"
    PackageInstaller.STATUS_FAILURE_STORAGE -> "Installation storage failure"
    PackageInstaller.STATUS_FAILURE -> "Installation failed"
    else -> "Installation failed (status $status)"
}

/** Receives the session result and hands it to the active [AppUpdateController]. */
class AppUpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val confirmIntent =
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) confirmationIntent(intent) else null
        val outcome = resolvePackageInstallerStatus(
            status = status,
            message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE),
            hasConfirmIntent = confirmIntent != null,
        )
        val controller = AppUpdateController.active
        if (controller == null) {
            if (outcome == PackageInstallerOutcome.Success) clearDownloadedUpdates(context)
            return
        }
        controller.onPackageInstallerStatus(outcome, confirmIntent)
    }
}

private fun confirmationIntent(intent: Intent): Intent? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
    } else {
        @Suppress("DEPRECATION")
        intent.getParcelableExtra(Intent.EXTRA_INTENT)
    }

internal fun clearDownloadedUpdates(context: Context) {
    File(context.cacheDir, "updates").deleteRecursively()
}

/** What Settings › Update is doing; [Idle] hides the dialog. */
sealed interface AppUpdateState {
    data object Idle : AppUpdateState
    data object Checking : AppUpdateState
    data object UpToDate : AppUpdateState
    data class Available(val release: AppUpdateRelease) : AppUpdateState
    data class Downloading(val progress: Float) : AppUpdateState
    data class Ready(val apk: File, val permissionNeeded: Boolean = false) : AppUpdateState
    data object Installing : AppUpdateState
    data class Failed(val message: String?) : AppUpdateState
}

/** Drives [AppUpdateClient] for Settings: one dialog, one running job, every error visible. */
@Stable
class AppUpdateController(
    private val client: AppUpdateClient,
    private val scope: CoroutineScope,
) {
    var state by mutableStateOf<AppUpdateState>(AppUpdateState.Idle)
        private set

    /** The last fetched release; kept after a dismiss so the row's badge survives closing the dialog. */
    var latest by mutableStateOf<AppUpdateRelease?>(null)
        private set

    private var job: Job? = null
    private var pendingConfirmationIntent: Intent? = null

    init {
        active = this
    }

    /** Manual check: always queries GitHub immediately and records the attempt for the throttle. */
    fun check() {
        job?.cancel()
        state = AppUpdateState.Checking
        client.recordUpdateCheck()
        job = scope.launch {
            val installed = AppVersion.current.build.toLongOrNull() ?: 0L
            state = try {
                val release = client.latestRelease()
                latest = release
                if (release == null || !release.isNewerThan(installed)) AppUpdateState.UpToDate
                else AppUpdateState.Available(release)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppUpdateState.Failed(error.message)
            }
        }
    }

    /** Downloads the offered release, or opens the installer once it's downloaded. */
    fun install() {
        when (val current = state) {
            is AppUpdateState.Available -> download(current.release)
            is AppUpdateState.Ready -> installReady(current)
            is AppUpdateState.Failed -> check()
            else -> Unit
        }
    }

    fun dismiss() {
        job?.cancel()
        job = null
        state = AppUpdateState.Idle
    }

    /**
     * Runs once per process, as the app opens: at most once every 15 minutes since the last
     * persisted attempt, a newer release downloads and hands itself to the installer without a tap,
     * and with nothing to install (or no network) nothing is shown. The attempt is recorded before
     * the request so a failure still waits the same interval.
     */
    fun checkAutomaticallyOnLaunch() {
        if (checkedOnLaunch) return
        checkedOnLaunch = true
        job?.cancel()
        job = scope.launch {
            val installed = AppVersion.current.build.toLongOrNull() ?: 0L
            if (!shouldAutoUpdateInstalledCode(installed)) {
                state = AppUpdateState.Idle
                return@launch
            }
            if (!client.claimAutomaticUpdateCheck()) {
                state = AppUpdateState.Idle
                return@launch
            }
            val release = try {
                client.latestRelease().also { latest = it }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (release == null || !release.isNewerThan(installed)) {
                state = AppUpdateState.Idle
                return@launch
            }
            startDownload(release)
        }
    }

    /**
     * Back from Android's install-permission screen or the package installer's confirmation
     * dialog: relaunch a deferred confirmation and retry a waiting install.
     */
    fun retryPendingInstallOnResume() {
        launchPendingConfirmation()
        val current = state as? AppUpdateState.Ready ?: return
        if (!current.permissionNeeded || !client.canInstallPackages()) return
        installReady(current)
    }

    /** PackageInstaller's result for the session [installReady] started. */
    internal fun onPackageInstallerStatus(outcome: PackageInstallerOutcome, confirmIntent: Intent?) {
        when (outcome) {
            PackageInstallerOutcome.Success -> {
                pendingConfirmationIntent = null
                client.clearDownloadedUpdate()
                state = AppUpdateState.Idle
            }
            PackageInstallerOutcome.PendingUserAction -> {
                pendingConfirmationIntent = confirmIntent
                state = AppUpdateState.Installing
                launchPendingConfirmation()
            }
            is PackageInstallerOutcome.Failure -> {
                pendingConfirmationIntent = null
                state = AppUpdateState.Failed(outcome.message)
            }
        }
    }

    /** Stops listening for install results when its composition goes away. */
    fun release() {
        pendingConfirmationIntent = null
        if (active === this) active = null
    }

    private fun launchPendingConfirmation() {
        val intent = pendingConfirmationIntent ?: return
        try {
            client.startInstallerConfirmation(intent)
            pendingConfirmationIntent = null
        } catch (_: Exception) {
            // Background activity launch restrictions defer it to the next ON_RESUME.
        }
    }

    private fun download(release: AppUpdateRelease) {
        job?.cancel()
        startDownload(release)
    }

    /** The download installs the APK as soon as it lands. */
    private fun startDownload(release: AppUpdateRelease) {
        state = AppUpdateState.Downloading(0f)
        job = scope.launch {
            try {
                val apk = client.download(release) { progress ->
                    if (isActive) state = AppUpdateState.Downloading(progress)
                }
                installReady(AppUpdateState.Ready(apk))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                state = AppUpdateState.Failed(error.message)
            }
        }
    }

    private fun installReady(current: AppUpdateState.Ready) {
        if (!client.canInstallPackages()) {
            // Android 8+ needs this app allowed to install packages; the resume retry installs
            // once the user grants it.
            state = try {
                client.openInstallPermissionSettings()
                AppUpdateState.Ready(current.apk, permissionNeeded = true)
            } catch (error: Exception) {
                AppUpdateState.Failed(error.message)
            }
            return
        }
        try {
            client.install(current.apk)
            state = AppUpdateState.Installing
        } catch (error: Exception) {
            state = AppUpdateState.Failed(error.message)
        }
    }

    internal companion object {
        /** One launch check per process: a configuration change doesn't re-check. */
        private var checkedOnLaunch = false

        /** The controller a PackageInstaller result should reach; the latest composition wins. */
        @Volatile
        var active: AppUpdateController? = null
    }
}

/** The updater shared by the launch effect and Settings inside `OpenCodeAppTheme`. */
val LocalAppUpdateController = staticCompositionLocalOf<AppUpdateController?> { null }

/** Remembers the updater controller shared by the launch effect and Settings. */
@Composable
fun rememberAppUpdateController(): AppUpdateController {
    val scope = rememberCoroutineScope()
    val controller = remember { AppUpdateController(AppUpdateClient(dependency(AppContext)), scope) }
    DisposableEffect(controller) {
        onDispose { controller.release() }
    }
    return controller
}

@Serializable
private data class GitHubRelease(
    @SerialName("tag_name") val tagName: String,
    val body: String? = null,
    val assets: List<GitHubAsset> = emptyList(),
)

@Serializable
private data class GitHubAsset(
    val name: String,
    @SerialName("browser_download_url") val downloadUrl: String,
)
