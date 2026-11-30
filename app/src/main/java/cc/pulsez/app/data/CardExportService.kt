package cc.pulsez.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.content.FileProvider
import cc.pulsez.app.BuildConfig
import cc.pulsez.app.data.attachments.AttachmentStore
import cc.pulsez.app.data.db.ScriptDocEntity
import cc.pulsez.app.data.db.ScriptRetrievalMode
import cc.pulsez.app.importer.CardImportParser
import cc.pulsez.app.importer.CardSourceTypes
import cc.pulsez.app.script.ScriptSectionDraft
import cc.pulsez.app.ui.copy.CardPackCopy
import cc.pulsez.cardpack.OpenCard
import cc.pulsez.cardpack.OpenLorebook
import cc.pulsez.cardpack.OpenLorebookEntry
import cc.pulsez.cardpack.OpenRoleCoverAsset
import cc.pulsez.cardpack.OpenRoleScriptChunkWriter
import cc.pulsez.cardpack.OpenRoleScriptPack
import cc.pulsez.cardpack.PngCardCodec
import cc.pulsez.cardpack.ZipCardPackCodec
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

/**
 * 严格物理白名单输入模型（v0.9.0）。
 *
 * 物理隔离红线：本类及 [CardExportService] **绝不接收或读取** `PulsezDatabase`、`MessageDao`、
 * `MemoryDao`、`SecretStore`、`SettingsStore`、`CharacterEntity.userName` 或 `CharacterEntity.sourceRef`。
 */
data class CardExportInput(
    val characterName: String,
    val persona: String,
    val greeting: String?,
    val sourceType: String,
    val rawImported: String?,
    val avatarUri: String?,
    val scriptDoc: ScriptDocEntity?,
    val scriptSections: List<ScriptSectionDraft>,
)

sealed interface CardExportOutcome {
    data class Success(
        val fileName: String,
        val shareUri: Uri? = null,
        val file: File? = null,
    ) : CardExportOutcome

    data class Error(val message: String) : CardExportOutcome
}

/**
 * 角色一键导出服务（v0.9.0）：
 * - 裸 `.zip` 开放角色包（`ZipCardPackCodec.pack(..., privacyScrubbed = true)`）；
 * - 兼容导出通用酒馆 `.png` 角色卡（需存在封面原图，动态转为 PNG 后写入 `ccv3` + `chara`）；
 * - 兼容导出独立世界书 `.json`（`OpenLorebook.toSillyTavernWorldInfoJson`）。
 */
class CardExportService(
    private val cacheDirProvider: () -> File,
    private val attachmentStoreProvider: () -> AttachmentStore? = { AttachmentStore.installedOrNull() },
    private val fileProviderAuthority: String = "${BuildConfig.APPLICATION_ID}.fileprovider",
) {

    fun defaultZipFileName(characterName: String): String =
        safeFileName(characterName, fallbackBase = "character", ext = "zip")

    fun defaultPngFileName(characterName: String): String =
        safeFileName(characterName, fallbackBase = "character", ext = "png")

    fun defaultWorldbookFileName(characterName: String): String =
        safeFileName("${characterName.ifBlank { "character" }}-worldbook", fallbackBase = "worldbook", ext = "json")

    fun canExportPng(input: CardExportInput): Boolean =
        resolveCoverFile(input.avatarUri) != null

    fun canExportWorldbook(input: CardExportInput): Boolean =
        resolveLorebook(input) != null

    /**
     * 导出裸 `.zip` 开放角色包到指定输出流（SAF `CreateDocument` 等场景）。
     */
    fun exportOpenRoleZip(input: CardExportInput, output: OutputStream): CardExportOutcome =
        runCatching {
            val (card, lorebook, scripts) = buildExportPayloads(input)
            val cover = loadCoverAsset(input.avatarUri)
            ZipCardPackCodec.pack(
                output = output,
                card = card,
                lorebook = lorebook,
                scripts = scripts,
                cover = cover,
                privacyScrubbed = true,
            )
            CardExportOutcome.Success(fileName = defaultZipFileName(input.characterName))
        }.getOrElse {
            CardExportOutcome.Error(CardPackCopy.EXPORT_FAILED)
        }

    /**
     * 导出裸 `.zip` 开放角色包到 `cacheDir/export/` 并返回 `FileProvider` Uri 供分享。
     */
    fun exportOpenRoleZipToShareCache(
        context: Context,
        input: CardExportInput,
        customFileName: String? = null,
    ): CardExportOutcome {
        val fileName = safeFileName(
            customFileName ?: input.characterName,
            fallbackBase = "character",
            ext = "zip",
        )
        return writeShareFile(context, fileName) { out ->
            exportOpenRoleZip(input, out)
        }
    }

    /**
     * 兼容导出通用酒馆 `.png` 角色卡（需存在本地原图）。
     */
    fun exportTavernPng(input: CardExportInput, output: OutputStream): CardExportOutcome {
        val coverFile = resolveCoverFile(input.avatarUri)
            ?: return CardExportOutcome.Error(CardPackCopy.EXPORT_PNG_UNAVAILABLE)

        return runCatching {
            val rawBytes = coverFile.readBytes()
            val bitmap = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)
                ?: return CardExportOutcome.Error(CardPackCopy.EXPORT_PNG_UNAVAILABLE)
            val pngBytes = ByteArrayOutputStream().use { pngOut ->
                try {
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, pngOut)) {
                        return CardExportOutcome.Error(CardPackCopy.EXPORT_FAILED)
                    }
                    pngOut.toByteArray()
                } finally {
                    bitmap.recycle()
                }
            }
            val (card, lorebook, _) = buildExportPayloads(input)
            val v2Json = card.toTavernV2Json(lorebook = lorebook, prettyPrint = false)
            val v3Json = card.toTavernV3Json(lorebook = lorebook, prettyPrint = false)
            PngCardCodec.write(
                pngInput = ByteArrayInputStream(pngBytes),
                output = output,
                charaJson = v2Json,
                ccv3Json = v3Json,
            )
            CardExportOutcome.Success(fileName = defaultPngFileName(input.characterName))
        }.getOrElse {
            CardExportOutcome.Error(CardPackCopy.EXPORT_FAILED)
        }
    }

    fun exportTavernPngToShareCache(
        context: Context,
        input: CardExportInput,
        customFileName: String? = null,
    ): CardExportOutcome {
        if (!canExportPng(input)) {
            return CardExportOutcome.Error(CardPackCopy.EXPORT_PNG_UNAVAILABLE)
        }
        val fileName = safeFileName(
            customFileName ?: input.characterName,
            fallbackBase = "character",
            ext = "png",
        )
        return writeShareFile(context, fileName) { out ->
            exportTavernPng(input, out)
        }
    }

    /**
     * 兼容导出独立世界书 `.json`（SillyTavern World Info 格式）。
     */
    fun exportWorldbookJson(input: CardExportInput, output: OutputStream): CardExportOutcome {
        val lorebook = resolveLorebook(input)
            ?: return CardExportOutcome.Error(CardPackCopy.EXPORT_WORLDBOOK_UNAVAILABLE)
        return runCatching {
            val json = lorebook.toSillyTavernWorldInfoJson(prettyPrint = true)
            output.write(json.toByteArray(StandardCharsets.UTF_8))
            output.flush()
            CardExportOutcome.Success(fileName = defaultWorldbookFileName(input.characterName))
        }.getOrElse {
            CardExportOutcome.Error(CardPackCopy.EXPORT_FAILED)
        }
    }

    fun exportWorldbookJsonToShareCache(
        context: Context,
        input: CardExportInput,
        customFileName: String? = null,
    ): CardExportOutcome {
        if (!canExportWorldbook(input)) {
            return CardExportOutcome.Error(CardPackCopy.EXPORT_WORLDBOOK_UNAVAILABLE)
        }
        val fileName = safeFileName(
            customFileName ?: "${input.characterName.ifBlank { "character" }}-worldbook",
            fallbackBase = "worldbook",
            ext = "json",
        )
        return writeShareFile(context, fileName) { out ->
            exportWorldbookJson(input, out)
        }
    }

    private fun writeShareFile(
        context: Context,
        fileName: String,
        writer: (OutputStream) -> CardExportOutcome,
    ): CardExportOutcome {
        val exportDir = File(cacheDirProvider(), EXPORT_CACHE_DIR_NAME)
        if (!exportDir.isDirectory && !exportDir.mkdirs()) {
            return CardExportOutcome.Error(CardPackCopy.EXPORT_FAILED)
        }
        val destFile = File(exportDir, fileName)
        val outcome = runCatching {
            FileOutputStream(destFile).use { out ->
                writer(out)
            }
        }.getOrElse {
            runCatching { destFile.delete() }
            return CardExportOutcome.Error(CardPackCopy.EXPORT_FAILED)
        }

        return when (outcome) {
            is CardExportOutcome.Error -> {
                runCatching { destFile.delete() }
                outcome
            }

            is CardExportOutcome.Success -> {
                val shareUri = runCatching {
                    FileProvider.getUriForFile(context, fileProviderAuthority, destFile)
                }.getOrNull()
                CardExportOutcome.Success(
                    fileName = fileName,
                    shareUri = shareUri,
                    file = destFile,
                )
            }
        }
    }

    private data class ExportPayloads(
        val card: OpenCard,
        val lorebook: OpenLorebook?,
        val scripts: OpenRoleScriptPack?,
    )

    private fun buildExportPayloads(input: CardExportInput): ExportPayloads {
        val safeName = input.characterName.trim().ifEmpty { "未命名角色" }
        val safeGreeting = input.greeting?.trim().orEmpty()
        // 仅当来源是角色卡时才尝试从 rawImported 还原卡片元信息；
        // 普通文本/聊天记录来源的 rawImported 绝对不读取，避免泄露用户历史原文。
        val decodedCard = if (input.sourceType in CardSourceTypes.ALL) {
            CardImportParser.decodeStoredCardOrNull(input.rawImported)
        } else {
            null
        }

        val lorebook = resolveLorebook(input, decodedCard)
        val openCard = if (decodedCard != null) {
            decodedCard.copy(
                name = safeName,
                firstMes = if (safeGreeting.isNotEmpty()) safeGreeting else decodedCard.firstMes,
                characterBook = lorebook ?: decodedCard.characterBook,
            )
        } else {
            OpenCard(
                name = safeName,
                description = input.persona.trim(),
                firstMes = safeGreeting,
                characterBook = lorebook,
            )
        }

        val scripts = if (input.scriptDoc != null &&
            input.scriptSections.isNotEmpty() &&
            input.scriptDoc.retrievalMode != ScriptRetrievalMode.LIBRARY
        ) {
            OpenRoleScriptPack(
                title = input.scriptDoc.title,
                retrievalMode = input.scriptDoc.retrievalMode,
                aiRoleMode = input.scriptDoc.aiRoleMode,
                chunks = input.scriptSections.mapIndexed { index, sec ->
                    OpenRoleScriptChunkWriter.fromText(
                        fileName = String.format("%03d.txt", index + 1),
                        title = sec.title,
                        text = sec.content,
                    )
                },
            )
        } else {
            null
        }

        return ExportPayloads(card = openCard, lorebook = lorebook, scripts = scripts)
    }

    private fun resolveLorebook(
        input: CardExportInput,
        decodedCard: OpenCard? = if (input.sourceType in CardSourceTypes.ALL) {
            CardImportParser.decodeStoredCardOrNull(input.rawImported)
        } else {
            null
        },
    ): OpenLorebook? {
        val fromCard = decodedCard?.characterBook?.takeIf { it.entries.isNotEmpty() }
        if (fromCard != null) return fromCard
        if (input.scriptDoc != null &&
            input.scriptDoc.retrievalMode == ScriptRetrievalMode.LIBRARY &&
            input.scriptSections.isNotEmpty()
        ) {
            return OpenLorebook(
                name = input.scriptDoc.title,
                entries = input.scriptSections.mapIndexed { index, sec ->
                    OpenLorebookEntry(
                        name = sec.title,
                        comment = sec.title,
                        content = sec.content,
                        enabled = true,
                        constant = false,
                        insertionOrder = index,
                    )
                },
            )
        }
        return null
    }

    private fun resolveCoverFile(avatarUri: String?): File? {
        val rel = avatarUri?.trim()?.takeIf { it.isNotEmpty() && !it.contains("://") } ?: return null
        val store = attachmentStoreProvider() ?: return null
        return runCatching { store.path(rel) }.getOrNull()?.takeIf { it.isFile && it.length() > 0L }
    }

    private fun loadCoverAsset(avatarUri: String?): OpenRoleCoverAsset? {
        val file = resolveCoverFile(avatarUri) ?: return null
        return runCatching {
            // 统一解码后重编码为干净 JPEG，剥离原图可能携带的 EXIF / GPS / PNG tEXt 等元数据
            val bitmap = BitmapFactory.decodeFile(file.absolutePath) ?: return@runCatching null
            try {
                ByteArrayOutputStream().use { out ->
                    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)) {
                        return@runCatching null
                    }
                    val cleanBytes = out.toByteArray()
                    if (cleanBytes.isEmpty()) null else OpenRoleCoverAsset(extension = "jpg", bytes = cleanBytes)
                }
            } finally {
                bitmap.recycle()
            }
        }.getOrNull()
    }

    companion object {
        const val EXPORT_CACHE_DIR_NAME = "export"

        fun safeFileName(rawBase: String, fallbackBase: String, ext: String): String {
            val cleaned = rawBase
                .trim()
                .replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1F]"), "_")
                .removeSuffix(".$ext")
                .removeSuffix(".${ext.uppercase()}")
                .trim('.', ' ', '_')
            val base = cleaned.ifEmpty { fallbackBase }.take(64)
            return "$base.$ext"
        }
    }
}
