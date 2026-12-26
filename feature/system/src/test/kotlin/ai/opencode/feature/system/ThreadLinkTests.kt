package ai.opencode.feature.system

import ai.opencode.core.testing.TestIsolationRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

/** T3's thread deep link: `opencode://threads/<sessionID>`, strictly validated. */
class ThreadLinkTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test fun acceptsT3ThreadLinksInBothForms() {
        assertEquals("ses_abc", ThreadLink.sessionID("opencode://threads/ses_abc"))
        assertEquals("ses_abc", ThreadLink.sessionID("opencode:/threads/ses_abc"))
        assertEquals("ses_abc", ThreadLink.sessionID("opencode:///threads/ses_abc"))
        assertEquals("ses_abc", ThreadLink.sessionID("opencode://THREADS/ses_abc"))
        assertEquals(
            SystemAction(destination = SystemAction.Destination.Session("ses_abc")),
            SystemAction.fromUrl("opencode://threads/ses_abc"),
        )
    }

    @Test fun rejectsQueriesFragmentsOtherSchemesAndHosts() {
        assertNull(ThreadLink.sessionID("https://threads/ses_abc"))
        assertNull(SystemAction.fromUrl("https://threads/ses_abc"))
        for (url in listOf(
            "opencode://threads/ses_abc?server=x",
            "opencode://threads/ses_abc?",
            "opencode://threads/ses_abc#top",
            "opencode://threads/ses_abc#",
            "opencode://user@threads/ses_abc",
            "opencode://threads:80/ses_abc",
            "opencode://threads.evil/ses_abc",
            "opencode://evil/threads/ses_abc",
            "opencode://%74hreads/ses_abc",
            "opencode:///threads/ses_abc?x=1",
        )) assertNull(url, ThreadLink.sessionID(url))
    }

    @Test fun rejectsIdsThatAreNotSessions() {
        for (url in listOf(
            "opencode://threads",
            "opencode://threads/",
            "opencode://threads/abc",
            "opencode://threads/ses",
            "opencode://threads/ses_a-b",
            "opencode://threads/ses_a/",
            "opencode://threads/ses_a/extra",
            "opencode://threads/../etc",
            "opencode://threads/ses_a%2Fb",
            "opencode://threads/ses_a%5F",
            "opencode://threads/ses a",
            "opencode://threads/ses_a\t",
            "opencode:/threads/..",
            "opencode:/threads/",
            "opencode:threads/ses_abc",
            "opencode://threads//ses_abc",
            "opencode://threads/ses_a" + "a".repeat(200),
        )) assertNull(url, ThreadLink.sessionID(url))
    }

    @Test fun olderLinksStillRoute() {
        assertEquals(SystemAction(destination = SystemAction.Destination.LastViewed), SystemAction.fromUrl("opencode://last-session"))
        assertEquals(SystemAction(destination = SystemAction.Destination.Draft(null)), SystemAction.fromUrl("opencode://new-session"))
    }
}
