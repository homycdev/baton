package com.homycdev.baton.ui.screens.session.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HighlightAndAnsiTest {

    private fun tokens(code: String, lang: String) =
        SyntaxHighlighter.highlight(code, lang).map { code.substring(it.start, it.end) to it.kind }

    @Test
    fun kotlinBasics() {
        val t = tokens("val x = listOf(1, 2) // note\n\"str\" Foo", "kotlin")
        assertTrue(("val" to TokenKind.Keyword) in t)
        assertTrue(("listOf" to TokenKind.Function) in t)
        assertTrue(("1" to TokenKind.Number) in t)
        assertTrue(("// note" to TokenKind.Comment) in t)
        assertTrue(("\"str\"" to TokenKind.String) in t)
        assertTrue(("Foo" to TokenKind.Type) in t)
    }

    @Test
    fun stringsHideKeywordsAndComments() {
        val t = tokens("\"val // not a comment\"", "kotlin")
        assertEquals(listOf("\"val // not a comment\"" to TokenKind.String), t)
    }

    @Test
    fun shellHashNeedsWhitespace() {
        val t = tokens("echo a#b \$HOME # real comment", "bash")
        assertTrue(("# real comment" to TokenKind.Comment) in t)
        assertTrue(("\$HOME" to TokenKind.Variable) in t)
        assertFalse(t.any { it.first.startsWith("#b") })
    }

    @Test
    fun jsonKeysVersusValues() {
        val t = tokens("{\"name\": \"baton\", \"n\": 3, \"ok\": true}", "json")
        assertTrue(("\"name\"" to TokenKind.Attribute) in t)
        assertTrue(("\"baton\"" to TokenKind.String) in t)
        assertTrue(("3" to TokenKind.Number) in t)
        assertTrue(("true" to TokenKind.Literal) in t)
    }

    @Test
    fun diffLines() {
        val t = tokens("@@ -1 +1 @@\n-a\n+b\n c", "diff")
        assertEquals(
            listOf("@@ -1 +1 @@" to TokenKind.Keyword, "-a" to TokenKind.Removed, "+b" to TokenKind.Added),
            t,
        )
    }

    @Test
    fun unknownLanguageIsPlain() {
        assertTrue(SyntaxHighlighter.highlight("val x = 1", "klingon").isEmpty())
        assertTrue(SyntaxHighlighter.highlight("val x = 1", null).isEmpty())
    }

    @Test
    fun ansiColorsAndReset() {
        val parsed = Ansi.parse("\u001B[32mPASS\u001B[0m test.ts \u001B[1;31mFAIL\u001B[m")
        assertEquals("PASS test.ts FAIL", parsed.text)
        assertEquals(2, parsed.runs.size)
        val pass = parsed.runs[0]
        assertEquals("PASS", parsed.text.substring(pass.start, pass.end))
        assertEquals(AnsiColor.Indexed(2), pass.style.foreground)
        val fail = parsed.runs[1]
        assertEquals("FAIL", parsed.text.substring(fail.start, fail.end))
        assertTrue(fail.style.bold)
        assertEquals(AnsiColor.Indexed(1), fail.style.foreground)
    }

    @Test
    fun ansi256AndTruecolor() {
        val parsed = Ansi.parse("\u001B[38;5;208mo\u001B[48;2;10;20;30mx")
        assertEquals(AnsiColor.Indexed(208), parsed.runs[0].style.foreground)
        assertEquals(AnsiColor.Rgb(10, 20, 30), parsed.runs[1].style.background)
    }

    @Test
    fun dropsNonSgrEscapesAndCollapsesProgress() {
        val parsed = Ansi.parse("\u001B]8;;https://x.io\u0007link\u001B]8;;\u0007\n\u001B[2K10%\r50%\rdone\nnext")
        assertEquals("link\ndone\nnext", parsed.text)
        assertTrue(parsed.runs.isEmpty())
    }

    @Test
    fun shellNumbersAreWholeWords() {
        val t = tokens("claude --resume bbc9e23f-4989-9104-2610a840 && sleep 3 && x=10 && git log -n 5 v1.2.3", "bash")
        val numbers = t.filter { it.second == TokenKind.Number }.map { it.first }
        assertEquals(listOf("3", "10", "5"), numbers)
    }

    @Test
    fun hashLikeRunsAreNotNumbers() {
        val t = tokens("val id = 2610a840", "kotlin")
        assertFalse(t.any { it.second == TokenKind.Number })
        assertTrue(tokens("val n = 42L", "kotlin").contains("42L" to TokenKind.Number))
    }

    @Test
    fun shellKeywordsOnlyAsWholeWords() {
        val t = tokens("cd ~/.baton/worktrees && git status --git-dir x", "bash")
        val keywords = t.filter { it.second == TokenKind.Keyword }.map { it.first }
        assertEquals(listOf("cd", "git"), keywords)
    }
}
