package cc.pulsez.app.script

import cc.pulsez.app.data.db.ScriptDocEntity
import cc.pulsez.app.data.db.ScriptSectionEntity
import cc.pulsez.app.mem.TokenEstimator

/**
 * 纯本地剧本分段与 FTS 索引项构造器（0 网络、毫秒级）。
 *
 * - 将 `ScriptSectionEntity` 转为引擎无关的 [ScriptSearchIndexItem] 供 [ScriptSearchStore] 索引；
 * - 提供 [chunkSectionContent] 用于从长幕正文中按 `<= 300` token 提取自然段/句级召回片段。
 */
object ScriptIndexer {

    const val MAX_BLOCK_TOKENS: Int = 300

    private val SENTENCE_ENDS = charArrayOf('。', '！', '？', '…', '.', '!', '?')
    private val CLOSING_QUOTES = charArrayOf('”', '』', '」', '"', '\'')

    fun buildSearchItems(
        doc: ScriptDocEntity,
        sections: List<ScriptSectionEntity>,
    ): List<ScriptSearchIndexItem> {
        if (sections.isEmpty()) return emptyList()
        return sections.map { section ->
            ScriptSearchIndexItem(
                sectionId = section.id,
                scriptId = doc.id,
                threadId = doc.threadId,
                orderIndex = section.orderIndex,
                isOutline = section.isOutline,
                title = section.title,
                content = ScriptSectionContentCodec.decode(section.content, section.contentBlob),
            )
        }
    }

    internal fun chunkSectionContent(
        content: String,
        maxTokens: Int = MAX_BLOCK_TOKENS,
    ): List<String> {
        val normalized = content
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .trim()
        if (normalized.isEmpty()) return emptyList()

        val paragraphs = normalized.split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (paragraphs.isEmpty()) return emptyList()

        val blocks = ArrayList<String>()
        val current = StringBuilder()

        fun flushCurrent() {
            if (current.isNotEmpty()) {
                blocks += current.toString()
                current.setLength(0)
            }
        }

        for (para in paragraphs) {
            if (TokenEstimator.estimate(para) > maxTokens) {
                flushCurrent()
                val subUnits = splitOversizedParagraph(para, maxTokens)
                for (unit in subUnits) {
                    if (current.isEmpty()) {
                        current.append(unit)
                    } else {
                        val candidate = "${current}\n$unit"
                        if (TokenEstimator.estimate(candidate) <= maxTokens) {
                            current.append('\n').append(unit)
                        } else {
                            flushCurrent()
                            current.append(unit)
                        }
                    }
                }
            } else if (current.isEmpty()) {
                current.append(para)
            } else {
                val candidate = "${current}\n$para"
                if (TokenEstimator.estimate(candidate) <= maxTokens) {
                    current.append('\n').append(para)
                } else {
                    flushCurrent()
                    current.append(para)
                }
            }
        }
        flushCurrent()
        return blocks
    }

    private fun splitOversizedParagraph(paragraph: String, maxTokens: Int): List<String> {
        val sentences = splitSentences(paragraph)
        val result = ArrayList<String>()
        val current = StringBuilder()

        fun flush() {
            if (current.isNotEmpty()) {
                result += current.toString()
                current.setLength(0)
            }
        }

        for (sentence in sentences) {
            if (TokenEstimator.estimate(sentence) > maxTokens) {
                flush()
                var remaining = sentence.trimStart()
                while (remaining.isNotEmpty()) {
                    val piece = TokenEstimator.truncateToTokens(remaining, maxTokens)
                    if (piece.isEmpty()) break
                    result += piece
                    var consumed = piece.length
                    while (consumed < remaining.length && remaining[consumed].isWhitespace()) {
                        consumed++
                    }
                    remaining = remaining.substring(consumed)
                }
            } else if (current.isEmpty()) {
                current.append(sentence)
            } else {
                val candidate = "${current}$sentence"
                if (TokenEstimator.estimate(candidate) <= maxTokens) {
                    current.append(sentence)
                } else {
                    flush()
                    current.append(sentence)
                }
            }
        }
        flush()
        return result
    }

    private fun splitSentences(text: String): List<String> {
        val out = ArrayList<String>()
        var start = 0
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch in SENTENCE_ENDS) {
                var end = i + 1
                while (end < text.length && text[end] in CLOSING_QUOTES) {
                    end++
                }
                val part = text.substring(start, end).trim()
                if (part.isNotEmpty()) out += part
                start = end
                i = end
                continue
            }
            i++
        }
        if (start < text.length) {
            val tail = text.substring(start).trim()
            if (tail.isNotEmpty()) out += tail
        }
        return out
    }
}
