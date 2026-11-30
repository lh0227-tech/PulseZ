package cc.pulsez.app.media

import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.File

/**
 * 图片缩略图的内存缓存。
 *
 * 为什么不引 Coil/Glide：图片本来就在 app 私有目录，库的核心价值（网络抓取、磁盘缓存、
 * 请求去重）用不上。
 *
 * 设计：
 * - 磁盘上已有原图/压缩图，**不做磁盘缓存**（纯冗余）；
 * - 内存 `LruCache`，按 Bitmap 字节数计，上限 = maxMemory/8（夹在 4–16MB）；
 * - key = `路径 + mtime + 目标边长`：文件被替换/删除后不会拿到旧图；
 * - 解码在 IO 线程由调用方负责（`suspend` 包装在 Compose `produceState` 里）；
 * - [install] 注册 `onTrimMemory`：系统内存吃紧/页面销毁时 `evictAll()`，避免多图历史 OOM。
 *
 * 失败（文件被清/损坏）返回 null；UI 显示「图片已删除」占位，不阻塞滚动。
 */
object ThumbnailCache {

    /** 两列瀑布流角色封面解码目标边长（落入 `<= 512` 的 `RGB_565` 省内存档位）。 */
    const val COVER_EDGE: Int = 512

    /** 自适应聊天背景明暗采样目标边长。 */
    const val LUMINANCE_EDGE: Int = 64

    internal const val MIN_COVER_ASPECT_RATIO: Float = 0.65f
    internal const val MAX_COVER_ASPECT_RATIO: Float = 1.5f
    internal const val DEFAULT_COVER_ASPECT_RATIO: Float = 0.85f
    internal const val DARK_PIXEL_LUMA_THRESHOLD: Float = 128f
    internal const val DARK_PIXEL_RATIO_THRESHOLD: Float = 0.55f
    internal const val AVG_LUMA_DARK_THRESHOLD: Float = 115f

    internal data class LuminanceStats(
        val darkRatio: Float,
        val averageLuminance: Float,
        val isDark: Boolean,
    )

    private const val MIN_BYTES: Long = 4L * 1024 * 1024
    private const val MAX_BYTES: Long = 16L * 1024 * 1024

    private val cache: LruCache<String, Bitmap> = object : LruCache<String, Bitmap>(capacityBytes()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    @Volatile
    private var installed = false

    /**
     * 注册系统内存回调（幂等）。
     *
     * 生产入口：`PulsezApp.onCreate` 在**进程启动**就调一次——只在首次选图时注册的话，
     * "冷启动后只浏览历史图"的会话
     * 收不到 `onTrimMemory`。只注册回调、不预解码，不拖慢冷启动；
     * `AppContainer.imagePipeline` 懒加载时还会幂等兜底一次（其它入口/测试）。
     */
    fun install(context: Context) {
        if (installed) return
        installed = true
        runCatching {
            context.applicationContext.registerComponentCallbacks(
                object : ComponentCallbacks2 {
                    override fun onTrimMemory(level: Int) {
                        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) evictAll()
                    }

                    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) = Unit

                    override fun onLowMemory() {
                        evictAll()
                    }
                },
            )
        }
    }

    /**
     * 读一张缩略图（同步；调用方保证在 IO 线程）。
     *
     * @param file 本地图片文件（附件私有目录）
     * @param targetEdge 目标长边（缩略图 256 / 大图预览 1280）
     * @return 解码失败/文件不在 → null
     */
    fun load(file: File, targetEdge: Int = ImageMath.THUMBNAIL_EDGE): Bitmap? {
        if (!file.isFile || targetEdge <= 0) return null
        val key = "${file.absolutePath}#${file.lastModified()}#$targetEdge"
        cache.get(key)?.let { if (!it.isRecycled) return it }
        val bitmap = decodeSampled(file, targetEdge) ?: return null
        cache.put(key, bitmap)
        return bitmap
    }

    /**
     * 读取封面图片宽高比并夹在 `[0.65f, 1.5f]` 之间（仅读边界头，不解像素）。
     */
    fun readCoverAspectRatio(file: File): Float? {
        if (!file.isFile) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            clampCoverAspectRatio(bounds.outWidth, bounds.outHeight)
        }.getOrNull()
    }

    /**
     * 采样 64px 缩略图并按感知亮度公式 `Y = 0.299R + 0.587G + 0.114B` 判定背景是否偏暗
     * （调用方保证在 IO 线程执行；临时采样 Bitmap 用完即释放，不进入主缓存）。
     */
    fun sampleBackgroundIsDark(file: File): Boolean? {
        if (!file.isFile) return null
        val bitmap = decodeSampled(file, LUMINANCE_EDGE) ?: return null
        return try {
            val argb = if (bitmap.config == Bitmap.Config.ARGB_8888) {
                bitmap
            } else {
                bitmap.copy(Bitmap.Config.ARGB_8888, false)
            }
            try {
                val source = argb ?: bitmap
                val width = source.width
                val height = source.height
                if (width <= 0 || height <= 0) return null
                val pixels = IntArray(width * height)
                source.getPixels(pixels, 0, width, 0, 0, width, height)
                analyzeArgbLuminance(pixels).isDark
            } finally {
                if (argb != null && argb !== bitmap) argb.recycle()
            }
        } finally {
            bitmap.recycle()
        }
    }

    internal fun clampCoverAspectRatio(width: Int, height: Int): Float? {
        if (width <= 0 || height <= 0) return null
        return (width.toFloat() / height.toFloat()).coerceIn(MIN_COVER_ASPECT_RATIO, MAX_COVER_ASPECT_RATIO)
    }

    internal fun analyzeArgbLuminance(pixels: IntArray): LuminanceStats {
        if (pixels.isEmpty()) {
            return LuminanceStats(darkRatio = 0f, averageLuminance = 255f, isDark = false)
        }
        var darkCount = 0
        var lumaSum = 0.0
        for (pixel in pixels) {
            val r = (pixel ushr 16) and 0xFF
            val g = (pixel ushr 8) and 0xFF
            val b = pixel and 0xFF
            val luma = 0.299f * r + 0.587f * g + 0.114f * b
            if (luma < DARK_PIXEL_LUMA_THRESHOLD) {
                darkCount++
            }
            lumaSum += luma
        }
        val darkRatio = darkCount.toFloat() / pixels.size.toFloat()
        val avgLuma = (lumaSum / pixels.size.toDouble()).toFloat()
        val isDark = darkRatio >= DARK_PIXEL_RATIO_THRESHOLD || avgLuma < AVG_LUMA_DARK_THRESHOLD
        return LuminanceStats(darkRatio = darkRatio, averageLuminance = avgLuma, isDark = isDark)
    }

    /** 清空（页面销毁/内存吃紧时调用；之后再显示会重新解码）。 */
    fun evictAll() {
        runCatching { cache.evictAll() }
    }

    /** 当前缓存占用字节（仅测试/诊断用；不打印路径）。 */
    internal fun sizeBytes(): Int = cache.size()

    private fun decodeSampled(file: File, targetEdge: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val longEdge = maxOf(bounds.outWidth, bounds.outHeight)
        val options = BitmapFactory.Options().apply {
            inSampleSize = ImageMath.thumbnailSampleSize(longEdge, targetEdge)
            // 缩略图用 RGB_565 省内存；点开大图（targetEdge 较大）用 ARGB_8888 保画质。
            inPreferredConfig = if (targetEdge > 512) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
        }
        var bitmap = BitmapFactory.decodeFile(file.absolutePath, options) ?: return null
        val decodedLong = maxOf(bitmap.width, bitmap.height)
        if (decodedLong > targetEdge) {
            val scale = targetEdge.toDouble() / decodedLong
            val width = (bitmap.width * scale).toInt().coerceAtLeast(1)
            val height = (bitmap.height * scale).toInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(bitmap, width, height, true)
            if (scaled !== bitmap) bitmap.recycle()
            bitmap = scaled
        }
        bitmap
    }.getOrNull()

    private fun capacityBytes(): Int {
        val max = Runtime.getRuntime().maxMemory()
        return (max / 8).coerceIn(MIN_BYTES, MAX_BYTES).toInt()
    }
}
