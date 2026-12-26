package ai.opencode.feature.media

import ai.opencode.core.testing.TestIsolationRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class DiffDocumentTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun unifiedPatchParsesRowsCountsAndLineNumbers() {
        val patch = """
            diff --git a/src/A.kt b/src/A.kt
            index 1111111..2222222 100644
            --- a/src/A.kt
            +++ b/src/A.kt
            @@ -10,4 +10,5 @@
             context
            -removed
            +added one
            +added two
             tail
        """.trimIndent()
        val document = DiffDocument.parse(patch)
        assertEquals(2, document.added)
        assertEquals(1, document.removed)
        assertNull(document.notice)
        assertEquals(
            listOf(
                DiffPreviewLines.Kind.Hunk,
                DiffPreviewLines.Kind.Context,
                DiffPreviewLines.Kind.Removed,
                DiffPreviewLines.Kind.Added,
                DiffPreviewLines.Kind.Added,
                DiffPreviewLines.Kind.Context,
            ),
            document.rows.map { it.kind },
        )
        val context = document.rows[1]
        assertEquals("context", context.text)
        assertEquals(10, context.oldLine)
        assertEquals(10, context.newLine)
        val removed = document.rows[2]
        assertEquals("removed", removed.text)
        assertEquals(11, removed.oldLine)
        assertNull(removed.newLine)
        val addedOne = document.rows[3]
        assertEquals("added one", addedOne.text)
        assertNull(addedOne.oldLine)
        assertEquals(11, addedOne.newLine)
        assertEquals(12, document.rows[4].newLine)
        assertEquals(12, document.rows[5].oldLine)
        assertEquals(13, document.rows[5].newLine)
    }

    @Test
    fun crlfAndHeaderlessPatchesReadWithoutHeaders() {
        val crlf = DiffDocument.parse("--- a.txt\r\n+++ b.txt\r\n@@ -1 +1 @@\r\n-old\r\n+new\r\n")
        assertEquals(1, crlf.added)
        assertEquals(1, crlf.removed)
        assertEquals(listOf("old", "new"), crlf.rows.filter { it.kind != DiffPreviewLines.Kind.Hunk }.map { it.text })
        assertTrue(crlf.rows.none { it.text.contains('\r') })

        val headerless = DiffDocument.parse("+one\n-two\n ctx\n")
        assertEquals(1, headerless.added)
        assertEquals(1, headerless.removed)
        assertEquals(listOf(DiffPreviewLines.Kind.Added, DiffPreviewLines.Kind.Removed, DiffPreviewLines.Kind.Context), headerless.rows.map { it.kind })
        assertEquals(1, headerless.rows[0].newLine)
        assertEquals(1, headerless.rows[1].oldLine)
        assertEquals(2, headerless.rows[2].oldLine)
        assertEquals(2, headerless.rows[2].newLine)
    }

    @Test
    fun emptyAndBinaryPatchesHaveNoRowsAndDontCrash() {
        val empty = DiffDocument.parse("")
        assertTrue(empty.isEmpty)
        assertEquals(0, empty.added)
        assertEquals(0, empty.removed)
        assertNull(empty.notice)

        val headersOnly = DiffDocument.parse("diff --git a/a b/a\nindex 1..2 100644\n")
        assertTrue(headersOnly.isEmpty)
        assertEquals(0, headersOnly.added)

        val binary = DiffDocument.parse("Binary files a/photo.png and b/photo.png differ\n")
        assertTrue(binary.isEmpty)
        assertEquals("Binary files a/photo.png and b/photo.png differ", binary.notice)

        val gitBinary = DiffDocument.parse("GIT binary patch\nliteral 3\nKcmZQzU|?Vb00RI3\n")
        assertTrue(gitBinary.isEmpty)
        assertEquals("GIT binary patch", gitBinary.notice)
    }

    @Test
    fun multipleHunksAndTruncatedPatchesKeepTheirOwnLineNumbers() {
        val patch = """
            @@ -1,2 +1,2 @@
             a
            -b
            +c
            @@ -20,2 +20,2 @@
             d
            -e
            +f
        """.trimIndent()
        val document = DiffDocument.parse(patch)
        assertEquals(2, document.added)
        assertEquals(2, document.removed)
        val changed = document.rows.filter { it.kind != DiffPreviewLines.Kind.Hunk }
        assertEquals(listOf(1, 2, 2, 20, 21, 21), changed.map { it.newLine ?: it.oldLine })
        assertEquals(2, document.rows.count { it.kind == DiffPreviewLines.Kind.Hunk })

        val truncated = DiffDocument.parse("@@ -1,5 +1,5 @@\n keep\n+only addition")
        assertEquals(1, truncated.added)
        assertEquals(0, truncated.removed)
        assertEquals(3, truncated.rows.size)
        assertEquals(2, truncated.rows.last().newLine)
    }

    @Test
    fun longLinesAndEmptyContentSurviveParsing() {
        val long = "x".repeat(10_000)
        val document = DiffDocument.parse("@@ -1,3 +1,3 @@\n-$long\n+$long!\n \n tail\n")
        assertEquals(1, document.added)
        assertEquals(1, document.removed)
        assertEquals(long, document.rows[1].text)
        assertEquals("$long!", document.rows[2].text)
        assertEquals("", document.rows[3].text)
        assertEquals(DiffPreviewLines.Kind.Context, document.rows[3].kind)
        assertEquals("tail", document.rows[4].text)
    }

    @Test
    fun splitRowsPairBlocksAndKeepContextInBothColumns() {
        val document = DiffDocument.parse(
            """
            @@ -1,5 +1,4 @@
             ctx
            -old1
            -old2
            +new1
             ctx2
            +extra
            """.trimIndent(),
        )
        val split = document.splitRows()
        assertEquals(6, split.size)
        assertTrue(split[0] is DiffDocument.SplitRow.Hunk)
        val first = split[1] as DiffDocument.SplitRow.Lines
        assertEquals(DiffDocument.SplitCell(1, 1, DiffPreviewLines.Kind.Context, "ctx"), first.left)
        assertEquals(DiffDocument.SplitCell(1, 1, DiffPreviewLines.Kind.Context, "ctx"), first.right)

        val pair = split[2] as DiffDocument.SplitRow.Lines
        assertEquals(DiffDocument.SplitCell(2, 2, DiffPreviewLines.Kind.Removed, "old1"), pair.left)
        assertEquals(DiffDocument.SplitCell(4, 2, DiffPreviewLines.Kind.Added, "new1"), pair.right)

        val removedOnly = split[3] as DiffDocument.SplitRow.Lines
        assertEquals(DiffDocument.SplitCell(3, 3, DiffPreviewLines.Kind.Removed, "old2"), removedOnly.left)
        assertNull(removedOnly.right)

        val context2 = split[4] as DiffDocument.SplitRow.Lines
        assertEquals(DiffDocument.SplitCell(5, 4, DiffPreviewLines.Kind.Context, "ctx2"), context2.left)
        assertEquals(DiffDocument.SplitCell(5, 3, DiffPreviewLines.Kind.Context, "ctx2"), context2.right)

        val addedOnly = split[5] as DiffDocument.SplitRow.Lines
        assertNull(addedOnly.left)
        assertEquals(DiffDocument.SplitCell(6, 4, DiffPreviewLines.Kind.Added, "extra"), addedOnly.right)
    }

    @Test
    fun fromLinesAdaptsReplacementAndNumbersFromOne() {
        val lines = DiffPreviewLines.replacement("a\nb", "a\nc")
        val document = DiffDocument.fromLines(lines)
        assertEquals(1, document.added)
        assertEquals(1, document.removed)
        assertEquals(listOf(DiffPreviewLines.Kind.Context, DiffPreviewLines.Kind.Removed, DiffPreviewLines.Kind.Added), document.rows.map { it.kind })
        assertEquals(1, document.rows[0].oldLine)
        assertEquals(1, document.rows[0].newLine)
        assertEquals(2, document.rows[1].oldLine)
        assertEquals(2, document.rows[2].newLine)
        assertEquals("a.txt:1-2\n a\n-b\n+c", document.quoteText("a.txt", 0..2))
    }

    @Test
    fun searchIsCaseInsensitiveCountsEveryMatchAndWrapsNavigation() {
        val document = DiffDocument.parse(" Foo foo\n+FOO\n+bar\n")
        val matches = DiffSearch.matches(document, "foo")
        assertEquals(
            listOf(
                DiffSearch.Match(0, 0, 3),
                DiffSearch.Match(0, 4, 7),
                DiffSearch.Match(1, 0, 3),
            ),
            matches,
        )
        assertEquals(listOf(DiffSearch.Match(0, 0, 3), DiffSearch.Match(0, 4, 7)), DiffSearch.matches(document, "foo", limit = 1))
        assertTrue(DiffSearch.matches(document, "").isEmpty())
        assertTrue(DiffSearch.matches(document, "zzz").isEmpty())
        assertEquals(0, DiffSearch.next(2, 3))
        assertEquals(1, DiffSearch.next(0, 3))
        assertEquals(2, DiffSearch.previous(0, 3))
        assertEquals(1, DiffSearch.previous(2, 3))
        assertEquals(-1, DiffSearch.next(0, 0))
        assertEquals(-1, DiffSearch.previous(0, 0))
    }

    @Test
    fun quoteTextSelectsLineOrRangeAndRejectsHunksAndEmptySelections() {
        val document = DiffDocument.parse(
            """
            @@ -5,2 +5,2 @@
             keep
            -old
            +new
            """.trimIndent(),
        )
        assertNull(document.quoteText("a.txt", 0..0))
        assertNull(document.quoteText("a.txt", 1..0))
        assertNull(document.quoteText("a.txt", 10..12))
        assertEquals("a.txt:6\n+new", document.quoteText("a.txt", 3..3))
        assertEquals("a.txt:5-6\n keep\n-old\n+new", document.quoteText("a.txt", 1..3))
        assertNotNull(document.quoteText("a.txt", 2..2))
    }
}
