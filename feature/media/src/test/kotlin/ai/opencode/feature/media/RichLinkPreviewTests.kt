package ai.opencode.feature.media

import ai.opencode.core.testing.TestIsolationRule
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.nio.file.Files

/** Times are milliseconds. */
class RichLinkPreviewTests {
    @get:Rule val isolation = TestIsolationRule()

    private fun source(text: String): RichLinkSource? = RichLinkSource.of(text)

    @Test
    fun firstPartyRequestsCarryOnlyParsedIdentifiers() {
        val pr = source("https://github.com/acme/widget/pull/42?search=private-text#discussion")!!
        assertEquals("https://api.github.com/repos/acme/widget/pulls/42", pr.request.url.toString())
        // The preview transport has no cookie jar.
        assertNull(pr.request.header("Cookie"))
        assertNull(pr.request.header("Authorization"))
        val video = source("https://www.youtube.com/watch?v=aBcD3fGh1jK&t=44&extra=private")!!
        assertEquals("https://www.youtube.com/watch?v=aBcD3fGh1jK", video.request.url.queryParameter("url"))
        assertEquals("https://i.ytimg.com/vi/aBcD3fGh1jK/hqdefault.jpg", video.imageURL)
        assertEquals(video, source("https://youtu.be/aBcD3fGh1jK"))
        assertEquals(video, source("https://youtube.com/shorts/aBcD3fGh1jK"))
    }

    @Test
    fun unsupportedShapesNeverBecomeRequests() {
        for (text in listOf(
            "https://github.com.evil.com/a/b/pull/1", "https://github.com/acme/widget/pull/1/extra",
            "https://github.com/acme/widget/pull/-2", "https://github.com/acme/widget/pull/0",
            "https://github.com/acme/widget/pull/%31", "https://github.com/a%2Fb/widget",
            "https://github.com/acme/widget/commit/not-a-sha", "https://github.com/acme/widget/blob/main/a.swift",
            "https://github.com/orgs/anomalyco", "https://github.com/topics/swift", "https://github.com/settings/tokens",
            "https://github.com/acme/widget?token=secret", "https://github.com:8443/acme/widget",
            "https://youtu.be/not-an-id", "https://youtube.com/watch?v=aBcD3fGh1jK&v=other",
            "https://youtube.com.evil.com/watch?v=aBcD3fGh1jK", "https://example.com/image.jpg",
        )) {
            assertNull(text, source(text))
        }
    }

    @Test
    fun githubUsesActualStateAndDiffRatherThanInferringFromURL() {
        val pr = source("https://github.com/acme/widget/pull/42")!!
        val metadata = pr.metadata(
            """{"title":"Retry with jitter","state":"closed","merged":true,"draft":false,"user":{"login":"alex","id":12},"additions":84,"deletions":12,"head":{"ref":"retry"},"base":{"ref":"main"},"labels":[{"name":"networking"}]}""".toByteArray(),
        )!!
        assertEquals(GitHubPreview.State.Merged, metadata.github?.state)
        assertTrue(metadata.github?.additions == 84 && metadata.github?.deletions == 12)
        assertEquals("acme/widget #42", metadata.github?.caption)
        assertEquals("alex", metadata.github?.author)
        assertEquals(listOf("networking"), metadata.github?.labels)
        val issue = source("https://github.com/acme/widget/issues/5")!!
        assertEquals(
            GitHubPreview.State.NotPlanned,
            issue.metadata("""{"title":"Old report","state":"closed","state_reason":"not_planned"}""".toByteArray())?.github?.state,
        )
        assertNull(pr.metadata("""{"message":"Not Found"}""".toByteArray()))
    }

    @Test
    fun aPullRequestKeepsTheHeadCommitItsChecksAreAskedFor() {
        val pr = source("https://github.com/acme/widget/pull/42")!!
        val sha = "0123456789abcdef0123456789abcdef01234567"
        val metadata = pr.metadata("""{"title":"Retry with jitter","state":"open","head":{"sha":"$sha"}}""".toByteArray())!!
        assertEquals(sha, metadata.github?.headSha)
        assertNull("Checks arrive in a later request", metadata.github?.checks)
        for (bad in listOf("", "abc", sha + "0", "z".repeat(40), "0123456789abcdef0123456789abcdef0123456g")) {
            val invalid = pr.metadata("""{"title":"Retry","state":"open","head":{"sha":"$bad"}}""".toByteArray())!!
            assertNull(bad, invalid.github?.headSha)
        }
        // An issue's answer never carries a head commit to check.
        val issue = source("https://github.com/acme/widget/issues/5")!!
        assertNull(issue.metadata("""{"title":"Old report","state":"open","head":{"sha":"$sha"}}""".toByteArray())?.github?.headSha)
    }

    @Test
    fun checksRequestCarriesOnlyTheRepositoryAndHeadCommit() {
        val link = GitHubLink.of("https://github.com/acme/widget/pull/42")!!
        val request = link.checksRequest("0123456789abcdef0123456789abcdef01234567")
        assertEquals(
            "https://api.github.com/repos/acme/widget/commits/0123456789abcdef0123456789abcdef01234567/check-runs?per_page=100",
            request.url.toString(),
        )
        assertEquals("application/json", request.header("Accept"))
        assertEquals("OpenCode-Android-LinkPreview", request.header("User-Agent"))
        assertNull(request.header("Authorization"))
        assertNull(request.header("Cookie"))
    }

    @Test
    fun checkRunsAggregateIntoOneState() {
        fun checks(json: String): GitHubChecks? = GitHubChecks.parse(json.toByteArray())
        assertEquals(GitHubChecks(GitHubChecks.State.None), checks("""{"total_count":0,"check_runs":[]}"""))
        val passing = checks(
            """{"total_count":3,"check_runs":[{"status":"completed","conclusion":"success"},{"status":"completed","conclusion":"neutral"},{"status":"completed","conclusion":"skipped"}]}""",
        )!!
        assertEquals(GitHubChecks.State.Passing, passing.state)
        assertTrue("${passing.total} ${passing.passed}", passing.total == 3 && passing.passed == 3 && passing.failed == 0 && passing.pending == 0 && passing.unknown == 0)
        val pending = checks(
            """{"total_count":2,"check_runs":[{"status":"in_progress","conclusion":null},{"status":"queued","conclusion":null}]}""",
        )!!
        assertEquals(GitHubChecks.State.Pending, pending.state)
        assertEquals(2, pending.pending)
        // A failure outweighs a run still going.
        for (conclusion in listOf("failure", "timed_out", "action_required", "startup_failure")) {
            val failing = checks(
                """{"total_count":2,"check_runs":[{"status":"completed","conclusion":"$conclusion"},{"status":"in_progress","conclusion":null}]}""",
            )!!
            assertEquals(conclusion, GitHubChecks.State.Failing, failing.state)
            assertTrue("$conclusion ${failing.failed} ${failing.pending}", failing.failed == 1 && failing.pending == 1)
        }
        // An unrecognised completed conclusion is unknown, never passed.
        val cancelled = checks("""{"total_count":1,"check_runs":[{"status":"completed","conclusion":"cancelled"}]}""")!!
        assertEquals(GitHubChecks.State.Unknown, cancelled.state)
        assertEquals(1, cancelled.unknown)
        // A truncated answer cannot claim everything passed.
        val truncated = checks("""{"total_count":150,"check_runs":[{"status":"completed","conclusion":"success"}]}""")!!
        assertEquals(GitHubChecks.State.Unknown, truncated.state)
        assertTrue("${truncated.total} ${truncated.passed} ${truncated.unknown}", truncated.total == 150 && truncated.passed == 1 && truncated.unknown == 149)
        val truncatedButFailing = checks("""{"total_count":150,"check_runs":[{"status":"completed","conclusion":"failure"}]}""")!!
        assertEquals(GitHubChecks.State.Failing, truncatedButFailing.state)
        // Shapes that are not a check-runs answer are rejected, never a pass.
        assertNull(checks("""{"message":"Not Found"}"""))
        assertNull(checks("""{"total_count":1}"""))
        assertNull(checks("not json"))
    }

    @Test
    fun aPullRequestLoadsItsHeadCheckRunsInOneFollowUpRequest() = runTest {
        val sha = "0123456789abcdef0123456789abcdef01234567"
        val requests = Locked(listOf<Request>())
        val loader = LinkPreviewLoader(
            fetch = { request ->
                requests.update { it + request }
                when {
                    request.url.encodedPath.endsWith("/pulls/42") -> LinkPreviewResponse(
                        """{"title":"Retry with jitter","state":"open","head":{"sha":"$sha"},"additions":10,"deletions":2}""".toByteArray(),
                        200,
                    )
                    request.url.encodedPath.endsWith("/commits/$sha/check-runs") -> LinkPreviewResponse(
                        """{"total_count":2,"check_runs":[{"status":"completed","conclusion":"success"},{"status":"in_progress","conclusion":null}]}""".toByteArray(),
                        200,
                    )
                    else -> LinkPreviewResponse(ByteArray(0), 404)
                }
            },
            directory = null,
        )
        val target = LinkPreviewTarget.of("https://github.com/acme/widget/pull/42")!!
        val metadata = (loader.load(target) as? LinkPreviewResult.Loaded)?.metadata
        val details = metadata?.github
        assertEquals(GitHubPreview.State.Open, details?.state)
        assertEquals(GitHubChecks.State.Pending, details?.checks?.state)
        assertTrue("${details?.checks}", details?.checks?.pending == 1 && details?.checks?.passed == 1)
        assertEquals(2, requests.current.size)
        assertEquals("https://api.github.com/repos/acme/widget/pulls/42", requests.current[0].url.toString())
        assertEquals("https://api.github.com/repos/acme/widget/commits/$sha/check-runs?per_page=100", requests.current[1].url.toString())
        for (request in requests.current) {
            assertNull(request.header("Authorization"))
            assertNull(request.header("Cookie"))
        }
        // Checks travel in the same cached record: no further requests.
        assertEquals(metadata, loader.stale(target))
        loader.load(target)
        assertEquals(2, requests.current.size)
    }

    @Test
    fun failedCheckRunsKeepThePullRequestWithoutChecks() = runTest {
        val sha = "0123456789abcdef0123456789abcdef01234567"
        for (failure in listOf(403, 404, 500)) {
            val requests = Locked(0)
            val loader = LinkPreviewLoader(
                fetch = { request ->
                    requests.update { it + 1 }
                    when {
                        request.url.encodedPath.endsWith("/pulls/42") -> LinkPreviewResponse(
                            """{"title":"Retry with jitter","state":"open","head":{"sha":"$sha"}}""".toByteArray(), 200,
                        )
                        else -> LinkPreviewResponse(ByteArray(0), failure)
                    }
                },
                directory = null,
            )
            val result = loader.load(LinkPreviewTarget.of("https://github.com/acme/widget/pull/42")!!)
            val metadata = (result as? LinkPreviewResult.Loaded)?.metadata
            assertEquals("a $failure on checks is not a deferral", GitHubPreview.State.Open, metadata?.github?.state)
            assertNull(metadata?.github?.checks)
            assertEquals(2, requests.current)
        }
        val offline = LinkPreviewLoader(
            fetch = { request ->
                if (request.url.encodedPath.endsWith("/check-runs")) throw IOException("The Internet connection appears to be offline.")
                LinkPreviewResponse("""{"title":"Retry","state":"open","head":{"sha":"$sha"}}""".toByteArray(), 200)
            },
            directory = null,
        )
        val metadata = (offline.load(LinkPreviewTarget.of("https://github.com/acme/widget/pull/42")!!) as? LinkPreviewResult.Loaded)?.metadata
        assertEquals(GitHubPreview.State.Open, metadata?.github?.state)
        assertNull(metadata?.github?.checks)
    }

    @Test
    fun onlyPullRequestsWithAValidHeadAskForChecks() = runTest {
        val sha = "0123456789abcdef0123456789abcdef01234567"
        for (url in listOf("https://github.com/acme/widget/issues/5", "https://github.com/acme/widget")) {
            val requests = Locked(listOf<Request>())
            val loader = LinkPreviewLoader(
                fetch = { request ->
                    requests.update { it + request }
                    LinkPreviewResponse("""{"title":"Old report","full_name":"acme/widget","state":"open","head":{"sha":"$sha"}}""".toByteArray(), 200)
                },
                directory = null,
            )
            val metadata = (loader.load(LinkPreviewTarget.of(url)!!) as? LinkPreviewResult.Loaded)?.metadata
            assertNull(metadata?.github?.checks)
            assertEquals(url, 1, requests.current.size)
        }
        val requests = Locked(listOf<Request>())
        val loader = LinkPreviewLoader(
            fetch = { request ->
                requests.update { it + request }
                LinkPreviewResponse("""{"title":"Retry","state":"open","head":{"sha":"not-a-sha"}}""".toByteArray(), 200)
            },
            directory = null,
        )
        val metadata = (loader.load(LinkPreviewTarget.of("https://github.com/acme/widget/pull/42")!!) as? LinkPreviewResult.Loaded)?.metadata
        assertNull(metadata?.github?.checks)
        assertEquals(1, requests.current.size)
    }

    @Test
    fun richResponseCannotSupplyAnArbitraryImageFetch() {
        val video = source("https://youtu.be/aBcD3fGh1jK")!!
        val result = video.metadata("""{"title":"A talk","author_name":"Alex","thumbnail_url":"http://127.0.0.1/private"}""".toByteArray())!!
        assertTrue(result.title == "A talk" && result.image == null)
        assertEquals("i.ytimg.com", video.imageURL?.toHttpUrl()?.host)
    }

    @Test
    fun githubCacheExpiresInMinutesAndRateLimitsAreRetryable() = runTest {
        val time = Locked(0L)
        val calls = Locked(0)
        val status = Locked(200)
        val target = LinkPreviewTarget.of("https://github.com/acme/widget")!!
        val loader = LinkPreviewLoader(
            fetch = {
                calls.update { it + 1 }
                LinkPreviewResponse("""{"full_name":"acme/widget","description":"Uploads","stargazers_count":42}""".toByteArray(), status.current)
            },
            directory = null,
            now = { time.current },
        )
        val loaded = loader.load(target)
        val metadata = (loaded as? LinkPreviewResult.Loaded)?.metadata
        assertTrue("Expected metadata", metadata != null)
        loader.load(target)
        assertEquals(1, calls.current)
        time.update { it + 301_000 }
        loader.load(target)
        assertEquals(2, calls.current)
        // When expired and rate-limited (403), the loader reports Deferred for retry backoff while keeping stale metadata.
        time.update { it + 301_000 }
        status.set(403)
        assertNull(loader.cached(target))
        assertEquals(metadata, loader.stale(target))
        assertEquals(LinkPreviewResult.Deferred, loader.load(target))
        assertEquals(metadata, loader.stale(target))
        assertEquals(3, calls.current)
        val limited = LinkPreviewLoader(fetch = { LinkPreviewResponse(ByteArray(0), 403) }, directory = null)
        assertEquals(LinkPreviewResult.Deferred, limited.load(target))
        assertNull(limited.cached(target))
        assertNull(limited.stale(target))
    }

    @Test
    fun aColdMissReadsTheDiskInsideTheLoadNotWhileDrawing() = runTest {
        val directory = Files.createTempDirectory("link-previews-").toFile()
        try {
            val time = Locked(0L)
            val target = LinkPreviewTarget.of("https://github.com/acme/widget")!!
            val writer = LinkPreviewLoader(
                fetch = { LinkPreviewResponse("""{"full_name":"acme/widget","description":"Uploads"}""".toByteArray(), 200) },
                directory = directory,
                now = { time.current },
            )
            val first = writer.load(target)
            val metadata = (first as? LinkPreviewResult.Loaded)?.metadata
            assertTrue("Expected metadata", metadata != null)
            assertEquals("what was just read is in memory", metadata, writer.stale(target))

            // A fresh process: memory is empty and the record is on disk. Drawing asks `stale`
            // for it and must not read the file; the load brings it back.
            time.update { it + 301_000 }
            val reader = LinkPreviewLoader(
                fetch = { request ->
                    if (request.url.encodedPath.contains("acme/widget")) throw IOException("The Internet connection appears to be offline.")
                    LinkPreviewResponse("""{"full_name":"acme/other","description":"Other"}""".toByteArray(), 200)
                },
                directory = directory,
                now = { time.current },
            )
            for (index in 0 until 64) reader.load(LinkPreviewTarget.of("https://github.com/acme/other-$index")!!)
            assertNull("no disk read while a card draws", reader.stale(target))
            assertEquals(LinkPreviewResult.Deferred, reader.load(target))
            assertEquals("the record reached memory inside the load, even with memory full", metadata, reader.stale(target))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun aPRIsOneCardEvenWithCachedAppendedBlocks() {
        val blocks = with(LinkBlocks) {
            listOf(
                paragraph(
                    0,
                    text("Read "), link("the PR", "https://github.com/acme/widget/pull/42"), text(", then "),
                    link("the repo", "https://github.com/acme/widget"), text("."),
                ),
                other(1),
            )
        }
        assertEquals(
            listOf("https://github.com/acme/widget/pull/42", "https://github.com/acme/widget"),
            LinkPreviewExtractor.targets(blocks).map { it.key },
        )
        val signed = listOf(LinkBlocks.paragraph(0, LinkBlocks.link("Private link", "https://github.com/acme/widget/pull/42?token=secret")), LinkBlocks.other(1))
        assertTrue("A synthetic PR block must not bypass the original URL policy", LinkPreviewExtractor.targets(signed).isEmpty())
    }
}
