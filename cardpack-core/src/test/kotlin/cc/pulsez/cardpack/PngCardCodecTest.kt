package cc.pulsez.cardpack

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.Deflater

class PngCardCodecTest {

    @Test
    fun `reads ccv3 over chara case-insensitively and stops at IEND`() {
        val v2Json = """{"spec":"chara_card_v2","spec_version":"2.0","data":{"name":"OldV2"}}"""
        val v3Json = """{"spec":"chara_card_v3","spec_version":"3.0","data":{"name":"NewV3","nickname":"V3Nick"}}"""

        val pngWithBoth = buildMinimalPng(
            listOf(
                buildTextChunk("tEXt", "ChArA", Base64.getEncoder().encodeToString(v2Json.toByteArray(StandardCharsets.UTF_8))),
                buildTextChunk("tEXt", "CCV3", Base64.getEncoder().encodeToString(v3Json.toByteArray(StandardCharsets.UTF_8))),
            ),
            trailingGarbage = "CORRUPTED_TRAILING_DATA_AFTER_IEND".toByteArray(),
        )

        val res = PngCardCodec.read(pngWithBoth)
        assertTrue(res is PngCardReadResult.Success)
        val ok = res as PngCardReadResult.Success
        assertEquals("ccv3", ok.keyword)
        assertEquals("tEXt", ok.chunkType)
        assertEquals(v3Json, ok.jsonText)
    }

    @Test
    fun `falls back to chara and supports iTXt and zTXt decompression`() {
        val v2Json = """{"spec":"chara_card_v2","spec_version":"2.0","data":{"name":"CompressedCard","description":"Hello"}}"""
        val b64Bytes = Base64.getEncoder().encode(v2Json.toByteArray(StandardCharsets.UTF_8))

        val ztxtPng = buildMinimalPng(
            listOf(buildZtxtChunk("chara", b64Bytes)),
        )
        val zRes = PngCardCodec.read(ztxtPng) as PngCardReadResult.Success
        assertEquals("chara", zRes.keyword)
        assertEquals("zTXt", zRes.chunkType)
        assertEquals(v2Json, zRes.jsonText)

        // Compressed iTXt with raw JSON fallback (unencoded UTF-8 JSON inside iTXt)
        val itxtPng = buildMinimalPng(
            listOf(buildItxtChunk("ccv3", v2Json.toByteArray(StandardCharsets.UTF_8), compressed = true)),
        )
        val iRes = PngCardCodec.read(itxtPng) as PngCardReadResult.Success
        assertEquals("ccv3", iRes.keyword)
        assertEquals("iTXt", iRes.chunkType)
        assertEquals(v2Json, iRes.jsonText)
    }

    @Test
    fun `detects IM compressed JPEG and WebP magic headers`() {
        val jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
        val jpegRes = PngCardCodec.read(jpegBytes) as PngCardReadResult.Failure
        assertEquals(CardReadError.COMPRESSED_BY_IM, jpegRes.error)

        val webpBytes = "RIFF\u0024\u0000\u0000\u0000WEBP".toByteArray(StandardCharsets.US_ASCII)
        val webpRes = PngCardCodec.read(webpBytes) as PngCardReadResult.Failure
        assertEquals(CardReadError.COMPRESSED_BY_IM, webpRes.error)
    }

    @Test
    fun `returns NO_CARD_METADATA for valid PNG without card chunks`() {
        val plainPng = buildMinimalPng(emptyList())
        val res = PngCardCodec.read(plainPng) as PngCardReadResult.Failure
        assertEquals(CardReadError.NO_CARD_METADATA, res.error)
    }

    @Test
    fun `rejects corrupted CRC and invalid Base64 or JSON`() {
        val basePng = buildMinimalPng(
            listOf(buildTextChunk("tEXt", "chara", "!!!not_base64!!!")),
        )
        val badB64 = PngCardCodec.read(basePng) as PngCardReadResult.Failure
        assertEquals(CardReadError.CORRUPTED_DATA, badB64.error)

        // Corrupt the CRC byte of the tEXt chunk
        val validJson = """{"name":"Alice"}"""
        val goodPng = buildMinimalPng(
            listOf(buildTextChunk("tEXt", "chara", Base64.getEncoder().encodeToString(validJson.toByteArray()))),
        )
        val corruptedCrcPng = goodPng.copyOf()
        // Flip a byte near the end before IEND (12 bytes IEND + 4 bytes CRC)
        corruptedCrcPng[corruptedCrcPng.size - 14] = (corruptedCrcPng[corruptedCrcPng.size - 14].toInt() xor 0xFF).toByte()
        val badCrc = PngCardCodec.read(corruptedCrcPng) as PngCardReadResult.Failure
        assertEquals(CardReadError.CORRUPTED_DATA, badCrc.error)
    }

    @Test
    fun `blocks zTXt compression bomb and oversized text chunk and deep JSON`() {
        // 1. zTXt ratio bomb: 200 KiB zeros compressed to tiny zlib stream -> ratio >> 50
        val zeros = ByteArray(200 * 1024) { 'A'.code.toByte() }
        val zBombPng = buildMinimalPng(listOf(buildZtxtChunk("chara", zeros)))
        val bombRes = PngCardCodec.read(zBombPng) as PngCardReadResult.Failure
        assertEquals(CardReadError.SIZE_LIMIT_EXCEEDED, bombRes.error)

        // 2. Oversized tEXt chunk with custom tight limit
        val json = """{"name":"Alice","description":"${"x".repeat(500)}"}"""
        val bigPng = buildMinimalPng(
            listOf(buildTextChunk("tEXt", "chara", Base64.getEncoder().encodeToString(json.toByteArray()))),
        )
        val limitRes = PngCardCodec.read(
            bigPng,
            PngLimits(maxTextChunkBytes = 200),
        ) as PngCardReadResult.Failure
        assertEquals(CardReadError.SIZE_LIMIT_EXCEEDED, limitRes.error)

        // 3. Deeply nested JSON (> 32 layers)
        val deepJson = "{".repeat(40) + "\"a\":1" + "}".repeat(40)
        val deepPng = buildMinimalPng(
            listOf(buildTextChunk("tEXt", "chara", Base64.getEncoder().encodeToString(deepJson.toByteArray()))),
        )
        val deepRes = PngCardCodec.read(deepPng) as PngCardReadResult.Failure
        assertEquals(CardReadError.SIZE_LIMIT_EXCEEDED, deepRes.error)
    }

    @Test
    fun `writes and replaces chara and ccv3 chunks losslessly before IEND`() {
        val oldV2 = """{"spec":"chara_card_v2","spec_version":"2.0","data":{"name":"Old"}}"""
        val origPng = buildMinimalPng(
            listOf(buildTextChunk("tEXt", "chara", Base64.getEncoder().encodeToString(oldV2.toByteArray()))),
        )

        val newV2 = """{"spec":"chara_card_v2","spec_version":"2.0","data":{"name":"UpdatedV2"}}"""
        val newV3 = """{"spec":"chara_card_v3","spec_version":"3.0","data":{"name":"UpdatedV3","nickname":"U3"}}"""

        val updatedPng = PngCardCodec.write(origPng, charaJson = newV2, ccv3Json = newV3)
        val readBack = PngCardCodec.read(updatedPng) as PngCardReadResult.Success
        assertEquals("ccv3", readBack.keyword)
        assertEquals(newV3, readBack.jsonText)

        // Overwrite with V2 only -> old ccv3 must be removed so reading returns new V2
        val v2OnlyPng = PngCardCodec.write(updatedPng, charaJson = newV2, ccv3Json = null)
        val readV2 = PngCardCodec.read(v2OnlyPng) as PngCardReadResult.Success
        assertEquals("chara", readV2.keyword)
        assertEquals(newV2, readV2.jsonText)
    }

    @Test
    fun `tolerates unpadded and line-wrapped Base64 in tEXt chunk`() {
        val json = """{"spec":"chara_card_v2","spec_version":"2.0","data":{"name":"Wrap"}}"""
        val rawB64 = Base64.getEncoder().withoutPadding().encodeToString(json.toByteArray(StandardCharsets.UTF_8))
        val wrappedB64 = rawB64.chunked(16).joinToString("\r\n")
        val png = buildMinimalPng(listOf(buildTextChunk("tEXt", "chara", wrappedB64)))

        val res = PngCardCodec.read(png) as PngCardReadResult.Success
        assertEquals(json, res.jsonText)
    }

    companion object {
        fun buildMinimalPng(
            extraChunks: List<ByteArray>,
            trailingGarbage: ByteArray = ByteArray(0),
        ): ByteArray {
            val out = ByteArrayOutputStream()
            // PNG signature
            out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            // Minimal valid IHDR (1x1 RGBA)
            val ihdrData = byteArrayOf(
                0, 0, 0, 1, // width = 1
                0, 0, 0, 1, // height = 1
                8,          // bit depth
                6,          // color type RGBA
                0, 0, 0,    // compression, filter, interlace
            )
            out.write(buildChunk("IHDR", ihdrData))
            // Minimal IDAT
            val idatData = deflate(byteArrayOf(0, 0, 0, 0, 0))
            out.write(buildChunk("IDAT", idatData))
            for (c in extraChunks) {
                out.write(c)
            }
            out.write(buildChunk("IEND", ByteArray(0)))
            if (trailingGarbage.isNotEmpty()) {
                out.write(trailingGarbage)
            }
            return out.toByteArray()
        }

        fun buildTextChunk(type: String, keyword: String, text: String): ByteArray {
            val kw = keyword.toByteArray(StandardCharsets.ISO_8859_1)
            val tx = text.toByteArray(StandardCharsets.ISO_8859_1)
            val data = ByteArray(kw.size + 1 + tx.size)
            System.arraycopy(kw, 0, data, 0, kw.size)
            data[kw.size] = 0
            System.arraycopy(tx, 0, data, kw.size + 1, tx.size)
            return buildChunk(type, data)
        }

        private fun buildZtxtChunk(keyword: String, rawText: ByteArray): ByteArray {
            val kw = keyword.toByteArray(StandardCharsets.ISO_8859_1)
            val compressed = deflate(rawText)
            val data = ByteArray(kw.size + 2 + compressed.size)
            System.arraycopy(kw, 0, data, 0, kw.size)
            data[kw.size] = 0
            data[kw.size + 1] = 0 // deflate
            System.arraycopy(compressed, 0, data, kw.size + 2, compressed.size)
            return buildChunk("zTXt", data)
        }

        private fun buildItxtChunk(keyword: String, rawText: ByteArray, compressed: Boolean): ByteArray {
            val kw = keyword.toByteArray(StandardCharsets.ISO_8859_1)
            val payload = if (compressed) deflate(rawText) else rawText
            val out = ByteArrayOutputStream()
            out.write(kw)
            out.write(0)
            out.write(if (compressed) 1 else 0)
            out.write(0) // compression method
            out.write(0) // empty language tag
            out.write(0) // empty translated keyword
            out.write(payload)
            return buildChunk("iTXt", out.toByteArray())
        }

        private fun buildChunk(type: String, data: ByteArray): ByteArray {
            val typeBytes = type.toByteArray(StandardCharsets.US_ASCII)
            val crc = CRC32().apply {
                update(typeBytes)
                update(data)
            }.value.toInt()
            val out = ByteArrayOutputStream(12 + data.size)
            writeInt(out, data.size)
            out.write(typeBytes)
            out.write(data)
            writeInt(out, crc)
            return out.toByteArray()
        }

        private fun writeInt(out: ByteArrayOutputStream, v: Int) {
            out.write((v ushr 24) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }

        private fun deflate(input: ByteArray): ByteArray {
            val deflater = Deflater()
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(1024)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                out.write(buf, 0, n)
            }
            deflater.end()
            return out.toByteArray()
        }
    }
}
