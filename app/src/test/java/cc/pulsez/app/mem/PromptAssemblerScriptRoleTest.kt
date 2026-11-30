package cc.pulsez.app.mem

import cc.pulsez.app.ui.copy.WarmCopyTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 包 C：① 层静态【剧本演出规则】与角色分工、多角导演规则纯 JVM 回归。
 */
class PromptAssemblerScriptRoleTest {

    private fun makeInput(
        aiRoleMode: String = "KEEP_SELF",
        aiRoleName: String? = null,
        userRoleName: String? = null,
        retrievalMode: String = "SCENE",
        outlineText: String? = "姑苏城外有一座古钟塔，每逢雨夜便会响起。",
        allowAutoAdvanceTag: Boolean = false,
        history: List<MemMessage> = listOf(
            MemMessage.user("你好"),
            MemMessage.assistant("夜色深了，进屋说吧。"),
        ),
    ): AssembleInput = AssembleInput(
        personaLayer = "你是林晚，城南的修表匠。",
        styleSamples = listOf(MemMessage.assistant("别站门外吹风了。")),
        protocolEnabled = true,
        chronicle = "三年前两人曾有一面之缘。",
        history = history,
        userMessage = "我进门了。",
        creativeMode = true,
        isDeepSeek = true,
        currentLatestReminder = "2026-11-27,星期五,,App,中文",
        scriptContext = ScriptPromptContext(
            outlineText = outlineText,
            currentSceneTitle = "第一章 旧库密室",
            currentSceneOrdinal = 1,
            totalScenes = 4,
            previousSceneOverlap = null,
            currentSceneText = "屋檐滴水，油灯忽明忽暗。",
            allowAutoAdvanceTag = allowAutoAdvanceTag,
            retrievalMode = retrievalMode,
            aiRoleMode = aiRoleMode,
            aiRoleName = aiRoleName,
            userRoleName = userRoleName,
        ),
    )

    @Test
    fun `first layer injects role rules before outline and covers all three aiRoleModes`() {
        val keepSelf = PromptAssembler.assemble(makeInput(aiRoleMode = "KEEP_SELF", userRoleName = null))[0].content
        val idxProtocol = keepSelf.indexOf("【输出协议】")
        val idxPersona = keepSelf.indexOf("【人设】")
        val idxSamples = keepSelf.indexOf("【语气样本】")
        val idxRoleRule = keepSelf.indexOf("【剧本演出规则】")
        val idxOutline = keepSelf.indexOf("【剧本总纲】")
        assertTrue(idxProtocol in 0 until idxPersona)
        assertTrue(idxPersona < idxSamples)
        assertTrue(idxSamples < idxRoleRule)
        assertTrue(idxRoleRule < idxOutline)
        assertTrue(keepSelf.contains("保持 TA 原来的人设"))
        assertTrue(keepSelf.contains("用户以自己本人进入故事"))
        assertTrue(keepSelf.contains("实际已经演出来的对话和记忆，优先级高于原著剧本正文"))
        assertTrue(keepSelf.contains("一律以实际演出进展为准"))
        assertFalse(keepSelf.contains("多角色同场时须标明说话人"))

        val playChar = PromptAssembler.assemble(
            makeInput(
                aiRoleMode = "PLAY_CHARACTER",
                aiRoleName = "沈策",
                userRoleName = "顾清",
            ),
        )[0].content
        assertTrue(playChar.contains("专职扮演书中的角色「沈策」"))
        assertTrue(playChar.contains("用户扮演「顾清」"))
        assertTrue(playChar.contains("实际已经演出来的对话和记忆，优先级高于原著剧本正文"))
        assertFalse(playChar.contains("多角色同场时须标明说话人"))

        val director = PromptAssembler.assemble(
            makeInput(
                aiRoleMode = "DIRECTOR",
                userRoleName = "顾清",
                outlineText = null,
            ),
        )[0].content
        assertTrue("无总纲时也必须注入【剧本演出规则】", director.contains("【剧本演出规则】"))
        assertFalse(director.contains("【剧本总纲】"))
        assertTrue(director.contains("导演与群像演绎者"))
        assertTrue(director.contains("多角色同场时须标明说话人"))
        assertTrue(director.contains("严禁替用户代打、替用户决定行动或抢台词"))
        assertTrue(director.contains("2~4 人"))
        assertTrue(director.contains("实际已经演出来的对话和记忆，优先级高于原著剧本正文"))
    }

    @Test
    fun `all three script role modes share anti-godmodding guardrail exactly once`() {
        val phrase = "严禁替用户代打、替用户决定行动或抢台词"
        listOf("KEEP_SELF", "PLAY_CHARACTER", "DIRECTOR").forEach { mode ->
            val firstLayer = PromptAssembler.assemble(
                makeInput(
                    aiRoleMode = mode,
                    aiRoleName = "沈策",
                    userRoleName = "顾清",
                ),
            )[0].content
            val occurrences = firstLayer.windowed(phrase.length).count { it == phrase }
            assertEquals("mode=$mode 应包含防抢戏红线且恰好出现一次", 1, occurrences)
        }
    }

    @Test
    fun `first layer role rules stay byte identical across turns and have zero dynamic fields`() {
        val turn1 = PromptAssembler.assemble(
            makeInput(
                aiRoleMode = "DIRECTOR",
                userRoleName = "沈策",
                allowAutoAdvanceTag = false,
            ),
        )[0].content
        val turn2 = PromptAssembler.assemble(
            makeInput(
                aiRoleMode = "DIRECTOR",
                userRoleName = "沈策",
                allowAutoAdvanceTag = true,
                history = listOf(
                    MemMessage.user("你好"),
                    MemMessage.assistant("夜色深了，进屋说吧。"),
                    MemMessage.user("桌上有什么？"),
                    MemMessage.assistant("只有一盏油灯。"),
                ),
            ),
        )[0].content

        assertEquals("跨轮与翻页开关变化时 ① 层必须字节级一致", turn1, turn2)
        assertFalse(turn1.contains("第 1 / 4 幕"))
        assertFalse(turn1.contains("2026-11-27"))
    }

    @Test
    fun `static script role rule template contains zero banned words`() {
        val modes = listOf("KEEP_SELF", "PLAY_CHARACTER", "DIRECTOR")
        val retrievalModes = listOf("SCENE", "LIBRARY")
        modes.forEach { aiMode ->
            retrievalModes.forEach { retMode ->
                val first = PromptAssembler.assemble(
                    makeInput(
                        aiRoleMode = aiMode,
                        aiRoleName = "角色甲",
                        userRoleName = "角色乙",
                        retrievalMode = retMode,
                    ),
                )[0].content
                val staticOnly = first
                    .replace("你是林晚，城南的修表匠。", "")
                    .replace("别站门外吹风了。", "")
                    .replace("姑苏城外有一座古钟塔，每逢雨夜便会响起。", "")
                    .replace("角色甲", "")
                    .replace("角色乙", "")

                CopyPolicyTest.TECH_BANNED.forEach { word ->
                    assertFalse("mode=$aiMode/$retMode 含禁用词 $word", staticOnly.contains(word, ignoreCase = true))
                }
                CopyPolicyTest.PRONOUN_BANNED.forEach { pronoun ->
                    assertFalse("mode=$aiMode/$retMode 含禁用代词 $pronoun", staticOnly.contains(pronoun))
                }
                CopyPolicyTest.ROLE_SIDE_BANNED.forEach { banned ->
                    assertFalse("mode=$aiMode/$retMode 含禁用句 $banned", staticOnly.contains(banned))
                }
                assertFalse(staticOnly.contains("我们"))
                assertFalse(staticOnly.contains("片"))
            }
        }
        // Keep WarmCopyTest reference active
        assertTrue(WarmCopyTest::class.java.simpleName.isNotEmpty())
    }
}
