package cc.pulsez.app.ui.chat

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import cc.pulsez.app.AppContainer
import cc.pulsez.app.data.attachments.AttachmentStore
import cc.pulsez.app.data.db.MessageEntity
import cc.pulsez.app.data.settings.Settings
import cc.pulsez.app.data.settings.SettingsStore
import cc.pulsez.app.ui.settings.WindowTierCopy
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
 * 单聊「当前对话记忆长度」覆盖功能离线测试：
 * - 默认跟随全局 128k；
 * - 聊天窗修改仅影响当前 thread，不改全局设置与其他对话；
 * - 改回 `null` 恢复跟随全局；
 * - 当前段估算用量超过新档位 90% 阈值时触发归档安抚提示，未超过时不触发。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatWindowTierOverrideTest {

    private companion object {
        const val APP_DB_NAME = "pulsez.db"
    }

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var container: AppContainer
    private lateinit var characterId: String
    private lateinit var threadId: String
    private lateinit var otherThreadId: String
    private val viewModelStores = mutableListOf<ViewModelStore>()

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(APP_DB_NAME)
        SettingsStore(context).update { it.clear() }
        AttachmentStore.install(AttachmentStore.forContext(context))
        container = AppContainer(
            context,
            secretReader = { null },
            secretRemover = {},
            secretWriter = { _, _ -> },
        )
        val (character, thread) = container.characters.createWithThread(name = "阿淮", persona = "温和")
        val (_, otherThread) = container.characters.createWithThread(name = "林夕", persona = "冷静")
        characterId = character.id
        threadId = thread.id
        otherThreadId = otherThread.id
    }

    @After
    fun tearDown() {
        viewModelStores.forEach { runCatching { it.clear() } }
        viewModelStores.clear()
        runCatching { shadowOf(Looper.getMainLooper()).idle() }
        runCatching { container.database.close() }
        AttachmentStore.resetForTest()
        context.deleteDatabase(APP_DB_NAME)
    }

    private fun createVm(): ChatViewModel {
        val store = ViewModelStore()
        viewModelStores.add(store)
        val vm = ViewModelProvider(
            store,
            ChatViewModel.factory(container = container, characterId = characterId),
        )[ChatViewModel::class.java]
        val deadline = System.currentTimeMillis() + 5_000L
        while (!vm.state.value.ready && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("ChatViewModel 应完成加载", vm.state.value.ready)
        return vm
    }

    @Test
    fun `default follows global 128k and thread override is isolated and reversible`() = runBlocking {
        val vm = createVm()
        assertEquals(Settings.TIER_128K, vm.state.value.globalWindowTier)
        assertNull(vm.state.value.threadWindowTierOverride)
        assertEquals(
            Settings.TIER_128K,
            effectiveWindowBudget(vm.state.value.threadWindowTierOverride, vm.state.value.globalWindowTier),
        )

        // 修改当前对话为 64k：仅当前 thread 写入，不改全局设置与其他对话
        vm.setThreadWindowTierOverride(Settings.TIER_64K)
        val deadline1 = System.currentTimeMillis() + 3_000L
        while (vm.state.value.threadWindowTierOverride != Settings.TIER_64K && System.currentTimeMillis() < deadline1) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertEquals(Settings.TIER_64K, vm.state.value.threadWindowTierOverride)
        assertEquals(Settings.TIER_64K, container.database.threadDao().byId(threadId)?.windowTierOverride)
        assertNull("其他对话不应受影响", container.database.threadDao().byId(otherThreadId)?.windowTierOverride)
        assertEquals(
            "全局默认不应被单聊修改",
            Settings.TIER_128K,
            container.settings.flow.first().windowTier,
        )

        // 改回 null：恢复跟随全局
        vm.setThreadWindowTierOverride(null)
        val deadline2 = System.currentTimeMillis() + 3_000L
        while (vm.state.value.threadWindowTierOverride != null && System.currentTimeMillis() < deadline2) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertNull(vm.state.value.threadWindowTierOverride)
        assertNull(container.database.threadDao().byId(threadId)?.windowTierOverride)
    }

    @Test
    fun `archive hint triggers only when open segment reaches 90 percent of effective budget`() = runBlocking {
        // 纯边界：64k 的 90% 交接阈值是 57,600
        assertFalse(shouldShowWindowTierArchiveHint(57_599, Settings.TIER_64K, Settings.TIER_128K))
        assertTrue(shouldShowWindowTierArchiveHint(57_600, Settings.TIER_64K, Settings.TIER_128K))
        // 跟随默认 128k（90% = 115,200）时，60,000 不触发
        assertFalse(shouldShowWindowTierArchiveHint(60_000, null, Settings.TIER_128K))

        // ViewModel 刷新 openSegmentEstimatedTokens 与 DB 一致
        val activeSegmentId = container.database.threadDao().byId(threadId)!!.activeSegmentId!!
        container.database.messageDao().upsert(
            MessageEntity(
                id = "m-heavy",
                threadId = threadId,
                segmentId = activeSegmentId,
                role = "user",
                content = "测试累计用量",
                tokens = 60_000,
                emotion = null,
                status = "OK",
                draft = null,
                usageIn = null,
                usageOut = null,
                previousContent = null,
                createdAt = 1_000L,
            ),
        )
        val vm = createVm()
        vm.refreshWindowTierSheet()
        val deadline = System.currentTimeMillis() + 3_000L
        while (vm.state.value.openSegmentEstimatedTokens != 60_000 && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertEquals(60_000, vm.state.value.openSegmentEstimatedTokens)
        assertFalse(
            shouldShowWindowTierArchiveHint(
                vm.state.value.openSegmentEstimatedTokens,
                vm.state.value.threadWindowTierOverride,
                vm.state.value.globalWindowTier,
            ),
        )
        assertTrue(
            shouldShowWindowTierArchiveHint(
                vm.state.value.openSegmentEstimatedTokens,
                Settings.TIER_64K,
                vm.state.value.globalWindowTier,
            ),
        )
    }

    @Test
    fun `chat top bar menu opens memory length dialog and toggles archive hint`() {
        val overrideState = mutableStateOf<Int?>(null)
        val estimatedState = mutableStateOf(60_000)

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
                    threadWindowTierOverride = overrideState.value,
                    globalWindowTier = Settings.TIER_128K,
                    openSegmentEstimatedTokens = estimatedState.value,
                    onSelectThreadWindowTierOverride = { overrideState.value = it },
                )
            }
        }

        // 顶栏「更多选项」触控 ≥48dp，点击展开菜单
        composeRule.onNodeWithContentDescription("更多选项")
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        composeRule.onNodeWithText(WindowTierCopy.THREAD_ENTRY_TITLE)
            .assertIsDisplayed()
            .performClick()

        // 弹层显示 4 个单选选项且默认未触发归档提示（60k < 128k * 0.9）
        composeRule.onNodeWithText(WindowTierCopy.FOLLOW_DEFAULT).assertIsDisplayed()
        composeRule.onNodeWithText("当前全局：均衡").assertIsDisplayed()
        composeRule.onNodeWithText(WindowTierCopy.TIER_SAVE).assertIsDisplayed()
        composeRule.onNodeWithText(WindowTierCopy.TIER_BALANCED).assertIsDisplayed()
        composeRule.onNodeWithText(WindowTierCopy.TIER_LONG).assertIsDisplayed()
        composeRule.onNodeWithText(WindowTierCopy.ARCHIVE_HINT).assertDoesNotExist()

        // 切到「省着用」（64k，90% = 57,600 <= 60,000）→ 出现归档安抚提示
        composeRule.onNodeWithText(WindowTierCopy.TIER_SAVE).performClick()
        assertEquals(Settings.TIER_64K, overrideState.value)
        composeRule.onNodeWithText(WindowTierCopy.ARCHIVE_HINT)
            .performScrollTo()
            .assertIsDisplayed()

        // 切回「跟随默认」→ 归档安抚提示消失
        composeRule.onNodeWithText(WindowTierCopy.FOLLOW_DEFAULT).performClick()
        assertNull(overrideState.value)
        composeRule.onNodeWithText(WindowTierCopy.ARCHIVE_HINT).assertDoesNotExist()
    }
}
