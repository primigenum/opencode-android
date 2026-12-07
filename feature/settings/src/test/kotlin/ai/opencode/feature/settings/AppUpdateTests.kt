package ai.opencode.feature.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The tag is the updater's whole contract: SemVer `vX.Y.Z` → versionCode `100000 + X*1000000 + Y*1000 + Z`. */
class AppUpdateTests {
    @Test fun releaseTagNamesTheVersionCode() {
        assertEquals(100_000L, expectedVersionCode("v0.2.0"))
        assertEquals(100_007L, expectedVersionCode("v0.2.7"))
        assertEquals(100_017L, expectedVersionCode("v0.2.17"))
        assertEquals(100_042L, expectedVersionCode("0.2.42"))
        assertEquals(103_000L, expectedVersionCode("v0.3.0"))
        assertEquals(103_005L, expectedVersionCode("v0.3.5"))
        assertEquals(1_102_003L, expectedVersionCode("v1.2.3"))
    }

    @Test fun tagsThisUpdaterCannotCompareAreIgnored() {
        assertNull(expectedVersionCode("v0.2"))
        assertNull(expectedVersionCode("v0.2.7-beta"))
        assertNull(expectedVersionCode("play-1234567"))
        assertNull(expectedVersionCode("nightly"))
        assertNull(expectedVersionCode(""))
        assertNull(expectedVersionCode("v0.3.0-beta"))
        assertNull(expectedVersionCode("v0.1000.0"))
        assertNull(expectedVersionCode("v0.3.1000"))
        assertNull(expectedVersionCode("v0.2.1234"))
    }

    @Test fun tagsThatDoNotFitThePatternAreIgnored() {
        assertNull(expectedVersionCode("v0.2.99999999999999999999"))
        assertNull(expectedVersionCode("v0.2.-1"))
        assertNull(expectedVersionCode("v0.2.7.1"))
        assertNull(expectedVersionCode("V0.2.7"))
        assertNull(expectedVersionCode("v0.2.7 "))
    }

    @Test fun onlyNewerReleasesAreOffered() {
        val release = AppUpdateRelease("v0.2.7", "0.2.7", 100_007L, "", "https://example.invalid/app.apk")
        assertEquals(true, release.isNewerThan(100_006L))
        assertEquals(false, release.isNewerThan(100_007L))
        assertEquals(false, release.isNewerThan(100_008L))
        assertEquals(false, release.isNewerThan(Long.MAX_VALUE))
        val semver = AppUpdateRelease("v0.3.0", "0.3.0", 103_000L, "", "https://example.invalid/app.apk")
        assertEquals(true, semver.isNewerThan(100_024L))
    }

    @Test fun aZeroInstalledCodeStillGetsTheRelease() {
        val release = AppUpdateRelease("v0.2.7", "0.2.7", 100_007L, "", "https://example.invalid/app.apk")
        assertEquals(true, release.isNewerThan(0L))
    }
}
