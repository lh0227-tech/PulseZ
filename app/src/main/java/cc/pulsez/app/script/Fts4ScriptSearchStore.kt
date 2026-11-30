package cc.pulsez.app.script

import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteDatabase
import cc.pulsez.app.data.db.PulsezDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 基于 SQLite 原生 FTS4 虚表 `script_fts` 与 [OkapiBm25Scorer] 的默认 [ScriptSearchStore] 实现。
 *
 * - 物理隔离日常聊天记忆 `chunk` / `chunk_term`，0 第三方依赖、0 包体增量；
 * - 严格使用 `CAST(orderIndex AS INTEGER)` 与 `CAST(isOutline AS INTEGER)` 过滤，避免 FTS4 文本列字典序误判。
 */
class Fts4ScriptSearchStore(
    private val db: PulsezDatabase,
    private val scorer: OkapiBm25Scorer = OkapiBm25Scorer(),
) : ScriptSearchStore {

    override suspend fun indexSection(
        sectionId: String,
        scriptId: String,
        threadId: String,
        orderIndex: Int,
        isOutline: Boolean,
        title: String,
        content: String,
    ) {
        indexSections(
            listOf(
                ScriptSearchIndexItem(
                    sectionId = sectionId,
                    scriptId = scriptId,
                    threadId = threadId,
                    orderIndex = orderIndex,
                    isOutline = isOutline,
                    title = title,
                    content = content,
                ),
            ),
        )
    }

    override suspend fun indexSections(items: List<ScriptSearchIndexItem>) {
        if (items.isEmpty()) return
        db.withTransaction {
            val writable = db.openHelper.writableDatabase
            PulsezDatabase.installScriptFts(writable)

            val sectionIds = items.map { it.sectionId }.filter { it.isNotBlank() }.distinct()
            sectionIds.chunked(SQLITE_BIND_BATCH).forEach { batch ->
                val placeholders = batch.joinToString(",") { "?" }
                writable.execSQL(
                    "DELETE FROM `script_fts` WHERE `sectionId` IN ($placeholders)",
                    batch.toTypedArray<Any?>(),
                )
            }

            val insertStmt = writable.compileStatement(
                "INSERT INTO `script_fts` (`sectionId`, `scriptId`, `threadId`, `orderIndex`, `isOutline`, `tokens`) " +
                    "VALUES (?, ?, ?, ?, ?, ?)",
            )
            try {
                for (item in items) {
                    val tokens = ScriptSearchTokenizer.tokenizeForIndex(item.title, item.content)
                    if (tokens.isEmpty()) continue
                    insertStmt.clearBindings()
                    insertStmt.bindString(1, item.sectionId)
                    insertStmt.bindString(2, item.scriptId)
                    insertStmt.bindString(3, item.threadId)
                    insertStmt.bindString(4, item.orderIndex.toString())
                    insertStmt.bindString(5, if (item.isOutline) "1" else "0")
                    insertStmt.bindString(6, tokens)
                    insertStmt.executeInsert()
                }
            } finally {
                insertStmt.close()
            }
        }
    }

    override suspend fun search(
        scriptId: String,
        queryText: String,
        maxOrderExclusive: Int?,
        excludeOutline: Boolean,
        limit: Int,
    ): List<ScriptSearchHit> {
        if (scriptId.isBlank() || limit <= 0) return emptyList()
        val queryTerms = ScriptSearchTokenizer.extractQueryTerms(queryText)
        val matchExpr = ScriptSearchTokenizer.formatFtsMatchQuery(queryTerms)
        if (matchExpr.isEmpty()) return emptyList()

        return runRead {
            val readable = db.openHelper.readableDatabase
            if (!tableExists(readable)) return@runRead emptyList()

            val args = ArrayList<Any>(4)
            args.add(matchExpr)
            args.add(scriptId)

            val sql = buildString {
                append(
                    "SELECT `sectionId`, CAST(`orderIndex` AS INTEGER) AS ord, " +
                        "matchinfo(`script_fts`, 'pcxnal') AS mi " +
                        "FROM `script_fts` " +
                        "WHERE `script_fts` MATCH ? AND `scriptId` = ?",
                )
                if (maxOrderExclusive != null) {
                    append(" AND CAST(`orderIndex` AS INTEGER) < ?")
                    args.add(maxOrderExclusive)
                }
                if (excludeOutline) {
                    append(" AND CAST(`isOutline` AS INTEGER) = 0")
                }
            }

            val hits = ArrayList<ScriptSearchHit>()
            readable.query(SimpleSQLiteQuery(sql, args.toTypedArray())).use { cursor ->
                val secIdx = cursor.getColumnIndexOrThrow("sectionId")
                val ordIdx = cursor.getColumnIndexOrThrow("ord")
                val miIdx = cursor.getColumnIndexOrThrow("mi")
                while (cursor.moveToNext()) {
                    val sectionId = cursor.getString(secIdx)
                    val orderIndex = cursor.getInt(ordIdx)
                    val blob = cursor.getBlob(miIdx) ?: continue
                    val parsed = scorer.parseMatchInfo(blob)
                    val score = scorer.score(
                        matchInfo = parsed,
                        targetColumnIndex = TOKENS_COLUMN_INDEX,
                    )
                    if (score > 0.0 && score.isFinite()) {
                        hits.add(
                            ScriptSearchHit(
                                sectionId = sectionId,
                                orderIndex = orderIndex,
                                score = score,
                            ),
                        )
                    }
                }
            }
            hits.sortedWith(
                compareByDescending<ScriptSearchHit> { it.score }
                    .thenBy { it.orderIndex }
                    .thenBy { it.sectionId },
            ).take(limit)
        }
    }

    override suspend fun deleteBySection(sectionId: String) {
        if (sectionId.isBlank()) return
        db.withTransaction {
            val writable = db.openHelper.writableDatabase
            PulsezDatabase.installScriptFts(writable)
            writable.execSQL("DELETE FROM `script_fts` WHERE `sectionId` = ?", arrayOf<Any?>(sectionId))
        }
    }

    override suspend fun deleteByScript(scriptId: String) {
        if (scriptId.isBlank()) return
        db.withTransaction {
            val writable = db.openHelper.writableDatabase
            PulsezDatabase.installScriptFts(writable)
            writable.execSQL("DELETE FROM `script_fts` WHERE `scriptId` = ?", arrayOf<Any?>(scriptId))
        }
    }

    override suspend fun deleteByThread(threadId: String) {
        if (threadId.isBlank()) return
        db.withTransaction {
            val writable = db.openHelper.writableDatabase
            PulsezDatabase.installScriptFts(writable)
            writable.execSQL("DELETE FROM `script_fts` WHERE `threadId` = ?", arrayOf<Any?>(threadId))
        }
    }

    override suspend fun clearAll() {
        db.withTransaction {
            val writable = db.openHelper.writableDatabase
            PulsezDatabase.installScriptFts(writable)
            writable.execSQL("DELETE FROM `script_fts`")
        }
    }

    override suspend fun hasIndexForScript(scriptId: String): Boolean {
        if (scriptId.isBlank()) return false
        return runRead {
            val readable = db.openHelper.readableDatabase
            if (!tableExists(readable)) return@runRead false
            readable.query(
                SimpleSQLiteQuery(
                    "SELECT 1 FROM `script_fts` WHERE `scriptId` = ? LIMIT 1",
                    arrayOf(scriptId),
                ),
            ).use { cursor -> cursor.moveToFirst() }
        }
    }

    private fun tableExists(readable: SupportSQLiteDatabase): Boolean =
        readable.query(
            SimpleSQLiteQuery(
                "SELECT 1 FROM `sqlite_master` WHERE `type` = 'table' AND `name` = 'script_fts' LIMIT 1",
            ),
        ).use { cursor -> cursor.moveToFirst() }

    private suspend inline fun <T> runRead(crossinline block: () -> T): T =
        if (db.inTransaction()) block() else withContext(Dispatchers.IO) { block() }

    companion object {
        private const val SQLITE_BIND_BATCH: Int = 500
        private const val TOKENS_COLUMN_INDEX: Int = 5
    }
}
