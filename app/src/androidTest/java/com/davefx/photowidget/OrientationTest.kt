package com.davefx.photowidget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.RemoteViews
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.davefx.photowidget.TestUtil.ID
import com.davefx.photowidget.TestUtil.ctx
import com.davefx.photowidget.TestUtil.tree
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/**
 * Tablets turn their home screen, and the launcher doesn't tell the widget. A photo cropped for
 * one orientation and shown in the other was hugely zoomed in.
 */
@RunWith(AndroidJUnit4::class)
class OrientationTest {
    /** A widget that is tall in portrait and wide in landscape. */
    private val options = Bundle().apply {
        putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 200)
        putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 400)
        putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 150)
        putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 350)
    }
    private val crop = WidgetConfig(folders = setOf(tree.toString()), intervalSeconds = 30, fit = WidgetConfig.FIT_CROP)
    private lateinit var f: SlideshowService.Factory

    private val tablet get() = ctx.resources.configuration.smallestScreenWidthDp >= 600
    private val density get() = ctx.resources.displayMetrics.density

    @Before fun setUp() {
        Renderer.options = { _, _ -> options }
        f = SlideshowService.Factory(ctx, ID).also { it.onCreate() }
    }

    @After fun clean() {
        f.onDestroy()
        Renderer.options = Renderer.realOptions
        Scheduler.cancel(ctx, ID)
        Store.delete(ctx, ID)
    }

    private fun load(cfg: WidgetConfig) {
        Store.save(ctx, ID, cfg)
        f.onDataSetChanged()
    }

    private fun context(orientation: Int): Context =
        ctx.createConfigurationContext(Configuration(ctx.resources.configuration).apply { this.orientation = orientation })

    /** The photo the launcher shows for [rv] when its home screen is in [orientation]. */
    private fun shown(rv: RemoteViews, orientation: Int): Bitmap {
        var bmp: Bitmap? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val c = context(orientation)
            val img = rv.apply(c, FrameLayout(c)).findViewById<ImageView>(R.id.item_photo)
            bmp = (img.drawable as BitmapDrawable).bitmap
        }
        return bmp!!
    }

    /** [rv] laid out at [w]×[h] px, as the launcher draws it. */
    private fun <T> laidOut(rv: RemoteViews, w: Int, h: Int, block: (View) -> T): T {
        var res: T? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val parent = FrameLayout(ctx)
            val v = rv.apply(ctx, parent)
            parent.addView(v, ViewGroup.LayoutParams(w, h))
            parent.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
            )
            parent.layout(0, 0, w, h)
            res = block(v)
        }
        return res!!
    }

    /** Fraction of the photo's width and height the ImageView shows. */
    private fun visible(img: ImageView): Pair<Float, Float> {
        val bmp = (img.drawable as BitmapDrawable).bitmap
        val m = FloatArray(9).also { img.imageMatrix.getValues(it) }
        val s = m[Matrix.MSCALE_X]
        val vw = img.width - img.paddingLeft - img.paddingRight
        val vh = img.height - img.paddingTop - img.paddingBottom
        return (vw / s / bmp.width) to (vh / s / bmp.height)
    }

    private fun Bitmap.tall() = height > width
    private fun Bitmap.wide() = width > height
    private fun near(a: Float, b: Float, tol: Float = 0.03f) = abs(a - b) <= tol

    @Test fun regionServesEveryWidgetSize() {
        // 4000×3000 photo. Portrait 300×500 shows a centred 1800×3000; landscape 500×300 a 4000×2400.
        val (r, scale) = Renderer.anyRegion(4000, 3000, listOf(300 to 500, 500 to 300))
        assertEquals(0f, r.left); assertEquals(0f, r.top); assertEquals(4000f, r.width()); assertEquals(3000f, r.height())
        assertTrue("$scale", near(scale, 300f / 1800))
        // A single size: exactly its own centred crop.
        val (one, s1) = Renderer.anyRegion(4000, 3000, listOf(300 to 500))
        assertEquals(1100f, one.left); assertEquals(1800f, one.width()); assertEquals(3000f, one.height())
        assertTrue(near(s1, 300f / 1800))
        // Never upscaled.
        assertEquals(1f, Renderer.anyRegion(300, 200, listOf(1000 to 1000)).second)
    }

    /**
     * Android 15+ tablets, cropped and centred: one photo, cropped by the widget as it draws. In
     * each orientation the widget must show exactly the part it would show with its own photo.
     */
    @Test fun tabletOnAndroid15ShowsTheRightPartInBothOrientations() {
        assumeTrue(tablet && PhotoWindow.enabled)
        load(crop.copy(photos = setOf(TestUtil.photo("root/sub/c_4000x3000.jpg").toString()), folders = emptySet(), cornerDp = 0))
        val rv = f.getViewAt(0)
        assertEquals(R.layout.widget_item_any, rv.layoutId)
        val (pw, ph) = Renderer.targetSize(ctx, ID, portrait = true)
        val (lw, lh) = Renderer.targetSize(ctx, ID, portrait = false)
        // Portrait (pw×ph): the centred part with its shape spans the whole height.
        val p = laidOut(rv, pw, ph) { visible(it.findViewById(R.id.item_photo)) }
        val expectedPw = (3000f * pw / ph) / 4000f
        assertTrue("portrait $p, expected width $expectedPw", near(p.first, expectedPw) && near(p.second, 1f))
        // Landscape (lw×lh): the whole width, and the height that shape leaves.
        val l = laidOut(rv, lw, lh) { visible(it.findViewById(R.id.item_photo)) }
        val expectedLh = (4000f * lh / lw) / 3000f
        assertTrue("landscape $l, expected height $expectedLh", near(l.first, 1f) && near(l.second, expectedLh))
    }

    @Test fun tabletOnAndroid15DrawsCornersAndFrameInTheLayout() {
        assumeTrue(tablet && PhotoWindow.enabled)
        load(crop.copy(cornerDp = 16, borderDp = 4, borderColor = Color.RED))
        val (pw, ph) = Renderer.targetSize(ctx, ID, portrait = true)
        laidOut(f.getViewAt(0), pw, ph) { v ->
            val frame = v.findViewById<View>(R.id.item_frame)
            val img = v.findViewById<ImageView>(R.id.item_photo)
            assertEquals(Color.RED, (frame.background as ColorDrawable).color)
            val margin = img.layoutParams as ViewGroup.MarginLayoutParams
            val px = 4 * density
            val margins = listOf(margin.leftMargin, margin.topMargin, margin.rightMargin, margin.bottomMargin)
            assertTrue("margins $margins", margins.all { abs(it - px) <= 1 })
            fun radius(view: View) = Outline().also { view.outlineProvider.getOutline(view, it) }.radius
            assertTrue(frame.clipToOutline && img.clipToOutline)
            assertTrue("frame ${radius(frame)}", near(radius(frame), 16 * density, 1f))
            assertTrue("photo ${radius(img)}", near(radius(img), 12 * density, 1f))
            // The photo carries no corners or frame of its own: the widget crops it.
            val bmp = (img.drawable as BitmapDrawable).bitmap
            assertEquals(255, Color.alpha(bmp.getPixel(0, 0)))
        }
    }

    /** Other framings can't be centred by the widget: they keep a photo for one orientation. */
    @Test fun tabletOnAndroid15WithAnotherFramingKeepsOneOrientation() {
        assumeTrue(tablet && PhotoWindow.enabled)
        load(crop.copy(anchor = WidgetConfig.ANCHOR_TOP))
        assertEquals(R.layout.widget_item_crop, f.getViewAt(0).layoutId)
    }

    /** Up to Android 14 every photo carries both versions and the launcher picks one as it draws. */
    @Test fun tabletUpToAndroid14CropsEveryPhotoForBothOrientations() {
        assumeTrue(tablet && !PhotoWindow.enabled)
        load(crop)
        for (i in 0 until f.count) {
            val rv = f.getViewAt(i)
            val portrait = shown(rv, Configuration.ORIENTATION_PORTRAIT)
            val landscape = shown(rv, Configuration.ORIENTATION_LANDSCAPE)
            assertTrue("position $i portrait: ${portrait.width}x${portrait.height}", portrait.tall())
            assertTrue("position $i landscape: ${landscape.width}x${landscape.height}", landscape.wide())
        }
    }

    @Test fun tabletWithTheWholePhotoNeedsOneVersion() {
        assumeTrue(tablet)
        load(crop.copy(fit = WidgetConfig.FIT_WHOLE))
        val rv = f.getViewAt(0)
        assertTrue(shown(rv, Configuration.ORIENTATION_PORTRAIT).sameAs(shown(rv, Configuration.ORIENTATION_LANDSCAPE)))
    }

    @Test fun phoneOnlyCropsForPortrait() {
        assumeFalse(tablet)
        assumeTrue(PhotoWindow.enabled) // up to Android 14 it follows the current orientation
        load(crop)
        val rv = f.getViewAt(0)
        assertEquals(R.layout.widget_item_crop, rv.layoutId)
        assertTrue(shown(rv, Configuration.ORIENTATION_PORTRAIT).tall())
        assertTrue(shown(rv, Configuration.ORIENTATION_LANDSCAPE).tall())
    }

    /** Android 15+ sends the whole window at once: it must fit the system limit. */
    @Test fun windowFitsTheSystemLimit() {
        assumeTrue(PhotoWindow.enabled)
        load(crop)
        val dm = ctx.resources.displayMetrics
        val total = (0 until f.count).sumOf { shown(f.getViewAt(it), Configuration.ORIENTATION_PORTRAIT).allocationByteCount.toLong() }
        assertTrue("$total bytes", total < 6L * dm.widthPixels * dm.heightPixels)
    }

    /**
     * Android 15+ turns the adapter into a RemoteCollectionItems, which refuses items with a
     * layout per orientation: the app crashed on tablets. Every photo must fit in one.
     */
    @Test fun photosFitInARemoteCollectionOnAndroid15() {
        assumeTrue(PhotoWindow.enabled)
        for (cfg in listOf(crop, crop.copy(anchor = WidgetConfig.ANCHOR_TOP), crop.copy(fit = WidgetConfig.FIT_WHOLE))) {
            load(cfg)
            val b = RemoteViews.RemoteCollectionItems.Builder().setViewTypeCount(f.viewTypeCount)
            for (i in 0 until f.count) b.addItem(i.toLong(), f.getViewAt(i))
            b.build()
        }
    }

    @Test fun sizesForBothOrientations() {
        val (pw, ph) = Renderer.targetSize(ctx, ID, portrait = true)
        val (lw, lh) = Renderer.targetSize(ctx, ID, portrait = false)
        assertEquals(Renderer.targetSize(options, density, true), pw to ph)
        assertEquals(Renderer.targetSize(options, density, false), lw to lh)
    }
}
