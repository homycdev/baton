package com.homycdev.baton.ui.screens.session.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownParserTest {

    private fun blocks(md: String) = MarkdownParser.parse(md).blocks

    private fun inline(md: String) = MarkdownParser.parseInline(md)

    private fun MdText.styled(style: MdStyle): List<String> =
        spans.filter { it.style == style }.map { text.substring(it.start, it.end) }

    @Test
    fun headingsAndParagraphs() {
        val b = blocks("# Title\n\nSome text\nnext line\n\n### Sub ###")
        assertEquals(3, b.size)
        assertEquals(MdBlock.Heading(1, MdText("Title", emptyList())), b[0])
        val p = b[1] as MdBlock.Paragraph
        assertEquals("Some text\nnext line", p.text.text)
        assertEquals(3, (b[2] as MdBlock.Heading).level)
        assertEquals("Sub", (b[2] as MdBlock.Heading).text.text)
    }

    @Test
    fun hashWithoutSpaceIsNotHeading() {
        val b = blocks("#hashtag and C#")
        assertTrue(b.single() is MdBlock.Paragraph)
    }

    @Test
    fun setextHeadings() {
        val b = blocks("Big\n===\n\nSmaller\n---")
        assertEquals(1, (b[0] as MdBlock.Heading).level)
        assertEquals(2, (b[1] as MdBlock.Heading).level)
    }

    @Test
    fun emphasisVariants() {
        val t = inline("**bold** and *italic* and ***both*** and ~~gone~~ and __under__")
        assertEquals("bold and italic and both and gone and under", t.text)
        assertEquals(listOf("bold", "both", "under"), t.styled(MdStyle.Bold))
        assertEquals(listOf("italic", "both"), t.styled(MdStyle.Italic))
        assertEquals(listOf("gone"), t.styled(MdStyle.Strike))
    }

    @Test
    fun intrawordUnderscoreIsLiteral() {
        val t = inline("call snake_case_name and __init__ please")
        assertEquals("call snake_case_name and init please", t.text)
        assertEquals(listOf("init"), t.styled(MdStyle.Bold))
    }

    @Test
    fun spacedAsterisksAreLiteral() {
        val t = inline("2 * 3 * 4")
        assertEquals("2 * 3 * 4", t.text)
        assertTrue(t.spans.isEmpty())
    }

    @Test
    fun unmatchedDelimitersStayLiteral() {
        val t = inline("a **b c")
        assertEquals("a **b c", t.text)
        assertTrue(t.spans.isEmpty())
    }

    @Test
    fun singleTildeIsLiteral() {
        val t = inline("takes ~5 minutes, ~10 at most")
        assertEquals("takes ~5 minutes, ~10 at most", t.text)
        assertTrue(t.spans.isEmpty())
    }

    @Test
    fun codeSpans() {
        val t = inline("run `npm test` or `` a`b ``")
        assertEquals("run npm test or a`b", t.text)
        assertEquals(listOf("npm test", "a`b"), t.styled(MdStyle.Code))
    }

    @Test
    fun codeSpanProtectsEmphasis() {
        val t = inline("`**not bold**` text")
        assertEquals("**not bold** text", t.text)
        assertTrue(t.styled(MdStyle.Bold).isEmpty())
    }

    @Test
    fun escapes() {
        val t = inline("\\*literal\\* and \\`tick\\`")
        assertEquals("*literal* and `tick`", t.text)
        assertTrue(t.spans.isEmpty())
    }

    @Test
    fun inlineLinks() {
        val t = inline("see [the **docs**](https://example.com/a_(b)) now")
        assertEquals("see the docs now", t.text)
        val link = t.spans.single { it.style is MdStyle.Link }
        assertEquals("https://example.com/a_(b)", (link.style as MdStyle.Link).url)
        assertEquals("the docs", t.text.substring(link.start, link.end))
        assertEquals(listOf("docs"), t.styled(MdStyle.Bold))
    }

    @Test
    fun linkWithTitleAndAngleDestination() {
        val t = inline("[a](<https://x.y/p q> \"Title\")")
        assertEquals("a", t.text)
        assertEquals("https://x.y/p q", (t.spans.single().style as MdStyle.Link).url)
    }

    @Test
    fun bareUrlsAndAutolinks() {
        val t = inline("Open https://example.com/path. Or <https://a.b/c> or www.site.org!")
        val urls = t.spans.mapNotNull { (it.style as? MdStyle.Link)?.url }
        assertEquals(listOf("https://example.com/path", "https://a.b/c", "https://www.site.org"), urls)
        assertTrue(t.text.startsWith("Open https://example.com/path. Or https://a.b/c"))
    }

    @Test
    fun bareUrlTrimsUnbalancedParen() {
        val t = inline("(see https://x.io/a)")
        assertEquals("https://x.io/a", (t.spans.single().style as MdStyle.Link).url)
    }

    @Test
    fun imagesBecomeLinks() {
        val t = inline("![diagram](https://x.io/d.png)")
        assertEquals("diagram", t.text)
        assertEquals("https://x.io/d.png", (t.spans.single().style as MdStyle.Link).url)
    }

    @Test
    fun entitiesAndBreaks() {
        val t = inline("a &amp; b &lt;tag&gt;<br>c &#x2713;")
        assertEquals("a & b <tag>\nc ✓", t.text)
    }

    @Test
    fun fencedCode() {
        val b = blocks("Intro\n```kotlin\nval x = 1\n\nval y = 2\n```\nAfter")
        assertEquals(3, b.size)
        val code = b[1] as MdBlock.Code
        assertEquals("kotlin", code.language)
        assertEquals("val x = 1\n\nval y = 2", code.code)
        assertTrue(code.closed)
    }

    @Test
    fun unterminatedFenceRunsToEnd() {
        val b = blocks("```py\nprint(1)\nprint(2)")
        val code = b.single() as MdBlock.Code
        assertFalse(code.closed)
        assertEquals("print(1)\nprint(2)", code.code)
    }

    @Test
    fun tildeFenceAndLongerBacktickFence() {
        val b = blocks("~~~\n```\nnot a fence end\n```\n~~~")
        assertEquals("```\nnot a fence end\n```", (b.single() as MdBlock.Code).code)
    }

    @Test
    fun indentedCode() {
        val b = blocks("Para\n\n    code line\n      more\n\nEnd")
        assertEquals("code line\n  more", (b[1] as MdBlock.Code).code)
    }

    @Test
    fun bulletListWithNesting() {
        val b = blocks("- one\n- two\n  - nested a\n  - nested b\n- three")
        val list = b.single() as MdBlock.ListBlock
        assertFalse(list.ordered)
        assertEquals(3, list.items.size)
        assertTrue(list.tight)
        val second = list.items[1].blocks
        assertEquals("two", (second[0] as MdBlock.Paragraph).text.text)
        val nested = second[1] as MdBlock.ListBlock
        assertEquals(2, nested.items.size)
    }

    @Test
    fun orderedListStartAndLooseness() {
        val b = blocks("3. three\n\n4. four\n")
        val list = b.single() as MdBlock.ListBlock
        assertTrue(list.ordered)
        assertEquals(3, list.start)
        assertFalse(list.tight)
        assertEquals(2, list.items.size)
    }

    @Test
    fun listInterruptsParagraph() {
        val b = blocks("Here is what I did:\n- edited a\n- tested b")
        assertEquals(2, b.size)
        assertTrue(b[1] is MdBlock.ListBlock)
    }

    @Test
    fun orderedListNotStartingAtOneDoesNotInterruptParagraph() {
        val b = blocks("The year\n2024. was long")
        assertTrue(b.single() is MdBlock.Paragraph)
    }

    @Test
    fun taskList() {
        val b = blocks("- [x] done\n- [ ] todo\n- plain")
        val list = b.single() as MdBlock.ListBlock
        assertEquals(listOf(true, false, null), list.items.map { it.checked })
        assertEquals("done", (list.items[0].blocks[0] as MdBlock.Paragraph).text.text)
    }

    @Test
    fun codeFenceInsideListItem() {
        val b = blocks("1. Install\n   ```bash\n   npm i\n   ```\n2. Run")
        val list = b.single() as MdBlock.ListBlock
        assertEquals(2, list.items.size)
        val code = list.items[0].blocks[1] as MdBlock.Code
        assertEquals("bash", code.language)
        assertEquals("npm i", code.code)
    }

    @Test
    fun lazyContinuationInListItem() {
        val b = blocks("- first line\ncontinues here\n- second")
        val list = b.single() as MdBlock.ListBlock
        assertEquals("first line\ncontinues here", (list.items[0].blocks[0] as MdBlock.Paragraph).text.text)
        assertEquals(2, list.items.size)
    }

    @Test
    fun differentBulletCharStartsNewList() {
        val b = blocks("- a\n- b\n* c")
        assertEquals(2, b.size)
    }

    @Test
    fun blockQuote() {
        val b = blocks("> quoted **text**\n> more\nlazy\n\nafter")
        val q = b[0] as MdBlock.Quote
        val p = q.blocks.single() as MdBlock.Paragraph
        assertEquals("quoted text\nmore\nlazy", p.text.text)
        assertTrue(b[1] is MdBlock.Paragraph)
    }

    @Test
    fun thematicBreaks() {
        val b = blocks("a\n\n---\n\n* * *\n\nb")
        assertEquals(MdBlock.Rule, b[1])
        assertEquals(MdBlock.Rule, b[2])
    }

    @Test
    fun tables() {
        val md = """
            | Name | Count | Note |
            |:-----|:-----:|-----:|
            | `a` | 1 | x \| y |
            | b | 2 |

            after
        """.trimIndent()
        val b = blocks(md)
        val table = b[0] as MdBlock.Table
        assertEquals(listOf("Name", "Count", "Note"), table.header.map { it.text })
        assertEquals(listOf(MdAlign.Start, MdAlign.Center, MdAlign.End), table.alignments)
        assertEquals(2, table.rows.size)
        assertEquals("a", table.rows[0][0].text)
        assertEquals(listOf("a"), table.rows[0][0].styled(MdStyle.Code))
        assertEquals("x | y", table.rows[0][2].text)
        assertEquals("", table.rows[1][2].text)
        assertTrue(b[1] is MdBlock.Paragraph)
    }

    @Test
    fun pipeWithoutDelimiterRowIsParagraph() {
        val b = blocks("a | b\nc | d")
        assertTrue(b.single() is MdBlock.Paragraph)
    }

    @Test
    fun crlfAndTabs() {
        val b = blocks("# T\r\n\r\n-\titem")
        assertEquals(2, b.size)
        assertTrue(b[1] is MdBlock.ListBlock)
    }

    @Test
    fun emptyInput() {
        assertTrue(blocks("").isEmpty())
        assertTrue(blocks("\n\n  \n").isEmpty())
        assertNull((blocks("``` \n").single() as MdBlock.Code).language)
    }

    @Test
    fun pathologicalDelimitersDoNotHang() {
        val md = "*a ".repeat(5_000)
        val start = System.nanoTime()
        MarkdownParser.parse(md)
        val ms = (System.nanoTime() - start) / 1_000_000
        assertTrue("took $ms ms", ms < 5_000)
    }
}
