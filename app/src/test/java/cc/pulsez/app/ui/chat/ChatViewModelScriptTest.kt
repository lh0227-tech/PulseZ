package cc.pulsez.app.ui.chat

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import cc.pulsez.app.AppContainer
import cc.pulsez.app.data.attachments.AttachmentStore
import cc.pulsez.app.data.db.ScriptAiRoleMode
import cc.pulsez.app.data.db.ScriptRetrievalMode
import cc.pulsez.app.data.settings.Settings
import cc.pulsez.app.data.settings.SettingsStore
import cc.pulsez.app.net.HttpFactory
import cc.pulsez.app.script.ProtagonistCandidate
import cc.pulsez.app.script.ScriptImportProgress
import cc.pulsez.app.script.ScriptSectionMatchSource
import cc.pulsez.app.ui.settings.WindowTierCopy
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatViewModelScriptTest {

    private companion object {
        const val APP_DB_NAME = "pulsez.db"

        val BANNED_TECH = listOf(
            "token", "上下文", "窗口", "向量", "embedding", "Embedding",
            "记忆检索", "记忆系统", "关键词", "缓存", "片", "Baton", "baton",
        )
        val BANNED_PRONOUNS = listOf("她", "他")
        val BANNED_COLD = listOf("我们", "亲", "小可爱", "您好")
    }

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private lateinit var container: AppContainer
    private lateinit var characterId: String
    private lateinit var threadId: String
    private val secrets = mutableMapOf<String, String>()
    private val viewModelStores = mutableListOf<ViewModelStore>()
    private val tempFiles = mutableListOf<File>()
    private val streamResponses = ConcurrentLinkedQueue<MockResponse>()
    private val streamRequests = ConcurrentLinkedQueue<String>()
    private val nonStreamResponses = ConcurrentLinkedQueue<MockResponse>()
    private val nonStreamRequests = ConcurrentLinkedQueue<String>()

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(APP_DB_NAME)
        SettingsStore(context).update { it.clear() }
        AttachmentStore.install(AttachmentStore.forContext(context))
        secrets.clear()
        streamResponses.clear()
        streamRequests.clear()
        nonStreamResponses.clear()
        nonStreamRequests.clear()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                if (!body.contains("\"stream\":true")) {
                    nonStreamRequests.add(body)
                    return nonStreamResponses.poll()
                        ?: MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"choices":[{"message":{"content":"{\"items\":[]}"}}]}""")
                }
                streamRequests.add(body)
                return streamResponses.poll()
                    ?: MockResponse().setResponseCode(500).setBody("""{"error":{"message":"no queued stream response"}}""")
            }
        }
        server.start()
        container = AppContainer(
            context,
            secretReader = { name -> secrets[name] },
            secretRemover = { name -> secrets.remove(name) },
            secretWriter = { name, value -> secrets[name] = value },
        )
        installLocalDeepSeekDns(container)
        container.saveChatCredential(
            baseUrl = "http://api.deepseek.com:${server.port}/v1",
            model = "deepseek-chat",
            keyInput = "synthetic-test-key",
        )
        val (character, thread) = container.characters.createWithThread(name = "阿淮", persona = "沉稳温柔")
        characterId = character.id
        threadId = thread.id
    }

    @After
    fun tearDown() {
        viewModelStores.forEach { runCatching { it.clear() } }
        viewModelStores.clear()
        runCatching { shadowOf(Looper.getMainLooper()).idle() }
        runCatching { container.database.close() }
        runCatching { server.shutdown() }
        AttachmentStore.resetForTest()
        secrets.clear()
        tempFiles.forEach { runCatching { it.delete() } }
        tempFiles.clear()
        context.deleteDatabase(APP_DB_NAME)
    }

    private fun createVm(
        afterUpdateScriptRoleAndModeForTest: (suspend () -> Unit)? = null,
    ): ChatViewModel {
        val store = ViewModelStore()
        viewModelStores.add(store)
        val vm = if (afterUpdateScriptRoleAndModeForTest == null) {
            ViewModelProvider(
                store,
                ChatViewModel.factory(container = container, characterId = characterId),
            )[ChatViewModel::class.java]
        } else {
            ChatViewModel(
                container = container,
                characterId = characterId,
                afterUpdateScriptRoleAndModeForTest = afterUpdateScriptRoleAndModeForTest,
            ).also { store.put("chat-script-test-${viewModelStores.size}", it) }
        }
        waitUntil(vm) { it.ready }
        return vm
    }

    @Test
    fun `confirmImportScript enables creativeMode automatically without blocking and allows exit`() = runBlocking {
        val vm = createVm()
        assertFalse(vm.state.value.creativeMode)

        val scriptText = """
            # 世界观设定
            这是一个发生在江南雨镇的故事。
            # 第一章 雨夜重逢
            雨丝敲打着青石板，檐下灯火微黄。
            # 第二章 长街灯火
            集市喧闹，油纸伞擦肩而过。
        """.trimIndent()

        vm.parseScriptPastedText("江南旧梦", scriptText)
        waitUntil(vm) { it.scriptImportPreview != null && !it.scriptBusy }

        val preview = requireNotNull(vm.state.value.scriptImportPreview)
        assertEquals("江南旧梦", preview.title)
        assertEquals(3, preview.sections.size)
        assertTrue("前 5 段中「世界观设定」应自动标星总纲", preview.sections[0].isOutline)
        assertFalse(preview.sections[1].isOutline)

        vm.updatePreviewExtraOutline("角色之间保持礼貌克制。")
        vm.togglePreviewOutline(1)
        assertTrue(vm.state.value.scriptImportPreview!!.sections[1].isOutline)
        vm.togglePreviewOutline(1)
        assertFalse(vm.state.value.scriptImportPreview!!.sections[1].isOutline)

        vm.confirmImportScript()
        waitUntil(vm) { it.script != null && !it.scriptBusy }

        assertNull(vm.state.value.scriptImportPreview)
        assertTrue("载入剧本后应自动开启创作模式", vm.state.value.creativeMode)
        assertTrue("持久化设置应同步开启创作模式", container.settings.flow.first().creativeMode)
        assertEquals(ChatViewModel.SCRIPT_LOADED_AUTO_CREATIVE_NOTICE, vm.state.value.notice)

        // 用户随时可点顶栏「出戏」关闭，不影响已载入剧本
        vm.exitCreativeMode()
        waitUntil(vm) { !it.creativeMode }
        assertFalse(container.settings.flow.first().creativeMode)
        assertNotNull("出戏后剧本仍保持激活", vm.state.value.script)

        // 原本已处于创作模式时再次替换载入，提示已准备就绪
        vm.enterCreativeMode()
        waitUntil(vm) { it.creativeMode }
        vm.parseScriptPastedText("第二本", "# 第一幕\n开场内容。")
        waitUntil(vm) { it.scriptImportPreview != null && !it.scriptBusy }
        vm.confirmImportScript()
        waitUntil(vm) { it.script?.title == "第二本" && !it.scriptBusy }
        assertEquals(ChatViewModel.SCRIPT_LOADED_ALREADY_CREATIVE_NOTICE, vm.state.value.notice)
    }

    @Test
    fun `parseScriptFile handles txt preview and legacy ole2 doc error`() = runBlocking {
        val vm = createVm()

        val txtFile = File.createTempFile("script-test-", ".txt", context.cacheDir).also { tempFiles.add(it) }
        txtFile.writeText("# 序章\n背景介绍。\n# 第一章 启程\n正式开始。", Charsets.UTF_8)
        vm.parseScriptFile(context.contentResolver, Uri.fromFile(txtFile), "雨夜剧本.txt")
        waitUntil(vm) { it.scriptImportPreview != null && !it.scriptBusy }
        val preview = vm.state.value.scriptImportPreview!!
        assertEquals("雨夜剧本", preview.title)
        assertNotNull("file import must create STAGING draft", preview.stagingScriptId)
        assertTrue("preview sections must stay lightweight without content", preview.sections.all { it.content.isEmpty() })
        val stagingId = preview.stagingScriptId!!
        assertNotNull(container.scriptRepository.getScriptById(stagingId))

        vm.dismissScriptPreview()
        waitUntil(vm) { it.scriptImportPreview == null }
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline && container.scriptRepository.getScriptById(stagingId) != null) {
            Thread.sleep(20L)
        }
        assertNull("dismissScriptPreview must discard STAGING draft", container.scriptRepository.getScriptById(stagingId))

        // Re-import via parseScriptFile and confirm activation with outline toggle
        vm.parseScriptFile(context.contentResolver, Uri.fromFile(txtFile), "雨夜剧本.txt")
        waitUntil(vm) { it.scriptImportPreview != null && !it.scriptBusy }
        vm.togglePreviewOutline(1)
        vm.confirmImportScript()
        waitUntil(vm) { it.script != null && !it.scriptBusy }
        assertEquals("雨夜剧本", vm.state.value.script?.title)
        assertEquals(2, vm.state.value.script?.totalScenes)
        assertTrue(vm.state.value.script!!.sections[1].isOutline)

        val docFile = File.createTempFile("legacy-", ".doc", context.cacheDir).also { tempFiles.add(it) }
        docFile.writeBytes(
            byteArrayOf(
                0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
                0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte(),
                0x00, 0x00,
            ),
        )
        vm.parseScriptFile(context.contentResolver, Uri.fromFile(docFile), "旧版.doc")
        waitUntil(vm) { it.scriptError != null && !it.scriptBusy }
        assertTrue(vm.state.value.scriptError!!.contains(".docx"))
    }

    @Test
    fun `streaming hides split next_scene tag everywhere and advances after rhythm protection`() = runBlocking {
        val vm = createVm()
        val scriptText = """
            # 第一章 雨夜初遇
            雨水打湿了长街，伞下并肩而立。
            # 第二章 檐下茶暖
            推门进屋，炉火正旺。
            # 第三章 晨光微熹
            天边泛起鱼肚白。
        """.trimIndent()
        vm.parseScriptPastedText("长街夜话", scriptText)
        waitUntil(vm) { it.scriptImportPreview != null && !it.scriptBusy }
        vm.confirmImportScript()
        waitUntil(vm) { it.script != null && !it.scriptBusy }

        // 第 1 轮（保护期 turnsSinceAdvance = 0）：即使模型输出暗号，也应剥离且拦截翻页
        enqueueStream(
            sseResponse(
                """{"choices":[{"delta":{"content":"我们先躲会儿雨。[[注：雨夜]]\n[["}}]}""",
                """{"choices":[{"delta":{"content":"pz:next_scene]]"}}]}""",
                """{"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":8}}""",
            ),
        )
        vm.onInputChange("下雨了")
        vm.send()
        waitUntil(vm) { !it.streaming && it.messages.size == 2 }

        assertEquals("我们先躲会儿雨。[[注：雨夜]]", vm.state.value.messages.last().text)
        assertEquals(0, vm.state.value.script?.currentSectionIndex)
        assertEquals(1, vm.state.value.script?.turnsSinceAdvance)
        assertNull("保护期第 1 轮不得弹翻页提示", vm.state.value.sceneAdvanceBanner)

        // 第 2 轮（保护期 turnsSinceAdvance = 1）：同样正常聊天，累计至 2 轮
        enqueueStream(
            sseResponse(
                """{"choices":[{"delta":{"content":"屋檐下的风有点凉。"}}]}""",
                """{"choices":[],"usage":{"prompt_tokens":12,"completion_tokens":6}}""",
            ),
        )
        vm.onInputChange("冷不冷")
        vm.send()
        waitUntil(vm) { !it.streaming && it.messages.size == 4 }
        assertEquals(0, vm.state.value.script?.currentSectionIndex)
        assertEquals(2, vm.state.value.script?.turnsSinceAdvance)

        // 第 3 轮（保护期已过 turnsSinceAdvance == 2）：暗号跨多 chunk 切片，流式零泄漏 + 自动翻页 + 发横幅
        enqueueStream(
            sseResponse(
                """{"choices":[{"delta":{"content":"走吧，去前边茶馆。"}}]}""",
                """{"choices":[{"delta":{"content":"\n[["}}]}""",
                """{"choices":[{"delta":{"content":"pz:next_"}}]}""",
                """{"choices":[{"delta":{"content":"scene]]"}}]}""",
                """{"choices":[],"usage":{"prompt_tokens":14,"completion_tokens":9}}""",
            ),
        )
        vm.onInputChange("一起过去吧")
        vm.send()
        waitUntil(vm) { !it.streaming && it.messages.size == 6 }

        val uiMsg = vm.state.value.messages.last()
        assertEquals("走吧，去前边茶馆。", uiMsg.text)
        assertFalse(uiMsg.text.contains("[[pz:"))
        assertEquals(1, vm.state.value.script?.currentSectionIndex)
        assertEquals(0, vm.state.value.script?.turnsSinceAdvance)
        assertEquals("剧情推进 · 第二章 檐下茶暖", vm.state.value.sceneAdvanceBanner?.message)

        val dbRows = container.database.messageDao().allForThread(threadId)
        assertTrue("所有落库消息都不得含暗号", dbRows.none { it.content.contains("next_scene") || it.content.contains("[[pz:") })

        vm.dismissSceneAdvanceBanner()
        assertNull(vm.state.value.sceneAdvanceBanner)

        // 切到手动翻页后，即使满足 2 轮保护也不自动翻页
        vm.toggleAutoAdvance(false)
        waitUntil(vm) { it.script?.autoAdvance == false }
        container.scriptRepository.recordTurnResult(
            scriptId = vm.state.value.script!!.scriptId,
            expectedSectionIndex = 1,
            assistantMessageId = "seed-1",
            sceneAdvanceTriggered = false,
            isRegenerate = false,
        )
        container.scriptRepository.recordTurnResult(
            scriptId = vm.state.value.script!!.scriptId,
            expectedSectionIndex = 1,
            assistantMessageId = "seed-2",
            sceneAdvanceTriggered = false,
            isRegenerate = false,
        )
        enqueueStream(
            sseResponse(
                """{"choices":[{"delta":{"content":"茶还温着。\n[[pz:next_scene]]"}}]}""",
                """{"choices":[],"usage":{"prompt_tokens":14,"completion_tokens":8}}""",
            ),
        )
        vm.onInputChange("喝茶")
        vm.send()
        waitUntil(vm) { !it.streaming && it.messages.size == 8 }
        assertEquals("茶还温着。", vm.state.value.messages.last().text)
        assertEquals(1, vm.state.value.script?.currentSectionIndex)
        assertNull(vm.state.value.sceneAdvanceBanner)
    }

    @Test
    fun `regenerateMessage atomically rolls back advance and preserves rollback on failure`() = runBlocking {
        val vm = createVm()
        vm.parseScriptPastedText(
            "双幕剧",
            "# 第一幕 月下\n月色如水。\n# 第二幕 黎明\n晨光照进窗户。",
        )
        waitUntil(vm) { it.scriptImportPreview != null && !it.scriptBusy }
        vm.confirmImportScript()
        waitUntil(vm) { it.script != null && !it.scriptBusy }

        // 先过 2 轮保护期
        repeat(2) { idx ->
            enqueueStream(sseResponse("""{"choices":[{"delta":{"content":"普通对话$idx"}}]}"""))
            vm.onInputChange("第$idx 句")
            vm.send()
            waitUntil(vm) { !it.streaming && it.messages.size == (idx + 1) * 2 }
        }
        assertEquals(2, vm.state.value.script?.turnsSinceAdvance)

        // 第 3 轮触发自动翻页：0 -> 1
        enqueueStream(sseResponse("""{"choices":[{"delta":{"content":"月下告别。\n[[pz:next_scene]]"}}]}"""))
        vm.onInputChange("天快亮了")
        vm.send()
        waitUntil(vm) { !it.streaming && it.messages.size == 6 }
        assertEquals(1, vm.state.value.script?.currentSectionIndex)
        val advancedMsgId = vm.state.value.messages.last().id
        streamRequests.clear()

        // 对刚触发翻页的回复点击重新生成：应先原子回退回第 0 幕，再拿第 0 幕发起请求
        enqueueStream(sseResponse("""{"choices":[{"delta":{"content":"月色还早，再坐一会儿。"}}]}"""))
        vm.regenerateMessage(advancedMsgId)
        waitUntil(vm) { !it.streaming && it.messages.last().text == "月色还早，再坐一会儿。" }

        val regenReqBody = requireNotNull(streamRequests.poll())
        assertTrue("重生成请求应使用第 0 幕正文", regenReqBody.contains("月色如水"))
        assertFalse("重生成请求不应误用第 1 幕正文", regenReqBody.contains("晨光照进窗户"))
        assertEquals(0, vm.state.value.script?.currentSectionIndex)
        assertEquals("重生成未翻页不应白白扣减/累加轮次", 2, vm.state.value.script?.turnsSinceAdvance)

        // 再次触发翻页 0 -> 1，然后重生成但服务端失败：应恢复旧文并保持回退后的第 0 幕
        enqueueStream(sseResponse("""{"choices":[{"delta":{"content":"这次再翻页。\n[[pz:next_scene]]"}}]}"""))
        vm.onInputChange("再试一次")
        vm.send()
        waitUntil(vm) { !it.streaming && it.messages.size == 8 }
        assertEquals(1, vm.state.value.script?.currentSectionIndex)
        val secondAdvMsgId = vm.state.value.messages.last().id

        enqueueStream(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"unauthorized"}}"""))
        vm.regenerateMessage(secondAdvMsgId)
        waitUntil(vm) { !it.streaming && it.error != null }

        assertEquals("这次再翻页。", vm.state.value.messages.last().text)
        assertEquals("重生成失败后保持已回退幕，用户可手动点下一幕", 0, vm.state.value.script?.currentSectionIndex)
    }

    @Test
    fun `runtime jump outline edit and delete preserve chat messages`() = runBlocking {
        val vm = createVm()
        vm.parseScriptPastedText(
            "三幕剧",
            "# 第一幕\n一。\n# 第二幕\n二。\n# 第三幕\n三。",
        )
        waitUntil(vm) { it.scriptImportPreview != null && !it.scriptBusy }
        vm.confirmImportScript()
        waitUntil(vm) { it.script != null && !it.scriptBusy }

        vm.goToNextSection()
        waitUntil(vm) { it.script?.currentSectionIndex == 1 }
        assertEquals("已切至第 2 / 3 幕 · 第二幕", itBannerMessage(vm))

        vm.goToPreviousSection()
        waitUntil(vm) { it.script?.currentSectionIndex == 0 }

        val firstSecId = vm.state.value.script!!.sections[0].id
        vm.toggleSectionOutline(firstSecId)
        waitUntil(vm) { it.script?.sections?.first()?.isOutline == true }

        vm.updateExtraOutline("追加常驻约定")
        waitUntil(vm) { it.script?.extraOutline == "追加常驻约定" }

        enqueueStream(sseResponse("""{"choices":[{"delta":{"content":"聊一句。"}}]}"""))
        vm.onInputChange("你好")
        vm.send()
        waitUntil(vm) { !it.streaming && it.messages.size == 2 }

        vm.deleteScript()
        waitUntil(vm) { it.script == null }
        assertEquals(2, container.database.messageDao().allForThread(threadId).size)
    }

    @Test
    fun `chatScreen renders topbar script entry status strip outline warning and toast banner`() {
        val banner = mutableStateOf<ChatViewModel.SceneAdvanceBanner?>(
            ChatViewModel.SceneAdvanceBanner(1L, "剧情推进 · 第二章 雨夜重逢"),
        )
        val preview = ChatViewModel.ScriptImportPreview(
            title = "测试剧本",
            sourceFileName = "test.txt",
            sourceFormat = "TXT",
            sections = listOf(
                ChatViewModel.ScriptPreviewSection(0, "世界观", "设定正文", 30_000, isOutline = true),
                ChatViewModel.ScriptPreviewSection(1, "第一章", "剧情正文", 8_000, isOutline = false),
            ),
            extraOutline = "",
            totalChars = 38_000,
            outlineCharCount = 30_000,
        )
        val showPreview = mutableStateOf(false)
        val openTierClicks = mutableStateOf(0)

        composeRule.setContent {
            MaterialTheme {
                ChatScreen(
                    characterName = "阿淮",
                    messages = emptyList(),
                    input = "",
                    isStreaming = false,
                    showAiBadge = false,
                    onInputChange = {},
                    onSend = {},
                    onStop = {},
                    onBack = {},
                    onOpenMemory = {},
                    onDismissAiBadge = {},
                    deepSeekProvider = false,
                    threadWindowTierOverride = 32_000,
                    globalWindowTier = Settings.TIER_128K,
                    onOpenWindowTierSheet = { openTierClicks.value += 1 },
                    script = ChatViewModel.ScriptUiSummary(
                        scriptId = "s1",
                        title = "长街夜话",
                        currentSectionIndex = 0,
                        totalScenes = 3,
                        currentSectionTitle = "第一章",
                        autoAdvance = true,
                        turnsSinceAdvance = 0,
                        extraOutline = "",
                        outlineCharCount = 0,
                        sections = listOf(
                            ChatViewModel.ScriptUiSectionSummary("sec-0", 0, "第一章", 1200, false),
                        ),
                    ),
                    scriptImportPreview = if (showPreview.value) preview else null,
                    sceneAdvanceBanner = banner.value,
                    onDismissSceneAdvanceBanner = { banner.value = null },
                )
            }
        }
        composeRule.waitForIdle()

        // 顶部渐消提示与紧凑状态条可见且满足 48dp
        composeRule.onNodeWithText("剧情推进 · 第二章 雨夜重逢").assertIsDisplayed()
        composeRule.onNodeWithText("第 1/3 幕 · 第一章")
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)

        // 非 DeepSeek 端点下，顶栏「更多选项」仍常驻「剧本」入口
        composeRule.onNodeWithContentDescription("更多选项").performClick()
        composeRule.onNodeWithText(ScriptCopy.MENU_ENTRY_TITLE)
            .assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
        // 默认先落在「目录与查找」标签页，首屏即可看到查找指引、搜索按钮与跳幕按钮
        composeRule.onNodeWithText(ScriptCopy.MANAGE_TAB_DIRECTORY)
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithText(ScriptCopy.SEARCH_GUIDE_HINT).assertIsDisplayed()
        composeRule.onNodeWithText(ScriptCopy.SEARCH_BUTTON)
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithText(ScriptCopy.SEARCH_INCLUDE_FUTURE_TITLE)
            .performScrollTo()
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithText(ScriptCopy.JUMP_BUTTON)
            .performScrollTo()
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
        // 切到「角色与设定」标签页，可见自动翻页开关
        composeRule.onNodeWithText(ScriptCopy.MANAGE_TAB_SETTINGS)
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
        composeRule.onNodeWithText(ScriptCopy.AUTO_ADVANCE_TITLE).assertIsDisplayed()

        // 打开目录预览页时，32k 档位 + 30k 字总纲展示温和提醒，并可一键打开记忆长度弹层
        showPreview.value = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText(ScriptCopy.OUTLINE_ADJUST_TIER)
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
        assertEquals(1, openTierClicks.value)
        composeRule.onNodeWithText(WindowTierCopy.THREAD_ENTRY_TITLE).assertIsDisplayed()
    }

    @Test
    fun `script user-visible copy contains zero banned words`() {
        val copies = ScriptCopy.allStaticCopyForTest() + listOf(
            "SCRIPT_LOADED_AUTO_CREATIVE_NOTICE" to ChatViewModel.SCRIPT_LOADED_AUTO_CREATIVE_NOTICE,
            "SCRIPT_LOADED_ALREADY_CREATIVE_NOTICE" to ChatViewModel.SCRIPT_LOADED_ALREADY_CREATIVE_NOTICE,
            "SCRIPT_OUTLINE_TRUNCATED_SUFFIX" to ChatViewModel.SCRIPT_OUTLINE_TRUNCATED_SUFFIX,
            "SCRIPT_PASTE_EMPTY_ERROR" to ChatViewModel.SCRIPT_PASTE_EMPTY_ERROR,
            "SCRIPT_SAVE_FAILED_ERROR" to ChatViewModel.SCRIPT_SAVE_FAILED_ERROR,
            "SCRIPT_EXTRA_OUTLINE_SAVED_NOTICE" to ChatViewModel.SCRIPT_EXTRA_OUTLINE_SAVED_NOTICE,
            "SCRIPT_EXTRA_OUTLINE_TRUNCATED_NOTICE" to ChatViewModel.SCRIPT_EXTRA_OUTLINE_TRUNCATED_NOTICE,
            "SCRIPT_ROLE_MODE_SAVED_NOTICE" to ChatViewModel.SCRIPT_ROLE_MODE_SAVED_NOTICE,
            "SCRIPT_DELETED_NOTICE" to ChatViewModel.SCRIPT_DELETED_NOTICE,
            "formatSceneAdvanceBannerMessage_titled" to formatSceneAdvanceBannerMessage("第一章", 1, 3),
            "formatSceneAdvanceBannerMessage_untitled" to formatSceneAdvanceBannerMessage("", 2, 5),
            "formatManualJumpBannerMessage_titled" to formatManualJumpBannerMessage("序章", 1, 5),
        )
        copies.forEach { (name, text) ->
            BANNED_TECH.forEach { banned ->
                assertFalse("「$name」包含禁用词「$banned」：$text", text.contains(banned))
            }
            BANNED_PRONOUNS.forEach { pronoun ->
                assertFalse("「$name」包含禁用代词「$pronoun」：$text", text.contains(pronoun))
            }
            BANNED_COLD.forEach { cold ->
                assertFalse("「$name」包含禁用语「$cold」：$text", text.contains(cold))
            }
        }
    }

    @Test
    fun `protagonist probe two-round cap role mode persistence and section search work end to end`() = runBlocking {
        val vm = createVm()
        nonStreamResponses.add(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"content":"{\"candidates\":[{\"name\":\"沈策\",\"hint\":\"男主\"},{\"name\":\"陆遥\",\"hint\":\"师兄\"}]}"}}]}"""),
        )
        nonStreamResponses.add(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"content":"{\"candidates\":[{\"name\":\"林微\",\"hint\":\"医官\"}]}"}}]}"""),
        )

        val file = File.createTempFile("probe-role-", ".txt", context.cacheDir).also { tempFiles.add(it) }
        file.writeText(
            """
            # 序章 人物设定
            沈策与陆遥同门学艺。
            # 第一章 雨夜茶馆
            沈策推门进来。
            # 第二章 古钟密室
            林微正在查验古钟机关。
            # 第三章 终章决战
            长街灯火通明。
            """.trimIndent(),
            Charsets.UTF_8,
        )

        vm.parseScriptFile(context.contentResolver, Uri.fromFile(file), "长街谜案.txt")
        waitUntil(vm) {
            val p = it.scriptImportPreview?.probeState
            p != null && !p.isProbing && p.round == 1
        }
        val previewR1 = vm.state.value.scriptImportPreview!!
        assertEquals(listOf("沈策", "陆遥"), previewR1.probeState.candidates.map { it.name })
        assertTrue(container.database.messageDao().allForThread(threadId).isEmpty())

        // 点候选胶囊
        vm.selectProbedUserRole("沈策")
        assertEquals("沈策", vm.state.value.scriptImportPreview!!.userRoleName)

        // 点「不是，再帮我找找」触发第 2 轮
        vm.probeMoreProtagonists()
        waitUntil(vm) {
            val p = it.scriptImportPreview?.probeState
            p != null && !p.isProbing && p.round == 2
        }
        val previewR2 = vm.state.value.scriptImportPreview!!
        assertEquals(listOf("林微"), previewR2.probeState.candidates.map { it.name })
        val reqCountAfterR2 = nonStreamRequests.size
        assertTrue("第 2 轮请求应排除第 1 轮候选", nonStreamRequests.last().contains("沈策"))

        // 2 轮硬封顶：再次触发不发第 3 轮请求
        vm.probeMoreProtagonists()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(reqCountAfterR2, nonStreamRequests.size)

        // 预览搜索章节标题 + 配置 TA 演谁 / 使用方式
        vm.searchPreviewSections("古钟")
        waitUntil(vm) { it.scriptImportPreview?.filteredSections?.size == 1 }
        assertEquals("第二章 古钟密室", vm.state.value.scriptImportPreview!!.filteredSections!!.first().title)
        vm.searchPreviewSections("")
        assertNull(vm.state.value.scriptImportPreview!!.filteredSections)

        vm.updatePreviewAiRoleMode(ScriptAiRoleMode.PLAY_CHARACTER)
        vm.updatePreviewAiRoleName("林微")
        vm.updatePreviewRetrievalMode(ScriptRetrievalMode.LIBRARY)

        vm.confirmImportScript()
        waitUntil(vm) { it.script != null && !it.scriptBusy }
        val loaded = vm.state.value.script!!
        assertEquals(ScriptRetrievalMode.LIBRARY, loaded.retrievalMode)
        assertEquals(ScriptAiRoleMode.PLAY_CHARACTER, loaded.aiRoleMode)
        assertEquals("林微", loaded.aiRoleName)
        assertEquals("沈策", loaded.userRoleName)

        // 管理页随时修改角色与模式 + 标题搜索 + 跳幕
        vm.updateScriptRoleAndMode(
            retrievalMode = ScriptRetrievalMode.SCENE,
            aiRoleMode = ScriptAiRoleMode.DIRECTOR,
            aiRoleName = "",
            userRoleName = "陆遥",
        )
        waitUntil(vm) {
            it.script?.retrievalMode == ScriptRetrievalMode.SCENE &&
                it.script?.aiRoleMode == ScriptAiRoleMode.DIRECTOR &&
                it.script?.userRoleName == "陆遥"
        }

        // SCENE 模式默认（currentSectionIndex = 0）不泄露后续第 1 幕标题；开启查找后续章节后立即命中
        vm.searchManageSections("茶馆")
        waitUntil(vm) { it.script != null && !it.script!!.isSearching && it.script!!.filteredSections != null }
        assertTrue(vm.state.value.script!!.filteredSections!!.isEmpty())
        vm.setManageSearchIncludeFuture(true)
        waitUntil(vm) { it.script?.filteredSections?.size == 1 }
        assertEquals("第一章 雨夜茶馆", vm.state.value.script!!.filteredSections!!.first().title)

        vm.jumpToSection(2)
        waitUntil(vm) { it.script?.currentSectionIndex == 2 }
        assertTrue(container.database.messageDao().allForThread(threadId).isEmpty())

        // cancelScriptImport stops busy state cleanly
        vm.cancelScriptImport()
        assertFalse(vm.state.value.scriptBusy)
        assertNull(vm.state.value.scriptImportProgress)
    }

    @Test
    fun `import progress cancel button and preview probe card satisfy touch targets and two round ui flow`() {
        val cancelled = mutableStateOf(false)
        val isParsing = mutableStateOf(true)
        val previewState = mutableStateOf<ChatViewModel.ScriptImportPreview?>(null)

        composeRule.setContent {
            MaterialTheme {
                val p = previewState.value
                if (p != null) {
                    ScriptPreviewSheet(
                        preview = p,
                        effectiveWindowBudget = Settings.TIER_128K,
                        isBusy = false,
                        errorMessage = null,
                        onUpdateExtraOutline = {},
                        onToggleOutline = {},
                        onOpenWindowTierSheet = {},
                        onConfirm = {},
                        onDismiss = {},
                        onProbeMoreProtagonists = {
                            previewState.value = p.copy(
                                probeState = p.probeState.copy(
                                    round = 2,
                                    candidates = listOf(ProtagonistCandidate("林微", "医官")),
                                ),
                            )
                        },
                    )
                } else {
                    ScriptImportSheet(
                        hasExistingScript = false,
                        isParsing = isParsing.value,
                        errorMessage = null,
                        importProgress = ScriptImportProgress(
                            sectionsParsed = 12,
                            totalChars = 60_000L,
                            bytesRead = 500L,
                            totalBytes = 1_000L,
                        ),
                        onCancelImport = { cancelled.value = true },
                        onClearError = {},
                        onPickFile = {},
                        onSubmitPastedText = { _, _ -> },
                        onDismiss = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("正在整理第 12 幕（已读 50%）……").assertIsDisplayed()
        composeRule.onNodeWithText(ScriptCopy.IMPORT_CANCEL)
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .performSemanticsAction(SemanticsActions.OnClick)
        assertTrue(cancelled.value)

        // 切到预览浮窗，校验第 1 轮出现「不是，再帮我找找」，点后进入第 2 轮并隐藏该按钮
        previewState.value = ChatViewModel.ScriptImportPreview(
            title = "测试大书",
            sourceFileName = "big.txt",
            sourceFormat = "TXT",
            sections = listOf(
                ChatViewModel.ScriptPreviewSection(0, "第一章 初见", "", 3_000, false),
                ChatViewModel.ScriptPreviewSection(1, "第二章 重逢", "", 3_000, false),
            ),
            totalChars = 6_000,
            outlineCharCount = 0,
            probeState = ChatViewModel.ScriptProtagonistProbeState(
                round = 1,
                isProbing = false,
                candidates = listOf(ProtagonistCandidate("沈策", "男主")),
            ),
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithText(ScriptCopy.probeQuestion("沈策")).assertIsDisplayed()
        composeRule.onNodeWithText(ScriptCopy.PROBE_RETRY)
            .performScrollTo()
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()

        composeRule.onNodeWithText(ScriptCopy.probeQuestion("林微")).assertIsDisplayed()
        composeRule.onNodeWithText(ScriptCopy.PROBE_RETRY).assertDoesNotExist()
    }

    @Test
    fun `parseScriptDraftFile auto imports on fresh vm is idempotent and deletes draft file`() = runBlocking {
        val store = ViewModelStore()
        viewModelStores.add(store)
        val vm = ViewModelProvider(
            store,
            ChatViewModel.factory(container = container, characterId = characterId),
        )[ChatViewModel::class.java]

        val draftDir = File(context.cacheDir, "script-draft").apply { mkdirs() }
        val draftFile = File.createTempFile("draft-flow-", ".txt", draftDir).also { tempFiles.add(it) }
        draftFile.writeText("# 序幕\n雨声淅沥。\n# 第一章 相逢\n檐下并肩。", Charsets.UTF_8)

        // Call immediately before load() sets ready=true, and repeat immediately to verify idempotency.
        vm.parseScriptDraftFile(draftFile, "雨夜草稿.txt")
        vm.parseScriptDraftFile(draftFile, "雨夜草稿.txt")

        waitUntil(vm) { it.ready && it.scriptImportPreview != null && !it.scriptBusy }
        val preview = requireNotNull(vm.state.value.scriptImportPreview)
        assertEquals("雨夜草稿", preview.title)
        assertEquals(2, preview.sections.size)
        assertNotNull(preview.stagingScriptId)
        assertNull(vm.state.value.scriptError)
        assertFalse("流式导入完成后必须删除临时草稿文件", draftFile.exists())

        // Dismiss preview and invoke again with the same path: must remain idempotent and not fail.
        vm.dismissScriptPreview()
        waitUntil(vm) { it.scriptImportPreview == null }
        vm.parseScriptDraftFile(draftFile, "雨夜草稿.txt")
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(vm.state.value.scriptBusy)
        assertNull(vm.state.value.scriptImportPreview)
        assertNull(vm.state.value.scriptError)

        // Re-create a fresh draft file at a different path and confirm activation works cleanly.
        val secondDraft = File.createTempFile("draft-flow-confirm-", ".txt", draftDir).also { tempFiles.add(it) }
        secondDraft.writeText("# 第一幕\n正式开场。", Charsets.UTF_8)
        vm.parseScriptDraftFile(secondDraft, "第二幕剧本.txt")
        waitUntil(vm) { it.scriptImportPreview != null && !it.scriptBusy }
        assertFalse(secondDraft.exists())

        vm.confirmImportScript()
        waitUntil(vm) { it.script != null && !it.scriptBusy }
        assertEquals("第二幕剧本", vm.state.value.script?.title)
    }

    @Test
    fun `parseScriptDraftFile cleans up draft file on failure and cancellation`() = runBlocking {
        val vm = createVm()
        val draftDir = File(context.cacheDir, "script-draft").apply { mkdirs() }

        val badDocDraft = File.createTempFile("draft-bad-", ".doc", draftDir).also { tempFiles.add(it) }
        badDocDraft.writeBytes(
            byteArrayOf(
                0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
                0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte(),
                0x00, 0x00,
            ),
        )
        vm.parseScriptDraftFile(badDocDraft, "旧格式.doc")
        waitUntil(vm) { it.scriptError != null && !it.scriptBusy }
        assertTrue(vm.state.value.scriptError!!.contains(".docx"))
        assertFalse("解析失败后也必须在 finally 中删除临时草稿文件", badDocDraft.exists())

        vm.clearScriptError()
        val cancelledDraft = File.createTempFile("draft-cancel-", ".txt", draftDir).also { tempFiles.add(it) }
        cancelledDraft.writeText("# 第一章\n测试取消清理。", Charsets.UTF_8)
        vm.parseScriptDraftFile(cancelledDraft, "取消测试.txt")
        vm.cancelScriptImport()
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline && cancelledDraft.exists()) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20L)
        }
        assertFalse("取消导入后必须在 finally 中删除临时草稿文件", cancelledDraft.exists())
        assertFalse(vm.state.value.scriptBusy)
    }

    @Test
    fun `manage search respects spoiler toggle library mode jump cleanup and staging preview body search`() = runBlocking {
        val vm = createVm()
        val file = File.createTempFile("fulltext-search-", ".txt", context.cacheDir).also { tempFiles.add(it) }
        file.writeText(
            """
            # 第一章 雨夜茶馆
            沈策在檐下煮茶。
            # 第二章 长街灯火
            集市热闹非凡。
            # 第三章 夜探古寺
            寺庙院墙外长满青苔。
            # 第四章 密室机关
            石壁后藏着一枚青铜罗盘与半块玉佩。
            """.trimIndent(),
            Charsets.UTF_8,
        )

        vm.parseScriptFile(context.contentResolver, Uri.fromFile(file), "古寺奇案.txt")
        waitUntil(vm) { it.scriptImportPreview != null && !it.scriptBusy }
        assertNotNull(vm.state.value.scriptImportPreview?.stagingScriptId)

        // 预览态有 stagingScriptId 时支持正文 FTS4 搜索并标注命中来源
        vm.searchPreviewSections("青铜罗盘")
        waitUntil(vm) {
            val p = it.scriptImportPreview
            p != null && !p.isSearching && p.filteredSections != null
        }
        val previewHits = vm.state.value.scriptImportPreview!!.filteredSections!!
        assertEquals(listOf("第四章 密室机关"), previewHits.map { it.title })
        val fourthPreviewId = previewHits.single().id!!
        assertEquals(
            ScriptSectionMatchSource.CONTENT,
            vm.state.value.scriptImportPreview!!.searchMatchSources[fourthPreviewId],
        )
        vm.searchPreviewSections("")
        assertNull(vm.state.value.scriptImportPreview!!.filteredSections)

        // 确认导入（默认 SCENE 模式，currentSectionIndex = 0）
        vm.confirmImportScript()
        waitUntil(vm) { it.script != null && !it.scriptBusy }
        assertEquals(ScriptRetrievalMode.SCENE, vm.state.value.script?.retrievalMode)
        assertEquals(0, vm.state.value.script?.currentSectionIndex)

        // SCENE 默认不开启查找后续章节：查第4章正文「青铜罗盘」与第3章标题「夜探古寺」均不得泄露
        vm.searchManageSections("青铜罗盘")
        waitUntil(vm) { it.script != null && !it.script!!.isSearching && it.script!!.filteredSections != null }
        assertTrue(vm.state.value.script!!.filteredSections!!.isEmpty())

        vm.searchManageSections("夜探古寺")
        waitUntil(vm) { it.script != null && !it.script!!.isSearching && it.script!!.filteredSections != null }
        assertTrue(vm.state.value.script!!.filteredSections!!.isEmpty())

        // 切回「青铜罗盘」后开启查找后续章节：立即重跑搜索并命中第4章且标为 CONTENT
        vm.searchManageSections("青铜罗盘")
        waitUntil(vm) { it.script != null && !it.script!!.isSearching && it.script!!.filteredSections != null }
        assertTrue(vm.state.value.script!!.filteredSections!!.isEmpty())

        vm.setManageSearchIncludeFuture(true)
        waitUntil(vm) {
            val s = it.script
            s != null && s.searchIncludeFuture && !s.isSearching && (s.filteredSections?.size == 1)
        }
        val futureMatched = vm.state.value.script!!.filteredSections!!.single()
        assertEquals("第四章 密室机关", futureMatched.title)
        assertEquals(
            ScriptSectionMatchSource.CONTENT,
            vm.state.value.script!!.searchMatchSources[futureMatched.id],
        )

        // 跳幕后自动清空搜索词、过滤结果与来源映射
        vm.jumpToSection(futureMatched.orderIndex)
        waitUntil(vm) { it.script?.currentSectionIndex == 3 }
        val afterJump = vm.state.value.script!!
        assertEquals("", afterJump.sectionSearchQuery)
        assertNull(afterJump.filteredSections)
        assertTrue(afterJump.searchMatchSources.isEmpty())

        // 跳回第0幕并切到 LIBRARY（资料库）模式，即使关闭 includeFuture 也默认搜全本正文
        vm.jumpToSection(0)
        waitUntil(vm) { it.script?.currentSectionIndex == 0 }
        vm.setManageSearchIncludeFuture(false)
        vm.updateScriptRoleAndMode(
            retrievalMode = ScriptRetrievalMode.LIBRARY,
            aiRoleMode = ScriptAiRoleMode.KEEP_SELF,
            aiRoleName = "",
            userRoleName = "",
        )
        waitUntil(vm) { it.script?.retrievalMode == ScriptRetrievalMode.LIBRARY }

        vm.searchManageSections("青铜罗盘")
        waitUntil(vm) {
            val s = it.script
            s != null && !s.isSearching && (s.filteredSections?.size == 1)
        }
        assertEquals("第四章 密室机关", vm.state.value.script!!.filteredSections!!.single().title)
    }

    @Test
    fun `updateScriptRoleAndMode preserves newer search query and avoids stale overwrite`() = runBlocking {
        val saveStarted = CompletableDeferred<Unit>()
        val releaseSave = CompletableDeferred<Unit>()
        val vm = createVm(
            afterUpdateScriptRoleAndModeForTest = {
                saveStarted.complete(Unit)
                releaseSave.await()
            },
        )
        val file = File.createTempFile("role-search-race-a-", ".txt", context.cacheDir).also { tempFiles.add(it) }
        file.writeText(
            """
            # 第一章 雨夜茶馆
            沈策在檐下煮茶。
            # 第二章 密室机关
            石壁后藏着一枚青铜罗盘。
            """.trimIndent(),
            Charsets.UTF_8,
        )
        vm.parseScriptFile(context.contentResolver, Uri.fromFile(file), "古钟奇案.txt")
        waitUntil(vm) { it.scriptImportPreview != null && !it.scriptBusy }
        vm.confirmImportScript()
        waitUntil(vm) { it.script != null && !it.scriptBusy }

        // 先存在旧词搜索结果
        vm.searchManageSections("茶馆")
        waitUntil(vm) { it.script?.filteredSections?.size == 1 && !it.script!!.isSearching }
        assertEquals("第一章 雨夜茶馆", vm.state.value.script!!.filteredSections!!.single().title)

        // 发起保存角色与模式（切换为 LIBRARY），并在挂起期间发起新词搜索
        vm.updateScriptRoleAndMode(
            retrievalMode = ScriptRetrievalMode.LIBRARY,
            aiRoleMode = ScriptAiRoleMode.DIRECTOR,
            aiRoleName = "",
            userRoleName = "沈策",
        )
        awaitSignal(saveStarted)

        vm.searchManageSections("青铜罗盘")
        waitUntil(vm) { it.script?.sectionSearchQuery == "青铜罗盘" && !it.script!!.isSearching }

        // 放行保存完成后，应保留「青铜罗盘」及其在 LIBRARY 模式下的结果，不被旧词「茶馆」覆盖
        releaseSave.complete(Unit)
        waitUntil(vm) {
            it.script?.retrievalMode == ScriptRetrievalMode.LIBRARY &&
                it.notice == ChatViewModel.SCRIPT_ROLE_MODE_SAVED_NOTICE
        }
        val finalScript = vm.state.value.script!!
        assertEquals("青铜罗盘", finalScript.sectionSearchQuery)
        assertFalse(finalScript.isSearching)
        assertEquals(listOf("第二章 密室机关"), finalScript.filteredSections?.map { it.title })
    }

    @Test
    fun `updateScriptRoleAndMode respects search clear and includeFuture toggle during save`() = runBlocking {
        // 场景 B1：保存挂起期间清空搜索，保存完成后不得把旧词写回
        val clearStarted = CompletableDeferred<Unit>()
        val releaseClearSave = CompletableDeferred<Unit>()
        val vmClear = createVm(
            afterUpdateScriptRoleAndModeForTest = {
                clearStarted.complete(Unit)
                releaseClearSave.await()
            },
        )
        val file1 = File.createTempFile("role-search-race-b1-", ".txt", context.cacheDir).also { tempFiles.add(it) }
        file1.writeText(
            """
            # 第一章 雨夜茶馆
            沈策在檐下煮茶。
            # 第二章 密室机关
            石壁后藏着青铜罗盘。
            """.trimIndent(),
            Charsets.UTF_8,
        )
        vmClear.parseScriptFile(context.contentResolver, Uri.fromFile(file1), "长街旧案.txt")
        waitUntil(vmClear) { it.scriptImportPreview != null && !it.scriptBusy }
        vmClear.confirmImportScript()
        waitUntil(vmClear) { it.script != null && !it.scriptBusy }

        vmClear.searchManageSections("茶馆")
        waitUntil(vmClear) { it.script?.filteredSections?.size == 1 && !it.script!!.isSearching }

        vmClear.updateScriptRoleAndMode(
            retrievalMode = ScriptRetrievalMode.LIBRARY,
            aiRoleMode = ScriptAiRoleMode.KEEP_SELF,
            aiRoleName = "",
            userRoleName = "",
        )
        awaitSignal(clearStarted)

        vmClear.searchManageSections("")
        waitUntil(vmClear) { it.script?.sectionSearchQuery == "" && it.script?.filteredSections == null }

        releaseClearSave.complete(Unit)
        waitUntil(vmClear) {
            it.script?.retrievalMode == ScriptRetrievalMode.LIBRARY &&
                it.notice == ChatViewModel.SCRIPT_ROLE_MODE_SAVED_NOTICE
        }
        val clearedScript = vmClear.state.value.script!!
        assertEquals("", clearedScript.sectionSearchQuery)
        assertNull(clearedScript.filteredSections)
        assertTrue(clearedScript.searchMatchSources.isEmpty())
        assertFalse(clearedScript.isSearching)

        // 场景 B2：保存挂起期间切换 includeFuture=true，保存完成后保留该开关并按新开关重查
        val toggleStarted = CompletableDeferred<Unit>()
        val releaseToggleSave = CompletableDeferred<Unit>()
        val vmToggle = createVm(
            afterUpdateScriptRoleAndModeForTest = {
                toggleStarted.complete(Unit)
                releaseToggleSave.await()
            },
        )
        vmToggle.parseScriptFile(context.contentResolver, Uri.fromFile(file1), "长街旧案2.txt")
        waitUntil(vmToggle) { it.scriptImportPreview != null && !it.scriptBusy }
        vmToggle.confirmImportScript()
        waitUntil(vmToggle) { it.script != null && !it.scriptBusy }

        vmToggle.searchManageSections("青铜罗盘")
        waitUntil(vmToggle) { it.script?.filteredSections != null && !it.script!!.isSearching }
        assertTrue(vmToggle.state.value.script!!.filteredSections!!.isEmpty())

        vmToggle.updateScriptRoleAndMode(
            retrievalMode = ScriptRetrievalMode.SCENE,
            aiRoleMode = ScriptAiRoleMode.DIRECTOR,
            aiRoleName = "",
            userRoleName = "顾清",
        )
        awaitSignal(toggleStarted)

        vmToggle.setManageSearchIncludeFuture(true)
        waitUntil(vmToggle) {
            val s = it.script
            s != null && s.searchIncludeFuture && !s.isSearching && s.filteredSections?.size == 1
        }

        releaseToggleSave.complete(Unit)
        waitUntil(vmToggle) {
            it.script?.aiRoleMode == ScriptAiRoleMode.DIRECTOR &&
                it.notice == ChatViewModel.SCRIPT_ROLE_MODE_SAVED_NOTICE
        }
        val toggledScript = vmToggle.state.value.script!!
        assertTrue(toggledScript.searchIncludeFuture)
        assertEquals("青铜罗盘", toggledScript.sectionSearchQuery)
        assertEquals(listOf("第二章 密室机关"), toggledScript.filteredSections?.map { it.title })
    }

    @Test
    fun `scriptManageSheet explicit search button clear icon source badge and jump cleanup work in ui`() {
        val submittedQueries = mutableListOf<String>()
        val jumpedTargets = mutableListOf<Int>()
        val futureToggles = mutableListOf<Boolean>()
        val summaryState = mutableStateOf(
            ChatViewModel.ScriptUiSummary(
                scriptId = "s-ui",
                title = "长街奇案",
                currentSectionIndex = 0,
                totalScenes = 2,
                currentSectionTitle = "第一章 茶馆",
                autoAdvance = true,
                turnsSinceAdvance = 0,
                extraOutline = "",
                outlineCharCount = 0,
                sections = listOf(
                    ChatViewModel.ScriptUiSectionSummary("sec-0", 0, "第一章 茶馆", 500, false),
                    ChatViewModel.ScriptUiSectionSummary("sec-1", 1, "第二章 密室", 800, false),
                ),
                retrievalMode = ScriptRetrievalMode.SCENE,
            ),
        )

        composeRule.setContent {
            MaterialTheme {
                ScriptManageSheet(
                    script = summaryState.value,
                    effectiveWindowBudget = Settings.TIER_128K,
                    onToggleAutoAdvance = {},
                    onPreviousSection = {},
                    onNextSection = {},
                    onJumpToSection = { target ->
                        jumpedTargets += target
                        summaryState.value = summaryState.value.copy(
                            currentSectionIndex = target,
                            sectionSearchQuery = "",
                            filteredSections = null,
                            searchMatchSources = emptyMap(),
                        )
                    },
                    onToggleSectionOutline = {},
                    onUpdateExtraOutline = {},
                    onOpenWindowTierSheet = {},
                    onReimport = {},
                    onDeleteScript = {},
                    onDismiss = {},
                    onSearchSections = { q ->
                        submittedQueries += q
                        summaryState.value = if (q.isBlank()) {
                            summaryState.value.copy(
                                sectionSearchQuery = "",
                                filteredSections = null,
                                searchMatchSources = emptyMap(),
                            )
                        } else {
                            summaryState.value.copy(
                                sectionSearchQuery = q,
                                filteredSections = listOf(summaryState.value.sections[1]),
                                searchMatchSources = mapOf("sec-1" to ScriptSectionMatchSource.CONTENT),
                            )
                        }
                    },
                    onToggleSearchIncludeFuture = { enabled ->
                        futureToggles += enabled
                        summaryState.value = summaryState.value.copy(searchIncludeFuture = enabled)
                    },
                )
            }
        }
        composeRule.waitForIdle()

        // 显式输入后点「搜索」才触发搜索，并展示命中数、来源徽章
        composeRule.onNodeWithText(ScriptCopy.SEARCH_SECTION_PLACEHOLDER).performTextInput("怀表")
        composeRule.waitForIdle()
        assertTrue(submittedQueries.isEmpty())

        composeRule.onNodeWithText(ScriptCopy.SEARCH_BUTTON)
            .assertHeightIsAtLeast(48.dp)
            .performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
        assertEquals(listOf("怀表"), submittedQueries)
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasText(ScriptCopy.searchMatchCountHint(1)))
        composeRule.onNodeWithText(ScriptCopy.searchMatchCountHint(1)).assertIsDisplayed()
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasText(ScriptCopy.MATCH_SOURCE_CONTENT))
        composeRule.onNodeWithText(ScriptCopy.MATCH_SOURCE_CONTENT).assertIsDisplayed()

        // 滚回顶部搜索区，点「清空查找」立即恢复完整目录
        composeRule.onNode(hasScrollToNodeAction()).performScrollToIndex(0)
        composeRule.onNodeWithContentDescription(ScriptCopy.SEARCH_CLEAR_CD)
            .performScrollTo()
            .assertHeightIsAtLeast(48.dp)
            .performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
        assertEquals(listOf("怀表", ""), submittedQueries)
        assertNull(summaryState.value.filteredSections)

        // 开启「同时查找未演到的后续章节」复选框
        composeRule.onNodeWithText(ScriptCopy.SEARCH_INCLUDE_FUTURE_TITLE)
            .performScrollTo()
            .assertHeightIsAtLeast(48.dp)
            .performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
        assertEquals(listOf(true), futureToggles)

        // 再搜索后点击匹配结果跳幕：自动清空搜索状态
        composeRule.onNode(hasScrollToNodeAction()).performScrollToIndex(0)
        composeRule.onNodeWithText(ScriptCopy.SEARCH_SECTION_PLACEHOLDER)
            .performScrollTo()
            .performTextInput("怀表")
        composeRule.onNodeWithText(ScriptCopy.SEARCH_BUTTON)
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("第二章 密室"))
        composeRule.onNodeWithText("第二章 密室")
            .performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
        assertEquals(listOf(1), jumpedTargets)
        assertEquals("", summaryState.value.sectionSearchQuery)
        assertNull(summaryState.value.filteredSections)
    }

    private fun enqueueStream(response: MockResponse) {
        streamResponses.add(response)
    }

    private fun itBannerMessage(vm: ChatViewModel): String? = vm.state.value.sceneAdvanceBanner?.message

    private fun awaitSignal(signal: CompletableDeferred<Unit>) {
        val deadline = System.currentTimeMillis() + 8_000L
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (signal.isCompleted) return
            Thread.sleep(20L)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("等待并发挂起信号超时", signal.isCompleted)
    }

    private fun waitUntil(
        viewModel: ChatViewModel,
        predicate: (ChatViewModel.UiState) -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + 8_000L
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate(viewModel.state.value)) return
            Thread.sleep(20L)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("等待 ChatViewModel 状态超时：${viewModel.state.value}", predicate(viewModel.state.value))
    }

    private fun sseResponse(vararg frames: String): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "text/event-stream")
        .setBody(buildString {
            frames.forEach { append("data: ").append(it).append("\n\n") }
            append("data: [DONE]\n\n")
        })

    private fun installLocalDeepSeekDns(target: AppContainer) {
        val delegateField = AppContainer::class.java.getDeclaredField("http\$delegate").apply {
            isAccessible = true
        }
        val lazyDelegate = delegateField.get(target)
        val cachedValueField = lazyDelegate.javaClass.getDeclaredField("_value").apply {
            isAccessible = true
        }
        val localOnlyHttp = HttpFactory.create()
            .newBuilder()
            .proxy(Proxy.NO_PROXY)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    if (hostname != "api.deepseek.com") throw UnknownHostException(hostname)
                    return listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
                }
            })
            .build()
        cachedValueField.set(lazyDelegate, localOnlyHttp)
    }
}
