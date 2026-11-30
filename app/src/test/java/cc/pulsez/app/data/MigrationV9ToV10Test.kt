package cc.pulsez.app.data

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import cc.pulsez.app.data.db.ChunkEntity
import cc.pulsez.app.data.db.ChunkTermEntity
import cc.pulsez.app.data.db.MessageEntity
import cc.pulsez.app.data.db.PulsezDatabase
import cc.pulsez.app.data.repo.CharacterRepository
import cc.pulsez.app.data.repo.ChatRepository
import cc.pulsez.app.data.settings.Settings
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** v9 -> v10 adds `thread.windowTierOverride` (default NULL) and `index_chunk_term_threadId_term`. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MigrationV9ToV10Test {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(DB_NAME)
    }

    @After
    fun tearDown() {
        context.deleteDatabase(DB_NAME)
    }

    @Test
    fun v9ThreadsSurviveWithNullOverrideAndNewIndexAndTokenQueryWork() = runBlocking {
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
            fresh.threadDao().updateWindowTierOverride(threadId, Settings.TIER_64K)
            fresh.messageDao().upsert(
                MessageEntity(
                    id = "m-ok-1",
                    threadId = threadId,
                    segmentId = segmentId,
                    role = "user",
                    content = "1234567890", // length/2 = 5 > tokens=2
                    tokens = 2,
                    emotion = null,
                    status = "OK",
                    draft = null,
                    usageIn = null,
                    usageOut = null,
                    previousContent = null,
                    createdAt = 1_000L,
                ),
            )
            fresh.messageDao().upsert(
                MessageEntity(
                    id = "m-ok-2",
                    threadId = threadId,
                    segmentId = segmentId,
                    role = "assistant",
                    content = "hi", // length/2 = 1 < tokens=20
                    tokens = 20,
                    emotion = null,
                    status = "OK",
                    draft = null,
                    usageIn = null,
                    usageOut = null,
                    previousContent = null,
                    createdAt = 2_000L,
                ),
            )
            fresh.messageDao().upsert(
                MessageEntity(
                    id = "m-deleted",
                    threadId = threadId,
                    segmentId = segmentId,
                    role = "user",
                    content = "deleted",
                    tokens = 999,
                    emotion = null,
                    status = "OK",
                    draft = null,
                    usageIn = null,
                    usageOut = null,
                    previousContent = null,
                    createdAt = 3_000L,
                    deletedAt = 3_500L,
                ),
            )
            fresh.messageDao().upsert(
                MessageEntity(
                    id = "m-failed",
                    threadId = threadId,
                    segmentId = segmentId,
                    role = "assistant",
                    content = "failed",
                    tokens = 888,
                    emotion = null,
                    status = "FAILED",
                    draft = null,
                    usageIn = null,
                    usageOut = null,
                    previousContent = null,
                    createdAt = 4_000L,
                ),
            )
            fresh.chunkDao().insertAll(
                listOf(
                    ChunkEntity(
                        id = "c-1",
                        threadId = threadId,
                        segmentId = segmentId,
                        text = "杭州下雨了",
                        firstMessageAt = 1_000L,
                        lastMessageAt = 2_000L,
                        messageIds = "m-ok-1,m-ok-2",
                        dim = 0,
                        vec = ByteArray(0),
                        scale = 1f,
                        model = "none",
                        createdAt = 2_000L,
                    ),
                ),
            )
            fresh.chunkDao().insertTerms(
                listOf(ChunkTermEntity(term = "杭州", chunkId = "c-1", threadId = threadId, weight = 1)),
            )
        } finally {
            fresh.close()
        }

        downgradeToV9()

        val migrated = Room.databaseBuilder(context, PulsezDatabase::class.java, DB_NAME)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .allowMainThreadQueries()
            .addMigrations(
                PulsezDatabase.MIGRATION_9_10,
                PulsezDatabase.MIGRATION_10_11,
                PulsezDatabase.MIGRATION_11_12,
            )
            .build()
        try {
            val raw = migrated.openHelper.writableDatabase
            assertEquals(12, raw.version)

            val existing = migrated.threadDao().byId(threadId)!!
            assertNull("v9 existing thread must have null windowTierOverride", existing.windowTierOverride)

            val chatRepo = ChatRepository(migrated)
            chatRepo.setThreadWindowTierOverride(threadId, Settings.TIER_300K)
            assertEquals(Settings.TIER_300K, migrated.threadDao().byId(threadId)?.windowTierOverride)
            chatRepo.setThreadWindowTierOverride(threadId, null)
            assertNull(migrated.threadDao().byId(threadId)?.windowTierOverride)

            assertEquals(25, chatRepo.openSegmentEstimatedTokens(threadId))

            val indexExists = raw.query(
                "SELECT 1 FROM sqlite_master WHERE type = 'index' AND tbl_name = 'chunk_term' AND name = 'index_chunk_term_threadId_term'",
            ).use { cursor -> cursor.moveToFirst() }
            assertTrue("index_chunk_term_threadId_term must exist after migration", indexExists)

            val termHits = migrated.chunkDao().searchLiveTerms(threadId, listOf("杭州"), 10)
            assertEquals(listOf("c-1"), termHits.map { it.chunkId })
        } finally {
            migrated.close()
        }
    }

    private fun downgradeToV9() {
        val dbPath = context.getDatabasePath(DB_NAME).absolutePath
        SQLiteDatabase.openDatabase(dbPath, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            raw.beginTransaction()
            try {
                raw.execSQL("PRAGMA foreign_keys=OFF")
                raw.execSQL("DROP INDEX IF EXISTS `index_chunk_term_threadId_term`")
                raw.execSQL(
                    """
                    CREATE TABLE `thread_v9` (
                        `id` TEXT NOT NULL,
                        `characterId` TEXT,
                        `title` TEXT,
                        `createdAt` INTEGER NOT NULL,
                        `lastMessageAt` INTEGER NOT NULL,
                        `activeSegmentId` TEXT,
                        `segmentOrdinal` INTEGER NOT NULL,
                        `totalMessages` INTEGER NOT NULL,
                        `totalTokens` INTEGER NOT NULL,
                        `lastExtractAt` INTEGER NOT NULL,
                        `archived` INTEGER NOT NULL,
                        `kind` TEXT NOT NULL DEFAULT 'SINGLE',
                        `lastSingleChatActivityAt` INTEGER,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`characterId`) REFERENCES `character`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
                raw.execSQL(
                    """
                    INSERT INTO `thread_v9` (
                        `id`, `characterId`, `title`, `createdAt`, `lastMessageAt`,
                        `activeSegmentId`, `segmentOrdinal`, `totalMessages`, `totalTokens`,
                        `lastExtractAt`, `archived`, `kind`, `lastSingleChatActivityAt`
                    )
                    SELECT
                        `id`, `characterId`, `title`, `createdAt`, `lastMessageAt`,
                        `activeSegmentId`, `segmentOrdinal`, `totalMessages`, `totalTokens`,
                        `lastExtractAt`, `archived`, `kind`, `lastSingleChatActivityAt`
                    FROM `thread`
                    """.trimIndent(),
                )
                raw.execSQL("DROP TABLE `thread`")
                raw.execSQL("ALTER TABLE `thread_v9` RENAME TO `thread`")
                raw.execSQL("CREATE INDEX IF NOT EXISTS `index_thread_characterId` ON `thread` (`characterId`)")
                raw.execSQL("CREATE INDEX IF NOT EXISTS `index_thread_lastMessageAt` ON `thread` (`lastMessageAt`)")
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
                    "CREATE TABLE `import_batch_group_v9` (" +
                        "`id` TEXT NOT NULL, `batchId` TEXT NOT NULL, `targetCharacterId` TEXT, `targetThreadId` TEXT, " +
                        "`isNewCharacter` INTEGER NOT NULL, `name` TEXT NOT NULL, `persona` TEXT, `status` TEXT NOT NULL, " +
                        "`memoryFingerprint` TEXT, `beforeLastMessageAt` INTEGER, `beforeLastExtractAt` INTEGER, " +
                        "`beforeCharacterUpdatedAt` INTEGER, `importLastMessageAt` INTEGER, `importMessageCount` INTEGER NOT NULL, " +
                        "`errorCode` TEXT, PRIMARY KEY(`id`))",
                )
                raw.execSQL(
                    "INSERT INTO `import_batch_group_v9` (`id`,`batchId`,`targetCharacterId`,`targetThreadId`,`isNewCharacter`,`name`,`persona`,`status`,`memoryFingerprint`,`beforeLastMessageAt`,`beforeLastExtractAt`,`beforeCharacterUpdatedAt`,`importLastMessageAt`,`importMessageCount`,`errorCode`) " +
                        "SELECT `id`,`batchId`,`targetCharacterId`,`targetThreadId`,`isNewCharacter`,`name`,`persona`,`status`,`memoryFingerprint`,`beforeLastMessageAt`,`beforeLastExtractAt`,`beforeCharacterUpdatedAt`,`importLastMessageAt`,`importMessageCount`,`errorCode` FROM `import_batch_group`",
                )
                raw.execSQL("DROP TABLE `import_batch_group`")
                raw.execSQL("ALTER TABLE `import_batch_group_v9` RENAME TO `import_batch_group`")
                raw.execSQL("CREATE INDEX `index_import_batch_group_batchId` ON `import_batch_group` (`batchId`)")
                raw.execSQL("CREATE INDEX `index_import_batch_group_targetCharacterId` ON `import_batch_group` (`targetCharacterId`)")
                raw.execSQL("CREATE INDEX `index_import_batch_group_targetThreadId` ON `import_batch_group` (`targetThreadId`)")
                raw.execSQL("DROP INDEX IF EXISTS `index_chunk_threadId_createdAt`")
                raw.execSQL("DROP INDEX IF EXISTS `index_chunk_threadId_lastMessageAt`")
                raw.execSQL("DROP INDEX IF EXISTS `index_chunk_threadId_model`")
                raw.execSQL("DROP INDEX IF EXISTS `index_chunk_threadId_sourceKind`")
                raw.execSQL("DROP INDEX IF EXISTS `index_chunk_scriptSectionId`")
                raw.execSQL(
                    "CREATE TABLE `chunk_v9` (" +
                        "`id` TEXT NOT NULL, `threadId` TEXT NOT NULL, `segmentId` TEXT NOT NULL, `text` TEXT NOT NULL, " +
                        "`firstMessageAt` INTEGER NOT NULL, `lastMessageAt` INTEGER NOT NULL, `messageIds` TEXT NOT NULL, " +
                        "`dim` INTEGER NOT NULL, `vec` BLOB NOT NULL, `scale` REAL NOT NULL, `model` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, `deletedAt` INTEGER, " +
                        "`embeddingConfigFingerprint` TEXT NOT NULL DEFAULT '', PRIMARY KEY(`id`))",
                )
                raw.execSQL(
                    "INSERT INTO `chunk_v9` (`id`,`threadId`,`segmentId`,`text`,`firstMessageAt`,`lastMessageAt`,`messageIds`,`dim`,`vec`,`scale`,`model`,`createdAt`,`deletedAt`,`embeddingConfigFingerprint`) " +
                        "SELECT `id`,`threadId`,`segmentId`,`text`,`firstMessageAt`,`lastMessageAt`,`messageIds`,`dim`,`vec`,`scale`,`model`,`createdAt`,`deletedAt`,`embeddingConfigFingerprint` FROM `chunk`",
                )
                raw.execSQL("DROP TABLE `chunk`")
                raw.execSQL("ALTER TABLE `chunk_v9` RENAME TO `chunk`")
                raw.execSQL("CREATE INDEX `index_chunk_threadId_createdAt` ON `chunk` (`threadId`, `createdAt`)")
                raw.execSQL("CREATE INDEX `index_chunk_threadId_lastMessageAt` ON `chunk` (`threadId`, `lastMessageAt`)")
                raw.execSQL("CREATE INDEX `index_chunk_threadId_model` ON `chunk` (`threadId`, `model`)")
                raw.execSQL("PRAGMA user_version = 9")
                raw.setTransactionSuccessful()
            } finally {
                raw.endTransaction()
            }
        }
    }

    private companion object {
        const val DB_NAME = "migration_v9_to_v10_test.db"
    }
}
