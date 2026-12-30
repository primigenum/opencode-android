package ai.opencode.feature.settings.whatsnew.entries

import ai.opencode.core.strings.localized
import ai.opencode.feature.settings.R
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.Companion.smaller
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.Destination
import ai.opencode.feature.settings.whatsnew.WhatsNewEntry.SettingsDestination
import ai.opencode.feature.settings.whatsnew.WhatsNewShipped

internal val WhatsNewShipped.openAtLaunch: WhatsNewEntry
    get() = smaller(
        id = "open-at-launch",
        day = "2026-12-16",
        title = localized(R.string.settings_sessions_open_at_launch),
        symbol = "arrow.up.forward.app",
        summary = localized(R.string.settings_whatsnew_entry_open_at_launch_summary),
        tryIt = Destination.Open(SettingsDestination.Sessions),
    )
