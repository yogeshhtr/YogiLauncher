package com.yogi.launcher

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import java.util.Calendar

private fun Context.whiteText(size: Float, bold: Boolean = false): TextView = TextView(this).apply {
    textSize = size
    setTextColor(Color.WHITE)
    setShadowLayer(6f, 0f, 1f, 0x66000000)
    typeface = Prefs.typeface()
    paint.isFakeBoldText = bold
}

/** A sticky note on the home screen. Tap to write. */
class NoteWidget(ctx: Context, private val id: Long) : LinearLayout(ctx) {
    private val text = ctx.whiteText(16f)

    init {
        orientation = VERTICAL
        setPadding(ctx.dp(14), ctx.dp(10), ctx.dp(14), ctx.dp(10))
        addView(ctx.whiteText(12f, true).apply { this.text = "📝 NOTE"; alpha = 0.75f })
        text.ellipsize = TextUtils.TruncateAt.END
        addView(text, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = ctx.dp(4) })
        setOnClickListener { edit() }
        show()
    }

    private val key get() = "note_$id"

    private fun show() {
        val s = Store.str(key)
        text.text = s.ifEmpty { "Tap to write a note…" }
        text.alpha = if (s.isEmpty()) 0.6f else 1f
        post { text.maxLines = (text.height / text.lineHeight.coerceAtLeast(1)).coerceAtLeast(1) }
    }

    private fun edit() {
        val box = context.textArea("Shopping list, a number, a reminder…", Store.str(key), 6)
        AlertDialog.Builder(context)
            .setTitle("📝 Note")
            .setView(context.padded(box))
            .setPositiveButton("Save") { _, _ ->
                Store.setStr(key, box.text.toString().trim())
                show()
            }
            .setNeutralButton("Clear") { _, _ ->
                Store.setStr(key, "")
                show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}

/** Today's screen time and the apps that took most of it (needs "usage access", asked on tap). */
class ScreenTimeWidget(ctx: Context, private val rows: Int) : LinearLayout(ctx) {
    private val h = Handler(Looper.getMainLooper())
    private val total = ctx.whiteText(26f, true)
    private val sub = ctx.whiteText(12f)
    private val list = LinearLayout(ctx)
    private var busy = false

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(ctx.dp(14), ctx.dp(8), ctx.dp(14), ctx.dp(8))
        addView(ctx.whiteText(12f, true).apply { text = "⏳ SCREEN TIME TODAY"; alpha = 0.75f })
        addView(total)
        addView(sub)
        list.orientation = VERTICAL
        addView(list, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(4) })
        setOnClickListener { open() }
        refresh()
    }

    fun refresh() {
        if (!allowed(context)) {
            total.text = "Tap to turn on"
            sub.text = "Allow usage access for Yogi Launcher"
            list.removeAllViews()
            return
        }
        if (busy) return
        busy = true
        Thread {
            val r = try { today(context) } catch (_: Exception) { emptyList() }
            h.post {
                busy = false
                show(r)
            }
        }.start()
    }

    private fun show(r: List<Pair<String, Long>>) {
        val sum = r.sumOf { it.second }
        total.text = fmt(sum)
        sub.text = if (r.isEmpty()) "No apps used yet today" else "${r.size} apps"
        list.removeAllViews()
        val n = if (rows >= 2) 3 else 0
        for ((pkg, ms) in r.take(n)) {
            val row = LinearLayout(context)
            row.gravity = Gravity.CENTER_VERTICAL
            val app = Apps.forPackage(pkg)
            val ic = ImageView(context)
            app?.let { ic.setImageBitmap(Icons.getAsync(context, it) { b -> ic.setImageBitmap(b) }) }
            row.addView(ic, LayoutParams(context.dp(20), context.dp(20)))
            row.addView(context.whiteText(13f).apply {
                text = app?.label ?: pkg
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = context.dp(8) })
            row.addView(context.whiteText(13f, true).apply { text = fmt(ms) })
            list.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(3) })
        }
    }

    private fun open() {
        val i = if (!allowed(context)) {
            context.toast("Find Yogi Launcher and allow it")
            Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
        } else Intent().setClassName("com.google.android.apps.wellbeing", "com.google.android.apps.wellbeing.settings.TopLevelSettingsActivity")
        try {
            context.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            try {
                context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        fun allowed(ctx: Context): Boolean = try {
            val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            @Suppress("DEPRECATION")
            val mode = if (Build.VERSION.SDK_INT >= 29) ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
            else ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Exception) {
            false
        }

        fun fmt(ms: Long): String {
            val m = ms / 60000
            return when {
                m < 1 -> "0 m"
                m < 60 -> "$m m"
                else -> "${m / 60} h ${m % 60} m"
            }
        }

        /** time each app was on screen since midnight, most first (the home screen itself is not counted) */
        fun today(ctx: Context): List<Pair<String, Long>> {
            val um = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val c = Calendar.getInstance()
            c.set(Calendar.HOUR_OF_DAY, 0)
            c.set(Calendar.MINUTE, 0)
            c.set(Calendar.SECOND, 0)
            c.set(Calendar.MILLISECOND, 0)
            val start = c.timeInMillis
            val now = System.currentTimeMillis()
            val ev = um.queryEvents(start, now)
            val e = UsageEvents.Event()
            val since = HashMap<String, Long>()
            val sum = HashMap<String, Long>()
            while (ev.hasNextEvent()) {
                ev.getNextEvent(e)
                val pkg = e.packageName ?: continue
                @Suppress("DEPRECATION")
                when (e.eventType) {
                    UsageEvents.Event.MOVE_TO_FOREGROUND -> since[pkg] = e.timeStamp
                    UsageEvents.Event.MOVE_TO_BACKGROUND -> {
                        val s = since.remove(pkg) ?: continue
                        sum[pkg] = (sum[pkg] ?: 0L) + (e.timeStamp - s)
                    }
                    else -> if (Build.VERSION.SDK_INT >= 28 && e.eventType == UsageEvents.Event.SCREEN_NON_INTERACTIVE) {
                        // screen off: close everything that was open
                        for ((p, s) in since) sum[p] = (sum[p] ?: 0L) + (e.timeStamp - s)
                        since.clear()
                    }
                }
            }
            for ((p, s) in since) sum[p] = (sum[p] ?: 0L) + (now - s)
            val skip = setOf(ctx.packageName, "com.android.systemui")
            return sum.filter { it.key !in skip && it.value >= 30_000 }.toList().sortedByDescending { it.second }
        }
    }
}

/** Typo-friendly matching for app search: "whtsap" finds WhatsApp, "yotube" finds YouTube. */
object Fuzzy {
    /** true when q is close to the start of the name or of one of its words */
    fun close(name: String, q: String): Boolean = Core.fuzzy(name, q)

    fun closeKotlin(name: String, q: String): Boolean {
        if (q.length < 3) return false
        val words = listOf(name) + name.split(' ', '-', '.', '_').filter { it.length >= 3 }
        val max = if (q.length >= 7) 2 else 1
        for (w in words) {
            // compare with the same length of the word (and one more / less, for a missing or extra letter)
            for (len in (q.length - 1)..(q.length + 1)) {
                if (len < 2 || len > w.length) continue
                if (dist(w.substring(0, len), q, max) <= max) return true
            }
        }
        return false
    }

    /** edit distance, stops early above max */
    private fun dist(a: String, b: String, max: Int): Int {
        if (kotlin.math.abs(a.length - b.length) > max) return max + 1
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            var best = cur[0]
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
                if (cur[j] < best) best = cur[j]
            }
            if (best > max) return max + 1
            val t = prev; prev = cur; cur = t
        }
        return prev[b.length]
    }
}
