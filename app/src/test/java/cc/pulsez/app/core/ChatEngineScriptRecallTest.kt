package cc.pulsez.app.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.pulsez.app.AppContainer
import cc.pulsez.app.data.db.ChunkEntity
import cc.pulsez.app.data.db.ChunkSourceKind
import cc.pulsez.app.data.db.ChunkTermEntity
import cc.pulsez.app.data.db.ScriptAiRoleMode
import cc.pulsez.app.data.db.ScriptRetrievalMode
import cc.pulsez.app.data.settings.SettingsStore
import cc.pulsez.app.mem.BigramIndex
import cc.pulsez.app.mem.CopyPolicyTest
import cc.pulsez.app.mem.VectorMath
import cc.pulsez.app.script.ScriptSectionDraft
import cc.pulsez.app.script.TurnAdvanceOutcome
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

/**
 * 包 B 集成与单元回归：
 * 1. `ChatEngine.prepare` 联动 `ScriptRepository` 组装剧本总纲/当前幕/衔接/节律保护与 `Prepared` 快照；
 * 2. `MemoryRepository.recallCandidates` 在向量全扫与关键词倒排候选阶段精准排除总纲与当前幕（含 `<=450` 与 `>450` 路径）；
 * 3. `ChatEngine.recallText` / `formatRecallChunk` 对剧本碎片输出 `[剧本 · <标题>]` 与零禁词中性抬头，纯聊天块保持原抬头不变。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChatEngineScriptRecallTest {

    private lateinit var context: Context
    private var container: AppContainer? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(APP_DB_NAME)
        runBlocking { SettingsStore(context).update { it.clear() } }
    }

    @After
    fun tearDown() {
        runCatching { container?.database?.close() }
        context.deleteDatabase(APP_DB_NAME)
    }

    @Test
    fun `formatRecallChunk 对剧本块输出剧本标签且绝不生成虚假日期`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val fakePositiveTs = LocalDate.of(2025, 3, 14).atStartOfDay(zone).toInstant().toEpochMilli()

        assertEquals(
            "[剧本 · 第三章 暗室密信]\n密信藏在古钟的底座下面。",
            ChatEngine.formatRecallChunk(
                text = "  密信藏在古钟的底座下面。  ",
                lastMessageAt = fakePositiveTs,
                zoneId = zone,
                sourceKind = ChunkSourceKind.SCRIPT,
                sectionTitle = "第三章 暗室密信",
            ),
        )
        assertEquals(
            "[剧本设定]\n古钟每到午夜会自动停摆。",
            ChatEngine.formatRecallChunk(
                text = "古钟每到午夜会自动停摆。",
                lastMessageAt = 0L,
                zoneId = zone,
                sourceKind = ChunkSourceKind.SCRIPT,
                sectionTitle = "   ",
            ),
        )
        // 聊天块行为保持原样
        assertEquals(
            "[2025年3月14日]\n今天天气不错",
            ChatEngine.formatRecallChunk("今天天气不错", fakePositiveTs, zone),
        )
    }

    @Test
    fun `prepare 排除总纲与当前幕且仅召回幕前剧本设定并正确处理防剧透衔接与节律保护`() = runBlocking {
        val app = AppContainer(context)
        container = app
        val (character, thread) = app.characters.createWithThread(
            name = "林晚",
            persona = "修表匠，语气冷静克制。",
        )

        val doc = app.scriptRepository.replaceScript(
            threadId = thread.id,
            title = "古钟谜案",
            sourceFileName = "clock.txt",
            sourceFormat = "TXT",
            sections = listOf(
                ScriptSectionDraft(
                    title = "世界观总纲",
                    content = "姑苏城有座百年古钟塔，铜铃线索与钟塔机关是全剧核心秘密。",
                    isOutline = true,
                ),
                ScriptSectionDraft(
                    title = "第一幕 旧库密室",
                    content = "密室地板刻着神秘符号。\n\n暗格后藏着一本泛黄的修表账簿，里面记着当年的铜铃线索与暗号。",
                    isOutline = false,
                ),
                ScriptSectionDraft(
                    title = "第二幕 雨夜茶馆",
                    content = "暴雨敲打窗棂，铜铃线索出现在门口的信封里。",
                    isOutline = false,
                ),
                ScriptSectionDraft(
                    title = "第三幕 终章揭秘",
                    content = "终极反派藏身钟楼顶层，一切机关暗门都是幌子。",
                    isOutline = false,
                ),
            ),
            extraOutline = "全员不得泄露真名。",
            autoAdvance = true,
        )

        // 情形 1：当前在第 1 幕（index=1），上一幕（index=0）为总纲 → 必须省略 previousSceneOverlap
        app.scriptRepository.jumpToSection(doc.id, targetIndex = 1)
        val prepAtIndex1 = app.engine.prepare(
            thread = thread,
            characterId = character.id,
            userText = "你还记得铜铃线索和账簿暗号吗？",
        )
        assertEquals(doc.id, prepAtIndex1.scriptId)
        assertEquals(1, prepAtIndex1.scriptSectionIndex)
        assertEquals(4, prepAtIndex1.scriptTotalScenes)
        assertFalse("刚跳转后处于保护期，禁止输出翻页暗号", prepAtIndex1.scriptAllowAutoAdvance)

        val sys1 = prepAtIndex1.messages[0].content
        val sys2At1 = prepAtIndex1.messages[1].content
        assertTrue(sys1.contains("【剧本总纲】"))
        assertTrue(sys1.contains("全员不得泄露真名。"))
        assertTrue(sys2At1.contains("当前阶段：第 2 / 4 幕 · 第一幕 旧库密室"))
        assertFalse("上一幕为总纲时应省略衔接段落", sys2At1.contains("【上一幕衔接】"))
        assertFalse(sys2At1.contains("【幕间推进规则】"))
        // SCENE 模式下 index=1 之前只有总纲(0)，绝不剧透后面的 index=2 / index=3
        val recallAt1 = prepAtIndex1.messages.firstOrNull {
            it.role == "system" && it.content.contains("摘录")
        }
        assertNull("当前第 1 幕时不得提前剧透后续幕", recallAt1)

        // 情形 2：推进到第 2 幕（index=2）→ 仅召回幕前非总纲的第一幕(index=1)，不召回总纲(0)、当前幕(2)、未来幕(3)
        app.scriptRepository.jumpToSection(doc.id, targetIndex = 2)
        val prepAtIndex2 = app.engine.prepare(
            thread = thread,
            characterId = character.id,
            userText = "你还记得修表账簿与终极反派吗？",
        )
        val recallAt2 = prepAtIndex2.messages.firstOrNull {
            it.role == "system" && it.content.contains("摘录")
        }
        requireNotNull(recallAt2) { "应当召回幕前的第一幕旧库密室设定" }
        assertTrue(recallAt2.content.startsWith(ChatEngine.RECALL_HEADER_WITH_SCRIPT))
        assertTrue(recallAt2.content.contains("[剧本 · 第一幕 旧库密室]"))
        assertTrue(recallAt2.content.contains("修表账簿"))
        assertFalse("总纲内容不得重复进 ④ 召回", recallAt2.content.contains("百年古钟塔"))
        assertFalse("当前幕内容不得重复进 ④ 召回", recallAt2.content.contains("门口的信封里"))
        assertFalse("未来幕不得被剧透", recallAt2.content.contains("终极反派"))
        assertTrue("上一幕非总纲时必须带【上一幕衔接】", prepAtIndex2.messages[1].content.contains("【上一幕衔接】"))

        // 零禁词校验
        CopyPolicyTest.TECH_BANNED.forEach { word ->
            assertFalse("召回抬头含禁词 $word", ChatEngine.RECALL_HEADER_WITH_SCRIPT.contains(word, ignoreCase = true))
        }
        CopyPolicyTest.PRONOUN_BANNED.forEach { pronoun ->
            assertFalse("召回抬头含禁用代词 $pronoun", ChatEngine.RECALL_HEADER_WITH_SCRIPT.contains(pronoun))
        }

        // 情形 3：经过 2 轮对话后（turnsSinceAdvance=2），index=2 允许输出自动翻页暗号
        repeat(2) {
            app.scriptRepository.recordTurnResult(
                scriptId = doc.id,
                expectedSectionIndex = 2,
                assistantMessageId = "a-$it",
                sceneAdvanceTriggered = false,
                isRegenerate = false,
            )
        }
        val prepAfterProtection = app.engine.prepare(
            thread = thread,
            characterId = character.id,
            userText = "我们继续看。",
        )
        assertTrue(prepAfterProtection.scriptAllowAutoAdvance)
        assertTrue(prepAfterProtection.messages[1].content.contains("【幕间推进规则】"))

        // 情形 4：切到 LIBRARY 资料库模式且位于 index=1 时，可全本检索包括 index=3 的内容
        app.database.openHelper.writableDatabase.execSQL(
            "UPDATE `script_doc` SET `retrievalMode` = '${ScriptRetrievalMode.LIBRARY}' WHERE `id` = '${doc.id}'",
        )
        val prepLibrary = app.engine.prepare(
            thread = thread,
            characterId = character.id,
            userText = "终极反派藏身钟楼顶层是哪一幕？",
        )
        val libraryRecall = prepLibrary.messages.firstOrNull {
            it.role == "system" && it.content.contains("摘录")
        }
        requireNotNull(libraryRecall)
        assertTrue(libraryRecall.content.contains("[剧本 · 第三幕 终章揭秘]"))
        assertTrue(libraryRecall.content.contains("终极反派"))

        // 情形 5：切回 SCENE 模式并跳到最后一幕（index=3），allowAutoAdvance=false
        app.database.openHelper.writableDatabase.execSQL(
            "UPDATE `script_doc` SET `retrievalMode` = '${ScriptRetrievalMode.SCENE}' WHERE `id` = '${doc.id}'",
        )
        app.scriptRepository.jumpToSection(doc.id, targetIndex = 3)
        repeat(2) {
            app.scriptRepository.recordTurnResult(
                scriptId = doc.id,
                expectedSectionIndex = 3,
                assistantMessageId = "b-$it",
                sceneAdvanceTriggered = false,
                isRegenerate = false,
            )
        }
        val prepLastScene = app.engine.prepare(
            thread = thread,
            characterId = character.id,
            userText = "打开账簿吧。",
        )
        val lastSys2 = prepLastScene.messages[1].content
        assertFalse("最后一幕不允许输出翻页暗号", prepLastScene.scriptAllowAutoAdvance)
        assertTrue("上一幕非总纲时必须带【上一幕衔接】", lastSys2.contains("【上一幕衔接】"))
        assertTrue(lastSys2.contains("暴雨敲打窗棂"))
        assertFalse(lastSys2.contains("【幕间推进规则】"))
    }

    @Test
    fun `纯聊天召回保持原有抬头不变`() = runBlocking {
        val app = AppContainer(context)
        container = app
        val (character, thread) = app.characters.createWithThread(
            name = "林晚",
            persona = "修表匠。",
        )
        val text = "去年冬天我们在西湖断桥喝过热桂花茶，聊到老城区的旧书店。"
        val chunkId = "chat-chunk-1"
        val ts = 1_700_000_000_000L
        app.memory.saveChunks(
            chunks = listOf(
                ChunkEntity(
                    id = chunkId,
                    threadId = thread.id,
                    segmentId = "seg-chat",
                    text = text,
                    firstMessageAt = ts,
                    lastMessageAt = ts,
                    messageIds = "u1,a1",
                    dim = 0,
                    vec = ByteArray(0),
                    scale = 1f,
                    model = "none",
                    createdAt = ts,
                    sourceKind = ChunkSourceKind.CHAT,
                    scriptSectionId = null,
                ),
            ),
            terms = BigramIndex.terms(text).map { term ->
                ChunkTermEntity(term = term, chunkId = chunkId, threadId = thread.id, weight = 1)
            },
        )

        val prepared = app.engine.prepare(
            thread = thread,
            characterId = character.id,
            userText = "还记得西湖断桥和桂花茶吗？",
        )
        val recallMsg = prepared.messages.firstOrNull { it.role == "system" && it.content.contains("桂花茶") }
        requireNotNull(recallMsg)
        assertTrue(recallMsg.content.startsWith(ChatEngine.RECALL_HEADER_CHAT_ONLY))
        assertFalse(recallMsg.content.contains("[剧本"))
    }

    @Test
    fun `recallCandidates 保留纯聊天向量召回且 ScriptSearchStore 精准排除总纲与后续幕`() = runBlocking {
        val app = AppContainer(context)
        container = app
        val (_, thread) = app.characters.createWithThread(
            name = "林晚",
            persona = "修表匠。",
        )

        val doc = app.scriptRepository.replaceScript(
            threadId = thread.id,
            title = "测试剧本",
            sourceFileName = null,
            sourceFormat = "PASTE",
            sections = listOf(
                ScriptSectionDraft("第 1 幕 排除", "青铜怀表暗藏秘密机关。", isOutline = true),
                ScriptSectionDraft("第 2 幕 保留", "青铜怀表指针指向北方。", isOutline = false),
                ScriptSectionDraft("第 3 幕 未来", "青铜怀表最终开启秘境。", isOutline = false),
                ScriptSectionDraft("第 4 幕 铺垫", "集市上人来人往，茶楼里说书声不断。", isOutline = false),
                ScriptSectionDraft("第 5 幕 过渡", "傍晚的街道灯火初上，微风拂过石桥。", isOutline = false),
                ScriptSectionDraft("第 6 幕 闲谈", "老街尽头的桂花糕店排起了长队。", isOutline = false),
                ScriptSectionDraft("第 7 幕 尾声", "天边泛起鱼肚白，一切归于平静。", isOutline = false),
            ),
        )
        val sections = app.scriptRepository.getSections(doc.id)
        assertTrue("v12 剧本不写入 chunk 表", app.database.chunkDao().scriptChunksPendingVector(thread.id).isEmpty())

        val ftsHits = app.scriptSearchStore.search(
            scriptId = doc.id,
            queryText = "青铜怀表",
            maxOrderExclusive = 2,
            excludeOutline = true,
            limit = 5,
        )
        assertEquals(listOf(sections[1].id), ftsHits.map { it.sectionId })

        // CHAT chunk 向量召回与大排除集路径不受影响
        val qVec = floatArrayOf(1f, 0f, 0f, 0f)
        val qBytes = VectorMath.quantizeInt8(qVec)
        val chatText = "青铜怀表和旧书店的聊天记忆"
        app.memory.saveChunks(
            chunks = listOf(
                ChunkEntity(
                    id = "chat-vec-1",
                    threadId = thread.id,
                    segmentId = thread.activeSegmentId!!,
                    text = chatText,
                    firstMessageAt = 1_000L,
                    lastMessageAt = 1_000L,
                    messageIds = "u1,a1",
                    dim = qBytes.dim,
                    vec = qBytes.bytes,
                    scale = qBytes.scale,
                    model = "test-embed",
                    createdAt = 1_000L,
                    sourceKind = ChunkSourceKind.CHAT,
                    scriptSectionId = null,
                ),
            ),
            terms = BigramIndex.terms(chatText).map { term ->
                ChunkTermEntity(term = term, chunkId = "chat-vec-1", threadId = thread.id, weight = 1)
            },
        )

        val queryTerms = BigramIndex.terms("青铜怀表旧书店").toList()
        val filteredNormal = app.memory.recallCandidates(
            threadId = thread.id,
            queryVec = qVec,
            queryTerms = queryTerms,
            excludedScriptSectionIds = setOf(sections[0].id),
        )
        assertEquals(listOf("chat-vec-1"), filteredNormal.map { it.id })

        val largeExcluded = (1..460).map { "fake-sec-$it" }.toSet() + sections[0].id
        val filteredLarge = app.memory.recallCandidates(
            threadId = thread.id,
            queryVec = qVec,
            queryTerms = queryTerms,
            excludedScriptSectionIds = largeExcluded,
        )
        assertEquals(listOf("chat-vec-1"), filteredLarge.map { it.id })
    }

    @Test
    fun `recent turns query prevents missing character setting and library mode blocks auto advance`() = runBlocking {
        val app = AppContainer(context)
        container = app
        val (character, thread) = app.characters.createWithThread(
            name = "林晚",
            persona = "修表匠。",
        )

        val doc = app.scriptRepository.replaceScript(
            threadId = thread.id,
            title = "古钟双城",
            sourceFileName = "dual.txt",
            sourceFormat = "TXT",
            sections = listOf(
                ScriptSectionDraft("序章 人物", "背景概述。", isOutline = true),
                ScriptSectionDraft("第一幕 旧库", "沈策的左手腕戴着一枚裂开表盖的银质怀表。", isOutline = false),
                ScriptSectionDraft("第二幕 雨巷", "雨巷尽头灯火微弱。", isOutline = false),
                ScriptSectionDraft("第三幕 终局", "大钟楼地下藏着密室机关。", isOutline = false),
            ),
            autoAdvance = true,
            retrievalMode = ScriptRetrievalMode.SCENE,
            aiRoleMode = ScriptAiRoleMode.DIRECTOR,
            userRoleName = "顾清",
        )

        // 停在第 2 幕（index=2），近期 2 轮对话提到了“沈策”与“银质怀表”
        app.scriptRepository.jumpToSection(doc.id, targetIndex = 2)
        val segId = thread.activeSegmentId!!
        app.chat.append(thread.id, segId, "user", "刚才走过去的银质怀表主人是不是沈策？", tokens = 16)
        app.chat.append(thread.id, segId, "assistant", "看背影很像，TA刚才一直在门口张望。", tokens = 16)

        // 本轮用户只用短追问（无重复人名，且字数 < 10）→ 近 2~3 轮拼词仍应命中第 1 幕，且不剧透第 3 幕
        val prepShortFollowUp = app.engine.prepare(
            thread = thread,
            characterId = character.id,
            userText = "那再追问两句。",
        )
        val firstSystem = prepShortFollowUp.messages[0].content
        assertTrue(firstSystem.contains("【剧本演出规则】"))
        assertTrue(firstSystem.contains("导演与群像演绎者"))
        assertTrue(firstSystem.contains("用户扮演「顾清」"))
        assertTrue(firstSystem.contains("严禁替用户代打"))

        val sceneRecall = prepShortFollowUp.messages.firstOrNull {
            it.role == "system" && it.content.contains("摘录")
        }
        requireNotNull(sceneRecall) { "近 2~3 轮拼词应命中第一幕沈策的银质怀表设定" }
        assertTrue(sceneRecall.content.contains("[剧本 · 第一幕 旧库]"))
        assertTrue(sceneRecall.content.contains("裂开表盖的银质怀表"))
        assertFalse("SCENE 模式严禁剧透第 3 幕", sceneRecall.content.contains("密室机关"))

        // 切到 LIBRARY 模式并满足 2 轮保护期：即使 autoAdvance=true，也禁止输出自动翻页暗号与自动翻页
        app.scriptRepository.updateScriptRoleAndMode(
            scriptId = doc.id,
            retrievalMode = ScriptRetrievalMode.LIBRARY,
            aiRoleMode = ScriptAiRoleMode.PLAY_CHARACTER,
            aiRoleName = "沈策",
            userRoleName = null,
        )
        repeat(2) {
            val outcome = app.scriptRepository.recordTurnResult(
                scriptId = doc.id,
                expectedSectionIndex = 2,
                assistantMessageId = "lib-$it",
                sceneAdvanceTriggered = true,
                isRegenerate = false,
            )
            assertTrue("LIBRARY 模式下即使触发标记也绝不自动翻页", outcome is TurnAdvanceOutcome.Stayed)
        }
        val prepLibrary = app.engine.prepare(
            thread = thread,
            characterId = character.id,
            userText = "大钟楼地下的密室机关在书里写在哪一幕？",
        )
        assertFalse("LIBRARY 模式禁止 allowAutoAdvance", prepLibrary.scriptAllowAutoAdvance)
        assertFalse("LIBRARY 模式禁止注入幕间推进规则", prepLibrary.messages[1].content.contains("【幕间推进规则】"))
        assertTrue(prepLibrary.messages[0].content.contains("专职扮演书中的角色「沈策」"))
        assertTrue(prepLibrary.messages[0].content.contains("用户以自己本人进入故事"))
        val libraryRecall = prepLibrary.messages.firstOrNull {
            it.role == "system" && it.content.contains("摘录")
        }
        requireNotNull(libraryRecall)
        assertTrue(libraryRecall.content.contains("[剧本 · 第三幕 终局]"))
    }

    private companion object {
        const val APP_DB_NAME = "pulsez.db"
    }
}
