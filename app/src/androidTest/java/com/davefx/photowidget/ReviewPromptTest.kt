package com.davefx.photowidget

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.davefx.photowidget.ReviewPrompt.DAY
import com.davefx.photowidget.TestUtil.ID
import com.davefx.photowidget.TestUtil.ctx
import android.view.View
import android.widget.FrameLayout
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReviewPromptTest {
    private val installed = 1_000_000_000_000L
    private val later = installed + 11 * DAY

    @Before @After fun clean() {
        ReviewPrompt.reset(ctx)
        Store.delete(ctx, ID)
    }

    private fun show(
        now: Long = later, installer: String? = ReviewPrompt.PLAY_STORE, widgets: Boolean = true,
        state: ReviewPrompt.State = ReviewPrompt.State(),
    ) = ReviewPrompt.shouldShow(now, installed, installer, widgets, state)

    @Test fun showsAfterTenDaysWithAWidgetWhenInstalledFromPlay() = assertTrue(show())

    @Test fun notDuringTheFirstTenDays() {
        assertFalse(show(now = installed + 9 * DAY))
        assertTrue(show(now = installed + 10 * DAY))
    }

    @Test fun onlyWhenInstalledFromPlay() {
        // GitHub APK, F-Droid, adb: there's no Play listing to send the user to.
        assertFalse(show(installer = null))
        assertFalse(show(installer = "org.fdroid.fdroid"))
        assertFalse(show(installer = "com.google.android.packageinstaller"))
    }

    @Test fun notWithoutAConfiguredWidget() = assertFalse(show(widgets = false))

    @Test fun neverAgainOnceDismissedOrRated() =
        assertFalse(show(state = ReviewPrompt.State(done = true)))

    @Test fun laterWaitsAMonth() {
        val s = ReviewPrompt.State(snoozedUntil = later + 30 * DAY)
        assertFalse(show(now = later + 29 * DAY, state = s))
        assertTrue(show(now = later + 30 * DAY, state = s))
    }

    @Test fun answersAreStored() {
        assertEquals(ReviewPrompt.State(), ReviewPrompt.load(ctx))
        ReviewPrompt.later(ctx, later)
        assertEquals(ReviewPrompt.State(snoozedUntil = later + 30 * DAY), ReviewPrompt.load(ctx))
        ReviewPrompt.done(ctx)
        assertTrue(ReviewPrompt.load(ctx).done)
    }

    @Test fun storeIntentOpensThisAppInPlay() {
        val i = ReviewPrompt.storeIntent(ctx)
        assertEquals(Intent.ACTION_VIEW, i.action)
        assertEquals("market://details?id=${ctx.packageName}", i.dataString)
        assertEquals(ReviewPrompt.PLAY_STORE, i.`package`)
    }

    @Test fun cardTextsExistInBothLanguages() {
        for (id in listOf(R.string.review_title, R.string.review_text, R.string.review_rate,
                          R.string.review_later, R.string.review_never)) {
            assertTrue(ctx.getString(id).isNotBlank())
        }
    }

    @Test fun bannerShowsOncePerWidgetUntilTapped() {
        assertTrue(ReviewPrompt.bannerPending(ctx, ID, show = true))
        assertFalse(ReviewPrompt.bannerPending(ctx, ID, show = false))
        ReviewPrompt.bannerPushed(ctx, ID)
        assertFalse("already on the widget", ReviewPrompt.bannerPending(ctx, ID, show = true))
        assertTrue(ReviewPrompt.bannerVisible(ctx, ID, show = true))
        // "Later" from the app hides it while snoozed, but it hasn't been tapped: it comes back.
        ReviewPrompt.later(ctx, later)
        assertFalse(ReviewPrompt.bannerVisible(ctx, ID, show = false))
        assertTrue(ReviewPrompt.bannerVisible(ctx, ID, show = true))
        // Once tapped, never again on that widget.
        ReviewPrompt.bannerTapped(ctx, ID)
        assertFalse(ReviewPrompt.bannerVisible(ctx, ID, show = true))
        assertFalse(ReviewPrompt.bannerPending(ctx, ID, show = true))
        // Other widgets are not affected.
        assertTrue(ReviewPrompt.bannerPending(ctx, TestUtil.ID2, show = true))
    }

    @Test fun bannerTapCarriesTheWidget() {
        val i = Intent().setData(ReviewPrompt.bannerUri(ID))
        assertEquals(ID, ReviewPrompt.tappedWidget(i))
        assertEquals(null, ReviewPrompt.tappedWidget(Intent()))
        assertEquals(null, ReviewPrompt.tappedWidget(Intent().setData(android.net.Uri.parse("dfxphoto://config/5"))))
    }

    @Test fun bannerSaysItOnlyShowsOnce() {
        // Second line of the banner: "I'll only ask once" / "Solo te lo pido una vez".
        assertTrue(ctx.getString(R.string.review_banner).contains("\n"))
    }

    @Test fun everySlideshowLayoutHasAHiddenBanner() {
        for (layout in listOf(R.layout.widget_slideshow_manual, R.layout.widget_slideshow_30,
                              R.layout.widget_slideshow_60, R.layout.widget_slideshow_120,
                              R.layout.widget_slideshow_300)) {
            val v = android.view.LayoutInflater.from(ctx).inflate(layout, FrameLayout(ctx), false)
            assertEquals(View.GONE, v.findViewById<View>(R.id.review).visibility)
        }
    }

    @Test fun widgetShowsTheBannerOnlyWhenAsked() {
        val cfg = WidgetConfig(photos = setOf("content://x/doc/1"), intervalSeconds = 0)
        fun visibility(banner: Boolean): Int {
            var vis = -1
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val v = WidgetUpdater.views(ctx, ID, cfg, banner).apply(ctx, FrameLayout(ctx))
                vis = v.findViewById<View>(R.id.review).visibility
            }
            return vis
        }
        assertEquals(View.VISIBLE, visibility(true))
        assertEquals(View.GONE, visibility(false))
    }

    @Test fun bannerTextExists() = assertTrue(ctx.getString(R.string.review_banner).isNotBlank())
}
