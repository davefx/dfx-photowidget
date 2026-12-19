package com.davefx.photowidget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.net.Uri
import android.os.Bundle
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Photo decoding and compositing.
 *
 * To save battery and memory:
 *  - Photos are decoded straight to the widget size (the JPEG/HEIF decoder subsamples
 *    without ever loading the 12-50 MP photo at full resolution).
 *  - A photo is never upscaled, and the longer side is capped at MAX_SIDE px.
 *  - Only called when the launcher requests a photo to draw it (home screen visible).
 *  - Corners and frame are painted into the bitmap once: the launcher just shows a static image.
 */
object Renderer {
    private const val MAX_SIDE = 1080

    val realOptions: (Context, Int) -> Bundle = { ctx, id -> AppWidgetManager.getInstance(ctx).getAppWidgetOptions(id) }

    /** The widget's sizes. Tests swap it: a widget can't be placed on the home screen from them. */
    @Volatile var options: (Context, Int) -> Bundle = realOptions

    /** Widget size in pixels for the home screen in portrait or landscape, capped at MAX_SIDE. */
    fun targetSize(ctx: Context, id: Int, portrait: Boolean = homePortrait(ctx)): Pair<Int, Int> =
        targetSize(options(ctx, id), ctx.resources.displayMetrics.density, portrait)

    /** Portrait: min width × max height. Landscape: max width × min height. */
    fun targetSize(o: Bundle, density: Float, portrait: Boolean): Pair<Int, Int> {
        var wDp = o.getInt(if (portrait) AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH else AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH)
        var hDp = o.getInt(if (portrait) AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT else AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT)
        if (wDp <= 0) wDp = 180
        if (hDp <= 0) hDp = 180
        var w = (wDp * density).roundToInt()
        var h = (hDp * density).roundToInt()
        val scale = min(1f, MAX_SIDE.toFloat() / max(w, h))
        w = max(1, (w * scale).roundToInt())
        h = max(1, (h * scale).roundToInt())
        return w to h
    }

    /**
     * Whether the home screen, where the widget is drawn, is in portrait.
     *
     * Up to Android 14 the launcher asks for each photo as it draws it, so the current orientation
     * is the home screen's. Since Android 15 the photos are prepared when an alarm fires, with
     * whatever app is in front: a video watched sideways made them landscape, cropped to a thin
     * strip and then hugely zoomed in on the widget. Phone launchers stay in portrait, so on a
     * phone the current orientation is ignored. Tablets turn their home screen too: there the
     * photos are prepared for both (see [orientations] and [anyOrientation]).
     */
    fun homePortrait(ctx: Context): Boolean {
        val dm = ctx.resources.displayMetrics
        val current = dm.heightPixels >= dm.widthPixels
        if (!PhotoWindow.enabled) return current
        return !homeTurns(ctx) || current
    }

    /** Tablets turn their home screen; phone launchers stay in portrait. */
    fun homeTurns(ctx: Context) = ctx.resources.configuration.smallestScreenWidthDp >= 600

    /**
     * Orientations each photo is prepared for (true = portrait). The launcher doesn't tell the
     * widget when its home screen turns, so up to Android 14, on tablets, a cropped photo goes in
     * both versions and the launcher picks the right one as it draws. Android 15+ refuses that
     * inside a collection: there, see [anyOrientation]. The whole photo fits either way.
     */
    fun orientations(ctx: Context, cfg: WidgetConfig): List<Boolean> =
        if (cfg.crop && homeTurns(ctx) && !PhotoWindow.enabled) listOf(true, false) else listOf(homePortrait(ctx))

    /**
     * Android 15+ tablets, cropped and centred: one photo that serves both orientations, cropped
     * by the widget itself as it draws, to its real size. A version per orientation can't go in a
     * collection, and a widget layout per orientation or per size depends on how each launcher
     * picks it (on Android 16 it often picked the wrong one). Corners and frame are drawn by the
     * layout (see SlideshowService). Other framings can't be centred: they keep one orientation.
     */
    fun anyOrientation(ctx: Context, cfg: WidgetConfig) =
        PhotoWindow.enabled && cfg.crop && cfg.anchor == WidgetConfig.ANCHOR_CENTER && homeTurns(ctx)

    /**
     * Part of an [iw]×[ih] photo that serves widgets of every size in [boxes], centred, and the
     * scale to decode it at. Each size shows the largest centred part with its shape; the region
     * is the union of those parts, and the scale is the one the most demanding size needs (never
     * above 1). The widget crops the region again, centred, to its shape as it draws: it gets
     * exactly its part.
     */
    fun anyRegion(iw: Int, ih: Int, boxes: List<Pair<Int, Int>>): Pair<RectF, Float> {
        var uw = 0f
        var uh = 0f
        var f = 0f
        for ((w, h) in boxes) {
            val target = w.toFloat() / h
            val rw = if (iw.toFloat() / ih > target) ih * target else iw.toFloat()
            val rh = if (iw.toFloat() / ih > target) ih.toFloat() else iw / target
            uw = max(uw, rw); uh = max(uh, rh)
            f = max(f, w / rw)
        }
        val left = (iw - uw) / 2
        val top = (ih - uh) / 2
        return RectF(left, top, left + uw, top + uh) to min(1f, f)
    }

    /**
     * Decodes [uri] for [anyOrientation]: the region of [anyRegion], with no corners or frame,
     * within [maxPixels]. Subsampled and cropped in one pass, like [decode].
     */
    fun decodeAny(ctx: Context, uri: Uri, boxes: List<Pair<Int, Int>>, maxPixels: Int): Bitmap {
        val src = ImageDecoder.createSource(ctx.contentResolver, uri)
        return ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
            val iw = info.size.width
            val ih = info.size.height
            val (r, f0) = anyRegion(iw, ih, boxes)
            var f = f0
            val px = r.width() * f * r.height() * f
            if (px > maxPixels) f *= kotlin.math.sqrt(maxPixels / px)
            val sw = max(1, (iw * f).roundToInt())
            val sh = max(1, (ih * f).roundToInt())
            decoder.setTargetSize(sw, sh)
            val left = (r.left * f).roundToInt().coerceIn(0, sw - 1)
            val top = (r.top * f).roundToInt().coerceIn(0, sh - 1)
            val right = (r.right * f).roundToInt().coerceIn(left + 1, sw)
            val bottom = (r.bottom * f).roundToInt().coerceIn(top + 1, sh)
            if (left > 0 || top > 0 || right < sw || bottom < sh) decoder.crop = Rect(left, top, right, bottom)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.memorySizePolicy = ImageDecoder.MEMORY_POLICY_LOW_RAM
        }
    }

    /**
     * Decodes [uri] for a [w]×[h] px widget: cropped to fill it (with the chosen framing) or
     * whole. The decoder subsamples and crops in one pass, so the full photo is never loaded
     * and no intermediate copies are made. Never upscaled beyond the original.
     */
    fun decode(ctx: Context, uri: Uri, w: Int, h: Int, cfg: WidgetConfig): Bitmap {
        val crop = cfg.fit == WidgetConfig.FIT_CROP
        val (ax, ay) = when (cfg.anchor) {
            WidgetConfig.ANCHOR_TOP -> 0.5f to 0f
            WidgetConfig.ANCHOR_BOTTOM -> 0.5f to 1f
            WidgetConfig.ANCHOR_LEFT -> 0f to 0.5f
            WidgetConfig.ANCHOR_RIGHT -> 1f to 0.5f
            else -> 0.5f to 0.5f
        }
        val src = ImageDecoder.createSource(ctx.contentResolver, uri)
        return ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
            val iw = info.size.width.toFloat()
            val ih = info.size.height.toFloat()
            // Visible region of the photo, in original pixels.
            var rw = iw
            var rh = ih
            if (crop) {
                val target = w.toFloat() / h
                if (iw / ih > target) rw = ih * target else rh = iw / target
            }
            val rx = (iw - rw) * ax
            val ry = (ih - rh) * ay
            // Decode scale: cover (crop) or fit (whole), never upscale.
            val f = if (crop) min(1f, max(w / rw, h / rh)) else min(1f, min(w / rw, h / rh))
            val sw = max(1, (iw * f).roundToInt())
            val sh = max(1, (ih * f).roundToInt())
            decoder.setTargetSize(sw, sh)
            if (crop) {
                val left = (rx * f).roundToInt().coerceIn(0, sw - 1)
                val top = (ry * f).roundToInt().coerceIn(0, sh - 1)
                val right = ((rx + rw) * f).roundToInt().coerceIn(left + 1, sw)
                val bottom = ((ry + rh) * f).roundToInt().coerceIn(top + 1, sh)
                if (left > 0 || top > 0 || right < sw || bottom < sh) decoder.crop = Rect(left, top, right, bottom)
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE // hardware bitmaps can't be sent through RemoteViews
            decoder.memorySizePolicy = ImageDecoder.MEMORY_POLICY_LOW_RAM
        }
    }

    /** Applies rounded corners and frame. If there's nothing to apply, returns the same photo. */
    fun frame(ctx: Context, photo: Bitmap, cfg: WidgetConfig, widgetW: Int): Bitmap {
        if (cfg.cornerDp <= 0 && cfg.borderDp <= 0) return photo
        // Scale the dp values to the bitmap's actual size (it may be smaller than the widget).
        val density = ctx.resources.displayMetrics.density
        val reduction = if (cfg.crop) photo.width.toFloat() / widgetW else 1f
        val px = density * min(1f, reduction)
        val radius = cfg.cornerDp * px
        val border = cfg.borderDp * px

        val out = Bitmap.createBitmap(photo.width, photo.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val rect = RectF(0f, 0f, photo.width.toFloat(), photo.height.toFloat())
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            shader = BitmapShader(photo, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
        canvas.drawRoundRect(rect, radius, radius, paint)
        if (border > 0f) {
            val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = border
                color = cfg.borderColor
            }
            val half = border / 2
            rect.inset(half, half)
            val r = max(0f, radius - half)
            canvas.drawRoundRect(rect, r, r, stroke)
        }
        return out
    }
}
