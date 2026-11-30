package cc.pulsez.app.importer.deepseek

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cc.pulsez.app.core.ChatEngine
import cc.pulsez.app.core.EmbedPort
import cc.pulsez.app.core.ImportIndexer
import cc.pulsez.app.core.ImportMemoryConsolidator
import cc.pulsez.app.core.ImportMessage
import cc.pulsez.app.data.db.ChunkEntity
import cc.pulsez.app.data.db.ChunkSourceKind
import cc.pulsez.app.data.db.ChunkTermEntity
import cc.pulsez.app.data.db.MemoryItemEntity
import cc.pulsez.app.data.db.PulsezDatabase
import cc.pulsez.app.data.db.ScriptDocStatus
import cc.pulsez.app.data.repo.CharacterRepository
import cc.pulsez.app.data.repo.ChatRepository
import cc.pulsez.app.data.repo.ImportBatchGroupPlan
import cc.pulsez.app.data.repo.ImportBatchPlan
import cc.pulsez.app.data.repo.ImportBatchWindowPlan
import cc.pulsez.app.data.repo.ImportRepository
import cc.pulsez.app.data.repo.MemoryRepository
import cc.pulsez.app.data.settings.ImportPrefs
import cc.pulsez.app.script.Fts4ScriptSearchStore
import cc.pulsez.app.script.ScriptRepository
import cc.pulsez.app.script.ScriptSectionContentCodec
import cc.pulsez.app.script.ScriptSectionDraft
import cc.pulsez.app.ui.importer.DeepSeekImportUiState
import cc.pulsez.app.ui.importer.ImportGroupOption
import cc.pulsez.app.ui.importer.ImportGroupRoutingTier
import cc.pulsez.app.ui.importer.ImportRoutingCopy
import cc.pulsez.app.ui.importer.evaluateImportGroupRouting
import cc.pulsez.app.ui.importer.recomputeGroupRouting
import cc.pulsez.app.ui.importer.undoConfirmationText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DeepSeekScriptRoutingTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var db: PulsezDatabase
    private lateinit var memory: MemoryRepository
    private lateinit var searchStore: Fts4ScriptSearchStore
    private lateinit var scriptRepo: ScriptRepository
    private lateinit var importRepo: ImportRepository
    private lateinit var importPrefs: ImportPrefs

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private val manifestJson = """{"export_format_version":3}"""

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, PulsezDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val raw = db.openHelper.writableDatabase
        PulsezDatabase.installRoleDeletionGuards(raw)
        PulsezDatabase.installScriptDeletionGuards(raw)
        memory = MemoryRepository(db)
        searchStore = Fts4ScriptSearchStore(db)
        scriptRepo = ScriptRepository(db, searchStore)
        importRepo = ImportRepository(db, searchStore)
        importPrefs = ImportPrefs(context)
        runBlocking { importPrefs.clearAll() }
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun buildImporter(
        embedCalls: MutableList<List<String>> = mutableListOf(),
        embedConfigured: Boolean = false,
        embedConsent: Boolean = false,
    ): DeepSeekImporter {
        val indexer = ImportIndexer(
            loadMessages = { ids ->
                db.messageDao().byIds(ids).map { m ->
                    ImportMessage(m.id, m.role, m.content, m.createdAt)
                }
            },
            saveChunks = { chunks, terms -> memory.saveChunks(chunks, terms) },
            embed = EmbedPort { texts ->
                embedCalls += texts
                texts.map { FloatArray(4) { 1f } }
            },
            embedModel = { "test-embed" },
            embedConfigured = { embedConfigured },
            embedConfigFingerprint = { "test-fp" },
            loadBatchChunks = { batchId, segmentId, chunkIds ->
                importRepo.loadBatchChunksIfActive(batchId, segmentId, chunkIds)
            },
            saveBatchChunks = { batchId, chunks, terms, sourceIndexComplete ->
                importRepo.saveBatchChunksIfActive(batchId, chunks, terms, sourceIndexComplete)
            },
        )
        val consolidator = ImportMemoryConsolidator(
            loadMessages = { emptyList() },
            applyPatch = { _, _ -> false },
            completeJson = { _, _ -> "{}" },
            recordUsage = { _, _ -> },
            costOf = { _, _ -> 0.0 },
            loadProgress = { null },
            saveProgress = {},
            clearProgress = {},
        )
        return DeepSeekImporter(
            repo = importRepo,
            prefs = importPrefs,
            indexer = indexer,
            consolidator = consolidator,
            database = db,
            embedConsent = { embedConsent },
            scriptRepository = scriptRepo,
        )
    }

    private fun buildSessionJson(
        id: String,
        title: String?,
        startIso: String,
        turns: List<Pair<String, String>>,
    ): String {
        val start = Instant.parse(startIso)
        val msgs = turns.mapIndexed { idx, (role, content) ->
            val msgId = idx + 1
            val parentId = if (idx == 0) "null" else idx.toString()
            val dsRole = if (role == DeepSeekTurn.ROLE_USER) "USER" else "ASSISTANT"
            val fragType = if (role == DeepSeekTurn.ROLE_USER) "REQUEST" else "RESPONSE"
            val at = start.plusSeconds(idx * 10L).toString()
            val escaped = kotlinx.serialization.json.JsonPrimitive(content).toString()
            """{"id":$msgId,"parent_id":$parentId,"role":"$dsRole","status":"FINISHED","inserted_at":"$at","fragments":[{"type":"$fragType","content":$escaped}]}"""
        }.joinToString(",")
        val end = start.plusSeconds(turns.size * 10L).toString()
        val titleJson = if (title == null) "null" else kotlinx.serialization.json.JsonPrimitive(title).toString()
        return """{"id":"$id","title":$titleJson,"current_message_id":${turns.size},"inserted_at":"$startIso","updated_at":"$end","messages":[$msgs]}"""
    }

    private fun writeZip(
        fileName: String,
        entries: List<Pair<String, ByteArray>>,
    ): File {
        val file = File(tempFolder.root, fileName)
        ZipOutputStream(file.outputStream()).use { out ->
            for ((name, bytes) in entries) {
                out.putNextEntry(ZipEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
        }
        return file
    }

    @Test
    fun `zip limits allow up to 32 MiB per entry and 2 GiB total while keeping 2000x bomb ratio`() {
        val defaults = ZipLimits.DEFAULT
        assertEquals(32L * 1024 * 1024, defaults.entryBytes)
        assertEquals(2L * 1024 * 1024 * 1024, defaults.totalBytes)
        assertEquals(2_000L, defaults.maxRatio)
        assertEquals(300L * 1024 * 1024, defaults.zipBytes)

        // > 16 MiB (17 MiB) with non-repeating random-ish payload (< 2000:1 compression ratio) succeeds
        val rng = java.util.Random(42L)
        val payloadSize = 17 * 1024 * 1024
        val chars = CharArray(payloadSize) { ('a' + rng.nextInt(26)) }
        val bigText = String(chars)
        val bigSession = """{"id":"big-1","title":"超大单窗","current_message_id":1,"inserted_at":"2026-01-01T00:00:00Z","messages":[{"id":1,"parent_id":null,"role":"USER","status":"FINISHED","inserted_at":"2026-01-01T00:00:00Z","fragments":[{"type":"REQUEST","content":"$bigText"}]}]}"""
        val bigZip = writeZip(
            "big-17m.zip",
            listOf(
                ZipEntryNames.MANIFEST to manifestJson.toByteArray(),
                "chat_sessions/big-1.json" to bigSession.toByteArray(),
            ),
        )
        DeepSeekZip.open(bigZip).use { reader ->
            val read = reader.sessionText("chat_sessions/big-1.json")
            assertTrue(read.length > 16 * 1024 * 1024)
        }

        // > 32 MiB fails with ENTRY_TOO_LARGE
        val tooBigEntryZip = writeZip(
            "over-32m.zip",
            listOf(
                ZipEntryNames.MANIFEST to manifestJson.toByteArray(),
                "chat_sessions/huge.json" to ByteArray(33 * 1024 * 1024) { 'a'.code.toByte() },
            ),
        )
        DeepSeekZip.open(tooBigEntryZip).use { reader ->
            val ex = assertThrows(ZipImportException::class.java) {
                reader.sessionText("chat_sessions/huge.json")
            }
            assertEquals(ZipErrorCodes.ENTRY_TOO_LARGE, ex.code)
        }
    }

    @Test
    fun `previewSession parses once and outputs lightweight stats without leaking bodies`() {
        val longReply = "风声掠过屋檐，钟楼的齿轮缓缓转动。".repeat(30) // 570 chars (>= 500)
        val shortReply = "好的，我记下了。" // 8 chars (< 500)
        val json = buildSessionJson(
            id = "stats-1",
            title = "长对话测试",
            startIso = "2026-05-01T10:00:00Z",
            turns = listOf(
                DeepSeekTurn.ROLE_USER to "请继续刚才那一段。",
                DeepSeekTurn.ROLE_ASSISTANT to longReply,
                DeepSeekTurn.ROLE_USER to "简短确认一句。",
                DeepSeekTurn.ROLE_ASSISTANT to shortReply,
            ),
        )

        val preview = DeepSeekParser.previewSession(json, "stats-1")
        val expectedTotal = "请继续刚才那一段。".length + longReply.length + "简短确认一句。".length + shortReply.length
        assertNull(preview.damageCode)
        assertEquals(expectedTotal, preview.totalChars)
        assertEquals(4, preview.turnCount)
        assertEquals(2, preview.assistantTurnCount)
        assertEquals((longReply.length + shortReply.length) / 2, preview.avgAssistantChars)
        assertEquals(0.5f, preview.longAssistantTurnRatio, 0.001f)
        assertFalse(preview.toString().contains("钟楼的齿轮"))
    }

    @Test
    fun `group routing tiers classify chat recommend script and default script accurately`() {
        fun p(id: String, totalChars: Int, avgAssistantChars: Int, assistantTurns: Int = 2) =
            DeepSeekSessionPreview(
                entryName = "chat_sessions/$id.json",
                sourceSessionId = id,
                title = id,
                sourceStartedAt = 1_000L,
                messageCount = assistantTurns * 2,
                totalChars = totalChars,
                turnCount = assistantTurns * 2,
                assistantTurnCount = assistantTurns,
                avgAssistantChars = avgAssistantChars,
            )

        // < 150k chars and < 8 windows -> CHAT
        val chatStats = evaluateImportGroupRouting(listOf(p("c1", 100_000, 300), p("c2", 49_999, 200)))
        assertEquals(ImportGroupRoutingTier.CHAT, chatStats.tier)

        // 150k ~ 800k chars -> RECOMMEND_SCRIPT
        val recByChars = evaluateImportGroupRouting(listOf(p("r1", 150_000, 200)))
        assertEquals(ImportGroupRoutingTier.RECOMMEND_SCRIPT, recByChars.tier)

        // >= 8 windows and avgAssistantChars >= 450 -> RECOMMEND_SCRIPT
        val recByWindows = evaluateImportGroupRouting((1..8).map { p("rw-$it", 5_000, 450) })
        assertEquals(ImportGroupRoutingTier.RECOMMEND_SCRIPT, recByWindows.tier)

        // >= 800k chars -> DEFAULT_SCRIPT
        val defByChars = evaluateImportGroupRouting(listOf(p("d1", 800_000, 1000)))
        assertEquals(ImportGroupRoutingTier.DEFAULT_SCRIPT, defByChars.tier)

        // >= 20 windows and >= 400k chars -> DEFAULT_SCRIPT
        val defByCombined = evaluateImportGroupRouting((1..20).map { p("dc-$it", 20_000, 300) })
        assertEquals(ImportGroupRoutingTier.DEFAULT_SCRIPT, defByCombined.tier)

        // recomputeGroupRouting auto-selects SCRIPT only for DEFAULT_SCRIPT unless manually overridden
        val previews = (1..20).map { p("auto-$it", 25_000, 500) }
        val baseForm = DeepSeekImportUiState(
            importGroups = listOf(ImportGroupOption(id = "g1", name = "主角团")),
            assignments = previews.associate { it.sourceSessionId to "g1" },
        )
        val autoForm = recomputeGroupRouting(baseForm, previews)
        val updatedGroup = autoForm.importGroups.single()
        assertEquals(ImportGroupRoutingTier.DEFAULT_SCRIPT, updatedGroup.routingTier)
        assertEquals(ImportRepository.IMPORT_MODE_SCRIPT, updatedGroup.importMode)

        // Manual override stays sticky on re-evaluation
        val manualForm = autoForm.copy(
            importGroups = listOf(updatedGroup.copy(importMode = ImportRepository.IMPORT_MODE_CHAT, importModeManuallySet = true)),
        )
        val afterManual = recomputeGroupRouting(manualForm, previews)
        assertEquals(ImportRepository.IMPORT_MODE_CHAT, afterManual.importGroups.single().importMode)
    }

    @Test
    fun `script mode streams multi window with soft split preserves open invariant and zero chunks`() = runBlocking {
        // Window 1: <= 10,000 chars -> 1 section
        val s1Json = buildSessionJson(
            id = "w-early",
            title = "第一章 初遇雨夜",
            startIso = "2026-01-01T00:00:00Z",
            turns = listOf(
                DeepSeekTurn.ROLE_USER to "今晚雨很大，我们先去古董店躲雨。",
                DeepSeekTurn.ROLE_ASSISTANT to "推开门时铜铃轻响，柜台后放着一只刻着星象的怀表。",
            ),
        )
        // Window 2: > 10,000 chars -> soft-split into >= 2 sections, and trailing 2~4 turns kept in SEALED IMPORT tail
        val longParagraph = "林间雾气越来越浓，火把的光芒只够照亮脚下三步石阶，远处隐约传来古钟的低鸣。".repeat(160) // ~6080 chars
        val tailTurns = listOf(
            DeepSeekTurn.ROLE_USER to "我们推开那扇石门看看里面有什么。",
            DeepSeekTurn.ROLE_ASSISTANT to "石门缓缓敞开，正中祭坛上摆放着青铜罗盘。",
            DeepSeekTurn.ROLE_USER to "我拿起青铜罗盘仔细端详。",
            DeepSeekTurn.ROLE_ASSISTANT to "罗盘指针微微颤动，正指向北方走廊尽头的密室。",
        )
        val s2Json = buildSessionJson(
            id = "w-late",
            title = "第二章 石门密室",
            startIso = "2026-02-01T00:00:00Z",
            turns = listOf(
                DeepSeekTurn.ROLE_USER to "进入山谷前先检查随身装备。",
                DeepSeekTurn.ROLE_ASSISTANT to longParagraph,
                DeepSeekTurn.ROLE_USER to "继续往深处走。",
                DeepSeekTurn.ROLE_ASSISTANT to longParagraph,
            ) + tailTurns,
        )
        val zip = writeZip(
            "mega-script.zip",
            listOf(
                ZipEntryNames.MANIFEST to manifestJson.toByteArray(),
                // Put w-late before w-early in ZIP to verify sourceStartedAt sorting
                "chat_sessions/w-late.json" to s2Json.toByteArray(),
                "chat_sessions/w-early.json" to s1Json.toByteArray(),
            ),
        )

        val embedCalls = mutableListOf<List<String>>()
        val importer = buildImporter(embedCalls = embedCalls, embedConfigured = true, embedConsent = true)
        val inspect = importer.inspect(zip, "mega-script.zip")
        val plan = ImportBatchPlan(
            id = "batch-script-1",
            fingerprint = inspect.contentFingerprint,
            zipName = "mega-script.zip",
            groups = listOf(
                ImportBatchGroupPlan(
                    id = "group-script",
                    targetCharacterId = null,
                    name = "沈策",
                    persona = "沉稳",
                    importMode = ImportRepository.IMPORT_MODE_SCRIPT,
                ),
            ),
            windows = inspect.sourceWindows.map { ImportBatchWindowPlan(it, "group-script") },
        )

        val outcome = importer.importBatch(zip, plan, {}, { _, _ -> }, isCancelled = { false })
        val groupResult = outcome.batch!!.groups.single()
        assertNull(groupResult.errorCode)
        assertEquals(ImportRepository.IMPORT_MODE_SCRIPT, groupResult.importMode)
        assertNotNull(groupResult.importedScriptId)
        assertNotNull(groupResult.tailSegmentId)
        val threadId = requireNotNull(groupResult.threadId)
        val scriptId = requireNotNull(groupResult.importedScriptId)

        // 1. Verify script_doc & script_section (GZIP contentBlob + empty content) & currentSectionIndex == lastIndex
        val doc = requireNotNull(scriptRepo.getScript(threadId))
        assertEquals(scriptId, doc.id)
        assertEquals(ScriptDocStatus.ACTIVE, doc.status)
        val sections = scriptRepo.getSections(doc.id)
        assertTrue("超 10,000 字末窗应二次软切为多幕，总幕数 >= 3，实际 ${sections.size}", sections.size >= 3)
        assertEquals(sections.lastIndex, doc.currentSectionIndex)
        assertEquals("第一章 初遇雨夜", sections.first().title)
        assertTrue(sections.all { it.content == "" && it.contentBlob != null && it.contentBlob!!.isNotEmpty() })
        assertTrue(ScriptSectionContentCodec.decode(sections[0].content, sections[0].contentBlob).contains("刻着星象的怀表"))

        // 2. Verify FTS search works on early script sections, zero CHAT chunk pollution, zero Embedding calls
        assertTrue(embedCalls.isEmpty())
        assertTrue(db.chunkDao().scriptChunksPendingVector(threadId).isEmpty())
        assertEquals(0, db.chunkDao().recent(threadId, 100).size)
        val hits = searchStore.search(doc.id, "星象怀表", maxOrderExclusive = null, excludeOutline = true, limit = 5)
        assertEquals(listOf(sections.first().id), hits.map { it.sectionId })

        // 3. Verify unique OPEN segment invariant & SEALED IMPORT tail segment (<= 8 msgs, <= 4000 chars)
        val segments = db.segmentDao().forThread(threadId)
        val openSegments = segments.filter { it.state == ImportRepository.SEGMENT_STATE_OPEN }
        assertEquals("有且仅有 1 个 OPEN 段", 1, openSegments.size)
        val openSeg = openSegments.single()
        val thread = requireNotNull(db.threadDao().byId(threadId))
        assertEquals(openSeg.id, thread.activeSegmentId)
        assertEquals(openSeg.ordinal, thread.segmentOrdinal)
        assertTrue(db.messageDao().bySegment(openSeg.id).isEmpty())

        val tailSeg = segments.single { it.id == groupResult.tailSegmentId }
        assertEquals(ImportRepository.SEGMENT_STATE_SEALED, tailSeg.state)
        assertEquals(ImportRepository.BATON_REASON_IMPORT, tailSeg.batonReason)
        assertEquals(openSeg.ordinal - 1, tailSeg.ordinal)
        assertEquals(tailSeg.id, ChatEngine.findLatestContinuitySegmentBeforeOpen(segments, thread.activeSegmentId)?.id)

        val tailMessages = db.messageDao().bySegment(tailSeg.id)
        assertTrue(tailMessages.size in 1..8)
        assertTrue(tailMessages.sumOf { it.content.length } <= 4_000)
        assertTrue(tailMessages.any { it.content.contains("青铜罗盘") })
        assertTrue(tailMessages.last().content.contains("密室"))

        // 4. Verify ImportBatchGroupEntity persisted importMode / importedScriptId / tailSegmentId
        val savedGroup = requireNotNull(db.importBatchDao().group("group-script"))
        assertEquals(ImportRepository.IMPORT_MODE_SCRIPT, savedGroup.importMode)
        assertEquals(scriptId, savedGroup.importedScriptId)
        assertEquals(tailSeg.id, savedGroup.tailSegmentId)
    }

    @Test
    fun `script undoBatch removes imported script and tail while preserving existing chat and memories`() = runBlocking {
        // Setup existing TA with prior daily chat, CHAT memory, CHAT chunk, and an old script
        val (existingChar, existingThread) = CharacterRepository(db).createWithThread("阿淮", "温柔")
        val chatRepo = ChatRepository(db)
        val existingMsg = chatRepo.append(
            threadId = existingThread.id,
            segmentId = existingThread.activeSegmentId!!,
            role = "user",
            text = "昨天我们去湖边散步了。",
            tokens = 12,
            createdAt = 1_700_000_000_000L,
        )
        val existingMemory = MemoryItemEntity(
            id = "mem-keep-1",
            threadId = existingThread.id,
            kind = "FACT",
            key = "散步",
            value = "昨天去湖边散步",
            confidence = 0.9f,
            importance = 2,
            happenedAt = null,
            dueAt = null,
            validFrom = 1_700_000_000_000L,
            validTo = null,
            firstSeenAt = 1_700_000_000_000L,
            lastSeenAt = 1_700_000_000_000L,
            sourceSegmentId = existingThread.activeSegmentId,
            sourceMessageIds = existingMsg.id,
            status = "ACTIVE",
            supersededBy = null,
            characterId = null,
        )
        db.memoryDao().insertAll(listOf(existingMemory))
        db.chunkDao().insertAll(
            listOf(
                ChunkEntity(
                    id = "chat-chunk-keep",
                    threadId = existingThread.id,
                    segmentId = existingThread.activeSegmentId!!,
                    text = "昨天去湖边散步",
                    firstMessageAt = 1_700_000_000_000L,
                    lastMessageAt = 1_700_000_000_000L,
                    messageIds = existingMsg.id,
                    dim = 0,
                    vec = ByteArray(0),
                    scale = 1f,
                    model = "none",
                    createdAt = 1_700_000_000_000L,
                    sourceKind = ChunkSourceKind.CHAT,
                    scriptSectionId = null,
                ),
            ),
        )
        db.chunkDao().insertTerms(listOf(ChunkTermEntity("湖边", "chat-chunk-keep", existingThread.id, 1)))
        scriptRepo.replaceScript(
            threadId = existingThread.id,
            title = "旧剧本",
            sourceFileName = null,
            sourceFormat = "PASTE",
            sections = listOf(ScriptSectionDraft("旧序幕", "旧剧本内容", false)),
            now = 1_700_000_001_000L,
        )

        val scriptSession = buildSessionJson(
            id = "s-route-1",
            title = "新剧本章节",
            startIso = "2026-06-01T00:00:00Z",
            turns = listOf(
                DeepSeekTurn.ROLE_USER to "进入新剧本第一场。",
                DeepSeekTurn.ROLE_ASSISTANT to "银色飞船降落在赤红荒漠边缘。",
            ),
        )
        val zip = writeZip(
            "existing-script-route.zip",
            listOf(
                ZipEntryNames.MANIFEST to manifestJson.toByteArray(),
                "chat_sessions/s-route-1.json" to scriptSession.toByteArray(),
            ),
        )

        val importer = buildImporter()
        val inspect = importer.inspect(zip, "existing-script-route.zip")
        val plan = ImportBatchPlan(
            id = "batch-existing-script",
            fingerprint = inspect.contentFingerprint,
            zipName = "existing-script-route.zip",
            groups = listOf(
                ImportBatchGroupPlan(
                    id = "g-existing",
                    targetCharacterId = existingChar.id,
                    name = existingChar.name,
                    importMode = ImportRepository.IMPORT_MODE_SCRIPT,
                ),
            ),
            windows = inspect.sourceWindows.map { ImportBatchWindowPlan(it, "g-existing") },
        )

        val outcome = importer.importBatch(zip, plan, {}, { _, _ -> }, isCancelled = { false })
        val result = outcome.batch!!.groups.single()
        val importedScriptId = requireNotNull(result.importedScriptId)
        val tailSegId = requireNotNull(result.tailSegmentId)

        assertEquals(importedScriptId, scriptRepo.getScript(existingThread.id)?.id)
        assertTrue(searchStore.hasIndexForScript(importedScriptId))

        // Now undoBatch
        importRepo.undoBatch(plan.id)

        // Imported script & FTS & tail messages & source provenance are gone
        assertNull(scriptRepo.getScript(existingThread.id))
        assertNull(scriptRepo.getScriptById(importedScriptId))
        assertFalse(searchStore.hasIndexForScript(importedScriptId))
        assertTrue(db.messageDao().bySegment(tailSegId).isEmpty())
        assertNull(db.segmentDao().byId(tailSegId))
        assertTrue(importRepo.importSourcesForThread(existingThread.id).isEmpty())

        // Existing TA, daily chat, CHAT memory, CHAT chunk, and single OPEN segment invariant are 100% intact
        assertNotNull(db.characterDao().byId(existingChar.id))
        assertEquals(listOf(existingMsg.id), db.messageDao().allForThread(existingThread.id).map { it.id })
        assertEquals(listOf(existingMemory), db.memoryDao().allForThread(existingThread.id))
        assertEquals(listOf("chat-chunk-keep"), db.chunkDao().recent(existingThread.id, 100).map { it.id })
        val remainingSegments = db.segmentDao().forThread(existingThread.id)
        assertEquals(1, remainingSegments.count { it.state == ImportRepository.SEGMENT_STATE_OPEN })
        assertEquals(
            remainingSegments.single { it.state == ImportRepository.SEGMENT_STATE_OPEN }.id,
            db.threadDao().byId(existingThread.id)?.activeSegmentId,
        )
    }

    @Test
    fun `script undoBatch removes newly created TA shell cleanly and preserves user replaced script`() = runBlocking {
        val json = buildSessionJson(
            id = "s-new-1",
            title = "新剧本",
            startIso = "2026-07-01T00:00:00Z",
            turns = listOf(
                DeepSeekTurn.ROLE_USER to "开场白。",
                DeepSeekTurn.ROLE_ASSISTANT to "故事开始了。",
            ),
        )
        val zip = writeZip(
            "new-ta-script.zip",
            listOf(
                ZipEntryNames.MANIFEST to manifestJson.toByteArray(),
                "chat_sessions/s-new-1.json" to json.toByteArray(),
            ),
        )

        val importer = buildImporter()
        val inspect = importer.inspect(zip, "new-ta-script.zip")

        // Case 1: Undo on new TA with no later edits deletes the TA completely
        val plan1 = ImportBatchPlan(
            id = "batch-new-ta-undo",
            fingerprint = inspect.contentFingerprint,
            zipName = "new-ta-script.zip",
            groups = listOf(ImportBatchGroupPlan(id = "g-new-1", name = "临时剧本角色", importMode = ImportRepository.IMPORT_MODE_SCRIPT)),
            windows = inspect.sourceWindows.map { ImportBatchWindowPlan(it, "g-new-1") },
        )
        val res1 = importer.importBatch(zip, plan1, {}, { _, _ -> }, isCancelled = { false }).batch!!.groups.single()
        val char1 = requireNotNull(res1.characterId)
        val thread1 = requireNotNull(res1.threadId)
        val script1 = requireNotNull(res1.importedScriptId)

        importRepo.undoBatch(plan1.id)
        assertNull(db.characterDao().byId(char1))
        assertNull(db.threadDao().byId(thread1))
        assertNull(scriptRepo.getScriptById(script1))
        assertFalse(searchStore.hasIndexForScript(script1))

        // Case 2: If user replaced with a different script later, undoBatch does NOT delete the user's new script
        val plan2 = ImportBatchPlan(
            id = "batch-new-ta-replaced",
            fingerprint = inspect.contentFingerprint,
            zipName = "new-ta-script.zip",
            groups = listOf(ImportBatchGroupPlan(id = "g-new-2", name = "保留新剧本角色", importMode = ImportRepository.IMPORT_MODE_SCRIPT)),
            windows = inspect.sourceWindows.map { ImportBatchWindowPlan(it, "g-new-2") },
        )
        val res2 = importer.importBatch(zip, plan2, {}, { _, _ -> }, isCancelled = { false }).batch!!.groups.single()
        val thread2 = requireNotNull(res2.threadId)
        val userDoc = scriptRepo.replaceScript(
            threadId = thread2,
            title = "用户后来换的剧本",
            sourceFileName = null,
            sourceFormat = "PASTE",
            sections = listOf(ScriptSectionDraft("第一幕", "用户自己的故事。", false)),
        )
        importRepo.undoBatch(plan2.id)
        assertEquals(userDoc.id, scriptRepo.getScript(thread2)?.id)
        assertNotNull(db.characterDao().byId(res2.characterId!!))
    }

    @Test
    fun `script undoBatch preserves newly created TA shell and user messages written to OPEN segment after import`() = runBlocking {
        val json = buildSessionJson(
            id = "s-tail-keep",
            title = "第一章 初遇",
            startIso = "2026-07-15T00:00:00Z",
            turns = listOf(
                DeepSeekTurn.ROLE_USER to "把古老的怀表放到桌上。",
                DeepSeekTurn.ROLE_ASSISTANT to "怀表盖弹开，里面嵌着一张泛黄的车票。",
                DeepSeekTurn.ROLE_USER to "我们去站台看看。",
                DeepSeekTurn.ROLE_ASSISTANT to "夜雾正从铁轨尽头漫过来。",
            ),
        )
        val zip = writeZip(
            "new-ta-keep-open.zip",
            listOf(
                ZipEntryNames.MANIFEST to manifestJson.toByteArray(),
                "chat_sessions/s-tail-keep.json" to json.toByteArray(),
            ),
        )

        val importer = buildImporter()
        val inspect = importer.inspect(zip, "new-ta-keep-open.zip")
        val plan = ImportBatchPlan(
            id = "batch-new-ta-with-open-chat",
            fingerprint = inspect.contentFingerprint,
            zipName = "new-ta-keep-open.zip",
            groups = listOf(
                ImportBatchGroupPlan(
                    id = "g-keep-open",
                    name = "沈策",
                    importMode = ImportRepository.IMPORT_MODE_SCRIPT,
                ),
            ),
            windows = inspect.sourceWindows.map { ImportBatchWindowPlan(it, "g-keep-open") },
        )

        val res = importer.importBatch(zip, plan, {}, { _, _ -> }, isCancelled = { false }).batch!!.groups.single()
        val charId = requireNotNull(res.characterId)
        val threadId = requireNotNull(res.threadId)
        val importedScriptId = requireNotNull(res.importedScriptId)
        val tailSegmentId = requireNotNull(res.tailSegmentId)

        val threadBefore = requireNotNull(db.threadDao().byId(threadId))
        val openSegmentId = requireNotNull(threadBefore.activeSegmentId)
        assertTrue(openSegmentId != tailSegmentId)

        // User sends new messages into the OPEN segment after SCRIPT import
        val chatRepo = ChatRepository(db)
        val newUserMsg = chatRepo.append(
            threadId = threadId,
            segmentId = openSegmentId,
            role = "user",
            text = "先不演剧本了，聊聊今天下班的事。",
            tokens = 14,
            createdAt = 1_700_000_100_000L,
        )
        val newAiMsg = chatRepo.append(
            threadId = threadId,
            segmentId = openSegmentId,
            role = "assistant",
            text = "好呀，今天路上还算顺利吗？",
            tokens = 12,
            createdAt = 1_700_000_101_000L,
        )

        // Undo the import batch
        importRepo.undoBatch(plan.id)

        // 1. Imported script, sections, FTS index, tail segment, and tail messages are revoked
        assertNull(scriptRepo.getScript(threadId))
        assertNull(scriptRepo.getScriptById(importedScriptId))
        assertFalse(searchStore.hasIndexForScript(importedScriptId))
        assertNull(db.segmentDao().byId(tailSegmentId))
        assertTrue(db.messageDao().bySegment(tailSegmentId).isEmpty())
        assertTrue(importRepo.importSourcesForThread(threadId).isEmpty())

        // 2. Newly created TA shell is preserved because subsequent messages exist in OPEN segment
        assertNotNull(db.characterDao().byId(charId))
        val threadAfter = requireNotNull(db.threadDao().byId(threadId))
        assertEquals(openSegmentId, threadAfter.activeSegmentId)
        assertEquals(2, threadAfter.totalMessages)

        // 3. New messages in OPEN segment and single OPEN segment invariant are 100% intact
        val remainingSegments = db.segmentDao().forThread(threadId)
        assertEquals(1, remainingSegments.count { it.state == ImportRepository.SEGMENT_STATE_OPEN })
        assertEquals(openSegmentId, remainingSegments.single { it.state == ImportRepository.SEGMENT_STATE_OPEN }.id)
        assertEquals(
            listOf(newUserMsg.id, newAiMsg.id),
            db.messageDao().bySegment(openSegmentId).map { it.id },
        )
        assertEquals(
            listOf(newUserMsg.id, newAiMsg.id),
            db.messageDao().allForThread(threadId).map { it.id },
        )
    }

    @Test
    fun `cancelling script streaming cleans up staging without harming existing active script`() = runBlocking {
        val (existingChar, existingThread) = CharacterRepository(db).createWithThread("林晚", "温和")
        val oldDoc = scriptRepo.replaceScript(
            threadId = existingThread.id,
            title = "原剧本",
            sourceFileName = null,
            sourceFormat = "PASTE",
            sections = listOf(ScriptSectionDraft("原第一幕", "原有剧本正文。", false)),
        )

        val entries = listOf(
            ZipEntryNames.MANIFEST to manifestJson.toByteArray(),
            "chat_sessions/c-1.json" to buildSessionJson(
                "c-1",
                "第一窗",
                "2026-08-01T00:00:00Z",
                listOf(DeepSeekTurn.ROLE_USER to "问1", DeepSeekTurn.ROLE_ASSISTANT to "答1"),
            ).toByteArray(),
            "chat_sessions/c-2.json" to buildSessionJson(
                "c-2",
                "第二窗",
                "2026-08-02T00:00:00Z",
                listOf(DeepSeekTurn.ROLE_USER to "问2", DeepSeekTurn.ROLE_ASSISTANT to "答2"),
            ).toByteArray(),
        )
        val zip = writeZip("cancel-script.zip", entries)
        val importer = buildImporter()
        val inspect = importer.inspect(zip, "cancel-script.zip")
        val plan = ImportBatchPlan(
            id = "batch-cancel-script",
            fingerprint = inspect.contentFingerprint,
            zipName = "cancel-script.zip",
            groups = listOf(
                ImportBatchGroupPlan(
                    id = "g-cancel",
                    targetCharacterId = existingChar.id,
                    name = existingChar.name,
                    importMode = ImportRepository.IMPORT_MODE_SCRIPT,
                ),
            ),
            windows = inspect.sourceWindows.map { ImportBatchWindowPlan(it, "g-cancel") },
        )

        var progressCalls = 0
        var shouldCancel = false
        val thrown = runCatching {
            importer.importBatch(
                zip = zip,
                plan = plan,
                onProgress = { progress ->
                    progressCalls++
                    if (progress.done >= 1) shouldCancel = true
                },
                onIndexProgress = { _, _ -> },
                isCancelled = { shouldCancel },
            )
        }.exceptionOrNull()

        assertTrue(thrown is CancellationException || db.importBatchDao().batch(plan.id)?.status == ImportRepository.BATCH_CANCELLED)
        assertTrue(progressCalls >= 1)
        assertEquals(oldDoc.id, scriptRepo.getScript(existingThread.id)?.id)
        assertTrue(scriptRepo.getStagingScripts(existingThread.id).isEmpty())
    }

    @Test
    fun `chat mode streams multi batch windows incrementally`() = runBlocking {
        val windowCount = ImportRepository.CHAT_STREAM_BATCH_SIZE + 2 // 7 windows across 2 batches
        val entries = mutableListOf(ZipEntryNames.MANIFEST to manifestJson.toByteArray())
        for (i in 1..windowCount) {
            val day = i.toString().padStart(2, '0')
            entries += "chat_sessions/chat-$i.json" to buildSessionJson(
                id = "chat-$i",
                title = "闲聊 $i",
                startIso = "2026-09-${day}T00:00:00Z",
                turns = listOf(
                    DeepSeekTurn.ROLE_USER to "早安 $i",
                    DeepSeekTurn.ROLE_ASSISTANT to "早安，今天天气不错 $i",
                ),
            ).toByteArray()
        }
        val zip = writeZip("chat-stream.zip", entries)
        val importer = buildImporter()
        val inspect = importer.inspect(zip, "chat-stream.zip")
        val plan = ImportBatchPlan(
            id = "batch-chat-stream",
            fingerprint = inspect.contentFingerprint,
            zipName = "chat-stream.zip",
            groups = listOf(ImportBatchGroupPlan(id = "g-chat", name = "日常TA", importMode = ImportRepository.IMPORT_MODE_CHAT)),
            windows = inspect.sourceWindows.map { ImportBatchWindowPlan(it, "g-chat") },
        )

        val outcome = importer.importBatch(zip, plan, {}, { _, _ -> }, isCancelled = { false })
        val result = outcome.batch!!.groups.single()
        assertEquals(ImportRepository.IMPORT_MODE_CHAT, result.importMode)
        assertEquals(windowCount, result.sourceSessionsImported)
        assertEquals(windowCount * 2, result.messagesInserted)
        assertEquals(windowCount * 2, db.messageDao().allForThread(result.threadId!!).size)
        assertNull(scriptRepo.getScript(result.threadId!!))
    }

    @Test
    fun `routing copy obeys warm copy redlines without banned words`() {
        val sampleSummary = cc.pulsez.app.data.repo.ImportSummary(
            characterId = "c1",
            threadId = "t1",
            sessionsImported = 1,
            sessionsSkippedExisting = 0,
            sessionsFailed = 0,
            messagesInserted = 4,
            messagesExisting = 0,
            segments = emptyList(),
            issues = emptyList(),
            lastImportedAt = null,
            createdNewCharacter = true,
            batchId = "b1",
        )
        val texts = listOf(
            ImportRoutingCopy.MODE_LABEL,
            ImportRoutingCopy.MODE_CHAT,
            ImportRoutingCopy.MODE_SCRIPT,
            ImportRoutingCopy.RECOMMEND_TITLE,
            ImportRoutingCopy.RECOMMEND_COMPARE,
            ImportRoutingCopy.DEFAULT_SCRIPT_HINT,
            ImportRoutingCopy.DONE_SCRIPT_HINT,
            ImportRoutingCopy.groupStatsSummary(12, 240_000L),
            ImportRoutingCopy.existingScriptOverwriteWarning("旧日长歌"),
            undoConfirmationText(sampleSummary, hasScriptImport = true),
            undoConfirmationText(sampleSummary.copy(createdNewCharacter = false), hasScriptImport = true),
        )
        val banned = listOf(
            "窗口", "token", "上下文", "向量", "embedding", "缓存", "关键词",
            "记忆检索", "记忆系统", "Baton", "baton", "片", "我们", "亲",
            "小可爱", "您好", "她", "他",
        )
        texts.forEach { text ->
            banned.forEach { word ->
                assertFalse("文案不应出现「$word」：$text", text.contains(word, ignoreCase = true))
            }
            assertFalse(
                "文案不应出现单字省略号：$text",
                text.replace("……", "").contains("…"),
            )
        }
    }
}
