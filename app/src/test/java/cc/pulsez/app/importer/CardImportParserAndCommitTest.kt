package cc.pulsez.app.importer

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cc.pulsez.app.data.attachments.AttachmentStore
import cc.pulsez.app.data.db.AttachmentStatus
import cc.pulsez.app.data.db.PulsezDatabase
import cc.pulsez.app.data.db.ScriptAiRoleMode
import cc.pulsez.app.data.db.ScriptRetrievalMode
import cc.pulsez.app.data.repo.ImportRepository
import cc.pulsez.app.script.Fts4ScriptSearchStore
import cc.pulsez.app.ui.copy.CardPackCopy
import cc.pulsez.cardpack.OpenCard
import cc.pulsez.cardpack.OpenLorebook
import cc.pulsez.cardpack.OpenLorebookEntry
import cc.pulsez.cardpack.OpenRoleCoverAsset
import cc.pulsez.cardpack.OpenRoleScriptChunkWriter
import cc.pulsez.cardpack.OpenRoleScriptPack
import cc.pulsez.cardpack.PngCardCodec
import cc.pulsez.cardpack.ZipCardPackCodec
import cc.pulsez.cardpack.ZipPackLimits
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
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CardImportParserAndCommitTest {

    private lateinit var context: Context
    private lateinit var db: PulsezDatabase
    private lateinit var storeRoot: File
    private lateinit var store: AttachmentStore
    private lateinit var tempDir: File
    private lateinit var imports: ImportRepository
    private lateinit var searchStore: Fts4ScriptSearchStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, PulsezDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        storeRoot = kotlin.io.path.createTempDirectory("pulsez-card-store").toFile()
        store = AttachmentStore(storeRoot)
        AttachmentStore.install(store)
        tempDir = kotlin.io.path.createTempDirectory("pulsez-card-temp").toFile()
        searchStore = Fts4ScriptSearchStore(db)
        imports = ImportRepository(db, searchStore)
    }

    @After
    fun tearDown() {
        AttachmentStore.resetForTest()
        db.close()
        storeRoot.deleteRecursively()
        tempDir.deleteRecursively()
    }

    @Test
    fun `png card import saves cover as jpg with SENT attachment and seeds greeting without empty script_doc`() = runBlocking {
        val card = OpenCard(
            name = "苏离",
            description = "守灯人。{{char}} 住在北塔，喜欢{{user}}带来的热茶。",
            personality = "冷静克制",
            scenario = "暴风雪夜的灯塔",
            firstMes = "门外风太大，快进来吧，{{user}}。",
            alternateGreetings = listOf("等很久了，{{user}}。", "今天灯塔的火光很亮。"),
            systemPrompt = "始终用第二人称描写周围环境。",
            postHistoryInstructions = "保持克制温柔的语气。",
            creatorNotes = "作者备注：请勿放进模型设定",
        )
        val rawPng = createSolidPngBytes(120, 160, Color.DKGRAY)
        val pngOut = ByteArrayOutputStream()
        PngCardCodec.write(
            pngInput = ByteArrayInputStream(rawPng),
            output = pngOut,
            charaJson = card.toTavernV2Json(),
            ccv3Json = card.toTavernV3Json(),
        )

        val outcome = CardImportParser.parsePngBytes(pngOut.toByteArray())
        assertTrue(outcome is CardParseOutcome.Card)
        val parsed = (outcome as CardParseOutcome.Card).parsed
        assertEquals(CardSourceTypes.CARD_PNG, parsed.sourceType)
        assertEquals("苏离", parsed.name)
        assertTrue(parsed.hasExtraRules)
        assertTrue(parsed.creatorNotes.contains("作者备注"))
        assertEquals(3, parsed.alternateGreetings.size)
        assertTrue(parsed.librarySections.isEmpty())

        // 默认不启用额外扮演规则；creatorNotes 绝不进人设
        val commitWithoutRules = imports.commitCharacterCard(
            parsed = parsed,
            applyExtraRules = false,
            attachmentStore = store,
            tempDir = tempDir,
        )
        val char1 = commitWithoutRules.character
        assertEquals("attachments/card_${char1.id}.jpg", char1.avatarUri)
        assertTrue(store.path(char1.avatarUri!!).isFile)
        assertNull(char1.systemPromptOverride)
        assertFalse(char1.persona.contains("作者备注"))
        assertFalse(char1.persona.contains("始终用第二人称"))
        assertNotNull(char1.rawImported)
        assertTrue(char1.rawImported!!.contains("alternate_greetings"))

        // 封面附件行必须是 SENT 且无 messageId，确保不会被启动孤儿清理误删
        val attachmentRow = db.attachmentDao().byId("card_${char1.id}")
        assertNotNull(attachmentRow)
        assertEquals(AttachmentStatus.SENT, attachmentRow!!.status)
        assertNull(attachmentRow.messageId)
        assertEquals(commitWithoutRules.thread.id, attachmentRow.ownerThreadId)

        // 纯角色卡绝不强建空 script_doc
        assertNull(commitWithoutRules.scriptDoc)
        assertNull(db.scriptDao().docByThread(commitWithoutRules.thread.id))

        // 首条助手开场白已落入开放段
        val messages = db.messageDao().tail(commitWithoutRules.thread.id, 10)
        assertEquals(1, messages.size)
        assertEquals("assistant", messages.first().role)
        assertEquals("门外风太大，快进来吧，你。", messages.first().content)

        // 用户勾选启用额外扮演规则时，合入 persona 且不覆写掉核心人设
        val commitWithRules = imports.commitCharacterCard(
            parsed = parsed,
            applyExtraRules = true,
            attachmentStore = store,
            tempDir = tempDir,
        )
        assertNull(commitWithRules.character.systemPromptOverride)
        assertTrue(commitWithRules.character.persona.contains("守灯人"))
        assertTrue(commitWithRules.character.persona.contains("始终用第二人称"))
        assertTrue(commitWithRules.character.persona.contains("保持克制温柔的语气"))
    }

    @Test
    fun `im compressed jpeg or plain png without card metadata returns plain language error`() {
        val plainPng = createSolidPngBytes(64, 64, Color.BLUE)
        val pngOutcome = CardImportParser.parsePngBytes(plainPng)
        assertTrue(pngOutcome is CardParseOutcome.Error)
        assertEquals(CardPackCopy.IM_COMPRESSED_CARD_ERROR, (pngOutcome as CardParseOutcome.Error).message)

        val jpgOut = ByteArrayOutputStream()
        val bmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        bmp.compress(Bitmap.CompressFormat.JPEG, 80, jpgOut)
        bmp.recycle()
        val jpgOutcome = CardImportParser.parsePngBytes(jpgOut.toByteArray())
        assertTrue(jpgOutcome is CardParseOutcome.Error)
        assertEquals(CardPackCopy.IM_COMPRESSED_CARD_ERROR, (jpgOutcome as CardParseOutcome.Error).message)
    }

    @Test
    fun `worldbook splits constant entries by insertion order and overflows beyond 40000 chars into library fts`() = runBlocking {
        val longBlockA = "甲".repeat(25_000)
        val longBlockB = "乙".repeat(20_000)
        val lorebook = OpenLorebook(
            name = "北境设定集",
            entries = listOf(
                OpenLorebookEntry(
                    comment = "后置常驻",
                    content = longBlockB,
                    constant = true,
                    insertionOrder = 20,
                ),
                OpenLorebookEntry(
                    comment = "前置常驻",
                    content = longBlockA,
                    constant = true,
                    insertionOrder = 10,
                ),
                OpenLorebookEntry(
                    comment = "银月协会",
                    keys = listOf("银月", "密令"),
                    content = "银月协会只在午夜敲响三下钟声后开门。",
                    constant = false,
                    insertionOrder = 30,
                ),
            ),
        )
        val card = OpenCard(
            name = "白霜",
            description = "北境向导。",
            characterBook = lorebook,
        )

        val parsed = CardImportParser.buildParsedCard(
            card = card,
            lorebook = lorebook,
            extraScriptSections = emptyList(),
            coverBytes = null,
            sourceKind = CardSourceKind.JSON,
        )
        assertTrue(parsed.basePersona.contains("前置常驻"))
        assertFalse(parsed.basePersona.contains("后置常驻"))
        assertTrue(parsed.overflowedToLibrary)
        // 溢出部分（乙*20000）+ 按需条目（银月协会）共 2 条进资料库，一条不丢
        assertEquals(2, parsed.librarySections.size)
        assertTrue(parsed.librarySections.any { it.title == "后置常驻" && it.content.contains(longBlockB) })

        val commit = imports.commitCharacterCard(parsed = parsed)
        val doc = commit.scriptDoc
        assertNotNull(doc)
        assertEquals(ScriptRetrievalMode.LIBRARY, doc!!.retrievalMode)
        assertEquals(ScriptAiRoleMode.KEEP_SELF, doc.aiRoleMode)
        assertFalse(doc.autoAdvance)

        val hits = cc.pulsez.app.script.ScriptRepository(db, searchStore)
            .searchSectionsByTitleAndContent(doc.id, "密令")
        assertTrue(hits.any { it.meta.title == "银月协会" })
    }

    @Test
    fun `zip open role pack and standalone worldbook json parse cleanly`() = runBlocking {
        val coverPng = createVariedPngBytes(32, 32)
        val card = OpenCard(
            name = "夏岚",
            description = "咖啡馆老板。",
            firstMes = "先坐会儿？",
        )
        val lorebook = OpenLorebook(
            name = "街区档案",
            entries = listOf(
                OpenLorebookEntry(
                    comment = "旧唱片机",
                    keys = listOf("黑胶"),
                    content = "吧台角落放着一台坏了一半的唱机。",
                    constant = false,
                    insertionOrder = 1,
                ),
            ),
        )
        val zipBytes = ZipCardPackCodec.packToBytes(
            card = card,
            lorebook = lorebook,
            scripts = OpenRoleScriptPack(
                title = "街区档案",
                chunks = listOf(OpenRoleScriptChunkWriter.fromText("001.txt", "雨夜插曲", "窗外正下小雨。")),
            ),
            cover = OpenRoleCoverAsset("png", coverPng),
            privacyScrubbed = true,
        )
        val zipFile = File(tempDir, "role.zip").apply { writeBytes(zipBytes) }

        val zipOutcome = CardImportParser.parseZipFile(zipFile)
        val unpackDetail = if (zipOutcome !is CardParseOutcome.Card) {
            runCatching { ZipCardPackCodec.unpack(zipFile) }.exceptionOrNull()?.stackTraceToString()
        } else {
            null
        }
        assertTrue("zipOutcome=$zipOutcome unpackErr=$unpackDetail", zipOutcome is CardParseOutcome.Card)
        val parsed = (zipOutcome as CardParseOutcome.Card).parsed
        assertEquals(CardSourceTypes.CARD_ZIP, parsed.sourceType)
        assertNotNull(parsed.coverBytes)
        assertEquals(2, parsed.librarySections.size)

        val standaloneJson = lorebook.toSillyTavernWorldInfoJson(prettyPrint = true)
        val worldOutcome = CardImportParser.parseJsonTextOrNull(standaloneJson)
        assertTrue(worldOutcome is CardParseOutcome.StandaloneWorldbook)
        val standalone = worldOutcome as CardParseOutcome.StandaloneWorldbook
        assertEquals(1, standalone.sections.size)
        assertEquals("旧唱片机", standalone.sections.first().title)
    }

    @Test
    fun `image bounds validation enforces 4096 edge, 16MP total, and 10 to 1 aspect ratio`() {
        assertTrue(CardImageProcessor.validateDimensions(1536, 1536))
        assertTrue(CardImageProcessor.validateDimensions(4000, 4000))
        assertFalse(CardImageProcessor.validateDimensions(4096, 4096)) // > 16,000,000 px
        assertFalse(CardImageProcessor.validateDimensions(4097, 100)) // > 4096 edge
        assertFalse(CardImageProcessor.validateDimensions(2000, 100)) // 20:1 > 10:1
        assertFalse(CardImageProcessor.validateDimensions(0, 100))
    }

    @Test
    fun `CardPackCopy satisfies AGENTS copy redlines without banned words`() {
        val copies = listOf(
            CardPackCopy.IM_COMPRESSED_CARD_ERROR,
            CardPackCopy.UNSUPPORTED_IMAGE_CARD_ERROR,
            CardPackCopy.INVALID_ZIP_PACK_ERROR,
            CardPackCopy.EXTRA_RULES_TOGGLE_LABEL,
            CardPackCopy.EXTRA_RULES_TOGGLE_HINT,
            CardPackCopy.CREATOR_NOTES_LABEL,
            CardPackCopy.WORLDBOOK_OVERFLOW_NOTICE,
            CardPackCopy.WORLDBOOK_STANDALONE_IMPORTED,
            CardPackCopy.WORLDBOOK_EMPTY_ERROR,
            CardPackCopy.EXPORT_PRIVACY_NOTE,
            CardPackCopy.EXPORT_FAILED,
            CardPackCopy.EXPORT_PNG_UNAVAILABLE,
            CardPackCopy.EXPORT_WORLDBOOK_UNAVAILABLE,
        )
        val banned = listOf(
            "token", "上下文", "窗口", "向量", "embedding", "缓存",
            "关键词", "记忆检索", "记忆系统", "Baton", "片", "我们",
            "亲", "小可爱", "您好", "她", "他", "system_prompt", "post_history_instructions",
        )
        for (text in copies) {
            for (word in banned) {
                assertFalse("Copy contains banned word '$word': $text", text.contains(word, ignoreCase = true))
            }
        }
    }

    @Test
    fun `P1-2 sanitizes malicious charName, nickname, worldbook titles, keys, and scripts txt chunks`() {
        val maliciousCard = OpenCard(
            name = "苏离<script>alert('name')</script>\u0007",
            nickname = "阿离<img src=x onerror=alert('nick')>",
            description = "你好，{{char}}！<iframe src=\"https://evil.example\"></iframe>",
            firstMes = "{{char}}递给你一杯热茶。<script>alert('greet')</script>",
            characterBook = OpenLorebook(
                name = "北境<script>alert('wb')</script>档案\u001B",
                entries = listOf(
                    OpenLorebookEntry(
                        comment = "条目<script>alert('c')</script>标题",
                        name = "备用名<iframe>x</iframe>",
                        keys = listOf("密钥<script>alert('k')</script>词"),
                        secondaryKeys = listOf("副词<img src=x onerror=bad()>"),
                        content = "{{char}}在这里记录了{{// 隐藏批注}}秘密。",
                        constant = false,
                        insertionOrder = 1,
                    ),
                ),
            ),
        )
        val zipBytes = ZipCardPackCodec.packToBytes(
            card = maliciousCard,
            lorebook = maliciousCard.characterBook,
            scripts = OpenRoleScriptPack(
                title = "剧本<script>alert(1)</script>",
                chunks = listOf(
                    OpenRoleScriptChunkWriter.fromText(
                        fileName = "001.txt",
                        title = "章节<script>alert('chunkTitle')</script>一",
                        text = "@@depth 0\n{{// 内部提示}}\n{{char}}走近窗边。<script>alert('chunk')</script><img src=x onerror=alert(9)>",
                    ),
                ),
            ),
            privacyScrubbed = true,
        )
        val zipFile = File(tempDir, "malicious-role.zip").apply { writeBytes(zipBytes) }

        val outcome = CardImportParser.parseZipFile(zipFile)
        assertTrue(outcome is CardParseOutcome.Card)
        val parsed = (outcome as CardParseOutcome.Card).parsed

        assertEquals("苏离", parsed.name)
        assertFalse(parsed.name.contains("<script", ignoreCase = true))
        assertFalse(parsed.name.contains('\u0007'))

        assertEquals("北境档案", parsed.worldbookTitle)
        assertFalse(parsed.worldbookTitle.contains("<script", ignoreCase = true))
        assertFalse(parsed.worldbookTitle.contains('\u001B'))

        assertTrue(parsed.basePersona.contains("阿离"))
        assertFalse(parsed.basePersona.contains("<iframe", ignoreCase = true))
        assertFalse(parsed.basePersona.contains("<img", ignoreCase = true))
        assertFalse(parsed.basePersona.contains("onerror", ignoreCase = true))

        assertTrue(parsed.firstGreeting.contains("阿离"))
        assertFalse(parsed.firstGreeting.contains("<script", ignoreCase = true))

        assertEquals(2, parsed.librarySections.size)
        val wbSection = parsed.librarySections[0]
        assertEquals("条目标题", wbSection.title)
        assertFalse(wbSection.content.contains("<script", ignoreCase = true))
        assertFalse(wbSection.content.contains("<img", ignoreCase = true))
        assertFalse(wbSection.content.contains("onerror", ignoreCase = true))
        assertFalse(wbSection.content.contains("隐藏批注"))
        assertTrue(wbSection.content.contains("密钥词"))
        assertTrue(wbSection.content.contains("阿离"))

        val scriptSection = parsed.librarySections[1]
        assertEquals("章节一", scriptSection.title)
        assertFalse(scriptSection.title.contains("<script", ignoreCase = true))
        assertFalse(scriptSection.content.contains("<script", ignoreCase = true))
        assertFalse(scriptSection.content.contains("<img", ignoreCase = true))
        assertFalse(scriptSection.content.contains("onerror", ignoreCase = true))
        assertFalse(scriptSection.content.contains("内部提示"))
        assertFalse(scriptSection.content.contains("@@depth"))
        assertTrue(scriptSection.content.contains("阿离走近窗边。"))
    }

    @Test
    fun `plain zip containing single PNG role card parses as Card with cover`() {
        val card = OpenCard(
            name = "林溪",
            description = "旧书店老板。",
            firstMes = "要找哪本书？",
        )
        val pngBytes = createEncodedCardPngBytes(card)
        val plainZip = File(tempDir, "wechat-forwarded-card.zip")
        ZipOutputStream(FileOutputStream(plainZip)).use { zos ->
            zos.putNextEntry(ZipEntry("__MACOSX/._林溪.png"))
            zos.write("appledouble".toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry(".DS_Store"))
            zos.write("dsstore".toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("林溪.png"))
            zos.write(pngBytes)
            zos.closeEntry()
        }

        val outcome = CardImportParser.parseZipFile(plainZip)
        assertTrue("Expected Card outcome, got $outcome", outcome is CardParseOutcome.Card)
        val parsed = (outcome as CardParseOutcome.Card).parsed
        assertEquals(CardSourceTypes.CARD_ZIP, parsed.sourceType)
        assertEquals("林溪", parsed.name)
        assertTrue(parsed.basePersona.contains("旧书店老板。"))
        assertEquals("要找哪本书？", parsed.firstGreeting)
        assertNotNull(parsed.coverBytes)
        assertTrue(parsed.coverBytes!!.contentEquals(pngBytes))
    }

    @Test
    fun `plain zip containing PNG role card and standalone worldbook JSON merges lorebook`() {
        val card = OpenCard(
            name = "沈砚",
            description = "古钟修理师。",
            firstMes = "听，齿轮在响。",
        )
        val lorebook = OpenLorebook(
            name = "钟楼秘录",
            entries = listOf(
                OpenLorebookEntry(
                    comment = "发条密室",
                    keys = listOf("发条", "密室"),
                    content = "钟楼三层藏着一把铜钥匙。",
                    constant = false,
                    insertionOrder = 1,
                ),
            ),
        )
        val pngBytes = createEncodedCardPngBytes(card)
        val worldbookJson = lorebook.toSillyTavernWorldInfoJson(prettyPrint = true)
            .toByteArray(StandardCharsets.UTF_8)

        val plainZip = File(tempDir, "card-and-worldbook.zip")
        ZipOutputStream(FileOutputStream(plainZip)).use { zos ->
            zos.putNextEntry(ZipEntry("01-card.png"))
            zos.write(pngBytes)
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("02-worldbook.json"))
            zos.write(worldbookJson)
            zos.closeEntry()
        }

        val outcome = CardImportParser.parseZipFile(plainZip)
        assertTrue("Expected Card outcome, got $outcome", outcome is CardParseOutcome.Card)
        val parsed = (outcome as CardParseOutcome.Card).parsed
        assertEquals(CardSourceTypes.CARD_ZIP, parsed.sourceType)
        assertEquals("沈砚", parsed.name)
        assertEquals("钟楼秘录", parsed.worldbookTitle)
        assertEquals(1, parsed.librarySections.size)
        assertEquals("发条密室", parsed.librarySections.first().title)
        assertTrue(parsed.librarySections.first().content.contains("铜钥匙"))
        assertTrue(parsed.normalizedCardJson.contains("发条密室"))
    }

    @Test
    fun `plain zip with Zip Slip path traversal entry is rejected`() {
        val card = OpenCard(name = "合法卡", description = "测试", firstMes = "你好")
        val pngBytes = createEncodedCardPngBytes(card)
        val slipZip = File(tempDir, "zip-slip.zip")
        ZipOutputStream(FileOutputStream(slipZip)).use { zos ->
            zos.putNextEntry(ZipEntry("../../evil.png"))
            zos.write(pngBytes)
            zos.closeEntry()
        }

        val outcome = CardImportParser.parseZipFile(slipZip)
        assertTrue("Expected Error outcome, got $outcome", outcome is CardParseOutcome.Error)
        assertEquals(CardPackCopy.INVALID_ZIP_PACK_ERROR, (outcome as CardParseOutcome.Error).message)
    }

    @Test
    fun `plain zip fallback rejects single PNG entry exceeding maxCoverBytes`() {
        val oversizedPng = ByteArray(2048) { (it and 0xFF).toByte() }
        val zipFile = File(tempDir, "oversized-png.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            zos.putNextEntry(ZipEntry("cover.png"))
            zos.write(oversizedPng)
            zos.closeEntry()
        }

        val outcome = CardImportParser.parsePlainZipFallback(
            zipFile = zipFile,
            limits = ZipPackLimits(maxCoverBytes = 1024L),
        )
        assertTrue("Expected Error outcome, got $outcome", outcome is CardParseOutcome.Error)
        assertEquals(CardPackCopy.INVALID_ZIP_PACK_ERROR, (outcome as CardParseOutcome.Error).message)
    }

    @Test
    fun `plain zip fallback rejects high compression ratio bomb exceeding 50 to 1`() {
        val card = OpenCard(
            name = "压缩比校验卡",
            description = "测试压缩比上限",
            firstMes = "你好。",
        )
        val pngBytes = createEncodedCardPngBytes(card)

        // 先用有效角色卡 + 中等压缩比世界书证明默认限额（50:1）可正常导入，收紧至 2:1 后被拒
        val moderateBook = OpenLorebook(
            name = "中等压缩比世界书",
            entries = listOf(
                OpenLorebookEntry(
                    comment = "条目",
                    keys = listOf("钟楼"),
                    content = "发条齿轮与钟楼秘录。".repeat(80),
                    constant = false,
                    insertionOrder = 1,
                ),
            ),
        )
        val moderateZip = File(tempDir, "moderate-ratio-card.zip")
        ZipOutputStream(FileOutputStream(moderateZip)).use { zos ->
            zos.putNextEntry(ZipEntry("01-card.png"))
            zos.write(pngBytes)
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("02-worldbook.json"))
            zos.write(moderateBook.toSillyTavernWorldInfoJson(prettyPrint = true).toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
        }
        val moderateOk = CardImportParser.parseZipFile(moderateZip)
        assertTrue("正常 50:1 限额下有效角色卡应解析成功，实际: $moderateOk", moderateOk is CardParseOutcome.Card)
        assertEquals("压缩比校验卡", (moderateOk as CardParseOutcome.Card).parsed.name)

        val tightenedReject = CardImportParser.parsePlainZipFallback(
            zipFile = moderateZip,
            limits = ZipPackLimits(maxCompressionRatio = 2L),
        )
        assertTrue("收紧 maxCompressionRatio 至 2:1 应拒绝，实际: $tightenedReject", tightenedReject is CardParseOutcome.Error)
        assertEquals(CardPackCopy.INVALID_ZIP_PACK_ERROR, (tightenedReject as CardParseOutcome.Error).message)

        // 再用有效角色卡 + >50:1 高度重复世界书，证明放宽限额可成功解析，默认 50:1 限额下被拒
        val highRatioBook = OpenLorebook(
            name = "高压缩比世界书",
            entries = listOf(
                OpenLorebookEntry(
                    comment = "高重复条目",
                    keys = listOf("钟楼"),
                    content = "发条齿轮与钟楼秘录。".repeat(2_500),
                    constant = false,
                    insertionOrder = 1,
                ),
            ),
        )
        val highRatioZip = File(tempDir, "high-ratio-valid-card.zip")
        ZipOutputStream(FileOutputStream(highRatioZip)).use { zos ->
            zos.putNextEntry(ZipEntry("01-card.png"))
            zos.write(pngBytes)
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("02-worldbook.json"))
            zos.write(highRatioBook.toSillyTavernWorldInfoJson(prettyPrint = true).toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
        }
        val relaxedOk = CardImportParser.parsePlainZipFallback(
            zipFile = highRatioZip,
            limits = ZipPackLimits(maxCompressionRatio = 1_000L),
        )
        assertTrue("放宽 maxCompressionRatio 后高压缩比有效角色卡应解析成功，实际: $relaxedOk", relaxedOk is CardParseOutcome.Card)
        assertEquals("压缩比校验卡", (relaxedOk as CardParseOutcome.Card).parsed.name)

        val defaultReject = CardImportParser.parseZipFile(highRatioZip)
        assertTrue("默认 50:1 限额应拒绝 >50:1 样本，实际: $defaultReject", defaultReject is CardParseOutcome.Error)
        assertEquals(CardPackCopy.INVALID_ZIP_PACK_ERROR, (defaultReject as CardParseOutcome.Error).message)
    }

    @Test
    fun `plain zip fallback rejects total decompressed bytes exceeding maxTotalDecompressedBytes`() {
        val card = OpenCard(
            name = "累计字节校验卡",
            description = "测试累计解压上限",
            firstMes = "你好。",
        )
        val pngBytes = createEncodedCardPngBytes(card)
        val lorebook = OpenLorebook(
            name = "世界书",
            entries = listOf(
                OpenLorebookEntry(
                    comment = "条目",
                    keys = listOf("密钥"),
                    content = "这是一段用于测试累计解压字节上限的有效世界书内容。".repeat(20),
                    constant = false,
                    insertionOrder = 1,
                ),
            ),
        )
        val worldbookBytes = lorebook.toSillyTavernWorldInfoJson(prettyPrint = true)
            .toByteArray(StandardCharsets.UTF_8)

        val zipFile = File(tempDir, "total-limit-valid-card.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            zos.putNextEntry(ZipEntry("01-card.png"))
            zos.write(pngBytes)
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("02-worldbook.json"))
            zos.write(worldbookBytes)
            zos.closeEntry()
        }

        val singleEntryHeadroom = maxOf(pngBytes.size, worldbookBytes.size).toLong() + 1024L
        val exactTotalBytes = (pngBytes.size + worldbookBytes.size).toLong()

        val withinLimitOutcome = CardImportParser.parsePlainZipFallback(
            zipFile = zipFile,
            limits = ZipPackLimits(
                maxCoverBytes = singleEntryHeadroom,
                maxTextJsonBytes = singleEntryHeadroom,
                maxTotalDecompressedBytes = exactTotalBytes,
            ),
        )
        assertTrue("刚好满足累计上限时有效角色卡应解析成功，实际: $withinLimitOutcome", withinLimitOutcome is CardParseOutcome.Card)
        assertEquals("累计字节校验卡", (withinLimitOutcome as CardParseOutcome.Card).parsed.name)

        val exceededLimitOutcome = CardImportParser.parsePlainZipFallback(
            zipFile = zipFile,
            limits = ZipPackLimits(
                maxCoverBytes = singleEntryHeadroom,
                maxTextJsonBytes = singleEntryHeadroom,
                maxTotalDecompressedBytes = exactTotalBytes - 1L,
            ),
        )
        assertTrue("仅收紧 maxTotalDecompressedBytes 1 字节时应拒绝，实际: $exceededLimitOutcome", exceededLimitOutcome is CardParseOutcome.Error)
        assertEquals(CardPackCopy.INVALID_ZIP_PACK_ERROR, (exceededLimitOutcome as CardParseOutcome.Error).message)
    }

    @Test
    fun `plain zip fallback rejects duplicate entry names`() {
        val card = OpenCard(name = "重名卡", description = "测试", firstMes = "你好")
        val pngBytes = createEncodedCardPngBytes(card)
        val rawOut = ByteArrayOutputStream()
        ZipOutputStream(rawOut).use { zos ->
            zos.putNextEntry(ZipEntry("card_a.png"))
            zos.write(pngBytes)
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("card_b.png"))
            zos.write(pngBytes)
            zos.closeEntry()
        }
        // 将第二个条目名就地替换为同名 card_a.png，构造含重复条目的合法 ZIP 容器
        val patched = String(rawOut.toByteArray(), StandardCharsets.ISO_8859_1)
            .replace("card_b.png", "card_a.png")
            .toByteArray(StandardCharsets.ISO_8859_1)
        val dupZip = File(tempDir, "duplicate-entry.zip").apply { writeBytes(patched) }

        val outcome = CardImportParser.parseZipFile(dupZip)
        assertTrue("Expected Error outcome, got $outcome", outcome is CardParseOutcome.Error)
        assertEquals(CardPackCopy.INVALID_ZIP_PACK_ERROR, (outcome as CardParseOutcome.Error).message)
    }

    private fun createEncodedCardPngBytes(card: OpenCard): ByteArray {
        val rawPng = createVariedPngBytes(32, 32)
        val pngOut = ByteArrayOutputStream()
        PngCardCodec.write(
            pngInput = ByteArrayInputStream(rawPng),
            output = pngOut,
            charaJson = card.toTavernV2Json(),
            ccv3Json = card.toTavernV3Json(),
        )
        return pngOut.toByteArray()
    }

    private fun createSolidPngBytes(width: Int, height: Int, color: Int): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    private fun createVariedPngBytes(width: Int, height: Int): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val r = (x * 73 + y * 37) and 0xFF
                val g = (x * 19 + y * 97) and 0xFF
                val b = (x * 41 + y * 53) and 0xFF
                bmp.setPixel(x, y, Color.rgb(r, g, b))
            }
        }
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }
}
