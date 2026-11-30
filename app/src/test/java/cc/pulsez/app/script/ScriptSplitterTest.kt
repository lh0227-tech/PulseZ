package cc.pulsez.app.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScriptSplitterTest {

    @Test
    fun recognizesLevel1ChaptersMarkdownDividersAndAutoOutlineInFirstFive() {
        val text = """
            ## 世界观与人物设定
            这是一座浮在海雾里的城市。

            序章 初遇
            海雾散开的时候，钟楼敲响。

            第一章 雨夜码头
            雨水顺着屋檐落下。

            ---

            这里是一段没有章名的过场剧情。

            第2回 重逢
            灯火亮了起来。

            ## 补充规则说明
            第六段虽然标题含规则，但不在前五段内。
        """.trimIndent()

        val result = ScriptSplitter.split(text, titleHint = "海雾之城.docx")
        assertEquals("海雾之城", result.title)
        assertEquals(6, result.sections.size)

        assertEquals("世界观与人物设定", result.sections[0].title)
        assertTrue(result.sections[0].isOutline)

        assertEquals("序章 初遇", result.sections[1].title)
        assertTrue(result.sections[1].isOutline)

        assertEquals("第一章 雨夜码头", result.sections[2].title)
        assertFalse(result.sections[2].isOutline)

        assertEquals("第 1 幕", result.sections[3].title)
        assertFalse(result.sections[3].isOutline)

        assertEquals("第2回 重逢", result.sections[4].title)
        assertFalse(result.sections[4].isOutline)

        assertEquals("补充规则说明", result.sections[5].title)
        assertFalse("index >= 5 must not auto-mark outline", result.sections[5].isOutline)
    }

    @Test
    fun splitsOversizedChapterIntoNumberedSubSectionsUnderTenThousandChars() {
        val paragraph = "雨夜的街道很长，石板路上倒映着微弱的灯火。" // 23 chars
        val body = buildString {
            repeat(500) { idx ->
                append(paragraph)
                if (idx % 20 == 19) append("\n\n") else append("\n")
            }
        }
        val text = "第一章 漫长的夜\n$body"
        val result = ScriptSplitter.split(text)

        assertTrue(result.sections.size >= 2)
        result.sections.forEachIndexed { i, sec ->
            assertEquals("第一章 漫长的夜 (${i + 1}/${result.sections.size})", sec.title)
            assertTrue("each sub-section must be <= 10,000 chars", sec.charCount <= ScriptSplitter.CHAPTER_SPLIT_MAX_CHARS)
        }
    }

    @Test
    fun softSplitsChapterlessTextFollowingBlankLineNewlineSentencePriority() {
        // Construct text ~17,500 chars with blank lines around 8,000 chars and no headings
        val para = "月光洒在静谧的湖面上，微风吹过芦苇荡，远处传来几声清脆的钟响。" // 31 chars
        val block = buildString {
            repeat(80) { append(para) } // ~2,480 chars
        }
        val text = listOf(block, block, block, block, block, block, block).joinToString("\n\n")
        val result = ScriptSplitter.split(text)

        assertEquals(2, result.sections.size)
        assertEquals("第 1 幕", result.sections[0].title)
        assertEquals("第 2 幕", result.sections[1].title)
        assertTrue(result.sections[0].charCount in 6_000..10_000)
        assertTrue(result.sections[1].charCount <= 10_000)
        // Must split cleanly at paragraph boundary, never mid-sentence
        assertTrue(result.sections[0].content.endsWith("。"))
        assertTrue(result.sections[1].content.startsWith("月光洒在"))
    }

    @Test
    fun softSplitFallsBackToSentencePunctuationWithoutCuttingMidSentence() {
        val sentence = "这一句写得很长但是结尾一定会有句号用来检验绝不拦腰断句。" // 28 chars
        val singleWall = sentence.repeat(420) // 11,760 chars with zero newlines
        val parts = ScriptSplitter.softSplit(singleWall)

        assertEquals(2, parts.size)
        assertTrue(parts[0].length in 6_000..10_000)
        assertTrue(parts[0].endsWith("。"))
        assertTrue(parts[1].startsWith("这一句"))
    }

    @Test
    fun extractOverlapTailTakesTwoToThreeParagraphsAround300To500Chars() {
        val p1 = "第一段很早以前的事情了，这里只是一段背景铺垫，不应该被选进衔接尾部。".repeat(3)
        val p2 = "第二段开始气氛逐渐紧张起来，雨水敲打着窗棂，屋内的烛火轻轻晃动着。".repeat(2)
        val p3 = "第三段推开门的一瞬间，风声灌进了走廊，所有人的目光都望向了门口。".repeat(2)
        val p4 = "第四段故事就在这一刻停顿下来，谁也没有先开口说话，只有雨声还在继续。".repeat(2)
        val content = listOf(p1, p2, p3, p4).joinToString("\n")

        val tail = ScriptSplitter.extractOverlapTail(content)
        assertNotNull(tail)
        val nonNullTail = tail!!
        assertTrue("tail length ${nonNullTail.length} should be <= 500", nonNullTail.length <= 500)
        assertTrue("tail should include last paragraph", nonNullTail.contains(p4))
        assertTrue("tail should include previous paragraph", nonNullTail.contains(p3))
        assertFalse("tail should not include p1", nonNullTail.contains(p1))

        assertNull(ScriptSplitter.extractOverlapTail("   \n  "))
    }

    @Test
    fun assembleOutlineTextRespectsConstantsAndHardLimit() {
        assertEquals(50_000, ScriptSplitter.OUTLINE_WARN_CHARS)
        assertEquals(100_000, ScriptSplitter.OUTLINE_HARD_LIMIT_CHARS)
        assertNull(ScriptSplitter.assembleOutlineText(listOf("  "), null))

        val huge1 = "设".repeat(60_000)
        val huge2 = "定".repeat(50_000)
        val assembled = ScriptSplitter.assembleOutlineText(listOf(huge1), huge2)!!
        assertEquals(100_000, assembled.length)
    }

    @Test
    fun streamingSplitterHandlesShortChapterlessPreambleAndOutlineCap() = kotlinx.coroutines.runBlocking {
        // Short chapterless text -> "第 1 幕"
        val shortSections = ArrayList<StreamedScriptSection>()
        val shortSplitter = StreamingScriptSplitter(titleHint = "短篇.txt") { shortSections.add(it) }
        shortSplitter.feedLine("只有一段没有章节标题的短文。")
        val shortSummary = shortSplitter.finish()
        assertEquals("短篇", shortSummary.title)
        assertEquals(1, shortSections.size)
        assertEquals("第 1 幕", shortSections[0].title)

        // Preamble + heading + oversized outline (> 100k chars) + oversized chapter
        val longSections = ArrayList<StreamedScriptSection>()
        val longSplitter = StreamingScriptSplitter(titleHint = "长篇.txt") { longSections.add(it) }
        longSplitter.feedLine("这是开篇导语。")
        longSplitter.feedLine("# 世界观设定")
        longSplitter.feedLine("设定".repeat(4_000)) // 8,000 chars -> outline
        longSplitter.feedLine("# 人物设定补充")
        // Feed 15 blocks of 8,000 chars -> > 100k, sub-parts past cap must become isOutline = false
        repeat(15) {
            longSplitter.feedLine("人物".repeat(4_000))
        }
        val longSummary = longSplitter.finish()

        assertEquals("开篇", longSections[0].title)
        assertTrue(longSections[1].isOutline)
        assertTrue(longSummary.outlineChars <= ScriptSplitter.OUTLINE_HARD_LIMIT_CHARS)
        assertTrue(longSections.all { it.charCount <= ScriptSplitter.CHAPTER_SPLIT_MAX_CHARS })
    }

    @Test
    fun recognizesFullWidthSpaceChapterAndVolumeHeadings() = kotlinx.coroutines.runBlocking {
        val text = """
            　　第2回　舞長劍　
            剑光如雪，照亮庭院。

            卷八　器物
            古剑铭文隐约可见。

            第三幕　夜袭
            风声穿过长廊。
        """.trimIndent()

        val splitResult = ScriptSplitter.split(text, titleHint = "全角空格测试.txt")
        assertEquals(3, splitResult.sections.size)
        assertEquals("第2回　舞長劍", splitResult.sections[0].title)
        assertEquals("卷八　器物", splitResult.sections[1].title)
        assertEquals("第三幕　夜袭", splitResult.sections[2].title)

        val streamed = ArrayList<StreamedScriptSection>()
        val streamingSplitter = StreamingScriptSplitter(titleHint = "全角空格测试.txt") { streamed.add(it) }
        text.lineSequence().forEach { streamingSplitter.feedLine(it) }
        val summary = streamingSplitter.finish()

        assertEquals(3, summary.sectionCount)
        assertEquals(3, streamed.size)
        assertEquals("第2回　舞長劍", streamed[0].title)
        assertEquals("卷八　器物", streamed[1].title)
        assertEquals("第三幕　夜袭", streamed[2].title)
    }
}
