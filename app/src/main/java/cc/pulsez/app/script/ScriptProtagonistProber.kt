package cc.pulsez.app.script

import cc.pulsez.app.data.db.ScriptSectionMeta
import cc.pulsez.app.net.ChatMessage
import cc.pulsez.app.net.ChatRequest
import cc.pulsez.app.net.LlmClient
import cc.pulsez.app.net.asInternalRequest
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

data class ProtagonistCandidate(
    val name: String,
    val hint: String = "",
)

data class ProtagonistProbeResult(
    val round: Int,
    val candidates: List<ProtagonistCandidate>,
) {
    companion object {
        fun empty(round: Int): ProtagonistProbeResult = ProtagonistProbeResult(
            round = round,
            candidates = emptyList(),
        )
    }
}

/**
 * 轻量按幕取样源：隔离预览阶段的数据库游标与纯内存粘贴列表，避免整书加载。
 */
interface ScriptSampleSource {
    suspend fun listMetas(): List<ScriptSectionMeta>
    suspend fun readContent(sectionId: String, orderIndex: Int): String?

    companion object {
        fun forRepository(repository: ScriptRepository, scriptId: String): ScriptSampleSource =
            object : ScriptSampleSource {
                override suspend fun listMetas(): List<ScriptSectionMeta> =
                    repository.getSectionMetas(scriptId)

                override suspend fun readContent(sectionId: String, orderIndex: Int): String? =
                    repository.readSectionContent(sectionId)
            }

        fun forInMemorySections(sections: List<Pair<ScriptSectionMeta, String>>): ScriptSampleSource {
            val byOrder = sections.associate { (meta, content) -> meta.orderIndex to content }
            val metas = sections.map { it.first }
            return object : ScriptSampleSource {
                override suspend fun listMetas(): List<ScriptSectionMeta> = metas
                override suspend fun readContent(sectionId: String, orderIndex: Int): String? = byOrder[orderIndex]
            }
        }
    }
}

internal data class ScriptProbeSamples(
    val prefaceExcerpt: String? = null,
    val headExcerpt: String? = null,
    val tailExcerpt: String? = null,
) {
    fun isEmpty(): Boolean =
        prefaceExcerpt.isNullOrBlank() && headExcerpt.isNullOrBlank() && tailExcerpt.isNullOrBlank()
}

/**
 * 最多 2 轮的首尾轻量采样主角探测器（v0.8.0）。
 *
 * - 复用 `LlmClient.completeJson` + `.asInternalRequest(baseUrl)`（参照 `DeepSeekRoleClusterer`）；
 * - 仅读轻量目录投影与按需单幕，绝不加载全书、绝不写 `message` 表；
 * - 自动跳过「后记 / 番外 / 致谢 / 请假 / 新书 / 感言」等非正文幕；
 * - 离线、无 Key、网络/JSON 异常一律静默返回空结果，绝不阻断导入。
 */
class ScriptProtagonistProber(
    private val completeJson: suspend (systemPrompt: String, userPrompt: String) -> String,
) {

    suspend fun probe(
        source: ScriptSampleSource,
        round: Int,
        excludedNames: List<String> = emptyList(),
    ): ProtagonistProbeResult {
        if (round !in 1..MAX_PROBE_ROUNDS) {
            return ProtagonistProbeResult.empty(round)
        }
        val samples = try {
            collectSamples(source, round)
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            return ProtagonistProbeResult.empty(round)
        }
        if (samples.isEmpty()) {
            return ProtagonistProbeResult.empty(round)
        }

        val userPrompt = buildUserPrompt(samples, round, excludedNames)
        val rawJson = try {
            completeJson(SYSTEM_PROMPT, userPrompt)
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            return ProtagonistProbeResult.empty(round)
        }

        val candidates = parseCandidates(rawJson, excludedNames)
        return ProtagonistProbeResult(round = round, candidates = candidates)
    }

    internal suspend fun collectSamples(source: ScriptSampleSource, round: Int): ScriptProbeSamples {
        val allMetas = source.listMetas().sortedBy { it.orderIndex }
        if (allMetas.isEmpty()) return ScriptProbeSamples()

        val nonNoiseMetas = allMetas.filterNot { isNonBodyNoiseTitle(it.title) }
        if (nonNoiseMetas.isEmpty()) return ScriptProbeSamples()

        val prefaceMeta = selectPrefaceMeta(nonNoiseMetas)
        val bodyMetas = nonNoiseMetas
            .filter { !it.isOutline && it.id != prefaceMeta?.id }
            .ifEmpty { nonNoiseMetas.filter { it.id != prefaceMeta?.id } }
            .ifEmpty { nonNoiseMetas }

        return when (round) {
            1 -> collectRound1Samples(source, prefaceMeta, bodyMetas)
            2 -> collectRound2Samples(source, bodyMetas)
            else -> ScriptProbeSamples()
        }
    }

    private suspend fun collectRound1Samples(
        source: ScriptSampleSource,
        prefaceMeta: ScriptSectionMeta?,
        bodyMetas: List<ScriptSectionMeta>,
    ): ScriptProbeSamples {
        val prefaceText = prefaceMeta?.let { meta ->
            source.readContent(meta.id, meta.orderIndex)
                ?.trim()
                ?.take(PREFACE_MAX_CHARS)
                ?.takeIf { it.isNotEmpty() }
        }
        if (bodyMetas.isEmpty()) {
            return ScriptProbeSamples(prefaceExcerpt = prefaceText)
        }

        val firstMeta = bodyMetas.first()
        val firstContent = source.readContent(firstMeta.id, firstMeta.orderIndex)?.trim().orEmpty()
        val headText = firstContent.take(ROUND1_BODY_SLICE_CHARS).takeIf { it.isNotEmpty() }

        val lastMeta = bodyMetas.last()
        val lastContent = if (lastMeta.orderIndex == firstMeta.orderIndex && lastMeta.id == firstMeta.id) {
            firstContent
        } else {
            source.readContent(lastMeta.id, lastMeta.orderIndex)?.trim().orEmpty()
        }
        val tailText = if (
            lastMeta.orderIndex == firstMeta.orderIndex &&
            lastMeta.id == firstMeta.id &&
            lastContent.length <= ROUND1_BODY_SLICE_CHARS
        ) {
            null
        } else {
            lastContent.takeLast(ROUND1_BODY_SLICE_CHARS).takeIf { it.isNotEmpty() }
        }

        return ScriptProbeSamples(
            prefaceExcerpt = prefaceText,
            headExcerpt = headText,
            tailExcerpt = tailText,
        )
    }

    private suspend fun collectRound2Samples(
        source: ScriptSampleSource,
        bodyMetas: List<ScriptSectionMeta>,
    ): ScriptProbeSamples {
        if (bodyMetas.isEmpty()) return ScriptProbeSamples()

        val headInward = StringBuilder()
        var headRemaining = ROUND2_BODY_SLICE_CHARS
        var firstBodyContentCache: String? = null
        for ((idx, meta) in bodyMetas.withIndex()) {
            if (headRemaining <= 0) break
            val content = source.readContent(meta.id, meta.orderIndex)?.trim().orEmpty()
            if (idx == 0) firstBodyContentCache = content
            val slice = if (idx == 0) {
                if (content.length <= ROUND1_BODY_SLICE_CHARS) {
                    ""
                } else {
                    val end = minOf(content.length, ROUND1_BODY_SLICE_CHARS + headRemaining)
                    content.substring(ROUND1_BODY_SLICE_CHARS, end)
                }
            } else {
                content.take(headRemaining)
            }
            if (slice.isNotEmpty()) {
                if (headInward.isNotEmpty()) headInward.append('\n')
                headInward.append(slice)
                headRemaining -= slice.length
            }
        }

        val tailInwardPieces = ArrayList<String>()
        var tailRemaining = ROUND2_BODY_SLICE_CHARS
        val lastIdx = bodyMetas.lastIndex
        for (idx in lastIdx downTo 0) {
            if (tailRemaining <= 0) break
            val meta = bodyMetas[idx]
            val content = if (idx == 0 && firstBodyContentCache != null) {
                firstBodyContentCache
            } else {
                source.readContent(meta.id, meta.orderIndex)?.trim().orEmpty()
            }
            val slice = if (idx == lastIdx) {
                val end = (content.length - ROUND1_BODY_SLICE_CHARS).coerceAtLeast(0)
                val minStart = if (bodyMetas.size == 1) {
                    minOf(end, ROUND1_BODY_SLICE_CHARS + ROUND2_BODY_SLICE_CHARS)
                } else {
                    0
                }
                val start = maxOf(minStart, end - tailRemaining)
                if (end > start) content.substring(start, end) else ""
            } else {
                content.takeLast(tailRemaining)
            }
            if (slice.isNotEmpty()) {
                tailInwardPieces.add(slice)
                tailRemaining -= slice.length
            }
        }
        tailInwardPieces.reverse()
        val tailInwardText = tailInwardPieces.joinToString("\n").trim().takeIf { it.isNotEmpty() }

        return ScriptProbeSamples(
            prefaceExcerpt = null,
            headExcerpt = headInward.toString().trim().takeIf { it.isNotEmpty() },
            tailExcerpt = tailInwardText,
        )
    }

    private fun selectPrefaceMeta(nonNoiseMetas: List<ScriptSectionMeta>): ScriptSectionMeta? {
        val candidatePool = nonNoiseMetas.take(PREFACE_SCAN_LIMIT)
        return candidatePool.firstOrNull { isCharacterOrSettingTitle(it.title) }
            ?: candidatePool.firstOrNull { it.isOutline || isPrefaceTitle(it.title) }
    }

    companion object {
        const val MAX_PROBE_ROUNDS: Int = 2
        const val MAX_CANDIDATES: Int = 5
        const val PREFACE_MAX_CHARS: Int = 1_500
        const val ROUND1_BODY_SLICE_CHARS: Int = 3_000
        const val ROUND2_BODY_SLICE_CHARS: Int = 6_000
        private const val PREFACE_SCAN_LIMIT: Int = 6
        private const val PROBE_TEMPERATURE: Double = 0.2

        private val NON_BODY_NOISE_KEYWORDS = listOf(
            "完本感言",
            "作者的话",
            "后记",
            "番外",
            "致谢",
            "请假",
            "新书",
            "感言",
        )

        private val CHARACTER_SETTING_KEYWORDS = listOf(
            "人物",
            "角色",
            "设定",
            "本传",
            "简介",
        )

        private val PREFACE_KEYWORDS = listOf(
            "序",
            "楔子",
            "引子",
            "前言",
            "世界观",
            "导读",
        )

        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        private val SYSTEM_PROMPT = """
            你是剧本与小说人物识别助手。请阅读提供的片段，识别 1 到 5 个核心人物（按主角概率从高到低排序），帮助读者快速确认要扮演的角色。
            硬性要求：
            - 只输出合法 JSON 对象，格式为：
              {"candidates":[{"name":"人物名","hint":"简短身份或性格提示"}]}
            - name 必须是明确的人物姓名或称谓，不要输出“主角”“旁白”“作者”“路人”等泛称；
            - hint 保持简短（不超过 18 字），不要使用“她”或“他”，只写身份或特点；
            - 若片段中找不到明确人物，返回 {"candidates":[]}。
        """.trimIndent()

        fun buildRequest(
            model: String,
            baseUrl: String,
            systemPrompt: String,
            userPrompt: String,
        ): ChatRequest = ChatRequest(
            model = model,
            messages = listOf(
                ChatMessage(role = "system", content = systemPrompt),
                ChatMessage(role = "user", content = userPrompt),
            ),
            stream = false,
            jsonMode = true,
            maxTokens = 1_024,
            temperature = PROBE_TEMPERATURE,
        ).asInternalRequest(baseUrl)

        fun forClient(
            client: LlmClient,
            model: String,
            baseUrl: String,
        ): ScriptProtagonistProber = ScriptProtagonistProber { system, user ->
            client.completeJson(buildRequest(model, baseUrl, system, user))
        }

        internal fun isNonBodyNoiseTitle(title: String): Boolean {
            val normalized = title.trim()
            if (normalized.isEmpty()) return false
            return NON_BODY_NOISE_KEYWORDS.any { normalized.contains(it) }
        }

        private fun isCharacterOrSettingTitle(title: String): Boolean {
            val normalized = title.trim()
            return CHARACTER_SETTING_KEYWORDS.any { normalized.contains(it) }
        }

        private fun isPrefaceTitle(title: String): Boolean {
            val normalized = title.trim()
            return PREFACE_KEYWORDS.any { normalized.contains(it) }
        }

        internal fun buildUserPrompt(
            samples: ScriptProbeSamples,
            round: Int,
            excludedNames: List<String>,
        ): String = buildString {
            appendLine("当前探测轮次：第 $round 轮")
            val cleanExcluded = excludedNames.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            if (cleanExcluded.isNotEmpty()) {
                appendLine("请排除以下已展示过的人物名字，不要重复输出：${cleanExcluded.joinToString("、")}")
            }
            samples.prefaceExcerpt?.takeIf { it.isNotBlank() }?.let { excerpt ->
                appendLine("【序章/人物设定摘录】")
                appendLine(excerpt)
            }
            samples.headExcerpt?.takeIf { it.isNotBlank() }?.let { excerpt ->
                appendLine(if (round == 1) "【正文开头摘录】" else "【正文前段深入摘录】")
                appendLine(excerpt)
            }
            samples.tailExcerpt?.takeIf { it.isNotBlank() }?.let { excerpt ->
                appendLine(if (round == 1) "【正文结尾摘录】" else "【正文后段深入摘录】")
                appendLine(excerpt)
            }
        }.trim()

        internal fun parseCandidates(
            rawJson: String,
            excludedNames: List<String>,
        ): List<ProtagonistCandidate> {
            val cleaned = stripCodeFence(rawJson)
            if (cleaned.isEmpty()) return emptyList()
            val root = runCatching { json.parseToJsonElement(cleaned) as? JsonObject }.getOrNull()
                ?: return emptyList()
            val array = (root["candidates"] ?: root["roles"] ?: root["characters"]) as? JsonArray
                ?: return emptyList()
            val excludedNormalized = excludedNames.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
            val seen = HashSet<String>()
            val result = ArrayList<ProtagonistCandidate>(MAX_CANDIDATES)
            for (element in array) {
                val obj = element as? JsonObject ?: continue
                val name = obj["name"].asStringOrNull()?.trim().orEmpty()
                if (name.isEmpty()) continue
                val normalized = name.lowercase()
                if (normalized in excludedNormalized || !seen.add(normalized)) continue
                val rawHint = obj["hint"].asStringOrNull()?.trim().orEmpty()
                val hint = rawHint.replace("她", "TA").replace("他", "TA").take(24)
                result.add(ProtagonistCandidate(name = name, hint = hint))
                if (result.size >= MAX_CANDIDATES) break
            }
            return result
        }

        private fun stripCodeFence(raw: String): String {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("```")) return trimmed
            val firstNewline = trimmed.indexOf('\n')
            val body = if (firstNewline >= 0) trimmed.substring(firstNewline + 1) else trimmed.removePrefix("```")
            val endFence = body.lastIndexOf("```")
            return (if (endFence >= 0) body.substring(0, endFence) else body).trim()
        }

        private fun JsonElement?.asStringOrNull(): String? =
            (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    }
}
