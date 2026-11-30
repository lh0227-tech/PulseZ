package cc.pulsez.app.ui.importer

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.pulsez.app.AppContainer
import java.io.File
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ImportScriptDraftFlowTest {

    private companion object {
        const val APP_DB_NAME = "pulsez.db"
    }

    private lateinit var context: Context
    private lateinit var container: AppContainer
    private val tempFiles = mutableListOf<File>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(APP_DB_NAME)
        container = AppContainer(context)
    }

    @After
    fun tearDown() {
        runCatching { shadowOf(Looper.getMainLooper()).idle() }
        runCatching { container.database.close() }
        tempFiles.forEach { runCatching { it.delete() } }
        tempFiles.clear()
        context.deleteDatabase(APP_DB_NAME)
    }

    private fun createDraftFile(prefix: String = "draft-", suffix: String = ".txt", text: String = "# 第一章\n正文。"): File {
        val dir = File(context.cacheDir, "script-draft").apply { mkdirs() }
        return File.createTempFile(prefix, suffix, dir).apply {
            writeText(text, Charsets.UTF_8)
            tempFiles.add(this)
        }
    }

    @Test
    fun `defaultScriptRoleName strips known extensions and handles edge names`() {
        assertEquals("雨夜剧本", ImportViewModel.defaultScriptRoleName("雨夜剧本.txt"))
        assertEquals("沈策长篇", ImportViewModel.defaultScriptRoleName("  沈策长篇.DOCX  "))
        assertEquals("江湖旧事", ImportViewModel.defaultScriptRoleName("江湖旧事.md"))
        assertEquals("设定集", ImportViewModel.defaultScriptRoleName("设定集.markdown"))
        assertEquals("无后缀剧本", ImportViewModel.defaultScriptRoleName("无后缀剧本"))
        assertEquals("", ImportViewModel.defaultScriptRoleName(".txt"))
        assertEquals("", ImportViewModel.defaultScriptRoleName("   "))
    }

    @Test
    fun `stageScriptDraft populates draft state and clearScriptDraft deletes temp file`() {
        val vm = ImportViewModel(container)
        val draftFile = createDraftFile()

        vm.stageScriptDraft(
            draftPath = draftFile.absolutePath,
            fileName = "江南雨夜.docx",
            sizeBytes = 2048L,
        )

        val staged = vm.state.value.pendingScriptDraft
        assertNotNull(staged)
        assertEquals(draftFile.absolutePath, staged!!.draftPath)
        assertEquals("江南雨夜.docx", staged.fileName)
        assertEquals(2048L, staged.sizeBytes)
        assertEquals("江南雨夜", staged.defaultRoleName)
        assertEquals("江南雨夜", vm.state.value.scriptDraftRoleName)
        assertTrue(draftFile.exists())

        vm.onScriptDraftRoleNameChange("阿淮")
        assertEquals("阿淮", vm.state.value.scriptDraftRoleName)

        vm.clearScriptDraft()
        assertNull(vm.state.value.pendingScriptDraft)
        assertEquals("", vm.state.value.scriptDraftRoleName)
        assertFalse("取消剧本草稿时必须删除临时文件", draftFile.exists())
    }

    @Test
    fun `createRoleForScriptDraft validates name creates character and hands off draft path`() = runBlocking {
        val vm = ImportViewModel(container)
        val draftFile = createDraftFile()

        vm.stageScriptDraft(
            draftPath = draftFile.absolutePath,
            fileName = "长街夜话.txt",
            sizeBytes = draftFile.length(),
        )

        // Blank name rejected without clearing pending draft or creating character
        vm.createRoleForScriptDraft("   ")
        assertNotNull(vm.state.value.error)
        assertNotNull(vm.state.value.pendingScriptDraft)
        assertTrue(container.characters.list().isEmpty())

        // Valid name creates character + thread and surfaces CreatedScriptDraft
        vm.createRoleForScriptDraft("林微")
        waitUntil(vm) { it.createdScriptDraft != null && !it.busy }

        val created = requireNotNull(vm.state.value.createdScriptDraft)
        assertEquals(draftFile.absolutePath, created.draftPath)
        assertEquals("长街夜话.txt", created.fileName)
        assertNull(vm.state.value.pendingScriptDraft)
        assertEquals("", vm.state.value.scriptDraftRoleName)
        assertTrue("交棒给聊天页前不得删除草稿文件", draftFile.exists())

        val character = container.characters.get(created.characterId)
        assertNotNull(character)
        assertEquals("林微", character!!.name)
        assertEquals("SCRIPT_DRAFT", character.sourceType)
        assertEquals("长街夜话.txt", character.sourceRef)

        vm.consumeScriptDraftCreated()
        assertNull(vm.state.value.createdScriptDraft)
    }

    @Test
    fun `wipe cleans up pending script draft temp file`() {
        val vm = ImportViewModel(container)
        val draftFile = createDraftFile()

        vm.stageScriptDraft(
            draftPath = draftFile.absolutePath,
            fileName = "待清理.txt",
            sizeBytes = draftFile.length(),
        )
        assertTrue(draftFile.exists())

        container.notifyUserDataWiped()
        shadowOf(Looper.getMainLooper()).idle()

        assertNull(vm.state.value.pendingScriptDraft)
        assertFalse("清空数据时必须删除未提交的剧本草稿文件", draftFile.exists())
    }

    private fun waitUntil(
        viewModel: ImportViewModel,
        predicate: (ImportUiState) -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + 8_000L
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate(viewModel.state.value)) return
            Thread.sleep(20L)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("等待 ImportViewModel 状态超时：${viewModel.state.value}", predicate(viewModel.state.value))
    }
}
