package com.yogi.launcher

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Typeface
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Battery level and how long it will last. Android 12+ gives its own prediction; otherwise we learn the drain
 * from how fast the level drops while the phone is unplugged. Nothing is made up: no data → "working it out".
 */
object BatteryInfo {
    class State(val level: Int, val charging: Boolean)

    fun read(ctx: Context): State {
        val b = try { ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) } catch (_: Exception) { null }
        val lvl = b?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val sc = b?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val plugged = (b?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        return State(if (lvl >= 0 && sc > 0) lvl * 100 / sc else -1, plugged)
    }

    /** Called whenever the battery changes: remembers where this unplugged stretch started. */
    fun record(ctx: Context) {
        val s = read(ctx)
        if (s.level < 0) return
        if (s.charging) {
            Store.setInt("be_l0", -1)
            return
        }
        val l0 = Store.int("be_l0", -1)
        if (l0 < 0 || s.level > l0) {
            Store.setInt("be_l0", s.level)
            Store.setStr("be_t0", System.currentTimeMillis().toString())
        }
    }

    /** Milliseconds left, or -1 when not known yet. */
    fun leftMs(ctx: Context): Long {
        val s = read(ctx)
        if (s.charging || s.level < 0) return -1
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
                pm.batteryDischargePrediction?.toMillis()?.let { if (it > 0) return it }
            } catch (_: Throwable) {
            }
        }
        val l0 = Store.int("be_l0", -1)
        val t0 = Store.str("be_t0", "0").toLongOrNull() ?: 0L
        val dropped = l0 - s.level
        val took = System.currentTimeMillis() - t0
        if (l0 < 0 || dropped < 2 || took < 20 * 60_000L) return -1
        return s.level * (took / dropped)
    }

    /** Milliseconds until full while charging (Android 9+), or -1. */
    fun fullInMs(ctx: Context): Long {
        if (Build.VERSION.SDK_INT < 28) return -1
        return try {
            (ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager).computeChargeTimeRemaining()
        } catch (_: Exception) {
            -1
        }
    }

    fun span(ms: Long): String {
        val m = ms / 60_000
        val d = m / (60 * 24)
        val h = (m / 60) % 24
        val mm = m % 60
        return when {
            d > 0 -> "$d d $h h"
            h > 0 -> "$h h $mm min"
            else -> "$mm min"
        }
    }

    /** "About 9 h 20 min left" / "Full in 40 min" / "Working out how long it lasts…" */
    fun estimate(ctx: Context): String {
        val s = read(ctx)
        if (s.charging) {
            val f = fullInMs(ctx)
            return if (s.level >= 100) "Charged" else if (f > 0) "Charging · full in " + span(f) else "Charging"
        }
        val l = leftMs(ctx)
        return if (l > 0) "About " + span(l) + " left" else "Working out how long it lasts…"
    }

    fun saverOn(ctx: Context): Boolean = try {
        (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isPowerSaveMode
    } catch (_: Exception) {
        false
    }
}

/** Apps on the battery saver home, and stopping the others in the background. */
object Saver {
    /** On by default: when battery saver is on, the home screen becomes the saver home. */
    val enabled: Boolean get() = Store.bool("saver_home", true)

    fun apps(): List<AppInfo> {
        val chosen = Store.set("saver_apps")
        if (chosen.isNotEmpty()) return Apps.list.filter { it.key in chosen }
        // until you choose: the dock (phone, messages…) and the first apps of page 1
        val keys = LinkedHashSet<String>()
        for (it in Home.dock) if (it is AppItem) keys.add(it.key)
        Home.pages.firstOrNull()?.forEach { if (it is AppItem && keys.size < 6) keys.add(it.key) }
        return keys.mapNotNull { Apps.get(it) }
    }

    fun choose(ctx: Context, done: () -> Unit) {
        val all = Apps.list.filter { it.profile != Profiles.PRIVATE }
        val now = apps().map { it.key }.toSet()
        val checked = BooleanArray(all.size) { all[it].key in now }
        AlertDialog.Builder(ctx)
            .setTitle("Apps on the battery saver home")
            .setMultiChoiceItems(all.map { it.label }.toTypedArray(), checked) { _, i, on -> checked[i] = on }
            .setPositiveButton("Save") { _, _ ->
                Store.setSet("saver_apps", all.filterIndexed { i, _ -> checked[i] }.map { it.key }.toSet())
                done()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * Stops the other apps' background work (what Android lets a home app do: apps you aren't using are
     * closed; an app can still wake itself for calls or messages). Returns how many apps were stopped.
     */
    fun stopOthers(ctx: Context, keep: Set<String>): Int {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val running = try {
            am.runningAppProcesses?.flatMap { it.pkgList?.toList() ?: emptyList() }?.toSet()
        } catch (_: Exception) {
            null
        }
        var n = 0
        for (pkg in Apps.list.map { it.pkg }.toSet()) {
            if (pkg in keep || pkg == ctx.packageName) continue
            if (running != null && running.size > 1 && pkg !in running) continue
            try {
                am.killBackgroundProcesses(pkg)
                n++
            } catch (_: Exception) {
            }
        }
        return n
    }
}

private val GREY = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })

/**
 * The battery saver home: pure black (no glow on OLED screens), a big clock, the battery and how long it lasts,
 * and only the apps you chose, as big easy rows. Widgets and blur are off while it is shown.
 */
class SaverHome(private val a: LauncherActivity) {
    val view = FrameLayout(a)
    private val col = a.vbox()
    private val time = text(64f, Color.WHITE, Typeface.create("sans-serif-thin", Typeface.NORMAL))
    private val date = text(18f, 0xFFB0B0B5.toInt())
    private val batt = text(34f, 0xFF30D158.toInt(), Typeface.DEFAULT_BOLD)
    private val left = text(18f, Color.WHITE)
    private val stopped = text(13f, 0xFF8E8E93.toInt())
    private val list = a.vbox()
    private var lastStop = 0L

    private fun text(size: Float, color: Int, tf: Typeface = Typeface.DEFAULT) = TextView(a).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(color)
        typeface = tf
    }

    init {
        view.setBackgroundColor(Color.BLACK)
        view.isClickable = true
        val sv = ScrollView(a)
        sv.isVerticalScrollBarEnabled = false
        sv.addView(col)
        view.addView(sv, FrameLayout.LayoutParams(MATCH, MATCH))
        col.gravity = Gravity.CENTER_HORIZONTAL
        val tag = text(13f, 0xFFFFD60A.toInt(), Typeface.DEFAULT_BOLD).apply {
            text = "🔋  BATTERY SAVER"
            letterSpacing = 0.12f
        }
        col.addView(tag.lin(WRAP, WRAP, b = a.dp(8)))
        col.addView(time.lin(WRAP, WRAP))
        col.addView(date.lin(WRAP, WRAP, b = a.dp(18)))
        val bbox = a.vbox()
        bbox.gravity = Gravity.CENTER_HORIZONTAL
        bbox.background = rounded(0xFF111113.toInt(), a.dpf(22f))
        bbox.setPadding(a.dp(18), a.dp(14), a.dp(18), a.dp(14))
        bbox.addView(batt)
        bbox.addView(left.apply { gravity = Gravity.CENTER })
        bbox.setOnClickListener { open(Intent(Intent.ACTION_POWER_USAGE_SUMMARY)) }
        col.addView(bbox.lin(MATCH, WRAP, l = a.dp(20), r = a.dp(20), b = a.dp(18)))
        col.addView(list.lin(MATCH, WRAP, l = a.dp(16), r = a.dp(16)))
        col.addView(stopped.apply { gravity = Gravity.CENTER }.lin(MATCH, WRAP, l = a.dp(20), r = a.dp(20), t = a.dp(10)))
        val buttons = a.vbox()
        buttons.addView(button("✎   Choose apps") { Saver.choose(a) { fill() } })
        buttons.addView(button("🔍   All apps and search") { a.openLibrary(true) })
        buttons.addView(button("🏠   Normal home for now") { a.leaveSaver() })
        buttons.addView(button("⚙   Battery saver settings") {
            open(Intent(if (Build.VERSION.SDK_INT >= 22) android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS else Intent.ACTION_POWER_USAGE_SUMMARY))
        })
        col.addView(buttons.lin(MATCH, WRAP, l = a.dp(16), r = a.dp(16), t = a.dp(14), b = a.dp(30)))
    }

    private fun button(s: String, onClick: () -> Unit): View = text(16f, 0xFFD1D1D6.toInt()).apply {
        text = s
        setPadding(a.dp(18), a.dp(14), a.dp(18), a.dp(14))
        background = a.ripple(0xFF0C0C0E.toInt(), 16f)
        setOnClickListener { onClick() }
    }.lin(MATCH, WRAP, t = a.dp(4))

    private fun open(i: Intent) {
        try { a.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) { a.toast("Not available on this phone") }
    }

    fun applyInsets() {
        col.setPadding(0, a.insetTop + a.dp(28), 0, a.insetBottom + a.dp(8))
    }

    /** Builds the app rows. */
    fun fill() {
        list.removeAllViews()
        val apps = Saver.apps()
        if (apps.isEmpty()) {
            list.addView(text(16f, Color.WHITE).apply { text = "Tap ✎ Choose apps to pick the apps you need"; gravity = Gravity.CENTER })
        }
        for (app in apps) {
            val r = a.hbox()
            r.background = a.ripple(0xFF161618.toInt(), 18f)
            r.setPadding(a.dp(14), a.dp(10), a.dp(14), a.dp(10))
            val iv = ImageView(a)
            iv.colorFilter = GREY
            iv.setImageBitmap(Icons.getAsync(a, app) { iv.setImageBitmap(it) })
            r.addView(iv, LinearLayout.LayoutParams(a.dp(44), a.dp(44)))
            r.addView(text(20f, Color.WHITE).apply {
                text = app.label
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }.lin(0, WRAP, 1f, l = a.dp(16)))
            val n = Badges.count(app.pkg)
            if (n > 0) r.addView(text(15f, Color.WHITE, Typeface.DEFAULT_BOLD).apply {
                text = if (n > 99) "99+" else "$n"
                setPadding(a.dp(9), a.dp(2), a.dp(9), a.dp(2))
                background = rounded(0xFFFF3B30.toInt(), a.dpf(12f))
            })
            r.setOnClickListener { Apps.launch(a, app, iv) }
            r.setOnLongClickListener {
                a.showMenu(iv, app, true)
                true
            }
            list.addView(r.lin(MATCH, WRAP, t = a.dp(5), b = a.dp(5)))
        }
    }

    /** Clock, battery and the time left: once a minute and when you come back. */
    fun refresh() {
        val f = if (android.text.format.DateFormat.is24HourFormat(a)) "HH:mm" else "h:mm"
        time.text = SimpleDateFormat(f, Locale.getDefault()).format(Date())
        date.text = SimpleDateFormat("EEEE, d MMMM", Locale.getDefault()).format(Date())
        val s = BatteryInfo.read(a)
        batt.text = if (s.level >= 0) (if (s.charging) "⚡ " else "") + "${s.level}%" else "—"
        batt.setTextColor(if (s.level in 0..20 && !s.charging) 0xFFFF453A.toInt() else 0xFF30D158.toInt())
        left.text = BatteryInfo.estimate(a)
    }

    /** Stops the other apps in the background (at most every 10 minutes). */
    fun stopOthers() {
        val now = System.currentTimeMillis()
        if (now - lastStop < 10 * 60_000L) return
        lastStop = now
        val keep = Saver.apps().map { it.pkg }.toSet() + setOfNotNull(Apps.list.firstOrNull { it.pkg.contains("dialer") }?.pkg)
        Thread {
            val n = try { Saver.stopOthers(a, keep) } catch (_: Exception) { 0 }
            view.post { stopped.text = if (n > 0) "Stopped $n other apps running in the background" else "" }
        }.start()
    }
}

/**
 * Text mode: a minimal home that looks like a terminal. No icons, only text. Type to find an app,
 * Enter to open it; a few commands (help, ls, battery, calc 2+2, lock, settings, gui).
 */
class TextHome(private val a: LauncherActivity) {
    val view = FrameLayout(a)
    private val col = a.vbox()
    private val head = line("", PROMPT)
    private val clock = line("", Color.WHITE, 30f)
    private val info = line("", DIM)
    private val favs = a.vbox()
    private val out = a.vbox()
    private val input = EditText(a)
    private val sv = ScrollView(a)

    companion object {
        val GREEN = 0xFF8AFFA8.toInt()
        val PROMPT = 0xFFC792EA.toInt()
        val DIM = 0xFF7F8896.toInt()
        val PINK = 0xFFFF79C6.toInt()
        val BG = 0xFF0B0B10.toInt()
    }

    private fun line(s: String, color: Int = GREEN, size: Float = 17f): TextView = TextView(a).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(color)
        typeface = Typeface.MONOSPACE
        setPadding(0, a.dp(3), 0, a.dp(3))
    }

    init {
        view.setBackgroundColor(BG)
        view.isClickable = true
        sv.isVerticalScrollBarEnabled = false
        sv.addView(col)
        view.addView(sv, FrameLayout.LayoutParams(MATCH, MATCH))
        col.setPadding(a.dp(20), 0, a.dp(20), a.dp(40))
        val top = a.hbox()
        top.addView(head.lin(0, WRAP, 1f))
        top.addView(line("[settings]", DIM, 14f).apply { setOnClickListener { a.startActivity(Intent(a, SettingsActivity::class.java)) } })
        col.addView(top)
        col.addView(clock)
        col.addView(info.lin(b = a.dp(10)))
        col.addView(line("── apps ─────────────", DIM, 14f))
        col.addView(favs)
        col.addView(line("──────────────────────", DIM, 14f).lin(b = a.dp(6)))
        val prompt = a.hbox()
        prompt.gravity = Gravity.CENTER_VERTICAL
        prompt.addView(line("$ ", PINK))
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        input.setTextColor(GREEN)
        input.setHintTextColor(0xFF4B5262.toInt())
        input.hint = "type an app or 'help'"
        input.typeface = Typeface.MONOSPACE
        input.background = null
        input.setPadding(0, a.dp(6), 0, a.dp(6))
        input.setSingleLine(true)
        input.imeOptions = EditorInfo.IME_ACTION_GO
        input.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        input.doAfterTextChanged { matches(it?.toString()?.trim() ?: "") }
        input.setOnEditorActionListener { _, id, ev ->
            if (id == EditorInfo.IME_ACTION_GO || ev?.keyCode == KeyEvent.KEYCODE_ENTER) {
                run(input.text.toString().trim())
                true
            } else false
        }
        prompt.addView(input.lin(0, WRAP, 1f))
        col.addView(prompt)
        col.addView(out)
    }

    fun applyInsets() {
        col.setPadding(a.dp(20), a.insetTop + a.dp(16), a.dp(20), a.insetBottom + a.dp(40))
    }

    /** Favourite apps: the dock and page 1, numbered (type the number to open one). */
    private fun favourites(): List<AppInfo> {
        val keys = LinkedHashSet<String>()
        for (it in Home.dock) if (it is AppItem) keys.add(it.key)
        for (p in Home.pages.take(1)) for (it in p) if (it is AppItem) keys.add(it.key)
        return keys.mapNotNull { Apps.get(it) }.take(9)
    }

    private fun appLine(prefix: String, app: AppInfo, color: Int = GREEN): TextView =
        line(prefix + app.label.lowercase(Locale.getDefault()), color).apply {
            val n = Badges.count(app.pkg)
            if (n > 0) text = "$text  ($n new)"
            setOnClickListener { open(app) }
            setOnLongClickListener {
                a.showMenu(this, app, true)
                true
            }
        }

    fun fill() {
        favs.removeAllViews()
        val f = favourites()
        for ((i, app) in f.withIndex()) favs.addView(appLine("[${i + 1}] ", app))
        if (f.isEmpty()) favs.addView(line("(no apps on page 1 · type 'ls')", DIM))
        refresh()
    }

    fun refresh() {
        head.text = "yogi@" + (Build.MODEL ?: "phone").lowercase(Locale.getDefault()).replace(' ', '-') + ":~"
        val tf = if (android.text.format.DateFormat.is24HourFormat(a)) "HH:mm" else "h:mm a"
        clock.text = SimpleDateFormat(tf, Locale.getDefault()).format(Date())
        val s = BatteryInfo.read(a)
        val bars = if (s.level >= 0) "#".repeat(s.level / 10) + "-".repeat(10 - s.level / 10) else "----------"
        info.text = SimpleDateFormat("EEE d MMM yyyy", Locale.getDefault()).format(Date()).lowercase(Locale.getDefault()) +
            "\nbatt [" + bars + "] " + (if (s.level >= 0) "${s.level}%" else "?") + (if (s.charging) " charging" else "")
    }

    fun reset() {
        input.setText("")
        out.removeAllViews()
        a.hideKeyboard(input)
    }

    fun back(): Boolean {
        if (input.text.isEmpty() && out.childCount == 0) return false
        reset()
        return true
    }

    private fun open(app: AppInfo) {
        Apps.launch(a, app, null)
        view.postDelayed({ reset() }, 300)
    }

    private fun find(q: String): List<AppInfo> {
        val ql = q.lowercase(Locale.getDefault())
        val all = Apps.list.filter { it.key !in Prefs.hidden && it.profile != Profiles.PRIVATE }
        val starts = all.filter { it.label.lowercase().startsWith(ql) }
        val words = all.filter { it !in starts && it.label.lowercase().split(' ').any { w -> w.startsWith(ql) } }
        val fuzzy = if (ql.length >= 3) all.filter { it !in starts && it !in words && Fuzzy.close(it.label.lowercase(), ql) } else emptyList()
        return starts + words + fuzzy
    }

    /** As you type: matching apps, a sum, or what a command will do. */
    private fun matches(q: String) {
        out.removeAllViews()
        if (q.isEmpty()) return
        Calc.eval(q.removePrefix("calc ").trim())?.let { out.addView(line("= " + num(it), PINK)) }
        if (q.toIntOrNull() in 1..9) favourites().getOrNull(q.toInt() - 1)?.let { out.addView(appLine("→ ", it)) }
        for (app in find(q).take(8)) out.addView(appLine("→ ", app))
    }

    private fun num(v: Double): String =
        if (v == Math.floor(v) && kotlin.math.abs(v) < 1e15) v.toLong().toString() else String.format(Locale.US, "%.6g", v).trimEnd('0').trimEnd('.')

    private fun say(s: String, color: Int = GREEN) = out.addView(line(s, color))

    /** Enter: a command, a number, or the first matching app. */
    private fun run(cmd: String) {
        val c = cmd.lowercase(Locale.getDefault())
        if (c.isEmpty()) return
        when {
            c == "help" || c == "?" -> {
                out.removeAllViews()
                for (h in listOf("<name>     open an app (tap a line too)", "1 … 9      open a favourite", "ls         every app",
                    "battery    level and time left", "calc 2+2   a sum (or just 2+2)", "time       the date and time",
                    "lock       lock the phone", "search x   search the web", "library    the App Library",
                    "settings   launcher settings", "gui        back to the normal home", "clear      clear this")) say(h)
            }
            c == "ls" || c == "apps" -> {
                out.removeAllViews()
                for (app in Apps.list.filter { it.key !in Prefs.hidden && it.profile != Profiles.PRIVATE }) out.addView(appLine("  ", app))
            }
            c == "clear" || c == "cls" -> reset()
            c == "battery" || c == "batt" -> {
                out.removeAllViews()
                val s = BatteryInfo.read(a)
                say("battery " + (if (s.level >= 0) "${s.level}%" else "?") + (if (s.charging) " · charging" else ""))
                say(BatteryInfo.estimate(a).lowercase(Locale.getDefault()))
            }
            c == "time" || c == "date" -> {
                out.removeAllViews()
                say(SimpleDateFormat("EEEE d MMMM yyyy · HH:mm", Locale.getDefault()).format(Date()))
            }
            c == "lock" -> a.lockNow()
            c == "library" || c == "lib" -> a.openLibrary(false)
            c == "settings" -> a.startActivity(Intent(a, SettingsActivity::class.java))
            c == "gui" || c == "exit" || c == "normal" -> {
                Store.setInt("home_style", 0)
                a.updateMode()
                a.toast("Back to the normal home · Settings → Battery saver & text mode")
            }
            c.startsWith("search ") -> {
                try {
                    a.startActivity(Intent(Intent.ACTION_WEB_SEARCH).putExtra(android.app.SearchManager.QUERY, cmd.substring(7))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    reset()
                } catch (_: Exception) {
                    say("no app can search the web", PINK)
                }
            }
            c.toIntOrNull() in 1..9 -> favourites().getOrNull(c.toInt() - 1)?.let { open(it) } ?: say("no app at ${c}", PINK)
            Calc.eval(c.removePrefix("calc ").trim()) != null -> Unit   // the answer is already shown
            else -> {
                val f = find(cmd)
                if (f.isNotEmpty()) open(f[0]) else {
                    out.removeAllViews()
                    say("not found: $cmd", PINK)
                    say("try 'help', or 'search $cmd'", DIM)
                }
            }
        }
    }
}
