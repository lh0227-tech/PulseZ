package cc.pulsez.app.data

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.pulsez.app.AppContainer
import cc.pulsez.app.data.attachments.AttachmentStore
import cc.pulsez.app.data.db.ScriptAiRoleMode
import cc.pulsez.app.data.db.ScriptRetrievalMode
import cc.pulsez.app.data.settings.SettingsStore
import cc.pulsez.app.importer.CardImportParser
import cc.pulsez.app.importer.CardSourceKind
import cc.pulsez.app.ui.chat.ChatViewModel
import cc.pulsez.cardpack.OpenCard
import cc.pulsez.cardpack.OpenLorebook
import cc.pulsez.cardpack.OpenLorebookEntry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatViewModelCardPackIntegrationTest {

    private lateinit var context: Context
    private lateinit var container: AppContainer

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase("pulsez.db")
        SettingsStore(context).update { it.clear() }
        AttachmentStore.install(AttachmentStore.forContext(context))
        container = AppContainer(context)
    }

    @After
    fun tearDown() {
        runCatching { container.database.close() }
        AttachmentStore.resetForTest()
        File(context.filesDir, "attachments").deleteRecursively()
        File(context.cacheDir, CardExportService.EXPORT_CACHE_DIR_NAME).deleteRecursively()
    }

    @Test
    fun `chat vm supports greeting cycling, background toggle and luminance cache, card roleplay isolation, and worldbook paste`() = runBlocking {
        val coverPng = createPngBytes()
        val card = OpenCard(
            name = "南风",
            description = "海边灯塔看守。",
            firstMes = "第一句开场白。",
            alternateGreetings = listOf("第二句备选开场白。", "第三句备选开场白。"),
        )
        val parsed = CardImportParser.buildParsedCard(
            card = card,
            lorebook = null,
            extraScriptSections = emptyList(),
            coverBytes = coverPng,
            sourceKind = CardSourceKind.PNG,
        )
        val commit = container.importRepository.commitCharacterCard(
            parsed = parsed,
            attachmentStore = container.attachmentStore,
            tempDir = File(context.cacheDir, "import"),
        )
        container.settings.setRoleplayOverride(commit.character.id, true)

        val vm = ChatViewModel(container, commit.character.id)
        awaitUntil { vm.state.value.ready }

        val loaded = vm.state.value
        assertTrue(loaded.creativeMode)
        assertNotNull(loaded.backgroundFilePath)
        assertTrue(loaded.backgroundVisible)
        assertEquals(3, loaded.greetingCount)
        assertEquals(0, loaded.greetingIndex)
        assertTrue(loaded.canCycleGreeting)
        assertTrue(loaded.canExportPngCard)
        assertFalse(loaded.canExportWorldbook)
        assertEquals("第一句开场白。", loaded.messages.first().text)
        val originalMsgId = loaded.messages.first().dbId

        // 首轮未发消息前原地切换开场白
        vm.cycleGreeting()
        awaitUntil { vm.state.value.greetingIndex == 1 }
        assertEquals("第二句备选开场白。", vm.state.value.messages.first().text)
        assertEquals(originalMsgId, vm.state.value.messages.first().dbId)
        val dbMessages = container.chat.tail(commit.thread.id, 10)
        assertEquals(1, dbMessages.size)
        assertEquals("第二句备选开场白。", dbMessages.first().content)

        // 背景显隐与明暗缓存持久化
        vm.toggleBackgroundVisible()
        awaitUntil { !vm.state.value.backgroundVisible }
        assertFalse(container.settings.flow.first().isBackgroundVisibleFor(commit.character.id))

        vm.cacheBackgroundLuminance(isDark = true)
        awaitUntil {
            vm.state.value.backgroundIsDark == true &&
                runBlocking {
                    container.settings.flow.first().backgroundLuminanceCache[loaded.backgroundCacheKey] == true
                }
        }

        // 角色卡单聊切换出戏不影响全局设置
        vm.exitCreativeMode()
        awaitUntil { !vm.state.value.creativeMode }
        val afterExit = container.settings.flow.first()
        assertFalse(afterExit.isRoleplayEnabledFor(commit.character.id))
        assertFalse(afterExit.creativeMode)

        // 粘贴独立世界书 JSON -> 进 LIBRARY 预览并确认导入
        val worldbookJson = OpenLorebook(
            name = "海港图鉴",
            entries = listOf(
                OpenLorebookEntry(
                    comment = "旧码头",
                    keys = listOf("码头", "货船"),
                    content = "夜里十二点会有货船靠岸。",
                    constant = false,
                    insertionOrder = 1,
                ),
            ),
        ).toSillyTavernWorldInfoJson(prettyPrint = true)
        vm.parseScriptPastedText("海港图鉴", worldbookJson)
        awaitUntil { vm.state.value.scriptImportPreview != null }
        val preview = vm.state.value.scriptImportPreview!!
        assertEquals(ScriptRetrievalMode.LIBRARY, preview.retrievalMode)
        assertEquals(ScriptAiRoleMode.KEEP_SELF, preview.aiRoleMode)

        vm.confirmImportScript()
        awaitUntil(
            timeoutMs = 5_000L,
            debugInfo = {
                "busy=${vm.state.value.scriptBusy} err=${vm.state.value.scriptError} preview=${vm.state.value.scriptImportPreview != null}"
            },
        ) { vm.state.value.script != null }
        val summary = vm.state.value.script!!
        assertEquals(ScriptRetrievalMode.LIBRARY, summary.retrievalMode)
        assertFalse(summary.autoAdvance)
        assertTrue(vm.state.value.canExportWorldbook)
    }

    @Test
    fun `P2-1 cycling greeting after concurrent soft delete does not reinsert ghost message`() = runBlocking {
        val card = OpenCard(
            name = "顾言",
            description = "夜班电台主播。",
            firstMes = "第一句开场白。",
            alternateGreetings = listOf("第二句备选开场白。", "第三句备选开场白。"),
        )
        val parsed = CardImportParser.buildParsedCard(
            card = card,
            lorebook = null,
            extraScriptSections = emptyList(),
            coverBytes = null,
            sourceKind = CardSourceKind.JSON,
        )
        val commit = container.importRepository.commitCharacterCard(
            parsed = parsed,
            attachmentStore = container.attachmentStore,
            tempDir = File(context.cacheDir, "import"),
        )

        val vm = ChatViewModel(container, commit.character.id)
        awaitUntil { vm.state.value.ready }
        assertEquals(1, vm.state.value.messages.size)
        val greetingId = requireNotNull(vm.state.value.messages.first().dbId)

        // 模拟在 selectGreeting 读到首条开场白后、updateReply 前，另一并发操作软删了该条开场白
        vm.beforeGreetingUpdateForTest = { msgId ->
            container.chat.softDeleteMessageWithPropagation(
                threadId = commit.thread.id,
                messageId = msgId,
            )
        }

        vm.cycleGreeting()
        awaitUntil { !vm.state.value.canCycleGreeting }

        assertTrue(
            "并发软删后切换开场白绝不能把旧消息插回界面列表",
            vm.state.value.messages.isEmpty(),
        )
        assertEquals(0, vm.state.value.greetingIndex)
        assertTrue(
            "数据库不应出现被复活的开场白",
            container.chat.tail(commit.thread.id, 10).isEmpty(),
        )

        // 验证通过 deleteMessage 删除后紧跟 cycleGreeting 也不会复活或产生幽灵消息
        val restored = container.chat.append(
            threadId = commit.thread.id,
            segmentId = commit.thread.activeSegmentId!!,
            role = "assistant",
            text = "第一句开场白。",
            tokens = 8,
            status = "OK",
            recordSingleChatActivity = false,
        )
        vm.beforeGreetingUpdateForTest = null
        val vm2 = ChatViewModel(container, commit.character.id)
        awaitUntil { vm2.state.value.ready }
        assertEquals(restored.id, vm2.state.value.messages.first().dbId)

        vm2.deleteMessage(restored.id)
        vm2.cycleGreeting()
        awaitUntil { vm2.state.value.messages.isEmpty() }
        assertFalse(vm2.state.value.canCycleGreeting)
        assertTrue(container.chat.tail(commit.thread.id, 10).isEmpty())
    }

    private fun awaitUntil(
        timeoutMs: Long = 5_000L,
        debugInfo: () -> String = { "" },
        predicate: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.currentTimeMillis() >= deadline) {
                throw AssertionError("Condition timed out after ${timeoutMs}ms ${debugInfo()}")
            }
            Thread.sleep(10)
        }
    }

    private fun createPngBytes(): ByteArray {
        val bmp = Bitmap.createBitmap(100, 120, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.DKGRAY)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }
}
