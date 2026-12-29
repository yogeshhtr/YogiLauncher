package com.yogi.launcher

import android.app.Activity
import android.app.AlarmManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import android.text.TextUtils
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private fun Context.glanceText(size: Float, bold: Boolean = false): TextView = TextView(this).apply {
    textSize = size
    setTextColor(Color.WHITE)
    setShadowLayer(6f, 0f, 1f, 0x88000000.toInt())
    typeface = android.graphics.Typeface.create(Prefs.typeface(), if (bold) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
    maxLines = 1
    ellipsize = TextUtils.TruncateAt.END
}

/** The phone's calendar (read only, asked the first time you tap a calendar widget). */
object Cal {
    class Ev(val id: Long, val title: String, val begin: Long, val end: Long, val allDay: Boolean)

    fun allowed(ctx: Context): Boolean = Build.VERSION.SDK_INT < 23 ||
        ctx.checkSelfPermission(android.Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    /** Events from now until the end of [days] days from today, soonest first. */
    fun upcoming(ctx: Context, days: Int, max: Int): List<Ev> {
        if (!allowed(ctx)) return emptyList()
        val now = System.currentTimeMillis()
        val endCal = Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, days)
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0)
        }
        val b = CalendarContract.Instances.CONTENT_URI.buildUpon()
        ContentUris.appendId(b, now - 86_400_000L)
        ContentUris.appendId(b, endCal.timeInMillis)
        val out = ArrayList<Ev>()
        try {
            ctx.contentResolver.query(b.build(), arrayOf(CalendarContract.Instances.EVENT_ID, CalendarContract.Instances.TITLE,
                CalendarContract.Instances.BEGIN, CalendarContract.Instances.END, CalendarContract.Instances.ALL_DAY),
                CalendarContract.Instances.VISIBLE + " = 1", null, CalendarContract.Instances.BEGIN + " ASC")?.use { c ->
                val tz = java.util.TimeZone.getDefault()
                while (c.moveToNext()) {
                    val allDay = c.getInt(4) == 1
                    var begin = c.getLong(2)
                    var end = c.getLong(3)
                    // all-day events are stored in UTC: move them to the phone's own day
                    if (allDay) {
                        begin -= tz.getOffset(begin)
                        end -= tz.getOffset(end)
                    }
                    if (end <= now || begin >= endCal.timeInMillis) continue
                    out.add(Ev(c.getLong(0), c.getString(1)?.trim().orEmpty().ifEmpty { "(no title)" }, begin, end, allDay))
                }
            }
        } catch (_: Exception) {
        }
        // timed events that are about to happen first, all-day events after them on the same day
        return out.sortedWith(compareBy<Ev> { dayOf(it.begin.coerceAtLeast(now)) }.thenBy { it.allDay }.thenBy { it.begin }).take(max)
    }

    private fun dayOf(t: Long): Int {
        val c = Calendar.getInstance().apply { timeInMillis = t }
        return c.get(Calendar.YEAR) * 400 + c.get(Calendar.DAY_OF_YEAR)
    }

    /** "Today", "Tomorrow" or "Wed 31 Dec". */
    fun dayName(t: Long): String {
        val now = System.currentTimeMillis()
        val d = dayOf(t.coerceAtLeast(now)) - dayOf(now)
        return when (d) {
            0 -> "Today"
            1 -> "Tomorrow"
            else -> SimpleDateFormat("EEE d MMM", Locale.getDefault()).format(Date(t))
        }
    }

    fun time(ctx: Context, ev: Ev): String =
        if (ev.allDay) "All day" else android.text.format.DateFormat.getTimeFormat(ctx).format(Date(ev.begin))

    fun open(ctx: Context, ev: Ev) {
        val i = Intent(Intent.ACTION_VIEW, ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, ev.id))
            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, ev.begin)
            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, ev.end)
        try {
            ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            openCalendar(ctx)
        }
    }

    fun openCalendar(ctx: Context) {
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("content://com.android.calendar/time/" + System.currentTimeMillis()))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            ctx.toast("No calendar app found")
        }
    }

    /** Taps on a calendar widget before access is allowed ask for it. */
    fun ask(ctx: Context) {
        (ctx as? LauncherActivity)?.askCalendar()
    }
}

/**
 * "At a glance" (Pixel): the date in big letters, then the next event, the next alarm, and the battery
 * while it charges or runs low. Everything is read from the phone, nothing from the internet.
 */
class GlanceWidget(ctx: Context) : LinearLayout(ctx) {
    private val h = Handler(Looper.getMainLooper())
    private val date = ctx.glanceText(22f, true)
    private val info = ctx.glanceText(16f)
    private var next: Cal.Ev? = null
    private var asked = 0L
    private var busy = false

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(ctx.dp(18), ctx.dp(6), ctx.dp(18), ctx.dp(6))
        addView(date)
        addView(info, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(2) })
        date.setOnClickListener { Cal.openCalendar(context) }
        setOnClickListener {
            val ev = next
            when {
                ev != null -> Cal.open(context, ev)
                !Cal.allowed(context) -> Cal.ask(context)
                else -> Cal.openCalendar(context)
            }
        }
        refresh(true)
    }

    /** [force] = read the calendar again; otherwise at most every 5 minutes. */
    fun refresh(force: Boolean = false) {
        show()
        val now = System.currentTimeMillis()
        if (busy || (!force && now - asked < 5 * 60_000L)) return
        asked = now
        busy = true
        Thread {
            val ev = try { Cal.upcoming(context, 2, 1).firstOrNull() } catch (_: Exception) { null }
            h.post {
                busy = false
                next = ev
                show()
            }
        }.start()
    }

    private fun show() {
        date.text = SimpleDateFormat("EEEE, d MMMM", Locale.getDefault()).format(Date())
        val parts = ArrayList<String>()
        val ev = next
        if (ev != null && ev.end > System.currentTimeMillis()) {
            val day = Cal.dayName(ev.begin)
            parts.add("📅 " + (if (day == "Today") "" else "$day ") + Cal.time(context, ev) + " " + ev.title)
        } else if (!Cal.allowed(context)) parts.add("📅 Tap to see your next event")
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.nextAlarmClock?.let {
                val within = it.triggerTime - System.currentTimeMillis() < 24 * 3600_000L
                val f = android.text.format.DateFormat.getTimeFormat(context).format(Date(it.triggerTime))
                parts.add("⏰ " + (if (within) f else SimpleDateFormat("EEE", Locale.getDefault()).format(Date(it.triggerTime)) + " " + f))
            }
        } catch (_: Exception) {
        }
        try {
            val b = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (b != null) {
                val lvl = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val sc = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                val pct = if (lvl >= 0 && sc > 0) lvl * 100 / sc else -1
                val charging = b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
                if (pct >= 0 && charging) parts.add("⚡ $pct%")
                else if (pct in 0..20) parts.add("🪫 $pct%")
            }
        } catch (_: Exception) {
        }
        info.text = if (parts.isEmpty()) "Nothing planned · have a good day" else parts.joinToString("   ·   ")
    }
}

/** Calendar agenda: what's on today and tomorrow, in large easy text. Tap an event to open it. */
class AgendaWidget(ctx: Context, private val rows: Int) : LinearLayout(ctx) {
    private val h = Handler(Looper.getMainLooper())
    private val head = ctx.glanceText(14f, true)
    private val list = LinearLayout(ctx)
    private var asked = 0L
    private var busy = false

    init {
        orientation = VERTICAL
        setPadding(ctx.dp(16), ctx.dp(10), ctx.dp(16), ctx.dp(8))
        head.alpha = 0.85f
        addView(head)
        list.orientation = VERTICAL
        addView(list, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = ctx.dp(4) })
        setOnClickListener { if (Cal.allowed(context)) Cal.openCalendar(context) else Cal.ask(context) }
        refresh(true)
    }

    fun refresh(force: Boolean = false) {
        head.text = "📅  " + SimpleDateFormat("EEEE d MMMM", Locale.getDefault()).format(Date()).uppercase()
        if (!Cal.allowed(context)) {
            list.removeAllViews()
            list.addView(context.glanceText(16f).apply { text = "Tap to show your calendar here"; maxLines = 2 })
            return
        }
        val now = System.currentTimeMillis()
        if (busy || (!force && now - asked < 5 * 60_000L)) return
        asked = now
        busy = true
        val max = (rows * 2).coerceIn(2, 8)
        Thread {
            val evs = try { Cal.upcoming(context, 2, max) } catch (_: Exception) { emptyList() }
            h.post {
                busy = false
                show(evs, max)
            }
        }.start()
    }

    private fun show(evs: List<Cal.Ev>, max: Int) {
        list.removeAllViews()
        if (evs.isEmpty()) {
            list.addView(context.glanceText(16f).apply { text = "Nothing today or tomorrow 🎉" })
            return
        }
        var lastDay = ""
        var lines = 0
        for (ev in evs) {
            val day = Cal.dayName(ev.begin)
            // a small day title before tomorrow's events (today's is the widget's own title)
            if (day != lastDay && !(lastDay.isEmpty() && day == "Today")) {
                if (lines >= max) break
                list.addView(context.glanceText(13f, true).apply { text = day.uppercase(); alpha = 0.7f },
                    LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(4) })
                lines++
            }
            lastDay = day
            if (lines >= max) break
            val r = LinearLayout(context)
            r.gravity = Gravity.CENTER_VERTICAL
            r.setPadding(0, context.dp(3), 0, context.dp(3))
            r.addView(context.glanceText(15f, true).apply { text = Cal.time(context, ev); minWidth = context.dp(78) })
            r.addView(context.glanceText(16f).apply { text = ev.title }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = context.dp(8) })
            r.setOnClickListener { Cal.open(context, ev) }
            list.addView(r, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            lines++
        }
    }
}

/**
 * Shortcuts that other apps pin to the home screen ("Add to home screen" in Chrome, a WhatsApp chat, a contact…).
 * Android opens this screen; we accept the shortcut and put it on the home screen.
 */
class PinActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                val la = getSystemService(LAUNCHER_APPS_SERVICE) as LauncherApps
                val req = la.getPinItemRequest(intent)
                val info = req?.shortcutInfo
                if (req != null && req.requestType == LauncherApps.PinItemRequest.REQUEST_TYPE_SHORTCUT && info != null && req.isValid) {
                    if (req.accept()) {
                        Pins.add(this, info)
                        toast("Added to the home screen")
                    }
                }
            } catch (_: Exception) {
                toast("Couldn't add this shortcut")
            }
        }
        finish()
    }
}

/** Pinned shortcuts on the home screen: their icons are saved once, so the home screen never waits for them. */
object Pins {
    @Volatile var changed = false
    private val icons = HashMap<String, Bitmap?>()

    private fun file(ctx: Context, s: ShortcutItem) =
        File(File(ctx.filesDir, "pins").apply { mkdirs() }, Integer.toHexString((s.pkg + "/" + s.sid + "/" + s.user).hashCode()) + ".png")

    fun add(ctx: Context, info: android.content.pm.ShortcutInfo) {
        if (Build.VERSION.SDK_INT < 26) return
        val um = ctx.getSystemService(Context.USER_SERVICE) as android.os.UserManager
        val item = ShortcutItem(info.`package`, info.id, (info.shortLabel ?: info.longLabel ?: "Shortcut").toString(),
            um.getSerialNumberForUser(info.userHandle))
        try {
            val la = ctx.getSystemService(Context.LAUNCHER_APPS_SERVICE) as LauncherApps
            val d = la.getShortcutIconDrawable(info, ctx.resources.displayMetrics.densityDpi)
            if (d != null) {
                val b = Icons.render(d, 192)
                FileOutputStream(file(ctx, item)).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
                synchronized(icons) { icons[item.pkg + "/" + item.sid + "/" + item.user] = b }
            }
        } catch (_: Exception) {
        }
        if (Home.pages.isEmpty()) Home.load()
        Home.place(item)
        Home.save()
        changed = true
    }

    fun icon(ctx: Context, s: ShortcutItem): Bitmap? = synchronized(icons) {
        val k = s.pkg + "/" + s.sid + "/" + s.user
        if (!icons.containsKey(k)) {
            icons[k] = try { BitmapFactory.decodeFile(file(ctx, s).absolutePath) } catch (_: Exception) { null }
                ?: Apps.list.firstOrNull { it.pkg == s.pkg }?.let { Icons.get(ctx, it) }
        }
        icons[k]
    }

    fun forget(ctx: Context, s: ShortcutItem) {
        try { file(ctx, s).delete() } catch (_: Exception) {}
        synchronized(icons) { icons.remove(s.pkg + "/" + s.sid + "/" + s.user) }
    }

    fun launch(ctx: Context, s: ShortcutItem, from: android.view.View?) {
        if (Build.VERSION.SDK_INT < 25) return
        try {
            val la = ctx.getSystemService(Context.LAUNCHER_APPS_SERVICE) as LauncherApps
            val um = ctx.getSystemService(Context.USER_SERVICE) as android.os.UserManager
            val user = um.getUserForSerialNumber(s.user) ?: android.os.Process.myUserHandle()
            val bounds = from?.let { v ->
                val p = IntArray(2)
                v.getLocationOnScreen(p)
                android.graphics.Rect(p[0], p[1], p[0] + v.width, p[1] + v.height)
            }
            val opts = from?.let { android.app.ActivityOptions.makeClipRevealAnimation(it, 0, 0, it.width, it.height).toBundle() }
            la.startShortcut(s.pkg, s.sid, bounds, opts, user)
        } catch (_: Exception) {
            ctx.toast("This shortcut is not available any more · hold it to remove it")
        }
    }
}
