package az.mursal.claudeusage

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

object WidgetRenderer {

    private const val RING_PX = 240
    private const val RING_STROKE_PX = 24f
    private const val TICK_MS = 60_000L
    private const val DIM_ALPHA = 100 // of 255
    private const val USAGE_PAGE = "https://claude.ai/settings/usage"

    fun renderAll(context: Context) {
        val manager = AppWidgetManager.getInstance(context)
        val ids = manager.getAppWidgetIds(ComponentName(context, UsageWidgetProvider::class.java))
        if (ids.isEmpty()) {
            cancelTick(context)
            return
        }
        manager.updateAppWidget(ids, build(context, UsageStore(context).snapshot()))
        scheduleTick(context)
    }

    private fun build(context: Context, s: Snapshot): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_usage)
        val now = System.currentTimeMillis()

        // L2 sign-in card replaces the rings entirely while signed out or expired; tap opens login.
        val needsLogin = s.status == Status.SIGNED_OUT || s.status == Status.AUTH_EXPIRED
        views.setOnClickPendingIntent(
            R.id.widget_root,
            if (needsLogin) loginIntent(context) else refreshIntent(context),
        )
        if (needsLogin) {
            views.setViewVisibility(R.id.content, View.GONE)
            views.setViewVisibility(R.id.signin_panel, View.VISIBLE)
            views.setTextViewText(
                R.id.signin_title,
                context.getString(
                    if (s.status == Status.AUTH_EXPIRED) R.string.signin_title_expired else R.string.signin_title
                ),
            )
            return views
        }
        views.setViewVisibility(R.id.signin_panel, View.GONE)
        views.setViewVisibility(R.id.content, View.VISIBLE)

        // While refreshing, keep the last numbers visible but dimmed, plus a spinner row.
        val loading = s.refreshing
        bindRing(context, views, s.fiveHour, R.id.five_ring, R.id.five_pct, R.id.five_reset, now, loading)
        bindRing(context, views, s.weekly, R.id.week_ring, R.id.week_pct, R.id.week_reset, now, loading)

        bindDevice(context, views, s.device, now, loading)

        val statusText = if (s.status == Status.ERROR) s.errorMessage else null

        val resets = s.resets
        views.setViewVisibility(R.id.loading_row, if (loading) View.VISIBLE else View.GONE)
        if (loading) {
            views.setViewVisibility(R.id.status, View.GONE)
            views.setViewVisibility(R.id.resets_row, View.GONE)
        } else if (statusText != null) {
            views.setTextViewText(R.id.status, statusText)
            views.setViewVisibility(R.id.status, View.VISIBLE)
            views.setViewVisibility(R.id.resets_row, View.GONE)
        } else {
            views.setViewVisibility(R.id.status, View.GONE)
            val count = resets?.count ?: 0
            val available = count > 0
            views.setTextViewText(
                R.id.resets_count,
                when (count) {
                    0 -> context.getString(R.string.no_free_resets)
                    1 -> "1 free reset"
                    else -> "$count free resets"
                },
            )
            val until = resets?.expiresAt?.takeIf { available }?.let { "until ${formatDay(it)}" }
            views.setTextViewText(R.id.resets_until, until ?: "")
            bindResetsColors(context, views, available)
            views.setOnClickPendingIntent(R.id.resets_row, usagePageIntent(context))
            views.setViewVisibility(R.id.resets_row, View.VISIBLE)
        }
        return views
    }

    private fun bindRing(
        context: Context,
        views: RemoteViews,
        window: UsageWindow?,
        ringId: Int,
        pctId: Int,
        resetId: Int,
        now: Long,
        dim: Boolean,
    ) {
        val pct = window?.percent
        views.setTextViewText(pctId, pct?.let { "$it%" } ?: context.getString(R.string.placeholder))
        views.setTextViewText(resetId, resetLabel(window, now))
        // ImageView.setImageAlpha is a safe RemoteViews call on every API level.
        views.setInt(ringId, "setImageAlpha", if (dim) DIM_ALPHA else 255)

        val day = palette(context, night = false)
        val night = palette(context, night = true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Android 12+: hand the launcher both colour sets so it switches instantly with the system theme.
            // The arc is drawn white and tinted (default SRC_IN), so one bitmap serves both themes.
            views.setImageViewBitmap(ringId, ringBitmap(pct, Color.WHITE))
            views.setColorStateList(
                ringId, "setImageTintList",
                ColorStateList.valueOf(day.arc(pct)), ColorStateList.valueOf(night.arc(pct)),
            )
            views.setColorInt(pctId, "setTextColor", withAlpha(day.pctText(pct), dim), withAlpha(night.pctText(pct), dim))
            views.setColorInt(resetId, "setTextColor", withAlpha(day.secondary, dim), withAlpha(night.secondary, dim))
        } else {
            // Older Android: use the theme active right now; the 1-minute tick re-renders after a switch.
            val p = if (isNight(context)) night else day
            views.setImageViewBitmap(ringId, ringBitmap(pct, p.arc(pct)))
            views.setTextColor(pctId, withAlpha(p.pctText(pct), dim))
            views.setTextColor(resetId, withAlpha(p.secondary, dim))
        }
    }

    private fun bindResetsColors(context: Context, views: RemoteViews, available: Boolean) {
        val day = palette(context, night = false)
        val night = palette(context, night = true)
        val iconDay = if (available) day.accent else day.secondary
        val iconNight = if (available) night.accent else night.secondary
        val textDay = if (available) day.primary else day.secondary
        val textNight = if (available) night.primary else night.secondary
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            views.setColorStateList(
                R.id.resets_icon, "setImageTintList",
                ColorStateList.valueOf(iconDay), ColorStateList.valueOf(iconNight),
            )
            views.setColorInt(R.id.resets_count, "setTextColor", textDay, textNight)
        } else {
            val night0 = isNight(context)
            views.setInt(R.id.resets_icon, "setColorFilter", if (night0) iconNight else iconDay)
            views.setTextColor(R.id.resets_count, if (night0) textNight else textDay)
        }
    }

    private fun bindDevice(context: Context, views: RemoteViews, device: DeviceStatus?, now: Long, dim: Boolean) {
        if (device == null) {
            views.setViewVisibility(R.id.device_row, View.GONE)
            return
        }
        views.setViewVisibility(R.id.device_row, View.VISIBLE)
        val label = when {
            device.connected -> "${device.name} · Connected"
            device.lastPingAt != null -> "Not connected since ${formatSince(device.lastPingAt, now)}"
            else -> "Not connected"
        }
        views.setTextViewText(R.id.device_text, label)
        val day = palette(context, night = false)
        val night = palette(context, night = true)
        val dayColor = withAlpha(if (device.connected) day.online else day.secondary, dim)
        val nightColor = withAlpha(if (device.connected) night.online else night.secondary, dim)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            views.setColorStateList(
                R.id.device_icon, "setImageTintList",
                ColorStateList.valueOf(dayColor), ColorStateList.valueOf(nightColor),
            )
            views.setColorInt(R.id.device_text, "setTextColor", dayColor, nightColor)
        } else {
            val color = if (isNight(context)) nightColor else dayColor
            views.setInt(R.id.device_icon, "setColorFilter", color)
            views.setTextColor(R.id.device_text, color)
        }
    }

    private fun formatSince(epochMillis: Long, now: Long): String {
        val zone = ZoneId.systemDefault()
        val at = Instant.ofEpochMilli(epochMillis).atZone(zone)
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val pattern = if (at.toLocalDate() == today) "HH:mm" else "MMM d"
        return DateTimeFormatter.ofPattern(pattern, Locale.getDefault()).format(at)
    }

    private fun withAlpha(color: Int, dim: Boolean): Int =
        if (dim) (color and 0x00FFFFFF) or (DIM_ALPHA shl 24) else color

    /** Colours the renderer applies at runtime, resolved for one theme. */
    private class Palette(
        val accent: Int,
        val warn: Int,
        val critical: Int,
        val primary: Int,
        val secondary: Int,
        val online: Int,
    ) {
        /** null = normal level. */
        private fun level(pct: Int?): Int? = when {
            pct == null -> null
            pct >= 90 -> critical
            pct >= 70 -> warn
            else -> null
        }

        fun arc(pct: Int?): Int = level(pct) ?: accent
        fun pctText(pct: Int?): Int = level(pct) ?: primary
    }

    private fun palette(context: Context, night: Boolean): Palette {
        val config = Configuration(context.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                (if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
        }
        val c = context.createConfigurationContext(config)
        return Palette(
            accent = c.getColor(R.color.accent),
            warn = c.getColor(R.color.level_warn),
            critical = c.getColor(R.color.level_critical),
            primary = c.getColor(R.color.text_primary),
            secondary = c.getColor(R.color.text_secondary),
            online = c.getColor(R.color.device_online),
        )
    }

    private fun isNight(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    /** Arc only; the track is the ring_track drawable underneath, coloured by the launcher. */
    private fun ringBitmap(pct: Int?, color: Int): Bitmap {
        val bmp = Bitmap.createBitmap(RING_PX, RING_PX, Bitmap.Config.ARGB_8888)
        if (pct == null || pct <= 0) return bmp
        val canvas = Canvas(bmp)
        val inset = RING_STROKE_PX / 2f
        val rect = RectF(inset, inset, RING_PX - inset, RING_PX - inset)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = RING_STROKE_PX
            strokeCap = Paint.Cap.ROUND
            this.color = color
        }
        canvas.drawArc(rect, -90f, 360f * pct.coerceAtMost(100) / 100f, false, paint)
        return bmp
    }

    private fun resetLabel(window: UsageWindow?, now: Long): String {
        if (window == null) return ""
        val resetsAt = window.resetsAt ?: return if (window.percent == 0) "not started" else ""
        val remaining = resetsAt - now
        return if (remaining <= 0) "resetting…" else "in ${formatDuration(remaining)}"
    }

    /** Ceil to the minute: "42m", "2h 13m", "4d 3h". */
    internal fun formatDuration(ms: Long): String {
        val totalMin = (ms + 59_999) / 60_000
        val d = totalMin / 1440
        val h = (totalMin % 1440) / 60
        val m = totalMin % 60
        return when {
            d > 0 -> "${d}d ${h}h"
            h > 0 -> "${h}h ${m}m"
            else -> "${m}m"
        }
    }

    private fun formatDay(epochMillis: Long): String =
        DateTimeFormatter.ofPattern("MMM d", Locale.getDefault())
            .format(Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()))

    // --- Minute tick: re-renders countdowns from cache, no network. ---
    // Non-wakeup + inexact: never wakes the phone, simply skipped while the screen is off.

    private fun scheduleTick(context: Context) {
        context.getSystemService(AlarmManager::class.java)
            .set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + TICK_MS, tickIntent(context))
    }

    fun cancelTick(context: Context) {
        context.getSystemService(AlarmManager::class.java).cancel(tickIntent(context))
    }

    private fun tickIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        2,
        Intent(context, UsageWidgetProvider::class.java).setAction(UsageWidgetProvider.ACTION_TICK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun refreshIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        Intent(context, UsageWidgetProvider::class.java).setAction(UsageWidgetProvider.ACTION_REFRESH),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun loginIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        1,
        Intent(context, LoginActivity::class.java)
            .putExtra(LoginActivity.EXTRA_FORCE_LOGIN, true)
            // No CLEAR_TASK: tapping again while a login is in progress resumes it (singleTask)
            // instead of restarting it and losing the email already typed.
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun usagePageIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        3,
        Intent(Intent.ACTION_VIEW, Uri.parse(USAGE_PAGE)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}
