package cc.pulsez.app.script

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ln

/**
 * 标准 Okapi BM25 评分器（纯 Kotlin，可独立单测）。
 *
 * 解析 SQLite FTS4 `matchinfo(script_fts, 'pcxnal')` 的本机字节序整型数组：
 * - `p`: 查询短语数（1 int）
 * - `c`: 虚表用户列数（1 int）
 * - `x`: 每个 (短语, 列) 的 `[hitsThisRow, hitsAllRows, docsWithHits]`（`3 * p * c` ints）
 * - `n`: 虚表总行数 `N`（1 int）
 * - `a`: 各列平均词数 `avgdl`（`c` ints）
 * - `l`: 当前行各列词数 `dl`（`c` ints）
 *
 * IDF 采用与 Lucene / SQLite FTS5 同款的非负平滑公式 `ln(1 + (N - df + 0.5) / (df + 0.5))`，
 * 在大幅降权高频灌水词的同时，避免小剧本或高频角色名因 `df >= N/2` 被硬归零而漏召回。
 *
 * 依据：https://www.sqlite.org/fts3.html#matchinfo
 */
class OkapiBm25Scorer(
    private val k1: Double = DEFAULT_K1,
    private val b: Double = DEFAULT_B,
) {

    fun parseMatchInfo(blob: ByteArray): IntArray {
        if (blob.isEmpty() || blob.size % Int.SIZE_BYTES != 0) return IntArray(0)
        val buffer = ByteBuffer.wrap(blob).order(ByteOrder.nativeOrder()).asIntBuffer()
        val ints = IntArray(buffer.remaining())
        buffer.get(ints)
        return ints
    }

    fun score(blob: ByteArray, targetColumnIndex: Int = DEFAULT_TOKENS_COLUMN_INDEX): Double =
        score(parseMatchInfo(blob), targetColumnIndex)

    fun score(matchInfo: IntArray, targetColumnIndex: Int = DEFAULT_TOKENS_COLUMN_INDEX): Double {
        if (matchInfo.size < 3) return 0.0
        val phraseCount = matchInfo[0]
        val colCount = matchInfo[1]
        if (phraseCount <= 0 || colCount <= 0) return 0.0

        val xOffset = 2
        val xSize = 3 * phraseCount * colCount
        val expectedSize = xOffset + xSize + 1 + 2 * colCount
        if (matchInfo.size < expectedSize) return 0.0

        val nOffset = xOffset + xSize
        val aOffset = nOffset + 1
        val lOffset = aOffset + colCount

        val totalDocs = matchInfo[nOffset]
        if (totalDocs <= 0) return 0.0

        val col = targetColumnIndex.coerceIn(0, colCount - 1)
        val avgdl = matchInfo[aOffset + col].coerceAtLeast(1).toDouble()
        val dl = matchInfo[lOffset + col].coerceAtLeast(0).toDouble()

        var totalScore = 0.0
        for (phrase in 0 until phraseCount) {
            val base = xOffset + 3 * (phrase * colCount + col)
            val tf = matchInfo[base]
            val df = matchInfo[base + 2]
            if (tf <= 0 || df <= 0) continue

            val idf = idf(totalDocs, df)
            if (idf <= 0.0) continue

            val tfNorm = tfNorm(tf = tf, dl = dl, avgdl = avgdl)
            totalScore += idf * tfNorm
        }
        return totalScore
    }

    internal fun idf(totalDocs: Int, docFreq: Int): Double {
        if (totalDocs <= 0 || docFreq <= 0) return 0.0
        val numerator = (totalDocs - docFreq + 0.5).coerceAtLeast(0.0)
        val denominator = docFreq + 0.5
        return ln(1.0 + numerator / denominator)
    }

    private fun tfNorm(tf: Int, dl: Double, avgdl: Double): Double {
        val denom = tf + k1 * (1.0 - b + b * (dl / avgdl))
        if (denom <= 0.0) return 0.0
        return (tf * (k1 + 1.0)) / denom
    }

    companion object {
        const val DEFAULT_K1: Double = 1.2
        const val DEFAULT_B: Double = 0.75
        const val DEFAULT_TOKENS_COLUMN_INDEX: Int = 5
    }
}
