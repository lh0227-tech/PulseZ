package cc.pulsez.app.ui.importer

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.pulsez.app.AppContainer
import cc.pulsez.app.data.attachments.AttachmentStore
import cc.pulsez.app.importer.Source
import cc.pulsez.cardpack.OpenCard
import cc.pulsez.cardpack.OpenLorebook
import cc.pulsez.cardpack.OpenLorebookEntry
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
class ImportCardResetTest {

    private companion object {
        const val APP_DB_NAME = "pulsez.db"
    }

    private lateinit var context: Context
    private lateinit var container: AppContainer
    private lateinit var storeRoot: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(APP_DB_NAME)
        storeRoot = kotlin.io.path.createTempDirectory("pulsez-import-card-store").toFile()
        AttachmentStore.install(AttachmentStore(storeRoot))
        container = AppContainer(context)
    }

    @After
    fun tearDown() {
        runCatching { shadowOf(Looper.getMainLooper()).idle() }
        runCatching { container.database.close() }
        AttachmentStore.resetForTest()
        storeRoot.deleteRecursively()
        context.deleteDatabase(APP_DB_NAME)
    }

    @Test
    fun `importing character card creating role and calling consumeCreated resets state back to EDIT`() = runBlocking {
        val vm = ImportViewModel(container)
        val cardJson = OpenCard(
            name = "陆沉舟",
            description = "旧钟表匠，性格冷静。",
            firstMes = "雨太大了，先进来避避吧。",
            characterBook = OpenLorebook(
                name = "钟表铺资料",
                entries = listOf(
                    OpenLorebookEntry(
                        comment = "老怀表",
                        keys = listOf("怀表"),
                        content = "表盖内侧刻着日期。",
                        constant = false,
                        insertionOrder = 1,
                    ),
                ),
            ),
        ).toTavernV2Json()

        vm.inspectAndParse(cardJson, Source.FILE)
        waitUntil(vm) { !it.busy && it.parsed != null }

        assertEquals(ImportStep.PARSE_PREVIEW, importStep(vm.state.value))
        assertTrue(vm.state.value.raw.isNotEmpty())
        assertNotNull(vm.state.value.parsed)
        assertEquals("陆沉舟", vm.state.value.name)
        assertTrue(vm.state.value.persona.contains("旧钟表匠"))
        assertNotNull(vm.state.value.cardExtra)
        assertTrue(vm.state.value.warnings.isNotEmpty())

        vm.create()
        waitUntil(vm) { !it.busy && it.createdId != null }

        val createdId = requireNotNull(vm.state.value.createdId)
        assertNotNull(container.characters.get(createdId))

        vm.consumeCreated()

        val after = vm.state.value
        assertEquals(ImportStep.EDIT, importStep(after))
        assertEquals("", after.raw)
        assertNull(after.parsed)
        assertEquals("", after.name)
        assertEquals("", after.persona)
        assertNull(after.cardExtra)
        assertTrue(after.warnings.isEmpty())
        assertNull(after.createdId)
        assertNull(after.error)
        assertFalse(after.busy)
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
        assertTrue("Timed out waiting for ImportViewModel state", predicate(viewModel.state.value))
    }
}
