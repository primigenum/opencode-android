package ai.opencode.feature.transcript.links

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.media.GitHubChecks
import ai.opencode.feature.media.GitHubLink
import ai.opencode.feature.media.GitHubPreview
import ai.opencode.feature.media.LinkPreview
import ai.opencode.feature.media.LinkPreviewMetadata
import ai.opencode.feature.media.LinkPreviewResult
import ai.opencode.feature.media.LinkPreviewTarget
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** A pull request's card reads its state and check runs, and nothing more. */
class GitHubChecksSummaryTests {
    @get:Rule val isolation = TestIsolationRule()

    private val palette = LinkPreviewPalette(
        primary = Color.Black,
        secondary = Color(0xFF808080),
        tertiary = Color(0xFF404040),
        green = Color(0xFF00AA00),
        purple = Color(0xFFAA00AA),
        red = Color(0xFFAA0000),
    )

    private fun preview(
        checks: GitHubChecks? = null,
        additions: Int? = 10,
        deletions: Int? = 2,
        kind: GitHubLink.Kind = GitHubLink.Kind.PullRequest,
    ): LinkPreview {
        val path = if (kind == GitHubLink.Kind.PullRequest) "pull" else "issues"
        val target = requireNotNull(LinkPreviewTarget.of("https://github.com/acme/widget/$path/42"))
        return LinkPreview.of(
            target,
            LinkPreviewResult.Loaded(
                LinkPreviewMetadata(
                    kind = LinkPreviewMetadata.Kind.Github,
                    title = "Retry with jitter",
                    site = "GitHub",
                    github = GitHubPreview(
                        repository = "acme/widget", kind = kind, reference = "42",
                        state = GitHubPreview.State.Open, additions = additions, deletions = deletions,
                        checks = checks,
                    ),
                ),
            ),
        )
    }

    private fun facts(preview: LinkPreview): AnnotatedString? = LinkPreviewSummary(preview, palette).facts

    private fun colorOf(facts: AnnotatedString, text: String): Color? =
        facts.spanStyles.firstOrNull { span ->
            span.item.color != Color.Unspecified && text in facts.text.substring(span.start, span.end)
        }?.item?.color

    @Test
    fun factsShowTheStateThenTheChecksThenTheDiff() {
        val facts = facts(preview(GitHubChecks(GitHubChecks.State.Passing)))!!
        assertEquals("Open · Checks passed · +10 −2", facts.text)
        assertEquals(palette.green, colorOf(facts, "Checks passed"))
    }

    @Test
    fun everyChecksStateHasItsTone() {
        val failing = facts(preview(GitHubChecks(GitHubChecks.State.Failing)))!!
        assertEquals("Open · Checks failed · +10 −2", failing.text)
        assertEquals(palette.red, colorOf(failing, "Checks failed"))
        for (state in listOf(GitHubChecks.State.Pending, GitHubChecks.State.Unknown, GitHubChecks.State.None)) {
            val facts = facts(preview(GitHubChecks(state)))!!
            val checksText = facts.text.substringAfter("Open · ").substringBefore(" · +")
            assertEquals(palette.secondary, colorOf(facts, checksText))
        }
    }

    @Test
    fun withoutChecksOrOnIssuesTheFactsStayAsBefore() {
        assertEquals("Open · +10 −2", facts(preview(null))!!.text)
        // An issue's facts never read checks even if some arrived in its metadata.
        val issue = preview(GitHubChecks(GitHubChecks.State.Passing), additions = null, deletions = null, kind = GitHubLink.Kind.Issue)
        assertEquals("Open", facts(issue)!!.text)
    }

    @Test
    fun theCompactRowKeepsItsStateTrailing() {
        val preview = preview(GitHubChecks(GitHubChecks.State.Passing))
        val summary = LinkPreviewSummary(preview, palette)
        assertEquals("Open", LinkPreviewEntry.trailing(preview, summary, palette)?.text)
    }

    @Test
    fun checksColorsMapToThePalette() {
        assertEquals(palette.green, LinkPreviewSummary.checksColor(GitHubChecks.State.Passing, palette))
        assertEquals(palette.red, LinkPreviewSummary.checksColor(GitHubChecks.State.Failing, palette))
        for (state in listOf(GitHubChecks.State.Pending, GitHubChecks.State.Unknown, GitHubChecks.State.None)) {
            assertEquals(palette.secondary, LinkPreviewSummary.checksColor(state, palette))
        }
    }
}
