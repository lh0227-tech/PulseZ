package cc.pulsez.app.script

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * 原生 GZIP 编解码与双读工具（0 第三方依赖）。
 *
 * 用于 `script_section.contentBlob` 压缩存储与 v11 明文列 `content` 的兼容读取。
 */
object ScriptSectionContentCodec {

    fun compress(text: String): ByteArray {
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { gzip ->
            gzip.write(text.toByteArray(Charsets.UTF_8))
        }
        return baos.toByteArray()
    }

    fun decompress(blob: ByteArray): String {
        if (blob.isEmpty()) return ""
        GZIPInputStream(ByteArrayInputStream(blob)).use { gzip ->
            return gzip.readBytes().toString(Charsets.UTF_8)
        }
    }

    fun decode(content: String, contentBlob: ByteArray?): String {
        if (contentBlob == null || contentBlob.isEmpty()) return content
        return try {
            decompress(contentBlob)
        } catch (_: IOException) {
            content
        }
    }
}
