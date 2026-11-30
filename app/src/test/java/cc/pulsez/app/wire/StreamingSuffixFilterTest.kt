package cc.pulsez.app.wire

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [StreamingSuffixFilter] 单元测试：覆盖 02-prompt-stream-turn.md §4.3 全部 9 类边界及防死锁场景。
 */
class StreamingSuffixFilterTest {

    @Test
    fun `1 暗号被跨多块切碎时全程零闪现并触发翻页`() {
        val filter = StreamingSuffixFilter()
        assertEquals("雨停了。", filter.onDelta("雨停了。"))
        assertEquals("雨停了。", filter.onDelta("\n["))
        assertEquals("雨停了。", filter.onDelta("[p"))
        assertEquals("雨停了。", filter.onDelta("z:next_"))
        assertEquals("雨停了。", filter.onDelta("scene]]"))

        val result = filter.finish()
        assertEquals("雨停了。", result.cleanText)
        assertTrue(result.sceneAdvanceTriggered)
        assertNull(result.emotion)
        assertNull(result.relation)
    }

    @Test
    fun `2 假阳性普通双括号在失配瞬间立刻刷出不阻塞`() {
        val filter = StreamingSuffixFilter()
        assertEquals("他看着窗外", filter.onDelta("他看着窗外"))
        assertEquals("他看着窗外", filter.onDelta("[["))
        assertEquals("他看着窗外[[注释：下雨]]", filter.onDelta("注释：下雨]]"))

        val result = filter.finish()
        assertEquals("他看着窗外[[注释：下雨]]", result.cleanText)
        assertFalse(result.sceneAdvanceTriggered)
    }

    @Test
    fun `3 单括号动作描写失配立即放行`() {
        val filter = StreamingSuffixFilter()
        assertEquals("她笑了", filter.onDelta("她笑了"))
        assertEquals("她笑了[轻声]", filter.onDelta("[轻声]"))
        assertEquals("她笑了[轻声]走过来", filter.onDelta("走过来"))

        val result = filter.finish()
        assertEquals("她笑了[轻声]走过来", result.cleanText)
        assertFalse(result.sceneAdvanceTriggered)
    }

    @Test
    fun `4 大小写不敏感且前后多余空白一并剥离`() {
        val filter = StreamingSuffixFilter()
        assertEquals("走吧。", filter.onDelta("走吧。\n  [[PZ:NEXT_SCENE]] \n"))

        val result = filter.finish()
        assertEquals("走吧。", result.cleanText)
        assertTrue(result.sceneAdvanceTriggered)
    }

    @Test
    fun `5 max_tokens 截断半截暗号丢弃且不触发翻页`() {
        val filter = StreamingSuffixFilter()
        assertEquals("故事还在继续", filter.onDelta("故事还在继续"))
        assertEquals("故事还在继续", filter.onDelta("\n[[pz:next_"))

        val result = filter.finish()
        assertEquals("故事还在继续", result.cleanText)
        assertFalse(result.sceneAdvanceTriggered)
    }

    @Test
    fun `5b 截断在匹配头部不同长度时正确区分孤立括号与半截协议头`() {
        // 孤立 "[" 或 "[[" 保留不吞字
        val singleBracket = StreamingSuffixFilter()
        singleBracket.onDelta("你好[")
        assertEquals("你好[", singleBracket.finish().cleanText)

        val doubleBracket = StreamingSuffixFilter()
        doubleBracket.onDelta("你好[[")
        assertEquals("你好[[", doubleBracket.finish().cleanText)

        // 已进入 "[[p" / "[[pz" / "[[pz:" 的半截标签丢弃
        for (truncated in listOf("你好\n[[p", "你好\n[[pz", "你好\n[[pz:")) {
            val f = StreamingSuffixFilter()
            f.onDelta(truncated)
            val res = f.finish()
            assertEquals("截断头 $truncated 应丢弃半截协议", "你好", res.cleanText)
            assertFalse(res.sceneAdvanceTriggered)
        }
    }

    @Test
    fun `6 仅输出暗号正文为空时 cleanText 为空串`() {
        val filter = StreamingSuffixFilter()
        assertEquals("", filter.onDelta("\n[[pz:next_scene]]"))

        val result = filter.finish()
        assertEquals("", result.cleanText)
        assertTrue(result.sceneAdvanceTriggered)
    }

    @Test
    fun `7 暗号后模型继续输出正文时剥离暗号且不粘连`() {
        // 带换行续写
        val withNewline = StreamingSuffixFilter()
        assertEquals("第一幕结束。", withNewline.onDelta("第一幕结束。\n[[pz:next_scene]]"))
        assertEquals("第一幕结束。\n（等待）", withNewline.onDelta("\n（等待）"))
        val res1 = withNewline.finish()
        assertEquals("第一幕结束。\n（等待）", res1.cleanText)
        assertTrue(res1.sceneAdvanceTriggered)

        // 紧贴暗号无换行续写，补换行防粘连
        val withoutNewline = StreamingSuffixFilter()
        assertEquals("第一幕结束。\n（等待）", withoutNewline.onDelta("第一幕结束。\n[[pz:next_scene]]（等待）"))
        val res2 = withoutNewline.finish()
        assertEquals("第一幕结束。\n（等待）", res2.cleanText)
        assertTrue(res2.sceneAdvanceTriggered)
    }

    @Test
    fun `8 兼容情绪关系标签与未知标签回吐防死锁`() {
        // 合法 emo/rel 解析并剥离
        val emoFilter = StreamingSuffixFilter()
        emoFilter.onDelta("我在。\n[[pz:emo=shy|rel=close]]")
        val emoRes = emoFilter.finish()
        assertEquals("我在。", emoRes.cleanText)
        assertEquals("shy", emoRes.emotion)
        assertEquals("close", emoRes.relation)
        assertFalse(emoRes.sceneAdvanceTriggered)

        // 无效枚举值仍剥离标签但丢弃非法字段
        val invalidEnumFilter = StreamingSuffixFilter()
        invalidEnumFilter.onDelta("嗯[[pz:emo=furious|rel=alien]]")
        val invalidEnumRes = invalidEnumFilter.finish()
        assertEquals("嗯", invalidEnumRes.cleanText)
        assertNull(invalidEnumRes.emotion)
        assertNull(invalidEnumRes.relation)

        // INSIDE_TAG 遇换行立即失配刷出
        val newlineBailout = StreamingSuffixFilter()
        val shownAfterNewline = newlineBailout.onDelta("示例：[[pz:未闭合\n继续输出")
        assertEquals("示例：[[pz:未闭合\n继续输出", shownAfterNewline)
        assertFalse(newlineBailout.finish().sceneAdvanceTriggered)

        // INSIDE_TAG 超过 64 字符立即失配刷出防死锁
        val longBody = "a".repeat(65)
        val longBailout = StreamingSuffixFilter()
        val shownAfterLong = longBailout.onDelta("前缀[[pz:$longBody")
        assertEquals("前缀[[pz:$longBody", shownAfterLong)
        assertFalse(longBailout.finish().sceneAdvanceTriggered)
    }

    @Test
    fun `9 危机兜底与多标签组合场景保持干净正文`() {
        val filter = StreamingSuffixFilter()
        filter.onDelta("别这样。\n[[pz:emo=sad|rel=close]]\n[[pz:next_scene]]")
        val result = filter.finish()
        assertEquals("别这样。", result.cleanText)
        assertTrue(result.sceneAdvanceTriggered)
        assertEquals("sad", result.emotion)
        assertEquals("close", result.relation)
    }

    @Test
    fun `连续左括号后紧跟暗号仍可精确识别`() {
        val filter = StreamingSuffixFilter()
        assertEquals("她停下脚步", filter.onDelta("她停下脚步"))
        assertEquals("她停下脚步[", filter.onDelta("[[[pz:next_scene]]"))
        val result = filter.finish()
        assertEquals("她停下脚步[", result.cleanText)
        assertTrue(result.sceneAdvanceTriggered)
    }
}
