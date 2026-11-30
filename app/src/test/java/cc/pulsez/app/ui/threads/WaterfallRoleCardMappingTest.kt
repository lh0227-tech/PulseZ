package cc.pulsez.app.ui.threads

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import cc.pulsez.app.AppContainer
import cc.pulsez.app.data.attachments.AttachmentStore
import cc.pulsez.app.data.db.CharacterEntity
import cc.pulsez.app.data.settings.SettingsStore
import cc.pulsez.app.importer.CardImportParser
import cc.pulsez.app.importer.CardSourceKind
import cc.pulsez.app.importer.CardSourceTypes
import cc.pulsez.app.media.ThumbnailCache
import cc.pulsez.app.ui.theme.PulsezTheme
import cc.pulsez.cardpack.OpenCard
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WaterfallRoleCardMappingTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context
    private var container: AppContainer? = null

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase("pulsez.db")
        SettingsStore(context).update { it.clear() }
        AttachmentStore.install(AttachmentStore.forContext(context))
    }

    @After
    fun tearDown() {
        ThumbnailCache.evictAll()
        runCatching { container?.database?.close() }
        AttachmentStore.resetForTest()
        File(context.filesDir, "attachments").deleteRecursively()
        context.deleteDatabase("pulsez.db")
    }

    @Test
    fun `extractCleanRoleSummary strips macros HTML and Markdown to at most two lines`() {
        val openCard = OpenCard(
            name = "灯塔守望者",
            nickname = "南风",
            description = "<script>alert(1)</script>**{{char}}** 守着海边灯塔。\n<START>\n# 第二行对 {{user}} 温柔微笑\n第三行不应出现",
            firstMes = "海风很大，要进来坐坐吗？",
        )
        val rawJson = cc.pulsez.cardpack.CardNormalizer.encodeCardJson(openCard)
        val entity = CharacterEntity(
            id = "c-clean",
            name = "灯塔守望者",
            avatarUri = null,
            persona = "fallback persona",
            greeting = null,
            styleSamples = null,
            userName = "阿明",
            systemPromptOverride = null,
            protocolEnabled = true,
            sourceType = CardSourceTypes.CARD_PNG,
            sourceRef = null,
            rawImported = rawJson,
            emoAssetDir = null,
            createdAt = 100L,
            updatedAt = 100L,
        )

        val summary = extractCleanRoleSummary(entity)
        assertTrue(summary.contains("南风"))
        assertTrue(summary.contains("阿明"))
        assertFalse(summary.contains("{{char}}"))
        assertFalse(summary.contains("{{user}}"))
        assertFalse(summary.contains("<START>"))
        assertFalse(summary.contains("<script>"))
        assertFalse(summary.contains("**"))
        assertFalse(summary.contains("第三行不应出现"))
        assertTrue(summary.lines().size <= 2)
    }

    @Test
    fun `threadsViewModel exposes resolved cover path summary and aspectRatio for card and plain text roles`() = runBlocking {
        val app = AppContainer(context)
        container = app

        val card = OpenCard(
            name = "云汐",
            description = "{{char}} 住在云端图书馆里，最喜欢整理旧书。",
            firstMes = "欢迎来到云端图书馆。",
        )
        val parsed = CardImportParser.buildParsedCard(
            card = card,
            lorebook = null,
            extraScriptSections = emptyList(),
            coverBytes = createPortraitPngBytes(),
            sourceKind = CardSourceKind.PNG,
        )
        val cardCommit = app.importRepository.commitCharacterCard(
            parsed = parsed,
            attachmentStore = app.attachmentStore,
            tempDir = File(context.cacheDir, "import-test"),
        )
        val (plainChar, _) = app.characters.createWithThread(name = "阿淮", persona = "温和的日常伙伴")

        val vm = ThreadsViewModel(app)
        awaitUntil { vm.state.value.directoryItems.size >= 2 }

        val dirCard = vm.state.value.directoryItems.first { it.id == cardCommit.character.id }
        val homeCard = vm.state.value.cards.first { it.id == cardCommit.character.id }
        assertNotNull(dirCard.avatarUri)
        assertTrue(File(dirCard.avatarUri!!).isFile)
        assertEquals(dirCard.avatarUri, homeCard.avatarUri)
        assertEquals(0.65f, dirCard.coverAspectRatio!!, 0.01f)
        assertEquals(0.65f, homeCard.coverAspectRatio!!, 0.01f)
        assertTrue(dirCard.summary.contains("云汐"))
        assertEquals(dirCard.summary, homeCard.summary)

        val dirPlain = vm.state.value.directoryItems.first { it.id == plainChar.id }
        val homePlain = vm.state.value.cards.first { it.id == plainChar.id }
        assertNull(dirPlain.avatarUri)
        assertNull(dirPlain.coverAspectRatio)
        assertNull(homePlain.avatarUri)
    }

    @Test
    fun `home and directory render mixed cover and plain text cards in staggered grid`() {
        val coverFile = File(context.cacheDir, "mixed-cover.png").apply {
            val bmp = Bitmap.createBitmap(100, 180, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.DKGRAY)
            }
            outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()
        }
        try {
            val now = System.currentTimeMillis()
            composeRule.setContent {
                PulsezTheme(darkTheme = false) {
                    AllCharactersScreen(
                        items = listOf(
                            CharacterDirectoryItem(
                                id = "cover-1",
                                name = "有封面角色",
                                imported = false,
                                lastSingleChatActivityAt = now,
                                createdAt = now,
                                avatarUri = coverFile.absolutePath,
                                summary = "第一行简介\n第二行简介",
                                coverAspectRatio = 0.65f,
                            ),
                            CharacterDirectoryItem(
                                id = "plain-1",
                                name = "纯文本角色",
                                imported = false,
                                lastSingleChatActivityAt = now - 1_000L,
                                createdAt = now - 1_000L,
                            ),
                            CharacterDirectoryItem(
                                id = "old-1",
                                name = "七天前老角色",
                                imported = false,
                                lastSingleChatActivityAt = now - 10L * 24 * 60 * 60 * 1000L,
                                createdAt = now - 10L * 24 * 60 * 60 * 1000L,
                            ),
                        ),
                        onOpen = {},
                        onBack = {},
                    )
                }
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithText("有封面角色").assertIsDisplayed()
            composeRule.onNodeWithText("第一行简介\n第二行简介").assertIsDisplayed()
            composeRule.onNodeWithText("纯文本角色").assertIsDisplayed()
            composeRule.onNodeWithText("7 天前的角色（1）").performScrollTo().assertIsDisplayed()
        } finally {
            coverFile.delete()
        }
    }

    @Test
    fun `home screen renders mixed cover and plain text cards in staggered grid`() {
        val coverFile = File(context.cacheDir, "home-mixed-cover.png").apply {
            val bmp = Bitmap.createBitmap(100, 140, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.DKGRAY)
            }
            outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()
        }
        try {
            composeRule.setContent {
                PulsezTheme(darkTheme = false) {
                    ThreadsScreen(
                        cards = listOf(
                            ThreadCardUi(
                                id = "home-cover-1",
                                name = "首页封面卡",
                                lastText = null,
                                memoryCount = 0,
                                avatarUri = coverFile.absolutePath,
                                summary = "首页角色简介",
                                coverAspectRatio = 0.72f,
                            ),
                            ThreadCardUi(
                                id = "home-plain-1",
                                name = "首页纯文本",
                                lastText = "晚上好",
                                memoryCount = 2,
                            ),
                        ),
                        memoryCharacterCount = 1,
                        onOpen = {},
                        onAdd = {},
                        onCreateGroup = {},
                        onOpenSettings = {},
                    )
                }
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithText("首页封面卡").assertIsDisplayed()
            composeRule.onNodeWithText("首页角色简介").assertIsDisplayed()
            composeRule.onNodeWithText("首页纯文本").assertIsDisplayed()
            composeRule.onNodeWithText("晚上好").assertIsDisplayed()
        } finally {
            coverFile.delete()
        }
    }

    private fun awaitUntil(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.currentTimeMillis() >= deadline) {
                throw AssertionError("Timed out waiting for ThreadsViewModel state")
            }
            Thread.sleep(10)
        }
    }

    private fun createPortraitPngBytes(): ByteArray {
        val bmp = Bitmap.createBitmap(80, 160, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(40, 60, 80))
        }
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }
}
