package ai.opencode.feature.settings

import ai.opencode.core.testing.TestIsolationRule
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The `app_update` preferences adapter persists the last update-check attempt. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppUpdateCheckStoreTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test fun theLastCheckPersistsAcrossStoreInstances() {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("app_update", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        assertNull(UpdateCheckStore(context).lastCheckAtMillis())

        UpdateCheckStore(context).recordCheckAtMillis(1_700_000_000_000L)

        assertEquals(1_700_000_000_000L, UpdateCheckStore(context).lastCheckAtMillis())
        assertTrue(preferences.contains("last_check_at_millis"))
        assertEquals(1_700_000_000_000L, preferences.getLong("last_check_at_millis", 0L))
    }

    @Test fun zeroAndNegativeStoredValuesAreReadBackForTheGateToTreatThemAsDue() {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("app_update", Context.MODE_PRIVATE)
        preferences.edit().putLong("last_check_at_millis", 0L).commit()
        assertEquals(0L, UpdateCheckStore(context).lastCheckAtMillis())
        preferences.edit().putLong("last_check_at_millis", -7L).commit()
        assertEquals(-7L, UpdateCheckStore(context).lastCheckAtMillis())
    }
}
