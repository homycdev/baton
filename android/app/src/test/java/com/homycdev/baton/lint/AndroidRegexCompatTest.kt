package com.homycdev.baton.lint

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Android compiles `java.util.regex` / Kotlin `Regex` patterns with ICU, not the JDK's engine, so a few JDK-only
 * features compile in these JVM unit tests and then throw `PatternSyntaxException` on the phone (a regex in an
 * `object` then fails the whole class with `ExceptionInInitializerError`; renaming a computer crashed that way).
 * This scans the app's sources for those features, so they fail here instead.
 */
class AndroidRegexCompatTest {

    private val unsupported = listOf(
        // Inline UNICODE_CHARACTER_CLASS flag: (?U), (?iU), (?U:…)
        Regex("""\(\?[a-zA-Z]*U[a-zA-Z]*[):]""") to "the (?U) flag",
        Regex("""UNICODE_CHARACTER_CLASS""") to "Pattern.UNICODE_CHARACTER_CLASS",
        Regex("""CANON_EQ""") to "Pattern.CANON_EQ / RegexOption.CANON_EQ",
    )

    @Test
    fun appSourcesUseNoRegexFeatureIcuRejects() {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).firstOrNull { it.isDirectory }
        assertTrue("main sources not found from ${File(".").absolutePath}", root != null)
        val sources = root!!.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("no Kotlin sources under $root", sources.size > 50)
        val problems = sources.flatMap { file ->
            file.readLines().withIndex().filterNot { (_, line) -> line.isComment() }.flatMap { (i, line) ->
                unsupported.filter { (pattern, _) -> pattern.containsMatchIn(line) }
                    .map { (_, what) -> "${file.relativeTo(root)}:${i + 1} uses $what, which Android's ICU regex rejects" }
            }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    private fun String.isComment(): Boolean = trimStart().let { it.startsWith("*") || it.startsWith("//") || it.startsWith("/*") }

    @Test
    fun theCheckItselfCatchesTheUnicodeFlag() {
        val flag = unsupported.first().first
        assertTrue(flag.containsMatchIn("""Regex("(?U)\\s+")"""))
        assertTrue(flag.containsMatchIn("""Regex("(?iU)x")"""))
        assertTrue(!flag.containsMatchIn("""Regex("(?<=\\S)x(?i)")"""))
    }
}
