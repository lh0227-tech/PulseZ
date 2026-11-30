package cc.pulsez.app.script

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cc.pulsez.app.data.db.PulsezDatabase
import cc.pulsez.app.data.repo.CharacterRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class Fts4ScriptSearchStoreTest {

    private lateinit var db: PulsezDatabase
    private lateinit var store: Fts4ScriptSearchStore
    private lateinit var threadId: String

    @Before
    fun setUp() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, PulsezDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val raw = db.openHelper.writableDatabase
        PulsezDatabase.installRoleDeletionGuards(raw)
        PulsezDatabase.installScriptFts(raw)
        PulsezDatabase.installScriptDeletionGuards(raw)
        store = Fts4ScriptSearchStore(db)
        val (_, thread) = CharacterRepository(db).createWithThread("阿淮", "温和")
        threadId = thread.id
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun okapiBm25DownweightsCommonFillerAndRanksRareProperNounHigher() {
        // 10 docs, 6 cols (col 5 = tokens), 2 query phrases: phrase 0 ("灌水", df=10), phrase 1 ("黑曜石", df=1)
        val scorer = OkapiBm25Scorer()
        val fillerOnlyBlob = buildMatchInfoBlob(
            phraseCount = 2,
            colCount = 6,
            targetCol = 5,
            totalDocs = 10,
            avgdl = 50,
            dl = 50,
            phraseStats = listOf(
                Triple(3, 30, 10), // df=10 out of N=10 -> very small positive IDF
                Triple(0, 1, 1),   // not present in this doc
            ),
        )
        val rareHitBlob = buildMatchInfoBlob(
            phraseCount = 2,
            colCount = 6,
            targetCol = 5,
            totalDocs = 10,
            avgdl = 50,
            dl = 50,
            phraseStats = listOf(
                Triple(1, 30, 10),
                Triple(2, 2, 1), // df=1 -> high IDF
            ),
        )
        val fillerScore = scorer.score(fillerOnlyBlob)
        val rareScore = scorer.score(rareHitBlob)
        assertTrue("平滑 IDF 对命中行保持正分", fillerScore > 0.0)
        assertTrue("低频专名得分必须远高于高频灌水词", rareScore > fillerScore * 10.0)
    }

    @Test
    fun fts4Bm25DownweightsFillerRanksRareProperNounTopAndRecallsSmallScriptTerms() = runBlocking {
        val scriptId = "script-bm25"
        // 6 幕均含高频灌水词“系统提示日常记录”，仅第 2 幕含低频专名“黑曜石罗盘”
        val items = (0..5).map { idx ->
            val filler = "系统提示日常记录。".repeat(8)
            val body = when (idx) {
                2 -> "$filler\n密室木匣里静静躺着一枚黑曜石罗盘，指针正对北方。"
                3 -> "$filler\n今天天气不错，大家只是在喝茶聊天。日常记录很多。"
                else -> "$filler\n普通剧情推进中，没有任何特殊线索。"
            }
            ScriptSearchIndexItem(
                sectionId = "sec-$idx",
                scriptId = scriptId,
                threadId = threadId,
                orderIndex = idx,
                isOutline = false,
                title = "第 ${idx + 1} 幕",
                content = body,
            )
        }
        store.indexSections(items)
        assertTrue(store.hasIndexForScript(scriptId))

        // 同时含灌水词与低频专名 → 仅含低频专名的第 2 幕排第 1 且分数远高于纯灌水幕
        val mixedHits = store.search(
            scriptId = scriptId,
            queryText = "日常记录里提到的黑曜石罗盘在哪？",
            maxOrderExclusive = null,
            excludeOutline = true,
            limit = 6,
        )
        assertTrue(mixedHits.size >= 2)
        assertEquals("sec-2", mixedHits.first().sectionId)
        assertEquals(2, mixedHits.first().orderIndex)
        assertTrue(
            "专名命中幕分数(${mixedHits.first().score})应显著高于纯灌水幕(${mixedHits[1].score})",
            mixedHits.first().score > mixedHits[1].score * 3.0,
        )

        // (b) 3 幕小剧本中，出现于 >= 2 幕（df >= N/2）的常见角色名/道具仍能正常召回且 score > 0
        store.clearAll()
        val smallScriptId = "script-small"
        store.indexSections(
            listOf(
                ScriptSearchIndexItem("sm-0", smallScriptId, threadId, 0, true, "总纲", "阿淮与林晚是多年旧识。"),
                ScriptSearchIndexItem("sm-1", smallScriptId, threadId, 1, false, "第一幕", "阿淮在茶馆里等林晚。"),
                ScriptSearchIndexItem("sm-2", smallScriptId, threadId, 2, false, "第二幕", "林晚独自前往码头。"),
            ),
        )
        val smallHits = store.search(
            scriptId = smallScriptId,
            queryText = "林晚",
            maxOrderExclusive = null,
            excludeOutline = true,
            limit = 5,
        )
        assertEquals(setOf("sm-1", "sm-2"), smallHits.map { it.sectionId }.toSet())
        assertTrue(smallHits.all { it.score > 0.0 })
    }

    @Test
    fun numericOrderIndexFilterPreventsLexicographicBugAndExcludesOutline() = runBlocking {
        val scriptId = "script-order"
        // 若不强转 CAST(orderIndex AS INTEGER) < 10，字符串比较会把 "2" 当成 > "10"！
        val items = (0..12).map { idx ->
            ScriptSearchIndexItem(
                sectionId = "sec-$idx",
                scriptId = scriptId,
                threadId = threadId,
                orderIndex = idx,
                isOutline = (idx == 0),
                title = "第 $idx 幕",
                content = when (idx) {
                    0 -> "总纲设定：青铜钥匙贯穿全剧。"
                    2 -> "第2幕：在老宅抽屉找到青铜钥匙。"
                    10 -> "第10幕：青铜钥匙打开了阁楼暗门。"
                    12 -> "第12幕：青铜钥匙最终沉入湖底。"
                    else -> "普通桥段第 $idx 幕，没有相关道具。"
                },
            )
        }
        store.indexSections(items)

        // 当前演到第 10 幕（maxOrderExclusive = 10），排除总纲（idx=0）
        // 应命中 idx=2，且绝不能漏掉 idx=2（防 '2' > '10'），也绝不能剧透 idx=10 / idx=12！
        val hitsAt10 = store.search(
            scriptId = scriptId,
            queryText = "青铜钥匙在哪里",
            maxOrderExclusive = 10,
            excludeOutline = true,
            limit = 5,
        )
        assertEquals(listOf("sec-2"), hitsAt10.map { it.sectionId })

        // 当前演到第 11 幕（maxOrderExclusive = 11）→ 命中 idx=2 与 idx=10，不剧透 idx=12
        val hitsAt11 = store.search(
            scriptId = scriptId,
            queryText = "青铜钥匙",
            maxOrderExclusive = 11,
            excludeOutline = true,
            limit = 5,
        )
        assertEquals(setOf("sec-2", "sec-10"), hitsAt11.map { it.sectionId }.toSet())

        // 资料库模式（maxOrderExclusive = null, excludeOutline = true）→ 命中全部非总纲含 idx=12
        val libraryHits = store.search(
            scriptId = scriptId,
            queryText = "青铜钥匙",
            maxOrderExclusive = null,
            excludeOutline = true,
            limit = 5,
        )
        assertEquals(setOf("sec-2", "sec-10", "sec-12"), libraryHits.map { it.sectionId }.toSet())
    }

    @Test
    fun specialSymbolsQuotesAndFtsOperatorsDoNotCrashAndEmptyQuerySkipsDb() = runBlocking {
        val scriptId = "script-safe"
        store.indexSections(
            listOf(
                ScriptSearchIndexItem("s0", scriptId, threadId, 0, false, "序", "普通背景铺垫与日常对话。"),
                ScriptSearchIndexItem("s1", scriptId, threadId, 1, false, "一", "普通日常对话与街道描写。"),
                ScriptSearchIndexItem("s2", scriptId, threadId, 2, false, "二", "alpha42 密码锁与 \"OR\" 暗号藏在暗室。"),
            ),
        )

        // 引号、星号、括号、布尔关键字均不能触发 FTS4 语法报错
        val hits = store.search(
            scriptId = scriptId,
            queryText = """"alpha42" OR NOT NEAR/3 (密码锁*) : ^ - +""",
            maxOrderExclusive = null,
            excludeOutline = true,
            limit = 3,
        )
        assertEquals(listOf("s2"), hits.map { it.sectionId })

        // 纯符号 / 空查询直接返回空列表不查库
        assertTrue(store.search(scriptId, "   \"\" *** () --- ", null, true, 3).isEmpty())
        assertTrue(store.search(scriptId, "", null, true, 3).isEmpty())
    }

    @Test
    fun deduplicateBoilerplateLinesTrimsRepeatedLinesWithoutLosingDistinctContent() {
        val raw = """
            【系统提示：按回车继续】
            林晚推开了铁门。
            【系统提示：按回车继续】
            【系统提示：按回车继续】
            走廊尽头挂着一幅油画。
        """.trimIndent()
        val deduped = ScriptSearchTokenizer.deduplicateBoilerplateLines(raw)
        assertEquals(
            "【系统提示：按回车继续】\n林晚推开了铁门。\n走廊尽头挂着一幅油画。",
            deduped,
        )
    }

    @Test
    fun deleteByScriptDeleteByThreadAndClearAllLeaveZeroResidue() = runBlocking {
        val (_, thread2) = CharacterRepository(db).createWithThread("林晚", "冷静")
        store.indexSections(
            listOf(
                ScriptSearchIndexItem("a1", "script-a", threadId, 0, false, "一", "星辰罗盘线索。"),
                ScriptSearchIndexItem("a2", "script-a", threadId, 1, false, "二", "普通铺垫一。"),
                ScriptSearchIndexItem("a3", "script-a", threadId, 2, false, "三", "普通铺垫二。"),
                ScriptSearchIndexItem("b1", "script-b", thread2.id, 0, false, "一", "月亮沙漏线索。"),
            ),
        )
        assertTrue(store.hasIndexForScript("script-a"))
        assertTrue(store.hasIndexForScript("script-b"))

        store.deleteByScript("script-a")
        assertFalse(store.hasIndexForScript("script-a"))
        assertTrue(store.search("script-a", "星辰罗盘", null, true, 5).isEmpty())
        assertTrue(store.hasIndexForScript("script-b"))

        store.deleteByThread(thread2.id)
        assertFalse(store.hasIndexForScript("script-b"))

        store.indexSection("c1", "script-c", threadId, 0, false, "序", "琥珀怀表")
        assertTrue(store.hasIndexForScript("script-c"))
        store.clearAll()
        assertFalse(store.hasIndexForScript("script-c"))
        assertEquals(0, countFtsRows())
    }

    private fun countFtsRows(): Int =
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM `script_fts`").use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }

    private fun buildMatchInfoBlob(
        phraseCount: Int,
        colCount: Int,
        targetCol: Int,
        totalDocs: Int,
        avgdl: Int,
        dl: Int,
        phraseStats: List<Triple<Int, Int, Int>>,
    ): ByteArray {
        val totalInts = 3 + 3 * phraseCount * colCount + 2 * colCount
        val ints = IntArray(totalInts)
        ints[0] = phraseCount
        ints[1] = colCount
        val xOffset = 2
        for (p in 0 until phraseCount) {
            val (tf, totalHits, df) = phraseStats[p]
            val base = xOffset + 3 * (p * colCount + targetCol)
            ints[base] = tf
            ints[base + 1] = totalHits
            ints[base + 2] = df
        }
        val nOffset = xOffset + 3 * phraseCount * colCount
        val aOffset = nOffset + 1
        val lOffset = aOffset + colCount
        ints[nOffset] = totalDocs
        ints[aOffset + targetCol] = avgdl
        ints[lOffset + targetCol] = dl

        val bb = ByteBuffer.allocate(totalInts * Int.SIZE_BYTES).order(ByteOrder.nativeOrder())
        ints.forEach { bb.putInt(it) }
        return bb.array()
    }
}
