package com.homycdev.baton.data.repo

import com.homycdev.baton.data.protocol.ItemKind
import com.homycdev.baton.data.protocol.ToolCall
import com.homycdev.baton.data.protocol.ToolKind
import com.homycdev.baton.data.protocol.ToolStatus
import com.homycdev.baton.data.protocol.TranscriptItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiffStatTest {

    @Test
    fun countsChangedLinesNotHeaders() {
        val diff = """
            --- a/src/app.ts
            +++ b/src/app.ts
            @@ -1,3 +1,4 @@
             import x from "x";
            --- a comment that starts with dashes
            +++ a line that starts with pluses
            +const y = 1;
             export default x;
        """.trimIndent()
        assertEquals(DiffStat(files = 1, added = 2, removed = 1), DiffStats.of(diff))
    }

    @Test
    fun severalFilesAndHunks() {
        val diff = """
            diff --git a/a.ts b/a.ts
            index 1111111..2222222 100644
            --- a/a.ts
            +++ b/a.ts
            @@ -1,2 +1,2 @@
            -old
            +new
             same
            @@ -10 +10,2 @@
             ten
            +eleven
            --- a/b.ts
            +++ b/b.ts
            @@ -1 +0,0 @@
            -gone
            \ No newline at end of file
        """.trimIndent()
        assertEquals(DiffStat(files = 2, added = 2, removed = 2), DiffStats.of(diff))
    }

    @Test
    fun newFilesAndBareLines() {
        assertEquals(DiffStat(1, 3, 0), DiffStats.of("--- /dev/null\n+++ b/new.md\n@@ -0,0 +1,3 @@\n+# A\n+\n+text"))
        assertEquals(DiffStat(1, 1, 0), DiffStats.of("+x"))
        assertTrue(DiffStats.of("").isEmpty)
    }

    @Test
    fun transcriptsCountAppliedEditsOncePerFile() {
        fun edit(path: String, diff: String, status: ToolStatus = ToolStatus.Ok, kind: ToolKind = ToolKind.Edit) =
            TranscriptItem(id = path + status + diff.length, kind = ItemKind.Tool, tool = ToolCall(name = "Edit", kind = kind, status = status, diff = diff, path = path))
        val items = listOf(
            edit("src/a.ts", "--- a/src/a.ts\n+++ b/src/a.ts\n@@ -1 +1 @@\n-a\n+b"),
            edit("src/a.ts", "--- a/src/a.ts\n+++ b/src/a.ts\n@@ -2,0 +2,2 @@\n+c\n+d"),
            edit("src/new.ts", "--- /dev/null\n+++ b/src/new.ts\n@@ -0,0 +1 @@\n+e", kind = ToolKind.Write),
            edit("src/denied.ts", "--- a/src/denied.ts\n+++ b/src/denied.ts\n@@ -1 +1 @@\n-x\n+y", status = ToolStatus.Denied),
            edit("src/nameless.ts", "+only a line"),
            TranscriptItem(id = "shell", kind = ItemKind.Tool, tool = ToolCall(name = "Bash", kind = ToolKind.Shell, status = ToolStatus.Ok, output = "+not a diff")),
        )
        assertEquals(DiffStat(files = 3, added = 5, removed = 1), DiffStats.of(items))
    }
}
