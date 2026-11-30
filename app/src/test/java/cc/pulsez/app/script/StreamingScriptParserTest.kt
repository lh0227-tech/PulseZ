package cc.pulsez.app.script

import android.app.Application
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StreamingScriptParserTest {

    private val parser = ScriptDocumentParser()

    @Test
    fun streamsTxtAndMdAcrossEncodingsWithoutLosingCharacters() = runBlocking {
        val sampleBody = "第一章 雨夜重逢\n雨丝落在青石板上。\n\n第二章 茶馆旧话\n炉火还温着。"
        val encodings = listOf(
            "UTF-8" to sampleBody.toByteArray(Charsets.UTF_8),
            "UTF-8-BOM" to (byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + sampleBody.toByteArray(Charsets.UTF_8)),
            "GB18030" to sampleBody.toByteArray(Charset.forName("GB18030")),
            "UTF-16LE-BOM" to (byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + sampleBody.toByteArray(Charsets.UTF_16LE)),
            "UTF-16LE-NOBOM" to ("Chapter 1: 雨夜\nScene 2: 茶馆\n" + sampleBody).toByteArray(Charsets.UTF_16LE),
            "UTF-16BE-NOBOM" to ("Chapter 1: 雨夜\nScene 2: 茶馆\n" + sampleBody).toByteArray(Charsets.UTF_16BE),
        )

        for ((label, bytes) in encodings) {
            val sections = ArrayList<StreamedScriptSection>()
            val splitter = StreamingScriptSplitter(titleHint = "测试_$label.txt") { sections.add(it) }
            val result = parser.parseStreamingSuspend(
                input = ByteArrayInputStream(bytes),
                fileName = "测试_$label.txt",
            ) { line -> splitter.feedLine(line) }
            val summary = splitter.finish()

            assertTrue("$label should succeed: $result", result is ScriptStreamResult.Success)
            result as ScriptStreamResult.Success
            assertEquals("$label bytesRead must match raw size", bytes.size.toLong(), result.bytesRead)
            assertFalse("$label should not be lossy", result.lossy)
            assertTrue("$label should emit >= 2 sections", summary.sectionCount >= 2)
            assertTrue(sections.any { it.title.contains("第一章 雨夜重逢") && it.content.contains("青石板") })
            assertTrue(sections.any { it.title.contains("第二章 茶馆旧话") && it.content.contains("炉火") })
        }
    }

    @Test
    fun keepsUtf8WhenMultiByteCharacterIsSplitAt64KiBSniffBoundary() = runBlocking {
        // 65,534 bytes of ASCII ('a' + '\n') followed by 3-byte UTF-8 '中' (E4 B8 AD) -> split across byte 65,536!
        val prefix = ByteArray(65_534) { idx ->
            if (idx % 100 == 99) '\n'.code.toByte() else 'a'.code.toByte()
        }
        val tail = "中后续正文继续\n第二行测试".toByteArray(Charsets.UTF_8)
        val combined = prefix + tail

        val lines = ArrayList<String>()
        val res = parser.parseStreamingSuspend(
            input = ByteArrayInputStream(combined),
            fileName = "boundary.txt",
        ) { line -> lines.add(line) }

        assertTrue(res is ScriptStreamResult.Success)
        res as ScriptStreamResult.Success
        assertEquals("UTF-8", res.charset)
        assertFalse(res.lossy)
        assertEquals(combined.size.toLong(), res.bytesRead)
        assertTrue(lines.any { it.contains("中后续正文继续") })
        assertTrue(lines.any { it == "第二行测试" })
    }

    @Test
    fun streamsDocxParagraphsAndTablesAndRejectsLegacyOle2Doc() = runBlocking {
        val xml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
                        xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006">
              <w:body>
                <w:p><w:r><w:t># 世界观设定</w:t></w:r></w:p>
                <w:p><w:r><w:t>海雾笼罩的港口。</w:t></w:r></w:p>
                <mc:AlternateContent>
                  <mc:Choice Requires="wps"><w:p><w:r><w:t>第一章 港口</w:t></w:r></w:p></mc:Choice>
                  <mc:Fallback><w:p><w:r><w:t>忽略旧版回退</w:t></w:r></w:p></mc:Fallback>
                </mc:AlternateContent>
                <w:tbl>
                  <w:tr>
                    <w:tc><w:p><w:t>角色</w:t></w:p></w:tc>
                    <w:tc><w:p><w:t>阿淮</w:t></w:p></w:tc>
                  </w:tr>
                </w:tbl>
              </w:body>
            </w:document>
        """.trimIndent()
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("word/document.xml"))
            zos.write(xml.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }

        val sections = ArrayList<StreamedScriptSection>()
        val splitter = StreamingScriptSplitter(titleHint = "story.docx") { sections.add(it) }
        val res = parser.parseStreamingSuspend(
            input = ByteArrayInputStream(baos.toByteArray()),
            fileName = "story.docx",
        ) { line -> splitter.feedLine(line) }
        val summary = splitter.finish()

        assertTrue(res is ScriptStreamResult.Success)
        assertEquals(ScriptSourceFormat.DOCX, (res as ScriptStreamResult.Success).format)
        assertEquals(2, summary.sectionCount)
        assertTrue(sections[0].isOutline)
        assertEquals("世界观设定", sections[0].title)
        assertTrue(sections[1].content.contains("角色\t阿淮"))
        assertFalse(sections[1].content.contains("忽略旧版回退"))

        val ole2 = byteArrayOf(
            0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
            0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte(),
            0x00, 0x00,
        )
        val docFailure = parser.parseStreaming(ByteArrayInputStream(ole2), "old.doc") {}
        assertEquals(ScriptParseErrorCode.UNSUPPORTED_DOC, (docFailure as ScriptStreamResult.Failure).code)
    }

    @Test
    fun streamsOverThreeMillionCharsWithoutTooLargeAndCapsAutoOutline() = runBlocking {
        // ~3,100,000 chars generated on the fly without holding a full-book String in memory
        val chapterCount = 360
        val lineChunk = "月光洒在静谧的长街上，石板路反射着微弱的灯火，远处的钟楼正敲响深夜的钟声。\n".repeat(25) // 1,000 chars/block
        val syntheticStream = object : InputStream() {
            private var currentChapter = 0
            private var currentChunk = ByteArray(0)
            private var pos = 0

            override fun read(): Int {
                val b = ByteArray(1)
                val n = read(b, 0, 1)
                return if (n <= 0) -1 else (b[0].toInt() and 0xFF)
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= currentChunk.size) {
                    if (currentChapter >= chapterCount) return -1
                    val sb = StringBuilder(9_200)
                    if (currentChapter == 0) {
                        sb.append("# 世界观设定总纲\n")
                        // 110,000 chars (> OUTLINE_HARD_LIMIT_CHARS 100,000) should NOT fail or blow outline cap
                        repeat(22) { sb.append(lineChunk) }
                    } else {
                        sb.append("第${currentChapter}章 长街夜色\n")
                        repeat(9) { sb.append(lineChunk) }
                    }
                    currentChapter++
                    currentChunk = sb.toString().toByteArray(Charsets.UTF_8)
                    pos = 0
                }
                val toCopy = minOf(len, currentChunk.size - pos)
                System.arraycopy(currentChunk, pos, b, off, toCopy)
                pos += toCopy
                return toCopy
            }
        }

        var emittedCount = 0
        var maxSectionChars = 0
        var totalChars = 0L
        var outlineChars = 0
        var lastBytes = 0L
        val splitter = StreamingScriptSplitter(titleHint = "三百万字长篇.txt") { sec ->
            emittedCount++
            totalChars += sec.charCount
            if (sec.charCount > maxSectionChars) maxSectionChars = sec.charCount
            if (sec.isOutline) outlineChars += sec.charCount
        }
        val res = parser.parseStreamingSuspend(
            input = syntheticStream,
            fileName = "三百万字长篇.txt",
            onBytesRead = { lastBytes = it },
        ) { line -> splitter.feedLine(line) }
        val summary = splitter.finish()

        assertTrue("3M+ char book must succeed: $res", res is ScriptStreamResult.Success)
        assertTrue("totalChars ($totalChars) must exceed 2,000,000", totalChars > 3_000_000L)
        assertEquals(totalChars, summary.totalChars)
        assertEquals(emittedCount, summary.sectionCount)
        assertTrue("every streamed section must stay <= 10,000 chars", maxSectionChars <= ScriptSplitter.CHAPTER_SPLIT_MAX_CHARS)
        assertTrue("auto-outline must stay <= OUTLINE_HARD_LIMIT_CHARS", outlineChars <= ScriptSplitter.OUTLINE_HARD_LIMIT_CHARS)
        assertEquals((res as ScriptStreamResult.Success).bytesRead, lastBytes)
    }

    @Test
    fun rejectsTextAndDocxExceeding200MiB() {
        val tooBigBytes = 200L * 1024 * 1024 + 1L
        val declaredFailure = parser.parseStreaming(
            input = ByteArrayInputStream("第一章\n正文".toByteArray()),
            fileName = "huge.txt",
            declaredSizeBytes = tooBigBytes,
        ) {}
        assertEquals(ScriptParseErrorCode.TOO_LARGE, (declaredFailure as ScriptStreamResult.Failure).code)
        assertTrue(declaredFailure.userMessage.contains("200 MB"))

        // Synthetic stream > 200 MiB without declaredSizeBytes
        val endlessAscii = object : InputStream() {
            private var remaining = tooBigBytes
            private val chunk = ByteArray(64 * 1024) { 'a'.code.toByte() }
            override fun read(): Int {
                if (remaining <= 0) return -1
                remaining--
                return 'a'.code
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (remaining <= 0) return -1
                val n = minOf(len.toLong(), chunk.size.toLong(), remaining).toInt()
                System.arraycopy(chunk, 0, b, off, n)
                remaining -= n
                return n
            }
        }
        val streamFailure = parser.parseStreaming(
            input = endlessAscii,
            fileName = "over200mb.txt",
            declaredSizeBytes = null,
        ) {}
        assertEquals(ScriptParseErrorCode.TOO_LARGE, (streamFailure as ScriptStreamResult.Failure).code)
    }

    @Test
    fun streamsOverlongSingleLineTxtWithoutNewlinesPreservingAllCharsAndSplittingCleanly() = runBlocking {
        // 105,000 characters with zero '\n' or '\r'
        val longLine = buildString(105_000) {
            var idx = 0
            while (length < 105_000) {
                append("段${idx.toString().padStart(4, '0')}星辰大海")
                idx++
            }
            setLength(105_000)
        }
        val bytes = longLine.toByteArray(Charsets.UTF_8)

        val observedChunks = ArrayList<Pair<String, Boolean>>()
        val sections = ArrayList<StreamedScriptSection>()
        val splitter = StreamingScriptSplitter(titleHint = "单行超长.txt") { sections.add(it) }
        val streamRes = parser.parseStreamingChunksSuspend(
            input = ByteArrayInputStream(bytes),
            fileName = "单行超长.txt",
        ) { chunk, isContinuation ->
            observedChunks += chunk to isContinuation
            splitter.feedLine(chunk, isContinuation)
        }
        val summary = splitter.finish()

        assertTrue(streamRes is ScriptStreamResult.Success)
        assertTrue(observedChunks.size > 10)
        assertFalse(observedChunks.first().second)
        assertTrue(observedChunks.drop(1).all { it.second })
        assertTrue(observedChunks.all { it.first.length <= ScriptDocumentParser.MAX_STREAM_LINE_CHARS })
        assertEquals(105_000L, summary.totalChars)
        assertTrue(sections.size >= 11)
        assertTrue(sections.all { it.charCount <= ScriptSplitter.CHAPTER_SPLIT_MAX_CHARS })
        assertEquals(longLine, sections.joinToString("") { it.content })

        val fullParseRes = parser.parseStream(ByteArrayInputStream(bytes), fileName = "单行超长.txt")
        assertTrue(fullParseRes is ScriptParseResult.Success)
        assertEquals(longLine, (fullParseRes as ScriptParseResult.Success).text)
    }

    @Test
    fun streamsOverlongSingleParagraphDocxWithoutLosingChars() = runBlocking {
        // 55,000 characters inside a single <w:p><w:t>...</w:t></w:p>
        val longParagraph = buildString(55_000) {
            var idx = 0
            while (length < 55_000) {
                append("P${idx.toString().padStart(4, '0')}海雾港口")
                idx++
            }
            setLength(55_000)
        }
        val xml = "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">" +
            "<w:body><w:p><w:r><w:t>$longParagraph</w:t></w:r></w:p></w:body></w:document>"
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("word/document.xml"))
            zos.write(xml.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        val zipBytes = baos.toByteArray()

        val observedChunks = ArrayList<Pair<String, Boolean>>()
        val sections = ArrayList<StreamedScriptSection>()
        val splitter = StreamingScriptSplitter(titleHint = "超长单段.docx") { sections.add(it) }
        val streamRes = parser.parseStreamingChunksSuspend(
            input = ByteArrayInputStream(zipBytes),
            fileName = "超长单段.docx",
        ) { chunk, isContinuation ->
            observedChunks += chunk to isContinuation
            splitter.feedLine(chunk, isContinuation)
        }
        val summary = splitter.finish()

        assertTrue(streamRes is ScriptStreamResult.Success)
        assertTrue(observedChunks.size >= 7)
        assertFalse(observedChunks.first().second)
        assertTrue(observedChunks.drop(1).all { it.second })
        assertTrue(observedChunks.all { it.first.length <= ScriptDocumentParser.MAX_STREAM_LINE_CHARS })
        assertEquals(55_000L, summary.totalChars)
        assertTrue(sections.size >= 6)
        assertTrue(sections.all { it.charCount <= ScriptSplitter.CHAPTER_SPLIT_MAX_CHARS })
        assertEquals(longParagraph, sections.joinToString("") { it.content })

        val fullParseRes = parser.parseStream(ByteArrayInputStream(zipBytes), fileName = "超长单段.docx")
        assertTrue(fullParseRes is ScriptParseResult.Success)
        assertEquals(longParagraph, (fullParseRes as ScriptParseResult.Success).text)
    }

    @Test
    fun cancellingMidOverlongNoNewlineStreamStopsImmediately() = runBlocking {
        val totalStreamBytes = 5L * 1024 * 1024
        var deliveredBytes = 0L
        val endlessSingleLine = object : InputStream() {
            private val chunk = ByteArray(8192) { i -> ('a' + (i % 26)).code.toByte() }
            override fun read(): Int {
                if (deliveredBytes >= totalStreamBytes) return -1
                deliveredBytes++
                return 'a'.code
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (deliveredBytes >= totalStreamBytes) return -1
                val n = minOf(len.toLong(), chunk.size.toLong(), totalStreamBytes - deliveredBytes).toInt()
                System.arraycopy(chunk, 0, b, off, n)
                deliveredBytes += n
                return n
            }
        }

        var chunksObserved = 0
        var cancelledCaught = false
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                parser.parseStreamingChunksSuspend(
                    input = endlessSingleLine,
                    fileName = "infinite_line.txt",
                ) { _, _ ->
                    chunksObserved++
                    if (chunksObserved == 3) {
                        this@launch.cancel()
                    }
                }
            } catch (_: CancellationException) {
                cancelledCaught = true
            }
        }
        job.join()

        assertTrue("CancellationException must be thrown promptly", cancelledCaught)
        assertEquals(3, chunksObserved)
        assertTrue("Stream must abort near 3 chunks (~24 KiB + sniff), actual $deliveredBytes", deliveredBytes < 200_000L)
    }
}
