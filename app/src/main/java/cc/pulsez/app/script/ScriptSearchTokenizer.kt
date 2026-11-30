package cc.pulsez.app.script

/**
 * 引擎无关的剧本全文检索分词与查询构建器（纯 Kotlin，可被 FTS4 与未来 FTS5 复用）。
 *
 * - 索引前先对幕内重复套话行做轻度去重（仅作用送入索引的副本，不改动原文）；
 * - 中文连续字生成空格分隔 2-gram（单字片段保留 1-gram），ASCII 字母数字保留小写整词；
 * - 过滤标点与空白，并从查询中剥离引号与 FTS 控制符，以 `"term1" OR "term2"` 安全拼接。
 */
object ScriptSearchTokenizer {

    const val DEFAULT_MAX_QUERY_TERMS: Int = 32

    /**
     * 对单幕正文做轻度套话行去重：相同非空行（trim 后）仅保留首次出现，
     * 防止大量重复系统提示/舞台套话刷高 TF。绝不修改原文持久化数据。
     */
    fun deduplicateBoilerplateLines(text: String): String {
        if (text.isBlank()) return ""
        val seen = HashSet<String>()
        val out = StringBuilder(minOf(text.length, 4096))
        var start = 0
        val len = text.length
        while (start <= len) {
            val end = text.indexOf('\n', start).let { if (it < 0) len else it }
            val line = text.substring(start, end).trim()
            if (line.isNotEmpty() && seen.add(line)) {
                if (out.isNotEmpty()) out.append('\n')
                out.append(line)
            }
            if (end == len) break
            start = end + 1
        }
        return out.toString()
    }

    /**
     * 将标题与正文转为供 FTS4/FTS5 `tokens` 列索引的空格分隔词项串。
     * 保留正文中不同行的正常词频，以便 BM25 TF 与文档长度归一化生效。
     */
    fun tokenizeForIndex(title: String, content: String): String {
        val dedupedContent = deduplicateBoilerplateLines(content)
        val combined = buildString {
            val cleanTitle = title.trim()
            if (cleanTitle.isNotEmpty()) append(cleanTitle)
            if (dedupedContent.isNotEmpty()) {
                if (isNotEmpty()) append('\n')
                append(dedupedContent)
            }
        }
        if (combined.isEmpty()) return ""
        val tokens = ArrayList<String>()
        emitTokens(combined) { token -> tokens.add(token) }
        return tokens.joinToString(" ")
    }

    /**
     * 从查询文本提取去重后的检索词项并按上限截断，防超长查询拖慢 FTS4。
     */
    fun extractQueryTerms(
        queryText: String,
        maxTerms: Int = DEFAULT_MAX_QUERY_TERMS,
    ): List<String> {
        if (queryText.isBlank() || maxTerms <= 0) return emptyList()
        val seen = LinkedHashSet<String>()
        emitTokens(queryText) { token ->
            if (seen.size < maxTerms) {
                seen.add(token)
            }
        }
        return seen.toList()
    }

    /**
     * 构造 FTS4 `MATCH` 安全表达式：`"term1" OR "term2"`。
     * 空词集返回空串，调用方应直接跳过查库并返回空列表。
     */
    fun buildFtsMatchQuery(
        queryText: String,
        maxTerms: Int = DEFAULT_MAX_QUERY_TERMS,
    ): String = formatFtsMatchQuery(extractQueryTerms(queryText, maxTerms))

    fun formatFtsMatchQuery(terms: List<String>): String {
        if (terms.isEmpty()) return ""
        val builder = StringBuilder()
        for (raw in terms) {
            val sanitized = sanitizeTerm(raw)
            if (sanitized.isEmpty()) continue
            if (builder.isNotEmpty()) builder.append(" OR ")
            builder.append('"').append(sanitized).append('"')
        }
        return builder.toString()
    }

    private fun sanitizeTerm(term: String): String {
        if (term.isEmpty()) return ""
        val sb = StringBuilder(term.length)
        var i = 0
        while (i < term.length) {
            val cp = term.codePointAt(i)
            if (isCjkWordCodePoint(cp) || isAsciiLetterOrDigit(cp) || isOtherLetterOrDigit(cp)) {
                sb.appendCodePoint(cp)
            }
            i += Character.charCount(cp)
        }
        return sb.toString()
    }

    private inline fun emitTokens(text: String, crossinline onToken: (String) -> Unit) {
        var index = 0
        val length = text.length
        while (index < length) {
            val cp = text.codePointAt(index)
            when {
                isCjkWordCodePoint(cp) -> {
                    val start = index
                    while (index < length) {
                        val cur = text.codePointAt(index)
                        if (!isCjkWordCodePoint(cur)) break
                        index += Character.charCount(cur)
                    }
                    emitCjkRun(text.substring(start, index), onToken)
                }

                isAsciiLetterOrDigit(cp) -> {
                    val start = index
                    while (index < length) {
                        val cur = text.codePointAt(index)
                        if (!isAsciiLetterOrDigit(cur)) break
                        index += Character.charCount(cur)
                    }
                    val word = text.substring(start, index).lowercase()
                    if (word.isNotEmpty()) onToken(word)
                }

                isOtherLetterOrDigit(cp) -> {
                    val start = index
                    while (index < length) {
                        val cur = text.codePointAt(index)
                        if (!isOtherLetterOrDigit(cur)) break
                        index += Character.charCount(cur)
                    }
                    val word = text.substring(start, index).lowercase()
                    if (word.isNotEmpty()) onToken(word)
                }

                else -> index += Character.charCount(cp)
            }
        }
    }

    private inline fun emitCjkRun(run: String, onToken: (String) -> Unit) {
        if (run.isEmpty()) return
        val codePoints = ArrayList<Int>(run.length)
        var i = 0
        while (i < run.length) {
            val cp = run.codePointAt(i)
            codePoints.add(cp)
            i += Character.charCount(cp)
        }
        if (codePoints.size == 1) {
            onToken(String(Character.toChars(codePoints[0])))
            return
        }
        for (pos in 0 until codePoints.size - 1) {
            val gram = StringBuilder(4)
                .appendCodePoint(codePoints[pos])
                .appendCodePoint(codePoints[pos + 1])
                .toString()
            onToken(gram)
        }
    }

    private fun isAsciiLetterOrDigit(codePoint: Int): Boolean = when (codePoint) {
        in 0x30..0x39 -> true
        in 0x41..0x5A -> true
        in 0x61..0x7A -> true
        else -> false
    }

    private fun isOtherLetterOrDigit(codePoint: Int): Boolean =
        !isCjkWordCodePoint(codePoint) &&
            !isAsciiLetterOrDigit(codePoint) &&
            Character.isLetterOrDigit(codePoint)

    private fun isCjkWordCodePoint(codePoint: Int): Boolean = when (codePoint) {
        in 0x3400..0x4DBF -> true
        in 0x4E00..0x9FFF -> true
        in 0xF900..0xFAFF -> true
        in 0x20000..0x2FA1F -> true
        else -> false
    }
}
