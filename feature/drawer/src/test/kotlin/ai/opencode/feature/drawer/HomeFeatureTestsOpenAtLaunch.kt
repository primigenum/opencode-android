package ai.opencode.feature.drawer

import ai.opencode.core.dependencies.DateClient
import ai.opencode.core.dependencies.withDependencies
import ai.opencode.core.sharing.OpenAtLaunch
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.drawer.HomeFeatureTestSupport.Harness
import ai.opencode.feature.drawer.HomeFeatureTestSupport.homeTest
import ai.opencode.feature.drawer.HomeFeatureTestSupport.snapshot
import ai.opencode.feature.session.isDraft
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Instant

/**
 * Open at Launch (Settings › Sessions, and the session menu's toggle): per server, what a launch or a
 * long absence opens. New Session, Last Session (the default), or one chosen session; anything
 * opened on the way in wins.
 */
class HomeFeatureTestsOpenAtLaunch {
    @get:Rule val isolation = TestIsolationRule()

    private val leftAt: Instant = Instant.ofEpochSecond(80_000)
    private val longAbsence = HomeFeature.newSessionAfterAway
    private val server = OpenCodeServer(url = "https://launch.example", username = "", password = "")
    private val openSession = session("ses_open", "Open")
    private val homeSession = session("ses_home", "Home")
    private val otherSession = session("ses_other", "Other")
    private val sessions = listOf(openSession, homeSession, otherSession)

    private fun session(id: String, title: String) =
        OpenCodeSession(id = id, serverTitle = title, projectID = "p", directory = "/p", updatedAt = Instant.now())

    private fun setChoice(h: Harness, choice: OpenAtLaunch?, on: OpenCodeServer = server) {
        val choices = h.shared(SharedKeys.openAtLaunchChoices)
        h.setShared(SharedKeys.openAtLaunchChoices, if (choice == null) choices - on.persistenceID else choices + (on.persistenceID to choice))
    }

    /** On `ses_open`. */
    private fun launchHome(h: Harness, on: OpenCodeServer = server, listed: List<OpenCodeSession> = sessions): HomeFeature.State {
        h.setShared(SharedKeys.lastViewedSessionIDs, mapOf(on.persistenceID to openSession.id))
        return h.state { HomeFeature.State(on, snapshot(listed)) }
    }

    /** Leaves and comes back [away] later. */
    private fun leaveAndReturn(h: Harness, state: HomeFeature.State, away: java.time.Duration): HomeFeature.State =
        h.state { state.appLeft(leftAt).returnedToApp(leftAt + away) }

    /** A cold launch [away] after leaving, Last Viewed naming `ses_open` unless [remembered] is false. */
    private fun coldLaunch(h: Harness, away: java.time.Duration, remembered: Boolean = true): HomeFeature.State {
        h.setShared(SharedKeys.lastViewedSessionIDs, if (remembered) mapOf(server.persistenceID to openSession.id) else emptyMap())
        h.setShared(SharedKeys.appLeftAt, leftAt)
        return h.state {
            withDependencies({ this[AppAwayDate] = DateClient.constant(leftAt + away) }) { HomeFeature.State(server, snapshot(sessions)) }
        }
    }

    @Test
    fun openAtLaunchDefaultsToLastSession() = homeTest { h ->
        val state = launchHome(h)
        assertEquals(OpenAtLaunch.LastSession, state.openAtLaunch)
        val returned = leaveAndReturn(h, state, longAbsence.multipliedBy(2))
        assertEquals(openSession, returned.sessionDetail?.session)
    }

    @Test
    fun coldLaunchUnderNewSession() = homeTest { h ->
        setChoice(h, OpenAtLaunch.NewSession)
        assertTrue(coldLaunch(h, longAbsence).sessionDetail?.isDraft == true)
        assertEquals(openSession, coldLaunch(h, longAbsence.minusSeconds(1)).sessionDetail?.session)
    }

    @Test
    fun coldLaunchUnderLastSession() = homeTest { h ->
        setChoice(h, OpenAtLaunch.LastSession)
        assertEquals(openSession, coldLaunch(h, longAbsence.multipliedBy(2)).sessionDetail?.session)
        assertTrue(coldLaunch(h, longAbsence, remembered = false).sessionDetail?.isDraft == true)
    }

    @Test
    fun coldLaunchUnderAChosenSession() = homeTest { h ->
        setChoice(h, OpenAtLaunch.Session(homeSession.id, unchecked = OpenAtLaunch.Base.LastSession))
        val away = coldLaunch(h, longAbsence)
        assertEquals(homeSession, away.sessionDetail?.session)
        assertEquals("it becomes Last Viewed", homeSession.id, away.lastViewedSessionIDs[server.persistenceID])
        assertEquals(openSession, coldLaunch(h, longAbsence.minusSeconds(1)).sessionDetail?.session)
        assertEquals(homeSession, coldLaunch(h, longAbsence.minusSeconds(1), remembered = false).sessionDetail?.session)
    }

    @Test
    fun aLongAbsenceUnderNewSessionOpensANewSession() = homeTest { h ->
        setChoice(h, OpenAtLaunch.NewSession)
        val returned = leaveAndReturn(h, launchHome(h), longAbsence)
        assertTrue(returned.sessionDetail?.isDraft == true)
    }

    @Test
    fun aLongAbsenceOpensTheChosenSession() = homeTest { h ->
        setChoice(h, OpenAtLaunch.Session(homeSession.id, unchecked = OpenAtLaunch.Base.NewSession))
        val returned = leaveAndReturn(h, launchHome(h), longAbsence)
        assertEquals(homeSession, returned.sessionDetail?.session)
        assertEquals(homeSession.id, returned.lastViewedSessionIDs[server.persistenceID])

        // From a new session too, unless it has words in it.
        val draft = h.state { launchHome(h).openingDraft() }
        assertEquals(homeSession, leaveAndReturn(h, draft, longAbsence).sessionDetail?.session)
        val typed = draft.copy(sessionDetail = draft.sessionDetail?.copy(draft = "half a thought"))
        assertTrue(leaveAndReturn(h, typed, longAbsence).sessionDetail?.isDraft == true)
    }

    @Test
    fun aShortAbsenceKeepsTheSessionUnderEveryChoice() = homeTest { h ->
        val choices = listOf(OpenAtLaunch.NewSession, OpenAtLaunch.LastSession, OpenAtLaunch.Session(homeSession.id, OpenAtLaunch.Base.LastSession))
        for (choice in choices) {
            setChoice(h, choice)
            assertEquals(openSession, leaveAndReturn(h, launchHome(h), longAbsence.minusSeconds(1)).sessionDetail?.session)
        }
    }

    @Test
    fun theMenuToggleReturnsToTheChoiceItReplaced() = homeTest { h ->
        for (base in OpenAtLaunch.Base.entries) {
            setChoice(h, base.choice)
            var state = h.state { launchHome(h).togglingOpenAtLaunch(homeSession.id) }
            assertEquals(OpenAtLaunch.Session(homeSession.id, unchecked = base), state.openAtLaunch)
            state = h.state { state.togglingOpenAtLaunch(otherSession.id) }
            assertEquals("choosing another moves it", OpenAtLaunch.Session(otherSession.id, unchecked = base), state.openAtLaunch)
            state = h.state { state.togglingOpenAtLaunch(otherSession.id) }
            assertEquals(base.choice, state.openAtLaunch)
            assertEquals(base.choice, h.shared(SharedKeys.openAtLaunchChoices)[server.persistenceID])
        }
    }

    @Test
    fun theSessionMenuChoosesTheSession() = homeTest { h ->
        val state = launchHome(h)
        val next = h.state { HomeFeature().reduce(state, HomeFeature.Action.ToggleOpenAtLaunch(homeSession.id)).state }
        assertTrue(next.isOpenAtLaunch(homeSession.id))
        assertTrue(next.sessionListContext(homeSession).isOpenAtLaunch)
        val unlisted = h.state { HomeFeature().reduce(next, HomeFeature.Action.ToggleOpenAtLaunch("ses_gone")).state }
        assertEquals(next.openAtLaunch, unlisted.openAtLaunch)
    }

    @Test
    fun aDeepLinkStillWinsOverTheChosenSession() = homeTest { h ->
        setChoice(h, OpenAtLaunch.Session(homeSession.id, unchecked = OpenAtLaunch.Base.LastSession))
        val state = launchHome(h)
        val tapped = h.state { HomeFeature().reduce(state.appLeft(leftAt), HomeFeature.Action.SessionTapped(otherSession.id)).state }
        val returned = h.state { tapped.returnedToApp(leftAt + longAbsence.multipliedBy(2)) }
        assertEquals(tapped.sessionDetail, returned.sessionDetail)
        assertEquals(tapped.selectedTranscriptFetch, returned.selectedTranscriptFetch)
        assertTrue(returned.sessionDetail?.session != homeSession)
    }

    @Test
    fun aDeletedChosenSessionFallsBackAndClears() = homeTest { h ->
        setChoice(h, OpenAtLaunch.Session("ses_gone", unchecked = OpenAtLaunch.Base.NewSession))
        val returned = leaveAndReturn(h, launchHome(h), longAbsence)
        assertTrue(returned.sessionDetail?.isDraft == true)
        assertEquals(OpenAtLaunch.NewSession, h.shared(SharedKeys.openAtLaunchChoices)[server.persistenceID])
    }

    @Test
    fun anArchivedChosenSessionClearsButAnUnloadedListKeepsIt() = homeTest { h ->
        val chosen = OpenAtLaunch.Session(homeSession.id, unchecked = OpenAtLaunch.Base.LastSession)
        setChoice(h, chosen)
        val unloaded = h.state { launchHome(h).copy(sessions = listOf(openSession), snapshotLoaded = false) }
        assertEquals(chosen, leaveAndReturn(h, unloaded, longAbsence).openAtLaunch)

        val archived = launchHome(h, listed = listOf(openSession, homeSession.copy(archivedMilliseconds = 1), otherSession))
        val returned = leaveAndReturn(h, archived, longAbsence)
        assertEquals(openSession, returned.sessionDetail?.session)
        assertEquals(OpenAtLaunch.LastSession, returned.openAtLaunch)
    }

    @Test
    fun deletingTheChosenSessionReturnsToTheChoiceItReplaced() = homeTest { h ->
        setChoice(h, OpenAtLaunch.Session(homeSession.id, unchecked = OpenAtLaunch.Base.NewSession))
        val state = h.state { launchHome(h).purgingSession(homeSession.id) }
        assertEquals(OpenAtLaunch.NewSession, state.openAtLaunch)
        assertEquals(OpenAtLaunch.NewSession, h.shared(SharedKeys.openAtLaunchChoices)[server.persistenceID])
    }

    @Test
    fun openAtLaunchIsPerServer() = homeTest { h ->
        val other = OpenCodeServer(url = "https://other.example", username = "", password = "")
        setChoice(h, OpenAtLaunch.NewSession, on = other)
        val state = h.state { launchHome(h).togglingOpenAtLaunch(homeSession.id) }
        assertEquals(OpenAtLaunch.Session(homeSession.id, OpenAtLaunch.Base.LastSession), state.openAtLaunch)
        val elsewhere = launchHome(h, on = other)
        assertEquals(OpenAtLaunch.NewSession, elsewhere.openAtLaunch)
        assertTrue(leaveAndReturn(h, elsewhere, longAbsence).sessionDetail?.isDraft == true)
    }
}
