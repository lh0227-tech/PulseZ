package cc.pulsez.app.media

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import kotlin.io.path.createTempDirectory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ThumbnailLuminanceAndAspectRatioTest {

    private val tempDirs = mutableListOf<File>()

    @After
    fun tearDown() {
        ThumbnailCache.evictAll()
        tempDirs.forEach { it.deleteRecursively() }
    }

    private fun newTempFile(name: String): File {
        val dir = createTempDirectory("thumb-test").toFile()
        tempDirs += dir
        return File(dir, name)
    }

    @Test
    fun `analyzeArgbLuminance detects dark images by dark pixel ratio and average luma`() {
        val pureBlack = IntArray(100) { Color.BLACK }
        val pureBlackStats = ThumbnailCache.analyzeArgbLuminance(pureBlack)
        assertTrue(pureBlackStats.isDark)
        assertEquals(1.0f, pureBlackStats.darkRatio, 0.001f)
        assertEquals(0f, pureBlackStats.averageLuminance, 0.001f)

        val pureWhite = IntArray(100) { Color.WHITE }
        val pureWhiteStats = ThumbnailCache.analyzeArgbLuminance(pureWhite)
        assertFalse(pureWhiteStats.isDark)
        assertEquals(0f, pureWhiteStats.darkRatio, 0.001f)
        assertEquals(255f, pureWhiteStats.averageLuminance, 0.01f)

        // 55% pixels are dark gray (luma = 120 < 128), 45% are white -> avg > 115, but darkRatio >= 0.55f => dark.
        val darkMajority = IntArray(100) { idx ->
            if (idx < 55) Color.rgb(120, 120, 120) else Color.WHITE
        }
        val majorityStats = ThumbnailCache.analyzeArgbLuminance(darkMajority)
        assertTrue("暗像素占比 0.55 应判为深色", majorityStats.isDark)
        assertTrue(majorityStats.averageLuminance >= 115f)

        // 40% black (0) + 60% mid-light (180) -> darkRatio = 0.40 < 0.55, avg = 108 < 115 => dark.
        val lowAvg = IntArray(100) { idx ->
            if (idx < 40) Color.BLACK else Color.rgb(180, 180, 180)
        }
        val lowAvgStats = ThumbnailCache.analyzeArgbLuminance(lowAvg)
        assertTrue("平均亮度低于 115 应判为深色", lowAvgStats.isDark)
        assertEquals(0.40f, lowAvgStats.darkRatio, 0.001f)

        // 30% dark + 70% bright -> light.
        val bright = IntArray(100) { idx ->
            if (idx < 30) Color.BLACK else Color.rgb(220, 220, 220)
        }
        assertFalse(ThumbnailCache.analyzeArgbLuminance(bright).isDark)

        // Empty array safely returns light.
        assertFalse(ThumbnailCache.analyzeArgbLuminance(IntArray(0)).isDark)
    }

    @Test
    fun `clampCoverAspectRatio bounds extreme portrait and landscape images`() {
        assertNull(ThumbnailCache.clampCoverAspectRatio(0, 100))
        assertNull(ThumbnailCache.clampCoverAspectRatio(100, -1))
        assertEquals(0.65f, ThumbnailCache.clampCoverAspectRatio(900, 1600)!!, 0.001f)
        assertEquals(1.5f, ThumbnailCache.clampCoverAspectRatio(2100, 900)!!, 0.001f)
        assertEquals(1.0f, ThumbnailCache.clampCoverAspectRatio(1024, 1024)!!, 0.001f)
    }

    @Test
    fun `sampleBackgroundIsDark and load cover work on real image files`() {
        val darkFile = newTempFile("dark.png")
        val darkBmp = Bitmap.createBitmap(120, 240, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(16, 18, 24))
        }
        FileOutputStream(darkFile).use { out ->
            darkBmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        darkBmp.recycle()

        val lightFile = newTempFile("light.png")
        val lightBmp = Bitmap.createBitmap(240, 120, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(245, 244, 240))
        }
        FileOutputStream(lightFile).use { out ->
            lightBmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        lightBmp.recycle()

        assertEquals(true, ThumbnailCache.sampleBackgroundIsDark(darkFile))
        assertEquals(false, ThumbnailCache.sampleBackgroundIsDark(lightFile))
        assertEquals(0.65f, ThumbnailCache.readCoverAspectRatio(darkFile)!!, 0.001f)
        assertEquals(1.5f, ThumbnailCache.readCoverAspectRatio(lightFile)!!, 0.001f)

        val cover = ThumbnailCache.load(darkFile, ThumbnailCache.COVER_EDGE)
        assertNotNull(cover)
        assertEquals(Bitmap.Config.RGB_565, cover!!.config)
    }
}
