package ai.opencode.feature.media

import ai.opencode.core.dependencies.withDependencies
import ai.opencode.core.store.TestStore
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.live.MediaReferenceFetch
import ai.opencode.server.model.AgentFileReference
import ai.opencode.server.model.OpenCodeImageAttachment
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.TransactionTooLargeException
import android.provider.MediaStore
import androidx.core.content.IntentCompat
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import kotlin.time.Duration.Companion.seconds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32

/** Robolectric's native graphics decode the sample PNG. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MediaReferenceTests {
    @get:Rule val isolation = TestIsolationRule()

    private val hashA = "a1".repeat(32)
    private val hashB = "b2".repeat(32)

    private fun samplePNGData(color: Int = Color.BLUE): ByteArray {
        val image = Bitmap.createBitmap(12, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        return ByteArrayOutputStream().use { out ->
            image.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
    }

    private fun tempDir(): File = Files.createTempDirectory("media-ref-tests-").toFile()

    @Test
    fun loaderKeepsCachedDataInMemoryOnlyAndScopes404PerServerInMemory() = runTest {
        val tempDir = tempDir()
        try {
            val server1 = OpenCodeServer(url = "https://server-one.invalid", username = "user", password = "secret")
            val server2 = OpenCodeServer(url = "https://server-two.invalid", username = "user", password = "secret")
            val blobData = samplePNGData()
            val calls = Collections.synchronizedList(mutableListOf<Pair<String, String>>())
            val fetch = MediaReferenceLoader.Fetch { server, hash ->
                calls += server.url to hash
                if (hash == hashB && server.url == server1.url) {
                    throw OpenCodeClientError("The server returned HTTP 404.", statusCode = 404)
                }
                MediaReferenceFetch.Response(200, blobData)
            }

            // A private center: another test's memory warning would purge the memory tier mid-check.
            val center = MemoryWarningCenter()
            val client = MediaReferenceClient.live(directory = tempDir, fetch = fetch, memoryWarnings = center)

            // 1. Cold miss -> 200 fetch, stores in memory and disk
            val first = client.load(server1, hashA)
            assertEquals(MediaReferenceLoadResult.Loaded(blobData), first)
            assertEquals(1, calls.size)
            assertArrayEquals(blobData, client.cachedData(hashA))

            // 2. Warm memory hit -> no network request, shared across servers by hash
            val second = client.load(server2, hashA)
            assertEquals(MediaReferenceLoadResult.Loaded(blobData), second)
            assertEquals(1, calls.size)

            // 3. Fresh loader backed by the same disk directory: `cachedData` is memory-only
            //    (null before a load), and `load` reads disk without the network.
            val diskClient = MediaReferenceClient.live(directory = tempDir, fetch = fetch, memoryWarnings = center)
            assertNull(diskClient.cachedData(hashA))
            val fromDisk = diskClient.load(server1, hashA)
            assertEquals(MediaReferenceLoadResult.Loaded(blobData), fromDisk)
            assertArrayEquals(blobData, diskClient.cachedData(hashA))
            assertEquals(1, calls.size)

            // 4. HTTP 404 on server1 -> cached in memory for server1 only, not server2 and not on disk
            val missingOnServer1 = client.load(server1, hashB)
            assertEquals(MediaReferenceLoadResult.Unavailable, missingOnServer1)
            assertTrue(client.isUnavailable(server1, hashB))
            assertFalse(client.isUnavailable(server2, hashB))
            assertEquals(2, calls.size)

            // Repeat on server1 hits per-server in-memory 404 cache
            val missingAgainOnServer1 = client.load(server1, hashB)
            assertEquals(MediaReferenceLoadResult.Unavailable, missingAgainOnServer1)
            assertEquals(2, calls.size)

            // Fresh loader (simulating relaunch) does not retain 404 across launches
            val relaunchedClient = MediaReferenceClient.live(directory = tempDir, fetch = fetch, memoryWarnings = center)
            assertFalse(relaunchedClient.isUnavailable(server1, hashB))

            // Loading hashB from server2 succeeds and stores positive content-addressed bytes
            val loadedOnServer2 = client.load(server2, hashB)
            assertEquals(MediaReferenceLoadResult.Loaded(blobData), loadedOnServer2)
            assertEquals(3, calls.size)
            assertFalse(client.isUnavailable(server1, hashB))
            assertArrayEquals(blobData, client.cachedData(hashB))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun memoryWarningPurgesTheMemoryTierAndKeepsDiskAnd404s() = runTest {
        val tempDir = tempDir()
        try {
            val server = OpenCodeServer(url = "https://server-one.invalid", username = "user", password = "secret")
            val blobData = samplePNGData()
            var calls = 0
            val fetch = MediaReferenceLoader.Fetch { _, hash ->
                synchronized(this@MediaReferenceTests) { calls += 1 }
                if (hash == hashB) throw OpenCodeClientError("The server returned HTTP 404.", statusCode = 404)
                MediaReferenceFetch.Response(200, blobData)
            }
            // A private center, so other tests' warnings never purge this loader mid-test.
            val center = MemoryWarningCenter()
            val client = MediaReferenceClient.live(directory = tempDir, fetch = fetch, memoryWarnings = center)

            assertEquals(MediaReferenceLoadResult.Loaded(blobData), client.load(server, hashA))
            assertEquals(MediaReferenceLoadResult.Unavailable, client.load(server, hashB))
            assertArrayEquals(blobData, client.cachedData(hashA))
            assertEquals(2, calls)

            center.post()
            assertNull(client.cachedData(hashA))
            assertTrue(client.isUnavailable(server, hashB))

            // The disk tier answers without the network and refills memory.
            assertEquals(MediaReferenceLoadResult.Loaded(blobData), client.load(server, hashA))
            assertArrayEquals(blobData, client.cachedData(hashA))
            assertEquals(MediaReferenceLoadResult.Unavailable, client.load(server, hashB))
            assertEquals(2, calls)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun persistedMediaSizesSurviveMemoryEvictionAndRelaunch() = runTest {
        val tempDir = tempDir()
        try {
            val server = OpenCodeServer(url = "https://server-one.invalid", username = "user", password = "secret")
            val wide = png(132, 75)
            val size = AgentImageSize(132.0, 75.0)
            val loader = MediaReferenceLoader(
                directory = tempDir,
                fetch = MediaReferenceLoader.Fetch { _, _ -> MediaReferenceFetch.Response(200, wide) },
                memoryWarnings = MemoryWarningCenter(),
                persistsSizes = true,
            )
            loader.warmSizes()?.join()
            assertEquals(MediaReferenceLoadResult.Loaded(wide), loader.load(server, hashA))
            assertEquals(size, loader.cachedSize(hashA))

            // A purge drops the bytes but keeps the shape, so the mosaic lays out at it before reloading.
            loader.purgeMemory()
            assertNull(loader.cachedData(hashA))
            assertEquals(size, MediaReferenceClient(loader).cachedSize(hashA))

            // A relaunch reads the shape from `sizes.json` without loading the blob.
            assertTrue(ai.opencode.core.testing.eventually(timeout = 8.seconds, wallClock = true) { File(tempDir, "sizes.json").isFile })
            val relaunched = MediaReferenceLoader(
                directory = tempDir,
                fetch = MediaReferenceLoader.Fetch { _, _ -> error("no fetch") },
                memoryWarnings = MemoryWarningCenter(),
                persistsSizes = true,
            )
            relaunched.warmSizes()?.join()
            assertNull(relaunched.cachedData(hashA))
            assertEquals(size, relaunched.cachedSize(hashA))
            assertEquals("only blobs are trimmed", 1, tempDir.listFiles { file -> file.name.endsWith(".blob") }?.size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun theDiskTierTrimsLeastRecentlyUsedBlobsPastItsBudget() = runTest {
        val tempDir = tempDir()
        try {
            val server = OpenCodeServer(url = "https://server-one.invalid", username = "user", password = "secret")
            val hashes = listOf("c3", "d4", "e5", "f6").map { it.repeat(32) }
            var fetches = 0
            val loader = MediaReferenceLoader(
                directory = tempDir,
                fetch = MediaReferenceLoader.Fetch { _, _ ->
                    synchronized(this@MediaReferenceTests) { fetches += 1 }
                    MediaReferenceFetch.Response(200, ByteArray(1024))
                },
                memoryWarnings = MemoryWarningCenter(),
                maxDiskBytes = 3 * 1024,
            )
            fun onDisk(hash: String) = File(tempDir, "$hash.blob").isFile

            for (hash in hashes.take(3)) loader.load(server, hash)
            assertTrue("at the budget, nothing goes", hashes.take(3).all(::onDisk))
            val now = System.currentTimeMillis()
            for ((index, hash) in hashes.take(3).withIndex()) {
                File(tempDir, "$hash.blob").setLastModified(now - 60_000 + index * 10_000)
            }
            val inFlight = File(tempDir, "${"a1".repeat(32)}.123.partial")
            inFlight.writeBytes(ByteArray(1024))
            inFlight.setLastModified(now - 120_000)
            // The oldest is read again from disk, which makes it the newest.
            loader.purgeMemory()
            loader.load(server, hashes[0])
            assertEquals(3, fetches)

            loader.load(server, hashes[3])
            assertTrue(onDisk(hashes[0]) && onDisk(hashes[3]))
            assertTrue(!onDisk(hashes[1]) && !onDisk(hashes[2]))
            assertTrue("another write in flight stays", inFlight.isFile)
            assertEquals(2L * 1024, MediaReferenceLoader.trim(tempDir, Long.MAX_VALUE, 0, keeping = ""))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun retryStateClearsTransientFailureAndImageViewerRetriesFailedPage() = runTest {
        var retryState = MediaAttachmentRetryState(failure = MediaAttachmentFailure.Failed, attempt = 0)
        assertTrue(retryState.isTransientFailure)
        retryState = retryState.retry()
        assertNull(retryState.failure)
        assertFalse(retryState.isTransientFailure)
        assertEquals(1, retryState.attempt)

        val pngData = samplePNGData()
        val server = OpenCodeServer(url = "https://example.invalid", username = "user", password = "secret")
        val attachments = listOf(
            OpenCodeImageAttachment(id = "img-1", data = ByteArray(0), mediaHash = hashA, name = "diagram.png", mime = "image/png"),
            OpenCodeImageAttachment(id = "img-2", data = ByteArray(0), mediaHash = hashB, name = "missing.png", mime = "image/png"),
        )
        val decodedCache = DecodedImageCache()
        val shouldFailFirst = AtomicBoolean(true)
        val mediaReferences = MediaReferenceClient(
            cachedData = { null },
            unavailable = { _, _ -> false },
            loader = { _, hash ->
                when {
                    hash != hashA -> MediaReferenceLoadResult.Unavailable
                    shouldFailFirst.getAndSet(false) -> MediaReferenceLoadResult.Failed("Couldn’t load image")
                    else -> MediaReferenceLoadResult.Loaded(pngData)
                }
            },
        )
        val preview = withDependencies({
            this[DecodedImageCache] = decodedCache
            this[MediaReferenceClient] = mediaReferences
        }) {
            TranscriptImagePreview.fromAttachments(attachments, selectedID = "img-1", label = "Attached image", server = server)
        }
        assertNotNull(preview)

        val store = TestStore(FullscreenViewerFeature.State(preview!!), FullscreenViewerFeature(), this) {
            this[DecodedImageCache] = decodedCache
            this[MediaReferenceClient] = mediaReferences
        }

        store.send(FullscreenViewerFeature.Action.Task)
        store.receive({ it is FullscreenViewerFeature.Action.MediaLoaded }) {
            it.withPage(0) { page -> page.copy(loadFailed = true) }
        }

        val expectedImage = store.withDependencies { CachedImage.decoded("img-1", pngData, hashA) }
        assertNotNull(expectedImage)

        store.send(FullscreenViewerFeature.Action.RetryPageTapped("img-1")) {
            it.withPage(0) { page -> page.copy(loadFailed = false) }
        }
        store.receive({ it is FullscreenViewerFeature.Action.MediaLoaded }) {
            it.withPage(0) { page -> page.copy(image = expectedImage, loadFailed = false) }
        }
        assertTrue(store.state.preview.pages[0].image === expectedImage)

        store.send(FullscreenViewerFeature.Action.PageSelected("img-2")) {
            it.copy(selectedID = "img-2")
        }
        store.receive({ it is FullscreenViewerFeature.Action.MediaLoaded }) {
            it.withPage(1) { page -> page.copy(isUnavailable = true) }
        }

        // Saving an unavailable page is a no-op.
        store.send(FullscreenViewerFeature.Action.SaveTapped())
        store.finish()
    }

    @Test
    fun coldPagesLoadOnlyOnSelectionAndRemovalStartsTheReplacement() = runTest {
        val calls = Collections.synchronizedList(mutableListOf<String>())
        val pixels = Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888)
        val pages = (1..4).map { n ->
            val id = "link$n"
            TranscriptImagePreview.Page(id, image = if (n == 4) pixels else null, label = id,
                imageSource = SessionVisualImageSource.Link(id))
        }
        val state = FullscreenViewerFeature.State(TranscriptImagePreview("link1", pages), allowsRemove = true)
        val store = TestStore(state, FullscreenViewerFeature(), this) {
            this[ImageLinkPreviewClient] = ImageLinkPreviewClient(load = { id, _ -> calls.add(id); pixels })
        }
        store.send(FullscreenViewerFeature.Action.Task) { it.withPage(3) { p -> p.copy(image = null) } }
        store.receive(FullscreenViewerFeature.Action.SourceLoaded("link1", pixels)) { it.withPage(0) { p -> p.copy(image = pixels) } }
        store.send(FullscreenViewerFeature.Action.RemoveTapped) {
            it.copy(preview = it.preview.copy(pages = it.preview.pages.drop(1)), selectedID = "link2")
        }
        store.receive(FullscreenViewerFeature.Action.Delegate(FullscreenViewerFeature.Action.DelegateAction.Removed("link1")))
        store.receive(FullscreenViewerFeature.Action.SourceLoaded("link2", pixels)) { it.withPage(0) { p -> p.copy(image = pixels) } }
        store.send(FullscreenViewerFeature.Action.SourceLoaded("link3", pixels)) // stale completion
        store.finish()
        assertEquals(listOf("link1", "link2"), calls)
    }

    @Test
    fun selectionAndCloseCancelPendingLoadsAndIgnoreLateResults() = runTest {
        val started = mutableListOf<String>()
        val cancelled = mutableListOf<String>()
        val pages = listOf("a", "b").map { TranscriptImagePreview.Page(it, null, it, imageSource = SessionVisualImageSource.Link(it)) }
        val store = TestStore(FullscreenViewerFeature.State(TranscriptImagePreview("a", pages)), FullscreenViewerFeature(), this) {
            this[ImageLinkPreviewClient] = ImageLinkPreviewClient(load = { id, _ ->
                started += id
                try { kotlinx.coroutines.awaitCancellation() } finally { cancelled += id }
            })
        }
        store.send(FullscreenViewerFeature.Action.Task)
        testScheduler.runCurrent()
        store.send(FullscreenViewerFeature.Action.PageSelected("b")) { it.copy(selectedID = "b") }
        testScheduler.runCurrent()
        store.send(FullscreenViewerFeature.Action.SourceLoaded("a", null))
        store.send(FullscreenViewerFeature.Action.CloseTapped) { it.copy(isDismissed = true) }
        store.send(FullscreenViewerFeature.Action.SourceLoaded("b", null))
        store.finish()
        assertEquals(listOf("a", "b"), started)
        assertEquals(started, cancelled)
    }

    @Test
    fun revisitedFileImagePagesComeBackDecodedFromABoundedCache() = runTest {
        val server = OpenCodeServer(url = "https://fixture.invalid", username = "", password = "")
        val pages = listOf("a", "b", "c", "d").map {
            TranscriptImagePreview.Page(AgentFileDestination(ai.opencode.server.model.AgentFileReference(path = "shots/$it.png"), "/fixture"))
        }
        val pixels = pages.map { Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888) }
        val bytes = pixels[0].allocationByteCount.toLong()
        val memory = coil3.memory.MemoryCache.Builder().maxSizeBytes(bytes * 3).weakReferencesEnabled(false).build()
        val cache = DecodedImageCache(memory)
        val (a, b, c, d) = pages.map { it.id }
        val store = TestStore(FullscreenViewerFeature.State(TranscriptImagePreview(a, pages, server)), FullscreenViewerFeature(), this) {
            this[DecodedImageCache] = cache
            this[AgentImageCache] = AgentImageCache(cache)
        }
        store.send(FullscreenViewerFeature.Action.Task)
        store.send(FullscreenViewerFeature.Action.FileImageLoaded(pages[0].file!!, pixels[0])) { it.withPage(0) { p -> p.copy(image = pixels[0]) } }
        store.send(FullscreenViewerFeature.Action.PageSelected(b)) { it.copy(selectedID = b) }
        store.send(FullscreenViewerFeature.Action.FileImageLoaded(pages[1].file!!, pixels[1])) { it.withPage(1) { p -> p.copy(image = pixels[1]) } }
        store.send(FullscreenViewerFeature.Action.PageSelected(c)) { it.copy(selectedID = c).withPage(0) { p -> p.copy(image = null) } }
        store.send(FullscreenViewerFeature.Action.FileImageLoaded(pages[2].file!!, pixels[2])) { it.withPage(2) { p -> p.copy(image = pixels[2]) } }
        // Back one step: `b` kept its pixels, and `a`, a neighbour again, is back from the cache before it's reached.
        store.send(FullscreenViewerFeature.Action.PageSelected(b)) { it.copy(selectedID = b).withPage(0) { p -> p.copy(image = pixels[0]) } }
        store.send(FullscreenViewerFeature.Action.PageSelected(a)) { it.copy(selectedID = a).withPage(2) { p -> p.copy(image = null) } }
        assertTrue(store.state.preview.pages[0].image === pixels[0])
        // Only the selection's neighbours hold pixels, and the cache drops its oldest entry (`b`) past its budget.
        store.send(FullscreenViewerFeature.Action.PageSelected(d)) {
            it.copy(selectedID = d).withPage(0) { p -> p.copy(image = null) }.withPage(1) { p -> p.copy(image = null) }.withPage(2) { p -> p.copy(image = pixels[2]) }
        }
        store.send(FullscreenViewerFeature.Action.FileImageLoaded(pages[3].file!!, pixels[3])) { it.withPage(3) { p -> p.copy(image = pixels[3]) } }
        store.send(FullscreenViewerFeature.Action.PageSelected(b)) {
            it.copy(selectedID = b).withPage(3) { p -> p.copy(image = null) }.withPage(0) { p -> p.copy(image = pixels[0]) }
        }
        assertNull(store.state.preview.pages[1].image)
        store.finish()
        assertEquals(bytes * 3, memory.size)
    }

    // The shared session image cache (AgentImageCache)

    @Test
    fun sharedImageFreshnessEndsOnlyOnInvalidationAndStaysPerServer() {
        val images = AgentImageCache(DecodedImageCache())
        val server = OpenCodeServer(url = "https://one.invalid", username = "", password = "")
        val other = OpenCodeServer(url = "https://two.invalid", username = "", password = "")
        val reference = ai.opencode.server.model.AgentFileReference(path = "shots/a.png")
        val key = AgentImageCache.key(server, reference, "/fixture")!!
        val otherKey = AgentImageCache.key(other, reference, "/fixture")!!
        // One identity per server and absolute path, the same one the preview cache's keys make.
        assertEquals(AgentImageCache.key(AgentImageKey(server.persistenceID, "/fixture/shots/a.png")), key)
        assertFalse(key == otherKey)
        assertFalse(images.isFresh(key))
        images.validated(key)
        images.validated(otherKey)
        assertTrue(images.isFresh(key))
        // The server's files may have changed: its files need a check again, another server's don't.
        images.invalidate(server.persistenceID)
        assertFalse(images.isFresh(key))
        assertTrue(images.isFresh(otherKey))
        images.validated(key)
        assertTrue(images.isFresh(key))
        // An upload is addressed by its content: always fresh.
        val upload = ai.opencode.server.model.AgentFileReference(path = "media:" + "c".repeat(64), media = ai.opencode.server.model.MediaFileOriginal("c".repeat(64), "u.png", "image/png", 3))
        assertTrue(images.isFresh(AgentImageCache.key(server, upload, null)!!))
    }

    @Test
    fun sharedImageDecodesCoalesceAndAChangedFileReplacesThePixels() = kotlinx.coroutines.runBlocking {
        val memory = coil3.memory.MemoryCache.Builder().maxSizeBytes(1024 * 1024).weakReferencesEnabled(false).build()
        val images = AgentImageCache(DecodedImageCache(memory))
        val file = File.createTempFile("shared", ".png").apply { deleteOnExit() }
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val first = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        val decode: suspend (File) -> Bitmap? = { calls.incrementAndGet(); gate.await(); first }
        // All four callers enter decode before the gate opens, so one decode serves them.
        val readers = (1..4).map {
            async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { images.decode("s\u0000/a.png", file, decode = decode) }
        }
        gate.complete(Unit)
        val results = readers.map { it.await() }
        // Four readers at once: one decode, one bitmap, kept in the shared decoded budget.
        assertEquals(1, calls.get())
        assertTrue(results.all { it === first })
        assertTrue(images.image("s\u0000/a.png") === first)
        assertTrue(images.decode("s\u0000/a.png", file) { error("resident: no decode") } === first)
        // A changed file (a 200, not a 304) decodes again and replaces what's resident.
        val second = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        assertTrue(images.decode("s\u0000/a.png", file, replacing = true) { second } === second)
        assertTrue(images.image("s\u0000/a.png") === second)
        assertEquals(second.allocationByteCount.toLong(), memory.size)
    }

    @Test
    fun sharedImageDiskCopiesKeepTheAppCacheWithinItsQuotaOldestFirst() {
        val root = Files.createTempDirectory("agent-files").toFile().apply { deleteOnExit() }
        val copies = (0 until 4).map { index ->
            AgentFileLoader.cacheURL("server", "/fixture/$index.png", "$index.png", root).also { file ->
                AgentFileLoader.store(file, ByteArray(100), "\"tag$index\"", null)
                file.setLastModified(1_000L * (index + 1))
            }
        }
        assertTrue(copies.all { it.isFile && File(it.path + ".validators").isFile })
        // Another cache's file and a download still being written, both older than every copy.
        val other = File(root, "other.bin").apply { writeBytes(ByteArray(100)); setLastModified(1) }
        val writing = File(copies[0].parentFile, "agent-file-WRITING").apply { writeBytes(ByteArray(50)); setLastModified(1) }
        val copy = 100 + File(copies[0].path + ".validators").length()
        // No quota known: nothing is trimmed.
        AgentImageCache(DecodedImageCache(), cacheQuota = { null }).trim(root)
        AgentImageCache(DecodedImageCache(), cacheQuota = { 0 }).trim(root)
        assertTrue(copies.all { it.isFile })
        // The quota covers the whole cache: the two oldest copies go, with their validators.
        AgentImageCache(DecodedImageCache(), cacheQuota = { other.length() + writing.length() + 2 * copy }).trim(root)
        assertEquals(listOf(false, false, true, true), copies.map { it.isFile })
        assertFalse(File(copies[0].path + ".validators").exists())
        assertTrue(other.isFile && writing.isFile)
    }

    @Test
    fun aFreshFileShowsItsResidentPixelsWithoutAnyRequest() {
        val server = OpenCodeServer(url = "https://fixture.invalid", username = "", password = "")
        val reference = ai.opencode.server.model.AgentFileReference(path = "shots/a.png")
        val images = AgentImageCache(DecodedImageCache())
        val seed = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        images.validated(AgentImageCache.key(server, reference, "/fixture")!!)
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        // The fixture host answers nothing: any probe or GET would fail the page.
        val model = AgentFileViewerModel(reference, server, "/fixture", context = context, seed = seed, images = images)
        model.open()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        val ready = model.phase as AgentFileViewerModel.Phase.Ready
        assertTrue((ready.content as AgentFileViewerModel.Content.Image).image === seed)
        model.release()
    }

    @Test
    fun aFileThatNeedsACheckShowsItsDiskCopyAndKeepsItWhenTheServerCantBeReached() {
        // Offline after the file was downloaded: the check fails, the copy stays on screen.
        val (image, requests) = checkStaleCopy(ai.opencode.server.testing.WireFixture.Reply.Failure(ai.opencode.server.UrlErrorCode.NOT_CONNECTED_TO_INTERNET))
        assertEquals(6, image.width)
        assertTrue(requests.isNotEmpty())
    }

    @Test
    fun aStaleCopyIsCheckedByOneConditionalGetAndA304KeepsItsPixels() {
        val (image, requests) = checkStaleCopy(ai.opencode.server.testing.WireFixture.Reply.status(304))
        assertEquals(6, image.width)
        // No range probe first: one GET carrying the copy's validator.
        assertEquals(1, requests.size)
        assertEquals("\"v1\"", requests[0].header("If-None-Match"))
        assertNull(requests[0].header("Range"))
    }

    /** A downloaded copy that isn't fresh, opened against [reply]: what the page shows and what it sent. */
    private fun checkStaleCopy(reply: ai.opencode.server.testing.WireFixture.Reply): Pair<Bitmap, List<ai.opencode.server.testing.WireFixture.Request>> =
        ai.opencode.server.testing.WireFixture { reply }.use { fixture ->
            val server = fixture.server
            val reference = ai.opencode.server.model.AgentFileReference(path = "shots/a.png")
            val context = org.robolectric.RuntimeEnvironment.getApplication()
            val copy = AgentFileLoader.cacheURL(server, AgentFileLoader.original(server, reference, "/fixture")!!.cacheKey, reference.name, context.cacheDir)
            AgentFileLoader.store(copy, pngBytes(Bitmap.createBitmap(6, 4, Bitmap.Config.ARGB_8888)), "\"v1\"", null)
            // Never validated in this run (or invalidated since): not fresh.
            val images = AgentImageCache(DecodedImageCache(), fileDecoder = ::decodeFile)
            val identity = AgentImageCache.key(server, reference, "/fixture")!!
            val model = AgentFileViewerModel(reference, server, "/fixture", context = context, images = images)
            model.open()
            val looper = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
            awaitMainLooper(looper, { "stale copy check (phase=${model.phase})" }) {
                fixture.requests.isNotEmpty() &&
                    (model.phase is AgentFileViewerModel.Phase.Ready || model.phase is AgentFileViewerModel.Phase.Failed) &&
                    (reply is ai.opencode.server.testing.WireFixture.Reply.Failure || images.isFresh(identity))
            }
            val ready = model.phase as? AgentFileViewerModel.Phase.Ready
            assertNotNull("phase ${model.phase}", ready)
            val image = (ready!!.content as AgentFileViewerModel.Content.Image).image
            model.release()
            image to fixture.requests
        }

    @Test
    fun aDownloadedImageOrDocumentOpensFromItsCopy() {
        val offline = ai.opencode.server.testing.WireFixture.Reply.Failure(ai.opencode.server.UrlErrorCode.NOT_CONNECTED_TO_INTERNET)
        assertEquals("cached notes", text(openCopy("docs/notes.txt", offline).first))
        // Unchanged: one conditional GET, no range probe, and the copy stays.
        val (kept, requests) = openCopy("docs/notes.txt", ai.opencode.server.testing.WireFixture.Reply.status(304))
        assertEquals("cached notes", text(kept))
        assertEquals(1, requests.size)
        assertEquals("\"v1\"", requests[0].header("If-None-Match"))
        assertNull(requests[0].header("Range"))
        val changed = openCopy("docs/notes.txt", ai.opencode.server.testing.WireFixture.Reply.Json(200, "new notes", mapOf("ETag" to "\"v2\""))) { text(it) == "new notes" }.first
        assertEquals("new notes", text(changed))
        val gone = openCopy("docs/notes.txt", ai.opencode.server.testing.WireFixture.Reply.status(404)) { it is AgentFileViewerModel.Phase.Failed }.first
        assertEquals(AgentFileError.NotFound, (gone as AgentFileViewerModel.Phase.Failed).error)
    }

    @Test
    fun streamedMediaAndMissingCopiesOpenAsBefore() {
        val offline = ai.opencode.server.testing.WireFixture.Reply.Failure(ai.opencode.server.UrlErrorCode.NOT_CONNECTED_TO_INTERNET)
        val failed = { phase: AgentFileViewerModel.Phase -> phase is AgentFileViewerModel.Phase.Failed }
        assertTrue(failed(openCopy("recordings/clip.mp4", offline, settled = failed).first))
        assertTrue(failed(openCopy("docs/never.txt", offline, stored = false, settled = failed).first))
    }

    @Test
    fun aCopyLeftBeforeTheServerAnsweredIsCheckedAgainOnReturn() {
        // Following a link stops the page mid-check; coming back asks again rather than trusting the copy.
        val changed = openCopy("docs/notes.txt", ai.opencode.server.testing.WireFixture.Reply.Json(200, "new notes", mapOf("ETag" to "\"v2\"")), meanwhile = { it.stop(); it.open() }) { text(it) == "new notes" }.first
        assertEquals("new notes", text(changed))
    }

    @Test
    fun aHomePathOutsideAHomeFolderOpensFromTheServersHome() {
        ai.opencode.server.testing.WireFixture { ai.opencode.server.testing.WireFixture.Reply.Json(200, "notes") }.use { fixture ->
            val context = org.robolectric.RuntimeEnvironment.getApplication()
            val reference = ai.opencode.server.model.AgentFileReference(path = "~/notes.txt")
            // The session is in /srv/app; the server's default folder is in /root.
            val client = ai.opencode.server.OpenCodeClient.testValue.copy(defaultDirectory = { "/root/work" })
            val model = AgentFileViewerModel(reference, fixture.server, "/srv/app", context = context, client = client)
            val looper = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
            model.open()
            var waited = 0
            while (model.phase !is AgentFileViewerModel.Phase.Ready && model.phase !is AgentFileViewerModel.Phase.Failed && ++waited < 250) {
                looper.idle()
                Thread.sleep(20)
            }
            assertEquals("notes", text(model.phase))
            assertEquals("~", model.locationLabel)
            for (request in fixture.requests) {
                assertEquals("GET /api/fs/read/notes.txt", request.route)
                assertEquals("/root", request.queryValue("location[directory]"))
            }
            model.release()
            AgentFileLoader.cacheURL(fixture.server, "/root/notes.txt", reference.name, context.cacheDir).parentFile?.deleteRecursively()
        }
    }

    private fun text(phase: AgentFileViewerModel.Phase): String? =
        ((phase as? AgentFileViewerModel.Phase.Ready)?.content as? AgentFileViewerModel.Content.Text)?.document?.text

    /**
     * Opens [path] with a downloaded copy (unless not [stored]) while the server's [reply] is held,
     * runs [meanwhile], then releases the reply and waits until the page is [settled].
     */
    private fun openCopy(
        path: String,
        reply: ai.opencode.server.testing.WireFixture.Reply,
        stored: Boolean = true,
        meanwhile: (AgentFileViewerModel) -> Unit = {},
        settled: (AgentFileViewerModel.Phase) -> Boolean = { true },
    ): Pair<AgentFileViewerModel.Phase, List<ai.opencode.server.testing.WireFixture.Request>> {
        val held = java.util.concurrent.CountDownLatch(1)
        val requested = java.util.concurrent.CountDownLatch(1)
        return ai.opencode.server.testing.WireFixture {
            requested.countDown()
            held.await(5, java.util.concurrent.TimeUnit.SECONDS)
            reply
        }.use { fixture ->
            val server = fixture.server
            val reference = ai.opencode.server.model.AgentFileReference(path = path)
            val context = org.robolectric.RuntimeEnvironment.getApplication()
            val copy = AgentFileLoader.cacheURL(server, AgentFileLoader.original(server, reference, "/fixture")!!.cacheKey, reference.name, context.cacheDir)
            if (stored) AgentFileLoader.store(copy, "cached notes".toByteArray(), "\"v1\"", null)
            val model = AgentFileViewerModel(reference, server, "/fixture", context = context)
            val looper = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
            model.open()
            awaitMainLooper(looper, { "first request (phase=${model.phase})" }) { requested.count == 0L }
            // The copy is on screen before the server answers.
            if (stored && reference.kind == ai.opencode.server.model.AgentFileReference.Kind.Text) assertEquals("cached notes", text(model.phase))
            meanwhile(model)
            held.countDown()
            awaitMainLooper(looper, { "settled phase ${model.phase}" }) { settled(model.phase) }
            val phase = model.phase
            model.release()
            copy.parentFile?.deleteRecursively()
            phase to fixture.requests
        }
    }

    @Test
    fun selectingAPageDecodesItsNeighboursFromTheirDiskCopiesAhead(): Unit = kotlinx.coroutines.runBlocking {
        ai.opencode.server.testing.WireFixture { ai.opencode.server.testing.WireFixture.Reply.Failure(ai.opencode.server.UrlErrorCode.NOT_CONNECTED_TO_INTERNET) }.use { fixture ->
            val server = fixture.server
            val context = org.robolectric.RuntimeEnvironment.getApplication()
            val pages = listOf("a", "b").map {
                TranscriptImagePreview.Page(AgentFileDestination(ai.opencode.server.model.AgentFileReference(path = "shots/n$it.png"), "/fixture"))
            }
            val neighbour = pages[1].file!!
            val copy = AgentFileLoader.cacheURL(server, AgentFileLoader.original(server, neighbour.reference, "/fixture")!!.cacheKey, neighbour.reference.name, context.cacheDir)
            AgentFileLoader.store(copy, pngBytes(Bitmap.createBitmap(5, 3, Bitmap.Config.ARGB_8888)), "\"v1\"", null)
            val store = TestStore(FullscreenViewerFeature.State(TranscriptImagePreview(pages[0].id, pages, server)), FullscreenViewerFeature(), this) {
                this[AgentImageCache] = AgentImageCache(DecodedImageCache(), fileDecoder = ::decodeFile)
                this[ai.opencode.core.dependencies.AppContext] = context
            }
            store.send(FullscreenViewerFeature.Action.Task)
            // The neighbour comes in drawn: its disk copy decoded before it's swiped to, without a request.
            var prepared: Bitmap? = null
            store.receive({ action ->
                (action as? FullscreenViewerFeature.Action.NeighbourPrepared)?.takeIf { it.pageID == pages[1].id && it.image.width == 5 }?.also { prepared = it.image } != null
            }, "neighbour prepared", timeout = 5.seconds) { state -> state.withPage(1) { p -> p.copy(image = prepared) } }
            assertNotNull(store.state.preview.pages[1].image)
            assertTrue(fixture.requests.isEmpty())
        }
    }

    @Test
    fun aFileImageOpensOnItsSharedPreviewWhileItsFullResolutionPixelsDecode(): Unit = kotlinx.coroutines.runBlocking {
        ai.opencode.server.testing.WireFixture { ai.opencode.server.testing.WireFixture.Reply.Failure(ai.opencode.server.UrlErrorCode.NOT_CONNECTED_TO_INTERNET) }.use { fixture ->
            val server = fixture.server
            val context = org.robolectric.RuntimeEnvironment.getApplication()
            val page = TranscriptImagePreview.Page(AgentFileDestination(ai.opencode.server.model.AgentFileReference(path = "shots/tall.png"), "/fixture"))
            val other = TranscriptImagePreview.Page(AgentFileDestination(ai.opencode.server.model.AgentFileReference(path = "shots/other.png"), "/fixture"))
            val full = Bitmap.createBitmap(40, 80, Bitmap.Config.ARGB_8888)
            val small = Bitmap.createBitmap(20, 40, Bitmap.Config.ARGB_8888)
            val previews = AgentImagePreviews(
                sizes = AgentImageSizeCache.inMemory,
                loader = { _, _, _ -> AgentImageResponse.File(pngBytes(full), AgentImageValidators(entityTag = "\"v1\"")) },
                decoder = { _, _ -> small },
                sleep = {},
                shouldDeferPrefetch = { false },
                pathUpdates = { kotlinx.coroutines.flow.emptyFlow() },
                dispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
            )
            // The transcript read the file as it is now: a preview smaller than the file.
            val key = AgentImageKey(server.persistenceID, "/fixture/shots/tall.png")
            previews.show(AgentImageSighting(key, "transcript"), AgentImageRequest(okhttp3.Request.Builder().url("http://lab/api/fs/read/tall.png").build()))
            assertTrue(ai.opencode.core.testing.eventually(wallClock = true) { previews.entry(key).phase == AgentImagePreviews.Phase.Loaded })
            val requestsBefore = fixture.requests.size
            val store = TestStore(FullscreenViewerFeature.State(TranscriptImagePreview(page.id, listOf(page, other), server)), FullscreenViewerFeature(), this) {
                this[AgentImagePreviews] = previews
                this[AgentImageCache] = AgentImageCache(DecodedImageCache(), fileDecoder = ::decodeFile)
                this[ai.opencode.core.dependencies.AppContext] = context
            }
            store.exhaustive = false
            store.send(FullscreenViewerFeature.Action.Task)
            // Selected: the preview stands in at once, rather than Opening.
            assertTrue(store.state.preview.pages[0].image === small)
            // A file the preview never read gets no one else's pixels.
            assertNull(store.state.preview.pages[1].image)
            // The full-resolution pixels replace it.
            store.send(FullscreenViewerFeature.Action.FileImageLoaded(page.file!!, full))
            assertTrue(store.state.preview.pages[0].image === full)
            assertEquals(requestsBefore, fixture.requests.size)
            previews.close()
        }
    }

    /** Runs the main looper until [condition] holds, yielding instead of sleeping. */
    private fun awaitMainLooper(
        looper: org.robolectric.shadows.ShadowLooper,
        what: () -> String,
        timeoutMillis: Long = 5_000,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        while (true) {
            looper.idle()
            if (condition()) return
            if (System.nanoTime() - deadline > 0) throw AssertionError("Timed out waiting for ${what()}")
            Thread.yield()
        }
    }

    /** Robolectric decodes files with BitmapFactory only (its ImageDecoder is Android-only). */
    private fun decodeFile(file: File): Bitmap? = android.graphics.BitmapFactory.decodeFile(file.path)

    private fun pngBytes(image: Bitmap): ByteArray = ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

    @Test
    fun failedOriginalKeepsThumbnailAndDoesNotAutomaticallyRetry() = runTest {
        val thumbnail = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val page = TranscriptImagePreview.Page("photo", thumbnail, "Photo", original = byteArrayOf(0))
        val state = FullscreenViewerFeature.State(TranscriptImagePreview(page.id, listOf(page)))
        val store = TestStore(state, FullscreenViewerFeature(), this)
        store.send(FullscreenViewerFeature.Action.Task)
        store.receive(FullscreenViewerFeature.Action.SourceLoaded(page.id, null)) {
            it.withPage(0) { p -> p.copy(loadFailed = true, originalFailed = true) }
        }
        assertTrue(store.state.selectedPage?.image === thumbnail)
        store.send(FullscreenViewerFeature.Action.Task)
        store.finish()
    }

    private fun png(width: Int, height: Int): ByteArray = pngBytes(Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) })

    @Test
    fun aFiveKThumbnailKeepsItsPointSizeDecodesOnceAndFitsTheCache() {
        val data = png(5120, 2880)
        withDependencies({ this[DecodedImageCache] = DecodedImageCache() }) {
            val first = requireNotNull(CachedImage.thumbnail("shot", data))
            assertEquals(1600 to 900, first.width to first.height)
            assertTrue(first.byteCount <= 6 * 1024 * 1024)
            // A second row showing it is a cache hit, not a second decode.
            assertTrue(CachedImage.thumbnail("shot", data) === first)
            assertTrue(CachedImage.cachedThumbnail("shot") === first)
            assertNull(CachedImage.cached("shot"))
            // A full-size original the viewer decoded never stands in for a tile's thumbnail.
            CachedImage.decoded("viewer", data)
            assertNull(CachedImage.cachedThumbnail("viewer"))
        }
    }

    @Test
    fun aMosaicTileDecodesSmallerAndCachesApartFromTheRowThumbnail() {
        val data = png(5120, 2880)
        withDependencies({ this[DecodedImageCache] = DecodedImageCache() }) {
            val tile = requireNotNull(CachedImage.thumbnail("shot", data, mosaic = true))
            assertEquals(640 to 360, tile.width to tile.height)
            assertTrue(CachedImage.cachedThumbnail("shot", mosaic = true) === tile)
            // A lone image, and the viewer's first frame, keep the sharper thumbnail.
            assertNull(CachedImage.cachedThumbnail("shot"))
            assertEquals(1600 to 900, requireNotNull(CachedImage.thumbnail("shot", data)).let { it.width to it.height })
            // A tall tile keeps a short edge a square crop can use.
            val tall = requireNotNull(CachedImage.thumbnail("tall", png(1000, 3000), mosaic = true))
            assertEquals(320 to 960, tall.width to tall.height)
        }
    }

    @Test
    fun aTallThumbnailKeepsItsShortEdgeForASquareCrop() {
        withDependencies({ this[DecodedImageCache] = DecodedImageCache() }) {
            val tall = requireNotNull(CachedImage.thumbnail("tall", png(1000, 6000)))
            assertEquals(800 to 4800, tall.width to tall.height)
            // Small images keep every pixel, as their original.
            val small = requireNotNull(CachedImage.thumbnail("small", png(400, 300)))
            assertEquals(400 to 300, small.width to small.height)
            assertTrue(CachedImage.cached("small") === small)
        }
    }

    @Test
    fun theViewerOpensOnTheThumbnailAndTakesTheOriginalOffTheMainActor() = runTest {
        val data = png(3200, 1800)
        val cache = DecodedImageCache()
        val attachment = OpenCodeImageAttachment(id = "img", data = data, mime = "image/png")
        val preview = requireNotNull(withDependencies({ this[DecodedImageCache] = cache }) {
            // The row shows the thumbnail first, as a tap would find it.
            MediaReferenceResolver.thumbnail(attachment)
            TranscriptImagePreview.fromAttachments(listOf(attachment), selectedID = "img", label = "Attached image")
        })
        val shown = requireNotNull(preview.pages[0].image)
        assertEquals(1600 to 900, shown.width to shown.height)
        assertEquals(AgentImageSize(3200.0, 1800.0), preview.pages[0].placeholderSize)
        assertTrue(preview.pages[0].original === data)
        assertTrue(preview.pages[0].originalPending)

        val store = TestStore(FullscreenViewerFeature.State(preview), FullscreenViewerFeature(), this) {
            this[DecodedImageCache] = cache
        }
        store.send(FullscreenViewerFeature.Action.Task)
        var original: Bitmap? = null
        store.receive({ action -> (action as? FullscreenViewerFeature.Action.SourceLoaded)?.image?.also { original = it } != null }) {
            it.withPage(0) { page -> page.copy(image = original, hasDecodedOriginal = true, placeholderSize = null) }
        }
        val decoded = requireNotNull(original)
        assertEquals(3200 to 1800, decoded.width to decoded.height)
        store.finish()
    }

    @Test
    fun saveAndShareExportTheOriginalNeverTheThumbnail() = runTest {
        val thumbnail = Bitmap.createBitmap(2, 1, Bitmap.Config.ARGB_8888)
        val originalBytes = png(40, 20)
        val pending = TranscriptImagePreview.Page("photo", thumbnail, "Photo", original = originalBytes)
        val broken = TranscriptImagePreview.Page("broken", thumbnail, "Broken", original = byteArrayOf(0), originalFailed = true)
        val saved = Collections.synchronizedList(mutableListOf<Pair<MediaExportItem, ExportMetadataPolicy>>())
        val shared = Collections.synchronizedList(mutableListOf<List<MediaExportItem>>())
        val store = TestStore(FullscreenViewerFeature.State(TranscriptImagePreview(pending.id, listOf(pending, broken))), FullscreenViewerFeature(), this) {
            this[PhotoSaveClient] = PhotoSaveClient(save = { item, policy -> saved += item to policy })
            this[MediaShareClient] = MediaShareClient(share = { items, _ -> shared += items })
        }
        store.send(FullscreenViewerFeature.Action.SaveTapped()) { it.copy(isSaving = true) }
        store.receive(FullscreenViewerFeature.Action.SaveFinished(true)) {
            it.copy(isSaving = false, saveMessage = SaveMessage.Saved)
        }
        store.send(FullscreenViewerFeature.Action.ShareTapped())
        assertTrue(ai.opencode.core.testing.eventually(wallClock = true) { shared.size == 1 })
        assertEquals(1, saved.size)
        assertEquals(1, shared.size)
        val savedItem = saved[0].first
        val sharedItem = shared[0].first()
        assertEquals(MediaExportKind.Image, savedItem.kind)
        assertEquals("image/png", savedItem.mime)
        assertEquals(ExportMetadataPolicy.Sanitized, saved[0].second)
        assertArrayEquals(originalBytes, (savedItem.payload as? MediaExportPayload.Bytes)?.data)
        assertArrayEquals(originalBytes, (sharedItem.payload as? MediaExportPayload.Bytes)?.data)
        assertNull(savedItem.fallback)
        assertNull(sharedItem.fallback)

        store.send(FullscreenViewerFeature.Action.PageSelected("broken")) { it.copy(selectedID = "broken") }
        store.send(FullscreenViewerFeature.Action.SaveTapped()) { it.copy(isSaving = true, saveMessage = null) }
        var failure: MediaExportError? = null
        store.receive(
            matches = { action ->
                (action as? FullscreenViewerFeature.Action.SaveFinished)?.takeIf { !it.saved }?.also { failure = it.error } != null
            },
            description = "SaveFinished(failed)",
        ) {
            it.copy(isSaving = false, saveMessage = SaveMessage.Failed(requireNotNull(failure)))
        }
        store.send(FullscreenViewerFeature.Action.ShareTapped())
        var shareFailure: MediaExportError? = null
        store.receive(
            matches = { action ->
                (action as? FullscreenViewerFeature.Action.ShareFailed)?.let { shareFailure = it.error; true } ?: false
            },
            description = "ShareFailed",
        ) { it.copy(shareError = requireNotNull(shareFailure)) }
        store.finish()
        assertEquals(1, saved.size)
        assertEquals(1, shared.size)
        assertTrue(shareFailure is MediaExportError.Failed)
    }

    private fun FullscreenViewerFeature.State.withPage(
        index: Int,
        update: (TranscriptImagePreview.Page) -> TranscriptImagePreview.Page,
    ): FullscreenViewerFeature.State =
        copy(preview = preview.copy(pages = preview.pages.toMutableList().also { it[index] = update(it[index]) }))
}

private fun testLe16(value: Int) = byteArrayOf((value and 0xFF).toByte(), ((value shr 8) and 0xFF).toByte())
private fun testLe32(value: Int) = byteArrayOf(
    (value and 0xFF).toByte(),
    ((value shr 8) and 0xFF).toByte(),
    ((value shr 16) and 0xFF).toByte(),
    ((value shr 24) and 0xFF).toByte(),
)
private fun testBe32(value: Int) = byteArrayOf(
    ((value shr 24) and 0xFF).toByte(),
    ((value shr 16) and 0xFF).toByte(),
    ((value shr 8) and 0xFF).toByte(),
    (value and 0xFF).toByte(),
)
private fun testReadLe16(data: ByteArray, offset: Int): Int =
    (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)
private fun testReadLe32(data: ByteArray, offset: Int): Int =
    (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8) or
        ((data[offset + 2].toInt() and 0xFF) shl 16) or ((data[offset + 3].toInt() and 0xFF) shl 24)
private fun testReadBe32(data: ByteArray, offset: Int): Int =
    ((data[offset].toInt() and 0xFF) shl 24) or ((data[offset + 1].toInt() and 0xFF) shl 16) or
        ((data[offset + 2].toInt() and 0xFF) shl 8) or (data[offset + 3].toInt() and 0xFF)

/** Little-endian TIFF with orientation, a marker description and a non-empty GPS IFD. */
private fun tiffWithGps(orientation: Int = 6, marker: String = "SECRET_GPS_TEST"): ByteArray {
    val markerBytes = marker.toByteArray(Charsets.US_ASCII) + byteArrayOf(0)
    val gpsOffset = 50
    val markerOffset = gpsOffset + 18
    val out = ByteArrayOutputStream()
    out.write("II".toByteArray(Charsets.US_ASCII))
    out.write(testLe16(42))
    out.write(testLe32(8))
    out.write(testLe16(3))
    out.write(testLe16(0x0112)); out.write(testLe16(3)); out.write(testLe32(1)); out.write(testLe16(orientation)); out.write(testLe16(0))
    out.write(testLe16(0x010E)); out.write(testLe16(2)); out.write(testLe32(markerBytes.size)); out.write(testLe32(markerOffset))
    out.write(testLe16(0x8825)); out.write(testLe16(4)); out.write(testLe32(1)); out.write(testLe32(gpsOffset))
    out.write(testLe32(0))
    out.write(testLe16(1))
    out.write(testLe16(0x0001)); out.write(testLe16(2)); out.write(testLe32(2))
    out.write("N\u0000".toByteArray(Charsets.US_ASCII)); out.write(byteArrayOf(0, 0))
    out.write(testLe32(0))
    out.write(markerBytes)
    return out.toByteArray()
}

private fun tiffWithoutGps(orientation: Int = 6): ByteArray {
    val out = ByteArrayOutputStream()
    out.write("II".toByteArray(Charsets.US_ASCII))
    out.write(testLe16(42))
    out.write(testLe32(8))
    out.write(testLe16(1))
    out.write(testLe16(0x0112)); out.write(testLe16(3)); out.write(testLe32(1)); out.write(testLe16(orientation)); out.write(testLe16(0))
    out.write(testLe32(0))
    return out.toByteArray()
}

private fun jpegBytes(tiff: ByteArray, icc: ByteArray? = null, xmp: String? = null): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
    fun segment(marker: Int, payload: ByteArray) {
        out.write(0xFF); out.write(marker)
        val length = payload.size + 2
        out.write((length shr 8) and 0xFF); out.write(length and 0xFF)
        out.write(payload)
    }
    segment(0xE1, "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) + tiff)
    icc?.let { segment(0xE2, it) }
    xmp?.let { segment(0xE1, it.toByteArray(Charsets.UTF_8)) }
    out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x02, 0x11, 0x22, 0xFF.toByte(), 0xD9.toByte()))
    return out.toByteArray()
}

private fun jpegExifTiff(jpeg: ByteArray): ByteArray? {
    if (jpeg.size < 4 || jpeg[0] != 0xFF.toByte() || jpeg[1] != 0xD8.toByte()) return null
    val header = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII)
    var pos = 2
    while (pos + 4 <= jpeg.size) {
        if (jpeg[pos] != 0xFF.toByte()) return null
        val marker = jpeg[pos + 1].toInt() and 0xFF
        if (marker == 0xDA || marker == 0xD9) return null
        val length = ((jpeg[pos + 2].toInt() and 0xFF) shl 8) or (jpeg[pos + 3].toInt() and 0xFF)
        val payload = pos + 4
        val end = pos + 2 + length
        if (end > jpeg.size) return null
        if (marker == 0xE1 && end - payload >= header.size && header.indices.all { jpeg[payload + it] == header[it] }) {
            return jpeg.copyOfRange(payload + header.size, end)
        }
        pos = end
    }
    return null
}

private fun tiffTags(tiff: ByteArray): Map<Int, ByteArray>? {
    if (tiff.size < 10 || tiff[0] != 'I'.code.toByte() || tiff[1] != 'I'.code.toByte()) return null
    val count = testReadLe16(tiff, 8)
    val tags = linkedMapOf<Int, ByteArray>()
    for (index in 0 until count) {
        val entry = 10 + index * 12
        if (entry + 12 > tiff.size) break
        tags[testReadLe16(tiff, entry)] = tiff.copyOfRange(entry, entry + 12)
    }
    return tags
}

private fun orientationOf(tiff: ByteArray): Int? = tiffTags(tiff)?.get(0x0112)?.let { testReadLe16(it, 8) }

private fun pngWithChunks(extra: List<Pair<String, ByteArray>>): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A))
    fun chunk(type: String, payload: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        out.write(testBe32(payload.size)); out.write(typeBytes); out.write(payload)
        val crc = CRC32().apply {
            update(typeBytes)
            update(payload)
        }.value.toInt()
        out.write(testBe32(crc))
    }
    chunk("IHDR", ByteArray(13))
    extra.forEach { (type, payload) -> chunk(type, payload) }
    chunk("IEND", ByteArray(0))
    return out.toByteArray()
}

private fun pngChunkPayload(png: ByteArray, type: String): ByteArray? {
    var pos = 8
    while (pos + 12 <= png.size) {
        val length = testReadBe32(png, pos)
        if (length < 0 || pos + 12 + length > png.size) return null
        if (String(png, pos + 4, 4, Charsets.US_ASCII) == type) return png.copyOfRange(pos + 8, pos + 8 + length)
        pos += 12 + length
    }
    return null
}

private fun webpBytes(exif: ByteArray?, xmp: String?): ByteArray {
    val out = ByteArrayOutputStream()
    out.write("RIFF".toByteArray(Charsets.US_ASCII))
    out.write(testLe32(0))
    out.write("WEBP".toByteArray(Charsets.US_ASCII))
    fun chunk(fourcc: String, payload: ByteArray) {
        out.write(fourcc.toByteArray(Charsets.US_ASCII))
        out.write(testLe32(payload.size))
        out.write(payload)
        if (payload.size % 2 == 1) out.write(0)
    }
    chunk("VP8X", ByteArray(10).apply { this[0] = 0x0C })
    exif?.let { chunk("EXIF", it) }
    xmp?.let { chunk("XMP ", it.toByteArray(Charsets.UTF_8)) }
    chunk("VP8 ", byteArrayOf(1, 2, 3, 4))
    val bytes = out.toByteArray()
    val riffSize = bytes.size - 8
    bytes[4] = (riffSize and 0xFF).toByte()
    bytes[5] = ((riffSize shr 8) and 0xFF).toByte()
    bytes[6] = ((riffSize shr 16) and 0xFF).toByte()
    bytes[7] = ((riffSize shr 24) and 0xFF).toByte()
    return bytes
}

private fun webpChunks(data: ByteArray): List<Pair<String, ByteArray>> {
    val chunks = mutableListOf<Pair<String, ByteArray>>()
    var pos = 12
    while (pos + 8 <= data.size) {
        val fourcc = String(data, pos, 4, Charsets.US_ASCII)
        val length = testReadLe32(data, pos + 4)
        if (length < 0 || pos + 8 + length > data.size) break
        chunks += fourcc to data.copyOfRange(pos + 8, pos + 8 + length)
        pos += 8 + length + (length and 1)
    }
    return chunks
}

private fun bytesItem(name: String, data: ByteArray, mime: String = "image/png") =
    MediaExportItem(name, mime, MediaExportKind.Image, MediaExportPayload.Bytes(data))

private fun isoBox(type: String, payload: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(testBe32(8 + payload.size))
    out.write(type.toByteArray(Charsets.US_ASCII))
    out.write(payload)
    return out.toByteArray()
}

private fun heifContainer(brand: String, metadata: ByteArray? = null): ByteArray {
    val ftypPayload = brand.toByteArray(Charsets.US_ASCII) + ByteArray(4) + brand.toByteArray(Charsets.US_ASCII)
    val out = ByteArrayOutputStream()
    out.write(isoBox("ftyp", ftypPayload))
    if (metadata != null) out.write(isoBox("mdat", metadata))
    return out.toByteArray()
}

private fun zlibCompressed(bytes: ByteArray): ByteArray {
    val deflater = java.util.zip.Deflater()
    try {
        deflater.setInput(bytes)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(512)
        while (!deflater.finished()) {
            val count = deflater.deflate(buffer)
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    } finally {
        deflater.end()
    }
}

private fun hexString(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MediaExportTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun jpegGpsIsStrippedWhileOrientationAndIccSurvive() {
        val icc = "ICC_PROFILE\u0000ICC_SECRET_TEST".toByteArray(Charsets.US_ASCII)
        val original = jpegBytes(
            tiffWithGps(),
            icc = icc,
            xmp = "http://ns.adobe.com/xap/1.0/\u0000<x:xmpmeta exif:GPSLatitude=\"10,20\"/>",
        )
        val result = MediaMetadataSanitizer.sanitize(original, "image/jpeg", ExportMetadataPolicy.Sanitized)
        assertTrue(result.changed)
        assertEquals("image/jpeg", result.mime)
        val cleaned = requireNotNull(result.bytes)
        val text = String(cleaned, Charsets.ISO_8859_1)
        assertFalse(text.contains("SECRET_GPS_TEST"))
        assertFalse(text.contains("GPSLatitude"))
        assertTrue(text.contains("ICC_SECRET_TEST"))
        val tiff = requireNotNull(jpegExifTiff(cleaned))
        val tags = requireNotNull(tiffTags(tiff))
        assertEquals(6, orientationOf(tiff))
        assertFalse(tags.containsKey(0x8825))
        assertFalse(tags.containsKey(0x010E))
    }

    @Test
    fun jpegWithoutGpsIsLeftUntouched() {
        val original = jpegBytes(tiffWithoutGps(orientation = 3))
        val result = MediaMetadataSanitizer.sanitize(original, "image/jpeg", ExportMetadataPolicy.Sanitized)
        assertFalse(result.changed)
        assertNull(result.bytes)
        assertEquals(3, orientationOf(requireNotNull(jpegExifTiff(original))))
    }

    @Test
    fun pngExifAndTextGpsAreStripped() {
        val original = pngWithChunks(
            listOf(
                "eXIf" to tiffWithGps(),
                "tEXt" to "Location\u0000gpslatitude=10".toByteArray(Charsets.ISO_8859_1),
            ),
        )
        val result = MediaMetadataSanitizer.sanitize(original, "image/png", ExportMetadataPolicy.Sanitized)
        assertTrue(result.changed)
        val cleaned = requireNotNull(result.bytes)
        val text = String(cleaned, Charsets.ISO_8859_1)
        assertFalse(text.contains("SECRET_GPS_TEST"))
        assertFalse(text.contains("gpslatitude"))
        val tiff = requireNotNull(pngChunkPayload(cleaned, "eXIf"))
        assertEquals(6, orientationOf(tiff))
        assertFalse(requireNotNull(tiffTags(tiff)).containsKey(0x8825))
    }

    @Test
    fun webpExifGpsIsStrippedAndFlagsUpdated() {
        val original = webpBytes(tiffWithGps(), "http://ns.adobe.com/xap/1.0/\u0000exif:GPSLatitude=10")
        val result = MediaMetadataSanitizer.sanitize(original, "image/webp", ExportMetadataPolicy.Sanitized)
        assertTrue(result.changed)
        val cleaned = requireNotNull(result.bytes)
        assertEquals(cleaned.size - 8, testReadLe32(cleaned, 4))
        val chunks = webpChunks(cleaned)
        assertFalse(chunks.any { it.first == "XMP " })
        val exif = requireNotNull(chunks.firstOrNull { it.first == "EXIF" }?.second)
        assertEquals(6, orientationOf(exif))
        assertFalse(requireNotNull(tiffTags(exif)).containsKey(0x8825))
        assertFalse(String(cleaned, Charsets.ISO_8859_1).contains("SECRET_GPS_TEST"))
        val vp8x = requireNotNull(chunks.firstOrNull { it.first == "VP8X" }?.second)
        assertEquals(0, vp8x[0].toInt() and 0x04)
        assertTrue(vp8x[0].toInt() and 0x08 != 0)
    }

    @Test
    fun heicAndAvifWithoutGpsAreUntouchedAndWithGpsAreNeverLeaked() {
        val heic = heifContainer("heic")
        assertEquals("image/heic", MediaMimeSniff.sniff(heic, "x.heic"))
        val cleanHeic = MediaMetadataSanitizer.sanitize(heic, "image/heic", ExportMetadataPolicy.Sanitized)
        assertNull(cleanHeic.bytes)
        assertFalse(cleanHeic.changed)
        assertEquals("image/heic", cleanHeic.mime)

        val avif = heifContainer("avif")
        assertEquals("image/avif", MediaMimeSniff.sniff(avif, null))
        val cleanAvif = MediaMetadataSanitizer.sanitize(avif, "image/avif", ExportMetadataPolicy.Sanitized)
        assertNull(cleanAvif.bytes)
        assertFalse(cleanAvif.changed)
        assertEquals("image/avif", cleanAvif.mime)

        val gpsHeic = heifContainer("heic", "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) + tiffWithGps())
        assertEquals(
            MediaExportError.MetadataUnsupported,
            runCatching { MediaMetadataSanitizer.sanitize(gpsHeic, "image/heic", ExportMetadataPolicy.Sanitized) }.exceptionOrNull(),
        )
        val gpsAvif = heifContainer("avif", "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) + tiffWithGps())
        assertEquals(
            MediaExportError.MetadataUnsupported,
            runCatching { MediaMetadataSanitizer.sanitize(gpsAvif, "image/avif", ExportMetadataPolicy.Sanitized) }.exceptionOrNull(),
        )
        val original = MediaMetadataSanitizer.sanitize(gpsAvif, "image/avif", ExportMetadataPolicy.OriginalWithMetadata)
        assertNull(original.bytes)
        assertFalse(original.changed)
        assertEquals("image/avif", original.mime)
    }

    @Test
    fun tiffGpsIsNeverPassedThroughAndCleanTiffIsUntouched() {
        val clean = tiffWithoutGps(orientation = 6)
        assertEquals("image/tiff", MediaMimeSniff.sniff(clean, null))
        assertEquals("image/tiff", MediaMimeSniff.sniff(byteArrayOf('M'.code.toByte(), 'M'.code.toByte(), 0, 42), null))
        val untouched = MediaMetadataSanitizer.sanitize(clean, "image/tiff", ExportMetadataPolicy.Sanitized)
        assertFalse(untouched.changed)
        assertNull(untouched.bytes)
        assertEquals("image/tiff", untouched.mime)

        val gps = tiffWithGps()
        assertEquals(
            MediaExportError.MetadataUnsupported,
            runCatching { MediaMetadataSanitizer.sanitize(gps, "image/tiff", ExportMetadataPolicy.Sanitized) }.exceptionOrNull(),
        )
        val original = MediaMetadataSanitizer.sanitize(gps, "image/tiff", ExportMetadataPolicy.OriginalWithMetadata)
        assertNull(original.bytes)
        assertFalse(original.changed)
        assertEquals("image/tiff", original.mime)
    }

    @Test
    fun pngCompressedAndRawProfileGpsAreRemovedWhileIccSurvives() {
        val icc = "ICC_PROFILE\u0000ICC_SECRET_TEST".toByteArray(Charsets.ISO_8859_1)
        val rawProfileTiff = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) + tiffWithGps()
        val rawProfileText = "\nexif\n${rawProfileTiff.size}\n${hexString(rawProfileTiff)}"
        val original = pngWithChunks(
            listOf(
                "iCCP" to icc,
                "tEXt" to ("Raw profile type exif\u0000$rawProfileText").toByteArray(Charsets.ISO_8859_1),
                "tEXt" to "Author\u0000Alice".toByteArray(Charsets.ISO_8859_1),
                "zTXt" to (
                    "Comment\u0000\u0000".toByteArray(Charsets.ISO_8859_1) +
                        zlibCompressed("gpslatitude=10".toByteArray(Charsets.ISO_8859_1))
                    ),
                "iTXt" to (
                    "Note\u0000\u0001\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1) +
                        zlibCompressed("GPSLongitude=20".toByteArray(Charsets.ISO_8859_1))
                    ),
            ),
        )
        val result = MediaMetadataSanitizer.sanitize(original, "image/png", ExportMetadataPolicy.Sanitized)
        assertTrue(result.changed)
        val cleaned = requireNotNull(result.bytes)
        val text = String(cleaned, Charsets.ISO_8859_1)
        assertTrue(text.contains("ICC_SECRET_TEST"))
        assertTrue(text.contains("Author"))
        assertFalse(text.contains("Raw profile"))
        assertFalse(text.contains("gpslatitude"))
        assertFalse(text.contains(hexString("SECRET_GPS_TEST".toByteArray(Charsets.US_ASCII))))
        assertNull(pngChunkPayload(cleaned, "zTXt"))
        assertNull(pngChunkPayload(cleaned, "iTXt"))
        val exif = requireNotNull(pngChunkPayload(cleaned, "eXIf"))
        assertEquals(6, orientationOf(exif))
        assertFalse(requireNotNull(tiffTags(exif)).containsKey(0x8825))
    }

    @Test
    fun preparerKeepsOriginalsIdenticalWhenNoSanitizingIsNeeded() = runTest {
        val png = pngWithChunks(emptyList())
        val sanitized = MediaExportPreparer.prepare(
            MediaExportItem("photo.png", "image/png", MediaExportKind.Image, MediaExportPayload.Bytes(png)),
            ExportMetadataPolicy.Sanitized,
        )
        assertArrayEquals(png, sanitized.bytes)
        assertEquals("photo.png", sanitized.name)
        assertEquals("image/png", sanitized.mime)

        val gif = "GIF89a1234".toByteArray(Charsets.US_ASCII)
        val gifPrepared = MediaExportPreparer.prepare(
            MediaExportItem("anim.gif", "image/gif", MediaExportKind.Image, MediaExportPayload.Bytes(gif)),
            ExportMetadataPolicy.Sanitized,
        )
        assertArrayEquals(gif, gifPrepared.bytes)

        val heic = heifContainer("heic")
        val heicPrepared = MediaExportPreparer.prepare(
            MediaExportItem("photo.heic", "image/heic", MediaExportKind.Image, MediaExportPayload.Bytes(heic)),
            ExportMetadataPolicy.Sanitized,
        )
        assertArrayEquals(heic, heicPrepared.bytes)
        assertEquals("photo.heic", heicPrepared.name)
        assertEquals("image/heic", heicPrepared.mime)

        val jpegGps = jpegBytes(tiffWithGps())
        val original = MediaExportPreparer.prepare(
            MediaExportItem("photo.jpg", "image/jpeg", MediaExportKind.Image, MediaExportPayload.Bytes(jpegGps)),
            ExportMetadataPolicy.OriginalWithMetadata,
        )
        assertArrayEquals(jpegGps, original.bytes)

        val cleaned = MediaExportPreparer.prepare(
            MediaExportItem("photo.jpg", "image/jpeg", MediaExportKind.Image, MediaExportPayload.Bytes(jpegGps)),
            ExportMetadataPolicy.Sanitized,
        )
        val cleanedBytes = requireNotNull(cleaned.bytes)
        assertFalse(cleanedBytes.contentEquals(jpegGps))
        assertFalse(String(cleanedBytes, Charsets.ISO_8859_1).contains("SECRET_GPS_TEST"))
    }

    @Test
    fun namingAndMimeSniffFollowTheExportRules() {
        assertEquals("photo.jpg", MediaExportNaming.withExtension("photo", "image/jpeg"))
        assertEquals("photo.jpg", MediaExportNaming.withExtension("photo.png", "image/jpeg"))
        assertEquals("photo (2).png", MediaExportNaming.uniqueName("photo.png") { it == "photo.png" })
        assertEquals("photo.png", MediaExportNaming.uniqueName("photo.png") { false })
        assertEquals("photo.jpg", MediaExportNaming.replaceExtension("photo.heic", "image/jpeg"))
        assertEquals("Image", MediaExportNaming.defaultBase(MediaExportKind.Image))
        assertEquals("png", MediaExportNaming.extensionForMime("image/png"))
        assertEquals("image/jpeg", MediaMimeSniff.sniff(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0), null))
        assertEquals(
            "image/png",
            MediaMimeSniff.sniff(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A), null),
        )
        assertEquals("image/gif", MediaMimeSniff.sniff("GIF89a....".toByteArray(Charsets.US_ASCII), null))
        assertEquals("image/webp", MediaMimeSniff.sniff("RIFF0000WEBP".toByteArray(Charsets.US_ASCII), null))
        assertEquals("application/pdf", MediaMimeSniff.sniff("%PDF-1.7".toByteArray(Charsets.US_ASCII), null))
        assertEquals("image/svg+xml", MediaMimeSniff.sniff("<svg xmlns=\"x\"/>".toByteArray(Charsets.US_ASCII), null))
        assertEquals("image/jpeg", MediaMimeSniff.sniff(byteArrayOf(1), "photo.jpg"))
        assertNull(MediaMimeSniff.sniff(byteArrayOf(1), "photo.unknown"))
    }

    @Test
    fun concurrentSharesStageInSeparateDirectoriesAndExpireOldOnes() = runTest {
        val root = temporaryDirectory("media-share-stage")
        val legacy = temporaryDirectory("media-share-legacy").apply { mkdirs() }
        try {
            val old = File(root, "old-op").apply { mkdirs(); File(this, "stale.png").writeBytes(byteArrayOf(1)) }
            old.setLastModified(0L)
            val legacyOld = File(legacy, "old-movie").apply { mkdirs(); File(this, "a.mp4").writeBytes(byteArrayOf(2)) }
            legacyOld.setLastModified(0L)
            val stager = MediaShareStager(
                root = root,
                uriForFile = { Uri.fromFile(it) },
                openInput = { null },
                clock = { 10_000L },
                ttlMillis = 5_000L,
                legacyRoot = legacy,
            )
            val png = pngWithChunks(emptyList())
            val first = async { stager.stage(listOf(bytesItem("Photo.png", png), bytesItem("Photo.png", png)), ExportMetadataPolicy.Sanitized) }
            val second = async { stager.stage(listOf(bytesItem("Other.png", png)), ExportMetadataPolicy.Sanitized) }
            val a = first.await()
            val b = second.await()
            assertTrue(a.directory != b.directory)
            assertTrue(a.directory.isDirectory && b.directory.isDirectory)
            assertFalse(old.exists())
            assertFalse(legacyOld.exists())
            assertEquals(setOf("Photo.png", "Photo (2).png"), a.directory.list()!!.toSet())
            assertEquals(2, a.uris.size)
            assertArrayEquals(png, File(a.directory, "Photo.png").readBytes())
            assertEquals(Uri.fromFile(File(a.directory, "Photo.png")), a.uris.first())
        } finally {
            root.deleteRecursively()
            legacy.deleteRecursively()
        }
    }

    @Test
    fun stagingFailureRemovesOnlyItsDirectory() = runTest {
        val root = temporaryDirectory("media-share-fail")
        try {
            val stager = MediaShareStager(root, { Uri.fromFile(it) }, { null })
            val item = MediaExportItem(
                "x.png",
                "image/png",
                MediaExportKind.Image,
                payload = MediaExportPayload.LocalUri(Uri.parse("content://fixture/missing")),
            )
            assertNotNull(runCatching { stager.stage(listOf(item), ExportMetadataPolicy.Sanitized) }.exceptionOrNull())
            assertTrue(root.listFiles().orEmpty().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun shareIntentsCarryEveryUriWithReadGrant() {
        val uriA = Uri.parse("content://ai.opencode.media.files/media-share/a/Photo.jpg")
        val uriB = Uri.parse("content://ai.opencode.media.files/media-share/a/Other.png")
        val resolver = RuntimeEnvironment.getApplication().contentResolver

        val single = MediaShareIntents.build(listOf(uriA), listOf("image/jpeg"), resolver)
        assertEquals(Intent.ACTION_SEND, single.action)
        assertEquals("image/jpeg", single.type)
        assertEquals(uriA, IntentCompat.getParcelableExtra(single, Intent.EXTRA_STREAM, Uri::class.java))
        assertEquals(1, single.clipData?.itemCount)
        assertEquals(uriA, single.clipData?.getItemAt(0)?.uri)
        assertTrue(single.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertNull(single.getStringArrayExtra(Intent.EXTRA_MIME_TYPES))

        val multiple = MediaShareIntents.build(listOf(uriA, uriB), listOf("image/jpeg", "image/png"))
        assertEquals(Intent.ACTION_SEND_MULTIPLE, multiple.action)
        assertEquals("image/*", multiple.type)
        assertEquals(
            listOf(uriA, uriB),
            IntentCompat.getParcelableArrayListExtra(multiple, Intent.EXTRA_STREAM, Uri::class.java),
        )
        assertEquals(listOf("image/jpeg", "image/png"), multiple.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toList())
        assertEquals(2, multiple.clipData?.itemCount)
        assertEquals(uriB, multiple.clipData?.getItemAt(1)?.uri)

        val mixed = MediaShareIntents.build(listOf(uriA, uriB), listOf("image/jpeg", "video/mp4"))
        assertEquals("*/*", mixed.type)
        assertEquals(listOf("image/jpeg", "video/mp4"), mixed.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toList())

        assertEquals(
            MediaExportError.TooMany,
            runCatching {
                MediaShareIntents.build(List(MAX_SHARE_ITEMS + 1) { uriA }, List(MAX_SHARE_ITEMS + 1) { "image/jpeg" })
            }.exceptionOrNull(),
        )
    }

    @Test
    fun shareSenderMapsFailuresCleansUpAndRefusesTooMany() = runTest {
        val root = temporaryDirectory("media-share-sender")
        val png = pngWithChunks(emptyList())
        val item = bytesItem("Photo.png", png)
        try {
            fun sender(fail: Throwable?): Pair<MediaShareSender, Locked<Intent?>> {
                val started = Locked<Intent?>(null)
                val stager = MediaShareStager(root, { Uri.fromFile(it) }, { null })
                return MediaShareSender(
                    stager = stager,
                    start = { intent ->
                        if (fail != null) throw fail
                        started.set(intent)
                    },
                ) to started
            }

            val (noApp, _) = sender(ActivityNotFoundException())
            assertEquals(
                MediaExportError.NoApp,
                runCatching { noApp.share(listOf(item), ExportMetadataPolicy.OriginalWithMetadata) }.exceptionOrNull(),
            )
            assertTrue(root.listFiles().orEmpty().isEmpty())

            val (tooLarge, _) = sender(TransactionTooLargeException())
            assertEquals(
                MediaExportError.TooLarge,
                runCatching { tooLarge.share(listOf(item), ExportMetadataPolicy.OriginalWithMetadata) }.exceptionOrNull(),
            )
            assertTrue(root.listFiles().orEmpty().isEmpty())

            val (wrappedTooLarge, _) = sender(RuntimeException("Failure from system", TransactionTooLargeException()))
            assertEquals(
                MediaExportError.TooLarge,
                runCatching { wrappedTooLarge.share(listOf(item), ExportMetadataPolicy.OriginalWithMetadata) }.exceptionOrNull(),
            )
            assertTrue(root.listFiles().orEmpty().isEmpty())

            val (ok, started) = sender(null)
            ok.share(listOf(item), ExportMetadataPolicy.OriginalWithMetadata)
            val chooser = requireNotNull(started.current)
            assertEquals(Intent.ACTION_CHOOSER, chooser.action)
            assertTrue(chooser.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
            assertTrue(chooser.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            val inner = IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java)
            assertEquals(Intent.ACTION_SEND, inner?.action)
            assertEquals(1, root.listFiles().orEmpty().count { it.isDirectory })

            val (never, neverStarted) = sender(null)
            assertEquals(
                MediaExportError.TooMany,
                runCatching {
                    never.share(List(MAX_SHARE_ITEMS + 1) { item }, ExportMetadataPolicy.Sanitized)
                }.exceptionOrNull(),
            )
            assertNull(neverStarted.current)
            assertEquals(1, root.listFiles().orEmpty().count { it.isDirectory })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun mediaStoreSaverUsesPendingRollbackAndCollectionPaths() = runTest {
        val uri = Uri.parse("content://media/external/images/media/42")
        val inserted = mutableListOf<Pair<Uri, ContentValues>>()
        val updated = mutableListOf<Pair<Uri, ContentValues>>()
        val deleted = mutableListOf<Uri>()
        val output = ByteArrayOutputStream()
        val saver = MediaStoreSaver(
            insert = { collection, values -> inserted += collection to values; uri },
            update = { target, values -> updated += target to values },
            delete = { target -> deleted += target },
            openOutput = { output },
            openInput = { null },
            exists = { _, name, _ -> name == "Photo.png" },
        )
        val bytes = byteArrayOf(1, 2, 3, 4)
        saver.save(PreparedExport(bytes = bytes, name = "Photo.png", mime = "image/png", kind = MediaExportKind.Image))
        assertEquals(1, inserted.size)
        val (collection, values) = inserted.single()
        assertEquals(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), collection)
        assertEquals("Photo (2).png", values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME))
        assertEquals("image/png", values.getAsString(MediaStore.MediaColumns.MIME_TYPE))
        assertEquals("Pictures/OpenCode", values.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))
        assertEquals(1, values.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        assertArrayEquals(bytes, output.toByteArray())
        assertEquals(0, updated.single().second.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        assertTrue(deleted.isEmpty())

        inserted.clear()
        updated.clear()
        deleted.clear()
        val failing = MediaStoreSaver(
            insert = { extraCollection, extraValues -> inserted += extraCollection to extraValues; uri },
            update = { target, extraValues -> updated += target to extraValues },
            delete = { target -> deleted += target },
            openOutput = { null },
            openInput = { null },
            exists = { _, _, _ -> false },
        )
        val failure = runCatching {
            failing.save(PreparedExport(bytes = bytes, name = "Video.mp4", mime = "video/mp4", kind = MediaExportKind.Video))
        }.exceptionOrNull()
        assertTrue(failure is MediaExportError)
        assertEquals(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), inserted.single().first)
        assertEquals("Movies/OpenCode", inserted.single().second.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))
        assertEquals(listOf(uri), deleted)
        assertTrue(updated.isEmpty())

        val sourceOutput = ByteArrayOutputStream()
        val fromUri = MediaStoreSaver(
            insert = { _, _ -> uri },
            update = { _, _ -> },
            delete = {},
            openOutput = { sourceOutput },
            openInput = { ByteArrayInputStream(byteArrayOf(9, 8, 7)) },
            exists = { _, _, _ -> false },
        )
        fromUri.save(
            PreparedExport(
                sourceUri = Uri.parse("content://fixture/source"),
                name = "Clip.mp4",
                mime = "video/mp4",
                kind = MediaExportKind.Video,
            ),
        )
        assertArrayEquals(byteArrayOf(9, 8, 7), sourceOutput.toByteArray())

        val denied = MediaStoreSaver(
            insert = { _, _ -> throw SecurityException("no access") },
            update = { _, _ -> },
            delete = {},
            openOutput = { null },
            openInput = { null },
            exists = { _, _, _ -> false },
        )
        assertEquals(
            MediaExportError.Denied,
            runCatching {
                denied.save(PreparedExport(bytes = bytes, name = "a.png", mime = "image/png", kind = MediaExportKind.Image))
            }.exceptionOrNull(),
        )
    }

    @Test
    fun imageClipAndCopyPathForDescribeWhatIsCopied() {
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val uri = Uri.parse("content://ai.opencode.media.files/media-share/op/Photo.jpg")
        val clip = imageClip(resolver, "Photo.jpg", uri)
        assertEquals("Photo.jpg", clip.description.label)
        assertEquals(uri, clip.getItemAt(0).uri)

        val destination = AgentFileDestination(AgentFileReference(path = "shots/diagram.png"), "/workspace")
        assertEquals(
            File("/workspace/shots/diagram.png").absolutePath,
            MediaExportSupport.copyPathFor(TranscriptImagePreview.Page(destination)),
        )
        assertEquals(
            "media:abc",
            MediaExportSupport.copyPathFor(TranscriptImagePreview.Page("media", stubBitmap(), "x", mediaHash = "abc")),
        )
        assertNull(MediaExportSupport.copyPathFor(TranscriptImagePreview.Page("inline", stubBitmap(), "Photo")))
    }

    @Test
    fun mediaExportManifestAddsNoStoragePermissions() {
        val manifest = findModuleFile("feature/media/src/main/AndroidManifest.xml", "src/main/AndroidManifest.xml")
        val text = manifest.readText()
        listOf(
            "READ_EXTERNAL_STORAGE",
            "WRITE_EXTERNAL_STORAGE",
            "READ_MEDIA_IMAGES",
            "READ_MEDIA_VIDEO",
            "READ_MEDIA_VISUAL_USER_SELECTED",
            "ACCESS_MEDIA_LOCATION",
            "MANAGE_EXTERNAL_STORAGE",
        ).forEach { permission -> assertFalse("unexpected $permission", text.contains(permission)) }
        val declared = Regex("""<uses-permission\s+android:name="([^"]+)"""").findAll(text).map { it.groupValues[1] }.toList()
        assertEquals(listOf("android.permission.RUN_USER_INITIATED_JOBS"), declared)
    }

    private fun findModuleFile(projectPath: String, modulePath: String): File {
        var directory: File? = File(System.getProperty("user.dir")!!).absoluteFile
        while (directory != null) {
            val projected = File(directory, projectPath)
            if (projected.isFile) return projected
            val local = File(directory, modulePath)
            if (directory.name == "media" && local.isFile) return local
            directory = directory.parentFile
        }
        throw AssertionError("Couldn't find $projectPath above ${System.getProperty("user.dir")}")
    }
}
