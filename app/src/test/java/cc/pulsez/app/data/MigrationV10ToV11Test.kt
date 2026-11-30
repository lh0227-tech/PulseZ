package cc.pulsez.app.data

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import cc.pulsez.app.data.db.ChunkEntity
import cc.pulsez.app.data.db.ChunkSourceKind
import cc.pulsez.app.data.db.ChunkTermEntity
import cc.pulsez.app.data.db.DeletedCharacterEntity
import cc.pulsez.app.data.db.PulsezDatabase
import cc.pulsez.app.data.db.ScriptDocEntity
import cc.pulsez.app.data.db.ScriptSectionEntity
import cc.pulsez.app.data.db.ThreadEntity
import cc.pulsez.app.data.db.ThreadKind
import cc.pulsez.app.data.repo.CharacterDeletionRepository
import cc.pulsez.app.data.repo.CharacterRepository
import cc.pulsez.app.data.attachments.AttachmentStore
import cc.pulsez.app.script.ScriptRepository
import cc.pulsez.app.script.ScriptSectionDraft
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
import java.io.File

/** v10 -> v11 adds `script_doc`, `script_section`, `chunk.sourceKind`/`scriptSectionId`, and script DB guards. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MigrationV10ToV11Test {

    private lateinit var context: Context
    private lateinit var storeDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(DB_NAME)
        storeDir = File(context.cacheDir, "migration-v10-v11-${System.nanoTime()}")
        storeDir.mkdirs()
    }

    @After
    fun tearDown() {
        context.deleteDatabase(DB_NAME)
        storeDir.deleteRecursively()
    }

    @Test
    fun v10ChunksMigrateWithChatKindAndScriptTablesAndGuardsWork() = runBlocking {
        val fresh = Room.databaseBuilder(context, PulsezDatabase::class.java, DB_NAME)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .allowMainThreadQueries()
            .build()
        val roleId: String
        val threadId: String
        val segmentId: String
        try {
            val (role, thread) = CharacterRepository(fresh).createWithThread("阿淮", "温和")
            roleId = role.id
            threadId = thread.id
            segmentId = thread.activeSegmentId!!
            fresh.chunkDao().insertAll(
                listOf(
                    ChunkEntity(
                        id = "c-v10",
                        threadId = threadId,
                        segmentId = segmentId,
                        text = "旧聊天记忆片段",
                        firstMessageAt = 1_000L,
                        lastMessageAt = 2_000L,
                        messageIds = "m-1",
                        dim = 2,
                        vec = byteArrayOf(10, 20),
                        scale = 0.5f,
                        model = "embed-1",
                        createdAt = 2_000L,
                        embeddingConfigFingerprint = "fp-1",
                    ),
                ),
            )
            fresh.chunkDao().insertTerms(
                listOf(ChunkTermEntity(term = "聊天", chunkId = "c-v10", threadId = threadId, weight = 1)),
            )
        } finally {
            fresh.close()
        }

        downgradeToV10()

        val migrated = Room.databaseBuilder(context, PulsezDatabase::class.java, DB_NAME)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .allowMainThreadQueries()
            .addMigrations(PulsezDatabase.MIGRATION_10_11, PulsezDatabase.MIGRATION_11_12)
            .build()
        try {
            val raw = migrated.openHelper.writableDatabase
            assertEquals(12, raw.version)

            val chunk = migrated.chunkDao().forSegment(segmentId).single()
            assertEquals("c-v10", chunk.id)
            assertEquals(ChunkSourceKind.CHAT, chunk.sourceKind)
            assertNull(chunk.scriptSectionId)

            val meta = migrated.chunkDao().vectorMetaPage(threadId, 10, 0).single()
            assertEquals(ChunkSourceKind.CHAT, meta.sourceKind)
            assertNull(meta.scriptSectionId)

            val docCols = columnNames(raw, "script_doc")
            assertTrue(docCols.containsAll(listOf(
                "id", "threadId", "title", "sourceFileName", "sourceFormat", "extraOutline",
                "currentSectionIndex", "autoAdvance", "turnsSinceAdvance",
                "lastAdvanceAssistantMessageId", "previousSectionIndex", "createdAt", "updatedAt",
            )))

            val secCols = columnNames(raw, "script_section")
            assertTrue(secCols.containsAll(listOf(
                "id", "scriptId", "threadId", "orderIndex", "title",
                "content", "charCount", "isOutline", "createdAt",
            )))

            val repo = ScriptRepository(migrated)
            val doc = repo.replaceScript(
                threadId = threadId,
                title = "雨夜剧本",
                sourceFileName = "rain.txt",
                sourceFormat = "TXT",
                sections = listOf(
                    ScriptSectionDraft("世界观", "城市终年有雨。", true),
                    ScriptSectionDraft("第一幕", "钟楼下响起脚步声。", false),
                ),
                now = 5_000L,
            )
            assertEquals(doc.id, repo.getScript(threadId)?.id)
            assertEquals(2, repo.getSections(doc.id).size)

            // Unique threadId index must prevent a second script_doc on the same thread.
            assertTrue(
                runCatching {
                    migrated.scriptDao().insertDoc(
                        ScriptDocEntity(
                            id = "dup-script",
                            threadId = threadId,
                            title = "重复",
                            sourceFileName = null,
                            sourceFormat = "PASTE",
                            createdAt = 6_000L,
                            updatedAt = 6_000L,
                        ),
                    )
                }.isFailure,
            )
        } finally {
            migrated.close()
        }

        // Reopen without migrations/callbacks to verify SQLite triggers persisted.
        val reopened = Room.databaseBuilder(context, PulsezDatabase::class.java, DB_NAME)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .allowMainThreadQueries()
            .build()
        try {
            // Group thread cannot host a script_doc
            reopened.threadDao().upsert(
                ThreadEntity(
                    id = "group-thread",
                    characterId = null,
                    title = "群聊",
                    createdAt = 1L,
                    lastMessageAt = 1L,
                    activeSegmentId = null,
                    segmentOrdinal = 0,
                    totalMessages = 0,
                    totalTokens = 0,
                    kind = ThreadKind.GROUP,
                ),
            )
            assertTrue(
                "group thread must be rejected by guard_live_script_doc_insert",
                runCatching {
                    reopened.scriptDao().insertDoc(
                        ScriptDocEntity(
                            id = "s-group",
                            threadId = "group-thread",
                            title = "非法群剧本",
                            sourceFileName = null,
                            sourceFormat = "PASTE",
                            createdAt = 1L,
                            updatedAt = 1L,
                        ),
                    )
                }.isFailure,
            )
            assertTrue(
                "orphan script_section must be rejected by guard_live_script_section_insert",
                runCatching {
                    reopened.scriptDao().insertSections(
                        listOf(
                            ScriptSectionEntity(
                                id = "sec-orphan",
                                scriptId = "missing-script",
                                threadId = threadId,
                                orderIndex = 0,
                                title = "孤儿",
                                content = "内容",
                                charCount = 2,
                                createdAt = 1L,
                            ),
                        ),
                    )
                }.isFailure,
            )
            assertTrue(
                "script chunk without live section must be rejected by guard_live_script_chunk_insert",
                runCatching {
                    reopened.chunkDao().insertAll(
                        listOf(
                            ChunkEntity(
                                id = "c-orphan-script",
                                threadId = threadId,
                                segmentId = "script:missing",
                                text = "迟到向量",
                                firstMessageAt = 0L,
                                lastMessageAt = 0L,
                                messageIds = "",
                                dim = 2,
                                vec = byteArrayOf(1, 2),
                                scale = 1f,
                                model = "embed",
                                createdAt = 1L,
                                sourceKind = ChunkSourceKind.SCRIPT,
                                scriptSectionId = "missing-section",
                            ),
                        ),
                    )
                }.isFailure,
            )

            // Character deletion propagates to script_doc and script_section as well as chunks/terms
            val deletion = CharacterDeletionRepository(reopened)
            deletion.deleteCharacters(listOf(roleId), AttachmentStore(storeDir))
            assertNull(reopened.scriptDao().docByThread(threadId))
            assertTrue(reopened.scriptDao().sectionsForThread(threadId).isEmpty())
            assertTrue(reopened.chunkDao().vectorMetaPage(threadId, 10, 0).isEmpty())

            // Deleted character tombstone also blocks script_doc insert
            reopened.deletedCharacterDao().tombstone(DeletedCharacterEntity(roleId, 9_000L))
            assertFalse(
                runCatching {
                    reopened.scriptDao().insertDoc(
                        ScriptDocEntity(
                            id = "s-after-del",
                            threadId = threadId,
                            title = "复活",
                            sourceFileName = null,
                            sourceFormat = "PASTE",
                            createdAt = 1L,
                            updatedAt = 1L,
                        ),
                    )
                }.isSuccess,
            )
        } finally {
            reopened.close()
        }
    }

    private fun downgradeToV10() {
        val dbPath = context.getDatabasePath(DB_NAME).absolutePath
        SQLiteDatabase.openDatabase(dbPath, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            raw.beginTransaction()
            try {
                raw.execSQL("PRAGMA foreign_keys=OFF")
                raw.execSQL("DROP TRIGGER IF EXISTS `guard_live_script_doc_insert`")
                raw.execSQL("DROP TRIGGER IF EXISTS `guard_unique_active_script_doc_insert`")
                raw.execSQL("DROP TRIGGER IF EXISTS `guard_unique_active_script_doc_update`")
                raw.execSQL("DROP TRIGGER IF EXISTS `guard_live_script_section_insert`")
                raw.execSQL("DROP TRIGGER IF EXISTS `guard_live_script_chunk_insert`")
                raw.execSQL("DROP TRIGGER IF EXISTS `cleanup_script_fts_after_doc_delete`")
                raw.execSQL("DROP TRIGGER IF EXISTS `cleanup_script_fts_after_thread_delete`")
                raw.execSQL("DROP TABLE IF EXISTS `script_fts`")
                raw.execSQL("DROP TABLE IF EXISTS `script_section`")
                raw.execSQL("DROP TABLE IF EXISTS `script_doc`")
                raw.execSQL("DROP INDEX IF EXISTS `index_import_batch_group_batchId`")
                raw.execSQL("DROP INDEX IF EXISTS `index_import_batch_group_targetCharacterId`")
                raw.execSQL("DROP INDEX IF EXISTS `index_import_batch_group_targetThreadId`")
                raw.execSQL(
                    "CREATE TABLE `import_batch_group_v10` (" +
                        "`id` TEXT NOT NULL, `batchId` TEXT NOT NULL, `targetCharacterId` TEXT, `targetThreadId` TEXT, " +
                        "`isNewCharacter` INTEGER NOT NULL, `name` TEXT NOT NULL, `persona` TEXT, `status` TEXT NOT NULL, " +
                        "`memoryFingerprint` TEXT, `beforeLastMessageAt` INTEGER, `beforeLastExtractAt` INTEGER, " +
                        "`beforeCharacterUpdatedAt` INTEGER, `importLastMessageAt` INTEGER, `importMessageCount` INTEGER NOT NULL, " +
                        "`errorCode` TEXT, PRIMARY KEY(`id`))",
                )
                raw.execSQL(
                    "INSERT INTO `import_batch_group_v10` (`id`,`batchId`,`targetCharacterId`,`targetThreadId`,`isNewCharacter`,`name`,`persona`,`status`,`memoryFingerprint`,`beforeLastMessageAt`,`beforeLastExtractAt`,`beforeCharacterUpdatedAt`,`importLastMessageAt`,`importMessageCount`,`errorCode`) " +
                        "SELECT `id`,`batchId`,`targetCharacterId`,`targetThreadId`,`isNewCharacter`,`name`,`persona`,`status`,`memoryFingerprint`,`beforeLastMessageAt`,`beforeLastExtractAt`,`beforeCharacterUpdatedAt`,`importLastMessageAt`,`importMessageCount`,`errorCode` FROM `import_batch_group`",
                )
                raw.execSQL("DROP TABLE `import_batch_group`")
                raw.execSQL("ALTER TABLE `import_batch_group_v10` RENAME TO `import_batch_group`")
                raw.execSQL("CREATE INDEX `index_import_batch_group_batchId` ON `import_batch_group` (`batchId`)")
                raw.execSQL("CREATE INDEX `index_import_batch_group_targetCharacterId` ON `import_batch_group` (`targetCharacterId`)")
                raw.execSQL("CREATE INDEX `index_import_batch_group_targetThreadId` ON `import_batch_group` (`targetThreadId`)")
                raw.execSQL("DROP INDEX IF EXISTS `index_chunk_threadId_createdAt`")
                raw.execSQL("DROP INDEX IF EXISTS `index_chunk_threadId_lastMessageAt`")
                raw.execSQL("DROP INDEX IF EXISTS `index_chunk_threadId_model`")
                raw.execSQL("DROP INDEX IF EXISTS `index_chunk_threadId_sourceKind`")
                raw.execSQL("DROP INDEX IF EXISTS `index_chunk_scriptSectionId`")
                raw.execSQL(
                    "CREATE TABLE `chunk_v10` (" +
                        "`id` TEXT NOT NULL, `threadId` TEXT NOT NULL, `segmentId` TEXT NOT NULL, `text` TEXT NOT NULL, " +
                        "`firstMessageAt` INTEGER NOT NULL, `lastMessageAt` INTEGER NOT NULL, `messageIds` TEXT NOT NULL, " +
                        "`dim` INTEGER NOT NULL, `vec` BLOB NOT NULL, `scale` REAL NOT NULL, `model` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, `deletedAt` INTEGER, " +
                        "`embeddingConfigFingerprint` TEXT NOT NULL DEFAULT '', PRIMARY KEY(`id`))",
                )
                raw.execSQL(
                    "INSERT INTO `chunk_v10` (`id`,`threadId`,`segmentId`,`text`,`firstMessageAt`,`lastMessageAt`,`messageIds`,`dim`,`vec`,`scale`,`model`,`createdAt`,`deletedAt`,`embeddingConfigFingerprint`) " +
                        "SELECT `id`,`threadId`,`segmentId`,`text`,`firstMessageAt`,`lastMessageAt`,`messageIds`,`dim`,`vec`,`scale`,`model`,`createdAt`,`deletedAt`,`embeddingConfigFingerprint` FROM `chunk`",
                )
                raw.execSQL("DROP TABLE `chunk`")
                raw.execSQL("ALTER TABLE `chunk_v10` RENAME TO `chunk`")
                raw.execSQL("CREATE INDEX `index_chunk_threadId_createdAt` ON `chunk` (`threadId`, `createdAt`)")
                raw.execSQL("CREATE INDEX `index_chunk_threadId_lastMessageAt` ON `chunk` (`threadId`, `lastMessageAt`)")
                raw.execSQL("CREATE INDEX `index_chunk_threadId_model` ON `chunk` (`threadId`, `model`)")
                raw.execSQL("PRAGMA user_version = 10")
                raw.setTransactionSuccessful()
            } finally {
                raw.endTransaction()
            }
        }
    }

    private fun columnNames(db: androidx.sqlite.db.SupportSQLiteDatabase, table: String): Set<String> =
        db.query("PRAGMA table_info(`$table`)").use { cursor ->
            buildSet {
                val idx = cursor.getColumnIndexOrThrow("name")
                while (cursor.moveToNext()) add(cursor.getString(idx))
            }
        }

    private companion object {
        const val DB_NAME = "migration_v10_to_v11_test.db"
    }
}
