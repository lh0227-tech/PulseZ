package cc.pulsez.app.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScriptSectionContentCodecTest {

    @Test
    fun compressAndDecompressRoundTripChineseAndEmoji() {
        val original = "第一幕 · 古钟密室\n\n林晚拿起青铜怀表，表盖内侧刻着一行小字：\"午夜十二点，钟楼见。\"🕰️\n" +
            "雨声渐渐停了，远处的雾气散去。".repeat(30)
        val blob = ScriptSectionContentCodec.compress(original)
        assertTrue("GZIP 压缩重复长文应显著减小体积", blob.size < original.toByteArray(Charsets.UTF_8).size)
        assertEquals(original, ScriptSectionContentCodec.decompress(blob))
        assertEquals(original, ScriptSectionContentCodec.decode(content = "", contentBlob = blob))
    }

    @Test
    fun decodeFallsBackToPlaintextWhenBlobIsNullOrCorrupted() {
        assertEquals(
            "v11 存量明文正文",
            ScriptSectionContentCodec.decode(content = "v11 存量明文正文", contentBlob = null),
        )
        assertEquals(
            "明文兜底",
            ScriptSectionContentCodec.decode(content = "明文兜底", contentBlob = byteArrayOf(1, 2, 3, 4)),
        )
        assertEquals(
            "",
            ScriptSectionContentCodec.decode(content = "", contentBlob = byteArrayOf(0x1f, 0x8b.toByte(), 0x08)),
        )
    }

    @Test
    fun emptyStringAndEmptyBlobHandledSafely() {
        val emptyBlob = ScriptSectionContentCodec.compress("")
        assertEquals("", ScriptSectionContentCodec.decompress(emptyBlob))
        assertEquals("", ScriptSectionContentCodec.decompress(ByteArray(0)))
        assertEquals("fallback", ScriptSectionContentCodec.decode(content = "fallback", contentBlob = ByteArray(0)))
        assertEquals("", ScriptSectionContentCodec.decode(content = "", contentBlob = ByteArray(0)))
    }
}
