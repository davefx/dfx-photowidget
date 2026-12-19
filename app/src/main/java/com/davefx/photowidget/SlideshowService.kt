package com.davefx.photowidget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import android.util.LruCache
import android.widget.RemoteViews
import android.widget.RemoteViewsService

/**
 * Photo provider for the slideshow (short intervals).
 *
 * The launcher animates an AdapterViewFlipper and only requests the next photo when it's time to flip.
 * AdapterViewFlipper stops on its own when the screen is off, on the lock screen, or when another
 * app is in front: no timer, alarm or process of ours is doing any work during that time.
 */
class SlideshowService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory =
        Factory(applicationContext, intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 0))

    /** Visible for tests. */
    internal class Factory(private val ctx: Context, private val id: Int) : RemoteViewsFactory {
        /** Visible for tests. */
        internal var uris: List<String> = emptyList()
            private set
        private var cfg = WidgetConfig()
        /** Android 15+: index position where the window starts (see PhotoWindow). */
        private var start = 0
        private var windowSize = Int.MAX_VALUE
        /** Diagnostics: bitmap bytes handed out since the last onDataSetChanged. */
        private var servedBytes = 0L
        private var served = 0
        private var decoded = 0

        override fun onCreate() {}

        override fun onDataSetChanged() {
            cfg = Store.load(ctx, id)
            // The system may prepare the same widget's photos from two threads at once: only one
            // of them rebuilds the index, and both read the same one.
            val rebuild = synchronized(lock(id)) {
                val st = Store.loadState(ctx, id)
                val now = System.currentTimeMillis()
                // The only time folders are scanned: the launcher is requesting photos.
                val stale = st.indexTime == 0L || now - st.indexTime > PhotoIndex.MAX_AGE_MS || !PhotoIndex.file(ctx, id).exists()
                if (stale) {
                    val size = PhotoIndex.rebuild(ctx, id, cfg)
                    Store.saveState(ctx, id, st.copy(indexTime = now, indexSize = size, position = 0, windowStart = 0))
                    if (size <= 1) Scheduler.cancel(ctx, id)
                }
                uris = PhotoIndex.readAll(ctx, id)
                stale
            }
            if (PhotoWindow.enabled) {
                start = Store.loadState(ctx, id).windowStart.let { if (it in uris.indices) it else 0 }
                windowSize = PhotoWindow.size(ctx, id)
            } else {
                start = 0
                windowSize = Int.MAX_VALUE
            }
            servedBytes = 0; served = 0; decoded = 0
            DiagLog.log(ctx, "dataSetChanged widget=$id rebuilt=$rebuild photos=${uris.size} start=$start count=${getCount()}" +
                if (!PhotoWindow.enabled) "" else if (Renderer.anyOrientation(ctx, cfg)) " photo=any orientation"
                else " photo=" + PhotoWindow.photoSize(ctx, id).let { (w, h) -> "${w}x$h" })
        }

        override fun getCount() = minOf(uris.size, windowSize)

        override fun getViewAt(position: Int): RemoteViews {
            if (position !in 0 until getCount()) return RemoteViews(ctx.packageName, itemLayout())
            val uri = uris[(start + position) % uris.size]
            Log.d("Slideshow", "getViewAt widget=$id pos=$position")
            val versions =
                if (android.os.Build.VERSION.SDK_INT >= 31 && Renderer.anyOrientation(ctx, cfg)) listOf(anyItem(uri, position))
                else Renderer.orientations(ctx, cfg).map { portrait -> item(uri, position, portrait) }
            if (++served == getCount()) {
                val dm = ctx.resources.displayMetrics
                DiagLog.log(ctx, "widget=$id served $served photos ($decoded decoded): ${DiagLog.mb(servedBytes)}" +
                    " of a ${DiagLog.mb(6L * dm.widthPixels * dm.heightPixels)} limit")
            }
            return if (versions.size == 2) RemoteViews(versions[1], versions[0]) else versions[0]
        }

        private fun item(uri: String, position: Int, portrait: Boolean): RemoteViews {
            val (w, h) = PhotoWindow.photoSize(ctx, id, portrait)
            return withPhoto(RemoteViews(ctx.packageName, itemLayout()), uri, position) {
                cached("$id|$uri|$w|$h|${cfg.hashCode()}") {
                    Renderer.frame(ctx, Renderer.decode(ctx, Uri.parse(uri), w, h, cfg), cfg, w)
                }
            }
        }

        /**
         * Android 15+ tablets, cropped and centred (see Renderer.anyOrientation): one photo for
         * both orientations, cropped by the ImageView as it draws, and corners and frame drawn by
         * the layout, so they fit the widget's real shape too.
         */
        @androidx.annotation.RequiresApi(31)
        private fun anyItem(uri: String, position: Int): RemoteViews {
            val boxes = listOf(true, false).map { PhotoWindow.photoSize(ctx, id, it) }
            val views = RemoteViews(ctx.packageName, R.layout.widget_item_any).apply {
                val dip = android.util.TypedValue.COMPLEX_UNIT_DIP
                setViewOutlinePreferredRadius(R.id.item_frame, cfg.cornerDp.toFloat(), dip)
                setViewOutlinePreferredRadius(R.id.item_photo, maxOf(0, cfg.cornerDp - cfg.borderDp).toFloat(), dip)
                setInt(R.id.item_frame, "setBackgroundColor", if (cfg.borderDp > 0) cfg.borderColor else 0)
                for (m in listOf(
                    RemoteViews.MARGIN_LEFT, RemoteViews.MARGIN_TOP, RemoteViews.MARGIN_RIGHT, RemoteViews.MARGIN_BOTTOM,
                )) setViewLayoutMargin(R.id.item_photo, m, cfg.borderDp.toFloat(), dip)
            }
            return withPhoto(views, uri, position) {
                cached("$id|$uri|any|$boxes|${cfg.hashCode()}") {
                    Renderer.decodeAny(ctx, Uri.parse(uri), boxes, PhotoWindow.MAX_PHOTO_BYTES / 4)
                }
            }
        }

        private fun withPhoto(views: RemoteViews, uri: String, position: Int, photo: () -> Bitmap): RemoteViews {
            // Android 15+: on tap, the photo reports its position in the window; if it's the
            // last one, the next window is loaded (see WidgetUpdater).
            if (PhotoWindow.enabled) views.setOnClickFillInIntent(
                R.id.item_photo, Intent().putExtra(WidgetUpdater.EXTRA_SHOWN, position),
            )
            try {
                val bmp = photo()
                views.setImageViewBitmap(R.id.item_photo, bmp)
                servedBytes += bmp.allocationByteCount
            } catch (e: Exception) {
                DiagLog.log(ctx, "widget=$id can't display $uri", e)
            }
            return views
        }

        /**
         * Android 15+ requests the whole window again on every full update (a tap, for
         * example). While the process stays alive, photos already prepared aren't decoded again.
         */
        private fun cached(key: String, decode: () -> Bitmap): Bitmap {
            if (!PhotoWindow.enabled) return decode()
            cache.get(key)?.let { return it }
            Log.d("Slideshow", "decode widget=$id")
            decoded++
            return decode().also { cache.put(key, it) }
        }

        /** Empty view while the photo is being prepared, instead of the "Loading…" text. */
        override fun getLoadingView() = RemoteViews(ctx.packageName, R.layout.widget_item)
        /**
         * The launcher fits the photo to the widget's ACTUAL size on every draw. That way it fills
         * the whole space even if the size the launcher reported to us is approximate or stale.
         */
        private fun itemLayout() = if (cfg.crop) R.layout.widget_item_crop else R.layout.widget_item

        /** widget_item, widget_item_crop and widget_item_any. */
        override fun getViewTypeCount() = 3
        override fun getItemId(position: Int) = position.toLong()
        override fun hasStableIds() = true
        override fun onDestroy() {
            uris = emptyList()
        }
    }

    companion object {
        private val locks = java.util.concurrent.ConcurrentHashMap<Int, Any>()
        private fun lock(id: Int) = locks.getOrPut(id) { Any() }

        /**
         * Holds a full window: up to 0.8 × 1.5 screens (PhotoWindow.size), some 20-26 MB on a big
         * tablet. Allocated only as photos are prepared, freed along with the process.
         */
        private val cache = object : LruCache<String, Bitmap>(32_000_000) {
            override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
        }
    }
}
