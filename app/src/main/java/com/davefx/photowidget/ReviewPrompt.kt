package com.davefx.photowidget

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build

/**
 * Asks for a Google Play review once the widget has been in use for ten days: a small banner on
 * each widget, until it's tapped (it then opens the question), and the same question the next time
 * the app is opened.
 * Plain intent to the Play listing: no Play Core library, no network permission.
 * Only for installs that came from Google Play (the GitHub and F-Droid builds never ask).
 */
object ReviewPrompt {
    const val PLAY_STORE = "com.android.vending"
    const val DAY = 24L * 60 * 60 * 1000
    private const val MIN_AGE = 10 * DAY
    private const val SNOOZE = 30 * DAY
    private const val PREFS = "review"

    /** [done]: rated or "no, thanks", never ask again. [snoozedUntil]: "later". */
    data class State(val done: Boolean = false, val snoozedUntil: Long = 0)

    fun shouldShow(now: Long, installTime: Long, installer: String?, hasWidget: Boolean, state: State) =
        installer == PLAY_STORE && hasWidget && !state.done &&
            now - installTime >= MIN_AGE && now >= state.snoozedUntil

    /** Decision for this device, right now. */
    fun shouldShow(ctx: Context): Boolean {
        val state = load(ctx)
        if (state.done || System.currentTimeMillis() < state.snoozedUntil) return false // cheap checks first
        val installTime = try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).firstInstallTime
        } catch (_: Exception) {
            return false
        }
        val hasWidget = PhotoWidgetProvider.allIds(ctx).any { Store.isConfigured(ctx, it) }
        return shouldShow(System.currentTimeMillis(), installTime, installer(ctx), hasWidget, state)
    }

    fun installer(ctx: Context): String? = try {
        if (Build.VERSION.SDK_INT >= 30) ctx.packageManager.getInstallSourceInfo(ctx.packageName).installingPackageName
        else @Suppress("DEPRECATION") ctx.packageManager.getInstallerPackageName(ctx.packageName)
    } catch (_: Exception) {
        null
    }

    fun storeIntent(ctx: Context): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=${ctx.packageName}"))
            .setPackage(PLAY_STORE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(ctx: Context) = prefs(ctx).let { State(it.getBoolean("done", false), it.getLong("snoozedUntil", 0)) }

    fun later(ctx: Context, now: Long = System.currentTimeMillis()) {
        prefs(ctx).edit().putLong("snoozedUntil", now + SNOOZE).commit()
    }

    // Banner on each widget: added once, and it stays until tapped. Never again on that widget.
    private const val BANNER_ON = 1
    private const val BANNER_TAPPED = 2

    private fun banner(ctx: Context, id: Int) = prefs(ctx).getInt("banner.$id", 0)

    /** The banner still has to be added to this widget (it only takes one full update). */
    fun bannerPending(ctx: Context, id: Int, show: Boolean) = show && banner(ctx, id) == 0

    /** Whether a full update of this widget has to include the banner. */
    fun bannerVisible(ctx: Context, id: Int, show: Boolean) = show && banner(ctx, id) != BANNER_TAPPED

    fun bannerPushed(ctx: Context, id: Int) {
        if (banner(ctx, id) == 0) prefs(ctx).edit().putInt("banner.$id", BANNER_ON).apply()
    }

    fun bannerTapped(ctx: Context, id: Int) {
        prefs(ctx).edit().putInt("banner.$id", BANNER_TAPPED).commit()
    }

    fun bannerUri(id: Int): Uri = Uri.parse("dfxphoto://review/$id")

    /** The widget whose banner opened the app, if that's how it was opened. */
    fun tappedWidget(intent: Intent): Int? = intent.data
        ?.takeIf { it.scheme == "dfxphoto" && it.host == "review" }
        ?.lastPathSegment?.toIntOrNull()

    fun done(ctx: Context) {
        prefs(ctx).edit().putBoolean("done", true).commit()
    }

    fun reset(ctx: Context) {
        prefs(ctx).edit().clear().commit()
    }
}
