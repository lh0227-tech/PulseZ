package cc.pulsez.app.ui.importer

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import cc.pulsez.app.AppContainer
import cc.pulsez.app.core.ConsolidateResult
import cc.pulsez.app.data.db.MessageEntity
import cc.pulsez.app.data.repo.ImportBatchGroupResult
import cc.pulsez.app.data.repo.ImportBatchResult
import cc.pulsez.app.data.repo.ImportRepository
import cc.pulsez.app.data.repo.ImportSummary
import cc.pulsez.app.data.settings.ImportPrefs
import cc.pulsez.app.data.settings.SettingsStore
import cc.pulsez.app.importer.deepseek.DeepSeekSessionPreview
import cc.pulsez.app.importer.deepseek.ImportErrorCodes
import cc.pulsez.app.importer.deepseek.ZipErrorCodes
import cc.pulsez.app.net.HttpFactory
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 导入页纯函数单测（WP5b）。只覆盖**不碰 Android/Compose**的映射与格式化：
 * 错误码 → 人话（文案纪律）、费用显示（§7 粗估）、时间范围提示（§3）、
 * 撤销条件与结果页提示（review-v0.4-final B2/B3）。
 *
 * v0.8.1 追加：手动草稿保护判定 `hasManualImportDraftWork`、手工建组/绑定已有角色后 `autoCluster`
 * 覆盖行为、以及 AI 仅返回部分有效会话时的未归类数提示（MockWebServer + Robolectric 离线验证）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DeepSeekImportViewModelTest {

    private companion object {
        const val APP_DB_NAME = "pulsez.db"
    }

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private lateinit var container: AppContainer
    private val secrets = mutableMapOf<String, String>()
    private val viewModelStores = mutableListOf<ViewModelStore>()
    private val chatResponses = ConcurrentLinkedQueue<MockResponse>()

    @Before
    fun setUp() {
        runBlocking {
            context = ApplicationProvider.getApplicationContext()
            context.deleteDatabase(APP_DB_NAME)
            SettingsStore(context).update { it.clear() }
            ImportPrefs(context).clearAll()
            secrets.clear()
            chatResponses.clear()
            server = MockWebServer()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    return chatResponses.poll()
                        ?: MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"choices":[{"message":{"content":"{\"roles\":[],\"noiseSessionIds\":[]}"}}]}""")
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
        }
    }

    @After
    fun tearDown() {
        viewModelStores.forEach { runCatching { it.clear() } }
        viewModelStores.clear()
        runCatching { shadowOf(Looper.getMainLooper()).idle() }
        runCatching { container.database.close() }
        runCatching { server.shutdown() }
        secrets.clear()
        context.deleteDatabase(APP_DB_NAME)
    }

    private fun summary(
        createdNewCharacter: Boolean = true,
        messagesInserted: Int = 4,
        batchId: String? = null,
    ): ImportSummary = ImportSummary(
        characterId = "char-1",
        threadId = "thread-1",
        sessionsImported = if (messagesInserted > 0) 1 else 0,
        sessionsSkippedExisting = if (messagesInserted > 0) 0 else 1,
        sessionsFailed = 0,
        messagesInserted = messagesInserted,
        messagesExisting = if (messagesInserted > 0) 0 else 4,
        segments = emptyList(),
        issues = emptyList(),
        lastImportedAt = null,
        createdNewCharacter = createdNewCharacter,
        batchId = batchId,
    )

    @Test
    fun `can undo only for newly created character with inserted messages`() {
        assertTrue("新建 TA + 有新消息：提供撤销", canUndoImport(summary()))
        assertFalse(
            "续导（复用旧 TA）：即使补进了新消息也不提供整批撤销",
            canUndoImport(summary(createdNewCharacter = false, messagesInserted = 4)),
        )
        assertFalse(
            "本次 0 新增：撤销「这次」没意义，还会带走旧历史",
            canUndoImport(summary(createdNewCharacter = false, messagesInserted = 0)),
        )
        assertFalse(
            "新建但 0 新增（极端空会话）：不给撤销",
            canUndoImport(summary(createdNewCharacter = true, messagesInserted = 0)),
        )
    }

    @Test
    fun `undo keeps undo button and promises both branches with plain words`() {
        assertNull("能撤销时不显示说明", undoUnavailableHint(summary()))
        assertEquals(
            "这次是接着上次导入的，不提供整批撤销。",
            undoUnavailableHint(summary(createdNewCharacter = false, messagesInserted = 2)),
        )
        assertEquals(
            "这次没有新增内容。",
            undoUnavailableHint(summary(createdNewCharacter = true, messagesInserted = 0)),
        )
        // 文案纪律：不出现内部技术词，角色代词只用 TA。
        listOf(
            undoUnavailableHint(summary(createdNewCharacter = false, messagesInserted = 2))!!,
            undoUnavailableHint(summary(createdNewCharacter = true, messagesInserted = 0))!!,
        ).forEach { text ->
            listOf("token", "上下文", "窗口", "向量", "模型", "她", "他").forEach { word ->
                assertFalse("文案不该出现「$word」：$text", text.contains(word))
            }
        }
    }

    @Test
    fun `undo confirmation describes exact new and existing TA safety`() {
        val newTaText = undoConfirmationText(summary(createdNewCharacter = true, batchId = "batch-1"))
        assertTrue(newTaText.contains("本批新加的聊天"))
        assertTrue(newTaText.contains("已有聊天会保留"))
        assertTrue(newTaText.contains("后来有聊天也会保留"))
        assertTrue(newTaText.contains("记忆有变化时，撤销会拒绝"))

        val existingTaText = undoConfirmationText(summary(createdNewCharacter = false, batchId = "batch-2"))
        assertTrue(existingTaText.contains("这个已有 TA、已有聊天和之后新增的聊天都会保留"))
        assertTrue(existingTaText.contains("记忆有变化时，撤销会拒绝"))

        assertEquals(
            "这个 TA 会从首页隐藏，但已经写入的聊天会保留。",
            undoConfirmationText(summary(createdNewCharacter = true)),
        )
    }

    @Test
    fun `failed grouped import shows the TA name and human retry reason`() {
        val notices = failedImportGroupNotices(
            batch = ImportBatchResult(
                batchId = "batch-failed",
                groups = listOf(
                    ImportBatchGroupResult(
                        groupId = "failed-group",
                        characterId = null,
                        threadId = null,
                        sourceSessionsImported = 0,
                        sourceSessionsSkipped = 0,
                        messagesInserted = 0,
                        errorCode = "IMPORT_TARGET_MISSING",
                    ),
                ),
                skippedUnassigned = 0,
                postProcessStatus = "DONE",
            ),
            groups = listOf(ImportGroupOption(id = "failed-group", name = "TA-合成")),
        )

        assertEquals(1, notices.size)
        assertEquals("TA-合成", notices.single().groupName)
        assertEquals("原来选的 TA 已经不存在。重新导出压缩包后重新分组，再导入。", notices.single().reason)
        assertFalse(notices.single().reason.contains("IMPORT_TARGET_MISSING"))
        assertTrue(FAILED_GROUP_RETRY_HINT.contains("重新选择同一个压缩包"))
        assertTrue(FAILED_GROUP_RETRY_HINT.contains("失败的分组会重试"))
    }

    @Test
    fun `done hint distinguishes nothing to consolidate from not consolidated`() {
        assertEquals(
            "0 片：明确说没有可整理的旧事，不再引导去面板空转",
            "没有可整理的旧事。",
            consolidationDoneHint(
                consolidation = ConsolidateResult(0, 0, 0, 0.0, cancelled = false),
                messagesInserted = 4,
            ),
        )
        assertEquals(
            "没勾整理/放弃整理：引导去记忆面板",
            NOT_CONSOLIDATED_TEXT,
            consolidationDoneHint(consolidation = null, messagesInserted = 4),
        )
        assertNull(
            "真跑过整理：不需要额外提示",
            consolidationDoneHint(
                consolidation = ConsolidateResult(3, 3, 0, 0.3, cancelled = false),
                messagesInserted = 4,
            ),
        )
        assertNull(
            "没写入任何往事：也不提示整理",
            consolidationDoneHint(consolidation = null, messagesInserted = 0),
        )
        assertEquals("没有可整理的旧事。", NOTHING_TO_CONSOLIDATE_TEXT)
    }

    @Test
    fun importErrorTextCoversPlanCodesInPlainChinese() {
        assertEquals("这不是一个压缩包。", importErrorText(ZipErrorCodes.NOT_ZIP))
        assertEquals(
            "这个文件读不出来，可能坏了或者不是 DeepSeek 导出的。重新导出一次试试？",
            importErrorText(ZipErrorCodes.BAD_ZIP),
        )
        assertEquals(
            "这个压缩包不是 DeepSeek 新版的导出文件。请在 DeepSeek 里重新导出一次。",
            importErrorText("VERSION_UNSUPPORTED"),
        )
        assertEquals("压缩包里没有找到对话。", importErrorText(ImportErrorCodes.NO_SESSIONS))
        assertEquals("手机空间不够了。清一点再来？", importErrorText(ZipErrorCodes.LOW_STORAGE))
        assertEquals("已停止。已经导入的都保留着。", importErrorText(ImportErrorCodes.CANCELLED))
        assertEquals(
            "这段对话内容太大（超过 32 MB），暂时没法一次读进来，请跳过这段或分批导出后再试。",
            importErrorText(ZipErrorCodes.ENTRY_TOO_LARGE),
        )
        assertFalse(importErrorText(ZipErrorCodes.ENTRY_TOO_LARGE).contains("图片"))
        assertEquals(
            "这个压缩包太大或包含的对话太多，请分批导出后再试。",
            importErrorText(ZipErrorCodes.TOO_LARGE),
        )
        assertEquals(
            "这个压缩包太大或包含的对话太多，请分批导出后再试。",
            importErrorText(ZipErrorCodes.TOO_MANY_ENTRIES),
        )
        assertEquals("这次没成。再试一次？", importErrorText("SOMETHING_UNKNOWN"))
        assertEquals(importErrorText(ZipErrorCodes.NOT_ZIP), ImportErrorText.of(ZipErrorCodes.NOT_ZIP))
        assertEquals(importErrorText(ZipErrorCodes.NOT_FOUND), ImportErrorText.of(ZipErrorCodes.NOT_FOUND))
    }

    @Test
    fun importErrorTextNeverLeaksTechnicalWords() {
        // amber：文案纪律：错误文案不出现 token/上下文/窗口/向量/模型。
        val banned = listOf("token", "上下文", "窗口", "向量", "模型")
        val codes = listOf(
            ZipErrorCodes.NOT_ZIP,
            ZipErrorCodes.BAD_ZIP,
            ZipErrorCodes.ENCRYPTED_OR_DAMAGED,
            ZipErrorCodes.TOO_LARGE,
            ZipErrorCodes.TOO_MANY_ENTRIES,
            ZipErrorCodes.ENTRY_TOO_LARGE,
            ZipErrorCodes.BAD_ENCODING,
            ZipErrorCodes.CRC_MISMATCH,
            ZipErrorCodes.LOW_STORAGE,
            ImportErrorCodes.NO_SESSIONS,
            ImportErrorCodes.CANCELLED,
            "VERSION_UNSUPPORTED",
        )
        codes.forEach { code ->
            val text = importErrorText(code)
            banned.forEach { word ->
                assertTrue("「$code」的人话不该出现「$word」：$text", !text.contains(word))
            }
        }
    }

    @Test
    fun formatYuanFollowsCopyRules() {
        assertEquals("¥0.10", formatYuan(0.096))
        assertEquals("¥1.00", formatYuan(1.0))
        // ≥100 元不带小数
        assertEquals("¥128", formatYuan(128.4))
        assertEquals("按实际用量算", estimatePhrase(null))
        assertEquals("大概 ¥0.10", estimatePhrase(0.096))
    }

    @Test
    fun formatImportTimeRangeIsHumanAndStable() {
        val zone = ZoneId.of("UTC")
        assertEquals("时间未知", formatImportTimeRange(null, zone))

        fun at(iso: String): Long = Instant.parse(iso).toEpochMilli()
        assertEquals(
            "时间大概 2025年3月–2026年11月",
            formatImportTimeRange(at("2025-03-02T00:00:00Z")..at("2026-11-19T00:00:00Z"), zone),
        )
        assertEquals(
            "时间大概 2025年3月",
            formatImportTimeRange(at("2025-03-02T00:00:00Z")..at("2025-03-28T00:00:00Z"), zone),
        )
        assertEquals("开始时间未知", formatImportSourceStartTime(null, zone))
        assertEquals("2025年3月2日 10:04", formatImportSourceStartTime(at("2025-03-02T10:04:00Z"), zone))
    }

    // ------------------------------------------------------------------ WP10 建向量（v0.4.1）

    @Test
    fun `embed option copy says what cost who charges and what happens if off`() {
        assertEquals("顺便让 TA 以后能按意思找到这些旧事", ImportSemanticCopy.OPTION)
        val hint = ImportSemanticCopy.HINT
        assertTrue("要说明用哪个服务", hint.contains("找旧事"))
        assertTrue("要说明费用由谁收", hint.contains("费用由你的服务商收取"))
        assertTrue("要说明不勾会怎样", hint.contains("不勾也能导入"))
        assertTrue("要说明不勾的后果（只能按原话找）", hint.contains("只能按原话找"))
        // 文案纪律：不暴露机制词、不用「她/他」。
        listOf(ImportSemanticCopy.OPTION, ImportSemanticCopy.HINT, ImportSemanticCopy.PHASE).forEach { text ->
            listOf("token", "上下文", "窗口", "向量", "embedding", "语义索引", "模型", "索引", "她", "他")
                .forEach { word -> assertFalse("导入页文案不该出现「$word」：$text", text.contains(word)) }
        }
    }

    @Test
    fun `import phase text separates semantic indexing from memory consolidation`() {
        assertEquals("导入中", importPhaseText(ImportTaskState.Running.Phase.IMPORT, semanticIndexing = true))
        assertEquals(
            "建向量阶段要有自己的文案（与「正在整理」「正在整理成记忆」区分）",
            ImportSemanticCopy.PHASE,
            importPhaseText(ImportTaskState.Running.Phase.INDEX, semanticIndexing = true),
        )
        assertEquals("正在整理", importPhaseText(ImportTaskState.Running.Phase.INDEX, semanticIndexing = false))
        assertEquals(
            "正在整理成记忆",
            importPhaseText(ImportTaskState.Running.Phase.CONSOLIDATE, semanticIndexing = true),
        )
    }

    @Test
    fun `embed choice defaults on but only shows when service ready`() {
        val state = DeepSeekImportUiState()
        assertTrue("「顺便按意思找旧事」默认开", state.embedOnImport)
        assertFalse("没配置「找旧事」前不显示该行", state.embedReady)
        assertFalse(state.semanticIndexing)
    }

    @Test
    fun `mergeValidSessionsIntoNewScriptRole filters noise damaged imported and computes script routing`() {
        fun preview(
            id: String,
            totalChars: Int = 0,
            avgAssistantChars: Int = 0,
            assistantTurns: Int = 4,
            damageCode: String? = null,
            looksLikeToolNoise: Boolean = false,
        ) = DeepSeekSessionPreview(
            entryName = "chat_sessions/$id.json",
            sourceSessionId = id,
            title = id,
            sourceStartedAt = 1_700_000_000_000L,
            messageCount = if (damageCode == null) assistantTurns * 2 else 0,
            damageCode = damageCode,
            looksLikeToolNoise = looksLikeToolNoise,
            totalChars = totalChars,
            turnCount = assistantTurns * 2,
            assistantTurnCount = assistantTurns,
            avgAssistantChars = avgAssistantChars,
        )

        val previews = listOf(
            preview("story-1", totalChars = 120_000, avgAssistantChars = 900, assistantTurns = 10),
            preview("story-2", totalChars = 80_000, avgAssistantChars = 600, assistantTurns = 10),
            preview("tool-noise", totalChars = 3_000, avgAssistantChars = 150, looksLikeToolNoise = true),
            preview("damaged", damageCode = "MALFORMED_JSON"),
            preview("already-imported", totalChars = 50_000, avgAssistantChars = 500),
        )
        val initial = DeepSeekImportUiState(
            assignments = previews.associate { it.sourceSessionId to null },
            alreadyImportedSourceIds = setOf("already-imported"),
        )
        assertTrue(shouldShowQuickOrganizeCard(initial, previews))

        val merged = mergeValidSessionsIntoNewScriptRole(
            form = initial,
            previews = previews,
            groupId = "new-script-1",
        )
        assertFalse(shouldShowQuickOrganizeCard(merged, previews))
        assertEquals(1, merged.importGroups.size)

        val group = merged.importGroups.single()
        assertEquals("new-script-1", group.id)
        assertEquals(DEFAULT_SCRIPT_ROLE_NAME, group.name)
        assertEquals(ImportRepository.IMPORT_MODE_SCRIPT, group.importMode)
        assertTrue(group.importModeManuallySet)
        assertEquals(ImportGroupRoutingTier.RECOMMEND_SCRIPT, group.routingTier)
        assertEquals(200_000L, group.totalChars)
        assertEquals(2, group.windowCount)
        assertEquals(750, group.avgAssistantChars)

        assertEquals("new-script-1", merged.assignments["story-1"])
        assertEquals("new-script-1", merged.assignments["story-2"])
        assertNull(merged.assignments["tool-noise"])
        assertNull(merged.assignments["damaged"])
        assertNull(merged.assignments["already-imported"])
        assertNull(merged.autoClusterError)
        assertTrue(merged.autoClusterSummary.orEmpty().contains("新故事角色"))
    }

    @Test
    fun `mergeValidSessionsIntoNewScriptRole avoids empty group when all sessions are filtered`() {
        val previews = listOf(
            DeepSeekSessionPreview(
                entryName = "chat_sessions/noise.json",
                sourceSessionId = "noise",
                title = "查资料",
                sourceStartedAt = 1_700_000_000_000L,
                messageCount = 2,
                looksLikeToolNoise = true,
                totalChars = 200,
            ),
            DeepSeekSessionPreview(
                entryName = "chat_sessions/bad.json",
                sourceSessionId = "bad",
                title = null,
                sourceStartedAt = null,
                messageCount = 0,
                damageCode = "BAD_ZIP",
            ),
        )
        val initial = DeepSeekImportUiState(
            assignments = previews.associate { it.sourceSessionId to null },
        )

        val result = mergeValidSessionsIntoNewScriptRole(
            form = initial,
            previews = previews,
            groupId = "unused",
        )
        assertTrue(result.importGroups.isEmpty())
        assertTrue(result.assignments.values.all { it == null })
        assertEquals(ImportQuickOrganizeCopy.ALL_SKIPPED_HINT, result.autoClusterSummary)
    }

    @Test
    fun `quick organize card visibility and copy follow project rules`() {
        val validPreview = DeepSeekSessionPreview(
            entryName = "chat_sessions/s1.json",
            sourceSessionId = "s1",
            title = "第一章",
            sourceStartedAt = 1_700_000_000_000L,
            messageCount = 4,
            totalChars = 5_000,
        )
        val damagedOnly = DeepSeekSessionPreview(
            entryName = "chat_sessions/bad.json",
            sourceSessionId = "bad",
            title = null,
            sourceStartedAt = null,
            messageCount = 0,
            damageCode = "BAD_ZIP",
        )
        assertFalse(shouldShowQuickOrganizeCard(DeepSeekImportUiState(), listOf(damagedOnly)))
        assertFalse(
            shouldShowQuickOrganizeCard(
                DeepSeekImportUiState(importGroups = listOf(ImportGroupOption(id = "e1", name = "老角色", existingCharacterId = "char-1"))),
                listOf(validPreview),
            ),
        )
        assertFalse(
            shouldShowQuickOrganizeCard(
                DeepSeekImportUiState(assignments = mapOf("s1" to "g1")),
                listOf(validPreview),
            ),
        )

        val texts = listOf(
            ImportQuickOrganizeCopy.TITLE,
            ImportQuickOrganizeCopy.DESCRIPTION,
            ImportQuickOrganizeCopy.AI_BUTTON,
            ImportQuickOrganizeCopy.MERGE_BUTTON_WITH_AI,
            ImportQuickOrganizeCopy.MERGE_BUTTON_NO_AI,
            ImportQuickOrganizeCopy.NO_AI_HINT,
            ImportQuickOrganizeCopy.ALL_SKIPPED_HINT,
        )
        val banned = listOf(
            "token", "上下文", "窗口", "向量", "embedding", "Embedding", "缓存",
            "关键词", "记忆检索", "记忆系统", "Baton", "baton", "片", "我们",
            "亲", "小可爱", "您好", "她", "他",
        )
        texts.forEach { text ->
            banned.forEach { word ->
                assertFalse("快速整理文案不应包含「$word」：$text", text.contains(word))
            }
            assertFalse(
                "文案不应包含单字省略号：$text",
                text.replace("……", "").contains("…"),
            )
        }
    }

    @Test
    fun `hasManualImportDraftWork distinguishes empty draft manual new group and existing assignment`() {
        val emptyState = DeepSeekImportUiState(
            importGroups = listOf(
                ImportGroupOption(id = "existing-c1", name = "已有 TA", existingCharacterId = "c1"),
            ),
            assignments = mapOf("s-1" to null, "s-2" to null),
        )
        assertFalse(hasManualImportDraftWork(emptyState))

        val manualNewGroupState = emptyState.copy(
            importGroups = emptyState.importGroups + ImportGroupOption(id = "new-1", name = "新 TA"),
        )
        assertTrue(hasManualImportDraftWork(manualNewGroupState))

        val existingAssignedState = emptyState.copy(
            assignments = mapOf("s-1" to "existing-c1", "s-2" to null),
        )
        assertTrue(hasManualImportDraftWork(existingAssignedState))
    }

    @Test
    fun `autoCluster replaces manual new group preserves existing groups and updates assignments`() = runBlocking {
        val (existingChar, _) = container.characters.createWithThread(name = "阿淮", persona = "温柔")
        val existingGroupId = "existing-${existingChar.id}"
        val zipFile = writeDeepSeekZip(
            fileName = "auto-cluster-overwrite.zip",
            sessionIds = listOf("s-1", "s-2"),
        )
        val vm = createImportVm()
        vm.onZipPicked(zipFile, "auto-cluster-overwrite.zip")
        waitUntilReady(vm)

        // 1) 手工新建分组并分配后触发 autoCluster：手工新建组应被 AI 分组替换，已有角色组保留
        vm.addNewImportGroup()
        val manualGroup = vm.state.value.importGroups.first { it.existingCharacterId == null }
        vm.assignWindow("s-1", manualGroup.id)
        assertTrue(hasManualImportDraftWork(vm.state.value))

        chatResponses.add(
            clusterJsonResponse(
                """{"roles":[{"name":"林晚","persona":"清冷剑客","userName":"阿青","styleSamples":["夜凉了。"],"sessionIds":["s-1","s-2"]}],"noiseSessionIds":[]}""",
            ),
        )
        vm.autoCluster()
        waitUntilClusterDone(vm)

        val afterManualNew = vm.state.value
        assertNull(afterManualNew.autoClusterError)
        assertTrue(afterManualNew.importGroups.any { it.id == existingGroupId && it.existingCharacterId == existingChar.id })
        assertFalse("旧手工新建分组应被覆盖", afterManualNew.importGroups.any { it.id == manualGroup.id })
        val aiGroup = afterManualNew.importGroups.single { it.existingCharacterId == null }
        assertEquals("林晚", aiGroup.name)
        assertEquals(aiGroup.id, afterManualNew.assignments["s-1"])
        assertEquals(aiGroup.id, afterManualNew.assignments["s-2"])

        // 2) 绑定已有角色并手工分配后再触发 autoCluster：保留已有角色选项，并按新 AI 结果更新分配
        vm.assignWindow("s-1", existingGroupId)
        assertEquals(existingGroupId, vm.state.value.assignments["s-1"])
        assertTrue(hasManualImportDraftWork(vm.state.value))

        chatResponses.add(
            clusterJsonResponse(
                """{"roles":[{"name":"沈策","persona":"沉稳侦探","styleSamples":[],"sessionIds":["s-1"]}],"noiseSessionIds":["s-2"]}""",
            ),
        )
        vm.autoCluster()
        waitUntilClusterDone(vm)

        val afterExistingAssigned = vm.state.value
        assertNull(afterExistingAssigned.autoClusterError)
        assertTrue(afterExistingAssigned.importGroups.any { it.id == existingGroupId })
        val newAiGroup = afterExistingAssigned.importGroups.single { it.existingCharacterId == null }
        assertEquals("沈策", newAiGroup.name)
        assertEquals(newAiGroup.id, afterExistingAssigned.assignments["s-1"])
        assertNull(afterExistingAssigned.assignments["s-2"])
    }

    @Test
    fun `autoClusterSummary reports unmatched valid session count when AI returns partial subset`() = runBlocking {
        val zipFile = writeDeepSeekZip(
            fileName = "auto-cluster-partial.zip",
            sessionIds = listOf("s-1", "s-2", "s-3"),
        )
        val vm = createImportVm()
        vm.onZipPicked(zipFile, "auto-cluster-partial.zip")
        waitUntilReady(vm)

        // s-1 分给角色，s-2 标记为杂项，s-3 被 AI 遗漏未返回
        chatResponses.add(
            clusterJsonResponse(
                """{"roles":[{"name":"顾清","persona":"温和书生","styleSamples":[],"sessionIds":["s-1"]}],"noiseSessionIds":["s-2"]}""",
            ),
        )
        vm.autoCluster()
        waitUntilClusterDone(vm)

        val state = vm.state.value
        assertNull(state.autoClusterError)
        assertNull(state.assignments["s-3"])
        val summary = state.autoClusterSummary.orEmpty()
        assertTrue("漏归类 1 段应在摘要里明确提示：$summary", summary.contains("另有 1 段未归类，可手动分配"))
    }

    @Test
    fun `autoClusterSummary excludes damaged and already imported sessions from unmatched count`() = runBlocking {
        val (existingChar, existingThread) = container.characters.createWithThread(name = "阿淮", persona = "温柔")
        val openSegment = container.database.segmentDao().latest(existingThread.id)!!
        listOf(1L to "USER", 2L to "ASSISTANT").forEach { (msgId, role) ->
            container.database.messageDao().upsert(
                MessageEntity(
                    id = ImportRepository.messageIdFor(existingChar.id, "s-imported", msgId),
                    threadId = existingThread.id,
                    segmentId = openSegment.id,
                    role = role,
                    content = "已导入消息 $msgId",
                    tokens = 4,
                    emotion = null,
                    status = "OK",
                    draft = null,
                    usageIn = null,
                    usageOut = null,
                    previousContent = null,
                    createdAt = 1_700_000_000_000L + msgId,
                ),
            )
        }

        val zipFile = writeDeepSeekZip(
            fileName = "auto-cluster-exclude-damaged-imported.zip",
            sessionIds = listOf("s-1", "s-2", "s-3", "s-imported"),
            extraEntries = listOf("chat_sessions/s-damaged.json" to "{not-valid-json"),
            extraIndexIds = listOf("s-damaged"),
        )
        val vm = createImportVm()
        vm.onZipPicked(zipFile, "auto-cluster-exclude-damaged-imported.zip")
        waitUntilReady(vm)

        assertTrue(vm.state.value.alreadyImportedSourceIds.contains("s-imported"))
        val ready = vm.taskState.value as ImportTaskState.Ready
        assertTrue(ready.inspect.sourceWindows.any { it.sourceSessionId == "s-damaged" && it.damageCode != null })

        // s-1 归入角色，s-2 标记杂项；AI 还把 s-imported 与不存在的 id 放进 noiseSessionIds；
        // s-3 仍未归类，s-imported 与 s-damaged 不得混入未归类计数，也不得被 noiseSessionIds 多扣减。
        chatResponses.add(
            clusterJsonResponse(
                """{"roles":[{"name":"顾清","persona":"温和书生","styleSamples":[],"sessionIds":["s-1"]}],"noiseSessionIds":["s-2","s-imported","non-existent"]}""",
            ),
        )
        vm.autoCluster()
        waitUntilClusterDone(vm)

        val partialState = vm.state.value
        assertNull(partialState.autoClusterError)
        val partialSummary = partialState.autoClusterSummary.orEmpty()
        assertTrue("杂项计数应仅统计有效未导入会话：$partialSummary", partialSummary.contains("暂跳过 1 段杂项"))
        assertTrue("仅应计入有效未导入的 s-3（1 段）：$partialSummary", partialSummary.contains("另有 1 段未归类，可手动分配"))

        // 若全部有效未导入会话都已覆盖（s-1/s-3 归类，s-2 杂项），即使存在 s-imported 与 s-damaged 未返回，也不提示未归类
        chatResponses.add(
            clusterJsonResponse(
                """{"roles":[{"name":"顾清","persona":"温和书生","styleSamples":[],"sessionIds":["s-1","s-3"]}],"noiseSessionIds":["s-2","s-imported"]}""",
            ),
        )
        vm.autoCluster()
        waitUntilClusterDone(vm)

        val coveredState = vm.state.value
        assertNull(coveredState.autoClusterError)
        val coveredSummary = coveredState.autoClusterSummary.orEmpty()
        assertTrue("杂项计数应仅统计有效未导入会话：$coveredSummary", coveredSummary.contains("暂跳过 1 段杂项"))
        assertFalse("已导入/损坏会话不应触发未归类提示：$coveredSummary", coveredSummary.contains("未归类"))
    }

    private fun createImportVm(): DeepSeekImportViewModel {
        val store = ViewModelStore()
        viewModelStores.add(store)
        return DeepSeekImportViewModel(container).also {
            store.put("deepseek-import-test-${viewModelStores.size}", it)
        }
    }

    private fun waitUntilReady(vm: DeepSeekImportViewModel) {
        val deadline = System.currentTimeMillis() + 8_000L
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (vm.taskState.value is ImportTaskState.Ready && vm.state.value.sourceDedupeCheckComplete) {
                return
            }
            Thread.sleep(20L)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(
            "等待 DeepSeekImportViewModel 进入 Ready 超时：task=${vm.taskState.value}, form=${vm.state.value}",
            vm.taskState.value is ImportTaskState.Ready && vm.state.value.sourceDedupeCheckComplete,
        )
    }

    private fun waitUntilClusterDone(vm: DeepSeekImportViewModel) {
        val deadline = System.currentTimeMillis() + 8_000L
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            val s = vm.state.value
            if (!s.autoClustering && (s.autoClusterSummary != null || s.autoClusterError != null)) {
                return
            }
            Thread.sleep(20L)
        }
        shadowOf(Looper.getMainLooper()).idle()
        val s = vm.state.value
        assertTrue("等待 autoCluster 完成超时：$s", !s.autoClustering && s.autoClusterSummary != null)
    }

    private fun clusterJsonResponse(contentJson: String): MockResponse {
        val escaped = contentJson.replace("\\", "\\\\").replace("\"", "\\\"")
        return MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody("""{"choices":[{"message":{"content":"$escaped"}}]}""")
    }

    private fun writeDeepSeekZip(
        fileName: String,
        sessionIds: List<String>,
        extraEntries: List<Pair<String, String>> = emptyList(),
        extraIndexIds: List<String> = emptyList(),
    ): File {
        val indexArray = (sessionIds + extraIndexIds).joinToString(",") { id ->
            """{"id":"$id","inserted_at":"2025-03-01T00:00:00.000Z","updated_at":"2025-03-01T00:10:00.000Z"}"""
        }
        val entries = buildList {
            add("manifest.json" to """{"export_format_version":3}""")
            add("chat_session_index.json" to "[$indexArray]")
            sessionIds.forEach { id ->
                add(
                    "chat_sessions/$id.json" to """
                        {
                          "id": "$id",
                          "title": "会话 $id",
                          "pinned": false,
                          "current_message_id": 2,
                          "inserted_at": "2025-03-01T00:00:00.000Z",
                          "updated_at": "2025-03-01T00:10:00.000Z",
                          "messages": [
                            {
                              "id": 1, "parent_id": null, "role": "USER", "status": "FINISHED",
                              "inserted_at": "2025-03-01T00:00:00.000Z",
                              "fragments": [{"type": "REQUEST", "content": "你好，$id"}]
                            },
                            {
                              "id": 2, "parent_id": 1, "role": "ASSISTANT", "status": "FINISHED",
                              "inserted_at": "2025-03-01T00:10:00.000Z",
                              "fragments": [{"type": "RESPONSE", "content": "我在，$id"}]
                            }
                          ]
                        }
                    """.trimIndent(),
                )
            }
            addAll(extraEntries)
        }
        val file = File(tempFolder.root, fileName)
        ZipOutputStream(file.outputStream()).use { out ->
            for ((name, content) in entries) {
                out.putNextEntry(ZipEntry(name))
                out.write(content.toByteArray(Charsets.UTF_8))
                out.closeEntry()
            }
        }
        return file
    }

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
