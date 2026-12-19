package com.davefx.photowidget

import android.graphics.Bitmap
import android.appwidget.AppWidgetManager
import android.graphics.Color
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.davefx.photowidget.TestUtil.ID
import com.davefx.photowidget.TestUtil.ctx
import com.davefx.photowidget.TestUtil.photo
import com.davefx.photowidget.TestUtil.shell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class RendererTest {
    private val big = photo("root/sub/c_4000x3000.jpg")
    private val small = photo("root/sub/deeper/d_300x200.jpg")

    private val CROP = WidgetConfig(fit = WidgetConfig.FIT_CROP)
    private val WHOLE = WidgetConfig(fit = WidgetConfig.FIT_WHOLE)

    private fun isRed(c: Int) = Color.red(c) > 200 && Color.blue(c) < 60
    private fun isBlue(c: Int) = Color.blue(c) > 200 && Color.red(c) < 60

    @Test fun cropFillsTargetExactly() {
        val b = Renderer.decode(ctx, big, 300, 300, cfg = CROP)
        assertEquals(300, b.width); assertEquals(300, b.height)
        // Centered crop: left half red, right half blue.
        assertTrue(isRed(b.getPixel(10, 150))); assertTrue(isBlue(b.getPixel(290, 150)))
    }

    @Test fun fitKeepsWholePhoto() {
        val b = Renderer.decode(ctx, big, 300, 300, cfg = WHOLE)
        assertEquals(300, b.width); assertEquals(225, b.height)
    }

    @Test fun bigPhotoIsSubsampledNotFullSize() {
        val b = Renderer.decode(ctx, big, 540, 960, cfg = CROP)
        assertTrue("${b.byteCount} bytes", b.byteCount <= 540 * 960 * 4)
    }

    @Test fun neverUpscales() {
        val fit = Renderer.decode(ctx, small, 600, 600, cfg = WHOLE)
        assertEquals(300, fit.width); assertEquals(200, fit.height)
        val crop = Renderer.decode(ctx, small, 600, 600, cfg = CROP)
        assertEquals(200, crop.width); assertEquals(200, crop.height)
    }

    @Test fun softwareBitmapForRemoteViews() {
        val b = Renderer.decode(ctx, big, 200, 200, cfg = CROP)
        assertTrue(b.config != Bitmap.Config.HARDWARE)
    }

    @Test fun noFrameReturnsSameBitmap() {
        val b = Renderer.decode(ctx, big, 200, 200, cfg = CROP)
        assertSame(b, Renderer.frame(ctx, b, WidgetConfig(cornerDp = 0, borderDp = 0), 200))
    }

    @Test fun roundedCornersAreTransparent() {
        val b = Renderer.decode(ctx, big, 300, 300, cfg = CROP)
        val f = Renderer.frame(ctx, b, WidgetConfig(cornerDp = 28, borderDp = 0), 300)
        assertEquals(0, Color.alpha(f.getPixel(0, 0)))
        assertEquals(0, Color.alpha(f.getPixel(299, 299)))
        assertEquals(255, Color.alpha(f.getPixel(150, 150)))
    }

    @Test fun borderIsPaintedWithChosenColor() {
        val b = Renderer.decode(ctx, big, 300, 300, cfg = CROP)
        val f = Renderer.frame(ctx, b, WidgetConfig(cornerDp = 0, borderDp = 8, borderColor = Color.WHITE), 300)
        val px = (8 * ctx.resources.displayMetrics.density / 2).roundToInt()
        val edge = f.getPixel(150, px)
        assertTrue("border: ${Integer.toHexString(edge)}", Color.red(edge) > 230 && Color.green(edge) > 230 && Color.blue(edge) > 230)
        assertTrue(isRed(f.getPixel(100, 150)))
    }

    @Test fun cropAnchorWithoutZoom() {
        // 4:3 photo in a 1:2 widget: cropped horizontally; anchored left, everything is red.
        val b = Renderer.decode(ctx, big, 300, 600, cfg = CROP.copy(anchor = WidgetConfig.ANCHOR_LEFT))
        assertEquals(300, b.width); assertEquals(600, b.height)
        assertTrue(isRed(b.getPixel(5, 300))); assertTrue(isRed(b.getPixel(295, 300)))
    }

    @Test fun cropAnchorRightAndTop() {
        val right = Renderer.decode(ctx, big, 300, 600, cfg = CROP.copy(anchor = WidgetConfig.ANCHOR_RIGHT))
        assertTrue(isBlue(right.getPixel(5, 300))); assertTrue(isBlue(right.getPixel(295, 300)))
        // Landscape photo in a wider landscape widget: cropped vertically; top/bottom must not fail.
        val top = Renderer.decode(ctx, big, 600, 200, cfg = CROP.copy(anchor = WidgetConfig.ANCHOR_TOP))
        assertEquals(600, top.width); assertEquals(200, top.height)
    }

    @Test fun anchorIsIgnoredForWholePhoto() {
        val b = Renderer.decode(ctx, big, 300, 300, cfg = WHOLE.copy(anchor = WidgetConfig.ANCHOR_LEFT))
        assertEquals(300, b.width); assertEquals(225, b.height)
        assertTrue(isRed(b.getPixel(10, 100))); assertTrue(isBlue(b.getPixel(290, 100)))
    }

    @Test fun targetSizeIsCapped() {
        val (w, h) = Renderer.targetSize(ctx, ID) // widget not placed: default size
        assertTrue(w in 1..1080 && h in 1..1080)
    }

    private val options = Bundle().apply {
        putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 150)
        putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 300)
        putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 100)
        putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 250)
    }

    @Test fun sizeFollowsTheHomeScreenOrientation() {
        assertEquals(300 to 500, Renderer.targetSize(options, 2f, portrait = true))
        assertEquals(600 to 200, Renderer.targetSize(options, 2f, portrait = false))
    }

    /** Puts Settings in front, turned sideways, and returns once this process sees it. */
    private fun <T> withALandscapeAppInFront(block: () -> T): T {
        shell("input keyevent KEYCODE_WAKEUP"); shell("wm dismiss-keyguard")
        shell("am start -W -a android.settings.SETTINGS")
        shell("wm user-rotation lock 1")
        try {
            val dm = ctx.resources.displayMetrics
            val until = System.currentTimeMillis() + 10_000
            while (dm.widthPixels < dm.heightPixels && System.currentTimeMillis() < until) Thread.sleep(200)
            assumeTrue("the screen didn't turn", dm.widthPixels > dm.heightPixels)
            return block()
        } finally {
            shell("wm user-rotation free")
            shell("input keyevent KEYCODE_HOME")
        }
    }

    /**
     * Android 15+ prepares the photos when an alarm fires, whatever app is in front. A video
     * watched sideways made them landscape: cropped to a thin strip, then hugely zoomed in on the
     * portrait home screen of a phone.
     */
    @Test fun aLandscapeAppDoesNotTurnThePhotosOnAPhoneOnAndroid15() {
        assumeTrue(PhotoWindow.enabled)
        assumeTrue(ctx.resources.configuration.smallestScreenWidthDp < 600)
        withALandscapeAppInFront { assertTrue(Renderer.homePortrait(ctx)) }
    }

    /** Up to Android 14 the launcher asks for each photo as it draws it: its orientation is the current one. */
    @Test fun upToAndroid14TheCurrentOrientationIsTheHomeScreens() {
        assumeFalse(PhotoWindow.enabled)
        withALandscapeAppInFront { assertFalse(Renderer.homePortrait(ctx)) }
    }
}
