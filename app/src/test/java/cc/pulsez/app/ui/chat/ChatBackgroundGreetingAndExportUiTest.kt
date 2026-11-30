package cc.pulsez.app.ui.chat

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import cc.pulsez.app.media.ThumbnailCache
import cc.pulsez.app.ui.copy.CardPackCopy
import cc.pulsez.app.ui.theme.LightInk
import cc.pulsez.app.ui.theme.PulsezTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatBackgroundGreetingAndExportUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        ThumbnailCache.evictAll()
    }

    @Test
    fun `resolveChatBackgroundPalette switches white and dark text plus scrim alphas`() {
        val inactive = resolveChatBackgroundPalette(
            hasActiveBackground = false,
            backgroundIsDark = true,
            systemDarkTheme = false,
        )
        assertFalse(inactive.active)
        assertEquals(Color.Transparent, inactive.scrimColor)
        assertEquals(Color.Unspecified, inactive.primaryText)

        val darkBg = resolveChatBackgroundPalette(
            hasActiveBackground = true,
            backgroundIsDark = true,
            systemDarkTheme = false,
        )
        assertTrue(darkBg.active)
        assertTrue(darkBg.isDarkBackground)
        assertEquals(Color.White, darkBg.primaryText)
        assertEquals(0.35f, darkBg.scrimColor.alpha, 0.01f)

        val lightBg = resolveChatBackgroundPalette(
            hasActiveBackground = true,
            backgroundIsDark = false,
            systemDarkTheme = true,
        )
        assertTrue(lightBg.active)
        assertFalse(lightBg.isDarkBackground)
        assertEquals(LightInk, lightBg.primaryText)
        assertEquals(0.45f, lightBg.scrimColor.alpha, 0.01f)
    }

    @Test
    fun `greeting cycle rule only allows first assistant turn before any user message`() {
        val greetingOnly = listOf(ChatUiMessage(id = "a1", role = "assistant", text = "开场白一"))
        assertTrue(
            GreetingCycleRules.shouldShowCycleButton(
                canCycleGreeting = true,
                greetingCount = 3,
                messages = greetingOnly,
                messageIndex = 0,
                firstAssistantIndex = 0,
            ),
        )
        assertFalse(
            GreetingCycleRules.shouldShowCycleButton(
                canCycleGreeting = true,
                greetingCount = 1,
                messages = greetingOnly,
                messageIndex = 0,
                firstAssistantIndex = 0,
            ),
        )

        val withUser = listOf(
            ChatUiMessage(id = "a1", role = "assistant", text = "开场白一"),
            ChatUiMessage(id = "u1", role = "user", text = "你好"),
        )
        assertFalse(
            GreetingCycleRules.shouldShowCycleButton(
                canCycleGreeting = true,
                greetingCount = 3,
                messages = withUser,
                messageIndex = 0,
                firstAssistantIndex = 0,
            ),
        )
    }

    @Test
    fun `chatScreen renders greeting cycle button, background toggle, and export role dialog`() {
        val bgFile = File(context.cacheDir, "chat-bg-test.png").apply {
            val bmp = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888).apply {
                eraseColor(AndroidColor.rgb(20, 24, 30))
            }
            FileOutputStream(this).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()
        }
        try {
            var greetingIdx by mutableStateOf(0)
            var bgVisible by mutableStateOf(true)
            var bgIsDark by mutableStateOf<Boolean?>(null)
            val cycleCalls = AtomicInteger(0)
            val zipShareCalls = AtomicInteger(0)
            val zipSaveCalls = AtomicInteger(0)
            val pngShareCalls = AtomicInteger(0)
            val worldbookSaveCalls = AtomicInteger(0)

            composeRule.setContent {
                PulsezTheme(darkTheme = false) {
                    ChatScreen(
                        characterName = "南风",
                        messages = listOf(
                            ChatUiMessage(id = "g-1", role = "assistant", text = "海风很大，要进来坐坐吗？"),
                        ),
                        input = "",
                        isStreaming = false,
                        showAiBadge = false,
                        onInputChange = {},
                        onSend = {},
                        onStop = {},
                        onBack = {},
                        onOpenMemory = {},
                        onDismissAiBadge = {},
                        backgroundFilePath = bgFile.absolutePath,
                        backgroundVisible = bgVisible,
                        backgroundIsDark = bgIsDark,
                        onBackgroundLuminanceSampled = { bgIsDark = it },
                        onToggleBackgroundVisible = { bgVisible = !bgVisible },
                        greetingCount = 3,
                        greetingIndex = greetingIdx,
                        canCycleGreeting = true,
                        onCycleGreeting = {
                            cycleCalls.incrementAndGet()
                            greetingIdx = (greetingIdx + 1) % 3
                        },
                        canExportPngCard = true,
                        canExportWorldbook = true,
                        onExportRoleZipShare = { zipShareCalls.incrementAndGet() },
                        onExportRoleZipSave = { zipSaveCalls.incrementAndGet() },
                        onExportTavernPngShare = { pngShareCalls.incrementAndGet() },
                        onExportWorldbookSave = { worldbookSaveCalls.incrementAndGet() },
                    )
                }
            }
            composeRule.waitForIdle()

            // Luminance sampled on IO thread and cached via callback
            composeRule.waitUntil(timeoutMillis = 3_000L) { bgIsDark == true }

            // Multi-greeting cycle button
            composeRule.onNodeWithText("换一个开场白（1/3）").assertIsDisplayed().performClick()
            composeRule.waitForIdle()
            assertEquals(1, cycleCalls.get())
            composeRule.onNodeWithText("换一个开场白（2/3）").assertIsDisplayed()

            // More menu -> background toggle
            composeRule.onNodeWithContentDescription("更多选项").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("聊天背景").assertIsDisplayed()
            composeRule.onNodeWithText("开启").assertIsDisplayed()
            composeRule.onNodeWithText("聊天背景").performClick()
            composeRule.waitForIdle()
            assertFalse(bgVisible)

            // Re-open menu -> shows 已关闭 -> open export dialog
            composeRule.onNodeWithContentDescription("更多选项").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("已关闭").assertIsDisplayed()
            composeRule.onNodeWithText("导出角色包").performClick()
            composeRule.waitForIdle()

            // Export dialog privacy promise and options
            composeRule.onNodeWithText(ChatRoleExportCopy.EXPORT_PRIVACY_PROMISE).assertIsDisplayed()
            composeRule.onNodeWithText(ChatRoleExportCopy.EXPORT_ZIP_SHARE).assertIsDisplayed().performClick()
            composeRule.waitForIdle()
            assertEquals(1, zipShareCalls.get())

            // Re-open export dialog and test PNG / Worldbook / ZIP save callbacks
            composeRule.onNodeWithContentDescription("更多选项").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("导出角色包").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText(ChatRoleExportCopy.EXPORT_PNG_SECTION).performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithText(ChatRoleExportCopy.EXPORT_WORLDBOOK_SECTION).performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithText(ChatRoleExportCopy.EXPORT_ZIP_SAVE).performScrollTo().performClick()
            composeRule.waitForIdle()
            assertEquals(1, zipSaveCalls.get())
        } finally {
            bgFile.delete()
        }
    }

    @Test
    fun `all v090 user-visible copy obeys AGENTS article 8 redlines`() {
        val bannedTech = listOf(
            "token", "上下文", "窗口", "向量", "embedding", "Embedding",
            "缓存", "关键词", "记忆检索", "记忆系统", "Baton", "baton", "片",
        )
        val bannedPronouns = listOf("她", "他")
        val bannedWarmth = listOf("我们", "亲", "小可爱", "您好", "...")

        val allCopy = ChatRoleExportCopy.allStaticCopyForTest() + listOf(
            "IM_COMPRESSED_CARD_ERROR" to CardPackCopy.IM_COMPRESSED_CARD_ERROR,
            "UNSUPPORTED_IMAGE_CARD_ERROR" to CardPackCopy.UNSUPPORTED_IMAGE_CARD_ERROR,
            "INVALID_ZIP_PACK_ERROR" to CardPackCopy.INVALID_ZIP_PACK_ERROR,
            "EXTRA_RULES_TOGGLE_LABEL" to CardPackCopy.EXTRA_RULES_TOGGLE_LABEL,
            "EXTRA_RULES_TOGGLE_HINT" to CardPackCopy.EXTRA_RULES_TOGGLE_HINT,
            "CREATOR_NOTES_LABEL" to CardPackCopy.CREATOR_NOTES_LABEL,
            "WORLDBOOK_OVERFLOW_NOTICE" to CardPackCopy.WORLDBOOK_OVERFLOW_NOTICE,
            "WORLDBOOK_STANDALONE_IMPORTED" to CardPackCopy.WORLDBOOK_STANDALONE_IMPORTED,
            "WORLDBOOK_EMPTY_ERROR" to CardPackCopy.WORLDBOOK_EMPTY_ERROR,
            "EXPORT_PRIVACY_NOTE" to CardPackCopy.EXPORT_PRIVACY_NOTE,
            "EXPORT_FAILED" to CardPackCopy.EXPORT_FAILED,
            "EXPORT_PNG_UNAVAILABLE" to CardPackCopy.EXPORT_PNG_UNAVAILABLE,
            "EXPORT_WORLDBOOK_UNAVAILABLE" to CardPackCopy.EXPORT_WORLDBOOK_UNAVAILABLE,
        )

        allCopy.forEach { (key, text) ->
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
}
