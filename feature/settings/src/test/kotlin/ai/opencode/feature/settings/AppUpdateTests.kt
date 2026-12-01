package ai.opencode.feature.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The tag is the updater's whole contract: `v0.2.N` → versionCode `100000 + N`. */
class AppUpdateTests {
    @Test fun releaseTagNamesTheVersionCode() {
        assertEquals(100_000L, expectedVersionCode("v0.2.0"))
        assertEquals(100_007L, expectedVersionCode("v0.2.7"))
        assertEquals(101_234L, expectedVersionCode("v0.2.1234"))
        assertEquals(100_042L, expectedVersionCode("0.2.42"))
    }

    @Test fun tagsThisUpdaterCannotCompareAreIgnored() {
        assertNull(expectedVersionCode("v0.3.0"))
        assertNull(expectedVersionCode("v0.2"))
        assertNull(expectedVersionCode("v0.2.7-beta"))
        assertNull(expectedVersionCode("play-1234567"))
        assertNull(expectedVersionCode("nightly"))
        assertNull(expectedVersionCode(""))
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
    }

    @Test fun aZeroInstalledCodeStillGetsTheRelease() {
        val release = AppUpdateRelease("v0.2.7", "0.2.7", 100_007L, "", "https://example.invalid/app.apk")
        assertEquals(true, release.isNewerThan(0L))
    }
}
