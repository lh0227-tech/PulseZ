package cc.pulsez.app.script

data class ScriptSplitSection(
    val orderIndex: Int,
    val title: String,
    val content: String,
    val charCount: Int,
    val isOutline: Boolean,
)

data class ScriptSplitResult(
    val title: String,
    val sections: List<ScriptSplitSection>,
    val totalChars: Int,
    val outlineChars: Int,
)

data class StreamedScriptSection(
    val orderIndex: Int,
    val title: String,
    val content: String,
    val charCount: Int,
    val isOutline: Boolean,
)

data class StreamingScriptSplitSummary(
    val title: String,
    val sectionCount: Int,
    val totalChars: Long,
    val outlineChars: Int,
    val outlineCount: Int,
)

/**
 * 纯本地三级剧本软切与总纲识别器（0 网络、毫秒级、离线可用）。
 *
 * - 一级：识别原稿章节（第X章/幕/节/回/部/篇/卷、卷X、序章/楔子/尾声/番外等、Markdown `#~###`、独立分隔线）；
 *   单章超过 [CHAPTER_SPLIT_MAX_CHARS]（10,000）字时按二级规则二次拆为子幕。
 * - 二级：无章节长文按目标 `6,000 ~ 10,000` 字软切（硬上限 10,000），按「空行 `\n\n` → 换行 `\n` → 句末标点」找断点，绝不拦腰断句。
 * - 三级：[extractOverlapTail] 动态提取上一幕末尾 2~3 自然段（约 300~500 字）用于无缝衔接。
 * - 流式模式：[StreamingScriptSplitter] 逐行喂入，内存仅驻留当前正在累积的 1 幕（≤ ~20 KB）。
 */
object ScriptSplitter {

    const val SOFT_SPLIT_MIN_CHARS: Int = 6_000
    const val SOFT_SPLIT_MAX_CHARS: Int = 10_000
    const val CHAPTER_SPLIT_MAX_CHARS: Int = 10_000
    const val AUTO_OUTLINE_SCAN_LIMIT: Int = 5

    const val OUTLINE_WARN_CHARS: Int = 50_000
    const val OUTLINE_HARD_LIMIT_CHARS: Int = 100_000

    private const val MAX_HEADING_LINE_LENGTH: Int = 60
    internal const val DEFAULT_SCRIPT_TITLE: String = "未命名剧本"
    internal const val PREAMBLE_TITLE: String = "开篇"

    private val CHAPTER_UNIT_REGEX = Regex(
        """^[\s\u3000]*第[\s\u3000]*[零一二三四五六七八九十百千万0-9]+[\s\u3000]*[章幕节回部篇卷](?:$|[\s\u3000:：、.．\-—~～【\[（(].*)""",
    )
    private val VOLUME_PREFIX_REGEX = Regex(
        """^[\s\u3000]*卷[\s\u3000]*[零一二三四五六七八九十百千万0-9]+(?:$|[\s\u3000:：、.．\-—·【\[（(].*)""",
    )
    private val SPECIAL_SECTION_REGEX = Regex(
        """^[\s\u3000]*(?:序章|序幕|楔子|引子|前言|尾声|终章|番外|后记)(?:$|[\s\u3000:：、.．\-—0-9零一二三四五六七八九十百千万·【\[（(].*)""",
    )
    private val MARKDOWN_HEADING_REGEX = Regex("""^[\s\u3000]*#{1,3}[\s\u3000]+(.+?)[\s\u3000]*$""")
    private val DIVIDER_LINE_REGEX = Regex("""^[\s\u3000]*[-*=]{3,}[\s\u3000]*$""")

    private val SENTENCE_END_CHARS = charArrayOf('。', '！', '？', '…', '”', '』', '」')
    private val CLOSING_QUOTE_CHARS = charArrayOf('”', '』', '」')

    private val AUTO_OUTLINE_KEYWORDS = listOf(
        "世界观", "背景", "设定", "人物", "角色", "简介",
        "总纲", "大纲", "序", "规则", "导读", "说明",
    )

    internal sealed interface LineBoundary {
        data class Heading(val title: String) : LineBoundary
        data object Divider : LineBoundary
    }

    private fun String.trimWithFullWidthSpace(): String = trim { it.isWhitespace() || it == '\u3000' }

    internal fun parseBoundaryLine(rawLine: String): LineBoundary? {
        val trimmed = rawLine.trimWithFullWidthSpace()
        if (trimmed.isEmpty()) return null
        if (DIVIDER_LINE_REGEX.matches(trimmed)) return LineBoundary.Divider
        if (trimmed.length <= MAX_HEADING_LINE_LENGTH) {
            val mdMatch = MARKDOWN_HEADING_REGEX.matchEntire(trimmed)
            if (mdMatch != null) {
                val headingText = mdMatch.groupValues[1].trimWithFullWidthSpace()
                if (headingText.isNotEmpty()) return LineBoundary.Heading(headingText)
            } else if (
                CHAPTER_UNIT_REGEX.matches(trimmed) ||
                VOLUME_PREFIX_REGEX.matches(trimmed) ||
                SPECIAL_SECTION_REGEX.matches(trimmed)
            ) {
                return LineBoundary.Heading(trimmed)
            }
        }
        return null
    }

    fun split(rawText: String, titleHint: String? = null): ScriptSplitResult {
        val normalized = rawText
            .trimStart('\uFEFF')
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace("\u0000", "")
            .trim()

        val resolvedTitle = resolveScriptTitle(normalized, titleHint)
        if (normalized.isEmpty()) {
            return ScriptSplitResult(
                title = resolvedTitle,
                sections = emptyList(),
                totalChars = 0,
                outlineChars = 0,
            )
        }

        val level1Chapters = parseLevel1Chapters(normalized)
        val rawPieces: List<Pair<String, String>> = if (level1Chapters != null) {
            buildList {
                for ((chapterTitle, chapterBody) in level1Chapters) {
                    if (chapterBody.length <= CHAPTER_SPLIT_MAX_CHARS) {
                        add(chapterTitle to chapterBody)
                    } else {
                        val subParts = softSplit(chapterBody, SOFT_SPLIT_MIN_CHARS, CHAPTER_SPLIT_MAX_CHARS)
                        if (subParts.size <= 1) {
                            add(chapterTitle to chapterBody)
                        } else {
                            subParts.forEachIndexed { idx, part ->
                                add("$chapterTitle (${idx + 1}/${subParts.size})" to part)
                            }
                        }
                    }
                }
            }
        } else {
            val subParts = softSplit(normalized, SOFT_SPLIT_MIN_CHARS, SOFT_SPLIT_MAX_CHARS)
            subParts.mapIndexed { idx, part ->
                "第 ${idx + 1} 幕" to part
            }
        }

        var outlineCharsAcc = 0
        val sections = rawPieces.mapIndexed { index, (secTitle, content) ->
            val candidateOutline = index < AUTO_OUTLINE_SCAN_LIMIT && isOutlineTitle(secTitle)
            val autoOutline = candidateOutline && (outlineCharsAcc + content.length <= OUTLINE_HARD_LIMIT_CHARS)
            if (autoOutline) {
                outlineCharsAcc += content.length
            }
            ScriptSplitSection(
                orderIndex = index,
                title = secTitle,
                content = content,
                charCount = content.length,
                isOutline = autoOutline,
            )
        }
        val totalChars = sections.sumOf { it.charCount }
        return ScriptSplitResult(
            title = resolvedTitle,
            sections = sections,
            totalChars = totalChars,
            outlineChars = outlineCharsAcc,
        )
    }

    /**
     * 动态提取上一幕末尾 2~3 个自然段（约 300~500 字）用于下一幕无缝衔接。
     */
    fun extractOverlapTail(
        previousContent: String,
        maxParagraphs: Int = 3,
        targetMinChars: Int = 300,
        targetMaxChars: Int = 500,
    ): String? {
        if (previousContent.isBlank() || maxParagraphs <= 0 || targetMaxChars <= 0) return null
        val paragraphs = previousContent
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (paragraphs.isEmpty()) return null

        val last = paragraphs.last()
        if (last.length > targetMaxChars) {
            return tailAtSentenceBoundary(last, targetMaxChars)
        }

        val selected = ArrayDeque<String>()
        selected.addFirst(last)
        var totalLen = last.length

        for (i in paragraphs.lastIndex - 1 downTo 0) {
            if (selected.size >= maxParagraphs) break
            val candidate = paragraphs[i]
            val combinedLen = totalLen + 1 + candidate.length
            if (combinedLen <= targetMaxChars) {
                selected.addFirst(candidate)
                totalLen = combinedLen
            } else {
                val remaining = targetMaxChars - totalLen - 1
                if (totalLen < targetMinChars && remaining >= 80) {
                    val trimmedTail = tailAtSentenceBoundary(candidate, remaining, requireSentenceBoundary = true)
                    if (!trimmedTail.isNullOrBlank()) {
                        selected.addFirst(trimmedTail)
                    }
                }
                break
            }
        }
        return selected.joinToString("\n").takeIf { it.isNotBlank() }
    }

    fun isOutlineTitle(title: String): Boolean =
        AUTO_OUTLINE_KEYWORDS.any { keyword -> title.contains(keyword) }

    fun assembleOutlineText(outlineSections: List<String>, extraOutline: String?): String? {
        val parts = buildList {
            outlineSections.forEach { sec ->
                val trimmed = sec.trim()
                if (trimmed.isNotEmpty()) add(trimmed)
            }
            extraOutline?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
        }
        if (parts.isEmpty()) return null
        val joined = parts.joinToString("\n\n")
        return truncateCharsSafe(joined, OUTLINE_HARD_LIMIT_CHARS)
    }

    internal fun softSplit(
        text: String,
        minChars: Int = SOFT_SPLIT_MIN_CHARS,
        maxChars: Int = SOFT_SPLIT_MAX_CHARS,
    ): List<String> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return emptyList()
        if (trimmed.length <= maxChars) return listOf(trimmed)

        val result = ArrayList<String>()
        var start = 0
        val len = trimmed.length
        while (start < len) {
            while (start < len && trimmed[start] == '\n') start++
            if (start >= len) break
            if (len - start <= maxChars) {
                val tail = trimmed.substring(start).trim()
                if (tail.isNotEmpty()) result += tail
                break
            }

            val windowEnd = minOf(len, start + maxChars)
            val preferredStart = minOf(windowEnd, start + minChars)
            var splitEnd = findBestBreak(trimmed, start, preferredStart, windowEnd)
            if (splitEnd <= start) {
                splitEnd = findBestBreak(trimmed, start, start + 1, windowEnd)
            }
            if (splitEnd <= start) {
                splitEnd = safeCutIndex(trimmed, start, windowEnd)
            }
            val piece = trimmed.substring(start, splitEnd).trim()
            if (piece.isNotEmpty()) result += piece
            start = splitEnd
        }
        return result
    }

    private fun parseLevel1Chapters(text: String): List<Pair<String, String>>? {
        val lines = text.split('\n')
        data class Boundary(val lineIndex: Int, val title: String?)

        val boundaries = ArrayList<Boundary>()
        for (i in lines.indices) {
            when (val boundary = parseBoundaryLine(lines[i])) {
                is LineBoundary.Divider -> boundaries += Boundary(i, title = null)
                is LineBoundary.Heading -> boundaries += Boundary(i, title = boundary.title)
                null -> Unit
            }
        }

        if (boundaries.isEmpty()) return null

        val chapters = ArrayList<Pair<String, String>>()
        val firstLineIdx = boundaries.first().lineIndex
        if (firstLineIdx > 0) {
            val preamble = lines.subList(0, firstLineIdx).joinToString("\n").trim()
            if (preamble.isNotEmpty()) {
                chapters += PREAMBLE_TITLE to preamble
            }
        }

        var unnamedIndex = 1
        for (bIdx in boundaries.indices) {
            val current = boundaries[bIdx]
            val bodyStart = current.lineIndex + 1
            val bodyEnd = if (bIdx + 1 < boundaries.size) boundaries[bIdx + 1].lineIndex else lines.size
            val body = if (bodyStart < bodyEnd) {
                lines.subList(bodyStart, bodyEnd).joinToString("\n").trim()
            } else {
                ""
            }
            if (body.isEmpty()) continue
            val secTitle = current.title ?: run {
                val n = unnamedIndex++
                "第 $n 幕"
            }
            chapters += secTitle to body
        }

        if (chapters.isEmpty()) return null
        return chapters
    }

    internal fun findBestBreak(
        text: CharSequence,
        minBoundary: Int,
        searchFrom: Int,
        searchTo: Int,
    ): Int {
        // 1. Blank line \n\n
        for (i in searchTo - 1 downTo searchFrom) {
            if (i - 1 >= minBoundary && text[i] == '\n' && text[i - 1] == '\n') {
                return i + 1
            }
        }
        // 2. Single newline \n
        for (i in searchTo - 1 downTo searchFrom) {
            if (i > minBoundary && text[i] == '\n') {
                return i + 1
            }
        }
        // 3. Sentence-ending punctuation (keeping trailing closing quote with the sentence)
        for (i in searchTo - 1 downTo searchFrom) {
            val ch = text[i]
            if (ch in SENTENCE_END_CHARS) {
                var end = i + 1
                if (ch !in CLOSING_QUOTE_CHARS && end < searchTo && text[end] in CLOSING_QUOTE_CHARS) {
                    end++
                }
                if (end > minBoundary && end <= searchTo) return end
            }
        }
        return -1
    }

    internal fun safeCutIndex(text: CharSequence, start: Int, maxEnd: Int): Int {
        var end = minOf(maxEnd, text.length)
        if (end > start + 1 && text[end - 1].isHighSurrogate()) {
            end--
        }
        return end
    }

    private fun tailAtSentenceBoundary(
        paragraph: String,
        maxChars: Int,
        requireSentenceBoundary: Boolean = false,
    ): String? {
        if (paragraph.length <= maxChars) return paragraph
        val earliestStart = (paragraph.length - maxChars).coerceAtLeast(0)
        val latestBreak = (paragraph.length - 20).coerceAtLeast(earliestStart)
        for (i in earliestStart until latestBreak) {
            val ch = paragraph[i]
            if (ch in SENTENCE_END_CHARS) {
                var cut = i + 1
                if (ch !in CLOSING_QUOTE_CHARS && cut < paragraph.length && paragraph[cut] in CLOSING_QUOTE_CHARS) {
                    cut++
                }
                val candidate = paragraph.substring(cut).trimStart()
                if (candidate.isNotEmpty() && candidate.length <= maxChars) {
                    return candidate
                }
            }
        }
        if (requireSentenceBoundary) return null
        var start = earliestStart
        if (start < paragraph.length && paragraph[start].isLowSurrogate()) start++
        return paragraph.substring(start).trimStart()
    }

    internal fun resolveTitleFromHint(titleHint: String?): String? =
        titleHint
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { stripKnownExtension(it) }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.take(60)

    internal fun resolveTitleFromFirstLine(firstLine: String): String? {
        val trimmed = firstLine.trim()
        val mdMatch = MARKDOWN_HEADING_REGEX.matchEntire(trimmed)
        if (mdMatch != null) {
            val mdTitle = mdMatch.groupValues[1].trim()
            if (mdTitle.isNotEmpty() && mdTitle.length <= 40) return mdTitle
        }
        if (trimmed.startsWith("《") && trimmed.endsWith("》") && trimmed.length in 3..40) {
            return trimmed.removeSurrounding("《", "》").trim().ifEmpty { null }
        }
        return null
    }

    private fun resolveScriptTitle(text: String, titleHint: String?): String {
        resolveTitleFromHint(titleHint)?.let { return it }
        val firstLine = text.lineSequence().firstOrNull()?.trim().orEmpty()
        return resolveTitleFromFirstLine(firstLine) ?: DEFAULT_SCRIPT_TITLE
    }

    private fun stripKnownExtension(fileName: String): String {
        val lower = fileName.lowercase()
        val suffixes = listOf(".docx", ".doc", ".txt", ".markdown", ".md")
        for (suffix in suffixes) {
            if (lower.endsWith(suffix) && fileName.length > suffix.length) {
                return fileName.substring(0, fileName.length - suffix.length)
            }
        }
        return fileName
    }

    private fun truncateCharsSafe(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        var end = maxChars
        if (text[end - 1].isHighSurrogate()) end--
        return text.substring(0, end)
    }
}

/**
 * 流式逐行切幕器：每喂入一行即就地累积，满一幕或遇新章节标题立即回调 [onSection] 吐出单幕，
 * 峰值内存仅驻留当前正在累积的一幕（约 10~20 KB），可无上限处理 200 MB / 3,000 万字以上大书。
 */
class StreamingScriptSplitter(
    titleHint: String? = null,
    private val minChars: Int = ScriptSplitter.SOFT_SPLIT_MIN_CHARS,
    private val maxChars: Int = ScriptSplitter.CHAPTER_SPLIT_MAX_CHARS,
    private val onSection: suspend (StreamedScriptSection) -> Unit,
) {
    private val buffer = StringBuilder()
    private val hintTitle = ScriptSplitter.resolveTitleFromHint(titleHint)
    private var inferredFirstLineTitle: String? = null
    private var seenNonEmptyLine = false

    private var hasSeenBoundary = false
    private var pendingTitle: String? = null
    private var pendingIsDivider = false
    private var chapterSubPartCount = 0
    private var unnamedIndex = 1
    private var preBoundaryOverflowed = false

    private var emittedCount = 0
    private var totalChars: Long = 0L
    private var outlineChars = 0
    private var outlineCount = 0
    private var finished = false

    val resolvedTitle: String
        get() = hintTitle ?: inferredFirstLineTitle ?: ScriptSplitter.DEFAULT_SCRIPT_TITLE

    suspend fun feedLine(rawLine: String, isContinuation: Boolean = false) {
        check(!finished) { "StreamingScriptSplitter already finished" }
        val cleanLine = rawLine
            .let { if (isContinuation) it else it.trimStart('\uFEFF') }
            .replace("\u0000", "")
        if (!isContinuation && !seenNonEmptyLine && cleanLine.isNotBlank()) {
            seenNonEmptyLine = true
            if (hintTitle == null) {
                inferredFirstLineTitle = ScriptSplitter.resolveTitleFromFirstLine(cleanLine)
            }
        }

        if (!isContinuation) {
            val boundary = ScriptSplitter.parseBoundaryLine(cleanLine)
            if (boundary != null) {
                flushPendingChapterEnd(isEndOfDocument = false)
                hasSeenBoundary = true
                chapterSubPartCount = 0
                when (boundary) {
                    is ScriptSplitter.LineBoundary.Heading -> {
                        pendingTitle = boundary.title
                        pendingIsDivider = false
                    }
                    is ScriptSplitter.LineBoundary.Divider -> {
                        pendingTitle = null
                        pendingIsDivider = true
                    }
                }
                return
            }
        }

        if (buffer.isEmpty()) {
            if (isContinuation) {
                if (cleanLine.isEmpty()) return
                buffer.append(cleanLine)
            } else {
                val trimmedStart = cleanLine.trimStart()
                if (trimmedStart.isEmpty()) return
                buffer.append(cleanLine)
            }
        } else {
            if (isContinuation) {
                buffer.append(cleanLine)
            } else {
                buffer.append('\n').append(cleanLine)
            }
        }

        drainOverflowIfNeeded()
    }

    suspend fun finish(): StreamingScriptSplitSummary {
        if (!finished) {
            finished = true
            flushPendingChapterEnd(isEndOfDocument = true)
        }
        return StreamingScriptSplitSummary(
            title = resolvedTitle,
            sectionCount = emittedCount,
            totalChars = totalChars,
            outlineChars = outlineChars,
            outlineCount = outlineCount,
        )
    }

    private suspend fun drainOverflowIfNeeded() {
        trimLeadingNewlines()
        while (buffer.length > maxChars) {
            val windowEnd = minOf(buffer.length, maxChars)
            val preferredStart = minOf(windowEnd, minChars)
            var splitEnd = ScriptSplitter.findBestBreak(buffer, 0, preferredStart, windowEnd)
            if (splitEnd <= 0) {
                splitEnd = ScriptSplitter.findBestBreak(buffer, 0, 1, windowEnd)
            }
            if (splitEnd <= 0) {
                splitEnd = ScriptSplitter.safeCutIndex(buffer, 0, windowEnd)
            }
            val piece = buffer.substring(0, splitEnd).trim()
            buffer.delete(0, splitEnd)
            trimLeadingNewlines()

            if (piece.isNotEmpty()) {
                val secTitle = nextOverflowSectionTitle()
                emitSection(secTitle, piece)
            }
        }
    }

    private suspend fun flushPendingChapterEnd(isEndOfDocument: Boolean) {
        val body = buffer.toString().trim()
        buffer.setLength(0)
        if (body.isEmpty()) return

        val secTitle = when {
            !hasSeenBoundary -> {
                if (preBoundaryOverflowed || isEndOfDocument) {
                    val n = unnamedIndex++
                    "第 $n 幕"
                } else {
                    ScriptSplitter.PREAMBLE_TITLE
                }
            }
            pendingIsDivider -> {
                val n = unnamedIndex++
                "第 $n 幕"
            }
            pendingTitle != null -> {
                if (chapterSubPartCount > 0) {
                    chapterSubPartCount++
                    "$pendingTitle ($chapterSubPartCount)"
                } else {
                    pendingTitle!!
                }
            }
            else -> {
                val n = unnamedIndex++
                "第 $n 幕"
            }
        }
        emitSection(secTitle, body)
    }

    private fun nextOverflowSectionTitle(): String = when {
        !hasSeenBoundary -> {
            preBoundaryOverflowed = true
            val n = unnamedIndex++
            "第 $n 幕"
        }
        pendingIsDivider -> {
            val n = unnamedIndex++
            "第 $n 幕"
        }
        pendingTitle != null -> {
            chapterSubPartCount++
            "$pendingTitle ($chapterSubPartCount)"
        }
        else -> {
            val n = unnamedIndex++
            "第 $n 幕"
        }
    }

    private suspend fun emitSection(title: String, content: String) {
        val order = emittedCount
        val candidateOutline = order < ScriptSplitter.AUTO_OUTLINE_SCAN_LIMIT && ScriptSplitter.isOutlineTitle(title)
        val isOutline = candidateOutline && (outlineChars + content.length <= ScriptSplitter.OUTLINE_HARD_LIMIT_CHARS)
        if (isOutline) {
            outlineChars += content.length
            outlineCount++
        }
        val section = StreamedScriptSection(
            orderIndex = order,
            title = title,
            content = content,
            charCount = content.length,
            isOutline = isOutline,
        )
        emittedCount++
        totalChars += content.length
        onSection(section)
    }

    private fun trimLeadingNewlines() {
        var idx = 0
        val len = buffer.length
        while (idx < len && buffer[idx] == '\n') {
            idx++
        }
        if (idx > 0) {
            buffer.delete(0, idx)
        }
    }
}
