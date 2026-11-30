@file:OptIn(ExperimentalSerializationApi::class)

package cc.pulsez.cardpack

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Source format compatibility metadata preserved across lossless normalization and round-trip exports.
 */
@Serializable
data class CardCompat(
    /** Source spec identifier: `chara_card_v1`, `chara_card_v2`, `chara_card_v3`, `lorebook_v3`, or `st_world_info`. */
    val spec: String,
    /** Source spec version string, e.g. `"1.0"`, `"2.0"`, `"3.0"`. */
    val specVersion: String? = null,
    /** Original lorebook entries container shape: `"array"` or `"uid_dict"`. */
    val lorebookShape: String? = null,
)

/**
 * Character Card V3 asset descriptor (`SPEC_V3.md`).
 */
@Serializable
data class OpenAsset(
    val type: String,
    val uri: String,
    val name: String = "",
    val ext: String = "",
)

/**
 * Open standard normalized, default-stripped Character Card model.
 *
 * Uses clear human-readable semantic keys (no obfuscated short keys or binary encoding),
 * strips contract defaults / empty strings / empty arrays on serialization, and preserves
 * unknown fields and `extensions` verbatim inside [rawExtras] for 100% lossless round-trip.
 */
@Serializable
data class OpenCard(
    val name: String = "",
    val nickname: String? = null,
    val description: String = "",
    val personality: String = "",
    val scenario: String = "",
    @SerialName("first_mes")
    val firstMes: String = "",
    @SerialName("alternate_greetings")
    val alternateGreetings: List<String> = emptyList(),
    @SerialName("group_only_greetings")
    val groupOnlyGreetings: List<String> = emptyList(),
    @SerialName("mes_example")
    val mesExample: String = "",
    @SerialName("system_prompt")
    val systemPrompt: String = "",
    @SerialName("post_history_instructions")
    val postHistoryInstructions: String = "",
    @SerialName("creator_notes")
    val creatorNotes: String = "",
    @SerialName("creator_notes_multilingual")
    val creatorNotesMultilingual: Map<String, String> = emptyMap(),
    val tags: List<String> = emptyList(),
    val creator: String = "",
    @SerialName("character_version")
    val characterVersion: String = "",
    val source: List<String> = emptyList(),
    val assets: List<OpenAsset> = emptyList(),
    @SerialName("creation_date")
    val creationDate: Long? = null,
    @SerialName("modification_date")
    val modificationDate: Long? = null,
    @SerialName("character_book")
    val characterBook: OpenLorebook? = null,
    val compat: CardCompat? = null,
    val rawExtras: JsonObject? = null,
) {
    /** Reconstructs a Character Card V2 JSON document (`chara_card_v2`). */
    fun toTavernV2Json(
        lorebook: OpenLorebook? = characterBook,
        prettyPrint: Boolean = false,
    ): String = CardNormalizer.toTavernV2Json(this, lorebook, prettyPrint)

    /** Reconstructs a Character Card V3 JSON document (`chara_card_v3`). */
    fun toTavernV3Json(
        lorebook: OpenLorebook? = characterBook,
        prettyPrint: Boolean = false,
    ): String = CardNormalizer.toTavernV3Json(this, lorebook, prettyPrint)
}

/**
 * Normalized Lorebook / World Info container unifying CCv2/V3 array books and SillyTavern UID dictionary books.
 */
@Serializable
data class OpenLorebook(
    val name: String = "",
    val description: String = "",
    @SerialName("scan_depth")
    val scanDepth: Int? = null,
    @SerialName("token_budget")
    val tokenBudget: Int? = null,
    @SerialName("recursive_scanning")
    val recursiveScanning: Boolean = false,
    val entries: List<OpenLorebookEntry> = emptyList(),
    val compat: CardCompat? = null,
    val rawExtras: JsonObject? = null,
) {
    /** Reconstructs a SillyTavern standalone World Info JSON document (`entries` as UID dictionary). */
    fun toSillyTavernWorldInfoJson(prettyPrint: Boolean = false): String =
        CardNormalizer.toSillyTavernWorldInfoJson(this, prettyPrint)
}

/**
 * Normalized Lorebook entry with contract defaults stripped when serialized.
 *
 * Contract defaults:
 * - `enabled = true` (inverse of SillyTavern `disable = false`)
 * - `constant = false`
 * - `selective = true`
 * - `selectiveLogic = 0` (`AND_ANY`)
 * - `insertionOrder = 100`
 * - `position = null` (meaning `"before_char"` / ST `0`)
 * - `depth = 4`
 * - `useRegex = false`
 */
@Serializable
data class OpenLorebookEntry(
    val id: String? = null,
    val keys: List<String> = emptyList(),
    @SerialName("secondary_keys")
    val secondaryKeys: List<String> = emptyList(),
    val content: String = "",
    val comment: String = "",
    val name: String = "",
    val enabled: Boolean = true,
    val constant: Boolean = false,
    val selective: Boolean = true,
    @SerialName("selective_logic")
    val selectiveLogic: Int = 0,
    @SerialName("insertion_order")
    val insertionOrder: Int = 100,
    val priority: Int? = null,
    val position: String? = null,
    val depth: Int = 4,
    @SerialName("scan_depth")
    val scanDepth: Int? = null,
    @SerialName("case_sensitive")
    val caseSensitive: Boolean? = null,
    @SerialName("match_whole_words")
    val matchWholeWords: Boolean? = null,
    @SerialName("use_regex")
    val useRegex: Boolean = false,
    val rawExtras: JsonObject? = null,
)

/**
 * Manifest stored at the root of an Open Role `.zip` package (`manifest.json`).
 *
 * @property privacyScrubbed 表示导出端已排除宿主应用本地私有数据（聊天记录、记忆、用户称呼与密钥），
 *   不代表删除原卡公开扩展字段。
 */
@Serializable
data class OpenRoleManifest(
    val format: String = FORMAT_OPEN_ROLE_ZIP,
    val formatVersion: Int = CURRENT_FORMAT_VERSION,
    val privacyScrubbed: Boolean = true,
    val compat: CardCompat? = null,
    val sha256: Map<String, String> = emptyMap(),
) {
    companion object {
        const val FORMAT_OPEN_ROLE_ZIP = "open-role-zip"
        const val CURRENT_FORMAT_VERSION = 1
    }
}

/**
 * Metadata for a single streamed script chunk inside `scripts/` of an Open Role `.zip` package.
 */
@Serializable
data class OpenScriptChunkMeta(
    val path: String,
    val title: String = "",
    val charCount: Long = 0L,
    val byteSize: Long = 0L,
    val sha256: String = "",
)

/**
 * Index descriptor (`scripts/index.json`) for multi-megabyte script chunks in an Open Role `.zip` package.
 */
@Serializable
data class OpenScriptIndex(
    val title: String = "",
    val retrievalMode: String = "",
    val aiRoleMode: String = "",
    val chunks: List<OpenScriptChunkMeta> = emptyList(),
)
