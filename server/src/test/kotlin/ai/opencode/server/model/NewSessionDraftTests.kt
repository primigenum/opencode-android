package ai.opencode.server.model

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.live.directoryListing
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class NewSessionDraftTests {
    @get:Rule val isolation = TestIsolationRule()

    private val projects = (1..7).map { OpenCodeProject(id = "p$it", name = "project-$it", directory = "/srv/code/project-$it") }

    @Test
    fun aFolderThatIsAKnownProjectChoosesThatProject() {
        assertEquals(projects[2], OpenCodeProject.folder("/srv/code/project-3", projects))
        assertEquals("/", OpenCodeProject.folder("/", projects).name)
    }

    // Listings

    @Test
    fun listedEntriesResolveAgainstTheServersLocation() {
        // What V2 answered for `?path=/Users` from a server whose default location is /Users/kit.
        val listing = directoryListing(
            location = "/Users/kit", path = "/Users",
            entries = listOf("../Shared/" to "directory", "./" to "directory", "../.localized" to "file", "../.hidden/" to "directory"),
        )
        assertEquals("/Users", listing.directory)
        assertEquals("By name, hidden folders last, no files", listOf("/Users/kit", "/Users/Shared", "/Users/.hidden"), listing.folders)
        val home = directoryListing(location = "/Users/kit", path = null, entries = listOf("code/" to "directory", "Desktop/" to "directory"))
        assertEquals("/Users/kit", home.directory)
        assertEquals(listOf("/Users/kit/code", "/Users/kit/Desktop"), home.folders)
        val numeric = directoryListing(
            location = "/Users/kit", path = null,
            entries = listOf("dir 10/" to "directory", "dir 2/" to "directory", "dir 02/" to "directory"),
        )
        assertEquals(listOf("/Users/kit/dir 2", "/Users/kit/dir 02", "/Users/kit/dir 10"), numeric.folders)
    }

    @Test
    fun listedEntriesFromAWindowsServerKeepTheirDrive() {
        // A Windows server's default location and entries use backslashes.
        val home = directoryListing(
            location = """C:\Users\logan""", path = null,
            entries = listOf("""Documents\""" to "directory", """AppData\""" to "directory", "NTUSER.DAT" to "file"),
        )
        assertEquals("""C:\Users\logan""", home.directory)
        assertEquals(listOf("""C:\Users\logan\AppData""", """C:\Users\logan\Documents"""), home.folders)
        val documents = directoryListing(
            location = """C:\Users\logan""", path = """C:\Users\logan\Documents""",
            entries = listOf("""Documents\code\""" to "directory", """Documents\""" to "directory", """..\Public\""" to "directory"),
        )
        assertEquals("""C:\Users\logan\Documents""", documents.directory)
        assertEquals(listOf("""C:\Users\logan\Documents\code""", """C:\Users\Public"""), documents.folders)
        val share = directoryListing(location = """\\nas\share""", path = null, entries = listOf("""repo\""" to "directory"))
        assertEquals("""\\nas\share""", share.directory)
        assertEquals(listOf("""\\nas\share\repo"""), share.folders)
    }
}
