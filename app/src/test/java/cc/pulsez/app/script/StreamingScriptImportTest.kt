package cc.pulsez.app.script

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cc.pulsez.app.data.db.PulsezDatabase
import cc.pulsez.app.data.db.ScriptAiRoleMode
import cc.pulsez.app.data.db.ScriptDocEntity
import cc.pulsez.app.data.db.ScriptDocStatus
import cc.pulsez.app.data.db.ScriptRetrievalMode
import cc.pulsez.app.data.db.ScriptSectionEntity
import cc.pulsez.app.data.repo.CharacterRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.util.Random
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StreamingScriptImportTest {

    private lateinit var db: PulsezDatabase
    private lateinit var searchStore: Fts4ScriptSearchStore
    private lateinit var repo: ScriptRepository
    private lateinit var threadId: String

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
        val (_, thread) = CharacterRepository(db).createWithThread("阿淮", "温和")
        threadId = thread.id
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun streamingImportCompressesWithGzipReportsMonotonicProgressAndActivatesAtomically() = runBlocking {
        // Seed existing ACTIVE script A
        val activeA = repo.replaceScript(
            threadId = threadId,
            title = "旧剧本A",
            sourceFileName = "old.txt",
            sourceFormat = "TXT",
            sections = listOf(
                ScriptSectionDraft("序章", "旧剧本总纲。", isOutline = true),
                ScriptSectionDraft("第1幕 旧事", "翡翠玉佩藏在旧宅。", isOutline = false),
            ),
            now = 1_000L,
        )

        // Build 65 chapters (> 30 batch size -> multiple short transactions)
        val scriptText = buildString {
            append("# 世界观设定\n这是一座浮在雾中的古城。\n")
            for (i in 1..64) {
                append("第${i}章 章节${i}\n")
                if (i == 35) {
                    append("暗格中发现一枚刻着星辰图案的青铜罗盘。\n")
                } else {
                    append("第 ${i} 章普通剧情推进，街道上人来人往。\n")
                }
            }
        }
        val bytes = scriptText.toByteArray(Charsets.UTF_8)
        val progressEvents = ArrayList<ScriptImportProgress>()

        val result = repo.importScriptStreaming(
            threadId = threadId,
            sourceFileName = "大长篇.txt",
            totalBytes = bytes.size.toLong(),
            openInputStream = { ByteArrayInputStream(bytes) },
            onProgress = { progressEvents.add(it) },
            now = 2_000L,
        )

        assertEquals(65, result.sectionCount)
        assertEquals("大长篇", result.title)
        assertTrue("must emit >= 3 batch progress events", progressEvents.size >= 3)
        for (i in 1 until progressEvents.size) {
            assertTrue(progressEvents[i].sectionsParsed >= progressEvents[i - 1].sectionsParsed)
            assertTrue(progressEvents[i].totalChars >= progressEvents[i - 1].totalChars)
            assertTrue(progressEvents[i].bytesRead >= progressEvents[i - 1].bytesRead)
        }

        // Before activation, old ACTIVE script A is still intact and B is STAGING
        assertEquals(activeA.id, repo.getScript(threadId)?.id)
        assertEquals(ScriptDocStatus.STAGING, repo.getScriptById(result.stagingScriptId)?.status)

        // All STAGING sections must store GZIP contentBlob with content == "" and searchable FTS
        val stagingSections = repo.getSections(result.stagingScriptId)
        assertEquals(65, stagingSections.size)
        assertTrue(stagingSections.all { it.content.isEmpty() && it.contentBlob != null && it.contentBlob!!.isNotEmpty() })
        val decoded35 = ScriptSectionContentCodec.decode(stagingSections[35].content, stagingSections[35].contentBlob)
        assertTrue(decoded35.contains("青铜罗盘"))
        val stagingHits = searchStore.search(result.stagingScriptId, "青铜罗盘", maxOrderExclusive = null, excludeOutline = true, limit = 5)
        assertEquals(listOf(stagingSections[35].id), stagingHits.map { it.sectionId })

        // Activate STAGING B and toggle outline on section 1
        val metas = repo.getSectionMetas(result.stagingScriptId)
        assertEquals(65, metas.size)
        val activated = repo.activateStagingScript(
            threadId = threadId,
            stagingScriptId = result.stagingScriptId,
            title = "大长篇修订版",
            extraOutline = "全员保密。",
            retrievalMode = ScriptRetrievalMode.LIBRARY,
            aiRoleMode = ScriptAiRoleMode.DIRECTOR,
            aiRoleName = null,
            userRoleName = "旅人",
            outlineSectionIds = setOf(metas[0].id, metas[1].id),
            now = 3_000L,
        )
        assertNotNull(activated)
        assertEquals(ScriptDocStatus.ACTIVE, activated!!.status)
        assertEquals("大长篇修订版", activated.title)
        assertEquals(ScriptRetrievalMode.LIBRARY, activated.retrievalMode)
        assertEquals(ScriptAiRoleMode.DIRECTOR, activated.aiRoleMode)
        assertEquals("旅人", activated.userRoleName)

        // Old ACTIVE script A & its FTS & sections must be 100% removed
        assertNull(repo.getScriptById(activeA.id))
        assertTrue(repo.getSections(activeA.id).isEmpty())
        assertFalse(searchStore.hasIndexForScript(activeA.id))
        assertEquals(result.stagingScriptId, repo.getScript(threadId)?.id)
        assertEquals(listOf(metas[0].id, metas[1].id), repo.getOutlineSectionIds(result.stagingScriptId))
    }

    @Test
    fun cancellingMidStreamingImportRemovesAllStagingResidueAndPreservesActiveScriptA() = runBlocking {
        // Seed existing ACTIVE script A
        val activeA = repo.replaceScript(
            threadId = threadId,
            title = "原剧本A",
            sourceFileName = "a.txt",
            sourceFormat = "TXT",
            sections = listOf(
                ScriptSectionDraft("总纲", "原剧本A的设定。", isOutline = true),
                ScriptSectionDraft("第1幕", "原剧本A里有琉璃灯盏。", isOutline = false),
            ),
            now = 1_000L,
        )

        val scriptBText = buildString {
            for (i in 1..95) {
                append("第${i}章 剧本B\n")
                append("剧本B专属线索：玄铁令牌编号 $i。\n")
            }
        }.toByteArray(Charsets.UTF_8)

        var importJob: Job? = null
        var cancelledCaught = false
        var batchesSeen = 0
        importJob = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                repo.importScriptStreaming(
                    threadId = threadId,
                    sourceFileName = "b.txt",
                    totalBytes = scriptBText.size.toLong(),
                    openInputStream = { ByteArrayInputStream(scriptBText) },
                    onProgress = {
                        batchesSeen++
                        if (batchesSeen == 1) {
                            // Cancel immediately after batch 1 (30 sections) has already been committed to DB!
                            importJob?.cancel()
                        }
                    },
                    now = 2_000L,
                )
            } catch (_: CancellationException) {
                cancelledCaught = true
            }
        }
        importJob.join()

        assertTrue("CancellationException must be caught", cancelledCaught)
        assertEquals(1, batchesSeen)

        // Verify ZERO STAGING residue in script_doc, script_section, script_fts
        assertTrue(repo.getStagingScripts(threadId).isEmpty())
        val totalDocs = db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM script_doc WHERE threadId = ?", arrayOf(threadId)).use {
            it.moveToFirst(); it.getInt(0)
        }
        assertEquals(1, totalDocs)
        val totalSections = db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM script_section WHERE threadId = ?", arrayOf(threadId)).use {
            it.moveToFirst(); it.getInt(0)
        }
        assertEquals(2, totalSections)
        val ftsRows = db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM script_fts WHERE threadId = ?", arrayOf(threadId)).use {
            it.moveToFirst(); it.getInt(0)
        }
        assertEquals(2, ftsRows)

        // Verify ACTIVE script A and its FTS index are 100% intact
        val currentActive = repo.getScript(threadId)
        assertEquals(activeA.id, currentActive?.id)
        val aHits = searchStore.search(activeA.id, "琉璃灯盏", maxOrderExclusive = null, excludeOutline = true, limit = 5)
        assertEquals(1, aHits.size)
    }

    @Test
    fun discardStagingAndOrphanCleanupLeaveActiveUntouched() = runBlocking {
        val activeA = repo.replaceScript(
            threadId = threadId,
            title = "活跃剧本",
            sourceFileName = null,
            sourceFormat = "PASTE",
            sections = listOf(ScriptSectionDraft("第1幕", "活跃内容", false)),
            now = 1_000L,
        )

        // Seed an orphan STAGING doc + section + FTS
        val orphanId = "orphan-staging-1"
        db.scriptDao().insertDoc(
            ScriptDocEntity(
                id = orphanId,
                threadId = threadId,
                title = "孤儿草稿",
                sourceFileName = "orphan.txt",
                sourceFormat = "TXT",
                createdAt = 1_500L,
                updatedAt = 1_500L,
                status = ScriptDocStatus.STAGING,
            ),
        )
        db.scriptDao().insertSections(
            listOf(
                ScriptSectionEntity(
                    id = "orphan-sec-1",
                    scriptId = orphanId,
                    threadId = threadId,
                    orderIndex = 0,
                    title = "孤儿幕",
                    content = "",
                    charCount = 4,
                    isOutline = false,
                    createdAt = 1_500L,
                    contentBlob = ScriptSectionContentCodec.compress("孤儿正文"),
                ),
            ),
        )
        searchStore.indexSection("orphan-sec-1", orphanId, threadId, 0, false, "孤儿幕", "孤儿正文")

        // New import cleans up orphan STAGING automatically
        val bytes = "第一章 新的开始\n全新剧情。".toByteArray(Charsets.UTF_8)
        val newStaging = repo.importScriptStreaming(
            threadId = threadId,
            sourceFileName = "new.txt",
            openInputStream = { ByteArrayInputStream(bytes) },
            now = 2_000L,
        )
        assertNull(repo.getScriptById(orphanId))
        assertFalse(searchStore.hasIndexForScript(orphanId))
        assertEquals(activeA.id, repo.getScript(threadId)?.id)

        // Discard new staging leaves ACTIVE untouched
        repo.discardStagingScript(newStaging.stagingScriptId)
        assertNull(repo.getScriptById(newStaging.stagingScriptId))
        assertTrue(repo.getSections(newStaging.stagingScriptId).isEmpty())
        assertFalse(searchStore.hasIndexForScript(newStaging.stagingScriptId))
        assertEquals(activeA.id, repo.getScript(threadId)?.id)
    }

    @Test
    fun sectionMetasSearchAndSingleSectionEditStayConsistentWithFts() = runBlocking {
        val doc = repo.replaceScript(
            threadId = threadId,
            title = "检索与编辑测试",
            sourceFileName = null,
            sourceFormat = "PASTE",
            sections = listOf(
                ScriptSectionDraft("序章 世界观", "设定内容", isOutline = true),
                ScriptSectionDraft("第 1 幕 100% 线索", "旧线索：银质怀表。", isOutline = false),
                ScriptSectionDraft("第 2 幕 雨夜_码头", "普通对话。", isOutline = false),
            ),
            now = 1_000L,
        )

        val metas = repo.getSectionMetas(doc.id)
        assertEquals(3, metas.size)
        assertEquals("第 1 幕 100% 线索", metas[1].title)

        // LIKE escaping must treat '%' and '_' literally
        val percentHits = repo.searchSectionMetas(doc.id, "100%")
        assertEquals(listOf(metas[1].id), percentHits.map { it.id })
        val underscoreHits = repo.searchSectionMetas(doc.id, "雨夜_码头")
        assertEquals(listOf(metas[2].id), underscoreHits.map { it.id })

        // Single-section read & edit re-compresses GZIP & updates FTS
        assertEquals("旧线索：银质怀表。", repo.readSectionContent(metas[1].id))
        assertTrue(repo.updateSectionContent(metas[1].id, newTitle = "第 1 幕 修正", newContent = "新线索：琥珀发簪。", now = 2_000L))
        assertEquals("新线索：琥珀发簪。", repo.readSectionContent(metas[1].id))
        val rawSec = repo.getSectionById(metas[1].id)!!
        assertEquals("", rawSec.content)
        assertNotNull(rawSec.contentBlob)

        assertTrue(searchStore.search(doc.id, "银质怀表", null, true, 5).isEmpty())
        assertEquals(listOf(metas[1].id), searchStore.search(doc.id, "琥珀发簪", null, true, 5).map { it.sectionId })
    }

    @Test
    fun cancellingDuringOversizedDocxTextNodeAfterStagingFlushPreservesActiveScriptAndFts() = runBlocking {
        // Seed existing ACTIVE script A and verify FTS works before import
        val activeA = repo.replaceScript(
            threadId = threadId,
            title = "原剧本A-DOCX取消回归",
            sourceFileName = "active-a.txt",
            sourceFormat = "TXT",
            sections = listOf(
                ScriptSectionDraft("总纲", "旧剧本A世界观。", isOutline = true),
                ScriptSectionDraft("第1幕 旧巷", "旧剧本A里有翡翠棋盘。", isOutline = false),
            ),
            now = 1_000L,
        )
        assertEquals(1, searchStore.search(activeA.id, "翡翠棋盘", maxOrderExclusive = null, excludeOutline = true, limit = 5).size)

        // Valid DOCX: 35 normal chapters (> 30 batch limit) followed by ~5 MiB trailing <w:t> node
        val docxBytes = buildChapterPlusOversizedNodeDocx(
            chapterCount = 35,
            trailingNodeBytes = 5 * 1024 * 1024,
            seed = 701L,
        )

        var stagingFlushed = false
        var verifiedStagingRowsInDb = false
        var outerBytesRead = 0L
        var bytesAtStagingFlush = 0L
        var cancelTriggeredInStream = false
        var cancelledCaught = false
        var importJob: Job? = null

        importJob = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                repo.importScriptStreaming(
                    threadId = threadId,
                    sourceFileName = "mid-cancel.docx",
                    totalBytes = docxBytes.size.toLong(),
                    openInputStream = {
                        object : FilterInputStream(ByteArrayInputStream(docxBytes)) {
                            override fun read(): Int = super.read().also { b ->
                                if (b >= 0) {
                                    outerBytesRead++
                                    maybeCancelInOversizedNode()
                                }
                            }

                            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { n ->
                                if (n > 0) {
                                    outerBytesRead += n
                                    maybeCancelInOversizedNode()
                                }
                            }

                            private fun maybeCancelInOversizedNode() {
                                if (stagingFlushed && !cancelTriggeredInStream && outerBytesRead - bytesAtStagingFlush >= 256L * 1024) {
                                    cancelTriggeredInStream = true
                                    importJob?.cancel()
                                }
                            }
                        }
                    },
                    onProgress = {
                        if (!stagingFlushed) {
                            // Assert STAGING rows are actually persisted in DB before we enter/cancel the trailing node
                            val stagingIds = stagingDocIdsSync(threadId)
                            assertEquals(1, stagingIds.size)
                            val stagingId = stagingIds.first()
                            assertTrue(countRows("script_section", "scriptId", stagingId) > 0)
                            assertTrue(countRows("script_fts", "scriptId", stagingId) > 0)
                            verifiedStagingRowsInDb = true
                            stagingFlushed = true
                            bytesAtStagingFlush = outerBytesRead
                        }
                    },
                    now = 2_000L,
                )
            } catch (_: CancellationException) {
                cancelledCaught = true
            }
        }
        importJob.join()

        println(
            "Streaming DOCX cancel after STAGING flush: outerBytesRead=$outerBytesRead / docxBytes=${docxBytes.size}, bytesAtFlush=$bytesAtStagingFlush",
        )
        assertTrue("STAGING section & FTS persistence must be verified", verifiedStagingRowsInDb)
        assertTrue("Cancellation must be triggered inside stream read of trailing <w:t>", cancelTriggeredInStream)
        assertTrue("CancellationException must propagate from BoundedEntryInputStream", cancelledCaught)
        assertTrue("Stream must abort early before reading full DOCX", outerBytesRead < docxBytes.size / 2)

        // Zero STAGING residue in script_doc, script_section, script_fts
        assertTrue(repo.getStagingScripts(threadId).isEmpty())
        assertEquals(1, countRows("script_doc", "threadId", threadId))
        assertEquals(2, countRows("script_section", "threadId", threadId))
        assertEquals(2, countRows("script_fts", "threadId", threadId))

        // ACTIVE script A & its FTS index remain 100% intact
        assertEquals(activeA.id, repo.getScript(threadId)?.id)
        assertEquals(1, searchStore.search(activeA.id, "翡翠棋盘", maxOrderExclusive = null, excludeOutline = true, limit = 5).size)
    }

    @Test
    fun oversizedDocxTextNodeAfterStagingFlushFailsCleanlyAndPreservesActiveScriptAndFts() = runBlocking {
        // Seed existing ACTIVE script A and verify FTS works before import
        val activeA = repo.replaceScript(
            threadId = threadId,
            title = "原剧本A-DOCX超限回归",
            sourceFileName = "active-a.txt",
            sourceFormat = "TXT",
            sections = listOf(
                ScriptSectionDraft("总纲", "旧剧本A世界观。", isOutline = true),
                ScriptSectionDraft("第1幕 码头", "旧剧本A里有青花瓷瓶。", isOutline = false),
            ),
            now = 1_000L,
        )
        assertEquals(1, searchStore.search(activeA.id, "青花瓷瓶", maxOrderExclusive = null, excludeOutline = true, limit = 5).size)

        // Valid DOCX: 35 normal chapters (> 30 batch limit) followed by > 8 MiB trailing <w:t> node
        val docxBytes = buildChapterPlusOversizedNodeDocx(
            chapterCount = 35,
            trailingNodeBytes = (ScriptDocumentParser.MAX_DOCX_TEXT_NODE_BYTES + 128L * 1024L).toInt(),
            seed = 702L,
        )

        var verifiedStagingRowsInDb = false
        var thrown: ScriptImportException? = null
        try {
            repo.importScriptStreaming(
                threadId = threadId,
                sourceFileName = "oversized-tail.docx",
                totalBytes = docxBytes.size.toLong(),
                openInputStream = { ByteArrayInputStream(docxBytes) },
                onProgress = {
                    if (!verifiedStagingRowsInDb) {
                        val stagingIds = stagingDocIdsSync(threadId)
                        assertEquals(1, stagingIds.size)
                        val stagingId = stagingIds.first()
                        assertTrue(countRows("script_section", "scriptId", stagingId) > 0)
                        assertTrue(countRows("script_fts", "scriptId", stagingId) > 0)
                        verifiedStagingRowsInDb = true
                    }
                },
                now = 2_000L,
            )
        } catch (ex: ScriptImportException) {
            thrown = ex
        }

        assertTrue("STAGING section & FTS persistence must be verified", verifiedStagingRowsInDb)
        assertNotNull("Expected ScriptImportException on > 8 MiB <w:t> node", thrown)
        assertEquals(ScriptParseErrorCode.TOO_LARGE, thrown!!.code)
        assertEquals(ScriptDocumentParser.MSG_DOCX_NODE_TOO_LARGE, thrown.userMessage)

        // Zero STAGING residue in script_doc, script_section, script_fts
        assertTrue(repo.getStagingScripts(threadId).isEmpty())
        assertEquals(1, countRows("script_doc", "threadId", threadId))
        assertEquals(2, countRows("script_section", "threadId", threadId))
        assertEquals(2, countRows("script_fts", "threadId", threadId))

        // ACTIVE script A & its FTS index remain 100% intact
        assertEquals(activeA.id, repo.getScript(threadId)?.id)
        assertEquals(1, searchStore.search(activeA.id, "青花瓷瓶", maxOrderExclusive = null, excludeOutline = true, limit = 5).size)
    }

    private fun stagingDocIdsSync(targetThreadId: String): List<String> =
        db.openHelper.readableDatabase.query(
            "SELECT id FROM script_doc WHERE threadId = ? AND status = ?",
            arrayOf(targetThreadId, ScriptDocStatus.STAGING),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(cursor.getString(0))
                }
            }
        }

    private fun countRows(table: String, column: String, value: String): Int =
        db.openHelper.readableDatabase.query(
            "SELECT COUNT(*) FROM $table WHERE $column = ?",
            arrayOf(value),
        ).use { cursor ->
            cursor.moveToFirst()
            cursor.getInt(0)
        }

    private fun buildChapterPlusOversizedNodeDocx(
        chapterCount: Int,
        trailingNodeBytes: Int,
        seed: Long,
    ): ByteArray {
        val rng = Random(seed)
        val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789 ,."
        val tailChars = CharArray(trailingNodeBytes) { alphabet[rng.nextInt(alphabet.length)] }
        val xml = buildString(trailingNodeBytes + chapterCount * 120) {
            append("<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>")
            for (i in 1..chapterCount) {
                append("<w:p><w:r><w:t>第${i}章 章节${i}</w:t></w:r></w:p>")
                append("<w:p><w:r><w:t>第${i}章剧情推进，古宅灯影摇曳。</w:t></w:r></w:p>")
            }
            append("<w:p><w:r><w:t>")
            append(tailChars)
            append("</w:t></w:r></w:p>")
            append("</w:body></w:document>")
        }.toByteArray(Charsets.UTF_8)

        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("word/document.xml"))
            zos.write(xml)
            zos.closeEntry()
        }
        return baos.toByteArray()
    }
}
