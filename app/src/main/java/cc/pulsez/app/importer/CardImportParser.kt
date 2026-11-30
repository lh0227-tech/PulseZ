package cc.pulsez.app.importer

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import cc.pulsez.app.ui.copy.CardPackCopy
import cc.pulsez.cardpack.CardNormalizer
import cc.pulsez.cardpack.CardReadError
import cc.pulsez.cardpack.CardSanitizer
import cc.pulsez.cardpack.OpenCard
import cc.pulsez.cardpack.OpenLorebook
import cc.pulsez.cardpack.OpenLorebookEntry
import cc.pulsez.cardpack.PngCardCodec
import cc.pulsez.cardpack.PngCardReadResult
import cc.pulsez.cardpack.ZipCardPackCodec
import cc.pulsez.cardpack.ZipPackError
import cc.pulsez.cardpack.ZipPackException
import cc.pulsez.cardpack.ZipPackLimits
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile

/**
 * 统一角色卡（`.png` / 裸 `.zip` / `.json`）与独立世界书（`.json`）解析器（v0.9.0）。
 *
 * 严格依赖 `:cardpack-core` 的无损解码与安全阈值，并执行：
 * - 微信/QQ 压图毁卡识别（JPEG/WebP magic 或无 metadata PNG -> 大白话提示）；
 * - HTML/V3 注释/宏清洗（`CardSanitizer.prepareForPrompt`）；
 * - 世界书常驻条目（`constant == true`）按 `insertion_order` 拼入人设，超过 40,000 字自动分流进资料库；
 * - 按需条目（`constant == false`）与包内剧本片段汇入 `librarySections`（无世界书纯卡保持为空）。
 */
object CardImportParser {

    const val MAX_STATIC_PERSONA_CHARS = 40_000
    const val MAX_PNG_FILE_BYTES = 24 * 1024 * 1024
    const val MAX_ZIP_FILE_BYTES = 64L * 1024 * 1024
    const val MAX_JSON_FILE_BYTES = 16 * 1024 * 1024

    private val lenientJson = Json {
        isLenient = true
        ignoreUnknownKeys = true
    }

    private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    fun parseFromUri(
        resolver: ContentResolver,
        uri: Uri,
        cacheDir: File,
    ): CardParseOutcome {
        val displayName = queryDisplayName(resolver, uri)?.lowercase().orEmpty()
        val mime = resolver.getType(uri)?.lowercase().orEmpty()
        val header = readHeaderBytes(resolver, uri, 16)
            ?: return CardParseOutcome.Error(CardPackCopy.UNSUPPORTED_IMAGE_CARD_ERROR)

        return when {
            isZipMagic(header) -> {
                val importDir = File(cacheDir, "import").apply { mkdirs() }
                val tempZip = File(importDir, "cardpack-${UUID.randomUUID()}.zip")
                try {
                    val copiedOk = copyBoundedToFile(resolver, uri, tempZip, MAX_ZIP_FILE_BYTES)
                    if (!copiedOk) {
                        CardParseOutcome.Error(CardPackCopy.INVALID_ZIP_PACK_ERROR)
                    } else {
                        parseZipFile(tempZip)
                    }
                } finally {
                    runCatching { tempZip.delete() }
                }
            }

            isPngMagic(header) -> {
                val bytes = readBoundedBytes(resolver, uri, MAX_PNG_FILE_BYTES)
                    ?: return CardParseOutcome.Error(CardPackCopy.UNSUPPORTED_IMAGE_CARD_ERROR)
                parsePngBytes(bytes)
            }

            isJpegMagic(header) || isWebpMagic(header) -> {
                CardParseOutcome.Error(CardPackCopy.IM_COMPRESSED_CARD_ERROR)
            }

            displayName.endsWith(".zip") || mime == "application/zip" || mime == "application/x-zip-compressed" -> {
                CardParseOutcome.Error(CardPackCopy.INVALID_ZIP_PACK_ERROR)
            }

            displayName.endsWith(".jpg") || displayName.endsWith(".jpeg") || displayName.endsWith(".webp") ||
                mime == "image/jpeg" || mime == "image/webp" -> {
                CardParseOutcome.Error(CardPackCopy.IM_COMPRESSED_CARD_ERROR)
            }

            displayName.endsWith(".png") || mime == "image/png" -> {
                CardParseOutcome.Error(CardPackCopy.UNSUPPORTED_IMAGE_CARD_ERROR)
            }

            else -> {
                val bytes = readBoundedBytes(resolver, uri, MAX_JSON_FILE_BYTES)
                    ?: return CardParseOutcome.Error(CardPackCopy.UNSUPPORTED_IMAGE_CARD_ERROR)
                val text = CharsetDetector.decode(bytes).text
                parseJsonTextOrNull(text)
                    ?: CardParseOutcome.Error(CardPackCopy.UNSUPPORTED_IMAGE_CARD_ERROR)
            }
        }
    }

    fun parsePngBytes(bytes: ByteArray): CardParseOutcome {
        if (isJpegMagic(bytes) || isWebpMagic(bytes)) {
            return CardParseOutcome.Error(CardPackCopy.IM_COMPRESSED_CARD_ERROR)
        }
        return when (val read = PngCardCodec.read(bytes)) {
            is PngCardReadResult.Failure -> {
                val msg = when (read.error) {
                    CardReadError.COMPRESSED_BY_IM,
                    CardReadError.NO_CARD_METADATA,
                    -> CardPackCopy.IM_COMPRESSED_CARD_ERROR

                    CardReadError.CORRUPTED_DATA,
                    CardReadError.SIZE_LIMIT_EXCEEDED,
                    -> CardPackCopy.UNSUPPORTED_IMAGE_CARD_ERROR
                }
                CardParseOutcome.Error(msg)
            }

            is PngCardReadResult.Success -> {
                val card = runCatching { decodeOpenCard(read.jsonText) }.getOrNull()
                    ?: return CardParseOutcome.Error(CardPackCopy.UNSUPPORTED_IMAGE_CARD_ERROR)
                CardParseOutcome.Card(
                    buildParsedCard(
                        card = card,
                        lorebook = card.characterBook,
                        extraScriptSections = emptyList(),
                        coverBytes = bytes,
                        sourceKind = CardSourceKind.PNG,
                    ),
                )
            }
        }
    }

    fun parseZipFile(zipFile: File): CardParseOutcome {
        val unpacked = try {
            ZipCardPackCodec.unpack(zipFile, ZipPackLimits.DEFAULT)
        } catch (e: ZipPackException) {
            // 仅当合法 ZIP 但无 manifest.json 时，兼容解析“普通 .zip 内嵌 PNG 角色卡/世界书”。
            if (e.error == ZipPackError.NOT_OPEN_ROLE_ZIP) {
                return parsePlainZipFallback(zipFile, ZipPackLimits.DEFAULT)
            }
            return CardParseOutcome.Error(CardPackCopy.INVALID_ZIP_PACK_ERROR)
        } catch (_: Throwable) {
            return CardParseOutcome.Error(CardPackCopy.INVALID_ZIP_PACK_ERROR)
        }

        val effectiveLorebook = unpacked.lorebook ?: unpacked.card.characterBook
        val charName = sanitizeInlineText(unpacked.card.name).ifEmpty { "未命名角色" }
        val nickname = unpacked.card.nickname?.let { sanitizeInlineText(it) }?.takeIf { it.isNotEmpty() }
        val scriptSections = buildScriptSectionsFromUnpacked(
            metaChunks = unpacked.scriptIndex?.chunks.orEmpty(),
            chunkBytes = unpacked.scriptChunks,
            charName = charName,
            nickname = nickname,
        )

        return CardParseOutcome.Card(
            buildParsedCard(
                card = unpacked.card,
                lorebook = effectiveLorebook,
                extraScriptSections = scriptSections,
                coverBytes = unpacked.cover?.bytes,
                sourceKind = CardSourceKind.ZIP,
            ),
        )
    }

    internal fun parsePlainZipFallback(
        zipFile: File,
        limits: ZipPackLimits = ZipPackLimits.DEFAULT,
    ): CardParseOutcome {
        if (!zipFile.isFile) {
            return CardParseOutcome.Error(CardPackCopy.INVALID_ZIP_PACK_ERROR)
        }
        val zip = try {
            ZipFile(zipFile)
        } catch (_: ZipException) {
            return CardParseOutcome.Error(CardPackCopy.INVALID_ZIP_PACK_ERROR)
        } catch (_: IOException) {
            return CardParseOutcome.Error(CardPackCopy.INVALID_ZIP_PACK_ERROR)
        }

        return try {
            zip.use { zf ->
                val entryMap = LinkedHashMap<String, ZipEntry>()
                var entryCount = 0
                val enumEntries = zf.entries()
                while (enumEntries.hasMoreElements()) {
                    val entry = enumEntries.nextElement()
                    entryCount++
                    if (entryCount > limits.maxEntries) {
                        throw ZipPackException(
                            ZipPackError.SIZE_LIMIT_EXCEEDED,
                            "ZIP entry count exceeds ${limits.maxEntries}",
                        )
                    }
                    if (entry.isDirectory) {
                        if (!ZipCardPackCodec.isSafeDirectoryEntryName(entry.name)) {
                            throw ZipPackException(
                                ZipPackError.ZIP_SLIP_DETECTED,
                                "Unsafe directory entry: ${entry.name}",
                            )
                        }
                        continue
                    }
                    if (!ZipCardPackCodec.isSafeFileEntryName(entry.name)) {
                        throw ZipPackException(
                            ZipPackError.ZIP_SLIP_DETECTED,
                            "Unsafe file entry: ${entry.name}",
                        )
                    }
                    if (isIgnoredArchiveMetadataEntry(entry.name)) {
                        continue
                    }
                    if (entryMap.putIfAbsent(entry.name, entry) != null) {
                        throw ZipPackException(
                            ZipPackError.CORRUPTED_DATA,
                            "Duplicate entry: ${entry.name}",
                        )
                    }
                }

                var totalDecompressed = 0L
                val sortedEntries = entryMap.values.sortedBy { it.name }
                var firstPngCard: Pair<OpenCard, ByteArray>? = null
                var firstJsonCard: OpenCard? = null
                var firstWorldbook: OpenLorebook? = null
                var firstFallbackPngBytes: ByteArray? = null
                var firstNonPngCoverEntry: ZipEntry? = null

                for (entry in sortedEntries) {
                    val lower = entry.name.lowercase()
                    when {
                        lower.endsWith(".png") -> {
                            if (firstPngCard != null) continue
                            val (bytes, readCount) = readZipEntryBounded(
                                zf = zf,
                                entry = entry,
                                maxBytes = limits.maxCoverBytes,
                                currentTotalDecompressed = totalDecompressed,
                                limits = limits,
                            )
                            totalDecompressed += readCount
                            val read = PngCardCodec.read(bytes)
                            if (read is PngCardReadResult.Success) {
                                val card = runCatching { decodeOpenCard(read.jsonText) }.getOrNull()
                                if (card != null) {
                                    firstPngCard = card to bytes
                                    firstFallbackPngBytes = null
                                    continue
                                }
                            }
                            if (firstFallbackPngBytes == null && isPngMagic(bytes)) {
                                firstFallbackPngBytes = bytes
                            }
                        }

                        lower.endsWith(".json") -> {
                            if (firstJsonCard != null && firstWorldbook != null) continue
                            val (bytes, readCount) = readZipEntryBounded(
                                zf = zf,
                                entry = entry,
                                maxBytes = limits.maxTextJsonBytes,
                                currentTotalDecompressed = totalDecompressed,
                                limits = limits,
                            )
                            totalDecompressed += readCount
                            val trimmed = CharsetDetector.decode(bytes).text.trim().removePrefix("\uFEFF")
                            if (!trimmed.startsWith("{")) continue
                            val root = runCatching { lenientJson.parseToJsonElement(trimmed) }.getOrNull() as? JsonObject
                                ?: continue
                            if (isCharacterCardJson(root) && firstJsonCard == null) {
                                firstJsonCard = runCatching { decodeOpenCard(trimmed, root) }.getOrNull()
                            } else if (isStandaloneWorldbookJson(root) && firstWorldbook == null) {
                                firstWorldbook = runCatching { decodeOpenLorebook(trimmed, root) }.getOrNull()
                            }
                        }

                        lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".webp") -> {
                            if (firstNonPngCoverEntry == null) {
                                firstNonPngCoverEntry = entry
                            }
                        }
                    }
                }

                when {
                    firstPngCard != null -> {
                        val (card, pngBytes) = firstPngCard
                        val cardBook = card.characterBook?.takeIf { it.entries.isNotEmpty() }
                        val effectiveLorebook = cardBook ?: firstWorldbook ?: card.characterBook
                        CardParseOutcome.Card(
                            buildParsedCard(
                                card = card,
                                lorebook = effectiveLorebook,
                                extraScriptSections = emptyList(),
                                coverBytes = pngBytes,
                                sourceKind = CardSourceKind.ZIP,
                            ),
                        )
                    }

                    firstJsonCard != null -> {
                        val card = firstJsonCard
                        val cardBook = card.characterBook?.takeIf { it.entries.isNotEmpty() }
                        val effectiveLorebook = cardBook ?: firstWorldbook ?: card.characterBook
                        val coverBytes = firstFallbackPngBytes ?: firstNonPngCoverEntry?.let { entry ->
                            val (bytes, _) = readZipEntryBounded(
                                zf = zf,
                                entry = entry,
                                maxBytes = limits.maxCoverBytes,
                                currentTotalDecompressed = totalDecompressed,
                                limits = limits,
                            )
                            bytes.takeIf { isPngMagic(it) || isJpegMagic(it) || isWebpMagic(it) }
                        }
                        CardParseOutcome.Card(
                            buildParsedCard(
                                card = card,
                                lorebook = effectiveLorebook,
                                extraScriptSections = emptyList(),
                                coverBytes = coverBytes,
                                sourceKind = CardSourceKind.ZIP,
                            ),
                        )
                    }

                    firstWorldbook != null -> {
                        val sections = buildStandaloneWorldbookSections(firstWorldbook)
                        if (sections.isEmpty()) {
                            CardParseOutcome.Error(CardPackCopy.WORLDBOOK_EMPTY_ERROR)
                        } else {
                            CardParseOutcome.StandaloneWorldbook(
                                lorebook = firstWorldbook,
                                title = sanitizeInlineText(firstWorldbook.name).ifEmpty { "世界书" },
                                sections = sections,
                            )
                        }
                    }

                    else -> CardParseOutcome.Error(CardPackCopy.INVALID_ZIP_PACK_ERROR)
                }
            }
        } catch (_: ZipPackException) {
            CardParseOutcome.Error(CardPackCopy.INVALID_ZIP_PACK_ERROR)
        } catch (_: Throwable) {
            CardParseOutcome.Error(CardPackCopy.INVALID_ZIP_PACK_ERROR)
        }
    }

    /**
     * 解析文本是否是标准角色卡 JSON（V1/V2/V3/OpenCard）或独立世界书 JSON。
     * 若既不是角色卡也不是世界书，返回 `null` 以便调用方继续按普通 JSON / 聊天记录处理。
     */
    fun parseJsonTextOrNull(rawText: String): CardParseOutcome? {
        val trimmed = rawText.trim().removePrefix("\uFEFF")
        if (!trimmed.startsWith("{")) return null
        val root = runCatching { lenientJson.parseToJsonElement(trimmed) }.getOrNull() as? JsonObject
            ?: return null

        return when {
            isCharacterCardJson(root) -> {
                val card = runCatching { decodeOpenCard(trimmed, root) }.getOrNull() ?: return null
                CardParseOutcome.Card(
                    buildParsedCard(
                        card = card,
                        lorebook = card.characterBook,
                        extraScriptSections = emptyList(),
                        coverBytes = null,
                        sourceKind = CardSourceKind.JSON,
                    ),
                )
            }

            isStandaloneWorldbookJson(root) -> {
                val lorebook = runCatching { decodeOpenLorebook(trimmed, root) }.getOrNull() ?: return null
                val sections = buildStandaloneWorldbookSections(lorebook)
                if (sections.isEmpty()) {
                    CardParseOutcome.Error(CardPackCopy.WORLDBOOK_EMPTY_ERROR)
                } else {
                    CardParseOutcome.StandaloneWorldbook(
                        lorebook = lorebook,
                        title = sanitizeInlineText(lorebook.name).ifEmpty { "世界书" },
                        sections = sections,
                    )
                }
            }

            else -> null
        }
    }

    fun buildParsedCard(
        card: OpenCard,
        lorebook: OpenLorebook?,
        extraScriptSections: List<CardWorldbookSection>,
        coverBytes: ByteArray?,
        sourceKind: CardSourceKind,
    ): ParsedCharacterCard {
        // 依据：-2 —— 在提取显示/宏参数前统一清洗 HTML/脚本与控制字符
        val charName = sanitizeInlineText(card.name).ifEmpty { "未命名角色" }
        val nickname = card.nickname?.let { sanitizeInlineText(it) }?.takeIf { it.isNotEmpty() }

        fun clean(raw: String): String =
            if (raw.isBlank()) {
                ""
            } else {
                stripControlCharsPreservingNewlines(
                    CardSanitizer.prepareForPrompt(
                        text = raw,
                        charName = charName,
                        userName = "你",
                        nickname = nickname,
                        stripLeadingDecorators = true,
                    ),
                )
            }

        val personaParts = mutableListOf<String>()
        val desc = clean(card.description)
        val personality = clean(card.personality)
        val scenario = clean(card.scenario)
        val mesExample = clean(card.mesExample)

        if (desc.isNotEmpty()) personaParts += desc
        if (personality.isNotEmpty()) {
            personaParts += if (personaParts.isEmpty()) personality else "性格：\n$personality"
        }
        if (scenario.isNotEmpty()) {
            personaParts += "场景与背景：\n$scenario"
        }
        if (mesExample.isNotEmpty()) {
            personaParts += "对话示例：\n$mesExample"
        }

        val personaBuilder = StringBuilder(personaParts.joinToString("\n\n"))
        val overflowSections = mutableListOf<CardWorldbookSection>()
        val onDemandSections = mutableListOf<CardWorldbookSection>()

        val entries = lorebook?.entries.orEmpty()
        val constantEntries = entries
            .filter { it.enabled && it.constant }
            .sortedBy { it.insertionOrder }
        val onDemandEntries = entries
            .filter { it.enabled && !it.constant }
            .sortedBy { it.insertionOrder }

        var overflowed = false
        for (entry in constantEntries) {
            val cleaned = clean(entry.content)
            if (cleaned.isEmpty()) continue
            val entryTitle = entryDisplayTitle(entry, fallback = "世界观设定")
            val block = "[$entryTitle]\n$cleaned"
            val sep = if (personaBuilder.isNotEmpty()) "\n\n" else ""
            if (personaBuilder.length + sep.length + block.length <= MAX_STATIC_PERSONA_CHARS) {
                personaBuilder.append(sep).append(block)
            } else {
                overflowed = true
                overflowSections += toWorldbookSection(entry, cleaned, fallbackTitle = "世界观设定")
            }
        }

        for (entry in onDemandEntries) {
            val cleaned = clean(entry.content)
            if (cleaned.isEmpty()) continue
            onDemandSections += toWorldbookSection(entry, cleaned, fallbackTitle = "补充设定")
        }

        val allLibrarySections = overflowSections + onDemandSections + extraScriptSections

        val extraRulesParts = listOf(clean(card.systemPrompt), clean(card.postHistoryInstructions))
            .filter { it.isNotEmpty() }
        val extraRulesText = extraRulesParts.joinToString("\n\n")

        val greetings = buildList {
            val first = clean(card.firstMes)
            if (first.isNotEmpty()) add(first)
            card.alternateGreetings.forEach { alt ->
                val cleanedAlt = clean(alt)
                if (cleanedAlt.isNotEmpty() && cleanedAlt !in this) {
                    add(cleanedAlt)
                }
            }
        }

        val rawCreatorNotes = card.creatorNotes.trim().ifEmpty {
            card.creatorNotesMultilingual.values.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        }
        val creatorNotes = if (rawCreatorNotes.isEmpty()) "" else clean(rawCreatorNotes)

        val normalizedJson = CardNormalizer.encodeCardJson(
            if (lorebook != null && (card.characterBook == null || card.characterBook!!.entries.isEmpty())) {
                card.copy(characterBook = lorebook)
            } else {
                card
            },
        )

        val rawWorldbookTitle = lorebook?.name?.let { sanitizeInlineText(it) }.orEmpty()
        val worldbookTitle = rawWorldbookTitle.ifEmpty { "${charName} · 世界书" }

        return ParsedCharacterCard(
            sourceKind = sourceKind,
            sourceType = sourceKind.sourceType,
            name = charName,
            basePersona = personaBuilder.toString().trim(),
            extraRulesText = extraRulesText,
            hasExtraRules = extraRulesText.isNotEmpty(),
            firstGreeting = greetings.firstOrNull().orEmpty(),
            alternateGreetings = greetings,
            creatorNotes = creatorNotes,
            normalizedCardJson = normalizedJson,
            coverBytes = coverBytes,
            librarySections = allLibrarySections,
            overflowedToLibrary = overflowed,
            worldbookTitle = worldbookTitle,
        )
    }

    /**
     * 把静态人设与用户选择启用的额外扮演规则合并（绝不覆盖静态人设；若超 40,000 字也不静默裁剪核心设定）。
     */
    fun mergePersonaWithExtraRules(
        basePersona: String,
        extraRulesText: String,
        applyExtraRules: Boolean,
    ): String {
        val base = basePersona.trim()
        val extra = extraRulesText.trim()
        if (!applyExtraRules || extra.isEmpty()) return base
        return if (base.isEmpty()) extra else "$base\n\n[扮演规则]\n$extra"
    }

    /**
     * 从存储的 `CharacterEntity.rawImported` 解析出备用开场白列表（供单聊未开聊前原地切换）。
     */
    fun extractGreetingsFromRawImported(
        rawImported: String?,
        charName: String,
        userName: String?,
    ): List<String> {
        val raw = rawImported?.trim().orEmpty()
        if (!raw.startsWith("{")) return emptyList()
        val root = runCatching { lenientJson.parseToJsonElement(raw) }.getOrNull() as? JsonObject
            ?: return emptyList()
        if (!isCharacterCardJson(root)) return emptyList()
        val card = runCatching { decodeOpenCard(raw, root) }.getOrNull() ?: return emptyList()
        val effectiveUser = sanitizeInlineText(userName.orEmpty()).ifEmpty { "你" }
        val effectiveChar = sanitizeInlineText(charName)
            .ifEmpty { sanitizeInlineText(card.name) }
            .ifEmpty { "TA" }
        val nickname = card.nickname?.let { sanitizeInlineText(it) }?.takeIf { it.isNotEmpty() }

        return buildList {
            val candidates = listOf(card.firstMes) + card.alternateGreetings
            for (item in candidates) {
                if (item.isBlank()) continue
                val cleaned = stripControlCharsPreservingNewlines(
                    CardSanitizer.prepareForPrompt(
                        text = item,
                        charName = effectiveChar,
                        userName = effectiveUser,
                        nickname = nickname,
                        stripLeadingDecorators = true,
                    ),
                )
                if (cleaned.isNotEmpty() && cleaned !in this) {
                    add(cleaned)
                }
            }
        }
    }

    /**
     * 从存储的 `CharacterEntity.rawImported` 尝试还原规范化 `OpenCard`（仅限角色卡来源使用）。
     */
    fun decodeStoredCardOrNull(rawImported: String?): OpenCard? {
        val raw = rawImported?.trim().orEmpty()
        if (!raw.startsWith("{")) return null
        val root = runCatching { lenientJson.parseToJsonElement(raw) }.getOrNull() as? JsonObject
            ?: return null
        if (!isCharacterCardJson(root)) return null
        return runCatching { decodeOpenCard(raw, root) }.getOrNull()
    }

    private fun buildStandaloneWorldbookSections(lorebook: OpenLorebook): List<CardWorldbookSection> =
        lorebook.entries
            .filter { it.enabled }
            .sortedBy { it.insertionOrder }
            .mapNotNull { entry ->
                val cleaned = stripControlCharsPreservingNewlines(
                    CardSanitizer.prepareForPrompt(
                        text = entry.content,
                        charName = "TA",
                        userName = "你",
                        stripLeadingDecorators = true,
                    ),
                )
                if (cleaned.isBlank()) null else toWorldbookSection(entry, cleaned, fallbackTitle = "世界书条目")
            }

    private fun toWorldbookSection(
        entry: OpenLorebookEntry,
        cleanedContent: String,
        fallbackTitle: String,
    ): CardWorldbookSection {
        val title = entryDisplayTitle(entry, fallbackTitle)
        val keys = (entry.keys + entry.secondaryKeys)
            .map { sanitizeInlineText(it) }
            .filter { it.isNotEmpty() }
            .distinct()
        val content = if (keys.isNotEmpty()) {
            "[${keys.joinToString(" / ")}]\n$cleanedContent"
        } else {
            cleanedContent
        }
        return CardWorldbookSection(title = title, content = content)
    }

    private fun entryDisplayTitle(entry: OpenLorebookEntry, fallback: String): String =
        sanitizeInlineText(entry.comment)
            .ifEmpty { sanitizeInlineText(entry.name) }
            .ifEmpty { sanitizeInlineText(entry.keys.firstOrNull().orEmpty()) }
            .ifEmpty { fallback }

    private fun buildScriptSectionsFromUnpacked(
        metaChunks: List<cc.pulsez.cardpack.OpenScriptChunkMeta>,
        chunkBytes: Map<String, ByteArray>,
        charName: String = "TA",
        nickname: String? = null,
    ): List<CardWorldbookSection> {
        if (chunkBytes.isEmpty()) return emptyList()
        val orderedPaths = if (metaChunks.isNotEmpty()) {
            metaChunks.map { it.path }
        } else {
            chunkBytes.keys.sorted()
        }
        val titleByPath = metaChunks.associate { it.path to it.title }
        return orderedPaths.mapIndexedNotNull { idx, path ->
            val raw = chunkBytes[path] ?: return@mapIndexedNotNull null
            val rawText = raw.toString(StandardCharsets.UTF_8)
            if (rawText.isBlank()) return@mapIndexedNotNull null
            val text = stripControlCharsPreservingNewlines(
                CardSanitizer.prepareForPrompt(
                    text = rawText,
                    charName = charName,
                    userName = "你",
                    nickname = nickname,
                    stripLeadingDecorators = true,
                ),
            )
            if (text.isEmpty()) return@mapIndexedNotNull null
            val title = titleByPath[path]?.let { sanitizeInlineText(it) }?.takeIf { it.isNotEmpty() }
                ?: "附带剧本 ${idx + 1}"
            CardWorldbookSection(title = title, content = text)
        }
    }

    private fun decodeOpenCard(jsonText: String, root: JsonObject? = null): OpenCard {
        val obj = root ?: (lenientJson.parseToJsonElement(jsonText) as JsonObject)
        val hasOpenEnvelope = !obj.containsKey("spec") &&
            (obj.containsKey("compat") || obj.containsKey("rawExtras"))
        return if (hasOpenEnvelope) {
            CardNormalizer.decodeCardJson(jsonText)
        } else {
            CardNormalizer.parseCard(jsonText)
        }
    }

    private fun decodeOpenLorebook(jsonText: String, root: JsonObject): OpenLorebook {
        val hasOpenEnvelope = root.containsKey("compat") || root.containsKey("rawExtras")
        val entriesIsArray = root["entries"] is JsonArray
        return if (hasOpenEnvelope && entriesIsArray && !root.containsKey("spec")) {
            CardNormalizer.decodeLorebookJson(jsonText)
        } else {
            CardNormalizer.parseLorebook(jsonText)
        }
    }

    private fun isCharacterCardJson(root: JsonObject): Boolean {
        val spec = root["spec"]?.jsonPrimitiveOrNull()?.lowercase().orEmpty()
        if (spec.startsWith("chara_card_")) return true
        val compatSpec = (root["compat"] as? JsonObject)?.get("spec")?.jsonPrimitiveOrNull()?.lowercase().orEmpty()
        if (compatSpec.startsWith("chara_card_")) return true
        val dataObj = root["data"] as? JsonObject
        if (dataObj != null && (dataObj.containsKey("first_mes") || dataObj.containsKey("personality") || dataObj.containsKey("description"))) {
            return true
        }
        return root.containsKey("first_mes") ||
            root.containsKey("first_message") ||
            root.containsKey("personality") ||
            root.containsKey("mes_example") ||
            root.containsKey("alternate_greetings") ||
            root.containsKey("character_book") ||
            root.containsKey("system_prompt")
    }

    private fun isStandaloneWorldbookJson(root: JsonObject): Boolean {
        val spec = root["spec"]?.jsonPrimitiveOrNull()?.lowercase().orEmpty()
        if (spec == CardNormalizer.SPEC_LOREBOOK_V3 || spec == CardNormalizer.SPEC_ST_WORLD_INFO) {
            return true
        }
        val compatSpec = (root["compat"] as? JsonObject)?.get("spec")?.jsonPrimitiveOrNull()?.lowercase().orEmpty()
        if (compatSpec == CardNormalizer.SPEC_LOREBOOK_V3 || compatSpec == CardNormalizer.SPEC_ST_WORLD_INFO) {
            return true
        }
        return root.containsKey("entries") && !isCharacterCardJson(root)
    }

    private fun JsonElement.jsonPrimitiveOrNull(): String? =
        runCatching { this.jsonPrimitive.contentOrNull }.getOrNull()

    fun isBinaryCardMagic(header: ByteArray): Boolean =
        isZipMagic(header) || isPngMagic(header) || isJpegMagic(header) || isWebpMagic(header)

    private fun isPngMagic(bytes: ByteArray): Boolean =
        bytes.size >= PNG_MAGIC.size && PNG_MAGIC.indices.all { bytes[it] == PNG_MAGIC[it] }

    private fun isZipMagic(bytes: ByteArray): Boolean =
        bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
            ((bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()) ||
                (bytes[2] == 0x05.toByte() && bytes[3] == 0x06.toByte()) ||
                (bytes[2] == 0x07.toByte() && bytes[3] == 0x08.toByte()))

    private fun isJpegMagic(bytes: ByteArray): Boolean =
        bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()

    private fun isWebpMagic(bytes: ByteArray): Boolean =
        bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()

    private fun queryDisplayName(resolver: ContentResolver, uri: Uri): String? =
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && !cursor.isNull(idx)) cursor.getString(idx) else null
                } else {
                    null
                }
            }
        }.getOrNull()

    private fun readHeaderBytes(resolver: ContentResolver, uri: Uri, count: Int): ByteArray? =
        runCatching {
            resolver.openInputStream(uri)?.use { input ->
                val buf = ByteArray(count)
                var total = 0
                while (total < count) {
                    val r = input.read(buf, total, count - total)
                    if (r <= 0) break
                    total += r
                }
                buf.copyOf(total)
            }
        }.getOrNull()

    private fun readBoundedBytes(resolver: ContentResolver, uri: Uri, maxBytes: Int): ByteArray? =
        runCatching {
            resolver.openInputStream(uri)?.use { input ->
                readBoundedStream(input, maxBytes)
            }
        }.getOrNull()

    private fun readBoundedStream(input: InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read < 0) break
            if (read == 0) continue
            if (total + read > maxBytes) return null
            out.write(buf, 0, read)
            total += read
        }
        return out.toByteArray()
    }

    private fun copyBoundedToFile(
        resolver: ContentResolver,
        uri: Uri,
        dest: File,
        maxBytes: Long,
    ): Boolean = runCatching {
        resolver.openInputStream(uri)?.use { input ->
            FileOutputStream(dest).use { output ->
                val buf = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    if (read == 0) continue
                    if (total + read > maxBytes) return@runCatching false
                    output.write(buf, 0, read)
                    total += read
                }
                total > 0L
            }
        } ?: false
    }.getOrDefault(false)

    private fun sanitizeInlineText(raw: String): String {
        if (raw.isBlank()) return ""
        val noScripts = CardSanitizer.sanitizeHtmlAndScripts(raw)
        return buildString(noScripts.length) {
            var prevSpace = false
            for (ch in noScripts) {
                when {
                    ch == '\r' || ch == '\n' || ch == '\t' -> {
                        if (isNotEmpty() && !prevSpace) {
                            append(' ')
                            prevSpace = true
                        }
                    }

                    ch.isISOControl() -> Unit

                    ch.isWhitespace() -> {
                        if (isNotEmpty() && !prevSpace) {
                            append(' ')
                            prevSpace = true
                        }
                    }

                    else -> {
                        append(ch)
                        prevSpace = false
                    }
                }
            }
        }.trim()
    }

    private fun stripControlCharsPreservingNewlines(raw: String): String {
        if (raw.isEmpty()) return raw
        val normalized = raw.replace("\r\n", "\n").replace('\r', '\n')
        return buildString(normalized.length) {
            for (ch in normalized) {
                if (ch == '\n' || ch == '\t' || !ch.isISOControl()) {
                    append(ch)
                }
            }
        }.trim()
    }

    private fun isIgnoredArchiveMetadataEntry(entryName: String): Boolean {
        if (entryName.startsWith("__MACOSX/")) return true
        val fileName = entryName.substringAfterLast('/')
        return fileName == ".DS_Store" || fileName.startsWith("._")
    }

    private fun readZipEntryBounded(
        zf: ZipFile,
        entry: ZipEntry,
        maxBytes: Long,
        currentTotalDecompressed: Long,
        limits: ZipPackLimits,
    ): Pair<ByteArray, Long> {
        val declared = entry.size
        val compressed = entry.compressedSize
        if (declared > maxBytes) {
            throw ZipPackException(
                ZipPackError.SIZE_LIMIT_EXCEEDED,
                "Entry ${entry.name} declared size exceeds $maxBytes bytes",
            )
        }
        if (declared > 0 && exceedsRatio(declared, compressed, limits.maxCompressionRatio)) {
            throw ZipPackException(
                ZipPackError.SIZE_LIMIT_EXCEEDED,
                "Entry ${entry.name} compression ratio exceeds ${limits.maxCompressionRatio}:1",
            )
        }

        val out = ByteArrayOutputStream()
        val crc = CRC32()
        val buf = ByteArray(16 * 1024)
        var readForEntry = 0L
        val stream = zf.getInputStream(entry)
            ?: throw ZipPackException(ZipPackError.CORRUPTED_DATA, "Cannot open ${entry.name}")
        stream.use { ins ->
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                if (n == 0) continue
                readForEntry += n
                if (readForEntry > maxBytes) {
                    throw ZipPackException(
                        ZipPackError.SIZE_LIMIT_EXCEEDED,
                        "Entry ${entry.name} exceeds $maxBytes bytes",
                    )
                }
                if (currentTotalDecompressed + readForEntry > limits.maxTotalDecompressedBytes) {
                    throw ZipPackException(
                        ZipPackError.SIZE_LIMIT_EXCEEDED,
                        "Total decompressed bytes exceed ${limits.maxTotalDecompressedBytes}",
                    )
                }
                if (exceedsRatio(readForEntry, compressed, limits.maxCompressionRatio)) {
                    throw ZipPackException(
                        ZipPackError.SIZE_LIMIT_EXCEEDED,
                        "Entry ${entry.name} compression ratio exceeds ${limits.maxCompressionRatio}:1",
                    )
                }
                out.write(buf, 0, n)
                crc.update(buf, 0, n)
            }
        }
        if (declared >= 0 && readForEntry != declared) {
            throw ZipPackException(
                ZipPackError.CORRUPTED_DATA,
                "Entry ${entry.name} declared size mismatch",
            )
        }
        if (entry.crc >= 0 && crc.value != entry.crc) {
            throw ZipPackException(
                ZipPackError.CORRUPTED_DATA,
                "Entry ${entry.name} CRC32 mismatch",
            )
        }
        return out.toByteArray() to readForEntry
    }

    private fun exceedsRatio(actual: Long, compressed: Long, maxRatio: Long): Boolean {
        if (actual <= 0L || compressed <= 0L || maxRatio <= 0L) return false
        if (compressed > Long.MAX_VALUE / maxRatio) return false
        return actual > compressed * maxRatio
    }
}
