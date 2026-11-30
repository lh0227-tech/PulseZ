package cc.pulsez.app.importer

import android.graphics.BitmapFactory
import cc.pulsez.app.data.attachments.AttachmentStore
import cc.pulsez.app.media.ImageCompressor
import cc.pulsez.app.media.ImageProcessingException
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID

/**
 * 角色卡封面原图安全校验、压缩与落盘处理器（v0.9.0）。
 *
 * 纪律：
 * 1. 先以 `inJustDecodeBounds = true` 解码尺寸，拦截超大/极端畸形像素炸弹：
 *    单边 <= 4096 px、总像素 <= 16 MP、宽高比 <= 10:1；
 * 2. 压缩为长边 <= 1536 px 的 JPEG（透明通道铺白、EXIF 转正）；
 * 3. 原子写入 `AttachmentStore` 托管目录，路径固定为 `attachments/card_<charId>.jpg`。
 */
object CardImageProcessor {
    const val MAX_EDGE_PX = 4096
    const val MAX_TOTAL_PIXELS = 16_000_000L
    const val MAX_ASPECT_RATIO = 10.0
    const val TARGET_MAX_EDGE_PX = 1536
    const val MAX_COVER_STORE_BYTES = 10L * 1024L * 1024L

    data class SavedCover(
        val attachmentId: String,
        val localPath: String,
        val width: Int,
        val height: Int,
        val sizeBytes: Long,
    )

    data class ImageDimensions(
        val width: Int,
        val height: Int,
    )

    fun validateDimensions(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        val maxSide = maxOf(width, height)
        val minSide = minOf(width, height)
        if (maxSide > MAX_EDGE_PX) return false
        val totalPixels = width.toLong() * height.toLong()
        if (totalPixels > MAX_TOTAL_PIXELS) return false
        val ratio = maxSide.toDouble() / minSide.toDouble()
        return ratio <= MAX_ASPECT_RATIO
    }

    fun inspectDimensions(bytes: ByteArray): ImageDimensions? {
        if (bytes.isEmpty()) return null
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) }
            .onFailure { return null }
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        return ImageDimensions(width = opts.outWidth, height = opts.outHeight)
    }

    /**
     * 校验、压缩并原子保存角色卡封面；尺寸非法或解码失败返回 `null`（不崩溃、不留残余临时文件）。
     */
    fun processAndSave(
        bytes: ByteArray,
        characterId: String,
        attachmentStore: AttachmentStore,
        tempDir: File,
    ): SavedCover? {
        val dims = inspectDimensions(bytes) ?: return null
        if (!validateDimensions(dims.width, dims.height)) return null

        if (!tempDir.isDirectory && !tempDir.mkdirs()) return null
        val tempFile = File(tempDir, "card-cover-${UUID.randomUUID()}.tmp")
        return try {
            tempFile.writeBytes(bytes)
            val compressed = try {
                ImageCompressor(maxEdge = TARGET_MAX_EDGE_PX).compress(tempFile)
            } catch (_: ImageProcessingException) {
                return null
            } catch (_: Throwable) {
                return null
            }
            val attachmentId = "card_$characterId"
            val localPath = attachmentStore.save(
                stream = ByteArrayInputStream(compressed.bytes),
                id = attachmentId,
                ext = "jpg",
                maxBytes = MAX_COVER_STORE_BYTES,
            )
            SavedCover(
                attachmentId = attachmentId,
                localPath = localPath,
                width = compressed.width,
                height = compressed.height,
                sizeBytes = compressed.bytes.size.toLong(),
            )
        } finally {
            runCatching { tempFile.delete() }
        }
    }
}
