package cc.pulsez.app.script

import android.app.Application
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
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
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.charset.Charset
import java.util.Random
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScriptDocumentParserTest {

    private val parser = ScriptDocumentParser()

    private val bannedWords = listOf(
        "token", "上下文", "窗口", "向量", "embedding", "Embedding",
        "记忆检索", "记忆系统", "关键词", "缓存", "片", "Baton", "baton",
        "她", "他", "我们", "亲", "小可爱", "您好",
    )

    @Test
    fun parsesDocxParagraphsBreaksTabsTablesEntitiesAndSkipsDeletedFallback() {
        val documentXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
                        xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006">
              <w:body>
                <w:p>
                  <w:r><w:t>第一章 &lt;雨夜&gt; &amp; 重逢</w:t></w:r>
                  <w:del><w:delText>已删除草稿</w:delText></w:del>
                  <w:r><w:instrText>TOC \o "1-3"</w:instrText></w:r>
                </w:p>
                <w:p/>
                <w:p>
                  <w:r><w:t>第一行</w:t><w:br/><w:t>第二行</w:t><w:cr/><w:t>第三行</w:t><w:tab/><w:t>缩进</w:t></w:r>
                </w:p>
                <mc:AlternateContent>
                  <mc:Choice Requires="wps">
                    <w:p><w:r><w:t>新版正文</w:t></w:r></w:p>
                  </mc:Choice>
                  <mc:Fallback>
                    <w:p><w:r><w:t>重复的旧版回退正文</w:t></w:r></w:p>
                  </mc:Fallback>
                </mc:AlternateContent>
                <w:tbl>
                  <w:tr>
                    <w:tc><w:p><w:t>角色</w:t></w:p><w:p><w:t>备注</w:t></w:p></w:tc>
                    <w:tc><w:p><w:t>阿淮</w:t></w:p></w:tc>
                  </w:tr>
                  <w:tr>
                    <w:tc><w:p><w:t>地点</w:t></w:p></w:tc>
                    <w:tc><w:p><w:t>杭州</w:t></w:p></w:tc>
                  </w:tr>
                </w:tbl>
              </w:body>
            </w:document>
        """.trimIndent()

        val zipBytes = buildDocxBytes(
            mapOf(
                "[Content_Types].xml" to "<Types/>".toByteArray(),
                "word/styles.xml" to "<styles/>".toByteArray(),
                "word/document.xml" to documentXml.toByteArray(Charsets.UTF_8),
            ),
        )

        val result = parser.parseStream(ByteArrayInputStream(zipBytes), fileName = "story.docx")
        assertTrue(result is ScriptParseResult.Success)
        val success = result as ScriptParseResult.Success
        assertEquals(ScriptSourceFormat.DOCX, success.format)
        assertTrue(success.text.contains("第一章 <雨夜> & 重逢"))
        assertFalse(success.text.contains("已删除草稿"))
        assertFalse(success.text.contains("TOC"))
        assertTrue(success.text.contains("新版正文"))
        assertFalse(success.text.contains("重复的旧版回退正文"))
        assertTrue(success.text.contains("第一行\n第二行\n第三行\t缩进"))
        assertTrue(success.text.contains("角色\n备注\t阿淮"))
        assertTrue(success.text.contains("地点\t杭州"))
    }

    @Test
    fun rejectsDocxWithTooManyEntriesOrZipBombRatioOrDeclaredSize() {
        val tooBigDeclared = parser.parseStream(
            input = ByteArrayInputStream(buildDocxBytes(mapOf("word/document.xml" to "<w:document/>".toByteArray()))),
            fileName = "big.docx",
            declaredSizeBytes = ScriptDocumentParser.MAX_DOCX_BYTES + 1L,
        )
        assertEquals(ScriptParseErrorCode.TOO_LARGE, (tooBigDeclared as ScriptParseResult.Failure).code)

        // > 2,000 ZIP entries
        val manyEntries = LinkedHashMap<String, ByteArray>()
        for (i in 0..2001) {
            manyEntries["word/extra/$i.txt"] = byteArrayOf(1)
        }
        manyEntries["word/document.xml"] = "<w:document><w:body><w:p><w:t>hi</w:t></w:p></w:body></w:document>".toByteArray()
        val entryFloodZip = buildDocxBytes(manyEntries)
        val entryFloodRes = parser.parseStream(ByteArrayInputStream(entryFloodZip), fileName = "flood.docx")
        assertEquals(ScriptParseErrorCode.TOO_LARGE, (entryFloodRes as ScriptParseResult.Failure).code)

        // 1) High compression ratio > 200x when local header declares compressedSize > 0
        val hugePayload = buildString {
            append("<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:p><w:t>")
            repeat(500_000) { append('A') }
            append("</w:t></w:p></w:body></w:document>")
        }.toByteArray(Charsets.UTF_8)
        val bombZip = buildSingleEntryZipWithoutDataDescriptor("word/document.xml", hugePayload)
        val bombRes = parser.parseStream(ByteArrayInputStream(bombZip), fileName = "bomb.docx")
        assertEquals(ScriptParseErrorCode.TOO_LARGE, (bombRes as ScriptParseResult.Failure).code)

        // 2) Single entry > 1 GiB decompressed (even when Data Descriptor hides compressedSize = -1)
        val over1GbZip = buildOversizedXmlZip(targetXmlBytes = ScriptDocumentParser.MAX_DOCX_XML_BYTES + 64 * 1024L)
        val over1GbRes = parser.parseStream(ByteArrayInputStream(over1GbZip), fileName = "over1gb.docx")
        assertEquals(ScriptParseErrorCode.TOO_LARGE, (over1GbRes as ScriptParseResult.Failure).code)
    }

    @Test
    fun rejectsDataDescriptorDocxWithHighCompressionRatioDocumentXml() {
        // Real ZIP written with ZipOutputStream (data descriptor mode: entry.size == -1, compressedSize == -1)
        val rng = Random(1234L)
        val randomPrefix = ByteArray(80 * 1024) { ('a' + rng.nextInt(26)).code.toByte() }
        val zipWithBytesOver64KiB = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zos ->
                zos.setLevel(Deflater.BEST_COMPRESSION)
                zos.putNextEntry(ZipEntry("word/document.xml"))
                zos.write("<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><!--".toByteArray())
                zos.write(randomPrefix)
                zos.write("--><w:body><w:p><w:t>".toByteArray())
                val block = ByteArray(1024 * 1024) { 'A'.code.toByte() }
                repeat(18) { zos.write(block) }
                zos.write("</w:t></w:p></w:body></w:document>".toByteArray())
                zos.closeEntry()
            }
        }.toByteArray()

        ZipInputStream(ByteArrayInputStream(zipWithBytesOver64KiB)).use { zis ->
            val entry = zis.nextEntry!!
            assertEquals("word/document.xml", entry.name)
            assertEquals(-1L, entry.size)
            assertEquals(-1L, entry.compressedSize)
        }
        val res1 = parser.parseStream(ByteArrayInputStream(zipWithBytesOver64KiB), fileName = "dd-bomb-over64k.docx")
        assertEquals(ScriptParseErrorCode.TOO_LARGE, (res1 as ScriptParseResult.Failure).code)

        // Also intercept small-compressed-size data-descriptor bomb (< 64 KiB compressed, > 12.5 MiB uncompressed)
        val compactBomb = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zos ->
                zos.setLevel(Deflater.BEST_COMPRESSION)
                zos.putNextEntry(ZipEntry("word/document.xml"))
                zos.write("<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:p><w:t>".toByteArray())
                val block = ByteArray(1024 * 1024) { 'A'.code.toByte() }
                repeat(15) { zos.write(block) }
                zos.write("</w:t></w:p></w:body></w:document>".toByteArray())
                zos.closeEntry()
            }
        }.toByteArray()
        val res2 = parser.parseStream(ByteArrayInputStream(compactBomb), fileName = "dd-bomb-compact.docx")
        assertEquals(ScriptParseErrorCode.TOO_LARGE, (res2 as ScriptParseResult.Failure).code)
    }

    @Test
    fun rejectsDocxWithHighCompressionOrOversizedNonTargetEntryBeforeDocumentXml() {
        val rng = Random(5678L)
        val randomPrefix = ByteArray(80 * 1024) { ('a' + rng.nextInt(26)).code.toByte() }
        val bombBytes = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zos ->
                zos.setLevel(Deflater.BEST_COMPRESSION)
                zos.putNextEntry(ZipEntry("word/trash.xml"))
                zos.write(randomPrefix)
                val block = ByteArray(1024 * 1024) { 'Z'.code.toByte() }
                repeat(20) { zos.write(block) }
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("word/document.xml"))
                zos.write(
                    "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:p><w:t>正常正文</w:t></w:p></w:body></w:document>".toByteArray(),
                )
                zos.closeEntry()
            }
        }.toByteArray()

        var bytesConsumed = 0L
        val countingStream = object : FilterInputStream(ByteArrayInputStream(bombBytes)) {
            override fun read(): Int = super.read().also { if (it >= 0) bytesConsumed++ }
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, len).also { if (it > 0) bytesConsumed += it }
        }
        val res = parser.parseStream(countingStream, fileName = "trash-bomb.docx")
        assertEquals(ScriptParseErrorCode.TOO_LARGE, (res as ScriptParseResult.Failure).code)
        assertTrue("Non-target entry must fail before draining entire ZIP", bytesConsumed < bombBytes.size)
    }

    @Test
    fun parsesValidDocxWithDataDescriptorAndNonTargetEntries() {
        val rng = Random(999L)
        val mediaBytes = ByteArray(90 * 1024).also { rng.nextBytes(it) }
        val paragraphs = (1..200).map { i -> "第${i}段：海风吹过灯塔与旧石阶，角色编号$i。" }
        val docXml = buildString {
            append("<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>")
            paragraphs.forEach { p ->
                append("<w:p><w:r><w:t>").append(p).append("</w:t></w:r></w:p>")
            }
            append("</w:body></w:document>")
        }.toByteArray(Charsets.UTF_8)

        val zipBytes = buildDocxBytes(
            mapOf(
                "[Content_Types].xml" to "<Types/>".toByteArray(),
                "word/styles.xml" to "<styles/>".toByteArray(),
                "word/media/cover.bin" to mediaBytes,
                "word/document.xml" to docXml,
            ),
        )
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            val first = zis.nextEntry!!
            assertEquals(-1L, first.size)
            assertEquals(-1L, first.compressedSize)
        }

        val res = parser.parseStream(ByteArrayInputStream(zipBytes), fileName = "valid-dd.docx")
        assertTrue(res is ScriptParseResult.Success)
        res as ScriptParseResult.Success
        assertEquals(ScriptSourceFormat.DOCX, res.format)
        assertEquals(paragraphs.joinToString("\n"), res.text)
    }

    @Test
    fun allowsDocxOutputExceedingTwoMillionChars() {
        val text = "一".repeat(2_050_000)
        val xml = "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:p><w:t>$text</w:t></w:p></w:body></w:document>"
        val zip = buildDocxBytes(mapOf("word/document.xml" to xml.toByteArray(Charsets.UTF_8)))
        val res = parser.parseStream(ByteArrayInputStream(zip), fileName = "huge.docx")
        assertTrue(res is ScriptParseResult.Success)
        assertEquals(2_050_000, (res as ScriptParseResult.Success).text.length)
    }

    @Test
    fun disablesExternalDtdInDocxXml() {
        val xxeXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE foo [
              <!ENTITY ext SYSTEM "http://127.0.0.1:9/should-not-connect">
            ]>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:body><w:p><w:t>安全正文</w:t></w:p></w:body>
            </w:document>
        """.trimIndent()
        val zip = buildDocxBytes(mapOf("word/document.xml" to xxeXml.toByteArray(Charsets.UTF_8)))
        val res = parser.parseStream(ByteArrayInputStream(zip), fileName = "xxe.docx")
        assertTrue(res is ScriptParseResult.Success)
        assertEquals("安全正文", (res as ScriptParseResult.Success).text)
    }

    @Test
    fun parsesTxtAndMdWithUtf8GbkBomAndBomlessUtf16() {
        // UTF-8 with BOM + CRLF + NUL
        val utf8Bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "第一行\r\n第二行\r第三行\u0000".toByteArray(Charsets.UTF_8)
        val utf8Res = parser.parseStream(ByteArrayInputStream(utf8Bytes), "notes.md") as ScriptParseResult.Success
        assertEquals(ScriptSourceFormat.MD, utf8Res.format)
        assertEquals("第一行\n第二行\n第三行", utf8Res.text)

        // GB18030 / GBK
        val gbBytes = "第一章 雨夜重逢\r\n人物设定".toByteArray(Charset.forName("GB18030"))
        val gbRes = parser.parseStream(ByteArrayInputStream(gbBytes), "gbk.txt") as ScriptParseResult.Success
        assertEquals(ScriptSourceFormat.TXT, gbRes.format)
        assertEquals("第一章 雨夜重逢\n人物设定", gbRes.text)

        // BOM-less UTF-16LE with ASCII + Chinese
        val utf16LeBytes = "Chapter 1: 雨夜\r\nScene 1: 码头".toByteArray(Charsets.UTF_16LE)
        val leRes = parser.parseStream(ByteArrayInputStream(utf16LeBytes), "le.txt") as ScriptParseResult.Success
        assertEquals("UTF-16LE", leRes.charset)
        assertEquals("Chapter 1: 雨夜\nScene 1: 码头", leRes.text)

        // BOM-less UTF-16BE with ASCII + Chinese
        val utf16BeBytes = "Chapter 1: 雨夜\r\nScene 1: 码头".toByteArray(Charsets.UTF_16BE)
        val beRes = parser.parseStream(ByteArrayInputStream(utf16BeBytes), "be.txt") as ScriptParseResult.Success
        assertEquals("UTF-16BE", beRes.charset)
        assertEquals("Chapter 1: 雨夜\nScene 1: 码头", beRes.text)
    }

    @Test
    fun sniffsRenamedDocxWithDocExtensionAndGuidesOnOle2Doc() {
        val renamedZip = buildDocxBytes(
            mapOf(
                "word/document.xml" to
                    "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:p><w:t>伪装成doc的docx</w:t></w:p></w:body></w:document>".toByteArray(),
            ),
        )
        val renamedRes = parser.parseStream(ByteArrayInputStream(renamedZip), "renamed.doc")
        assertTrue(renamedRes is ScriptParseResult.Success)
        assertEquals("伪装成doc的docx", (renamedRes as ScriptParseResult.Success).text)
        assertEquals(ScriptSourceFormat.DOCX, renamedRes.format)

        val ole2 = byteArrayOf(
            0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
            0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte(),
            0x00, 0x00, 0x00, 0x00,
        )
        val docRes = parser.parseStream(ByteArrayInputStream(ole2), "legacy.doc") as ScriptParseResult.Failure
        assertEquals(ScriptParseErrorCode.UNSUPPORTED_DOC, docRes.code)
        assertTrue(docRes.userMessage.contains(".docx"))
        assertTrue(docRes.userMessage.contains(".txt"))

        val encryptedDocx = parser.parseStream(ByteArrayInputStream(ole2), "locked.docx") as ScriptParseResult.Failure
        assertEquals(ScriptParseErrorCode.ENCRYPTED_OR_NOT_DOCX, encryptedDocx.code)

        // Check all error userMessages adhere strictly to CopyPolicy/WarmCopy banned list
        listOf(
            ScriptDocumentParser.MSG_EMPTY,
            ScriptDocumentParser.MSG_TEXT_TOO_LARGE,
            ScriptDocumentParser.MSG_DOCX_TOO_LARGE,
            ScriptDocumentParser.MSG_CONTENT_TOO_LARGE,
            ScriptDocumentParser.MSG_DOCX_NODE_TOO_LARGE,
            ScriptDocumentParser.MSG_UNSUPPORTED_DOC,
            ScriptDocumentParser.MSG_ENCRYPTED_OR_NOT_DOCX,
            ScriptDocumentParser.MSG_DAMAGED_DOCX,
            ScriptDocumentParser.MSG_READ_FAILED,
        ).forEach { msg ->
            bannedWords.forEach { banned ->
                assertFalse("Error message must not contain '$banned': $msg", msg.contains(banned))
            }
        }
    }

    private fun buildOversizedXmlZip(targetXmlBytes: Long): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.setLevel(Deflater.BEST_COMPRESSION)
            zos.putNextEntry(ZipEntry("word/document.xml"))
            val header = "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">".toByteArray(Charsets.UTF_8)
            zos.write(header)
            val spaces = ByteArray(1024 * 1024) { ' '.code.toByte() }
            var written = header.size.toLong()
            while (written < targetXmlBytes) {
                val n = minOf(spaces.size.toLong(), targetXmlBytes - written).toInt()
                zos.write(spaces, 0, n)
                written += n
            }
            zos.write("<w:body><w:p><w:t>end</w:t></w:p></w:body></w:document>".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    private fun buildDocxBytes(
        entries: Map<String, ByteArray>,
        compressionLevel: Int = Deflater.DEFAULT_COMPRESSION,
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.setLevel(compressionLevel)
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    /** Builds a ZIP with sizes stored in the local file header (no data descriptor) so ZipInputStream sees compressedSize > 0. */
    private fun buildSingleEntryZipWithoutDataDescriptor(name: String, data: ByteArray): ByteArray {
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        val crc = java.util.zip.CRC32().apply { update(data) }.value.toInt()
        val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
        deflater.setInput(data)
        deflater.finish()
        val compOut = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            if (n > 0) compOut.write(buf, 0, n)
        }
        deflater.end()
        val compressed = compOut.toByteArray()

        fun ByteArrayOutputStream.writeShortLE(v: Int) {
            write(v and 0xFF)
            write((v ushr 8) and 0xFF)
        }
        fun ByteArrayOutputStream.writeIntLE(v: Int) {
            write(v and 0xFF)
            write((v ushr 8) and 0xFF)
            write((v ushr 16) and 0xFF)
            write((v ushr 24) and 0xFF)
        }

        val out = ByteArrayOutputStream()
        // Local file header (30 bytes + name)
        out.writeIntLE(0x04034B50)
        out.writeShortLE(20) // version needed
        out.writeShortLE(0) // flags (no bit 3 data descriptor)
        out.writeShortLE(8) // method: DEFLATED
        out.writeShortLE(0) // mod time
        out.writeShortLE(0) // mod date
        out.writeIntLE(crc)
        out.writeIntLE(compressed.size)
        out.writeIntLE(data.size)
        out.writeShortLE(nameBytes.size)
        out.writeShortLE(0) // extra len
        out.write(nameBytes)
        out.write(compressed)
        val cdOffset = out.size()

        // Central directory header (46 bytes + name)
        out.writeIntLE(0x02014B50)
        out.writeShortLE(20)
        out.writeShortLE(20)
        out.writeShortLE(0)
        out.writeShortLE(8)
        out.writeShortLE(0)
        out.writeShortLE(0)
        out.writeIntLE(crc)
        out.writeIntLE(compressed.size)
        out.writeIntLE(data.size)
        out.writeShortLE(nameBytes.size)
        out.writeShortLE(0)
        out.writeShortLE(0)
        out.writeShortLE(0)
        out.writeShortLE(0)
        out.writeIntLE(0)
        out.writeIntLE(0)
        out.write(nameBytes)
        val cdSize = out.size() - cdOffset

        // End of central directory (22 bytes)
        out.writeIntLE(0x06054B50)
        out.writeShortLE(0)
        out.writeShortLE(0)
        out.writeShortLE(1)
        out.writeShortLE(1)
        out.writeIntLE(cdSize)
        out.writeIntLE(cdOffset)
        out.writeShortLE(0)
        return out.toByteArray()
    }

    @Test
    fun rejectsSingleDocxTextNodeExceedingEightMiB() {
        val oversizedNode = buildPseudoRandomAscii(
            size = (ScriptDocumentParser.MAX_DOCX_TEXT_NODE_BYTES + 128L).toInt(),
            seed = 101L,
        )
        val xml = buildString {
            append("<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:p><w:t>")
            append(oversizedNode)
            append("</w:t></w:p></w:body></w:document>")
        }.toByteArray(Charsets.UTF_8)
        val zip = buildDocxBytes(mapOf("word/document.xml" to xml))

        val res = parser.parseStream(ByteArrayInputStream(zip), fileName = "oversized-node.docx")
        assertTrue(res is ScriptParseResult.Failure)
        res as ScriptParseResult.Failure
        assertEquals(ScriptParseErrorCode.TOO_LARGE, res.code)
        assertEquals(ScriptDocumentParser.MSG_DOCX_NODE_TOO_LARGE, res.userMessage)
    }

    @Test
    fun rejectsSingleDocxTextNodeWhenMultibyteUtf8CharCrossesEightMiBBoundary() {
        val prefixAscii = buildPseudoRandomAscii(
            size = (ScriptDocumentParser.MAX_DOCX_TEXT_NODE_BYTES - 2L).toInt(),
            seed = 505L,
        )
        val boundaryText = prefixAscii + "一"
        val boundaryBytes = boundaryText.toByteArray(Charsets.UTF_8)
        assertEquals(ScriptDocumentParser.MAX_DOCX_TEXT_NODE_BYTES + 1L, boundaryBytes.size.toLong())

        val xml = buildString(boundaryText.length + 128) {
            append("<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:p><w:t>")
            append(boundaryText)
            append("</w:t></w:p></w:body></w:document>")
        }.toByteArray(Charsets.UTF_8)
        val zip = buildDocxBytes(mapOf("word/document.xml" to xml))

        val res = parser.parseStream(ByteArrayInputStream(zip), fileName = "utf8-boundary-node.docx")
        assertTrue(res is ScriptParseResult.Failure)
        res as ScriptParseResult.Failure
        assertEquals(ScriptParseErrorCode.TOO_LARGE, res.code)
        assertEquals(ScriptDocumentParser.MSG_DOCX_NODE_TOO_LARGE, res.userMessage)
    }

    @Test
    fun allowsDocumentXmlExceedingEightMiBWhenSplitAcrossMultipleTextNodes() {
        val rng = Random(202L)
        val paragraphCount = 2_200
        val paragraphLen = 5_000
        val expectedCharsPerParagraph = paragraphLen
        val expectedTotalChars = paragraphCount * expectedCharsPerParagraph + (paragraphCount - 1) // '\n' joins paragraphs
        val xml = buildString(paragraphCount * (paragraphLen + 40)) {
            append("<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>")
            repeat(paragraphCount) {
                append("<w:p><w:r><w:t>")
                append(nextAsciiChunk(rng, paragraphLen))
                append("</w:t></w:r></w:p>")
            }
            append("</w:body></w:document>")
        }.toByteArray(Charsets.UTF_8)
        assertTrue("document.xml must exceed 8 MiB", xml.size > ScriptDocumentParser.MAX_DOCX_TEXT_NODE_BYTES)
        val zip = buildDocxBytes(mapOf("word/document.xml" to xml))

        val res = parser.parseStream(ByteArrayInputStream(zip), fileName = "long-novel.docx")
        assertTrue("Multi-node >8 MiB document.xml must succeed: $res", res is ScriptParseResult.Success)
        res as ScriptParseResult.Success
        assertEquals(ScriptSourceFormat.DOCX, res.format)
        assertEquals(expectedTotalChars, res.text.length)
    }

    @Test
    fun boundedXmlTextNodeStateMachineHandlesDelimitersTinyChunksAndEdgeCases() {
        // 1) Attributes with '>' (single and double quotes) reset node budget cleanly under 1-byte and 1..7-byte reads
        val attrXml = (
            "<w:document><w:body><w:p>" +
                "<w:t xml:space=\"preserve\" data-a=\"x>y\" data-b='p>q'>12345678901234567890</w:t>" +
                "<w:t data-c='u>v'>12345678901234567890</w:t>" +
                "</w:p></w:body></w:document>"
            ).toByteArray(Charsets.UTF_8)
        drainWithChunkSizes(attrXml, maxBytes = 20L, chunkSizes = intArrayOf(1))
        drainWithChunkSizes(attrXml, maxBytes = 20L, chunkSizes = intArrayOf(1, 3, 2, 7, 5, 4, 6))

        // 2) Comment splitting text does NOT reset text node count (across 1-byte and tiny delimiter-splitting reads)
        val commentSplitXml = (
            "<w:document><w:body><w:p><w:t>" +
                "123456789012345" +
                "<!-- comment with > and -- and ]]> -->" +
                "1234567890" +
                "</w:t></w:p></w:body></w:document>"
            ).toByteArray(Charsets.UTF_8)
        assertThrowsNodeTooLarge(commentSplitXml, maxBytes = 24L, chunkSizes = intArrayOf(1))
        assertThrowsNodeTooLarge(commentSplitXml, maxBytes = 24L, chunkSizes = intArrayOf(2, 1, 3, 5, 7))

        // 3) Processing instruction <?pi a>b ?> does not exit early on '>' and does not corrupt subsequent text
        val piInsideValid = (
            "<w:document><w:body><w:p>" +
                "<w:t>12345678</w:t><?pi a>b ? c?><w:t>12345678</w:t>" +
                "</w:p></w:body></w:document>"
            ).toByteArray(Charsets.UTF_8)
        drainWithChunkSizes(piInsideValid, maxBytes = 8L, chunkSizes = intArrayOf(1))
        drainWithChunkSizes(piInsideValid, maxBytes = 8L, chunkSizes = intArrayOf(1, 2, 3, 5, 7))

        val piSplitSameNode = (
            "<w:document><w:body><w:p><w:t>" +
                "123456789012345" +
                "<?pi a>b ?>" +
                "1234567890" +
                "</w:t></w:p></w:body></w:document>"
            ).toByteArray(Charsets.UTF_8)
        assertThrowsNodeTooLarge(piSplitSameNode, maxBytes = 24L, chunkSizes = intArrayOf(1))
        assertThrowsNodeTooLarge(piSplitSameNode, maxBytes = 24L, chunkSizes = intArrayOf(3, 1, 4, 2, 7))

        // 4) <!DOCTYPE ... [ ... ]> with quotes, comments, and nested '>'
        val doctypeXml = (
            "<?xml version=\"1.0\"?>" +
                "<!DOCTYPE foo [ <!ENTITY ext \"a>b]c\"> <!-- ] > --> ]>" +
                "<w:document><w:body><w:p><w:t>12345678</w:t></w:p></w:body></w:document>"
            ).toByteArray(Charsets.UTF_8)
        drainWithChunkSizes(doctypeXml, maxBytes = 8L, chunkSizes = intArrayOf(1))
        drainWithChunkSizes(doctypeXml, maxBytes = 8L, chunkSizes = intArrayOf(1, 2, 5, 3, 7))

        // 5) CDATA body counts toward current node (including trailing ']' before ']]>')
        val cdataExactXml = "<w:document><w:t><![CDATA[12345]]]></w:t></w:document>".toByteArray(Charsets.UTF_8)
        drainWithChunkSizes(cdataExactXml, maxBytes = 6L, chunkSizes = intArrayOf(1))
        assertThrowsNodeTooLarge(cdataExactXml, maxBytes = 5L, chunkSizes = intArrayOf(1))
        assertThrowsNodeTooLarge(cdataExactXml, maxBytes = 5L, chunkSizes = intArrayOf(2, 3, 1, 7))

        // 6) skip(n) and read(buf, off, 0) & close() non-closing contract
        var underlyingClosed = false
        val trackedDelegate = object : ByteArrayInputStream("<w:t>12345678901234567890</w:t>".toByteArray(Charsets.UTF_8)) {
            override fun close() {
                underlyingClosed = true
                super.close()
            }
        }
        val bounded = ScriptDocumentParser.BoundedXmlTextNodeInputStream(trackedDelegate, maxTextNodeBytes = 10L)
        assertEquals(0, bounded.read(ByteArray(8), 0, 0))
        bounded.close()
        assertFalse("close() must not close underlying stream", underlyingClosed)
        var skipFailed = false
        try {
            bounded.skip(100L)
        } catch (ex: ScriptDocumentParser.StreamLimitException) {
            skipFailed = true
            assertEquals(ScriptParseErrorCode.TOO_LARGE, ex.code)
            assertEquals(ScriptDocumentParser.MSG_DOCX_NODE_TOO_LARGE, ex.userMessage)
        }
        assertTrue("skip() must enforce text node limit", skipFailed)

        // 7) Full DOCX integration: comment-split > 8 MiB, CDATA > 8 MiB, and valid attributes/PI
        val half = (4.5 * 1024 * 1024).toInt()
        val commentSplitDocx = buildDocxBytes(
            mapOf(
                "word/document.xml" to buildString {
                    append("<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:p><w:t>")
                    append(buildPseudoRandomAscii(half, 303L))
                    append("<!-- split -->")
                    append(buildPseudoRandomAscii(half, 304L))
                    append("</w:t></w:p></w:body></w:document>")
                }.toByteArray(Charsets.UTF_8),
            ),
        )
        val commentRes = parser.parseStream(ByteArrayInputStream(commentSplitDocx), "comment-split.docx") as ScriptParseResult.Failure
        assertEquals(ScriptParseErrorCode.TOO_LARGE, commentRes.code)
        assertEquals(ScriptDocumentParser.MSG_DOCX_NODE_TOO_LARGE, commentRes.userMessage)

        val cdataOversizedDocx = buildDocxBytes(
            mapOf(
                "word/document.xml" to buildString {
                    append("<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:p><w:t><![CDATA[")
                    append(buildPseudoRandomAscii((ScriptDocumentParser.MAX_DOCX_TEXT_NODE_BYTES + 128L).toInt(), 305L))
                    append("]]></w:t></w:p></w:body></w:document>")
                }.toByteArray(Charsets.UTF_8),
            ),
        )
        val cdataRes = parser.parseStream(ByteArrayInputStream(cdataOversizedDocx), "cdata-oversized.docx") as ScriptParseResult.Failure
        assertEquals(ScriptParseErrorCode.TOO_LARGE, cdataRes.code)
        assertEquals(ScriptDocumentParser.MSG_DOCX_NODE_TOO_LARGE, cdataRes.userMessage)

        val validComplexDocx = buildDocxBytes(
            mapOf(
                "word/document.xml" to (
                    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
                        "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">" +
                        "<w:body><w:p><w:t xml:space=\"preserve\" data-x=\"a>b\" data-y='c>d'>第一段</w:t>" +
                        "<?pi a>b ?><w:t>第二段</w:t></w:p></w:body></w:document>"
                    ).toByteArray(Charsets.UTF_8),
            ),
        )
        val validComplexRes = parser.parseStream(ByteArrayInputStream(validComplexDocx), "complex-valid.docx") as ScriptParseResult.Success
        assertEquals("第一段第二段", validComplexRes.text)
    }

    @Test
    fun cancelsCooperativelyAtBoundedEntryReadBoundaryDuringOversizedTextNode() = runBlocking {
        val nodeText = buildPseudoRandomAscii(size = 5 * 1024 * 1024, seed = 404L)
        val xml = (
            "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">" +
                "<w:body><w:p><w:t>$nodeText</w:t></w:p></w:body></w:document>"
            ).toByteArray(Charsets.UTF_8)
        val zip = buildDocxBytes(mapOf("word/document.xml" to xml))

        var outerBytesRead = 0L
        var chunksEmitted = 0
        var cancelledCaught = false
        var cancelTriggered = false

        val job = launch {
            val activeJob = coroutineContext[Job]!!
            val trackingStream = object : FilterInputStream(ByteArrayInputStream(zip)) {
                override fun read(): Int = super.read().also { b ->
                    if (b >= 0) {
                        outerBytesRead++
                        if (!cancelTriggered && outerBytesRead >= 256L * 1024) {
                            cancelTriggered = true
                            activeJob.cancel()
                        }
                    }
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { n ->
                    if (n > 0) {
                        outerBytesRead += n
                        if (!cancelTriggered && outerBytesRead >= 256L * 1024) {
                            cancelTriggered = true
                            activeJob.cancel()
                        }
                    }
                }
            }
            try {
                parser.parseStreamingChunksSuspend(
                    input = trackingStream,
                    fileName = "cancel-mid-node.docx",
                ) { _, _ ->
                    chunksEmitted++
                }
            } catch (_: CancellationException) {
                cancelledCaught = true
            }
        }
        job.join()

        println("Cooperative cancel inside 5 MiB <w:t>: outerBytesRead=$outerBytesRead / zipBytes=${zip.size}, chunksEmitted=$chunksEmitted")
        assertTrue("CancellationException must be thrown inside <w:t> read loop", cancelledCaught)
        assertTrue("Cancel trigger must have fired", cancelTriggered)
        assertEquals("No line chunk should have been emitted before </w:t>", 0, chunksEmitted)
        assertTrue(
            "Must stop far earlier than full ZIP (${zip.size} B), actual=$outerBytesRead B",
            outerBytesRead < zip.size / 2,
        )
    }

    private fun drainWithChunkSizes(bytes: ByteArray, maxBytes: Long, chunkSizes: IntArray) {
        ScriptDocumentParser.BoundedXmlTextNodeInputStream(ByteArrayInputStream(bytes), maxBytes).use { stream ->
            var idx = 0
            val buf = ByteArray(16)
            while (true) {
                val chunk = chunkSizes[idx % chunkSizes.size]
                idx++
                val read = if (chunk == 1 && idx % 2 == 0) {
                    val b = stream.read()
                    if (b < 0) -1 else 1
                } else {
                    stream.read(buf, 0, chunk)
                }
                if (read < 0) break
            }
        }
    }

    private fun assertThrowsNodeTooLarge(bytes: ByteArray, maxBytes: Long, chunkSizes: IntArray) {
        var caught: ScriptDocumentParser.StreamLimitException? = null
        try {
            drainWithChunkSizes(bytes, maxBytes, chunkSizes)
        } catch (ex: ScriptDocumentParser.StreamLimitException) {
            caught = ex
        }
        assertTrue("Expected StreamLimitException for maxBytes=$maxBytes", caught != null)
        assertEquals(ScriptParseErrorCode.TOO_LARGE, caught!!.code)
        assertEquals(ScriptDocumentParser.MSG_DOCX_NODE_TOO_LARGE, caught.userMessage)
    }

    private fun buildPseudoRandomAscii(size: Int, seed: Long): String =
        nextAsciiChunk(Random(seed), size)

    private fun nextAsciiChunk(rng: Random, size: Int): String {
        val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789 ,."
        val chars = CharArray(size)
        for (i in 0 until size) {
            chars[i] = alphabet[rng.nextInt(alphabet.length)]
        }
        return String(chars)
    }
}
