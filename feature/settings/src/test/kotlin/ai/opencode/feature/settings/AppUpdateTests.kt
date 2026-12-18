package ai.opencode.feature.settings

import android.content.pm.PackageInstaller
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** The tag is the updater's whole contract: SemVer `vX.Y.Z` → versionCode `100000 + X*1000000 + Y*1000 + Z`, from v0.3.0. */
class AppUpdateTests {
    @Test fun releaseTagNamesTheVersionCode() {
        assertEquals(103_000L, expectedVersionCode("v0.3.0"))
        assertEquals(103_001L, expectedVersionCode("v0.3.1"))
        assertEquals(104_000L, expectedVersionCode("v0.4.0"))
        assertEquals(1_100_000L, expectedVersionCode("v1.0.0"))
        assertEquals(2_001_099_999L, expectedVersionCode("v2000.999.999"))
    }

    @Test fun tagsOutsideTheContractAreIgnored() {
        assertNull(expectedVersionCode("v0.2.17"))
        assertNull(expectedVersionCode("v0.0.0"))
        assertNull(expectedVersionCode("v2001.0.0"))
        assertNull(expectedVersionCode("v0.1000.0"))
        assertNull(expectedVersionCode("v0.3.1000"))
        assertNull(expectedVersionCode("v0.3.0-beta"))
    }

    @Test fun tagsThatDoNotFitThePatternAreIgnored() {
        assertNull(expectedVersionCode("v0.3"))
        assertNull(expectedVersionCode("v0.3.0.1"))
        assertNull(expectedVersionCode("v0.3.-1"))
        assertNull(expectedVersionCode("V0.3.1"))
        assertNull(expectedVersionCode("v0.3.1 "))
        assertNull(expectedVersionCode("nightly"))
        assertNull(expectedVersionCode(""))
        assertNull(expectedVersionCode("v0.3.99999999999999999999"))
    }

    @Test fun versionCodesAreMonotonic() {
        val tags = listOf("v0.3.0", "v0.3.1", "v0.3.999", "v0.4.0", "v0.999.999", "v1.0.0")
        val codes = tags.map { expectedVersionCode(it)!! }
        assertEquals(codes.sorted(), codes)
        assertEquals(codes.size, codes.distinct().size)
    }

    @Test fun everyBumpIsNewerThanTheReleaseBeforeIt() {
        val patch = AppUpdateRelease("v0.3.1", "0.3.1", 103_001L, "", "https://example.invalid/app.apk")
        assertTrue(patch.isNewerThan(103_000L))
        assertFalse(patch.isNewerThan(103_001L))
        val minor = AppUpdateRelease("v0.4.0", "0.4.0", 104_000L, "", "https://example.invalid/app.apk")
        assertTrue(minor.isNewerThan(103_999L))
        val major = AppUpdateRelease("v1.0.0", "1.0.0", 1_100_000L, "", "https://example.invalid/app.apk")
        assertTrue(major.isNewerThan(1_099_999L))
    }

    @Test fun theSemVerCodesBeatTheInstalledLegacyCode() {
        assertTrue(103_001L > 103_000L)
        assertTrue(103_000L > 100_024L)
        assertTrue(AppUpdateRelease("v0.3.0", "0.3.0", 103_000L, "", "").isNewerThan(100_024L))
        assertFalse(AppUpdateRelease("v0.3.0", "0.3.0", 103_000L, "", "").isNewerThan(103_001L))
    }

    @Test fun theExactAssetBuildsTheRelease() {
        val release = appUpdateRelease(
            tag = "v0.3.1",
            notes = "notes",
            assets = mapOf("opencode-android.apk" to "https://example.invalid/opencode-android.apk"),
        )
        assertEquals(
            AppUpdateRelease("v0.3.1", "0.3.1", 103_001L, "notes", "https://example.invalid/opencode-android.apk"),
            release,
        )
    }

    @Test fun releasesWithoutTheExactAssetAreIgnored() {
        assertNull(appUpdateRelease("v0.3.1", null, mapOf("app-debug.apk" to "https://example.invalid/app-debug.apk")))
        assertNull(appUpdateRelease("v0.3.1", null, mapOf("opencode-android.apk.zip" to "https://example.invalid/x")))
        assertNull(appUpdateRelease("v0.3.1", null, emptyMap()))
        assertNull(appUpdateRelease("v0.2.17", null, mapOf("opencode-android.apk" to "https://example.invalid/x")))
    }

    @Test fun theDownloadedApkMustBeThisAppAtTheOfferedVersion() {
        val expectedPackage = "ai.opencode.mobilecode.debug"
        assertTrue(isValidUpdateApk(expectedPackage, 103_001L, expectedPackage, 103_001L))
        assertFalse(isValidUpdateApk("ai.opencode.mobilecode", 103_001L, expectedPackage, 103_001L))
        assertFalse(isValidUpdateApk(expectedPackage, 103_002L, expectedPackage, 103_001L))
        assertFalse(isValidUpdateApk(expectedPackage, 103_000L, expectedPackage, 103_001L))
        assertFalse(isValidUpdateApk(null, 103_001L, expectedPackage, 103_001L))
    }

    @Test fun theBadgeIsHiddenWhenTheReleaseIsTheInstalledBuild() {
        val release = AppUpdateRelease("v0.3.7", "0.3.7", 103_007L, "", "")
        assertNull(updateBadge(release, 103_007L))
    }

    @Test fun theBadgeNamesTheReleaseNewerThanTheInstalledBuild() {
        val release = AppUpdateRelease("v0.3.7", "0.3.7", 103_007L, "", "")
        assertEquals("0.3.7", updateBadge(release, 1L))
    }

    @Test fun theBadgeIsHiddenWithoutARelease() {
        assertNull(updateBadge(null, 1L))
    }

    @Test fun onlyStampedBuildsAutoUpdate() {
        assertFalse(shouldAutoUpdateInstalledCode(0L))
        assertFalse(shouldAutoUpdateInstalledCode(1L))
        assertFalse(shouldAutoUpdateInstalledCode(99_999L))
        assertTrue(shouldAutoUpdateInstalledCode(100_000L))
        assertTrue(shouldAutoUpdateInstalledCode(100_017L))
        assertTrue(shouldAutoUpdateInstalledCode(100_018L))
    }

    @Test fun packageInstallerSuccessIsInstalled() {
        assertEquals(
            PackageInstallerOutcome.Success,
            resolvePackageInstallerStatus(PackageInstaller.STATUS_SUCCESS, null, hasConfirmIntent = false),
        )
    }

    @Test fun packageInstallerPendingUserActionNeedsAConfirmationIntent() {
        assertEquals(
            PackageInstallerOutcome.PendingUserAction,
            resolvePackageInstallerStatus(
                PackageInstaller.STATUS_PENDING_USER_ACTION,
                null,
                hasConfirmIntent = true,
            ),
        )
        assertEquals(
            PackageInstallerOutcome.Failure("PackageInstaller requires user action but sent no confirmation intent"),
            resolvePackageInstallerStatus(
                PackageInstaller.STATUS_PENDING_USER_ACTION,
                null,
                hasConfirmIntent = false,
            ),
        )
    }

    @Test fun packageInstallerFailuresSurfaceTheirMessageOrACodeFallback() {
        assertEquals(
            PackageInstallerOutcome.Failure("blocked by policy"),
            resolvePackageInstallerStatus(PackageInstaller.STATUS_FAILURE_BLOCKED, "blocked by policy", false),
        )
        assertEquals(
            PackageInstallerOutcome.Failure("Installation blocked"),
            resolvePackageInstallerStatus(PackageInstaller.STATUS_FAILURE_BLOCKED, null, false),
        )
        assertEquals(
            PackageInstallerOutcome.Failure("Installation conflict"),
            resolvePackageInstallerStatus(PackageInstaller.STATUS_FAILURE_CONFLICT, " ", false),
        )
        assertEquals(
            PackageInstallerOutcome.Failure("Installation failed"),
            resolvePackageInstallerStatus(PackageInstaller.STATUS_FAILURE, null, false),
        )
    }

    @Test fun apiReleaseIsUsedWithoutTheWebFallback() = runBlocking {
        val requests = mutableListOf<Request>()
        val client = routingClient { request ->
            requests += request
            when (request.url.toString()) {
                API_RELEASE_URL -> jsonResponse(
                    request,
                    200,
                    """{"tag_name":"v0.3.18","body":"Release notes","assets":[{"name":"opencode-android.apk","browser_download_url":"https://github.com/primigenum/opencode-android/releases/download/v0.3.18/opencode-android.apk"}]}""",
                )
                else -> throw AssertionError("Unexpected request ${request.url}")
            }
        }

        val release = latestGitHubRelease(client)

        assertEquals(
            AppUpdateRelease(
                tag = "v0.3.18",
                version = "0.3.18",
                versionCode = 103_018L,
                notes = "Release notes",
                downloadUrl = "https://github.com/primigenum/opencode-android/releases/download/v0.3.18/opencode-android.apk",
            ),
            release,
        )
        assertEquals(1, requests.size)
        assertEquals("application/vnd.github+json", requests.single().header("Accept"))
        assertEquals("opencode-android", requests.single().header("User-Agent"))
    }

    @Test fun missingApiReleaseReturnsNullWithoutTheWebFallback() = runBlocking {
        val requests = mutableListOf<Request>()
        val client = routingClient { request ->
            requests += request
            when (request.url.toString()) {
                API_RELEASE_URL -> statusResponse(request, 404)
                else -> throw AssertionError("Unexpected request ${request.url}")
            }
        }

        assertNull(latestGitHubRelease(client))
        assertEquals(1, requests.size)
    }

    @Test fun rateLimitedOrFailedApiFallsBackToTheWebRelease() = runBlocking {
        for (apiCode in listOf(403, 429, 500, 503)) {
            val requests = mutableListOf<Request>()
            val client = routingClient { request ->
                requests += request
                when (request.url.toString()) {
                    API_RELEASE_URL -> statusResponse(request, apiCode)
                    WEB_RELEASE_URL -> redirectResponse(request, ABSOLUTE_TAG_LOCATION)
                    else -> throw AssertionError("Unexpected request ${request.url}")
                }
            }

            assertEquals("API $apiCode", expectedFallbackRelease(), latestGitHubRelease(client))
            assertEquals(
                "API $apiCode",
                listOf(API_RELEASE_URL, WEB_RELEASE_URL),
                requests.map { it.url.toString() },
            )
            assertEquals("opencode-android", requests[1].header("User-Agent"))
            assertEquals("GET", requests[1].method)
        }
    }

    @Test fun relativeRedirectLocationsResolveToTheSameRelease() = runBlocking {
        val locations = listOf(
            "/primigenum/opencode-android/releases/tag/v0.3.18",
            "/primigenum/opencode-android/releases/tag/v0.3.18/",
            "https://github.com/primigenum/opencode-android/releases/tag/v0.3.18/",
        )
        for (location in locations) {
            val client = routingClient { request ->
                when (request.url.toString()) {
                    API_RELEASE_URL -> statusResponse(request, 403)
                    WEB_RELEASE_URL -> redirectResponse(request, location)
                    else -> throw AssertionError("Unexpected request ${request.url}")
                }
            }
            assertEquals(location, expectedFallbackRelease(), latestGitHubRelease(client))
        }
    }

    @Test fun invalidWebFallbackThrowsInsteadOfReturningARelease() {
        val cases: List<Pair<String, (Request) -> Response>> = listOf(
            "200 web page" to { statusResponse(it, 200) },
            "404 web page" to { statusResponse(it, 404) },
            "500 web page" to { statusResponse(it, 500) },
            "missing Location" to { redirectResponse(it, null) },
            "foreign host" to { redirectResponse(it, "https://evil.example/primigenum/opencode-android/releases/tag/v0.3.18") },
            "protocol relative foreign host" to { redirectResponse(it, "//evil.example/primigenum/opencode-android/releases/tag/v0.3.18") },
            "other repo path" to { redirectResponse(it, "https://github.com/primigenum/other/releases/tag/v0.3.18") },
            "download path" to { redirectResponse(it, "https://github.com/primigenum/opencode-android/releases/download/v0.3.18/opencode-android.apk") },
            "legacy tag" to { redirectResponse(it, "https://github.com/primigenum/opencode-android/releases/tag/v0.2.9") },
            "malformed tag" to { redirectResponse(it, "https://github.com/primigenum/opencode-android/releases/tag/nightly") },
            "partial tag" to { redirectResponse(it, "https://github.com/primigenum/opencode-android/releases/tag/v0.3") },
        )
        for ((name, response) in cases) {
            val client = routingClient { request ->
                when (request.url.toString()) {
                    API_RELEASE_URL -> statusResponse(request, 403)
                    WEB_RELEASE_URL -> response(request)
                    else -> throw AssertionError("Unexpected request ${request.url}")
                }
            }
            val error = failureOf<IOException> { runBlocking { latestGitHubRelease(client) } }
            assertEquals(name, "GitHub answered 403", error.message)
        }
    }

    @Test fun transportFailureOnApiFallsBackToTheWebRelease() = runBlocking {
        val requests = mutableListOf<Request>()
        val client = routingClient { request ->
            requests += request
            when (request.url.toString()) {
                API_RELEASE_URL -> throw IOException("API unreachable")
                WEB_RELEASE_URL -> redirectResponse(request, ABSOLUTE_TAG_LOCATION)
                else -> throw AssertionError("Unexpected request ${request.url}")
            }
        }

        assertEquals(expectedFallbackRelease(), latestGitHubRelease(client))
        assertEquals(listOf(API_RELEASE_URL, WEB_RELEASE_URL), requests.map { it.url.toString() })
    }

    @Test fun transportFailureOnBothKeepsTheWebError() {
        val client = routingClient { request ->
            when (request.url.toString()) {
                API_RELEASE_URL -> throw IOException("API unreachable")
                WEB_RELEASE_URL -> throw IOException("Web unreachable")
                else -> throw AssertionError("Unexpected request ${request.url}")
            }
        }

        val error = failureOf<IOException> { runBlocking { latestGitHubRelease(client) } }
        assertEquals("Web unreachable", error.message)
    }

    @Test fun transportFailureOnApiWithInvalidWebResponseKeepsTheApiError() {
        val client = routingClient { request ->
            when (request.url.toString()) {
                API_RELEASE_URL -> throw IOException("API unreachable")
                WEB_RELEASE_URL -> statusResponse(request, 200)
                else -> throw AssertionError("Unexpected request ${request.url}")
            }
        }

        val error = failureOf<IOException> { runBlocking { latestGitHubRelease(client) } }
        assertEquals("API unreachable", error.message)
    }

    @Test fun apiCancellationIsPropagatedWithoutFallback() {
        val requests = mutableListOf<Request>()
        val client = routingClient { request ->
            requests += request
            when (request.url.toString()) {
                API_RELEASE_URL -> throw CancellationException("cancelled")
                else -> throw AssertionError("Unexpected request ${request.url}")
            }
        }

        val error = failureOf<CancellationException> { runBlocking { latestGitHubRelease(client) } }
        assertEquals("cancelled", error.message)
        assertEquals(1, requests.size)
    }

    @Test fun webCancellationIsPropagated() {
        val requests = mutableListOf<Request>()
        val client = routingClient { request ->
            requests += request
            when (request.url.toString()) {
                API_RELEASE_URL -> statusResponse(request, 403)
                WEB_RELEASE_URL -> throw CancellationException("web cancelled")
                else -> throw AssertionError("Unexpected request ${request.url}")
            }
        }

        val error = failureOf<CancellationException> { runBlocking { latestGitHubRelease(client) } }
        assertEquals("web cancelled", error.message)
        assertEquals(listOf(API_RELEASE_URL, WEB_RELEASE_URL), requests.map { it.url.toString() })
    }

    @Test fun webRedirectTagsAreValidatedBeforeBuildingTheFallbackRelease() {
        assertEquals(
            "v0.3.18",
            webReleaseTag("https://github.com/primigenum/opencode-android/releases/tag/v0.3.18"),
        )
        assertEquals("v0.3.18", webReleaseTag("/primigenum/opencode-android/releases/tag/v0.3.18"))
        assertEquals("v0.3.18", webReleaseTag("/primigenum/opencode-android/releases/tag/v0.3.18/"))
        assertNull(webReleaseTag(null))
        assertNull(webReleaseTag(""))
        assertNull(webReleaseTag("not a url"))
        assertNull(webReleaseTag("https://evil.example/primigenum/opencode-android/releases/tag/v0.3.18"))
        assertNull(webReleaseTag("https://github.com:8443/primigenum/opencode-android/releases/tag/v0.3.18"))
        assertNull(webReleaseTag("http://github.com/primigenum/opencode-android/releases/tag/v0.3.18"))
        assertNull(webReleaseTag("https://github.com/primigenum/other/releases/tag/v0.3.18"))
        assertNull(webReleaseTag("https://github.com/primigenum/opencode-android/releases/tag/v0.3.18/other"))
        assertNull(webReleaseTag("https://github.com/primigenum/opencode-android/releases/tag/v0.2.9"))
        assertNull(webReleaseTag("https://github.com/primigenum/opencode-android/releases/tag/nightly"))
        assertEquals(expectedFallbackRelease(), webFallbackRelease("v0.3.18"))
        assertNull(webFallbackRelease("v0.2.9"))
    }

    @Test fun automaticCheckIsDueWithoutARecordAndRecordsBeforeTheRequest() {
        val now = 1_700_000_000_000L
        var stored: Long? = null
        val gate = UpdateCheckGate(
            now = { now },
            lastCheck = { stored },
            recordCheck = { stored = it },
        )

        assertTrue(gate.claimAutomaticCheck())
        assertEquals(now, stored)
    }

    @Test fun automaticCheckIsSkippedWithinFifteenMinutesWithoutTouchingTheRecord() {
        val now = 1_700_000_000_000L
        for (elapsed in listOf(60_000L, UPDATE_CHECK_INTERVAL_MILLIS - 1L)) {
            val last = now - elapsed
            var stored: Long? = last
            val gate = UpdateCheckGate(
                now = { now },
                lastCheck = { stored },
                recordCheck = { stored = it },
            )

            assertFalse("elapsed=$elapsed", gate.claimAutomaticCheck())
            assertEquals("elapsed=$elapsed", last, stored)
        }
    }

    @Test fun automaticCheckIsDueAtOrAfterFifteenMinutes() {
        val now = 1_700_000_000_000L
        for (elapsed in listOf(UPDATE_CHECK_INTERVAL_MILLIS, UPDATE_CHECK_INTERVAL_MILLIS + 1L)) {
            var stored: Long? = now - elapsed
            val gate = UpdateCheckGate(
                now = { now },
                lastCheck = { stored },
                recordCheck = { stored = it },
            )

            assertTrue("elapsed=$elapsed", gate.claimAutomaticCheck())
            assertEquals("elapsed=$elapsed", now, stored)
        }
    }

    @Test fun automaticCheckTreatsZeroNegativeOrFutureRecordsAsDue() {
        val now = 1_700_000_000_000L
        for (last in listOf(0L, -1L, now + 1L)) {
            var stored: Long? = last
            val gate = UpdateCheckGate(
                now = { now },
                lastCheck = { stored },
                recordCheck = { stored = it },
            )

            assertTrue("last=$last", gate.claimAutomaticCheck())
            assertEquals("last=$last", now, stored)
        }
    }

    @Test fun aFailedOrCancelledRequestAfterTheAttemptKeepsTheRecord() {
        val now = 1_700_000_000_000L
        for (failure in listOf(IOException("GitHub answered 403"), CancellationException("cancelled"))) {
            var stored: Long? = null
            val gate = UpdateCheckGate(
                now = { now },
                lastCheck = { stored },
                recordCheck = { stored = it },
            )

            assertTrue(gate.claimAutomaticCheck())
            val result = runCatching { throw failure }
            assertTrue(result.isFailure)
            assertEquals(now, stored)
            assertFalse(gate.claimAutomaticCheck())
        }
    }

    @Test fun manualCheckAlwaysRecordsAndThrottlesTheNextAutomaticCheck() {
        val now = 1_700_000_000_000L
        for (initial in listOf<Long?>(null, now - 60_000L)) {
            var stored: Long? = initial
            val manual = UpdateCheckGate(
                now = { now },
                lastCheck = { throw AssertionError("manual check must not consult the gate") },
                recordCheck = { stored = it },
            )
            manual.recordManualCheck()
            assertEquals(now, stored)

            val automatic = UpdateCheckGate(
                now = { now + 60_000L },
                lastCheck = { stored },
                recordCheck = { stored = it },
            )
            assertFalse(automatic.claimAutomaticCheck())
            assertEquals(now, stored)
        }
    }

    @Test fun theUpdateCheckDueRuleCoversTheIntervalBoundaries() {
        assertEquals(15 * 60 * 1000L, UPDATE_CHECK_INTERVAL_MILLIS)
        val now = 1_700_000_000_000L
        assertTrue(isUpdateCheckDue(now, null))
        assertTrue(isUpdateCheckDue(now, 0L))
        assertTrue(isUpdateCheckDue(now, -5L))
        assertTrue(isUpdateCheckDue(now, now + 1L))
        assertFalse(isUpdateCheckDue(now, now))
        assertFalse(isUpdateCheckDue(now, now - 1L))
        assertFalse(isUpdateCheckDue(now, now - UPDATE_CHECK_INTERVAL_MILLIS + 1L))
        assertTrue(isUpdateCheckDue(now, now - UPDATE_CHECK_INTERVAL_MILLIS))
        assertTrue(isUpdateCheckDue(now, now - UPDATE_CHECK_INTERVAL_MILLIS - 1L))
    }
}

private const val API_RELEASE_URL = "https://api.github.com/repos/primigenum/opencode-android/releases/latest"
private const val WEB_RELEASE_URL = "https://github.com/primigenum/opencode-android/releases/latest"
private const val ABSOLUTE_TAG_LOCATION = "https://github.com/primigenum/opencode-android/releases/tag/v0.3.18"

private fun expectedFallbackRelease() = AppUpdateRelease(
    tag = "v0.3.18",
    version = "0.3.18",
    versionCode = 103_018L,
    notes = "",
    downloadUrl = "https://github.com/primigenum/opencode-android/releases/download/v0.3.18/opencode-android.apk",
)

private fun routingClient(handler: (Request) -> Response): OkHttpClient =
    OkHttpClient.Builder().addInterceptor(Interceptor { chain -> handler(chain.request()) }).build()

private fun jsonResponse(request: Request, status: Int, body: String): Response =
    Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(status)
        .message("")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()

private fun statusResponse(request: Request, status: Int): Response =
    Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(status)
        .message("")
        .body("".toResponseBody(null))
        .build()

private fun redirectResponse(request: Request, location: String?): Response {
    val builder = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(302)
        .message("Found")
        .body("".toResponseBody(null))
    if (location != null) builder.header("Location", location)
    return builder.build()
}

private inline fun <reified E : Throwable> failureOf(block: () -> Unit): E {
    try {
        block()
    } catch (error: Throwable) {
        if (error is E) return error
        throw AssertionError("Expected ${E::class.java.simpleName} but got $error", error)
    }
    throw AssertionError("Expected ${E::class.java.simpleName} but nothing was thrown")
}
