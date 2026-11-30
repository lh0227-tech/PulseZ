package cc.pulsez.app.script

data class ScriptSearchIndexItem(
    val sectionId: String,
    val scriptId: String,
    val threadId: String,
    val orderIndex: Int,
    val isOutline: Boolean,
    val title: String,
    val content: String,
)

data class ScriptSearchHit(
    val sectionId: String,
    val orderIndex: Int,
    val score: Double,
)

/**
 * 剧本专属全文检索引擎抽象层（v0.8.0 默认实现为原生 FTS4，未来可平滑切换 FTS5）。
 */
interface ScriptSearchStore {
    suspend fun indexSection(
        sectionId: String,
        scriptId: String,
        threadId: String,
        orderIndex: Int,
        isOutline: Boolean,
        title: String,
        content: String,
    )

    suspend fun indexSections(items: List<ScriptSearchIndexItem>)

    suspend fun search(
        scriptId: String,
        queryText: String,
        maxOrderExclusive: Int? = null,
        excludeOutline: Boolean = true,
        limit: Int = 2,
    ): List<ScriptSearchHit>

    suspend fun deleteBySection(sectionId: String)

    suspend fun deleteByScript(scriptId: String)

    suspend fun deleteByThread(threadId: String)

    suspend fun clearAll()

    suspend fun hasIndexForScript(scriptId: String): Boolean
}
