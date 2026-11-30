package cc.pulsez.app.script

import android.util.Log
import androidx.room.withTransaction
import cc.pulsez.app.data.db.PulsezDatabase
import cc.pulsez.app.data.db.ScriptAiRoleMode
import cc.pulsez.app.data.db.ScriptDocEntity
import cc.pulsez.app.data.db.ScriptDocStatus
import cc.pulsez.app.data.db.ScriptRetrievalMode
import cc.pulsez.app.data.db.ScriptSectionEntity
import cc.pulsez.app.data.db.ScriptSectionMeta
import cc.pulsez.app.util.Ids
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.InputStream

enum class ScriptSectionMatchSource {
    TITLE,
    CONTENT,
    BOTH,
}

data class ScriptSectionSearchMatch(
    val meta: ScriptSectionMeta,
    val matchSource: ScriptSectionMatchSource,
)

data class ScriptSectionDraft(
    val title: String,
    val content: String,
    val isOutline: Boolean,
)

data class ScriptImportProgress(
    val sectionsParsed: Int,
    val totalChars: Long,
    val bytesRead: Long,
    val totalBytes: Long,
)

data class StagingScriptImportResult(
    val stagingScriptId: String,
    val title: String,
    val sectionCount: Int,
    val totalChars: Long,
    val outlineCount: Int,
    val sourceFormat: String = ScriptSourceFormat.TXT.name,
)

class ScriptImportException(
    val code: ScriptParseErrorCode,
    val userMessage: String,
    cause: Throwable? = null,
) : RuntimeException(userMessage, cause)

sealed interface TurnAdvanceOutcome {
    data class Advanced(
        val doc: ScriptDocEntity,
        val newSection: ScriptSectionEntity,
        val totalSections: Int,
    ) : TurnAdvanceOutcome

    data class Stayed(
        val doc: ScriptDocEntity,
    ) : TurnAdvanceOutcome

    data object Skipped : TurnAdvanceOutcome
}

/**
 * 单聊专属剧本仓储（v0.8.0）：
 * - 200 MB 流式切幕 + `STAGING` 分批短事务落盘（中断绝不破坏旧 `ACTIVE` 剧本）；
 * - 原生 GZIP BLOB 存储正文（`content = ""` + `contentBlob`）；
 * - 目录轻量投影查询与单幕按需解压编辑、节律保护翻页、回退与 FTS4 全文索引维护。
 */
class ScriptRepository(
    private val db: PulsezDatabase,
    private val searchStore: ScriptSearchStore = Fts4ScriptSearchStore(db),
) {

    suspend fun replaceScript(
        threadId: String,
        title: String,
        sourceFileName: String?,
        sourceFormat: String,
        sections: List<ScriptSectionDraft>,
        extraOutline: String? = null,
        autoAdvance: Boolean = true,
        retrievalMode: String = ScriptRetrievalMode.SCENE,
        aiRoleMode: String = ScriptAiRoleMode.KEEP_SELF,
        aiRoleName: String? = null,
        userRoleName: String? = null,
        now: Long = System.currentTimeMillis(),
    ): ScriptDocEntity {
        require(sections.isNotEmpty()) { "script sections must not be empty" }
        val normalizedTitle = title.trim().ifEmpty { "未命名剧本" }
        val normalizedExtra = extraOutline?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { truncateSafe(it, ScriptSplitter.OUTLINE_HARD_LIMIT_CHARS) }
        val normalizedRetrievalMode = normalizeRetrievalMode(retrievalMode)
        val normalizedAiRoleMode = normalizeAiRoleMode(aiRoleMode)
        val normalizedAiRoleName = aiRoleName?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedUserRoleName = userRoleName?.trim()?.takeIf { it.isNotEmpty() }
        val scriptId = Ids.new()
        val doc = ScriptDocEntity(
            id = scriptId,
            threadId = threadId,
            title = normalizedTitle,
            sourceFileName = sourceFileName,
            sourceFormat = sourceFormat,
            extraOutline = normalizedExtra,
            currentSectionIndex = 0,
            autoAdvance = autoAdvance,
            turnsSinceAdvance = 0,
            lastAdvanceAssistantMessageId = null,
            previousSectionIndex = null,
            createdAt = now,
            updatedAt = now,
            status = ScriptDocStatus.ACTIVE,
            retrievalMode = normalizedRetrievalMode,
            aiRoleMode = normalizedAiRoleMode,
            aiRoleName = normalizedAiRoleName,
            userRoleName = normalizedUserRoleName,
        )
        val sectionEntities = ArrayList<ScriptSectionEntity>(sections.size)
        val searchItems = ArrayList<ScriptSearchIndexItem>(sections.size)
        sections.forEachIndexed { index, draft ->
            val secId = Ids.new()
            val secTitle = draft.title.trim().ifEmpty { "第 ${index + 1} 幕" }
            sectionEntities.add(
                ScriptSectionEntity(
                    id = secId,
                    scriptId = scriptId,
                    threadId = threadId,
                    orderIndex = index,
                    title = secTitle,
                    content = "",
                    charCount = draft.content.length,
                    isOutline = draft.isOutline,
                    createdAt = now,
                    contentBlob = ScriptSectionContentCodec.compress(draft.content),
                ),
            )
            searchItems.add(
                ScriptSearchIndexItem(
                    sectionId = secId,
                    scriptId = scriptId,
                    threadId = threadId,
                    orderIndex = index,
                    isOutline = draft.isOutline,
                    title = secTitle,
                    content = draft.content,
                ),
            )
        }

        db.withTransaction {
            clearScriptInTransaction(threadId)
            db.scriptDao().insertDoc(doc)
            sectionEntities.chunked(SQLITE_BATCH_SIZE).forEach { batch ->
                db.scriptDao().insertSections(batch)
            }
            searchItems.chunked(FTS_BATCH_SIZE).forEach { batch ->
                searchStore.indexSections(batch)
            }
        }
        return doc
    }

    suspend fun replaceScript(
        threadId: String,
        splitResult: ScriptSplitResult,
        sourceFileName: String?,
        sourceFormat: String,
        extraOutline: String? = null,
        autoAdvance: Boolean = true,
        retrievalMode: String = ScriptRetrievalMode.SCENE,
        aiRoleMode: String = ScriptAiRoleMode.KEEP_SELF,
        aiRoleName: String? = null,
        userRoleName: String? = null,
        now: Long = System.currentTimeMillis(),
    ): ScriptDocEntity = replaceScript(
        threadId = threadId,
        title = splitResult.title,
        sourceFileName = sourceFileName,
        sourceFormat = sourceFormat,
        sections = splitResult.sections.map { sec ->
            ScriptSectionDraft(
                title = sec.title,
                content = sec.content,
                isOutline = sec.isOutline,
            )
        },
        extraOutline = extraOutline,
        autoAdvance = autoAdvance,
        retrievalMode = retrievalMode,
        aiRoleMode = aiRoleMode,
        aiRoleName = aiRoleName,
        userRoleName = userRoleName,
        now = now,
    )

    suspend fun importScriptStreaming(
        threadId: String,
        sourceFileName: String?,
        sourceFormat: String = ScriptSourceFormat.TXT.name,
        titleHint: String? = null,
        totalBytes: Long = -1L,
        declaredSizeBytes: Long? = totalBytes.takeIf { it >= 0L },
        parser: ScriptDocumentParser = ScriptDocumentParser(),
        openInputStream: () -> InputStream,
        onProgress: (ScriptImportProgress) -> Unit = {},
        now: Long = System.currentTimeMillis(),
    ): StagingScriptImportResult = withContext(Dispatchers.IO) {
        cleanupOrphanStagingScripts(threadId)

        val stagingScriptId = Ids.new()
        val initialTitle = ScriptSplitter.resolveTitleFromHint(titleHint ?: sourceFileName)
            ?: ScriptSplitter.DEFAULT_SCRIPT_TITLE
        val stagingDoc = ScriptDocEntity(
            id = stagingScriptId,
            threadId = threadId,
            title = initialTitle,
            sourceFileName = sourceFileName,
            sourceFormat = sourceFormat,
            extraOutline = null,
            currentSectionIndex = 0,
            autoAdvance = true,
            turnsSinceAdvance = 0,
            lastAdvanceAssistantMessageId = null,
            previousSectionIndex = null,
            createdAt = now,
            updatedAt = now,
            status = ScriptDocStatus.STAGING,
        )
        db.withTransaction {
            db.scriptDao().insertDoc(stagingDoc)
        }

        try {
            var sectionsParsed = 0
            var totalChars = 0L
            var outlineCount = 0
            var lastBytesRead = 0L
            var pendingChars = 0
            val pendingSections = ArrayList<StreamedScriptSection>(IMPORT_BATCH_MAX_SECTIONS)

            val splitter = StreamingScriptSplitter(
                titleHint = titleHint ?: sourceFileName,
            ) { section ->
                pendingSections.add(section)
                pendingChars += section.charCount
                sectionsParsed++
                totalChars += section.charCount
                if (section.isOutline) outlineCount++

                if (pendingSections.size >= IMPORT_BATCH_MAX_SECTIONS || pendingChars >= IMPORT_BATCH_MAX_CHARS) {
                    currentCoroutineContext().ensureActive()
                    flushBatchInTransaction(
                        scriptId = stagingScriptId,
                        threadId = threadId,
                        batch = pendingSections,
                        now = now,
                    )
                    pendingSections.clear()
                    pendingChars = 0
                    onProgress(
                        ScriptImportProgress(
                            sectionsParsed = sectionsParsed,
                            totalChars = totalChars,
                            bytesRead = lastBytesRead,
                            totalBytes = totalBytes,
                        ),
                    )
                }
            }

            val streamResult = openInputStream().use { input ->
                parser.parseStreamingChunksSuspend(
                    input = input,
                    fileName = sourceFileName,
                    declaredSizeBytes = declaredSizeBytes,
                    onBytesRead = { bytes -> lastBytesRead = bytes },
                ) { line, isContinuation ->
                    splitter.feedLine(line, isContinuation)
                }
            }

            when (streamResult) {
                is ScriptStreamResult.Failure -> throw ScriptImportException(
                    code = streamResult.code,
                    userMessage = streamResult.userMessage,
                    cause = streamResult.cause,
                )

                is ScriptStreamResult.Success -> {
                    currentCoroutineContext().ensureActive()
                    val summary = splitter.finish()
                    if (pendingSections.isNotEmpty()) {
                        flushBatchInTransaction(
                            scriptId = stagingScriptId,
                            threadId = threadId,
                            batch = pendingSections,
                            now = now,
                        )
                        pendingSections.clear()
                        pendingChars = 0
                        onProgress(
                            ScriptImportProgress(
                                sectionsParsed = sectionsParsed,
                                totalChars = totalChars,
                                bytesRead = maxOf(lastBytesRead, streamResult.bytesRead),
                                totalBytes = totalBytes,
                            ),
                        )
                    }
                    if (summary.sectionCount <= 0) {
                        throw ScriptImportException(
                            code = ScriptParseErrorCode.EMPTY,
                            userMessage = ScriptDocumentParser.MSG_EMPTY,
                        )
                    }
                    val resolvedFormat = streamResult.format.name
                    db.scriptDao().updateDocTitleAndFormat(
                        scriptId = stagingScriptId,
                        title = summary.title,
                        sourceFormat = resolvedFormat,
                        updatedAt = now,
                    )
                    StagingScriptImportResult(
                        stagingScriptId = stagingScriptId,
                        title = summary.title,
                        sectionCount = summary.sectionCount,
                        totalChars = summary.totalChars,
                        outlineCount = summary.outlineCount,
                        sourceFormat = resolvedFormat,
                    )
                }
            }
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                runCatching {
                    db.withTransaction {
                        deleteScriptByIdInTransaction(stagingScriptId)
                    }
                }.onFailure { Log.w(TAG, "cleanup staging script failed: id=$stagingScriptId", it) }
            }
            throw t
        }
    }

    suspend fun activateStagingScript(
        threadId: String,
        stagingScriptId: String,
        title: String,
        extraOutline: String? = null,
        retrievalMode: String = ScriptRetrievalMode.SCENE,
        aiRoleMode: String = ScriptAiRoleMode.KEEP_SELF,
        aiRoleName: String? = null,
        userRoleName: String? = null,
        outlineSectionIds: Set<String>? = null,
        now: Long = System.currentTimeMillis(),
    ): ScriptDocEntity? = db.withTransaction {
        val stagingDoc = db.scriptDao().docById(stagingScriptId) ?: return@withTransaction null
        if (stagingDoc.threadId != threadId || stagingDoc.status != ScriptDocStatus.STAGING) {
            return@withTransaction null
        }

        if (outlineSectionIds != null) {
            val metas = db.scriptDao().sectionMetasByScript(stagingScriptId)
            val toEnable = metas.filter { !it.isOutline && it.id in outlineSectionIds }.map { it.id }
            val toDisable = metas.filter { it.isOutline && it.id !in outlineSectionIds }.map { it.id }
            toEnable.chunked(SQLITE_BATCH_SIZE).forEach { batch ->
                db.scriptDao().setSectionsOutline(batch, true)
            }
            toDisable.chunked(SQLITE_BATCH_SIZE).forEach { batch ->
                db.scriptDao().setSectionsOutline(batch, false)
            }
            val changedIds = toEnable + toDisable
            if (changedIds.isNotEmpty()) {
                val changedSections = getSectionsByIds(changedIds)
                val reindexItems = ScriptIndexer.buildSearchItems(stagingDoc, changedSections)
                reindexItems.chunked(FTS_BATCH_SIZE).forEach { batch ->
                    searchStore.indexSections(batch)
                }
            }
        }

        // 严格按 oldDoc.id 删除旧 ACTIVE，严禁按 threadId 清删以免误伤刚刚落盘的 STAGING。
        val oldActive = db.scriptDao().docByThread(threadId)
        if (oldActive != null && oldActive.id != stagingScriptId) {
            deleteScriptByIdInTransaction(oldActive.id)
        }
        db.chunkDao().deleteScriptTermsForThread(threadId)
        db.chunkDao().deleteScriptChunksForThread(threadId)

        val normalizedTitle = title.trim().ifEmpty { stagingDoc.title.ifBlank { "未命名剧本" } }
        val normalizedExtra = extraOutline?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { truncateSafe(it, ScriptSplitter.OUTLINE_HARD_LIMIT_CHARS) }
        val normalizedRetrievalMode = normalizeRetrievalMode(retrievalMode)
        val normalizedAiRoleMode = normalizeAiRoleMode(aiRoleMode)
        val normalizedAiRoleName = aiRoleName?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedUserRoleName = userRoleName?.trim()?.takeIf { it.isNotEmpty() }

        db.scriptDao().activateDoc(
            scriptId = stagingScriptId,
            title = normalizedTitle,
            extraOutline = normalizedExtra,
            retrievalMode = normalizedRetrievalMode,
            aiRoleMode = normalizedAiRoleMode,
            aiRoleName = normalizedAiRoleName,
            userRoleName = normalizedUserRoleName,
            updatedAt = now,
        )
        db.scriptDao().docById(stagingScriptId)
    }

    suspend fun activateStagingScriptAtEnd(
        threadId: String,
        stagingScriptId: String,
        title: String,
        extraOutline: String? = null,
        retrievalMode: String = ScriptRetrievalMode.SCENE,
        aiRoleMode: String = ScriptAiRoleMode.KEEP_SELF,
        aiRoleName: String? = null,
        userRoleName: String? = null,
        now: Long = System.currentTimeMillis(),
    ): ScriptDocEntity? = db.withTransaction {
        val total = db.scriptDao().sectionCount(stagingScriptId)
        val targetIndex = (total - 1).coerceAtLeast(0)
        activateStagingScriptInTransaction(
            threadId = threadId,
            stagingScriptId = stagingScriptId,
            title = title,
            extraOutline = extraOutline,
            retrievalMode = retrievalMode,
            aiRoleMode = aiRoleMode,
            aiRoleName = aiRoleName,
            userRoleName = userRoleName,
            currentSectionIndex = targetIndex,
            now = now,
        )
    }

    /** 供 DeepSeek 流式剧本分流逐批创建 STAGING 文档、追加幕与原子激活的轻量桥接。 */
    suspend fun beginStagingScript(
        threadId: String,
        title: String,
        sourceFileName: String?,
        sourceFormat: String = "DEEPSEEK",
        now: Long = System.currentTimeMillis(),
    ): String = withContext(Dispatchers.IO) {
        cleanupOrphanStagingScripts(threadId)
        val stagingScriptId = Ids.new()
        val normalizedTitle = title.trim().ifEmpty { ScriptSplitter.DEFAULT_SCRIPT_TITLE }
        val stagingDoc = ScriptDocEntity(
            id = stagingScriptId,
            threadId = threadId,
            title = normalizedTitle,
            sourceFileName = sourceFileName,
            sourceFormat = sourceFormat,
            extraOutline = null,
            currentSectionIndex = 0,
            autoAdvance = true,
            turnsSinceAdvance = 0,
            lastAdvanceAssistantMessageId = null,
            previousSectionIndex = null,
            createdAt = now,
            updatedAt = now,
            status = ScriptDocStatus.STAGING,
        )
        db.withTransaction {
            db.scriptDao().insertDoc(stagingDoc)
        }
        stagingScriptId
    }

    suspend fun appendStagingSectionsBatch(
        scriptId: String,
        threadId: String,
        batch: List<StreamedScriptSection>,
        now: Long = System.currentTimeMillis(),
    ) {
        flushBatchInTransaction(
            scriptId = scriptId,
            threadId = threadId,
            batch = batch,
            now = now,
        )
    }

    internal suspend fun activateStagingScriptInTransaction(
        threadId: String,
        stagingScriptId: String,
        title: String,
        extraOutline: String? = null,
        retrievalMode: String = ScriptRetrievalMode.SCENE,
        aiRoleMode: String = ScriptAiRoleMode.KEEP_SELF,
        aiRoleName: String? = null,
        userRoleName: String? = null,
        currentSectionIndex: Int = 0,
        now: Long = System.currentTimeMillis(),
    ): ScriptDocEntity? {
        val stagingDoc = db.scriptDao().docById(stagingScriptId) ?: return null
        if (stagingDoc.threadId != threadId || stagingDoc.status != ScriptDocStatus.STAGING) {
            return null
        }

        // 严格按 oldDoc.id 删除旧 ACTIVE，严禁按 threadId 清删以免误伤刚刚落盘的 STAGING。
        val oldActive = db.scriptDao().docByThread(threadId)
        if (oldActive != null && oldActive.id != stagingScriptId) {
            deleteScriptByIdInTransaction(oldActive.id)
        }
        db.chunkDao().deleteScriptTermsForThread(threadId)
        db.chunkDao().deleteScriptChunksForThread(threadId)

        val normalizedTitle = title.trim().ifEmpty { stagingDoc.title.ifBlank { ScriptSplitter.DEFAULT_SCRIPT_TITLE } }
        val normalizedExtra = extraOutline?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { truncateSafe(it, ScriptSplitter.OUTLINE_HARD_LIMIT_CHARS) }
        val normalizedRetrievalMode = normalizeRetrievalMode(retrievalMode)
        val normalizedAiRoleMode = normalizeAiRoleMode(aiRoleMode)
        val normalizedAiRoleName = aiRoleName?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedUserRoleName = userRoleName?.trim()?.takeIf { it.isNotEmpty() }

        db.scriptDao().activateDoc(
            scriptId = stagingScriptId,
            title = normalizedTitle,
            extraOutline = normalizedExtra,
            retrievalMode = normalizedRetrievalMode,
            aiRoleMode = normalizedAiRoleMode,
            aiRoleName = normalizedAiRoleName,
            userRoleName = normalizedUserRoleName,
            updatedAt = now,
        )
        val total = db.scriptDao().sectionCount(stagingScriptId)
        val clampedIndex = if (total > 0) currentSectionIndex.coerceIn(0, total - 1) else 0
        if (clampedIndex != 0) {
            db.scriptDao().updateProgress(
                scriptId = stagingScriptId,
                currentSectionIndex = clampedIndex,
                turnsSinceAdvance = 0,
                lastAdvanceAssistantMessageId = null,
                previousSectionIndex = null,
                updatedAt = now,
            )
        }
        return db.scriptDao().docById(stagingScriptId)
    }

    suspend fun updateScriptRoleAndMode(
        scriptId: String,
        retrievalMode: String,
        aiRoleMode: String,
        aiRoleName: String?,
        userRoleName: String?,
        now: Long = System.currentTimeMillis(),
    ): ScriptDocEntity? = db.withTransaction {
        val doc = db.scriptDao().docById(scriptId) ?: return@withTransaction null
        if (doc.status != ScriptDocStatus.ACTIVE) return@withTransaction null
        val normalizedRetrievalMode = normalizeRetrievalMode(retrievalMode)
        val normalizedAiRoleMode = normalizeAiRoleMode(aiRoleMode)
        val normalizedAiRoleName = aiRoleName?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedUserRoleName = userRoleName?.trim()?.takeIf { it.isNotEmpty() }
        db.scriptDao().activateDoc(
            scriptId = doc.id,
            title = doc.title,
            extraOutline = doc.extraOutline,
            retrievalMode = normalizedRetrievalMode,
            aiRoleMode = normalizedAiRoleMode,
            aiRoleName = normalizedAiRoleName,
            userRoleName = normalizedUserRoleName,
            updatedAt = now,
        )
        db.scriptDao().docById(scriptId)
    }

    suspend fun discardStagingScript(stagingScriptId: String) {
        if (stagingScriptId.isBlank()) return
        db.withTransaction {
            val doc = db.scriptDao().docById(stagingScriptId) ?: return@withTransaction
            if (doc.status != ScriptDocStatus.STAGING) return@withTransaction
            deleteScriptByIdInTransaction(stagingScriptId)
        }
    }

    suspend fun deleteScript(threadId: String) {
        db.withTransaction {
            clearScriptInTransaction(threadId)
        }
    }

    suspend fun getScript(threadId: String): ScriptDocEntity? =
        db.scriptDao().docByThread(threadId)

    suspend fun getScriptById(scriptId: String): ScriptDocEntity? =
        db.scriptDao().docById(scriptId)

    suspend fun getStagingScripts(threadId: String): List<ScriptDocEntity> =
        db.scriptDao().stagingDocsByThread(threadId)

    suspend fun getSections(scriptId: String): List<ScriptSectionEntity> =
        db.scriptDao().sectionsForScript(scriptId)

    suspend fun getSectionMetas(scriptId: String): List<ScriptSectionMeta> =
        db.scriptDao().sectionMetasByScript(scriptId)

    suspend fun searchSectionMetas(
        scriptId: String,
        keyword: String,
        limit: Int = 200,
    ): List<ScriptSectionMeta> {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return getSectionMetas(scriptId).take(limit)
        return db.scriptDao().searchSectionMetas(scriptId, escapeLikeKeyword(trimmed), limit)
    }

    /**
     * 标题 LIKE 与正文 FTS4 联合检索（供目录管理与导入预览搜幕用）：
     * - 空串/纯空白直接返回空列表；
     * - 遵守 [maxOrderExclusive] 防剧透截断（标题与正文两侧均受限）；
     * - 结果按 [ScriptSectionMatchSource.BOTH]（orderIndex ASC）-> [ScriptSectionMatchSource.TITLE]（orderIndex ASC）
     *   -> [ScriptSectionMatchSource.CONTENT]（FTS4 BM25 相关性降序）合并去重并截断至 [limit]。
     */
    suspend fun searchSectionsByTitleAndContent(
        scriptId: String,
        query: String,
        maxOrderExclusive: Int? = null,
        limit: Int = 100,
    ): List<ScriptSectionSearchMatch> {
        if (scriptId.isBlank()) return emptyList()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        if (maxOrderExclusive != null && maxOrderExclusive <= 0) return emptyList()
        val safeLimit = limit.coerceIn(1, 200)

        val titleHits = db.scriptDao()
            .searchSectionMetas(scriptId, escapeLikeKeyword(trimmed), safeLimit)
            .filter { maxOrderExclusive == null || it.orderIndex < maxOrderExclusive }

        val ftsHits = searchStore.search(
            scriptId = scriptId,
            queryText = trimmed,
            maxOrderExclusive = maxOrderExclusive,
            excludeOutline = false,
            limit = safeLimit,
        )
        val contentMetasById = if (ftsHits.isEmpty()) {
            emptyMap()
        } else {
            ftsHits.map { it.sectionId }
                .distinct()
                .chunked(SQLITE_BATCH_SIZE)
                .flatMap { batch -> db.scriptDao().sectionMetasByIds(scriptId, batch) }
                .associateBy { it.id }
        }

        val titleById = titleHits.associateBy { it.id }
        val validFtsIds = ftsHits.mapNotNull { hit ->
            hit.sectionId.takeIf { contentMetasById.containsKey(it) }
        }.toSet()

        val both = ArrayList<ScriptSectionSearchMatch>()
        val titleOnly = ArrayList<ScriptSectionSearchMatch>()
        for (meta in titleHits) {
            if (meta.id in validFtsIds) {
                both.add(ScriptSectionSearchMatch(meta = meta, matchSource = ScriptSectionMatchSource.BOTH))
            } else {
                titleOnly.add(ScriptSectionSearchMatch(meta = meta, matchSource = ScriptSectionMatchSource.TITLE))
            }
        }

        val contentOnly = ArrayList<ScriptSectionSearchMatch>()
        val seenContentOnly = HashSet<String>()
        for (hit in ftsHits) {
            val id = hit.sectionId
            if (id in titleById || !seenContentOnly.add(id)) continue
            val meta = contentMetasById[id] ?: continue
            contentOnly.add(ScriptSectionSearchMatch(meta = meta, matchSource = ScriptSectionMatchSource.CONTENT))
        }

        return buildList(minOf(safeLimit, both.size + titleOnly.size + contentOnly.size)) {
            addAll(both)
            addAll(titleOnly)
            addAll(contentOnly)
        }.take(safeLimit)
    }

    private fun escapeLikeKeyword(keyword: String): String = keyword
        .replace("\\", "\\\\")
        .replace("%", "\\%")
        .replace("_", "\\_")

    suspend fun getSectionCount(scriptId: String): Int =
        db.scriptDao().sectionCount(scriptId)

    suspend fun getSectionByOrder(scriptId: String, orderIndex: Int): ScriptSectionEntity? =
        db.scriptDao().sectionByOrder(scriptId, orderIndex)

    suspend fun getSectionById(sectionId: String): ScriptSectionEntity? =
        db.scriptDao().sectionById(sectionId)

    suspend fun readSectionContent(sectionId: String): String? {
        val section = db.scriptDao().sectionById(sectionId) ?: return null
        return ScriptSectionContentCodec.decode(section.content, section.contentBlob)
    }

    suspend fun getOutlineSections(scriptId: String): List<ScriptSectionEntity> =
        db.scriptDao().outlineSections(scriptId)

    suspend fun getOutlineSectionIds(scriptId: String): List<String> =
        db.scriptDao().outlineSectionIds(scriptId)

    suspend fun getSectionsByIds(ids: List<String>): List<ScriptSectionEntity> {
        if (ids.isEmpty()) return emptyList()
        return ids.distinct().chunked(SQLITE_BATCH_SIZE)
            .flatMap { batch -> db.scriptDao().sectionsByIds(batch) }
    }

    suspend fun updateSectionContent(
        sectionId: String,
        newTitle: String? = null,
        newContent: String,
        now: Long = System.currentTimeMillis(),
    ): Boolean = db.withTransaction {
        val section = db.scriptDao().sectionById(sectionId) ?: return@withTransaction false
        val doc = db.scriptDao().docById(section.scriptId) ?: return@withTransaction false
        val resolvedTitle = newTitle?.trim()?.takeIf { it.isNotEmpty() } ?: section.title
        val compressed = ScriptSectionContentCodec.compress(newContent)
        val updated = db.scriptDao().updateSectionContent(
            sectionId = sectionId,
            title = resolvedTitle,
            content = "",
            contentBlob = compressed,
            charCount = newContent.length,
        )
        if (updated <= 0) return@withTransaction false
        db.scriptDao().touchUpdatedAt(doc.id, now)
        searchStore.deleteBySection(sectionId)
        searchStore.indexSection(
            sectionId = sectionId,
            scriptId = doc.id,
            threadId = doc.threadId,
            orderIndex = section.orderIndex,
            isOutline = section.isOutline,
            title = resolvedTitle,
            content = newContent,
        )
        true
    }

    suspend fun setSectionOutline(
        sectionId: String,
        isOutline: Boolean,
        now: Long = System.currentTimeMillis(),
    ): Boolean = db.withTransaction {
        val section = db.scriptDao().sectionById(sectionId) ?: return@withTransaction false
        val updated = db.scriptDao().setSectionOutline(sectionId, isOutline)
        if (updated > 0) {
            db.scriptDao().touchUpdatedAt(section.scriptId, now)
            val decoded = ScriptSectionContentCodec.decode(section.content, section.contentBlob)
            searchStore.indexSection(
                sectionId = section.id,
                scriptId = section.scriptId,
                threadId = section.threadId,
                orderIndex = section.orderIndex,
                isOutline = isOutline,
                title = section.title,
                content = decoded,
            )
            true
        } else {
            false
        }
    }

    suspend fun updateExtraOutline(
        scriptId: String,
        extraOutline: String?,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val normalized = extraOutline?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { truncateSafe(it, ScriptSplitter.OUTLINE_HARD_LIMIT_CHARS) }
        return db.scriptDao().updateExtraOutline(scriptId, normalized, now) > 0
    }

    suspend fun setAutoAdvance(
        scriptId: String,
        enabled: Boolean,
        now: Long = System.currentTimeMillis(),
    ): Boolean = db.scriptDao().setAutoAdvance(scriptId, enabled, now) > 0

    suspend fun jumpToSection(
        scriptId: String,
        targetIndex: Int,
        now: Long = System.currentTimeMillis(),
    ): ScriptDocEntity? = db.withTransaction {
        val doc = db.scriptDao().docById(scriptId) ?: return@withTransaction null
        val total = db.scriptDao().sectionCount(scriptId)
        if (targetIndex !in 0 until total) return@withTransaction null
        db.scriptDao().updateProgress(
            scriptId = scriptId,
            currentSectionIndex = targetIndex,
            turnsSinceAdvance = 0,
            lastAdvanceAssistantMessageId = null,
            previousSectionIndex = null,
            updatedAt = now,
        )
        doc.copy(
            currentSectionIndex = targetIndex,
            turnsSinceAdvance = 0,
            lastAdvanceAssistantMessageId = null,
            previousSectionIndex = null,
            updatedAt = now,
        )
    }

    suspend fun recordTurnResult(
        scriptId: String,
        expectedSectionIndex: Int,
        assistantMessageId: String,
        sceneAdvanceTriggered: Boolean,
        isRegenerate: Boolean,
        now: Long = System.currentTimeMillis(),
    ): TurnAdvanceOutcome = db.withTransaction {
        val doc = db.scriptDao().docById(scriptId) ?: return@withTransaction TurnAdvanceOutcome.Skipped
        if (doc.currentSectionIndex != expectedSectionIndex) {
            return@withTransaction TurnAdvanceOutcome.Skipped
        }
        val totalSections = db.scriptDao().sectionCount(scriptId)
        val canAdvance = sceneAdvanceTriggered &&
            doc.retrievalMode != ScriptRetrievalMode.LIBRARY &&
            doc.autoAdvance &&
            doc.turnsSinceAdvance >= RHYTHM_PROTECTION_TURNS &&
            expectedSectionIndex + 1 < totalSections

        if (canAdvance) {
            val nextIndex = expectedSectionIndex + 1
            val nextSection = db.scriptDao().sectionByOrder(scriptId, nextIndex)
                ?: return@withTransaction TurnAdvanceOutcome.Skipped
            db.scriptDao().updateProgress(
                scriptId = scriptId,
                currentSectionIndex = nextIndex,
                turnsSinceAdvance = 0,
                lastAdvanceAssistantMessageId = assistantMessageId,
                previousSectionIndex = expectedSectionIndex,
                updatedAt = now,
            )
            val updated = doc.copy(
                currentSectionIndex = nextIndex,
                turnsSinceAdvance = 0,
                lastAdvanceAssistantMessageId = assistantMessageId,
                previousSectionIndex = expectedSectionIndex,
                updatedAt = now,
            )
            TurnAdvanceOutcome.Advanced(
                doc = updated,
                newSection = nextSection,
                totalSections = totalSections,
            )
        } else {
            val nextTurns = if (isRegenerate) doc.turnsSinceAdvance else doc.turnsSinceAdvance + 1
            db.scriptDao().updateProgress(
                scriptId = scriptId,
                currentSectionIndex = doc.currentSectionIndex,
                turnsSinceAdvance = nextTurns,
                lastAdvanceAssistantMessageId = null,
                previousSectionIndex = null,
                updatedAt = now,
            )
            TurnAdvanceOutcome.Stayed(
                doc = doc.copy(
                    turnsSinceAdvance = nextTurns,
                    lastAdvanceAssistantMessageId = null,
                    previousSectionIndex = null,
                    updatedAt = now,
                ),
            )
        }
    }

    suspend fun rollbackAdvanceIfMatches(
        scriptId: String,
        assistantMessageId: String,
        now: Long = System.currentTimeMillis(),
    ): Boolean = db.withTransaction {
        val doc = db.scriptDao().docById(scriptId) ?: return@withTransaction false
        val prevIndex = doc.previousSectionIndex ?: return@withTransaction false
        if (doc.lastAdvanceAssistantMessageId != assistantMessageId) {
            return@withTransaction false
        }
        val total = db.scriptDao().sectionCount(scriptId)
        if (prevIndex !in 0 until total) return@withTransaction false
        db.scriptDao().updateProgress(
            scriptId = scriptId,
            currentSectionIndex = prevIndex,
            turnsSinceAdvance = RHYTHM_PROTECTION_TURNS,
            lastAdvanceAssistantMessageId = null,
            previousSectionIndex = null,
            updatedAt = now,
        )
        true
    }

    private suspend fun cleanupOrphanStagingScripts(threadId: String) {
        val orphans = db.scriptDao().stagingDocsByThread(threadId)
        if (orphans.isEmpty()) return
        db.withTransaction {
            orphans.forEach { orphan ->
                deleteScriptByIdInTransaction(orphan.id)
            }
        }
    }

    private suspend fun flushBatchInTransaction(
        scriptId: String,
        threadId: String,
        batch: List<StreamedScriptSection>,
        now: Long,
    ) {
        if (batch.isEmpty()) return
        val entities = ArrayList<ScriptSectionEntity>(batch.size)
        val searchItems = ArrayList<ScriptSearchIndexItem>(batch.size)
        for (sec in batch) {
            currentCoroutineContext().ensureActive()
            val secId = Ids.new()
            val secTitle = sec.title.trim().ifEmpty { "第 ${sec.orderIndex + 1} 幕" }
            entities.add(
                ScriptSectionEntity(
                    id = secId,
                    scriptId = scriptId,
                    threadId = threadId,
                    orderIndex = sec.orderIndex,
                    title = secTitle,
                    content = "",
                    charCount = sec.charCount,
                    isOutline = sec.isOutline,
                    createdAt = now,
                    contentBlob = ScriptSectionContentCodec.compress(sec.content),
                ),
            )
            searchItems.add(
                ScriptSearchIndexItem(
                    sectionId = secId,
                    scriptId = scriptId,
                    threadId = threadId,
                    orderIndex = sec.orderIndex,
                    isOutline = sec.isOutline,
                    title = secTitle,
                    content = sec.content,
                ),
            )
        }
        db.withTransaction {
            entities.chunked(SQLITE_BATCH_SIZE).forEach { chunk ->
                db.scriptDao().insertSections(chunk)
            }
            searchItems.chunked(FTS_BATCH_SIZE).forEach { chunk ->
                searchStore.indexSections(chunk)
            }
        }
    }

    private suspend fun deleteScriptByIdInTransaction(scriptId: String) {
        searchStore.deleteByScript(scriptId)
        db.scriptDao().deleteSectionsForScript(scriptId)
        db.scriptDao().deleteDocById(scriptId)
    }

    private suspend fun clearScriptInTransaction(threadId: String) {
        searchStore.deleteByThread(threadId)
        db.chunkDao().deleteScriptTermsForThread(threadId)
        db.chunkDao().deleteScriptChunksForThread(threadId)
        db.scriptDao().deleteSectionsForThread(threadId)
        db.scriptDao().deleteDocForThread(threadId)
    }

    private fun normalizeRetrievalMode(raw: String): String =
        if (raw == ScriptRetrievalMode.LIBRARY) ScriptRetrievalMode.LIBRARY else ScriptRetrievalMode.SCENE

    private fun normalizeAiRoleMode(raw: String): String = when (raw) {
        ScriptAiRoleMode.PLAY_CHARACTER -> ScriptAiRoleMode.PLAY_CHARACTER
        ScriptAiRoleMode.DIRECTOR -> ScriptAiRoleMode.DIRECTOR
        else -> ScriptAiRoleMode.KEEP_SELF
    }

    private fun truncateSafe(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        var end = maxChars
        if (text[end - 1].isHighSurrogate()) end--
        return text.substring(0, end)
    }

    companion object {
        private const val TAG = "ScriptRepository"
        const val RHYTHM_PROTECTION_TURNS: Int = 2
        const val SQLITE_BATCH_SIZE: Int = 500
        const val FTS_BATCH_SIZE: Int = 50
        const val IMPORT_BATCH_MAX_SECTIONS: Int = 30
        const val IMPORT_BATCH_MAX_CHARS: Int = 512 * 1024
    }
}
