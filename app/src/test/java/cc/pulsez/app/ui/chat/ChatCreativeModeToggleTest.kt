package cc.pulsez.app.ui.chat

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.os.Looper
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import cc.pulsez.app.AppContainer
import cc.pulsez.app.data.settings.Settings
import cc.pulsez.app.data.settings.SettingsStore
import cc.pulsez.app.media.ThumbnailCache
import cc.pulsez.app.ui.copy.RoleplayCopy
import cc.pulsez.app.ui.settings.CreativeModeCopy
import cc.pulsez.app.ui.theme.PulsezTheme
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 聊天页顶栏「入戏中 / 已出戏」胶囊开关、居中渐消浮窗及深度思考互斥拦截离线测试。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatCreativeModeToggleTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase("pulsez.db")
        runBlocking { SettingsStore(context).update { it.clear() } }
    }

    @After
    fun tearDown() {
        ThumbnailCache.evictAll()
    }

    @Test
    fun `normal mode shows inactive pill with 48dp touch target and opens intro dialog when unseen`() {
        val enterCalls = AtomicInteger()
        val seenCalls = AtomicInteger()
        val creativeMode = mutableStateOf(false)
        val introSeen = mutableStateOf(false)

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
                    creativeMode = creativeMode.value,
                    creativeModeIntroSeen = introSeen.value,
                    onEnterCreativeMode = {
                        enterCalls.incrementAndGet()
                        creativeMode.value = true
                    },
                    onCreativeModeIntroSeen = {
                        seenCalls.incrementAndGet()
                        introSeen.value = true
                    },
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText(RoleplayCopy.PILL_INACTIVE)
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText(CreativeModeCopy.DIALOG_TITLE).assertIsDisplayed()
        assertEquals(0, enterCalls.get())

        composeRule.onNodeWithText(CreativeModeCopy.CONFIRM)
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        composeRule.waitForIdle()

        assertEquals(1, enterCalls.get())
        assertEquals(1, seenCalls.get())
        composeRule.onNodeWithText(CreativeModeCopy.DIALOG_TITLE).assertDoesNotExist()
        composeRule.onNodeWithText(RoleplayCopy.PILL_ACTIVE)
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun `unseen intro dialog dismiss marks seen without entering creative mode`() {
        val enterCalls = AtomicInteger()
        val seenCalls = AtomicInteger()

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
                    creativeMode = false,
                    creativeModeIntroSeen = false,
                    onEnterCreativeMode = { enterCalls.incrementAndGet() },
                    onCreativeModeIntroSeen = { seenCalls.incrementAndGet() },
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText(RoleplayCopy.PILL_INACTIVE).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(CreativeModeCopy.DIALOG_TITLE).assertIsDisplayed()

        composeRule.onNodeWithText(CreativeModeCopy.DISMISS)
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        composeRule.waitForIdle()

        assertEquals(0, enterCalls.get())
        assertEquals(1, seenCalls.get())
        composeRule.onNodeWithText(CreativeModeCopy.DIALOG_TITLE).assertDoesNotExist()
        composeRule.onNodeWithText(RoleplayCopy.PILL_INACTIVE).assertIsDisplayed()
    }

    @Test
    fun `seen intro enters creative mode directly and creative mode exits directly`() {
        val enterCalls = AtomicInteger()
        val exitCalls = AtomicInteger()
        val creativeMode = mutableStateOf(false)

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
                    creativeMode = creativeMode.value,
                    creativeModeIntroSeen = true,
                    onEnterCreativeMode = {
                        enterCalls.incrementAndGet()
                        creativeMode.value = true
                    },
                    onExitCreativeMode = {
                        exitCalls.incrementAndGet()
                        creativeMode.value = false
                    },
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText(RoleplayCopy.PILL_INACTIVE).performClick()
        composeRule.waitForIdle()

        assertEquals(1, enterCalls.get())
        composeRule.onNodeWithText(CreativeModeCopy.DIALOG_TITLE).assertDoesNotExist()
        composeRule.onNodeWithText(RoleplayCopy.PILL_ACTIVE).assertIsDisplayed()
        composeRule.onNodeWithText(RoleplayCopy.PILL_INACTIVE).assertDoesNotExist()

        composeRule.onNodeWithText(RoleplayCopy.PILL_ACTIVE).performClick()
        composeRule.waitForIdle()

        assertEquals(1, exitCalls.get())
        composeRule.onNodeWithText(RoleplayCopy.PILL_INACTIVE).assertIsDisplayed()
    }

    @Test
    fun `viewModel enterCreativeMode and exitCreativeMode persist setting and emit temperature toast`() {
        val container = AppContainer(context)
        try {
            val vm = ChatViewModel(container, "char-creative-toggle-test")

            vm.enterCreativeMode()
            awaitMainCondition {
                vm.state.value.creativeMode &&
                    vm.state.value.roleplayToast?.message == "入戏成功 · 当前温度 1.05，更沉浸更有画面感"
            }
            assertTrue(runBlocking { container.settings.flow.first().creativeMode })
            val firstToken = vm.state.value.roleplayToast!!.token

            vm.exitCreativeMode()
            awaitMainCondition {
                !vm.state.value.creativeMode &&
                    vm.state.value.roleplayToast?.message == "出戏成功 · 当前温度 1.00，回归日常聊天"
            }
            assertFalse(runBlocking { container.settings.flow.first().creativeMode })
            assertTrue(vm.state.value.roleplayToast!!.token > firstToken)
        } finally {
            runCatching { container.database.close() }
        }
    }

    @Test
    fun `center toast auto-dismisses after 2000ms and rapid consecutive clicks refresh timer by token`() {
        val toastState = mutableStateOf<ChatViewModel.RoleplayToast?>(null)
        val dismissCalls = AtomicInteger()

        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.setContent {
                PulsezTheme(darkTheme = false) {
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
                        roleplayToast = toastState.value,
                        onDismissRoleplayToast = {
                            dismissCalls.incrementAndGet()
                            toastState.value = null
                        },
                    )
                }
            }
            composeRule.waitForIdle()

            // 第 1 次触发浮窗
            Snapshot.withMutableSnapshot {
                toastState.value = ChatViewModel.RoleplayToast(
                    token = 1L,
                    message = RoleplayCopy.enteredToast(ChatViewModel.CREATIVE_TEMPERATURE),
                )
            }
            composeRule.waitForIdle()
            composeRule.mainClock.advanceTimeBy(1_200L)
            composeRule.waitForIdle()
            composeRule.onNodeWithTag(CHAT_ROLEPLAY_TOAST_TEST_TAG)
                .assertIsDisplayed()
                .assertHasNoClickAction()
            composeRule.onNodeWithText("入戏成功 · 当前温度 1.05，更沉浸更有画面感").assertIsDisplayed()

            // 1.2s 后快速连击第 2 次（新 token 刷新 2000ms 计时器）
            Snapshot.withMutableSnapshot {
                toastState.value = ChatViewModel.RoleplayToast(
                    token = 2L,
                    message = RoleplayCopy.exitedToast(ChatViewModel.DEFAULT_TEMPERATURE),
                )
            }
            composeRule.waitForIdle()
            composeRule.mainClock.advanceTimeBy(1_200L)
            composeRule.waitForIdle()
            // 距第 1 次已 2.4s，但距第 2 次仅 1.2s：旧计时不得提前熄灭新浮窗
            assertEquals(0, dismissCalls.get())
            composeRule.onNodeWithTag(CHAT_ROLEPLAY_TOAST_TEST_TAG).assertIsDisplayed()
            composeRule.onNodeWithText("出戏成功 · 当前温度 1.00，回归日常聊天").assertIsDisplayed()

            // 再走完第 2 次剩余停留 + 淡出动画，浮窗自动消失并回调 onDismiss
            composeRule.mainClock.advanceTimeBy(1_200L)
            composeRule.waitForIdle()
            assertEquals(1, dismissCalls.get())
            assertNull(toastState.value)
            composeRule.onNodeWithTag(CHAT_ROLEPLAY_TOAST_TEST_TAG).assertDoesNotExist()
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    @Test
    fun `deep thinking mutex forces inactive display, blocks enter with toast, and restores override when thinking turns off`() = runBlocking {
        val container = AppContainer(context = context, secretReader = { "sk-test" })
        try {
            container.settings.setChatBoundEndpoint(
                baseUrl = "https://api.deepseek.com",
                model = "deepseek-chat",
                keyHost = "https://api.deepseek.com",
            )
            val (character, _) = container.characters.createWithThread("顾言", "老街书店老板")
            // 角色级入戏覆盖已开启，同时全局思考也开启
            container.settings.setRoleplayOverride(character.id, true)
            container.settings.setThinkingEnabled(true)

            val vm = ChatViewModel(container, character.id)
            awaitMainCondition { vm.state.value.ready }

            // 1. 深度思考开启时：生效态强制为 false，但不擦除原本的 roleplayEnabledIds 覆盖
            assertFalse(vm.state.value.creativeMode)
            assertTrue(character.id in container.settings.flow.first().roleplayEnabledIds)

            composeRule.setContent {
                val state by vm.state.collectAsState()
                val currentSettings by container.settings.flow.collectAsState(initial = Settings())
                PulsezTheme(darkTheme = false) {
                    ChatScreen(
                        characterName = state.name,
                        messages = state.messages,
                        input = state.input,
                        isStreaming = state.streaming,
                        showAiBadge = false,
                        onInputChange = vm::onInputChange,
                        onSend = { vm.send() },
                        onStop = vm::stop,
                        onBack = {},
                        onOpenMemory = {},
                        onDismissAiBadge = {},
                        deepSeekProvider = true,
                        thinkingEnabled = currentSettings.thinkingEnabled,
                        creativeMode = state.creativeMode,
                        creativeModeIntroSeen = false,
                        onEnterCreativeMode = vm::enterCreativeMode,
                        onExitCreativeMode = vm::exitCreativeMode,
                        roleplayToast = state.roleplayToast,
                        onDismissRoleplayToast = vm::dismissRoleplayToast,
                    )
                }
            }
            composeRule.waitForIdle()

            // 顶栏显示「已出戏」
            composeRule.onNodeWithText(RoleplayCopy.PILL_INACTIVE).assertIsDisplayed()
            composeRule.onNodeWithText(RoleplayCopy.PILL_ACTIVE).assertDoesNotExist()

            // 2. 深度思考开启期间点击顶栏开关试图开启入戏：拒绝开启，不弹首次说明，居中显示拦截浮窗
            composeRule.onNodeWithTag(CHAT_ROLEPLAY_PILL_TEST_TAG).performClick()
            awaitMainCondition {
                vm.state.value.roleplayToast?.message == RoleplayCopy.THINKING_BLOCKED
            }
            composeRule.waitForIdle()

            assertFalse(vm.state.value.creativeMode)
            composeRule.onNodeWithText(CreativeModeCopy.DIALOG_TITLE).assertDoesNotExist()
            composeRule.onNodeWithText(RoleplayCopy.THINKING_BLOCKED).assertIsDisplayed()
            composeRule.onNodeWithText(RoleplayCopy.PILL_INACTIVE).assertIsDisplayed()

            // 3. 关闭深度思考后：原本的角色级入戏覆盖自动恢复生效 -> 顶栏切回「入戏中」
            vm.onToggleThinking(false)
            awaitMainCondition { vm.state.value.creativeMode }
            composeRule.waitForIdle()

            composeRule.onNodeWithText(RoleplayCopy.PILL_ACTIVE).assertIsDisplayed()
            assertTrue(character.id in container.settings.flow.first().roleplayEnabledIds)

            // 4. 再重新打开深度思考：顶栏立刻自动回落为「已出戏」，仍不抹除原入戏覆盖
            vm.onToggleThinking(true)
            awaitMainCondition { !vm.state.value.creativeMode }
            composeRule.waitForIdle()

            composeRule.onNodeWithText(RoleplayCopy.PILL_INACTIVE).assertIsDisplayed()
            assertTrue(character.id in container.settings.flow.first().roleplayEnabledIds)
        } finally {
            runCatching { container.database.close() }
        }
    }

    @Test
    fun `syncRoleplaySettings restores global creativeMode when deep thinking is turned off or provider switches`() = runBlocking {
        val container = AppContainer(context = context)
        try {
            container.settings.setChatBoundEndpoint(
                baseUrl = "https://api.deepseek.com",
                model = "deepseek-chat",
                keyHost = "https://api.deepseek.com",
            )
            val (character, _) = container.characters.createWithThread("阿淮", "温柔、话不多。")
            container.settings.setCreativeMode(true)
            container.settings.setThinkingEnabled(true)

            val vm = ChatViewModel(container, character.id)
            awaitMainCondition { vm.state.value.ready }
            assertFalse(vm.state.value.creativeMode)

            // 模拟离开页面后在设置/配置里关闭思考或切换非 DeepSeek 端点，返回聊天页由 AppRoot 同步
            container.settings.setThinkingEnabled(false)
            vm.syncRoleplaySettings(container.settings.flow.first())
            assertTrue(vm.state.value.creativeMode)

            container.settings.setThinkingEnabled(true)
            vm.syncRoleplaySettings(container.settings.flow.first())
            assertFalse(vm.state.value.creativeMode)

            // 切换到第三方端点后，深度思考不生效，原全局入戏设置恢复生效
            container.settings.setChatEndpoint("https://api.siliconflow.cn/v1", "deepseek-ai/DeepSeek-V3")
            vm.syncRoleplaySettings(container.settings.flow.first())
            assertTrue(vm.state.value.creativeMode)
        } finally {
            runCatching { container.database.close() }
        }
    }

    @Test
    fun `pill adapts cleanly on dark and light card backgrounds`() {
        val darkBg = File(context.cacheDir, "roleplay-dark-bg.png").apply {
            val bmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
                eraseColor(AndroidColor.rgb(18, 18, 24))
            }
            FileOutputStream(this).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()
        }
        try {
            val creativeMode = mutableStateOf(false)
            val isDarkBg = mutableStateOf(true)

            composeRule.setContent {
                PulsezTheme(darkTheme = false) {
                    ChatScreen(
                        characterName = "南风",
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
                        creativeMode = creativeMode.value,
                        creativeModeIntroSeen = true,
                        onEnterCreativeMode = { creativeMode.value = true },
                        onExitCreativeMode = { creativeMode.value = false },
                        backgroundFilePath = darkBg.absolutePath,
                        backgroundVisible = true,
                        backgroundIsDark = isDarkBg.value,
                    )
                }
            }
            composeRule.waitForIdle()

            composeRule.onNodeWithText(RoleplayCopy.PILL_INACTIVE).assertIsDisplayed().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText(RoleplayCopy.PILL_ACTIVE).assertIsDisplayed()

            isDarkBg.value = false
            composeRule.waitForIdle()
            composeRule.onNodeWithText(RoleplayCopy.PILL_ACTIVE).assertIsDisplayed().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText(RoleplayCopy.PILL_INACTIVE).assertIsDisplayed()
        } finally {
            darkBg.delete()
        }
    }

    @Test
    fun `roleplay pill and toast copy obey AGENTS article 8 redlines`() {
        val bannedTech = listOf(
            "token", "上下文", "窗口", "向量", "embedding", "Embedding",
            "缓存", "关键词", "记忆检索", "记忆系统", "模型", "Baton", "baton", "片",
        )
        val bannedPronouns = listOf("她", "他")
        val bannedWarmth = listOf("我们", "亲", "小可爱", "您好", "...")

        val copyList = RoleplayCopy.allStaticCopyForTest(
            creativeTemperature = ChatViewModel.CREATIVE_TEMPERATURE,
            defaultTemperature = ChatViewModel.DEFAULT_TEMPERATURE,
        )
        copyList.forEach { (key, text) ->
            bannedTech.forEach { word ->
                assertFalse("「$key」包含禁用词「$word」：$text", text.contains(word))
            }
            bannedPronouns.forEach { pronoun ->
                assertFalse("「$key」包含禁用代词「$pronoun」：$text", text.contains(pronoun))
            }
            bannedWarmth.forEach { phrase ->
                assertFalse("「$key」包含禁用语「$phrase」：$text", text.contains(phrase))
            }
        }
    }

    private fun awaitMainCondition(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return
            if (System.currentTimeMillis() >= deadline) {
                throw AssertionError("Timed out waiting for ChatViewModel state update")
            }
            Thread.sleep(20L)
        }
    }
}
