package com.homycdev.baton.ui.screens.session.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiffParserTest {

    @Test
    fun gitDiffWithTwoFiles() {
        val diff = """
            diff --git a/src/app.ts b/src/app.ts
            index 1234567..89abcde 100644
            --- a/src/app.ts
            +++ b/src/app.ts
            @@ -1,4 +1,5 @@ export function main() {
             import x from "x";
            -const a = 1;
            +const a = 2;
            +const b = 3;

             main();
            diff --git a/README.md b/README.md
            new file mode 100644
            --- /dev/null
            +++ b/README.md
            @@ -0,0 +1,2 @@
            +# Title
            +Hello
        """.trimIndent()
        val parsed = DiffParser.parse(diff)
        assertEquals(2, parsed.files.size)
        val app = parsed.files[0]
        assertEquals("src/app.ts", app.path)
        assertEquals(2, app.additions)
        assertEquals(1, app.deletions)
        assertEquals(DiffLineType.Hunk, app.lines[0].type)
        val del = app.lines.first { it.type == DiffLineType.Del }
        assertEquals(2, del.oldNumber)
        assertEquals("const a = 1;", del.text)
        val adds = app.lines.filter { it.type == DiffLineType.Add }
        assertEquals(listOf(2, 3), adds.map { it.newNumber })
        val lastContext = app.lines.last()
        assertEquals(DiffLineType.Context, lastContext.type)
        assertEquals(4, lastContext.oldNumber)
        assertEquals(5, lastContext.newNumber)

        val readme = parsed.files[1]
        assertEquals("README.md", readme.path)
        assertTrue(readme.isNew)
        assertEquals(2, readme.additions)
        assertEquals(4, parsed.additions)
        assertEquals(1, parsed.deletions)
    }

    @Test
    fun contentLinesThatLookLikeHeaders() {
        val diff = """
            --- a/sql/q.sql
            +++ b/sql/q.sql
            @@ -1,2 +1,2 @@
            --- old comment
            +++ new comment
             select 1;
        """.trimIndent()
        val f = DiffParser.parse(diff).files.single()
        assertEquals("sql/q.sql", f.path)
        assertEquals(1, f.additions)
        assertEquals(1, f.deletions)
        assertEquals("-- old comment", f.lines[1].text)
        assertEquals("++ new comment", f.lines[2].text)
    }

    @Test
    fun bareAgentPatch() {
        val f = DiffParser.parse("-old line\n+new line\n context").files.single()
        assertNull(f.path)
        assertEquals(listOf(DiffLineType.Del, DiffLineType.Add, DiffLineType.Context), f.lines.map { it.type })
        assertNull(f.lines[0].oldNumber)
    }

    @Test
    fun deletedAndRenamedFiles() {
        val diff = """
            diff --git a/old.txt b/old.txt
            deleted file mode 100644
            --- a/old.txt
            +++ /dev/null
            @@ -1 +0,0 @@
            -bye
            diff --git a/a.kt b/b.kt
            similarity index 90%
            rename from a.kt
            rename to b.kt
        """.trimIndent()
        val files = DiffParser.parse(diff).files
        assertEquals(2, files.size)
        assertTrue(files[0].isDeleted)
        assertEquals("old.txt", files[0].path)
        assertTrue(files[1].isRename)
        assertEquals("b.kt", files[1].path)
        assertEquals("a.kt", files[1].oldPath)
    }

    @Test
    fun noNewlineMarker() {
        val diff = "@@ -1 +1 @@\n-a\n\\ No newline at end of file\n+b\n\\ No newline at end of file\n"
        val f = DiffParser.parse(diff).files.single()
        assertEquals(
            listOf(DiffLineType.Hunk, DiffLineType.Del, DiffLineType.NoNewline, DiffLineType.Add, DiffLineType.NoNewline),
            f.lines.map { it.type },
        )
    }

    @Test
    fun emptyDiff() {
        assertTrue(DiffParser.parse("").files.isEmpty())
    }

    @Test
    fun gutterUsesNewFileNumbersOnly() {
        val diff = """
            @@ -4,4 +4,5 @@
             four
             five
            -six
            +SIX
            +six and a half
             seven
        """.trimIndent()
        val lines = DiffParser.parse(diff).files.single().lines
        // Hunk header, then 4 5 _ 6 7 8: removed lines get no number instead of their old one.
        assertEquals(listOf(null, 4, 5, null, 6, 7, 8), lines.map { diffGutterNumber(it) })
    }
}
