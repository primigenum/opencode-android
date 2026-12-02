package ai.opencode.feature.transcript.markdown

import ai.opencode.feature.transcript.SessionLinkTarget
import ai.opencode.server.model.SessionLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `String($0.text.characters)` → [InlineText.text]. */
class ComposerSessionMentionTests {
    private fun mentionID(seed: String) = "ses_" + seed + "0".repeat(26 - seed.length)

    @Test
    fun sentSessionTokensRenderAsSessionLinks() {
        val id = mentionID("DrawerPolish")
        assertNull(SessionLink.marked(plain = "No mentions here"))
        val marked = SessionLink.marked(plain = "Ask @session:$id now")
        assertEquals(listOf(id), marked?.let { SessionLink.ids(it) })
        val presented = marked?.let { SessionLinkText.present(it, targets = mapOf(id to SessionLinkTarget.Session(title = "Drawer Polish", parentID = null))) }
        val shown = presented?.text?.text ?: ""
        assertEquals(listOf(id), presented?.ids)
        assertTrue(shown, shown.startsWith("Ask ") && shown.endsWith(" now"))
        assertTrue("The chip shows the session's title", shown.contains("Drawer\u00A0Polish"))
        assertFalse("The token itself never shows", shown.contains("@session:"))
        // The token holds `s_`, so Markdown's no-link fast path still takes the full scan.
        assertTrue(SessionLink.mayRenderID("Ask @session:$id now"))
        val markdown = SessionLink.mark(InlineText.plain("Ask @session:$id now"), markdown = "Ask @session:$id now")
        assertEquals(listOf(id), SessionLink.ids(markdown))
    }

    @Test
    fun sentURLsRenderAsLinksBesideSessionMentions() {
        val id = mentionID("Url")
        val text = "Open https://example.com/a?b=c, then ask @session:$id."
        val marked = SessionLink.marked(plain = text)!!
        assertEquals(text, marked.text)
        assertEquals(listOf(id), SessionLink.ids(marked))
        assertEquals(
            listOf(
                "https://example.com/a?b=c" to "https://example.com/a?b=c",
                "@session:$id" to SessionLink.url(id),
            ),
            marked.runs.filter { it.link != null }.map { it.text to it.link },
        )
        // A sentence's punctuation and an unbalanced ")" stay outside the link.
        val trimmed = SessionLink.marked(plain = "See https://example.com/x_(y)).")!!
        val linked = trimmed.runs.first { it.link != null }
        assertEquals("https://example.com/x_(y)", linked.text)
        assertEquals("https://example.com/x_(y)", linked.link)
        assertEquals(text, SessionLink.marked(plain = text)!!.text)
        assertNull(SessionLink.marked(plain = "No links here"))
        assertNull(SessionLink.marked(plain = "http://"))
    }

    @Test
    fun aSessionIDInsideAURLStaysPartOfTheURL() {
        val id = mentionID("Query")
        val url = "https://example.com/?q=ses_$id"
        val marked = SessionLink.marked(plain = url)!!
        assertEquals(emptyList<String>(), SessionLink.ids(marked))
        assertEquals(url, marked.runs.single().link)
    }
}
