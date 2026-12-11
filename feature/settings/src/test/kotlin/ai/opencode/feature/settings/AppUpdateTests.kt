package ai.opencode.feature.settings

import android.content.pm.PackageInstaller
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
