package cc.pulsez.cardpack

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CardNormalizerAndRoundTripTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `parses V1 unwrapped card and exports to V2`() {
        val v1 = """
            {
              "name": "Rin",
              "description": "Silver-haired traveler",
              "personality": "Calm",
              "scenario": "Train station",
              "first_mes": "Good evening.",
              "mes_example": "<START>\n{{user}}: Hi\n{{char}}: Hello."
            }
        """.trimIndent()

        val card = CardNormalizer.parseCard(v1)
        assertEquals("Rin", card.name)
        assertEquals(CardNormalizer.SPEC_V1, card.compat?.spec)

        val v2Out = card.toTavernV2Json()
        val v2Obj = json.parseToJsonElement(v2Out).jsonObject
        assertEquals("chara_card_v2", v2Obj["spec"]?.jsonPrimitive?.content)
        assertEquals("Rin", v2Obj["data"]?.jsonObject?.get("name")?.jsonPrimitive?.content)
    }

    @Test
    fun `slims defaults and empty fields in open card json while preserving rawExtras`() {
        val v2 = """
            {
              "spec": "chara_card_v2",
              "spec_version": "2.0",
              "data": {
                "name": "Aria",
                "description": "A clockmaker",
                "personality": "",
                "scenario": "",
                "first_mes": "Tick tock.",
                "mes_example": "",
                "creator_notes": "",
                "system_prompt": "",
                "post_history_instructions": "",
                "alternate_greetings": [],
                "tags": [],
                "creator": "Craft",
                "character_version": "",
                "extensions": {
                  "talkativeness": "0.75",
                  "nested_plugin": { "flag": true, "count": 42 }
                },
                "custom_data_flag": "keep-me"
              },
              "fav": true
            }
        """.trimIndent()

        val card = CardNormalizer.parseCard(v2)
        val slim = CardNormalizer.encodeCardJson(card, prettyPrint = false)
        val slimObj = json.parseToJsonElement(slim).jsonObject

        // Empty fields must be stripped
        assertFalse(slimObj.containsKey("personality"))
        assertFalse(slimObj.containsKey("scenario"))
        assertFalse(slimObj.containsKey("alternate_greetings"))
        assertFalse(slimObj.containsKey("tags"))
        assertFalse(slimObj.containsKey("character_version"))
        assertTrue(slimObj.containsKey("rawExtras"))

        // Round-trip back to V2 PNG -> V2 JSON
        val basePng = PngCardCodecTest.buildMinimalPng(emptyList())
        val pngBytes = PngCardCodec.write(basePng, charaJson = card.toTavernV2Json())
        val extracted = (PngCardCodec.read(pngBytes) as PngCardReadResult.Success).jsonText
        val reparsed = CardNormalizer.parseCard(extracted)

        assertEquals(card.name, reparsed.name)
        assertEquals(card.creator, reparsed.creator)
        assertEquals(card.rawExtras, reparsed.rawExtras)

        val roundTripV2 = json.parseToJsonElement(reparsed.toTavernV2Json()).jsonObject
        val dataObj = roundTripV2["data"]!!.jsonObject
        assertEquals("keep-me", dataObj["custom_data_flag"]?.jsonPrimitive?.content)
        assertEquals("0.75", dataObj["extensions"]?.jsonObject?.get("talkativeness")?.jsonPrimitive?.content)
        assertEquals(42, dataObj["extensions"]?.jsonObject?.get("nested_plugin")?.jsonObject?.get("count")?.jsonPrimitive?.int)
        assertEquals(true, roundTripV2["fav"]?.jsonPrimitive?.boolean)
    }

    @Test
    fun `golden lossless round-trip for V3 PNG through bare zip`() {
        val v3Json = """
            {
              "spec": "chara_card_v3",
              "spec_version": "3.0",
              "data": {
                "name": "Elena",
                "nickname": "Elle",
                "description": "Astronomer at the observatory.",
                "personality": "Curious",
                "scenario": "Midnight meteor shower",
                "first_mes": "Look through the lens.",
                "alternate_greetings": ["Tea is ready.", "Clouds cleared."],
                "group_only_greetings": ["Welcome everyone!"],
                "mes_example": "<START>\n{{user}}: Ready?\n{{char}}: Always.",
                "system_prompt": "Stay in character.",
                "post_history_instructions": "{{original}}\nBe vivid.",
                "creator_notes": "Keep stars accurate.",
                "creator_notes_multilingual": {"zh": "保持星空准确", "en": "Keep stars accurate."},
                "tags": ["sci-fi", "cozy"],
                "creator": "StarLab",
                "character_version": "3.1",
                "source": ["https://example.invalid/card/1"],
                "assets": [{"type": "icon", "uri": "ccdefault:", "name": "main", "ext": "png"}],
                "creation_date": 1700000000,
                "modification_date": 1700001234,
                "character_book": {
                  "name": "Observatory Lore",
                  "scan_depth": 4,
                  "entries": [
                    {
                      "id": 10,
                      "keys": ["telescope", "lens"],
                      "secondary_keys": ["broken"],
                      "content": "A brass refractor built in 1924.",
                      "enabled": true,
                      "constant": false,
                      "selective": true,
                      "insertion_order": 50,
                      "position": "after_char",
                      "extensions": {
                        "selectiveLogic": 2,
                        "depth": 6,
                        "custom_book_ext": {"v": 9}
                      }
                    }
                  ],
                  "extensions": {"book_author": "StarLab"}
                },
                "extensions": {"risu": {"mood": "calm"}}
              }
            }
        """.trimIndent()

        val origPng = PngCardCodec.write(
            PngCardCodecTest.buildMinimalPng(emptyList()),
            ccv3Json = v3Json,
        )

        // Step 1: V3 PNG -> OpenCard -> arbitrary-named .zip
        val read1 = PngCardCodec.read(origPng) as PngCardReadResult.Success
        val card1 = CardNormalizer.parseCard(read1.jsonText)
        val zipBytes = ZipCardPackCodec.packToBytes(
            card = card1,
            cover = OpenRoleCoverAsset("png", origPng),
        )

        // Step 2: .zip -> OpenCard -> V3 PNG -> V3 JSON
        val unpacked = ZipCardPackCodec.unpack(zipBytes)
        val roundTrippedV3Json = unpacked.card.toTavernV3Json()
        val roundTrippedPng = PngCardCodec.write(
            unpacked.cover!!.bytes,
            ccv3Json = roundTrippedV3Json,
        )
        val read2 = PngCardCodec.read(roundTrippedPng) as PngCardReadResult.Success
        val card2 = CardNormalizer.parseCard(read2.jsonText)

        assertEquals(card1.name, card2.name)
        assertEquals(card1.nickname, card2.nickname)
        assertEquals(card1.alternateGreetings, card2.alternateGreetings)
        assertEquals(card1.groupOnlyGreetings, card2.groupOnlyGreetings)
        assertEquals(card1.creatorNotesMultilingual, card2.creatorNotesMultilingual)
        assertEquals(card1.creationDate, card2.creationDate)
        assertEquals(card1.modificationDate, card2.modificationDate)
        assertEquals(card1.assets, card2.assets)
        assertEquals(card1.rawExtras, card2.rawExtras)

        val book2 = card2.characterBook
        assertNotNull(book2)
        assertEquals("Observatory Lore", book2!!.name)
        assertEquals(1, book2.entries.size)
        val e2 = book2.entries[0]
        assertEquals(listOf("telescope", "lens"), e2.keys)
        assertEquals(listOf("broken"), e2.secondaryKeys)
        assertEquals(2, e2.selectiveLogic)
        assertEquals(6, e2.depth)
        assertEquals("after_char", e2.position)
        assertEquals(50, e2.insertionOrder)
        assertEquals(book2.rawExtras, card1.characterBook?.rawExtras)
        assertEquals(e2.rawExtras, card1.characterBook?.entries?.get(0)?.rawExtras)
    }

    @Test
    fun `golden lossless round-trip between ST World Info UID dict and OpenLorebook via zip`() {
        val stWorldInfo = """
            {
              "entries": {
                "0": {
                  "uid": 0,
                  "key": ["citadel"],
                  "keysecondary": ["ruined"],
                  "comment": "Capital City",
                  "content": "The citadel floats above the clouds.",
                  "constant": true,
                  "vectorized": false,
                  "selective": true,
                  "selectiveLogic": 3,
                  "addMemo": true,
                  "order": 120,
                  "position": 4,
                  "disable": false,
                  "excludeRecursion": false,
                  "preventRecursion": false,
                  "delayUntilRecursion": false,
                  "probability": 80,
                  "useProbability": true,
                  "depth": 2,
                  "group": "world",
                  "groupOverride": false,
                  "groupWeight": 100,
                  "scanDepth": 5,
                  "caseSensitive": true,
                  "matchWholeWords": false,
                  "useGroupScoring": null,
                  "automationId": "",
                  "role": 1,
                  "sticky": 3,
                  "cooldown": 0,
                  "delay": 0,
                  "extensions": { "st_custom": { "rank": "S" } }
                },
                "1": {
                  "uid": 1,
                  "key": ["disabled_key"],
                  "keysecondary": [],
                  "comment": "Disabled Entry",
                  "content": "Should stay disabled.",
                  "constant": false,
                  "selective": false,
                  "selectiveLogic": 0,
                  "order": 100,
                  "position": 0,
                  "disable": true,
                  "probability": 100,
                  "useProbability": true,
                  "depth": 4,
                  "extensions": {}
                }
              }
            }
        """.trimIndent()

        val book = CardNormalizer.parseLorebook(stWorldInfo)
        assertEquals(CardNormalizer.SHAPE_UID_DICT, book.compat?.lorebookShape)
        assertEquals(2, book.entries.size)
        assertTrue(book.entries[0].enabled)
        assertTrue(book.entries[0].constant)
        assertEquals(3, book.entries[0].selectiveLogic)
        assertEquals("at_depth", book.entries[0].position)
        assertEquals(2, book.entries[0].depth)
        assertEquals(5, book.entries[0].scanDepth)
        assertEquals(true, book.entries[0].caseSensitive)
        assertEquals(false, book.entries[0].matchWholeWords)
        assertFalse(book.entries[1].enabled) // disable=true -> enabled=false
        assertFalse(book.entries[1].selective)

        // Slim JSON must omit defaults like probability=100, depth=4 on entry 1
        val slimLorebookJson = CardNormalizer.encodeLorebookJson(book)
        val slimObj = json.parseToJsonElement(slimLorebookJson).jsonObject
        val slimEntry1 = slimObj["entries"]!!.jsonArray[1].jsonObject
        assertFalse(slimEntry1.containsKey("constant"))
        assertFalse(slimEntry1.containsKey("insertion_order"))
        assertFalse(slimEntry1.containsKey("depth"))
        assertEquals(false, slimEntry1["enabled"]?.jsonPrimitive?.boolean)

        // Pack inside zip -> unpack -> restore ST World Info JSON
        val zipBytes = ZipCardPackCodec.packToBytes(
            card = OpenCard(name = "WorldHost"),
            lorebook = book,
        )
        val unpacked = ZipCardPackCodec.unpack(zipBytes)
        val restoredStJson = unpacked.lorebook!!.toSillyTavernWorldInfoJson()

        val restoredObj = json.parseToJsonElement(restoredStJson).jsonObject
        val entriesDict = restoredObj["entries"]!!.jsonObject
        val r0 = entriesDict["0"]!!.jsonObject
        val r1 = entriesDict["1"]!!.jsonObject

        assertEquals(false, r0["disable"]?.jsonPrimitive?.boolean)
        assertEquals(true, r0["constant"]?.jsonPrimitive?.boolean)
        assertEquals(3, r0["selectiveLogic"]?.jsonPrimitive?.int)
        assertEquals(120, r0["order"]?.jsonPrimitive?.int)
        assertEquals(4, r0["position"]?.jsonPrimitive?.int)
        assertEquals(2, r0["depth"]?.jsonPrimitive?.int)
        assertEquals(80, r0["probability"]?.jsonPrimitive?.int)
        assertEquals(1, r0["role"]?.jsonPrimitive?.int)
        assertEquals(3, r0["sticky"]?.jsonPrimitive?.int)
        assertEquals("world", r0["group"]?.jsonPrimitive?.content)
        assertEquals("S", r0["extensions"]?.jsonObject?.get("st_custom")?.jsonObject?.get("rank")?.jsonPrimitive?.content)

        assertEquals(true, r1["disable"]?.jsonPrimitive?.boolean)
        assertEquals(false, r1["selective"]?.jsonPrimitive?.boolean)
        assertEquals(100, r1["order"]?.jsonPrimitive?.int)
        assertEquals(0, r1["position"]?.jsonPrimitive?.int)

        // Convert ST World Info into V2 character_book array as well
        val v2WithBook = CardNormalizer.toTavernV2Json(unpacked.card, unpacked.lorebook)
        val v2Data = json.parseToJsonElement(v2WithBook).jsonObject["data"]!!.jsonObject
        val bookEntries = v2Data["character_book"]!!.jsonObject["entries"] as JsonArray
        assertEquals(2, bookEntries.size)
        assertEquals(true, bookEntries[0].jsonObject["enabled"]?.jsonPrimitive?.boolean)
        assertEquals(false, bookEntries[1].jsonObject["enabled"]?.jsonPrimitive?.boolean)
    }

    @Test
    fun `enforces lorebook entry count and entry content byte limits`() {
        val entriesJson = (0..1000).joinToString(",") { i ->
            """{"keys":["k$i"],"content":"c$i","enabled":true,"insertion_order":$i}"""
        }
        val tooManyEntriesBook = """{"entries":[$entriesJson]}"""
        try {
            CardNormalizer.parseLorebook(tooManyEntriesBook)
            fail("Expected SIZE_LIMIT_EXCEEDED for > 1000 entries")
        } catch (e: CardPackException) {
            assertEquals(CardReadError.SIZE_LIMIT_EXCEEDED, e.error)
        }

        val bigContent = "a".repeat(65 * 1024)
        val oversizedEntryBook = """{"entries":[{"keys":["k"],"content":"$bigContent","enabled":true,"insertion_order":1}]}"""
        try {
            CardNormalizer.parseLorebook(oversizedEntryBook)
            fail("Expected SIZE_LIMIT_EXCEEDED for > 64 KiB content")
        } catch (e: CardPackException) {
            assertEquals(CardReadError.SIZE_LIMIT_EXCEEDED, e.error)
        }
    }

    @Test
    fun `parses standalone lorebook_v3 and maps all selectiveLogic modes`() {
        val v3Book = """
            {
              "spec": "lorebook_v3",
              "spec_version": "3.0",
              "data": {
                "name": "Standalone V3 Book",
                "entries": [
                  { "id": 1, "keys": ["a"], "secondary_keys": ["b"], "content": "AND_ANY", "enabled": true, "insertion_order": 1, "extensions": { "selectiveLogic": 0 } },
                  { "id": 2, "keys": ["a"], "secondary_keys": ["b"], "content": "NOT_ALL", "enabled": true, "insertion_order": 2, "extensions": { "selectiveLogic": 1 } },
                  { "id": 3, "keys": ["a"], "secondary_keys": ["b"], "content": "NOT_ANY", "enabled": true, "insertion_order": 3, "extensions": { "selectiveLogic": 2 } },
                  { "id": 4, "keys": ["a"], "secondary_keys": ["b"], "content": "AND_ALL", "enabled": true, "insertion_order": 4, "extensions": { "selectiveLogic": 3 } }
                ]
              }
            }
        """.trimIndent()

        val book = CardNormalizer.parseLorebook(v3Book)
        assertEquals(CardNormalizer.SPEC_LOREBOOK_V3, book.compat?.spec)
        assertEquals(CardNormalizer.SHAPE_ARRAY, book.compat?.lorebookShape)
        assertEquals(listOf(0, 1, 2, 3), book.entries.map { it.selectiveLogic })

        val stJson = book.toSillyTavernWorldInfoJson()
        val stReparsed = CardNormalizer.parseLorebook(stJson)
        assertEquals(listOf(0, 1, 2, 3), stReparsed.entries.map { it.selectiveLogic })
    }
}
