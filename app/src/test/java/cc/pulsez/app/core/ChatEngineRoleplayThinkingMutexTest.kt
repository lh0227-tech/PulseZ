package cc.pulsez.app.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.pulsez.app.AppContainer
import cc.pulsez.app.data.settings.SettingsStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 验证 `ChatEngine` 与深度思考 / 入戏互斥规则：
 * - DeepSeek 端点且 `thinkingEnabled = true` 时，`prepare` 不注入 `CreativeMode.LAYER`；
 * - 底层 `creativeMode` / `roleplayEnabledIds` 保留不被抹除；
 * - 关闭 `thinkingEnabled`（或切到非 DeepSeek 端点）后，原入戏设定立即恢复注入 `CreativeMode.LAYER`。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChatEngineRoleplayThinkingMutexTest {

    private lateinit var context: Context
    private var container: AppContainer? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase("pulsez.db")
        runBlocking { SettingsStore(context).update { it.clear() } }
    }

    @After
    fun tearDown() {
        runCatching { container?.database?.close() }
        context.deleteDatabase("pulsez.db")
    }

    @Test
    fun `prepare skips CreativeMode layer while deep thinking is active on DeepSeek and restores when turned off`() = runBlocking {
        val app = AppContainer(context)
        container = app
        val (character, thread) = app.characters.createWithThread(
            name = "阿淮",
            persona = "温柔、话不多。",
        )

        app.settings.setChatBoundEndpoint(
            baseUrl = "https://api.deepseek.com",
            model = "deepseek-chat",
            keyHost = "https://api.deepseek.com",
        )
        app.settings.setRoleplayOverride(character.id, true)
        app.settings.setThinkingEnabled(true)

        val thinkingSettings = app.settings.flow.first()
        assertTrue(ChatEngine.isSessionThinkingActive(thinkingSettings))
        assertFalse(ChatEngine.effectiveRoleplayEnabled(thinkingSettings, character.id))

        val whileThinking = app.engine.prepare(
            thread = thread,
            characterId = character.id,
            userText = "今晚月色不错",
            requestSettings = thinkingSettings,
        )
        val systemWhileThinking = whileThinking.messages.first().content
        assertFalse(
            "深度思考开启时系统提示词不得注入 CreativeMode.LAYER",
            systemWhileThinking.contains(CreativeMode.LAYER),
        )

        // 关闭深度思考后，原角色级入戏覆盖自动恢复注入
        app.settings.setThinkingEnabled(false)
        val restoredSettings = app.settings.flow.first()
        assertFalse(ChatEngine.isSessionThinkingActive(restoredSettings))
        assertTrue(ChatEngine.effectiveRoleplayEnabled(restoredSettings, character.id))

        val afterRestore = app.engine.prepare(
            thread = thread,
            characterId = character.id,
            userText = "今晚月色不错",
            requestSettings = restoredSettings,
        )
        val systemAfterRestore = afterRestore.messages.first().content
        assertTrue(
            "关闭深度思考后应自动恢复注入 CreativeMode.LAYER",
            systemAfterRestore.contains(CreativeMode.LAYER),
        )
    }

    @Test
    fun `non-DeepSeek endpoint ignores leftover thinkingEnabled flag and keeps roleplay active`() = runBlocking {
        val app = AppContainer(context)
        container = app
        val (character, thread) = app.characters.createWithThread(
            name = "阿淮",
            persona = "温柔、话不多。",
        )

        app.settings.setChatBoundEndpoint(
            baseUrl = "https://api.siliconflow.cn/v1",
            model = "deepseek-ai/DeepSeek-V3",
            keyHost = "https://api.siliconflow.cn",
        )
        app.settings.setCreativeMode(true)
        app.settings.setThinkingEnabled(true)

        val settings = app.settings.flow.first()
        assertFalse(ChatEngine.isSessionThinkingActive(settings))
        assertTrue(ChatEngine.effectiveRoleplayEnabled(settings, character.id))

        val prepared = app.engine.prepare(
            thread = thread,
            characterId = character.id,
            userText = "继续聊",
            requestSettings = settings,
        )
        assertTrue(prepared.messages.first().content.contains(CreativeMode.LAYER))
    }
}
