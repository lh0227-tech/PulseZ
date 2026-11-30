@file:OptIn(ExperimentalSerializationApi::class)

package cc.pulsez.cardpack

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.nio.charset.StandardCharsets

/**
 * Safety limits for character card and lorebook JSON parsing/normalization.
 */
data class CardNormalizerLimits(
    val maxJsonBytes: Int = 4 * 1024 * 1024,
    val maxJsonNestingDepth: Int = 32,
    val maxLorebookEntries: Int = 1_000,
    val maxEntryContentBytes: Int = 64 * 1024,
) {
    companion object {
        val DEFAULT: CardNormalizerLimits = CardNormalizerLimits()
    }
}

/**
 * Lossless parser, normalizer, and round-trip exporter for:
 * - Character Card V1 (unwrapped), V2 (`chara_card_v2`), V3 (`chara_card_v3`)
 * - Embedded `character_book` / V3 `lorebook_v3` (entries array)
 * - SillyTavern standalone World Info JSON (`entries` UID dictionary)
 */
object CardNormalizer {

    const val SPEC_V1 = "chara_card_v1"
    const val SPEC_V2 = "chara_card_v2"
    const val SPEC_V3 = "chara_card_v3"
    const val SPEC_LOREBOOK_V3 = "lorebook_v3"
    const val SPEC_ST_WORLD_INFO = "st_world_info"

    const val SHAPE_ARRAY = "array"
    const val SHAPE_UID_DICT = "uid_dict"

    private const val EXTRA_EXTENSIONS = "extensions"
    private const val EXTRA_DATA = "dataExtras"
    private const val EXTRA_ROOT = "rootExtras"
    private const val EXTRA_UID_KEY = "__stUidKey"

    private val compactJson = Json {
        encodeDefaults = false
        explicitNulls = false
        ignoreUnknownKeys = true
    }

    private val prettyJson = Json {
        encodeDefaults = false
        explicitNulls = false
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    private val parseJson = Json {
        isLenient = true
        ignoreUnknownKeys = true
    }

    private val V1_KNOWN_KEYS = setOf(
        "name",
        "description",
        "personality",
        "scenario",
        "first_mes",
        "first_message",
        "mes_example",
        "example_dialogue",
    )

    private val DATA_KNOWN_KEYS = setOf(
        "name",
        "nickname",
        "description",
        "personality",
        "scenario",
        "first_mes",
        "first_message",
        "alternate_greetings",
        "group_only_greetings",
        "mes_example",
        "example_dialogue",
        "system_prompt",
        "post_history_instructions",
        "creator_notes",
        "creator_notes_multilingual",
        "tags",
        "creator",
        "character_version",
        "source",
        "assets",
        "creation_date",
        "modification_date",
        "character_book",
        "extensions",
    )

    private val LOREBOOK_KNOWN_KEYS = setOf(
        "name",
        "description",
        "scan_depth",
        "token_budget",
        "recursive_scanning",
        "entries",
        "extensions",
    )

    private val ARRAY_ENTRY_KNOWN_KEYS = setOf(
        "id",
        "keys",
        "secondary_keys",
        "content",
        "comment",
        "name",
        "enabled",
        "constant",
        "selective",
        "selectiveLogic",
        "insertion_order",
        "priority",
        "position",
        "depth",
        "scan_depth",
        "case_sensitive",
        "match_whole_words",
        "use_regex",
        "extensions",
    )

    private val ST_ENTRY_CORE_KEYS = setOf(
        "uid",
        "key",
        "keysecondary",
        "content",
        "comment",
        "disable",
        "constant",
        "selective",
        "selectiveLogic",
        "order",
        "position",
        "depth",
        "scanDepth",
        "caseSensitive",
        "matchWholeWords",
        "use_regex",
        "extensions",
    )

    /**
     * SillyTavern `world-info.js` default boilerplate values stripped during normalization
     * and restored on `toSillyTavernWorldInfoJson()`.
     */
    private val ST_ENTRY_DEFAULTS: Map<String, JsonElement> = mapOf(
        "excludeRecursion" to JsonPrimitive(false),
        "preventRecursion" to JsonPrimitive(false),
        "delayUntilRecursion" to JsonPrimitive(false),
        "probability" to JsonPrimitive(100),
        "useProbability" to JsonPrimitive(true),
        "group" to JsonPrimitive(""),
        "groupOverride" to JsonPrimitive(false),
        "groupWeight" to JsonPrimitive(100),
        "useGroupScoring" to JsonNull,
        "automationId" to JsonPrimitive(""),
        "role" to JsonNull,
        "sticky" to JsonPrimitive(0),
        "cooldown" to JsonPrimitive(0),
        "delay" to JsonPrimitive(0),
        "vectorized" to JsonPrimitive(false),
        "addMemo" to JsonPrimitive(true),
        "ignoreBudget" to JsonPrimitive(false),
        "triggers" to JsonArray(emptyList()),
    )

    // ---- Card Parsing & Encoding ----

    /**
     * Parses a raw Character Card JSON (V1 / V2 / V3) into a slim, lossless [OpenCard].
     *
     * @throws CardPackException on size/depth limit exceeded or malformed/non-card JSON.
     */
    fun parseCard(
        jsonText: String,
        limits: CardNormalizerLimits = CardNormalizerLimits.DEFAULT,
    ): OpenCard {
        val root = parseAndValidateObject(jsonText, limits)

        val specRaw = root.stringOrNull("spec")?.trim().orEmpty()
        val specVersionRaw = root.stringOrNull("spec_version")?.trim()
        val dataObj = root["data"] as? JsonObject

        val isV3 = specRaw.equals(SPEC_V3, ignoreCase = true)
        val isV2 = specRaw.equals(SPEC_V2, ignoreCase = true)
        val envelopeData = dataObj?.takeIf {
            specRaw.contains("chara_card", ignoreCase = true) ||
                root.stringOrNull("name") == null
        }
        val hasEnvelope = envelopeData != null

        val node: JsonObject
        val detectedSpec: String
        val detectedVersion: String?
        val knownKeys: Set<String>

        if (envelopeData != null) {
            node = envelopeData
            detectedSpec = when {
                isV3 -> SPEC_V3
                isV2 -> SPEC_V2
                specRaw.isNotEmpty() -> specRaw
                else -> SPEC_V2
            }
            detectedVersion = specVersionRaw ?: if (isV3) "3.0" else "2.0"
            knownKeys = DATA_KNOWN_KEYS
        } else {
            node = root
            detectedSpec = SPEC_V1
            detectedVersion = specVersionRaw ?: "1.0"
            knownKeys = V1_KNOWN_KEYS
        }

        val name = node.stringOrNull("name").orEmpty()
        val nickname = node.stringOrNull("nickname")?.takeIf { it.isNotEmpty() }
        val description = node.stringOrNull("description").orEmpty()
        val personality = node.stringOrNull("personality").orEmpty()
        val scenario = node.stringOrNull("scenario").orEmpty()
        val firstMes = (node.stringOrNull("first_mes") ?: node.stringOrNull("first_message")).orEmpty()
        val alternateGreetings = node.stringList("alternate_greetings")
        val groupOnlyGreetings = node.stringList("group_only_greetings")
        val mesExample = (node.stringOrNull("mes_example") ?: node.stringOrNull("example_dialogue")).orEmpty()
        val systemPrompt = node.stringOrNull("system_prompt").orEmpty()
        val postHistoryInstructions = node.stringOrNull("post_history_instructions").orEmpty()
        val creatorNotes = node.stringOrNull("creator_notes").orEmpty()
        val creatorNotesMultilingual = node.stringMap("creator_notes_multilingual")
        val tags = node.stringList("tags")
        val creator = node.stringOrNull("creator").orEmpty()
        val characterVersion = node.stringOrNull("character_version").orEmpty()
        val source = node.stringList("source")
        val assets = parseAssets(node["assets"] as? JsonArray)
        val creationDate = node.longOrNull("creation_date")
        val modificationDate = node.longOrNull("modification_date")

        val characterBook = (node["character_book"] as? JsonObject)?.let { bookObj ->
            parseLorebookObject(bookObj, null, null, limits)
        }

        if (name.isBlank() &&
            description.isBlank() &&
            personality.isBlank() &&
            firstMes.isBlank() &&
            scenario.isBlank() &&
            characterBook == null
        ) {
            throw CardPackException(
                CardReadError.CORRUPTED_DATA,
                "JSON does not contain recognizable character card fields",
            )
        }

        val extensionsObj = (node["extensions"] as? JsonObject)?.takeIf { it.isNotEmpty() }
        val dataExtrasMap = LinkedHashMap<String, JsonElement>()
        for ((k, v) in node) {
            if (k !in knownKeys) {
                dataExtrasMap[k] = v
            }
        }
        val rootExtrasMap = LinkedHashMap<String, JsonElement>()
        if (hasEnvelope) {
            for ((k, v) in root) {
                if (k != "spec" && k != "spec_version" && k != "data") {
                    rootExtrasMap[k] = v
                }
            }
        }

        val rawExtras = buildRawExtras(
            extensions = extensionsObj,
            dataExtras = dataExtrasMap,
            rootExtras = rootExtrasMap,
        )

        return OpenCard(
            name = name,
            nickname = nickname,
            description = description,
            personality = personality,
            scenario = scenario,
            firstMes = firstMes,
            alternateGreetings = alternateGreetings,
            groupOnlyGreetings = groupOnlyGreetings,
            mesExample = mesExample,
            systemPrompt = systemPrompt,
            postHistoryInstructions = postHistoryInstructions,
            creatorNotes = creatorNotes,
            creatorNotesMultilingual = creatorNotesMultilingual,
            tags = tags,
            creator = creator,
            characterVersion = characterVersion,
            source = source,
            assets = assets,
            creationDate = creationDate,
            modificationDate = modificationDate,
            characterBook = characterBook,
            compat = CardCompat(
                spec = detectedSpec,
                specVersion = detectedVersion,
                lorebookShape = characterBook?.compat?.lorebookShape,
            ),
            rawExtras = rawExtras,
        )
    }

    /** Serializes [card] to Open Standard slim `card.json` (defaults & empties stripped). */
    fun encodeCardJson(card: OpenCard, prettyPrint: Boolean = false): String {
        val formatter = if (prettyPrint) prettyJson else compactJson
        return formatter.encodeToString(card)
    }

    /** Deserializes an Open Standard `card.json` string back into [OpenCard]. */
    fun decodeCardJson(
        jsonText: String,
        limits: CardNormalizerLimits = CardNormalizerLimits.DEFAULT,
    ): OpenCard {
        validateRawJsonLimits(jsonText, limits)
        return try {
            compactJson.decodeFromString<OpenCard>(jsonText).also { card ->
                card.characterBook?.let { validateLorebookLimits(it, limits) }
            }
        } catch (e: CardPackException) {
            throw e
        } catch (e: Exception) {
            throw CardPackException(CardReadError.CORRUPTED_DATA, "Invalid card.json: ${e.message}", e)
        }
    }

    // ---- Lorebook Parsing & Encoding ----

    /**
     * Parses either an embedded `character_book`, V3 `lorebook_v3`, or SillyTavern standalone World Info JSON.
     */
    fun parseLorebook(
        jsonText: String,
        limits: CardNormalizerLimits = CardNormalizerLimits.DEFAULT,
    ): OpenLorebook {
        val root = parseAndValidateObject(jsonText, limits)
        val spec = root.stringOrNull("spec")?.trim()
        val specVersion = root.stringOrNull("spec_version")?.trim()
        val dataObj = root["data"] as? JsonObject

        if (spec.equals(SPEC_LOREBOOK_V3, ignoreCase = true) && dataObj != null) {
            val rootExtras = LinkedHashMap<String, JsonElement>()
            for ((k, v) in root) {
                if (k != "spec" && k != "spec_version" && k != "data") {
                    rootExtras[k] = v
                }
            }
            return parseLorebookObject(
                bookObj = dataObj,
                overrideSpec = SPEC_LOREBOOK_V3,
                overrideSpecVersion = specVersion ?: "3.0",
                limits = limits,
                extraRootFields = rootExtras,
            )
        }

        return parseLorebookObject(root, null, null, limits)
    }

    /** Serializes [lorebook] to Open Standard slim `lorebook.json`. */
    fun encodeLorebookJson(lorebook: OpenLorebook, prettyPrint: Boolean = false): String {
        val formatter = if (prettyPrint) prettyJson else compactJson
        return formatter.encodeToString(lorebook)
    }

    /** Deserializes an Open Standard `lorebook.json` string back into [OpenLorebook]. */
    fun decodeLorebookJson(
        jsonText: String,
        limits: CardNormalizerLimits = CardNormalizerLimits.DEFAULT,
    ): OpenLorebook {
        validateRawJsonLimits(jsonText, limits)
        return try {
            compactJson.decodeFromString<OpenLorebook>(jsonText).also {
                validateLorebookLimits(it, limits)
            }
        } catch (e: CardPackException) {
            throw e
        } catch (e: Exception) {
            throw CardPackException(CardReadError.CORRUPTED_DATA, "Invalid lorebook.json: ${e.message}", e)
        }
    }

    // ---- Lossless Round-Trip Exporters ----

    /**
     * Reconstructs a SillyTavern-compatible Character Card V2 JSON (`chara_card_v2`).
     */
    fun toTavernV2Json(
        card: OpenCard,
        lorebook: OpenLorebook? = card.characterBook,
        prettyPrint: Boolean = false,
    ): String {
        val obj = buildTavernCardObject(
            card = card,
            lorebook = lorebook,
            targetSpec = SPEC_V2,
            targetSpecVersion = "2.0",
            includeV3Fields = false,
        )
        return (if (prettyPrint) prettyJson else compactJson).encodeToString(JsonObject.serializer(), obj)
    }

    /**
     * Reconstructs a Character Card V3 JSON (`chara_card_v3`).
     */
    fun toTavernV3Json(
        card: OpenCard,
        lorebook: OpenLorebook? = card.characterBook,
        prettyPrint: Boolean = false,
    ): String {
        val obj = buildTavernCardObject(
            card = card,
            lorebook = lorebook,
            targetSpec = SPEC_V3,
            targetSpecVersion = "3.0",
            includeV3Fields = true,
        )
        return (if (prettyPrint) prettyJson else compactJson).encodeToString(JsonObject.serializer(), obj)
    }

    /**
     * Reconstructs a SillyTavern standalone World Info JSON (`entries` UID dictionary).
     */
    fun toSillyTavernWorldInfoJson(
        lorebook: OpenLorebook,
        prettyPrint: Boolean = false,
    ): String {
        val entriesObj = buildJsonObject {
            lorebook.entries.forEachIndexed { index, entry ->
                val uidKey = entry.rawExtras?.stringOrNull(EXTRA_UID_KEY)
                    ?: entry.id?.takeIf { it.isNotBlank() }
                    ?: index.toString()
                val uidPrimitive: JsonPrimitive = entry.id?.toIntOrNull()?.let { JsonPrimitive(it) }
                    ?: uidKey.toIntOrNull()?.let { JsonPrimitive(it) }
                    ?: JsonPrimitive(index)

                val entryObj = buildJsonObject {
                    put("uid", uidPrimitive)
                    put("key", buildJsonArray { entry.keys.forEach { add(JsonPrimitive(it)) } })
                    put("keysecondary", buildJsonArray { entry.secondaryKeys.forEach { add(JsonPrimitive(it)) } })
                    put("comment", JsonPrimitive(entry.comment))
                    put("content", JsonPrimitive(entry.content))
                    put("constant", JsonPrimitive(entry.constant))
                    put("selective", JsonPrimitive(entry.selective))
                    put("selectiveLogic", JsonPrimitive(entry.selectiveLogic))
                    put("order", JsonPrimitive(entry.insertionOrder))
                    put("position", JsonPrimitive(positionToStInt(entry.position)))
                    put("disable", JsonPrimitive(!entry.enabled))
                    put("depth", JsonPrimitive(entry.depth))
                    put("scanDepth", entry.scanDepth?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("caseSensitive", entry.caseSensitive?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("matchWholeWords", entry.matchWholeWords?.let { JsonPrimitive(it) } ?: JsonNull)
                    if (entry.useRegex) {
                        put("use_regex", JsonPrimitive(true))
                    }

                    // Restore ST defaults, then overlay non-default / unknown fields from rawExtras.
                    for ((k, defaultVal) in ST_ENTRY_DEFAULTS) {
                        put(k, defaultVal)
                    }
                    val extras = entry.rawExtras
                    if (extras != null) {
                        val entryDataExtras = (extras[EXTRA_DATA] as? JsonObject) ?: extras
                        for ((k, v) in entryDataExtras) {
                            if (k == EXTRA_UID_KEY || k == EXTRA_EXTENSIONS || k == EXTRA_DATA) continue
                            put(k, v)
                        }
                        val ext = extras[EXTRA_EXTENSIONS] as? JsonObject
                        put("extensions", ext ?: JsonObject(emptyMap()))
                    } else {
                        put("extensions", JsonObject(emptyMap()))
                    }
                }
                put(uidKey, entryObj)
            }
        }

        val rootObj = buildJsonObject {
            put("entries", entriesObj)
            if (lorebook.name.isNotEmpty()) put("name", JsonPrimitive(lorebook.name))
            if (lorebook.description.isNotEmpty()) put("description", JsonPrimitive(lorebook.description))
            val bookExtras = lorebook.rawExtras
            if (bookExtras != null) {
                val dataExtras = bookExtras[EXTRA_DATA] as? JsonObject
                dataExtras?.forEach { (k, v) ->
                    if (k != "entries") put(k, v)
                }
                val ext = bookExtras[EXTRA_EXTENSIONS] as? JsonObject
                if (ext != null) put("extensions", ext)
            }
        }

        return (if (prettyPrint) prettyJson else compactJson).encodeToString(JsonObject.serializer(), rootObj)
    }

    // ---- Internal Helpers ----

    private fun buildTavernCardObject(
        card: OpenCard,
        lorebook: OpenLorebook?,
        targetSpec: String,
        targetSpecVersion: String,
        includeV3Fields: Boolean,
    ): JsonObject {
        val dataObj = buildJsonObject {
            put("name", JsonPrimitive(card.name))
            if (includeV3Fields && !card.nickname.isNullOrEmpty()) {
                put("nickname", JsonPrimitive(card.nickname))
            }
            put("description", JsonPrimitive(card.description))
            put("personality", JsonPrimitive(card.personality))
            put("scenario", JsonPrimitive(card.scenario))
            put("first_mes", JsonPrimitive(card.firstMes))
            put("mes_example", JsonPrimitive(card.mesExample))
            put("creator_notes", JsonPrimitive(card.creatorNotes))
            put("system_prompt", JsonPrimitive(card.systemPrompt))
            put("post_history_instructions", JsonPrimitive(card.postHistoryInstructions))
            put("alternate_greetings", buildJsonArray { card.alternateGreetings.forEach { add(JsonPrimitive(it)) } })
            if (includeV3Fields) {
                put("group_only_greetings", buildJsonArray { card.groupOnlyGreetings.forEach { add(JsonPrimitive(it)) } })
                if (card.creatorNotesMultilingual.isNotEmpty()) {
                    put(
                        "creator_notes_multilingual",
                        buildJsonObject {
                            card.creatorNotesMultilingual.forEach { (k, v) -> put(k, JsonPrimitive(v)) }
                        },
                    )
                }
                if (card.source.isNotEmpty()) {
                    put("source", buildJsonArray { card.source.forEach { add(JsonPrimitive(it)) } })
                }
                if (card.assets.isNotEmpty()) {
                    put(
                        "assets",
                        buildJsonArray {
                            card.assets.forEach { asset ->
                                add(
                                    buildJsonObject {
                                        put("type", JsonPrimitive(asset.type))
                                        put("uri", JsonPrimitive(asset.uri))
                                        put("name", JsonPrimitive(asset.name))
                                        put("ext", JsonPrimitive(asset.ext))
                                    },
                                )
                            }
                        },
                    )
                }
                card.creationDate?.let { put("creation_date", JsonPrimitive(it)) }
                card.modificationDate?.let { put("modification_date", JsonPrimitive(it)) }
            }
            put("tags", buildJsonArray { card.tags.forEach { add(JsonPrimitive(it)) } })
            put("creator", JsonPrimitive(card.creator))
            put("character_version", JsonPrimitive(card.characterVersion))
            if (lorebook != null) {
                put("character_book", buildCharacterBookArrayObject(lorebook))
            }

            val extObj = card.rawExtras?.get(EXTRA_EXTENSIONS) as? JsonObject
            put("extensions", extObj ?: JsonObject(emptyMap()))

            val dataExtras = card.rawExtras?.get(EXTRA_DATA) as? JsonObject
            dataExtras?.forEach { (k, v) ->
                if (k !in DATA_KNOWN_KEYS) put(k, v)
            }
        }

        return buildJsonObject {
            put("spec", JsonPrimitive(targetSpec))
            put("spec_version", JsonPrimitive(targetSpecVersion))
            put("data", dataObj)
            val rootExtras = card.rawExtras?.get(EXTRA_ROOT) as? JsonObject
            rootExtras?.forEach { (k, v) ->
                if (k != "spec" && k != "spec_version" && k != "data") put(k, v)
            }
        }
    }

    private fun buildCharacterBookArrayObject(lorebook: OpenLorebook): JsonObject = buildJsonObject {
        if (lorebook.name.isNotEmpty()) put("name", JsonPrimitive(lorebook.name))
        if (lorebook.description.isNotEmpty()) put("description", JsonPrimitive(lorebook.description))
        lorebook.scanDepth?.let { put("scan_depth", JsonPrimitive(it)) }
        lorebook.tokenBudget?.let { put("token_budget", JsonPrimitive(it)) }
        if (lorebook.recursiveScanning) put("recursive_scanning", JsonPrimitive(true))

        put(
            "entries",
            buildJsonArray {
                lorebook.entries.forEachIndexed { index, entry ->
                    add(
                        buildJsonObject {
                            put("keys", buildJsonArray { entry.keys.forEach { add(JsonPrimitive(it)) } })
                            put("content", JsonPrimitive(entry.content))
                            put("enabled", JsonPrimitive(entry.enabled))
                            put("insertion_order", JsonPrimitive(entry.insertionOrder))
                            put("use_regex", JsonPrimitive(entry.useRegex))
                            if (entry.secondaryKeys.isNotEmpty()) {
                                put("secondary_keys", buildJsonArray { entry.secondaryKeys.forEach { add(JsonPrimitive(it)) } })
                            }
                            if (entry.comment.isNotEmpty()) put("comment", JsonPrimitive(entry.comment))
                            if (entry.name.isNotEmpty()) put("name", JsonPrimitive(entry.name))
                            if (entry.constant) put("constant", JsonPrimitive(true))
                            if (!entry.selective) put("selective", JsonPrimitive(false))
                            entry.priority?.let { put("priority", JsonPrimitive(it)) }
                            put("position", JsonPrimitive(positionToCardString(entry.position)))
                            entry.caseSensitive?.let { put("case_sensitive", JsonPrimitive(it)) }
                            val idNum = entry.id?.toIntOrNull()
                            if (idNum != null) {
                                put("id", JsonPrimitive(idNum))
                            } else if (entry.id != null) {
                                put("id", JsonPrimitive(entry.id))
                            } else {
                                put("id", JsonPrimitive(index))
                            }

                            val extras = entry.rawExtras
                            val baseExt = (extras?.get(EXTRA_EXTENSIONS) as? JsonObject).orEmpty()
                            val mergedExt = LinkedHashMap<String, JsonElement>(baseExt)
                            if (entry.selectiveLogic != 0 && "selectiveLogic" !in mergedExt) {
                                mergedExt["selectiveLogic"] = JsonPrimitive(entry.selectiveLogic)
                            }
                            if (entry.depth != 4 && "depth" !in mergedExt) {
                                mergedExt["depth"] = JsonPrimitive(entry.depth)
                            }
                            if (entry.scanDepth != null && "scan_depth" !in mergedExt) {
                                mergedExt["scan_depth"] = JsonPrimitive(entry.scanDepth)
                            }
                            if (entry.matchWholeWords != null && "match_whole_words" !in mergedExt) {
                                mergedExt["match_whole_words"] = JsonPrimitive(entry.matchWholeWords)
                            }
                            put("extensions", JsonObject(mergedExt))

                            val dataExtras = extras?.get(EXTRA_DATA) as? JsonObject
                            dataExtras?.forEach { (k, v) ->
                                if (k !in ARRAY_ENTRY_KNOWN_KEYS && k != EXTRA_UID_KEY) {
                                    put(k, v)
                                }
                            }
                        },
                    )
                }
            },
        )

        val bookExtras = lorebook.rawExtras
        val ext = bookExtras?.get(EXTRA_EXTENSIONS) as? JsonObject
        put("extensions", ext ?: JsonObject(emptyMap()))
        val dataExtras = bookExtras?.get(EXTRA_DATA) as? JsonObject
        dataExtras?.forEach { (k, v) ->
            if (k !in LOREBOOK_KNOWN_KEYS) put(k, v)
        }
    }

    private fun parseLorebookObject(
        bookObj: JsonObject,
        overrideSpec: String?,
        overrideSpecVersion: String?,
        limits: CardNormalizerLimits,
        extraRootFields: Map<String, JsonElement> = emptyMap(),
    ): OpenLorebook {
        val entriesElement = bookObj["entries"]
            ?: throw CardPackException(CardReadError.CORRUPTED_DATA, "Lorebook missing 'entries' field")

        val entries = ArrayList<OpenLorebookEntry>()
        val shape: String
        val detectedSpec: String

        when (entriesElement) {
            is JsonArray -> {
                shape = SHAPE_ARRAY
                detectedSpec = overrideSpec ?: SPEC_V2
                if (entriesElement.size > limits.maxLorebookEntries) {
                    throw CardPackException(
                        CardReadError.SIZE_LIMIT_EXCEEDED,
                        "Lorebook entry count ${entriesElement.size} exceeds ${limits.maxLorebookEntries}",
                    )
                }
                for (elem in entriesElement) {
                    val obj = elem as? JsonObject
                        ?: throw CardPackException(CardReadError.CORRUPTED_DATA, "Lorebook entry is not an object")
                    entries += parseArrayLorebookEntry(obj, limits)
                }
            }
            is JsonObject -> {
                shape = SHAPE_UID_DICT
                detectedSpec = overrideSpec ?: SPEC_ST_WORLD_INFO
                if (entriesElement.size > limits.maxLorebookEntries) {
                    throw CardPackException(
                        CardReadError.SIZE_LIMIT_EXCEEDED,
                        "World Info entry count ${entriesElement.size} exceeds ${limits.maxLorebookEntries}",
                    )
                }
                for ((uidKey, elem) in entriesElement) {
                    val obj = elem as? JsonObject
                        ?: throw CardPackException(CardReadError.CORRUPTED_DATA, "World Info entry '$uidKey' is not an object")
                    entries += parseStWorldInfoEntry(uidKey, obj, limits)
                }
            }
            else -> throw CardPackException(
                CardReadError.CORRUPTED_DATA,
                "Lorebook 'entries' must be an array or UID dictionary object",
            )
        }

        val extObj = (bookObj["extensions"] as? JsonObject)?.takeIf { it.isNotEmpty() }
        val dataExtras = LinkedHashMap<String, JsonElement>()
        for ((k, v) in bookObj) {
            if (k !in LOREBOOK_KNOWN_KEYS) dataExtras[k] = v
        }

        val rawExtras = buildRawExtras(
            extensions = extObj,
            dataExtras = dataExtras,
            rootExtras = extraRootFields,
        )

        return OpenLorebook(
            name = bookObj.stringOrNull("name").orEmpty(),
            description = bookObj.stringOrNull("description").orEmpty(),
            scanDepth = bookObj.intOrNull("scan_depth"),
            tokenBudget = bookObj.intOrNull("token_budget"),
            recursiveScanning = bookObj.booleanOrNull("recursive_scanning") ?: false,
            entries = entries,
            compat = CardCompat(
                spec = detectedSpec,
                specVersion = overrideSpecVersion,
                lorebookShape = shape,
            ),
            rawExtras = rawExtras,
        )
    }

    private fun parseArrayLorebookEntry(
        obj: JsonObject,
        limits: CardNormalizerLimits,
    ): OpenLorebookEntry {
        val content = obj.stringOrNull("content").orEmpty()
        validateEntryContentSize(content, limits)

        val extObj = (obj["extensions"] as? JsonObject)?.takeIf { it.isNotEmpty() }
        val dataExtras = LinkedHashMap<String, JsonElement>()
        for ((k, v) in obj) {
            if (k !in ARRAY_ENTRY_KNOWN_KEYS) dataExtras[k] = v
        }

        val idVal = obj["id"]?.let { elem ->
            (elem as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        }
        val selectiveLogic = obj.intOrNull("selectiveLogic")
            ?: extObj?.intOrNull("selectiveLogic")
            ?: 0
        val depth = obj.intOrNull("depth")
            ?: extObj?.intOrNull("depth")
            ?: 4
        val scanDepth = obj.intOrNull("scan_depth")
            ?: extObj?.intOrNull("scan_depth")
        val matchWholeWords = obj.booleanOrNull("match_whole_words")
            ?: extObj?.booleanOrNull("match_whole_words")

        val rawExtras = buildRawExtras(
            extensions = extObj,
            dataExtras = dataExtras,
            rootExtras = emptyMap(),
        )

        return OpenLorebookEntry(
            id = idVal,
            keys = obj.stringList("keys"),
            secondaryKeys = obj.stringList("secondary_keys"),
            content = content,
            comment = obj.stringOrNull("comment").orEmpty(),
            name = obj.stringOrNull("name").orEmpty(),
            enabled = obj.booleanOrNull("enabled") ?: true,
            constant = obj.booleanOrNull("constant") ?: false,
            selective = obj.booleanOrNull("selective") ?: true,
            selectiveLogic = selectiveLogic,
            insertionOrder = obj.intOrNull("insertion_order") ?: 100,
            priority = obj.intOrNull("priority"),
            position = normalizePositionString(obj["position"]),
            depth = depth,
            scanDepth = scanDepth,
            caseSensitive = obj.booleanOrNull("case_sensitive"),
            matchWholeWords = matchWholeWords,
            useRegex = obj.booleanOrNull("use_regex") ?: false,
            rawExtras = rawExtras,
        )
    }

    private fun parseStWorldInfoEntry(
        uidKey: String,
        obj: JsonObject,
        limits: CardNormalizerLimits,
    ): OpenLorebookEntry {
        val content = obj.stringOrNull("content").orEmpty()
        validateEntryContentSize(content, limits)

        val uidStr = obj.intOrNull("uid")?.toString()
            ?: obj.stringOrNull("uid")
            ?: uidKey

        val disable = obj.booleanOrNull("disable") ?: false
        val extObj = (obj["extensions"] as? JsonObject)?.takeIf { it.isNotEmpty() }

        val dataExtras = LinkedHashMap<String, JsonElement>()
        for ((k, v) in obj) {
            if (k in ST_ENTRY_CORE_KEYS) continue
            val defaultVal = ST_ENTRY_DEFAULTS[k]
            if (defaultVal != null && defaultVal == v) continue
            dataExtras[k] = v
        }

        val rawExtrasMap = LinkedHashMap<String, JsonElement>()
        if (uidKey != uidStr) {
            rawExtrasMap[EXTRA_UID_KEY] = JsonPrimitive(uidKey)
        }
        if (extObj != null) {
            rawExtrasMap[EXTRA_EXTENSIONS] = extObj
        }
        if (dataExtras.isNotEmpty()) {
            rawExtrasMap[EXTRA_DATA] = JsonObject(dataExtras)
        }

        return OpenLorebookEntry(
            id = uidStr,
            keys = obj.stringList("key"),
            secondaryKeys = obj.stringList("keysecondary"),
            content = content,
            comment = obj.stringOrNull("comment").orEmpty(),
            enabled = !disable,
            constant = obj.booleanOrNull("constant") ?: false,
            selective = obj.booleanOrNull("selective") ?: true,
            selectiveLogic = obj.intOrNull("selectiveLogic") ?: 0,
            insertionOrder = obj.intOrNull("order") ?: 100,
            position = normalizePositionString(obj["position"]),
            depth = obj.intOrNull("depth") ?: 4,
            scanDepth = obj.intOrNull("scanDepth"),
            caseSensitive = obj.booleanOrNull("caseSensitive"),
            matchWholeWords = obj.booleanOrNull("matchWholeWords"),
            useRegex = obj.booleanOrNull("use_regex") ?: false,
            rawExtras = if (rawExtrasMap.isEmpty()) null else JsonObject(rawExtrasMap),
        )
    }

    private fun validateEntryContentSize(content: String, limits: CardNormalizerLimits) {
        val byteLen = content.toByteArray(StandardCharsets.UTF_8).size
        if (byteLen > limits.maxEntryContentBytes) {
            throw CardPackException(
                CardReadError.SIZE_LIMIT_EXCEEDED,
                "Lorebook entry content ($byteLen bytes) exceeds ${limits.maxEntryContentBytes} bytes",
            )
        }
    }

    private fun validateLorebookLimits(lorebook: OpenLorebook, limits: CardNormalizerLimits) {
        if (lorebook.entries.size > limits.maxLorebookEntries) {
            throw CardPackException(
                CardReadError.SIZE_LIMIT_EXCEEDED,
                "Lorebook entry count ${lorebook.entries.size} exceeds ${limits.maxLorebookEntries}",
            )
        }
        for (entry in lorebook.entries) {
            validateEntryContentSize(entry.content, limits)
        }
    }

    private fun parseAndValidateObject(jsonText: String, limits: CardNormalizerLimits): JsonObject {
        validateRawJsonLimits(jsonText, limits)
        val elem = try {
            parseJson.parseToJsonElement(jsonText)
        } catch (e: Exception) {
            throw CardPackException(CardReadError.CORRUPTED_DATA, "Malformed JSON: ${e.message}", e)
        }
        return elem as? JsonObject
            ?: throw CardPackException(CardReadError.CORRUPTED_DATA, "Expected root JSON object")
    }

    private fun validateRawJsonLimits(jsonText: String, limits: CardNormalizerLimits) {
        val byteLen = jsonText.toByteArray(StandardCharsets.UTF_8).size
        if (byteLen > limits.maxJsonBytes) {
            throw CardPackException(
                CardReadError.SIZE_LIMIT_EXCEEDED,
                "JSON payload ($byteLen bytes) exceeds ${limits.maxJsonBytes} bytes",
            )
        }
        val depth = JsonSafety.measureDepthOrExceeded(jsonText, limits.maxJsonNestingDepth)
        if (depth < 0) {
            throw CardPackException(
                CardReadError.SIZE_LIMIT_EXCEEDED,
                "JSON nesting depth exceeds ${limits.maxJsonNestingDepth}",
            )
        }
    }

    private fun normalizePositionString(elem: JsonElement?): String? {
        val prim = elem as? JsonPrimitive ?: return null
        if (prim is JsonNull) return null
        val intVal = prim.intOrNull
        if (intVal != null) {
            return when (intVal) {
                0 -> null // default before_char
                1 -> "after_char"
                2 -> "an_top"
                3 -> "an_bottom"
                4 -> "at_depth"
                5 -> "em_top"
                6 -> "em_bottom"
                7 -> "outlet"
                else -> intVal.toString()
            }
        }
        val str = prim.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (str == "before_char") null else str
    }

    private fun positionToStInt(position: String?): Int = when (position) {
        null, "before_char" -> 0
        "after_char" -> 1
        "an_top" -> 2
        "an_bottom" -> 3
        "at_depth" -> 4
        "em_top" -> 5
        "em_bottom" -> 6
        "outlet" -> 7
        else -> position.toIntOrNull() ?: 0
    }

    private fun positionToCardString(position: String?): String = when (position) {
        null -> "before_char"
        else -> position
    }

    private fun parseAssets(arr: JsonArray?): List<OpenAsset> {
        if (arr == null) return emptyList()
        val list = ArrayList<OpenAsset>(arr.size)
        for (item in arr) {
            val obj = item as? JsonObject ?: continue
            val type = obj.stringOrNull("type") ?: continue
            val uri = obj.stringOrNull("uri") ?: continue
            list += OpenAsset(
                type = type,
                uri = uri,
                name = obj.stringOrNull("name").orEmpty(),
                ext = obj.stringOrNull("ext").orEmpty(),
            )
        }
        return list
    }

    private fun buildRawExtras(
        extensions: JsonObject?,
        dataExtras: Map<String, JsonElement>,
        rootExtras: Map<String, JsonElement>,
    ): JsonObject? {
        if (extensions == null && dataExtras.isEmpty() && rootExtras.isEmpty()) return null
        return buildJsonObject {
            if (extensions != null) put(EXTRA_EXTENSIONS, extensions)
            if (dataExtras.isNotEmpty()) put(EXTRA_DATA, JsonObject(dataExtras))
            if (rootExtras.isNotEmpty()) put(EXTRA_ROOT, JsonObject(rootExtras))
        }
    }

    private fun JsonObject.stringOrNull(key: String): String? {
        val elem = get(key) as? JsonPrimitive ?: return null
        if (!elem.isString && elem is JsonNull) return null
        return if (elem.isString) elem.content else null
    }

    private fun JsonObject.intOrNull(key: String): Int? =
        (get(key) as? JsonPrimitive)?.intOrNull

    private fun JsonObject.longOrNull(key: String): Long? =
        (get(key) as? JsonPrimitive)?.longOrNull

    private fun JsonObject.booleanOrNull(key: String): Boolean? =
        (get(key) as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.stringList(key: String): List<String> =
        (get(key) as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            .orEmpty()

    private fun JsonObject.stringMap(key: String): Map<String, String> {
        val obj = get(key) as? JsonObject ?: return emptyMap()
        val map = LinkedHashMap<String, String>(obj.size)
        for ((k, v) in obj) {
            val s = (v as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
            map[k] = s
        }
        return map
    }
}
