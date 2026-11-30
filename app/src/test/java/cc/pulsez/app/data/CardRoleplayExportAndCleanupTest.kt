package cc.pulsez.app.data

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cc.pulsez.app.core.ChatEngine
import cc.pulsez.app.core.CreativeMode
import cc.pulsez.app.data.attachments.AttachmentStore
import cc.pulsez.app.data.db.CharacterEntity
import cc.pulsez.app.data.db.MemoryItemEntity
import cc.pulsez.app.data.db.MessageEntity
import cc.pulsez.app.data.db.PulsezDatabase
import cc.pulsez.app.data.db.ScriptAiRoleMode
import cc.pulsez.app.data.db.ScriptDocEntity
import cc.pulsez.app.data.db.ScriptDocStatus
import cc.pulsez.app.data.db.ScriptRetrievalMode
import cc.pulsez.app.data.repo.CharacterDeletionRepository
import cc.pulsez.app.data.repo.CharacterRepository
import cc.pulsez.app.data.repo.ChatRepository
import cc.pulsez.app.data.settings.SettingsStore
import cc.pulsez.app.importer.CardSourceTypes
import cc.pulsez.app.script.Fts4ScriptSearchStore
import cc.pulsez.app.script.ScriptSectionDraft
import cc.pulsez.app.ui.copy.CardPackCopy
import cc.pulsez.cardpack.CardNormalizer
import cc.pulsez.cardpack.OpenCard
import cc.pulsez.cardpack.PngCardCodec
import cc.pulsez.cardpack.PngCardReadResult
import cc.pulsez.cardpack.ZipCardPackCodec
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CardRoleplayExportAndCleanupTest {

    private lateinit var context: Context
    private lateinit var db: PulsezDatabase
    private lateinit var storeRoot: File
    private lateinit var cacheRoot: File
    private lateinit var store: AttachmentStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, PulsezDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        storeRoot = kotlin.io.path.createTempDirectory("pulsez-export-store").toFile()
        cacheRoot = kotlin.io.path.createTempDirectory("pulsez-export-cache").toFile()
        store = AttachmentStore(storeRoot)
        AttachmentStore.install(store)
        runBlocking { SettingsStore(context).update { it.clear() } }
    }

    @After
    fun tearDown() {
        AttachmentStore.resetForTest()
        db.close()
        storeRoot.deleteRecursively()
        cacheRoot.deleteRecursively()
    }

    @Test
    fun `per-character roleplay override takes precedence over global creativeMode without polluting other roles`() = runBlocking {
        val settingsStore = SettingsStore(context)
        val cardCharId = "card-role-1"
        val normalCharId = "normal-role-1"

        settingsStore.setCreativeMode(false)
        settingsStore.setRoleplayOverride(cardCharId, true)

        val afterEnable = settingsStore.flow.first()
        assertFalse(afterEnable.creativeMode)
        assertTrue(afterEnable.isRoleplayEnabledFor(cardCharId))
        assertFalse(afterEnable.isRoleplayEnabledFor(normalCharId))

        // ChatEngine.buildPersonaLayer 依据生效入戏开关决定是否注入创作层
        val cardEntity = CharacterEntity(
            id = cardCharId,
            name = "顾言",
            avatarUri = null,
            persona = "老街书店老板",
            greeting = null,
            styleSamples = null,
            userName = null,
            systemPromptOverride = null,
            protocolEnabled = true,
            sourceType = CardSourceTypes.CARD_PNG,
            sourceRef = null,
            rawImported = null,
            emoAssetDir = null,
            createdAt = 1L,
            updatedAt = 1L,
        )
        val layerEnabled = ChatEngine.buildPersonaLayer(
            cardEntity,
            creativeMode = afterEnable.isRoleplayEnabledFor(cardCharId),
        )
        val layerNormal = ChatEngine.buildPersonaLayer(
            cardEntity.copy(id = normalCharId),
            creativeMode = afterEnable.isRoleplayEnabledFor(normalCharId),
        )
        assertTrue(layerEnabled.contains(CreativeMode.layer()))
        assertFalse(layerNormal.contains(CreativeMode.layer()))

        // 全局开启时，单独把角色设出戏也必须优先生效
        settingsStore.setCreativeMode(true)
        settingsStore.setRoleplayOverride(cardCharId, false)
        val afterDisable = settingsStore.flow.first()
        assertTrue(afterDisable.creativeMode)
        assertFalse(afterDisable.isRoleplayEnabledFor(cardCharId))
        assertTrue(afterDisable.isRoleplayEnabledFor(normalCharId))

        // 背景显隐与明暗缓存持久化及删除清理
        settingsStore.setBackgroundHidden(cardCharId, true)
        settingsStore.setBackgroundLuminance("$cardCharId|attachments/card_$cardCharId.jpg", isDark = true)
        val withBgPrefs = settingsStore.flow.first()
        assertFalse(withBgPrefs.isBackgroundVisibleFor(cardCharId))
        assertEquals(true, withBgPrefs.backgroundLuminanceCache["$cardCharId|attachments/card_$cardCharId.jpg"])

        settingsStore.clearRoleOverrides(listOf(cardCharId))
        val cleared = settingsStore.flow.first()
        assertFalse(cardCharId in cleared.roleplayEnabledIds)
        assertFalse(cardCharId in cleared.roleplayDisabledIds)
        assertTrue(cleared.isBackgroundVisibleFor(cardCharId))
        assertNull(cleared.backgroundLuminanceCache["$cardCharId|attachments/card_$cardCharId.jpg"])
    }

    @Test
    fun `character deletion deletes card avatarUri and clearAll deletes export cache dir`() = runBlocking {
        val now = 1000L
        val charId = "card-del-1"
        val avatarRel = store.save(
            stream = ByteArrayInputStream(createJpgBytes()),
            id = "card_$charId",
            ext = "jpg",
        )
        assertTrue(store.path(avatarRel).isFile)

        val character = CharacterEntity(
            id = charId,
            name = "将被删除的角色",
            avatarUri = avatarRel,
            persona = "人设",
            greeting = null,
            styleSamples = null,
            userName = null,
            systemPromptOverride = null,
            protocolEnabled = true,
            sourceType = CardSourceTypes.CARD_ZIP,
            sourceRef = null,
            rawImported = null,
            emoAssetDir = null,
            createdAt = now,
            updatedAt = now,
        )
        db.characterDao().upsert(character)
        ChatRepository(db).ensureThread(charId, now)

        val deletions = CharacterDeletionRepository(db, searchStore = Fts4ScriptSearchStore(db))
        val result = deletions.deleteCharacters(listOf(charId), store)
        assertEquals(1, result.deletedCount)
        assertEquals(0, result.pendingAttachmentFiles)
        assertFalse(store.path(avatarRel).exists())

        // 验证 cacheDir/export 在 ExportService.deleteTree 下被清理
        val exportDir = File(cacheRoot, CardExportService.EXPORT_CACHE_DIR_NAME).apply { mkdirs() }
        val staleZip = File(exportDir, "old.zip").apply { writeText("zip") }
        assertTrue(staleZip.isFile)
        val deleteStats = mutableListOf<String>()
        ExportService.deleteTree(exportDir) { target ->
            deleteStats += target.absolutePath
            target.deleteRecursively()
        }
        assertFalse(exportDir.exists())
        assertTrue(deleteStats.isNotEmpty())
    }

    @Test
    fun `export service produces valid open zip, tavern png, and worldbook json without leaking private fields`() {
        val coverRel = store.save(
            stream = ByteArrayInputStream(createJpgBytes()),
            id = "card_export_1",
            ext = "jpg",
        )
        val service = CardExportService(
            cacheDirProvider = { cacheRoot },
            attachmentStoreProvider = { store },
            fileProviderAuthority = "cc.pulsez.app.fileprovider",
        )

        val secretRawChatLog = "SECRET_USER_CHAT_LOG_DO_NOT_EXPORT"
        val cardInput = CardExportInput(
            characterName = "白芷",
            persona = "药铺掌柜。",
            greeting = "抓什么药？",
            // 模拟从粘贴聊天记录导入的角色：rawImported 含有隐私原文，导出必须物理隔离
            sourceType = "PASTE",
            rawImported = secretRawChatLog,
            avatarUri = coverRel,
            scriptDoc = ScriptDocEntity(
                id = "doc-1",
                threadId = "thread-1",
                title = "药铺设定",
                sourceFileName = null,
                sourceFormat = "WORLDBOOK",
                extraOutline = null,
                currentSectionIndex = 0,
                autoAdvance = false,
                turnsSinceAdvance = 0,
                lastAdvanceAssistantMessageId = null,
                previousSectionIndex = null,
                createdAt = 1L,
                updatedAt = 1L,
                status = ScriptDocStatus.ACTIVE,
                retrievalMode = ScriptRetrievalMode.LIBRARY,
                aiRoleMode = ScriptAiRoleMode.KEEP_SELF,
            ),
            scriptSections = listOf(
                ScriptSectionDraft(title = "草药柜", content = "三七与当归放在最上层。", isOutline = false),
            ),
        )

        val zipOut = ByteArrayOutputStream()
        val zipOutcome = service.exportOpenRoleZip(cardInput, zipOut)
        assertTrue(zipOutcome is CardExportOutcome.Success)
        val zipFile = File(cacheRoot, "out.zip").apply { writeBytes(zipOut.toByteArray()) }
        val unpacked = ZipCardPackCodec.unpack(zipFile)
        assertEquals("白芷", unpacked.card.name)
        assertEquals("药铺掌柜。", unpacked.card.description)
        assertEquals("抓什么药？", unpacked.card.firstMes)
        assertTrue(unpacked.manifest.privacyScrubbed)
        assertNotNull(unpacked.cover)
        assertNotNull(unpacked.lorebook)
        assertEquals(1, unpacked.lorebook!!.entries.size)
        // 严防 rawImported 中的聊天记录漏出
        val encodedCardJson = CardNormalizer.encodeCardJson(unpacked.card)
        assertFalse(encodedCardJson.contains(secretRawChatLog))
        assertFalse((unpacked.readmeText ?: "").contains(secretRawChatLog))

        // 兼容导出酒馆 PNG
        val pngOut = ByteArrayOutputStream()
        val pngOutcome = service.exportTavernPng(cardInput, pngOut)
        assertTrue(pngOutcome is CardExportOutcome.Success)
        val pngRead = PngCardCodec.read(pngOut.toByteArray())
        assertTrue(pngRead is PngCardReadResult.Success)
        val parsedBack = CardNormalizer.parseCard((pngRead as PngCardReadResult.Success).jsonText)
        assertEquals("白芷", parsedBack.name)
        assertFalse(pngRead.jsonText.contains(secretRawChatLog))

        // 兼容导出世界书 JSON
        val wbOut = ByteArrayOutputStream()
        val wbOutcome = service.exportWorldbookJson(cardInput, wbOut)
        assertTrue(wbOutcome is CardExportOutcome.Success)
        val wbJson = wbOut.toByteArray().toString(StandardCharsets.UTF_8)
        val parsedWb = CardNormalizer.parseLorebook(wbJson)
        assertEquals(1, parsedWb.entries.size)
        assertTrue(parsedWb.entries.first().content.contains("三七与当归"))

        // 测试无封面与无世界书时的降级判断
        val bareInput = CardExportInput(
            characterName = "无图角色",
            persona = "简短人设",
            greeting = null,
            sourceType = "MANUAL",
            rawImported = null,
            avatarUri = null,
            scriptDoc = null,
            scriptSections = emptyList(),
        )
        assertFalse(service.canExportPng(bareInput))
        assertFalse(service.canExportWorldbook(bareInput))
    }

    @Test
    fun `P1-3 card export preserves public card rawExtras while isolating private userName, sourceRef, chat, memory, and key`() = runBlocking {
        val coverRel = store.save(
            stream = ByteArrayInputStream(createJpgBytes()),
            id = "card_export_p13",
            ext = "jpg",
        )
        val privateUserName = "PRIVATE_USER_NICKNAME_MARKER"
        val privateSourceRef = "content://private/doc/secret-path"
        val privateChatMarker = "PRIVATE_CHAT_MSG_MARKER"
        val privateMemoryMarker = "PRIVATE_MEMORY_FACT_MARKER"
        val privateApiKeyMarker = "FAKE_TEST_API_KEY_FOR_EXPORT_PRIVACY_ASSERTION"

        val publicCard = OpenCard(
            name = "青梧",
            description = "山间茶室主人。",
            firstMes = "茶刚沏好，请坐。",
            rawExtras = buildJsonObject {
                put("extensions", buildJsonObject { put("custom_plugin", JsonPrimitive("keep-me")) })
            },
        )
        val character = CharacterEntity(
            id = "char-p13",
            name = "青梧",
            avatarUri = coverRel,
            persona = "山间茶室主人。",
            greeting = "茶刚沏好，请坐。",
            styleSamples = null,
            userName = privateUserName,
            systemPromptOverride = null,
            protocolEnabled = true,
            sourceType = CardSourceTypes.CARD_PNG,
            sourceRef = privateSourceRef,
            rawImported = CardNormalizer.encodeCardJson(publicCard),
            emoAssetDir = null,
            createdAt = 100L,
            updatedAt = 100L,
        )
        db.characterDao().upsert(character)
        val thread = ChatRepository(db).ensureThread(character.id, 100L)
        db.messageDao().upsert(
            MessageEntity(
                id = "msg-priv",
                threadId = thread.id,
                segmentId = thread.activeSegmentId!!,
                role = "user",
                content = privateChatMarker,
                tokens = 10,
                emotion = null,
                status = "OK",
                draft = null,
                usageIn = null,
                usageOut = null,
                previousContent = null,
                createdAt = 101L,
            ),
        )
        db.memoryDao().insertAll(
            listOf(
                MemoryItemEntity(
                    id = "mem-priv",
                    threadId = thread.id,
                    kind = "FACT",
                    key = "secret_fact",
                    value = privateMemoryMarker,
                    confidence = 1f,
                    importance = 5,
                    happenedAt = null,
                    dueAt = null,
                    validFrom = 102L,
                    validTo = null,
                    firstSeenAt = 102L,
                    lastSeenAt = 102L,
                    sourceSegmentId = thread.activeSegmentId,
                    sourceMessageIds = "msg-priv",
                    status = "ACTIVE",
                    supersededBy = null,
                    characterId = null,
                ),
            ),
        )
        val settingsStore = SettingsStore(context)
        settingsStore.setChatEndpoint("https://example.invalid", privateApiKeyMarker)
        settingsStore.setChatKeyPresent(true)

        val service = CardExportService(
            cacheDirProvider = { cacheRoot },
            attachmentStoreProvider = { store },
            fileProviderAuthority = "cc.pulsez.app.fileprovider",
        )
        val cardInput = CardExportInput(
            characterName = character.name,
            persona = character.persona,
            greeting = character.greeting,
            sourceType = character.sourceType,
            rawImported = character.rawImported,
            avatarUri = character.avatarUri,
            scriptDoc = null,
            scriptSections = listOf(
                ScriptSectionDraft(title = "茶单", content = "龙井与白毫银针。", isOutline = false),
            ),
        )
        // 带一个 LIBRARY worldbook 覆盖 JSON 产物
        val libraryDoc = ScriptDocEntity(
            id = "doc-p13",
            threadId = thread.id,
            title = "茶室风物",
            sourceFileName = null,
            sourceFormat = "WORLDBOOK",
            extraOutline = null,
            currentSectionIndex = 0,
            autoAdvance = false,
            turnsSinceAdvance = 0,
            lastAdvanceAssistantMessageId = null,
            previousSectionIndex = null,
            createdAt = 100L,
            updatedAt = 100L,
            status = ScriptDocStatus.ACTIVE,
            retrievalMode = ScriptRetrievalMode.LIBRARY,
            aiRoleMode = ScriptAiRoleMode.KEEP_SELF,
        )
        val inputWithBook = cardInput.copy(scriptDoc = libraryDoc)

        val zipOut = ByteArrayOutputStream()
        assertTrue(service.exportOpenRoleZip(inputWithBook, zipOut) is CardExportOutcome.Success)
        val zipFile = File(cacheRoot, "p13.zip").apply { writeBytes(zipOut.toByteArray()) }
        val unpacked = ZipCardPackCodec.unpack(zipFile)
        val zipCardJson = CardNormalizer.encodeCardJson(unpacked.card)
        val zipLoreJson = CardNormalizer.encodeLorebookJson(unpacked.lorebook!!)
        val zipReadme = unpacked.readmeText.orEmpty()

        val pngOut = ByteArrayOutputStream()
        assertTrue(service.exportTavernPng(inputWithBook, pngOut) is CardExportOutcome.Success)
        val pngRead = PngCardCodec.read(pngOut.toByteArray()) as PngCardReadResult.Success

        val wbOut = ByteArrayOutputStream()
        assertTrue(service.exportWorldbookJson(inputWithBook, wbOut) is CardExportOutcome.Success)
        val wbJson = wbOut.toByteArray().toString(StandardCharsets.UTF_8)

        val privateMarkers = listOf(
            privateUserName,
            privateSourceRef,
            privateChatMarker,
            privateMemoryMarker,
            privateApiKeyMarker,
        )
        val allExportPayloads = listOf(zipCardJson, zipLoreJson, zipReadme, pngRead.jsonText, wbJson)
        for (payload in allExportPayloads) {
            for (marker in privateMarkers) {
                assertFalse("Export payload leaked private marker '$marker'", payload.contains(marker))
            }
        }
        assertTrue(zipCardJson.contains("custom_plugin"))
        assertTrue(pngRead.jsonText.contains("custom_plugin"))
        assertTrue(CardPackCopy.EXPORT_PRIVACY_NOTE.contains("导出不会自动附带你的本机聊天记录、记忆、你的称呼和密钥"))
        assertTrue(CardPackCopy.EXPORT_PRIVACY_NOTE.contains("原卡自带的公开扩展信息会原样保留"))
        assertTrue(CardPackCopy.EXPORT_PRIVACY_NOTE.contains("分享前请确认角色设定、世界书和剧本不含隐私内容"))
    }

    @Test
    fun `exportOpenRoleZip re-encodes cover to clean JPEG stripping EXIF and PNG tEXt metadata`() = runBlocking {
        val service = CardExportService(
            cacheDirProvider = { cacheRoot },
            attachmentStoreProvider = { store },
            fileProviderAuthority = "cc.pulsez.app.fileprovider",
        )

        // 构造带假 tEXt 敏感标记的 PNG 原图 + 带 APP1 EXIF 敏感标记的 JPEG 原图
        val baseBmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        val basePngBytes = ByteArrayOutputStream().use { out ->
            baseBmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            baseBmp.recycle()
            out.toByteArray()
        }
        val dirtyMarker = "EXIF_GPS_SECRET_39_116"
        val dirtyPngOut = ByteArrayOutputStream()
        PngCardCodec.write(
            pngInput = ByteArrayInputStream(basePngBytes),
            output = dirtyPngOut,
            charaJson = """{"name":"dirty","description":"$dirtyMarker"}""",
            ccv3Json = """{"spec":"chara_card_v3","data":{"name":"dirty","description":"$dirtyMarker"}}""",
        )
        val dirtyPngBytes = dirtyPngOut.toByteArray()
        assertTrue(PngCardCodec.read(dirtyPngBytes) is PngCardReadResult.Success)

        val savedRel = store.save(
            stream = ByteArrayInputStream(dirtyPngBytes),
            id = "cover_p2a_dirty_png",
            ext = "png",
        )
        val input = CardExportInput(
            characterName = "测试角色",
            persona = "干净人设",
            greeting = "你好",
            sourceType = "MANUAL",
            rawImported = null,
            avatarUri = savedRel,
            scriptDoc = null,
            scriptSections = emptyList(),
        )

        val zipOut = ByteArrayOutputStream()
        assertTrue(service.exportOpenRoleZip(input, zipOut) is CardExportOutcome.Success)
        val zipFile = File(cacheRoot, "clean-cover.zip").apply { writeBytes(zipOut.toByteArray()) }
        val unpacked = ZipCardPackCodec.unpack(zipFile)

        val cover = unpacked.cover
        assertNotNull(cover)
        assertEquals("jpg", cover!!.extension)
        val coverStr = String(cover.bytes, StandardCharsets.ISO_8859_1)
        assertFalse("Exported cover still contains dirty metadata marker", coverStr.contains(dirtyMarker))
        assertFalse("Exported cover still contains chara chunk", coverStr.contains("chara"))

        // 再验证带 APP1 EXIF 明文标记的 JPEG 封面在导出后也被彻底剥离
        val rawJpg = createJpgBytes()
        val exifPayload = "Exif\u0000\u0000$dirtyMarker".toByteArray(StandardCharsets.ISO_8859_1)
        val segLen = exifPayload.size + 2
        val dirtyJpgBytes = ByteArrayOutputStream().apply {
            write(rawJpg, 0, 2) // SOI: FF D8
            write(0xFF)
            write(0xE1) // APP1
            write((segLen ushr 8) and 0xFF)
            write(segLen and 0xFF)
            write(exifPayload)
            write(rawJpg, 2, rawJpg.size - 2)
        }.toByteArray()
        assertTrue(String(dirtyJpgBytes, StandardCharsets.ISO_8859_1).contains(dirtyMarker))

        val savedJpgRel = store.save(
            stream = ByteArrayInputStream(dirtyJpgBytes),
            id = "cover_p2a_dirty_jpg",
            ext = "jpg",
        )
        val jpgZipOut = ByteArrayOutputStream()
        assertTrue(service.exportOpenRoleZip(input.copy(avatarUri = savedJpgRel), jpgZipOut) is CardExportOutcome.Success)
        val jpgZipFile = File(cacheRoot, "clean-jpg-cover.zip").apply { writeBytes(jpgZipOut.toByteArray()) }
        val jpgUnpacked = ZipCardPackCodec.unpack(jpgZipFile)
        assertNotNull(jpgUnpacked.cover)
        assertEquals("jpg", jpgUnpacked.cover!!.extension)
        assertFalse(
            "Exported JPEG cover still contains EXIF marker",
            String(jpgUnpacked.cover!!.bytes, StandardCharsets.ISO_8859_1).contains(dirtyMarker),
        )

        // 不可解码的脏字节封面：在真机上 BitmapFactory.decodeFile 返回 null 会跳过封面；
        // Robolectric ShadowBitmapFactory 默认会合成占位图，但不论哪种情况都绝不能原样带出原始脏字节
        val corruptBytes = "EXIF_RAW_CORRUPT_NOT_AN_IMAGE".toByteArray(StandardCharsets.UTF_8)
        val savedCorruptRel = store.save(
            stream = ByteArrayInputStream(corruptBytes),
            id = "cover_p2a_corrupt_jpg",
            ext = "jpg",
        )
        val corruptZipOut = ByteArrayOutputStream()
        assertTrue(
            service.exportOpenRoleZip(input.copy(avatarUri = savedCorruptRel), corruptZipOut) is CardExportOutcome.Success,
        )
        val corruptZipFile = File(cacheRoot, "corrupt-cover.zip").apply { writeBytes(corruptZipOut.toByteArray()) }
        val corruptUnpacked = ZipCardPackCodec.unpack(corruptZipFile)
        corruptUnpacked.cover?.let { exportedCover ->
            assertFalse(
                "Corrupt cover leaked raw dirty bytes",
                String(exportedCover.bytes, StandardCharsets.ISO_8859_1).contains("EXIF_RAW_CORRUPT_NOT_AN_IMAGE"),
            )
        }
        Unit
    }

    private fun createJpgBytes(): ByteArray {
        val bmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.CYAN)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
        bmp.recycle()
        return out.toByteArray()
    }
}
