package cc.pulsez.app.script

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cc.pulsez.app.data.db.ChunkEntity
import cc.pulsez.app.data.db.ChunkSourceKind
import cc.pulsez.app.data.db.ChunkTermEntity
import cc.pulsez.app.data.db.ImportBatchEntity
import cc.pulsez.app.data.db.ImportBatchGroupEntity
import cc.pulsez.app.data.db.ImportSourceSessionEntity
import cc.pulsez.app.data.db.MessageEntity
import cc.pulsez.app.data.db.PulsezDatabase
import cc.pulsez.app.data.db.SegmentEntity
import cc.pulsez.app.data.repo.CharacterRepository
import cc.pulsez.app.data.repo.ImportRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScriptRepositoryTest {

    private lateinit var db: PulsezDatabase
    private lateinit var searchStore: Fts4ScriptSearchStore
    private lateinit var repo: ScriptRepository
    private lateinit var threadId: String
    private lateinit var characterId: String
    private lateinit var segmentId: String

    @Before
    fun setUp() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, PulsezDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val raw = db.openHelper.writableDatabase
        PulsezDatabase.installRoleDeletionGuards(raw)
        PulsezDatabase.installScriptDeletionGuards(raw)
        searchStore = Fts4ScriptSearchStore(db)
        repo = ScriptRepository(db, searchStore)
        val (role, thread) = CharacterRepository(db).createWithThread("阿淮", "温和")
        characterId = role.id
        threadId = thread.id
        segmentId = thread.activeSegmentId!!
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun replaceAndDeleteScriptManageFtsWithoutPollutingChatOrWritingChunks() = runBlocking {
        // Seed existing CHAT chunk
        db.chunkDao().insertAll(
            listOf(
                ChunkEntity(
                    id = "chat-chunk-1",
                    threadId = threadId,
                    segmentId = segmentId,
                    text = "昨天一起喝了热茶",
                    firstMessageAt = 1_000L,
                    lastMessageAt = 1_000L,
                    messageIds = "m-chat-1",
                    dim = 0,
                    vec = ByteArray(0),
                    scale = 1f,
                    model = "none",
                    createdAt = 1_000L,
                    sourceKind = ChunkSourceKind.CHAT,
                    scriptSectionId = null,
                ),
            ),
        )
        db.chunkDao().insertTerms(
            listOf(ChunkTermEntity("热茶", "chat-chunk-1", threadId, 1)),
        )

        val longPara = "雨夜的钟楼里藏着一枚生锈的怀表，表盖内侧刻着阿淮的名字与日期。"
        val doc1 = repo.replaceScript(
            threadId = threadId,
            title = "钟楼谜影",
            sourceFileName = "tower.txt",
            sourceFormat = "TXT",
            sections = listOf(
                ScriptSectionDraft("世界观设定", "城市终年落雨，钟楼禁止靠近。", isOutline = true),
                ScriptSectionDraft("第一幕 码头", "雾气弥漫在码头尽头。", isOutline = false),
                ScriptSectionDraft("第二幕 钟楼", longPara.repeat(20), isOutline = false),
            ),
            extraOutline = "主角是阿淮。",
            now = 2_000L,
        )

        val sections1 = repo.getSections(doc1.id)
        assertEquals(3, sections1.size)
        assertEquals(listOf(sections1[0].id), repo.getOutlineSectionIds(doc1.id))
        assertEquals("第一幕 码头", repo.getSectionByOrder(doc1.id, 1)?.title)
        assertEquals(2, repo.getSectionsByIds(listOf(sections1[0].id, sections1[2].id)).size)

        // v12: script sections are NEVER written into chunk/chunk_term; guard blocks SCRIPT chunks
        assertTrue(db.chunkDao().scriptChunksPendingVector(threadId).isEmpty())
        assertTrue(searchStore.hasIndexForScript(doc1.id))
        assertTrue(
            "guard_live_script_chunk_insert must reject SCRIPT chunks",
            runCatching {
                db.chunkDao().insertAll(
                    listOf(
                        ChunkEntity(
                            id = "bad-script-chunk",
                            threadId = threadId,
                            segmentId = "script:${doc1.id}",
                            text = "非法剧本块",
                            firstMessageAt = 0L,
                            lastMessageAt = 0L,
                            messageIds = "",
                            dim = 0,
                            vec = ByteArray(0),
                            scale = 1f,
                            model = "none",
                            createdAt = 1L,
                            sourceKind = ChunkSourceKind.SCRIPT,
                            scriptSectionId = sections1[1].id,
                        ),
                    ),
                )
            }.isFailure,
        )

        // Verify FTS search respects excludeOutline & maxOrderExclusive
        val libraryHits = searchStore.search(
            scriptId = doc1.id,
            queryText = "钟楼怀表",
            maxOrderExclusive = null,
            excludeOutline = true,
            limit = 5,
        )
        assertEquals(listOf(sections1[2].id), libraryHits.map { it.sectionId })

        val spoilerBlocked = searchStore.search(
            scriptId = doc1.id,
            queryText = "钟楼怀表",
            maxOrderExclusive = 2,
            excludeOutline = true,
            limit = 5,
        )
        assertTrue(spoilerBlocked.isEmpty())

        // Replace script atomically removes old script_fts & rows while keeping CHAT chunk
        val doc2 = repo.replaceScript(
            threadId = threadId,
            title = "新剧本",
            sourceFileName = null,
            sourceFormat = "PASTE",
            sections = listOf(ScriptSectionDraft("序幕", "阳光明媚的早晨。", isOutline = false)),
            now = 3_000L,
        )
        assertNull(repo.getScriptById(doc1.id))
        assertTrue(repo.getSections(doc1.id).isEmpty())
        assertFalse(searchStore.hasIndexForScript(doc1.id))
        assertTrue(searchStore.hasIndexForScript(doc2.id))
        assertEquals(doc2.id, repo.getScript(threadId)?.id)
        assertNotNull(db.chunkDao().byIds(listOf("chat-chunk-1")).singleOrNull())

        // Delete script clears script rows & script_fts while preserving CHAT chunk
        repo.deleteScript(threadId)
        assertNull(repo.getScript(threadId))
        assertFalse(searchStore.hasIndexForScript(doc2.id))
        assertEquals(listOf("chat-chunk-1"), db.chunkDao().byIds(listOf("chat-chunk-1")).map { it.id })
    }

    @Test
    fun recordTurnResultEnforcesRhythmProtectionConcurrencyAndRegenerateRollback() = runBlocking {
        val doc = repo.replaceScript(
            threadId = threadId,
            title = "双幕剧",
            sourceFileName = null,
            sourceFormat = "PASTE",
            sections = listOf(
                ScriptSectionDraft("第一幕", "开场剧情", false),
                ScriptSectionDraft("第二幕", "高潮剧情", false),
                ScriptSectionDraft("第三幕", "尾声剧情", false),
            ),
            now = 1_000L,
        )

        // Mismatched expectedSectionIndex -> Skipped
        val skipped = repo.recordTurnResult(
            scriptId = doc.id,
            expectedSectionIndex = 1,
            assistantMessageId = "a-0",
            sceneAdvanceTriggered = true,
            isRegenerate = false,
            now = 1_100L,
        )
        assertEquals(TurnAdvanceOutcome.Skipped, skipped)

        // Turn 1 (turnsSinceAdvance 0 -> 1): blocked by rhythm protection even if triggered
        val stay1 = repo.recordTurnResult(doc.id, 0, "a-1", sceneAdvanceTriggered = true, isRegenerate = false, now = 1_200L)
        assertTrue(stay1 is TurnAdvanceOutcome.Stayed)
        assertEquals(1, (stay1 as TurnAdvanceOutcome.Stayed).doc.turnsSinceAdvance)
        assertEquals(0, stay1.doc.currentSectionIndex)

        // Regenerate on non-advancing reply must NOT increment turnsSinceAdvance
        val regenStay = repo.recordTurnResult(doc.id, 0, "a-1b", sceneAdvanceTriggered = false, isRegenerate = true, now = 1_250L)
        assertEquals(1, (regenStay as TurnAdvanceOutcome.Stayed).doc.turnsSinceAdvance)

        // Turn 2 (turnsSinceAdvance 1 -> 2): still protected on this turn
        val stay2 = repo.recordTurnResult(doc.id, 0, "a-2", sceneAdvanceTriggered = false, isRegenerate = false, now = 1_300L)
        assertEquals(2, (stay2 as TurnAdvanceOutcome.Stayed).doc.turnsSinceAdvance)

        // Turn 3 (turnsSinceAdvance == 2): advances to section 1
        val adv1 = repo.recordTurnResult(doc.id, 0, "a-3", sceneAdvanceTriggered = true, isRegenerate = false, now = 1_400L)
        assertTrue(adv1 is TurnAdvanceOutcome.Advanced)
        adv1 as TurnAdvanceOutcome.Advanced
        assertEquals(1, adv1.doc.currentSectionIndex)
        assertEquals(0, adv1.doc.turnsSinceAdvance)
        assertEquals("a-3", adv1.doc.lastAdvanceAssistantMessageId)
        assertEquals(0, adv1.doc.previousSectionIndex)
        assertEquals("第二幕", adv1.newSection.title)
        assertEquals(3, adv1.totalSections)

        // Mismatched assistantMessageId does not rollback
        assertFalse(repo.rollbackAdvanceIfMatches(doc.id, "other-msg", now = 1_450L))
        assertEquals(1, repo.getScript(threadId)?.currentSectionIndex)

        // Matching assistantMessageId rolls back to 0 with turnsSinceAdvance = 2
        assertTrue(repo.rollbackAdvanceIfMatches(doc.id, "a-3", now = 1_500L))
        val rolledBack = repo.getScript(threadId)!!
        assertEquals(0, rolledBack.currentSectionIndex)
        assertEquals(2, rolledBack.turnsSinceAdvance)
        assertNull(rolledBack.lastAdvanceAssistantMessageId)
        assertNull(rolledBack.previousSectionIndex)

        // Manual jumpToSection resets turnsSinceAdvance and rollback markers
        val jumped = repo.jumpToSection(doc.id, 2, now = 1_600L)!!
        assertEquals(2, jumped.currentSectionIndex)
        assertEquals(0, jumped.turnsSinceAdvance)
        assertNull(jumped.lastAdvanceAssistantMessageId)

        // On last section (index 2), even after 2 turns with autoAdvance=true, cannot advance past last section
        repo.recordTurnResult(doc.id, 2, "a-4", false, false, now = 1_700L)
        repo.recordTurnResult(doc.id, 2, "a-5", false, false, now = 1_800L)
        val stayLast = repo.recordTurnResult(doc.id, 2, "a-6", true, false, now = 1_900L)
        assertTrue(stayLast is TurnAdvanceOutcome.Stayed)
        assertEquals(2, (stayLast as TurnAdvanceOutcome.Stayed).doc.currentSectionIndex)
    }

    @Test
    fun replaceScriptIndexesManySectionsInBatchesLocallyWithoutEmbeddings() = runBlocking {
        // Create 60 sections (> FTS_BATCH_SIZE 50) to verify multi-batch FTS indexing
        val drafts = (0 until 60).map { i ->
            val clue = if (i == 7) "翡翠印章藏在密匣底层。" else "普通剧情段落编号 $i。"
            ScriptSectionDraft("第 ${i + 1} 幕", clue, false)
        }
        val doc = repo.replaceScript(
            threadId = threadId,
            title = "六十幕",
            sourceFileName = null,
            sourceFormat = "PASTE",
            sections = drafts,
            now = 2_000L,
        )

        assertTrue(db.chunkDao().scriptChunksPendingVector(threadId).isEmpty())
        assertTrue(searchStore.hasIndexForScript(doc.id))
        val hits = searchStore.search(doc.id, "翡翠印章", maxOrderExclusive = 20, excludeOutline = true, limit = 3)
        assertEquals(1, hits.size)
        assertEquals(7, hits.single().orderIndex)
    }

    @Test
    fun importUndoDoesNotDeleteNewCharacterThreadIfScriptIsAttached() = runBlocking {
        // Build a synthetic newly-created role import batch on a fresh thread with an attached script
        val (newRole, newThread) = CharacterRepository(db).createWithThread("导入角色", "人设")
        val importSegId = "seg-import-1"
        db.segmentDao().upsert(
            SegmentEntity(
                id = importSegId,
                threadId = newThread.id,
                ordinal = 1,
                summary = null,
                styleNotes = null,
                firstMessageAt = 100L,
                lastMessageAt = 100L,
                tokenSum = 2,
                state = "OPEN",
                batonReason = "IMPORT",
                createdAt = 100L,
            ),
        )
        db.messageDao().upsert(
            MessageEntity(
                id = "imp-msg-1",
                threadId = newThread.id,
                segmentId = importSegId,
                role = "user",
                content = "旧事",
                tokens = 2,
                emotion = null,
                status = "OK",
                draft = null,
                usageIn = null,
                usageOut = null,
                previousContent = null,
                createdAt = 100L,
            ),
        )
        db.importBatchDao().upsertBatch(
            ImportBatchEntity(
                id = "batch-1",
                fingerprint = "fp-1",
                zipName = "ds.zip",
                createdAt = 100L,
                status = ImportRepository.BATCH_COMPLETE,
                postProcessStatus = ImportRepository.POST_PROCESS_DONE,
            ),
        )
        db.importBatchDao().upsertGroup(
            ImportBatchGroupEntity(
                id = "grp-1",
                batchId = "batch-1",
                targetCharacterId = newRole.id,
                targetThreadId = newThread.id,
                isNewCharacter = true,
                name = "导入角色",
                persona = "人设",
                status = ImportRepository.GROUP_SUCCESS,
                memoryFingerprint = null,
                beforeLastMessageAt = null,
                beforeLastExtractAt = 0L,
                beforeCharacterUpdatedAt = null,
                importLastMessageAt = 100L,
                importMessageCount = 1,
                errorCode = null,
            ),
        )
        db.importBatchDao().insertSource(
            ImportSourceSessionEntity(
                id = "src-1",
                batchId = "batch-1",
                targetCharacterId = newRole.id,
                targetThreadId = newThread.id,
                sourceSessionId = "s-1",
                title = "导入角色",
                sourceStartedAt = 100L,
                messageCount = 1,
                segmentId = importSegId,
                indexStatus = ImportRepository.INDEX_DONE,
            ),
        )

        repo.replaceScript(
            threadId = newThread.id,
            title = "后续剧本",
            sourceFileName = null,
            sourceFormat = "PASTE",
            sections = listOf(ScriptSectionDraft("第一幕", "主角登场", false)),
            now = 500L,
        )

        ImportRepository(db).undoBatch("batch-1")

        assertNotNull("thread with script must survive import undo", db.threadDao().byId(newThread.id))
        assertNotNull("character with script must survive import undo", db.characterDao().byId(newRole.id))
        assertNotNull("script_doc must survive import undo", repo.getScript(newThread.id))
        assertTrue(db.messageDao().allForThread(newThread.id).isEmpty())
    }

    @Test
    fun replaceScriptStoresGzipBlobAndOutlineToggleUpdatesFts() = runBlocking {
        val doc = repo.replaceScript(
            threadId = threadId,
            title = "GZIP与总纲测试",
            sourceFileName = null,
            sourceFormat = "PASTE",
            sections = listOf(
                ScriptSectionDraft("第1幕", "秘密武器是青铜折扇。", isOutline = false),
                ScriptSectionDraft("第2幕", "今天去茶馆喝茶。", isOutline = false),
            ),
            now = 1_000L,
        )
        val rawSec = repo.getSectionByOrder(doc.id, 0)!!
        assertEquals("", rawSec.content)
        assertNotNull(rawSec.contentBlob)
        assertEquals("秘密武器是青铜折扇。", ScriptSectionContentCodec.decode(rawSec.content, rawSec.contentBlob))

        assertEquals(1, searchStore.search(doc.id, "青铜折扇", null, excludeOutline = true, limit = 5).size)
        assertTrue(repo.setSectionOutline(rawSec.id, isOutline = true, now = 2_000L))
        assertTrue(searchStore.search(doc.id, "青铜折扇", null, excludeOutline = true, limit = 5).isEmpty())
        assertTrue(repo.setSectionOutline(rawSec.id, isOutline = false, now = 3_000L))
        assertEquals(1, searchStore.search(doc.id, "青铜折扇", null, excludeOutline = true, limit = 5).size)
    }

    @Test
    fun searchSectionsByTitleAndContentMergesRanksFiltersSpoilersAndHandlesEmptyOrPunctuation() = runBlocking {
        // 说明：ScriptSearchTokenizer 对连续 CJK（>=2 字）仅生成 2-gram，不会生成单字 1-gram。
        // 因此查询单字「桥」时：
        // - 标题含「桥」的幕只走 title LIKE 命中（TITLE）；
        // - 查询双字「密匣」时：标题与正文都含「密匣」-> BOTH；仅正文含「密匣」-> CONTENT；
        //   且 orderIndex >= maxOrderExclusive 的后续幕必须被防剧透截断（标题路与正文路均不可泄露）。
        val doc = repo.replaceScript(
            threadId = threadId,
            title = "联合搜索测试",
            sourceFileName = null,
            sourceFormat = "PASTE",
            sections = listOf(
                ScriptSectionDraft("第1幕：普通开场", "主角推开木门。", isOutline = false),
                ScriptSectionDraft("第2幕：密匣线索", "桌案上只有一盏旧灯。", isOutline = false),
                ScriptSectionDraft("第3幕：雨夜小桥", "桥边并无异常。", isOutline = false),
                ScriptSectionDraft("第4幕：山庄阁楼", "密匣藏在横梁暗格，密匣上刻着古篆，密匣锁扣生锈。", isOutline = false),
                ScriptSectionDraft("第5幕：密匣启封", "第5幕的密匣终于打开，露出一枚玄铁令。", isOutline = false),
                ScriptSectionDraft("第6幕：终局密室", "玄铁令与密匣一起沉入井底。", isOutline = false),
            ),
            now = 1_000L,
        )
        val sections = repo.getSections(doc.id)

        // 空串 / 纯空白 / 纯标点安全返回空列表
        assertTrue(repo.searchSectionsByTitleAndContent(doc.id, "").isEmpty())
        assertTrue(repo.searchSectionsByTitleAndContent(doc.id, "   \n\t  ").isEmpty())
        assertTrue(repo.searchSectionsByTitleAndContent(doc.id, "……！？*** \"\" ()").isEmpty())

        // maxOrderExclusive = 4（当前演到第 4 幕 idx=3 之前/含 idx=3，不含第 5/6 幕 idx=4,5）
        // 查询「密匣」：
        // - 第2幕（idx=1）：标题含「密匣」且 FTS 索引含标题词 -> BOTH（排最前）
        // - 第4幕（idx=3）：仅正文含「密匣」-> CONTENT（在 BOTH 之后）
        // - 第5/6幕（idx=4,5）：严格被 maxOrderExclusive=4 截断，无论标题还是正文都不得泄露
        val sceneMatches = repo.searchSectionsByTitleAndContent(
            scriptId = doc.id,
            query = "密匣",
            maxOrderExclusive = 4,
            limit = 100,
        )
        // 换一个明确区分 TITLE / CONTENT / BOTH 的全本场景前先验证防剧透截断
        assertEquals(listOf(sections[1].id, sections[3].id), sceneMatches.map { it.meta.id })
        assertEquals(ScriptSectionMatchSource.BOTH, sceneMatches[0].matchSource)
        assertEquals(ScriptSectionMatchSource.CONTENT, sceneMatches[1].matchSource)

        // 传入 maxOrderExclusive = null（全本/资料库模式）：第5幕(BOTH) 与第6幕(CONTENT) 均可见，且 BOTH 排在 CONTENT 前
        val fullMatches = repo.searchSectionsByTitleAndContent(
            scriptId = doc.id,
            query = "密匣",
            maxOrderExclusive = null,
            limit = 100,
        )
        assertEquals(
            listOf(sections[1].id, sections[4].id, sections[3].id, sections[5].id),
            fullMatches.map { it.meta.id },
        )
        assertEquals(
            listOf(
                ScriptSectionMatchSource.BOTH,
                ScriptSectionMatchSource.BOTH,
                ScriptSectionMatchSource.CONTENT,
                ScriptSectionMatchSource.CONTENT,
            ),
            fullMatches.map { it.matchSource },
        )

        // 单字标题查询「桥」：第3幕标题含「小桥」（2-gram 为「小桥」，无 1-gram「桥」），正文「桥边」2-gram 亦为「桥边」
        // -> FTS 不命中，仅标题 LIKE 命中，标为 TITLE
        val titleOnlyMatches = repo.searchSectionsByTitleAndContent(
            scriptId = doc.id,
            query = "桥",
            maxOrderExclusive = null,
            limit = 100,
        )
        assertEquals(listOf(sections[2].id), titleOnlyMatches.map { it.meta.id })
        assertEquals(ScriptSectionMatchSource.TITLE, titleOnlyMatches.single().matchSource)

        // 使用独立 ascii/混合词验证 BOTH -> TITLE -> CONTENT 完整排序（第1幕只命中标题？用注入假 FTS 测试或单字）
        // 再验证仅正文命中「玄铁令」时，防剧透 maxOrderExclusive = 5 屏蔽第5/6幕，null 时第5/6幕均命中为 CONTENT
        assertTrue(repo.searchSectionsByTitleAndContent(doc.id, "玄铁令", maxOrderExclusive = 4).isEmpty())
        val contentOnlyFull = repo.searchSectionsByTitleAndContent(doc.id, "玄铁令", maxOrderExclusive = null)
        assertEquals(setOf(sections[4].id, sections[5].id), contentOnlyFull.map { it.meta.id }.toSet())
        assertTrue(contentOnlyFull.all { it.matchSource == ScriptSectionMatchSource.CONTENT })
    }
}
