package ai.opencode.feature.settings

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.dependency
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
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

/** Whether the downloaded APK is this app at the version the release advertises. */
internal fun isValidUpdateApk(
    packageName: String?,
    versionCode: Long,
    expectedPackageName: String,
    expectedVersionCode: Long,
): Boolean = packageName == expectedPackageName && versionCode == expectedVersionCode

/**
 * Reads `primigenum/opencode-android`'s latest GitHub release, downloads its APK to
 * `cacheDir/updates/`, and hands it to Android's installer through the app's FileProvider.
 * Unauthenticated GitHub calls: once per process as the app opens, and when the user asks; never
 * polled.
 */
class AppUpdateClient(private val context: Context) {
    private val json = Json { ignoreUnknownKeys = true }

    /** The latest release this app can install, or null when there is none (yet) for it. */
    suspend fun latestRelease(): AppUpdateRelease? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("https://api.github.com/repos/primigenum/opencode-android/releases/latest")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "opencode-android")
            .build()
        http.newCall(request).execute().use { response ->
            // No release on the fork yet: nothing to offer, not an error.
            if (response.code == 404) return@withContext null
            if (!response.isSuccessful) throw IOException("GitHub answered ${response.code}")
            val release = json.decodeFromString(GitHubRelease.serializer(), response.body.string())
            appUpdateRelease(
                tag = release.tagName,
                notes = release.body,
                assets = release.assets.associate { it.name to it.downloadUrl },
            )
        }
    }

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

    /** Opens Android's installer on [apk]; the caller checks [canInstallPackages] first. */
    fun install(apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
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

/** What Settings › Update is doing; [Idle] hides the dialog. */
sealed interface AppUpdateState {
    data object Idle : AppUpdateState
    data object Checking : AppUpdateState
    data object UpToDate : AppUpdateState
    data class Available(val release: AppUpdateRelease) : AppUpdateState
    data class Downloading(val progress: Float) : AppUpdateState
    data class Ready(val apk: File, val permissionNeeded: Boolean = false) : AppUpdateState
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

    private var job: Job? = null

    fun check() {
        job?.cancel()
        state = AppUpdateState.Checking
        job = scope.launch {
            val installed = AppVersion.current.build.toLongOrNull() ?: 0L
            state = try {
                val release = client.latestRelease()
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
     * Runs once per process, as the app opens: a newer release downloads and hands itself to the
     * installer without a tap, and with nothing to install (or no network) nothing is shown.
     */
    fun checkAutomaticallyOnLaunch() {
        if (checkedOnLaunch) return
        checkedOnLaunch = true
        job?.cancel()
        job = scope.launch {
            val installed = AppVersion.current.build.toLongOrNull() ?: 0L
            val release = try {
                client.latestRelease()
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
     * Back from Android's install-permission screen: when the user has just allowed this app to
     * install packages, the waiting APK goes to the installer without another tap.
     */
    fun retryPendingInstallOnResume() {
        val current = state as? AppUpdateState.Ready ?: return
        if (!current.permissionNeeded || !client.canInstallPackages()) return
        installReady(current)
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
            state = AppUpdateState.Idle
        } catch (error: Exception) {
            state = AppUpdateState.Failed(error.message)
        }
    }

    private companion object {
        /** One launch check per process: a configuration change doesn't re-check. */
        private var checkedOnLaunch = false
    }
}

/** Remembers an [AppUpdateController] for Settings' root page. */
@Composable
fun rememberAppUpdateController(): AppUpdateController {
    val scope = rememberCoroutineScope()
    return remember { AppUpdateController(AppUpdateClient(dependency(AppContext)), scope) }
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
