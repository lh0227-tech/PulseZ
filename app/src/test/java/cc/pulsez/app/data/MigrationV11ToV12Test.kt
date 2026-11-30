package cc.pulsez.app.data

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteStatement
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import cc.pulsez.app.AppContainer
import cc.pulsez.app.data.attachments.AttachmentStore
import cc.pulsez.app.data.db.ChunkEntity
import cc.pulsez.app.data.db.ChunkSourceKind
import cc.pulsez.app.data.db.ChunkTermEntity
import cc.pulsez.app.data.db.PulsezDatabase
import cc.pulsez.app.data.db.ScriptAiRoleMode
import cc.pulsez.app.data.db.ScriptDocEntity
import cc.pulsez.app.data.db.ScriptDocStatus
import cc.pulsez.app.data.db.ScriptRetrievalMode
import cc.pulsez.app.data.db.ScriptSectionEntity
import cc.pulsez.app.data.repo.CharacterRepository
import cc.pulsez.app.data.settings.SettingsStore
import cc.pulsez.app.script.Fts4ScriptSearchStore
import cc.pulsez.app.script.ScriptRepository
import cc.pulsez.app.script.ScriptSectionContentCodec
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** v11 -> v12 migration, FTS4 script_fts isolation, triggers, and deletion propagation tests. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MigrationV11ToV12Test {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private var previousStore: AttachmentStore? = null

    @Before
    fun setUp() = runBlocking {
        previousStore = AttachmentStore.installedOrNull()
        AttachmentStore.resetForTest()
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(DB_NAME)
        context.deleteDatabase(APP_DB_NAME)
        SettingsStore(context).update { it.clear() }
    }

    @After
    fun tearDown() {
        val previous = previousStore
        if (previous != null) AttachmentStore.install(previous) else AttachmentStore.resetForTest()
        context.deleteDatabase(DB_NAME)
        context.deleteDatabase(APP_DB_NAME)
    }

    @Test
    fun v11MigratesToV12CleansScriptChunksPreservesChatAndInstallsAllGuards() = runBlocking {
        val fresh = Room.databaseBuilder(context, PulsezDatabase::class.java, DB_NAME)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .allowMainThreadQueries()
            .build()
        val threadId: String
        val segmentId: String
        try {
            val (_, thread) = CharacterRepository(fresh).createWithThread("阿淮", "温和")
            threadId = thread.id
            segmentId = thread.activeSegmentId!!
        } finally {
            fresh.close()
        }

        // Rewind to exact v11 schema and seed legacy v11 rows (CHAT chunk + SCRIPT chunk + v11 script_doc/section)
        downgradeToV11AndSeedLegacyData(threadId, segmentId)

        val migrated = Room.databaseBuilder(context, PulsezDatabase::class.java, DB_NAME)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .allowMainThreadQueries()
            .addMigrations(PulsezDatabase.MIGRATION_11_12)
            .build()
        try {
            val raw = migrated.openHelper.writableDatabase
            assertEquals(12, raw.version)

            // 1. Legacy SCRIPT chunk/term wiped; CHAT chunk/term 100% preserved
            assertTrue(migrated.chunkDao().byIds(listOf("legacy-script-chunk")).isEmpty())
            assertTrue(migrated.chunkDao().searchTerms(threadId, listOf("密信"), 10).isEmpty())
            val chatChunk = migrated.chunkDao().byIds(listOf("legacy-chat-chunk")).single()
            assertEquals("昨天一起喝桂花茶", chatChunk.text)
            assertEquals(ChunkSourceKind.CHAT, chatChunk.sourceKind)
            assertEquals(listOf("legacy-chat-chunk"), migrated.chunkDao().searchLiveTerms(threadId, listOf("桂花"), 10).map { it.chunkId })

            // 2. New v12 columns & defaults on script_doc, script_section, import_batch_group
            val migratedDoc = migrated.scriptDao().docByThread(threadId)
            assertNotNull(migratedDoc)
            migratedDoc!!
            assertEquals(ScriptDocStatus.ACTIVE, migratedDoc.status)
            assertEquals(ScriptRetrievalMode.SCENE, migratedDoc.retrievalMode)
            assertEquals(ScriptAiRoleMode.KEEP_SELF, migratedDoc.aiRoleMode)
            assertNull(migratedDoc.aiRoleName)
            assertNull(migratedDoc.userRoleName)

            val docCols = columnNames(raw, "script_doc")
            assertTrue(docCols.containsAll(listOf("status", "retrievalMode", "aiRoleMode", "aiRoleName", "userRoleName")))
            val secCols = columnNames(raw, "script_section")
            assertTrue(secCols.contains("contentBlob"))
            val grpCols = columnNames(raw, "import_batch_group")
            assertTrue(grpCols.containsAll(listOf("importMode", "importedScriptId", "tailSegmentId")))

            // 3. Legacy v11 plaintext script_section readable & backfilled into script_fts
            val sections = migrated.scriptDao().sectionsForScript(migratedDoc.id)
            assertEquals(2, sections.size)
            assertNull(sections[0].contentBlob)
            assertEquals("第一幕 钟楼暗格", sections[1].title)
            assertEquals(
                "暗格里藏着青铜怀表。",
                ScriptSectionContentCodec.decode(sections[1].content, sections[1].contentBlob),
            )
            val searchStore = Fts4ScriptSearchStore(migrated)
            assertTrue(searchStore.hasIndexForScript(migratedDoc.id))
            val hits = searchStore.search(migratedDoc.id, "青铜怀表", maxOrderExclusive = null, excludeOutline = true, limit = 5)
            assertEquals(listOf(sections[1].id), hits.map { it.sectionId })
        } finally {
            migrated.close()
        }

        // Reopen without migrations/callbacks to verify persisted triggers & raw script_fts
        val reopened = Room.databaseBuilder(context, PulsezDatabase::class.java, DB_NAME)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .allowMainThreadQueries()
            .build()
        try {
            val scriptRepo = ScriptRepository(reopened)
            val activeDoc = scriptRepo.getScript(threadId)!!

            // 4. Same threadId allows 1 ACTIVE + 1 STAGING, but rejects a 2nd ACTIVE (INSERT and UPDATE)
            val stagingDoc = ScriptDocEntity(
                id = "staging-doc",
                threadId = threadId,
                title = "流式草稿",
                sourceFileName = "big.txt",
                sourceFormat = "TXT",
                createdAt = 10L,
                updatedAt = 10L,
                status = ScriptDocStatus.STAGING,
            )
            reopened.scriptDao().insertDoc(stagingDoc)
            assertEquals("ACTIVE query must ignore STAGING", activeDoc.id, reopened.scriptDao().docByThread(threadId)?.id)
            assertNotNull(reopened.scriptDao().docById("staging-doc"))

            assertTrue(
                "inserting a 2nd ACTIVE script_doc on same thread must fail",
                runCatching {
                    reopened.scriptDao().insertDoc(
                        stagingDoc.copy(id = "second-active", status = ScriptDocStatus.ACTIVE),
                    )
                }.isFailure,
            )
            assertTrue(
                "updating STAGING to ACTIVE while another ACTIVE exists must fail",
                runCatching {
                    reopened.openHelper.writableDatabase.execSQL(
                        "UPDATE `script_doc` SET `status` = 'ACTIVE' WHERE `id` = 'staging-doc'",
                    )
                }.isFailure,
            )

            // 5. GZIP contentBlob section stores & decodes cleanly
            val gzText = "压缩后的长正文内容：星图线索藏在天文台穹顶。"
            val gzSection = ScriptSectionEntity(
                id = "sec-gz",
                scriptId = activeDoc.id,
                threadId = threadId,
                orderIndex = 2,
                title = "第二幕 天文台",
                content = "",
                charCount = gzText.length,
                isOutline = false,
                createdAt = 20L,
                contentBlob = ScriptSectionContentCodec.compress(gzText),
            )
            reopened.scriptDao().insertSections(listOf(gzSection))
            val loadedGz = reopened.scriptDao().sectionByOrder(activeDoc.id, 2)!!
            assertEquals(gzSection, loadedGz)
            assertEquals(gzText, ScriptSectionContentCodec.decode(loadedGz.content, loadedGz.contentBlob))

            // 6. Inserting sourceKind='SCRIPT' into chunk is blocked by guard_live_script_chunk_insert
            assertTrue(
                "SCRIPT chunk insert must be rejected in v12",
                runCatching {
                    reopened.chunkDao().insertAll(
                        listOf(
                            ChunkEntity(
                                id = "blocked-script-chunk",
                                threadId = threadId,
                                segmentId = "script:${activeDoc.id}",
                                text = "不应写入 chunk",
                                firstMessageAt = 0L,
                                lastMessageAt = 0L,
                                messageIds = "",
                                dim = 0,
                                vec = ByteArray(0),
                                scale = 1f,
                                model = "none",
                                createdAt = 1L,
                                sourceKind = ChunkSourceKind.SCRIPT,
                                scriptSectionId = gzSection.id,
                            ),
                        ),
                    )
                }.isFailure,
            )

            // 7. Deleting script_doc automatically cascades to script_fts via trigger
            val ftsStore = Fts4ScriptSearchStore(reopened)
            assertTrue(ftsStore.hasIndexForScript(activeDoc.id))
            reopened.scriptDao().deleteDocById(activeDoc.id)
            assertFalse(
                "cleanup_script_fts_after_doc_delete must clear script_fts",
                ftsStore.hasIndexForScript(activeDoc.id),
            )

            // 8. Deleting thread automatically cascades to script_fts via trigger
            reopened.scriptDao().deleteDocById("staging-doc")
            val freshActive = scriptRepo.replaceScript(
                threadId = threadId,
                title = "删会话测试",
                sourceFileName = null,
                sourceFormat = "PASTE",
                sections = listOf(
                    cc.pulsez.app.script.ScriptSectionDraft("第1幕", "琥珀吊坠线索。", false),
                ),
            )
            assertTrue(ftsStore.hasIndexForScript(freshActive.id))
            reopened.threadDao().deleteById(threadId)
            assertFalse(
                "cleanup_script_fts_after_thread_delete must clear script_fts",
                ftsStore.hasIndexForScript(freshActive.id),
            )
        } finally {
            reopened.close()
        }
    }

    @Test
    fun exportServiceClearAllWipesScriptFtsVirtualTable() = runBlocking {
        AttachmentStore.install(AttachmentStore(tempFolder.newFolder("files")))
        val app = AppContainer(context)
        try {
            val (_, thread) = app.characters.createWithThread("阿淮", "温和")
            val doc = app.scriptRepository.replaceScript(
                threadId = thread.id,
                title = "待清空剧本",
                sourceFileName = null,
                sourceFormat = "PASTE",
                sections = listOf(
                    cc.pulsez.app.script.ScriptSectionDraft("序", "星辰密码。", false),
                ),
            )
            assertTrue(app.scriptSearchStore.hasIndexForScript(doc.id))

            ExportService.clearAll(app, clearSecrets = {})

            assertFalse(app.scriptSearchStore.hasIndexForScript(doc.id))
            val count = app.database.openHelper.readableDatabase
                .query("SELECT COUNT(*) FROM `script_fts`").use { c ->
                    if (c.moveToFirst()) c.getInt(0) else -1
                }
            assertEquals(0, count)
        } finally {
            runCatching { app.database.close() }
        }
    }

    @Test
    fun v11ToV12BackfillsMultiScriptLargeDatasetInBatchesAndSupportsFtsSearch() = runBlocking {
        val fresh = Room.databaseBuilder(context, PulsezDatabase::class.java, DB_NAME)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .allowMainThreadQueries()
            .build()
        val threads = ArrayList<String>(3)
        try {
            val charRepo = CharacterRepository(fresh)
            repeat(3) { idx ->
                val (_, thread) = charRepo.createWithThread("角色$idx", "温和")
                threads += thread.id
            }
        } finally {
            fresh.close()
        }

        // Rewind to v11 schema and seed 3 scripts with 68 total sections (> 3 batches of 20)
        downgradeToV11Schema()
        val dbPath = context.getDatabasePath(DB_NAME).absolutePath
        val expectedKeywords = LinkedHashMap<String, Pair<String, String>>() // scriptId -> (keyword, sectionId)
        val totalSections = 68
        val sectionsPerScript = listOf(25, 23, 20)
        val distinctTokens = mapOf(
            0 to "琥珀怀表甲",
            19 to "青铜罗盘乙",
            20 to "银质星图丙",
            39 to "翡翠玉玺丁",
            40 to "墨玉印章戊",
            59 to "鎏金沙漏己",
            67 to "琉璃灯盏庚",
        )
        SQLiteDatabase.openDatabase(dbPath, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            raw.beginTransaction()
            try {
                var globalIdx = 0
                sectionsPerScript.forEachIndexed { sIdx, count ->
                    val scriptId = "v11-batch-script-$sIdx"
                    val threadId = threads[sIdx]
                    raw.execSQL(
                        "INSERT INTO `script_doc` (`id`,`threadId`,`title`,`sourceFileName`,`sourceFormat`,`createdAt`,`updatedAt`) " +
                            "VALUES ('$scriptId', '$threadId', '批次回填剧本$sIdx', 's$sIdx.txt', 'TXT', 100, 100)",
                    )
                    for (order in 0 until count) {
                        val secId = "v11-batch-sec-$globalIdx"
                        val uniqueToken = distinctTokens[globalIdx]
                        val title = if (order == 0) "世界观 $sIdx" else "第${order}幕 片段"
                        val content = if (uniqueToken != null) {
                            "第${globalIdx}段剧情：$uniqueToken。"
                        } else {
                            "第${globalIdx}段普通剧情推进，夜晚街道安静。"
                        }
                        val isOutline = if (order == 0) 1 else 0
                        raw.execSQL(
                            "INSERT INTO `script_section` (`id`,`scriptId`,`threadId`,`orderIndex`,`title`,`content`,`charCount`,`isOutline`,`createdAt`) " +
                                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                            arrayOf<Any>(secId, scriptId, threadId, order, title, content, content.length, isOutline, 100L + globalIdx),
                        )
                        if (uniqueToken != null) {
                            expectedKeywords["$scriptId:$globalIdx"] = uniqueToken to secId
                        }
                        globalIdx++
                    }
                }
                raw.execSQL("PRAGMA user_version = 11")
                raw.setTransactionSuccessful()
            } finally {
                raw.endTransaction()
            }
        }

        val migrated = Room.databaseBuilder(context, PulsezDatabase::class.java, DB_NAME)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .allowMainThreadQueries()
            .addMigrations(PulsezDatabase.MIGRATION_11_12)
            .build()
        try {
            val raw = migrated.openHelper.writableDatabase
            assertEquals(12, raw.version)

            val ftsCount = raw.query("SELECT COUNT(*) FROM `script_fts`").use { c ->
                if (c.moveToFirst()) c.getInt(0) else -1
            }
            assertEquals(totalSections, ftsCount)

            val searchStore = Fts4ScriptSearchStore(migrated)
            for ((scriptAndIdx, kwAndSec) in expectedKeywords) {
                val scriptId = scriptAndIdx.substringBefore(':')
                val (keyword, secId) = kwAndSec
                val hits = searchStore.search(
                    scriptId = scriptId,
                    queryText = keyword,
                    maxOrderExclusive = null,
                    excludeOutline = false,
                    limit = 5,
                )
                assertEquals("FTS search must find $secId for $keyword", listOf(secId), hits.map { it.sectionId })
            }
        } finally {
            migrated.close()
        }
    }

    @Test
    fun v11ToV12MigrationFailureRollsBackCleanlyAndLeavesV11DatabaseReopenable() = runBlocking {
        val fresh = Room.databaseBuilder(context, PulsezDatabase::class.java, DB_NAME)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .allowMainThreadQueries()
            .build()
        val threadId: String
        val segmentId: String
        try {
            val (_, thread) = CharacterRepository(fresh).createWithThread("阿淮", "温和")
            threadId = thread.id
            segmentId = thread.activeSegmentId!!
        } finally {
            fresh.close()
        }

        downgradeToV11AndSeedLegacyData(threadId, segmentId)
        val dbPath = context.getDatabasePath(DB_NAME).absolutePath
        SQLiteDatabase.openDatabase(dbPath, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            raw.beginTransaction()
            try {
                // Seed 24 additional sections (26 total -> spans > 1 batch of 20)
                for (order in 2..25) {
                    raw.execSQL(
                        "INSERT INTO `script_section` (`id`,`scriptId`,`threadId`,`orderIndex`,`title`,`content`,`charCount`,`isOutline`,`createdAt`) " +
                            "VALUES (?, 'v11-script', ?, ?, ?, ?, ?, 0, 200)",
                        arrayOf<Any>("v11-sec-$order", threadId, order, "第${order}幕", "批量回滚测试正文$order", 10),
                    )
                }
                raw.execSQL("PRAGMA user_version = 11")
                raw.setTransactionSuccessful()
            } finally {
                raw.endTransaction()
            }
        }

        val baseFactory = FrameworkSQLiteOpenHelperFactory()
        val failingFactory = SupportSQLiteOpenHelper.Factory { config ->
            val wrappedCallback = object : SupportSQLiteOpenHelper.Callback(config.callback.version) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    config.callback.onCreate(db)
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                    config.callback.onUpgrade(FtsInsertFailingDatabase(db, failOnInsertNumber = 22), oldVersion, newVersion)
                }

                override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                    config.callback.onDowngrade(db, oldVersion, newVersion)
                }

                override fun onOpen(db: SupportSQLiteDatabase) {
                    config.callback.onOpen(db)
                }

                override fun onConfigure(db: SupportSQLiteDatabase) {
                    config.callback.onConfigure(db)
                }
            }
            val wrappedConfig = SupportSQLiteOpenHelper.Configuration.builder(config.context)
                .name(config.name)
                .callback(wrappedCallback)
                .noBackupDirectory(config.useNoBackupDirectory)
                .allowDataLossOnRecovery(config.allowDataLossOnRecovery)
                .build()
            baseFactory.create(wrappedConfig)
        }

        val failedDb = Room.databaseBuilder(context, PulsezDatabase::class.java, DB_NAME)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .allowMainThreadQueries()
            .openHelperFactory(failingFactory)
            .addMigrations(PulsezDatabase.MIGRATION_11_12)
            .build()
        val failure = runCatching { failedDb.openHelper.writableDatabase }.exceptionOrNull()
        runCatching { failedDb.close() }
        assertNotNull("Simulated FTS insert failure must abort migration", failure)

        // Verify original v11 database is intact & reopenable at version 11
        SQLiteDatabase.openDatabase(dbPath, null, SQLiteDatabase.OPEN_READONLY).use { raw ->
            assertEquals(11, raw.version)
            val ftsExists = raw.rawQuery(
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='script_fts'",
                null,
            ).use { c -> c.moveToFirst() && c.getInt(0) > 0 }
            assertFalse("script_fts must be rolled back on migration failure", ftsExists)

            val docCount = raw.rawQuery("SELECT COUNT(*) FROM `script_doc`", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else -1
            }
            assertEquals(1, docCount)

            val secCount = raw.rawQuery("SELECT COUNT(*) FROM `script_section`", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else -1
            }
            assertEquals(26, secCount)

            val legacyScriptChunkCount = raw.rawQuery(
                "SELECT COUNT(*) FROM `chunk` WHERE `id` = 'legacy-script-chunk'",
                null,
            ).use { c -> if (c.moveToFirst()) c.getInt(0) else -1 }
            assertEquals(1, legacyScriptChunkCount)
        }

        // Now migrate cleanly without fault injection to prove DB remained completely healthy
        val recovered = Room.databaseBuilder(context, PulsezDatabase::class.java, DB_NAME)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .allowMainThreadQueries()
            .addMigrations(PulsezDatabase.MIGRATION_11_12)
            .build()
        try {
            assertEquals(12, recovered.openHelper.writableDatabase.version)
            val ftsCount = recovered.openHelper.readableDatabase
                .query("SELECT COUNT(*) FROM `script_fts`").use { c ->
                    if (c.moveToFirst()) c.getInt(0) else -1
                }
            assertEquals(26, ftsCount)
        } finally {
            recovered.close()
        }
    }

    private fun downgradeToV11Schema() {
        val dbPath = context.getDatabasePath(DB_NAME).absolutePath
        SQLiteDatabase.openDatabase(dbPath, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            raw.beginTransaction()
            try {
                raw.execSQL("PRAGMA foreign_keys=OFF")
                raw.execSQL("DROP TRIGGER IF EXISTS `guard_unique_active_script_doc_insert`")
                raw.execSQL("DROP TRIGGER IF EXISTS `guard_unique_active_script_doc_update`")
                raw.execSQL("DROP TRIGGER IF EXISTS `cleanup_script_fts_after_doc_delete`")
                raw.execSQL("DROP TRIGGER IF EXISTS `cleanup_script_fts_after_thread_delete`")
                raw.execSQL("DROP TRIGGER IF EXISTS `guard_live_script_chunk_insert`")
                raw.execSQL("DROP TABLE IF EXISTS `script_fts`")

                raw.execSQL("DROP TABLE IF EXISTS `script_doc`")
                raw.execSQL(
                    "CREATE TABLE `script_doc` (" +
                        "`id` TEXT NOT NULL, `threadId` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                        "`sourceFileName` TEXT, `sourceFormat` TEXT NOT NULL, `extraOutline` TEXT, " +
                        "`currentSectionIndex` INTEGER NOT NULL DEFAULT 0, " +
                        "`autoAdvance` INTEGER NOT NULL DEFAULT 1, " +
                        "`turnsSinceAdvance` INTEGER NOT NULL DEFAULT 0, " +
                        "`lastAdvanceAssistantMessageId` TEXT, `previousSectionIndex` INTEGER, " +
                        "`createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))",
                )
                raw.execSQL("CREATE UNIQUE INDEX `index_script_doc_threadId` ON `script_doc` (`threadId`)")

                raw.execSQL("DROP TABLE IF EXISTS `script_section`")
                raw.execSQL(
                    "CREATE TABLE `script_section` (" +
                        "`id` TEXT NOT NULL, `scriptId` TEXT NOT NULL, `threadId` TEXT NOT NULL, " +
                        "`orderIndex` INTEGER NOT NULL, `title` TEXT NOT NULL, `content` TEXT NOT NULL, " +
                        "`charCount` INTEGER NOT NULL, `isOutline` INTEGER NOT NULL DEFAULT 0, " +
                        "`createdAt` INTEGER NOT NULL, PRIMARY KEY(`id`))",
                )
                raw.execSQL("CREATE UNIQUE INDEX `index_script_section_scriptId_orderIndex` ON `script_section` (`scriptId`, `orderIndex`)")
                raw.execSQL("CREATE INDEX `index_script_section_threadId_orderIndex` ON `script_section` (`threadId`, `orderIndex`)")
                raw.execSQL("CREATE INDEX `index_script_section_scriptId_isOutline` ON `script_section` (`scriptId`, `isOutline`)")

                raw.execSQL("DROP TABLE IF EXISTS `import_batch_group`")
                raw.execSQL(
                    "CREATE TABLE `import_batch_group` (" +
                        "`id` TEXT NOT NULL, `batchId` TEXT NOT NULL, `targetCharacterId` TEXT, " +
                        "`targetThreadId` TEXT, `isNewCharacter` INTEGER NOT NULL, `name` TEXT NOT NULL, " +
                        "`persona` TEXT, `status` TEXT NOT NULL, `memoryFingerprint` TEXT, " +
                        "`beforeLastMessageAt` INTEGER, `beforeLastExtractAt` INTEGER, " +
                        "`beforeCharacterUpdatedAt` INTEGER, `importLastMessageAt` INTEGER, " +
                        "`importMessageCount` INTEGER NOT NULL, `errorCode` TEXT, PRIMARY KEY(`id`))",
                )
                raw.execSQL("CREATE INDEX `index_import_batch_group_batchId` ON `import_batch_group` (`batchId`)")
                raw.execSQL("CREATE INDEX `index_import_batch_group_targetCharacterId` ON `import_batch_group` (`targetCharacterId`)")
                raw.execSQL("CREATE INDEX `index_import_batch_group_targetThreadId` ON `import_batch_group` (`targetThreadId`)")

                raw.execSQL(
                    "CREATE TRIGGER `guard_live_script_chunk_insert` BEFORE INSERT ON `chunk` " +
                        "WHEN NEW.`sourceKind` = 'SCRIPT' AND (" +
                        "NEW.`scriptSectionId` IS NULL OR " +
                        "NOT EXISTS(SELECT 1 FROM `script_section` WHERE `id` = NEW.`scriptSectionId` AND `threadId` = NEW.`threadId`)" +
                        ") BEGIN SELECT RAISE(ABORT, 'script section deleted'); END",
                )

                raw.execSQL("PRAGMA user_version = 11")
                raw.setTransactionSuccessful()
            } finally {
                raw.endTransaction()
            }
        }
    }

    private class FtsInsertFailingDatabase(
        private val delegate: SupportSQLiteDatabase,
        private val failOnInsertNumber: Int,
    ) : SupportSQLiteDatabase by delegate {
        private var ftsInsertCount = 0

        override fun compileStatement(sql: String): SupportSQLiteStatement {
            val rawStmt = delegate.compileStatement(sql)
            if (!sql.contains("INSERT INTO `script_fts`")) return rawStmt
            return object : SupportSQLiteStatement by rawStmt {
                override fun executeInsert(): Long {
                    ftsInsertCount++
                    if (ftsInsertCount >= failOnInsertNumber) {
                        throw SQLiteException("simulated failure during v11->v12 FTS backfill")
                    }
                    return rawStmt.executeInsert()
                }
            }
        }
    }

    private fun downgradeToV11AndSeedLegacyData(threadId: String, segmentId: String) {
        val dbPath = context.getDatabasePath(DB_NAME).absolutePath
        SQLiteDatabase.openDatabase(dbPath, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            raw.beginTransaction()
            try {
                raw.execSQL("PRAGMA foreign_keys=OFF")
                raw.execSQL("DROP TRIGGER IF EXISTS `guard_unique_active_script_doc_insert`")
                raw.execSQL("DROP TRIGGER IF EXISTS `guard_unique_active_script_doc_update`")
                raw.execSQL("DROP TRIGGER IF EXISTS `cleanup_script_fts_after_doc_delete`")
                raw.execSQL("DROP TRIGGER IF EXISTS `cleanup_script_fts_after_thread_delete`")
                raw.execSQL("DROP TRIGGER IF EXISTS `guard_live_script_chunk_insert`")
                raw.execSQL("DROP TABLE IF EXISTS `script_fts`")

                // Recreate v11 script_doc with UNIQUE index on threadId
                raw.execSQL("DROP TABLE IF EXISTS `script_doc`")
                raw.execSQL(
                    "CREATE TABLE `script_doc` (" +
                        "`id` TEXT NOT NULL, `threadId` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                        "`sourceFileName` TEXT, `sourceFormat` TEXT NOT NULL, `extraOutline` TEXT, " +
                        "`currentSectionIndex` INTEGER NOT NULL DEFAULT 0, " +
                        "`autoAdvance` INTEGER NOT NULL DEFAULT 1, " +
                        "`turnsSinceAdvance` INTEGER NOT NULL DEFAULT 0, " +
                        "`lastAdvanceAssistantMessageId` TEXT, `previousSectionIndex` INTEGER, " +
                        "`createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))",
                )
                raw.execSQL("CREATE UNIQUE INDEX `index_script_doc_threadId` ON `script_doc` (`threadId`)")

                // Recreate v11 script_section without contentBlob
                raw.execSQL("DROP TABLE IF EXISTS `script_section`")
                raw.execSQL(
                    "CREATE TABLE `script_section` (" +
                        "`id` TEXT NOT NULL, `scriptId` TEXT NOT NULL, `threadId` TEXT NOT NULL, " +
                        "`orderIndex` INTEGER NOT NULL, `title` TEXT NOT NULL, `content` TEXT NOT NULL, " +
                        "`charCount` INTEGER NOT NULL, `isOutline` INTEGER NOT NULL DEFAULT 0, " +
                        "`createdAt` INTEGER NOT NULL, PRIMARY KEY(`id`))",
                )
                raw.execSQL("CREATE UNIQUE INDEX `index_script_section_scriptId_orderIndex` ON `script_section` (`scriptId`, `orderIndex`)")
                raw.execSQL("CREATE INDEX `index_script_section_threadId_orderIndex` ON `script_section` (`threadId`, `orderIndex`)")
                raw.execSQL("CREATE INDEX `index_script_section_scriptId_isOutline` ON `script_section` (`scriptId`, `isOutline`)")

                // Recreate v11 import_batch_group without v12 columns
                raw.execSQL("DROP TABLE IF EXISTS `import_batch_group`")
                raw.execSQL(
                    "CREATE TABLE `import_batch_group` (" +
                        "`id` TEXT NOT NULL, `batchId` TEXT NOT NULL, `targetCharacterId` TEXT, " +
                        "`targetThreadId` TEXT, `isNewCharacter` INTEGER NOT NULL, `name` TEXT NOT NULL, " +
                        "`persona` TEXT, `status` TEXT NOT NULL, `memoryFingerprint` TEXT, " +
                        "`beforeLastMessageAt` INTEGER, `beforeLastExtractAt` INTEGER, " +
                        "`beforeCharacterUpdatedAt` INTEGER, `importLastMessageAt` INTEGER, " +
                        "`importMessageCount` INTEGER NOT NULL, `errorCode` TEXT, PRIMARY KEY(`id`))",
                )
                raw.execSQL("CREATE INDEX `index_import_batch_group_batchId` ON `import_batch_group` (`batchId`)")
                raw.execSQL("CREATE INDEX `index_import_batch_group_targetCharacterId` ON `import_batch_group` (`targetCharacterId`)")
                raw.execSQL("CREATE INDEX `index_import_batch_group_targetThreadId` ON `import_batch_group` (`targetThreadId`)")

                // Restore v11 guard_live_script_chunk_insert
                raw.execSQL(
                    "CREATE TRIGGER `guard_live_script_chunk_insert` BEFORE INSERT ON `chunk` " +
                        "WHEN NEW.`sourceKind` = 'SCRIPT' AND (" +
                        "NEW.`scriptSectionId` IS NULL OR " +
                        "NOT EXISTS(SELECT 1 FROM `script_section` WHERE `id` = NEW.`scriptSectionId` AND `threadId` = NEW.`threadId`)" +
                        ") BEGIN SELECT RAISE(ABORT, 'script section deleted'); END",
                )

                // Seed v11 script_doc, script_section, SCRIPT chunk, and CHAT chunk
                raw.execSQL(
                    "INSERT INTO `script_doc` (`id`,`threadId`,`title`,`sourceFileName`,`sourceFormat`,`createdAt`,`updatedAt`) " +
                        "VALUES ('v11-script', '$threadId', '旧版剧本', 'old.txt', 'TXT', 100, 100)",
                )
                raw.execSQL(
                    "INSERT INTO `script_section` (`id`,`scriptId`,`threadId`,`orderIndex`,`title`,`content`,`charCount`,`isOutline`,`createdAt`) VALUES " +
                        "('v11-sec-0', 'v11-script', '$threadId', 0, '世界观', '城市终年落雪。', 7, 1, 100), " +
                        "('v11-sec-1', 'v11-script', '$threadId', 1, '第一幕 钟楼暗格', '暗格里藏着青铜怀表。', 11, 0, 100)",
                )
                raw.execSQL(
                    "INSERT INTO `chunk` (`id`,`threadId`,`segmentId`,`text`,`firstMessageAt`,`lastMessageAt`,`messageIds`,`dim`,`vec`,`scale`,`model`,`createdAt`,`deletedAt`,`embeddingConfigFingerprint`,`sourceKind`,`scriptSectionId`) VALUES " +
                        "('legacy-script-chunk', '$threadId', 'script:v11-script', '暗格里的密信', 0, 0, '', 0, X'', 1.0, 'none', 100, NULL, '', 'SCRIPT', 'v11-sec-1'), " +
                        "('legacy-chat-chunk', '$threadId', '$segmentId', '昨天一起喝桂花茶', 1000, 1000, 'm1', 0, X'', 1.0, 'none', 1000, NULL, '', 'CHAT', NULL)",
                )
                raw.execSQL(
                    "INSERT INTO `chunk_term` (`term`,`chunkId`,`threadId`,`weight`) VALUES " +
                        "('密信', 'legacy-script-chunk', '$threadId', 1), " +
                        "('桂花', 'legacy-chat-chunk', '$threadId', 1)",
                )

                raw.execSQL("PRAGMA user_version = 11")
                raw.setTransactionSuccessful()
            } finally {
                raw.endTransaction()
            }
        }
    }

    private fun columnNames(db: SupportSQLiteDatabase, table: String): Set<String> =
        db.query("PRAGMA table_info(`$table`)").use { cursor ->
            buildSet {
                val idx = cursor.getColumnIndexOrThrow("name")
                while (cursor.moveToNext()) add(cursor.getString(idx))
            }
        }

    private companion object {
        const val DB_NAME = "migration_v11_to_v12_test.db"
        const val APP_DB_NAME = "pulsez.db"
    }
}
