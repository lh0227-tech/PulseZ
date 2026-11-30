package cc.pulsez.app.script

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.pulsez.app.AppContainer
import cc.pulsez.app.data.db.ScriptSectionMeta
import cc.pulsez.app.data.settings.SettingsStore
import cc.pulsez.app.net.HttpFactory
import cc.pulsez.app.net.LlmClient
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScriptProtagonistProberTest {

    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private var container: AppContainer? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(APP_DB_NAME)
        runBlocking { SettingsStore(context).update { it.clear() } }
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { container?.database?.close() }
        runCatching { server.shutdown() }
        context.deleteDatabase(APP_DB_NAME)
    }

    @Test
    fun `round 1 and round 2 sample expected intervals skip noise sections exclude round 1 names and cap at 2 rounds`() = runBlocking {
        val app = AppContainer(context)
        container = app
        val (_, thread) = app.characters.createWithThread(name = "阿淮", persona = "沉稳温柔")

        val preface = "人物设定_" + "甲".repeat(2_000)
        val ch1 = "第一章头_" + "A".repeat(2_995) + "第一章中_" + "B".repeat(5_995) + "第一章尾"
        val ch2 = "第二章头_" + "C".repeat(4_000)
        val ch3 = "第三章头_" + "D".repeat(4_000)
        val chLast = "终章前段_" + "E".repeat(5_995) + "终章尾段_" + "F".repeat(2_995)
        val afterword = "作者的话与后记：感谢大家一路陪伴！新书预告下月见。"

        val doc = app.scriptRepository.replaceScript(
            threadId = thread.id,
            title = "长夜行",
            sourceFileName = "night.txt",
            sourceFormat = "TXT",
            sections = listOf(
                ScriptSectionDraft("人物设定", preface, isOutline = true),
                ScriptSectionDraft("第一章 启程", ch1, isOutline = false),
                ScriptSectionDraft("第二章 迷雾", ch2, isOutline = false),
                ScriptSectionDraft("第三章 夜雨", ch3, isOutline = false),
                ScriptSectionDraft("第四章 终局", chLast, isOutline = false),
                ScriptSectionDraft("后记与完本感言", afterword, isOutline = false),
                ScriptSectionDraft("番外 小剧场", "番外正文不应参与首尾探测", isOutline = false),
            ),
        )

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"choices":[{"message":{"content":"{\"candidates\":[{\"name\":\"沈策\",\"hint\":\"男主，沉稳内敛\"},{\"name\":\"陆遥\",\"hint\":\"他的师兄\"}]}"}}]}""",
                ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"choices":[{"message":{"content":"```json\n{\"candidates\":[{\"name\":\"沈策\",\"hint\":\"重复名字应被过滤\"},{\"name\":\"林微\",\"hint\":\"女扮男装的医官\"}]}\n```"}}]}""",
                ),
        )

        val client = LlmClient(
            http = HttpFactory.create(),
            baseUrl = server.url("/v1").toString(),
            apiKey = "FAKE_TEST_SCRIPT_PROBER_KEY",
        )
        val prober = ScriptProtagonistProber.forClient(
            client = client,
            model = "deepseek-chat",
            baseUrl = server.url("/v1").toString(),
        )
        val source = ScriptSampleSource.forRepository(app.scriptRepository, doc.id)

        // Round 1
        val r1 = prober.probe(source = source, round = 1)
        assertEquals(1, r1.round)
        assertEquals(2, r1.candidates.size)
        assertEquals("沈策", r1.candidates[0].name)
        assertEquals("陆遥", r1.candidates[1].name)
        assertEquals("TA的师兄", r1.candidates[1].hint)

        val req1 = server.takeRequest().body.readUtf8()
        assertTrue("第 1 轮应采人物设定前 1500 字", req1.contains("人物设定_"))
        assertTrue("第 1 轮应采第一正文章节开头", req1.contains("第一章头_"))
        assertTrue("第 1 轮应采最后正文章节结尾", req1.contains("F".repeat(100)))
        assertFalse("第 1 轮应跳过后记/完本感言", req1.contains("新书预告"))
        assertFalse("第 1 轮应跳过番外", req1.contains("番外正文"))
        assertFalse("第 1 轮不应把整本中间章节塞进去", req1.contains("第三章头_"))

        // Round 2
        val r2 = prober.probe(
            source = source,
            round = 2,
            excludedNames = r1.candidates.map { it.name },
        )
        assertEquals(2, r2.round)
        assertEquals(listOf("林微"), r2.candidates.map { it.name })

        val req2 = server.takeRequest().body.readUtf8()
        assertTrue("第 2 轮应向内深入正文前段", req2.contains("第一章中_"))
        assertTrue("第 2 轮应向内深入正文后段", req2.contains("终章前段_"))
        assertTrue("第 2 轮请求应告知排除第 1 轮候选", req2.contains("沈策") && req2.contains("陆遥"))
        assertFalse("第 2 轮仍应跳过后记", req2.contains("新书预告"))

        // Round 3 hard cap: must not hit server at all
        val beforeCount = server.requestCount
        val r3 = prober.probe(source = source, round = 3, excludedNames = listOf("沈策", "陆遥", "林微"))
        assertEquals(beforeCount, server.requestCount)
        assertTrue(r3.candidates.isEmpty())

        // Must never write into message table
        assertTrue(app.database.messageDao().allForThread(thread.id).isEmpty())
    }

    @Test
    fun `offline http error malformed json and empty key degrade silently to empty result`() = runBlocking {
        val source = ScriptSampleSource.forInMemorySections(
            listOf(
                ScriptSectionMeta("s1", "script1", 0, "第一章", 500, false) to "沈策站在雨夜屋檐下。",
            ),
        )

        // 1. No API key
        val noKeyClient = LlmClient(
            http = HttpFactory.create(),
            baseUrl = server.url("/v1").toString(),
            apiKey = "",
        )
        val noKeyResult = ScriptProtagonistProber.forClient(
            client = noKeyClient,
            model = "deepseek-chat",
            baseUrl = server.url("/v1").toString(),
        ).probe(source, round = 1)
        assertTrue(noKeyResult.candidates.isEmpty())
        assertEquals(0, server.requestCount)

        // 2. HTTP 500 (initial + 2 retries) / malformed JSON
        repeat(3) {
            server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":{"message":"down"}}"""))
        }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"content":"not-valid-json"}}]}"""),
        )
        val client = LlmClient(
            http = HttpFactory.create(),
            baseUrl = server.url("/v1").toString(),
            apiKey = "synthetic-test-key",
            retryDelayMs = 1L,
        )
        val prober = ScriptProtagonistProber.forClient(
            client = client,
            model = "deepseek-chat",
            baseUrl = server.url("/v1").toString(),
        )
        assertTrue(prober.probe(source, round = 1).candidates.isEmpty())
        assertTrue(prober.probe(source, round = 1).candidates.isEmpty())

        // 3. Offline / unreachable server
        server.shutdown()
        assertTrue(prober.probe(source, round = 1).candidates.isEmpty())
    }

    private companion object {
        const val APP_DB_NAME = "pulsez.db"
    }
}
