package com.yogi.launcher

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Typeface
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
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
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Battery level and how long it will last. Android 12+ gives its own prediction; otherwise we learn the drain
 * from how fast the level drops while the phone is unplugged. Nothing is made up: no data → "working it out".
 */
object BatteryInfo {
    class State(val level: Int, val charging: Boolean, val tempC: Float)

    fun read(ctx: Context): State {
        val b = try { ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) } catch (_: Exception) { null }
        val lvl = b?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val sc = b?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val plugged = (b?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val t = (b?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1000) ?: -1000) / 10f
        return State(if (lvl >= 0 && sc > 0) lvl * 100 / sc else -1, plugged, t)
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

    /** "About 9 h 20 min left" / "Charging · full in 40 min" / "Working out how long it lasts…" */
    fun estimate(ctx: Context): String {
        val s = read(ctx)
        if (s.charging) {
            val f = fullInMs(ctx)
            return if (s.level >= 100) "Charged" else if (f > 0) "Charging · full in " + span(f) else "Charging"
        }
        val l = leftMs(ctx)
        return if (l > 0) "About " + span(l) + " left" else "Working out how long it lasts…"
    }

    /** "Unplugged 3 h 10 min ago · used 18%" */
    fun sinceUnplugged(ctx: Context): String {
        val s = read(ctx)
        val l0 = Store.int("be_l0", -1)
        val t0 = Store.str("be_t0", "0").toLongOrNull() ?: 0L
        if (s.charging || l0 < 0 || t0 <= 0 || s.level < 0) return ""
        return "Unplugged " + span(System.currentTimeMillis() - t0) + " ago · used ${(l0 - s.level).coerceAtLeast(0)}%"
    }

    fun saverOn(ctx: Context): Boolean = try {
        (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isPowerSaveMode
    } catch (_: Exception) {
        false
    }
}

/**
 * Real savings while the saver home is on, all switched back when it ends (also after a restart):
 * auto-sync off, a 30 s screen timeout and lower brightness (when you allow "Modify system settings"),
 * and with root the other apps can't run in the background at all.
 */
object Saving {
    val active: Boolean get() = Store.bool("sv_on")
    /** lower the brightness while saving (on by default) */
    val dim: Boolean get() = Store.bool("saver_dim", true)

    fun canWriteSystem(ctx: Context): Boolean = Build.VERSION.SDK_INT < 23 || Settings.System.canWrite(ctx)

    fun askWriteSystem(a: Activity) {
        if (Build.VERSION.SDK_INT < 23) return
        a.toast("Allow “Modify system settings” for Yogi Launcher")
        try {
            a.startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + a.packageName)))
        } catch (_: Exception) {
            a.toast("Not available on this phone")
        }
    }

    fun enter(ctx: Context) {
        if (!active) {
            Store.setBool("sv_on", true)
            // 1) auto-sync off (mail, contacts, photos stop syncing until the saver ends)
            try {
                Store.setBool("sv_sync", ContentResolver.getMasterSyncAutomatically())
                ContentResolver.setMasterSyncAutomatically(false)
            } catch (_: Exception) {
            }
        }
        applyScreen(ctx)
    }

    /** Screen timeout and brightness: done when allowed (it may be allowed later, so this runs again on resume). */
    fun applyScreen(ctx: Context) {
        if (!active || Store.bool("sv_screen") || !canWriteSystem(ctx)) return
        try {
            val cr = ctx.contentResolver
            val to = Settings.System.getInt(cr, Settings.System.SCREEN_OFF_TIMEOUT, 60_000)
            val br = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128)
            val mode = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, 0)
            Store.setInt("sv_to", to)
            Store.setInt("sv_br", br)
            Store.setInt("sv_mode", mode)
            Store.setBool("sv_screen", true)
            if (to > 30_000) Settings.System.putInt(cr, Settings.System.SCREEN_OFF_TIMEOUT, 30_000)
            if (dim) {
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, minOf(br, 70))
            }
        } catch (_: Exception) {
        }
    }

    /** Everything back the way it was. */
    fun exit(ctx: Context) {
        if (!active) return
        Store.setBool("sv_on", false)
        try { if (Store.bool("sv_sync", true)) ContentResolver.setMasterSyncAutomatically(true) } catch (_: Exception) {}
        if (Store.bool("sv_screen") && canWriteSystem(ctx)) {
            try {
                val cr = ctx.contentResolver
                Settings.System.putInt(cr, Settings.System.SCREEN_OFF_TIMEOUT, Store.int("sv_to", 60_000))
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, Store.int("sv_br", 128))
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Store.int("sv_mode", 0))
            } catch (_: Exception) {
            }
        }
        Store.setBool("sv_screen", false)
        val blocked = Store.set("sv_blocked")
        if (blocked.isNotEmpty()) {
            Store.setSet("sv_blocked", emptySet())
            Thread { Root.allowBackground(blocked.toList()) }.start()
        }
    }

    fun syncOff(): Boolean = try { !ContentResolver.getMasterSyncAutomatically() } catch (_: Exception) { false }
}

/** Apps on the battery saver home. */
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
}

private val GREY = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })

/**
 * The battery saver home: pure black (pixels off on OLED screens), a big clock, the battery and how long it lasts,
 * only the apps you chose, quick switches, and a list of what is saving power right now.
 */
class SaverHome(private val a: LauncherActivity) {
    val view = FrameLayout(a)
    private val col = a.vbox()
    private val time = text(64f, Color.WHITE, Typeface.create("sans-serif-thin", Typeface.NORMAL))
    private val date = text(18f, 0xFFB0B0B5.toInt())
    private val batt = text(34f, 0xFF30D158.toInt(), Typeface.DEFAULT_BOLD)
    private val left = text(18f, Color.WHITE)
    private val since = text(14f, 0xFF8E8E93.toInt())
    private val list = a.vbox()
    private val saving = a.vbox()
    private var stopNote = ""
    private var stopping = false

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
        col.addView(text(13f, 0xFFFFD60A.toInt(), Typeface.DEFAULT_BOLD).apply {
            text = "🔋  BATTERY SAVER"
            letterSpacing = 0.12f
        }.lin(WRAP, WRAP, b = a.dp(8)))
        col.addView(time.lin(WRAP, WRAP))
        col.addView(date.lin(WRAP, WRAP, b = a.dp(18)))
        val bbox = a.vbox()
        bbox.gravity = Gravity.CENTER_HORIZONTAL
        bbox.background = rounded(0xFF111113.toInt(), a.dpf(22f))
        bbox.setPadding(a.dp(18), a.dp(14), a.dp(18), a.dp(14))
        bbox.addView(batt)
        bbox.addView(left.apply { gravity = Gravity.CENTER })
        bbox.addView(since.apply { gravity = Gravity.CENTER })
        bbox.setOnClickListener { open(Intent(Intent.ACTION_POWER_USAGE_SUMMARY)) }
        col.addView(bbox.lin(MATCH, WRAP, l = a.dp(20), r = a.dp(20), b = a.dp(14)))
        // quick switches (Android only lets you turn these off yourself; one tap opens them)
        val q = a.hbox()
        q.addView(quick("📶", "Wi-Fi") { open(Intent(if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_WIFI else Settings.ACTION_WIFI_SETTINGS)) })
        q.addView(quick("📡", "Data") { open(Intent(if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_INTERNET_CONNECTIVITY else Settings.ACTION_DATA_ROAMING_SETTINGS)) })
        q.addView(quick("🔵", "Bluetooth") { open(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) })
        q.addView(quick("📍", "Location") { open(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) })
        q.addView(quick("🔦", "Torch") { if (!Torch.toggle(a)) a.toast("No torch on this phone") })
        col.addView(q.lin(MATCH, WRAP, l = a.dp(14), r = a.dp(14), b = a.dp(14)))
        col.addView(list.lin(MATCH, WRAP, l = a.dp(16), r = a.dp(16)))
        col.addView(head("SAVING POWER NOW").lin(MATCH, WRAP, l = a.dp(22), t = a.dp(18), b = a.dp(4)))
        saving.background = rounded(0xFF0E0E10.toInt(), a.dpf(18f))
        saving.setPadding(a.dp(14), a.dp(8), a.dp(14), a.dp(8))
        col.addView(saving.lin(MATCH, WRAP, l = a.dp(16), r = a.dp(16)))
        val buttons = a.vbox()
        buttons.addView(button("⏹   Force stop other apps now") { stopApps(false) })
        buttons.addView(button("🔍   All apps and search") { a.openLibrary(true) })
        buttons.addView(button("🏠   Normal home for now") { a.leaveSaver() })
        buttons.addView(button("⚙   Battery saver settings") {
            open(Intent(if (Build.VERSION.SDK_INT >= 22) Settings.ACTION_BATTERY_SAVER_SETTINGS else Intent.ACTION_POWER_USAGE_SUMMARY))
        })
        col.addView(buttons.lin(MATCH, WRAP, l = a.dp(16), r = a.dp(16), t = a.dp(14), b = a.dp(30)))
    }

    private fun head(s: String) = text(12f, 0xFF8E8E93.toInt(), Typeface.DEFAULT_BOLD).apply { text = s; letterSpacing = 0.1f }

    private fun quick(icon: String, name: String, onClick: () -> Unit): View {
        val b = a.vbox()
        b.gravity = Gravity.CENTER
        b.background = a.ripple(0xFF161618.toInt(), 16f)
        b.setPadding(0, a.dp(10), 0, a.dp(10))
        b.addView(text(22f, Color.WHITE).apply { text = icon; gravity = Gravity.CENTER })
        b.addView(text(12f, 0xFFD1D1D6.toInt()).apply { text = name; gravity = Gravity.CENTER; maxLines = 1 })
        b.setOnClickListener { onClick() }
        return b.lin(0, WRAP, 1f, l = a.dp(3), r = a.dp(3))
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
        for (app in Saver.apps()) {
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
        list.addView(text(17f, 0xFF8E8E93.toInt()).apply {
            text = "＋   Add or remove apps"
            gravity = Gravity.CENTER
            setPadding(0, a.dp(14), 0, a.dp(14))
            background = a.ripple(0xFF0C0C0E.toInt(), 18f)
            setOnClickListener { Saver.choose(a) { fill() } }
        }.lin(MATCH, WRAP, t = a.dp(5)))
        showSaving()
    }

    /** The "saving power now" list: what is really on, and a tap to turn on what isn't. */
    private fun showSaving() {
        saving.removeAllViews()
        fun row(on: Boolean, s: String, fix: (() -> Unit)? = null) {
            val t = text(15f, if (on) Color.WHITE else 0xFFFFD60A.toInt()).apply {
                text = (if (on) "✓  " else "○  ") + s + (if (!on && fix != null) "  · tap" else "")
                setPadding(0, a.dp(7), 0, a.dp(7))
            }
            if (!on && fix != null) t.setOnClickListener { fix() }
            saving.addView(t)
        }
        row(true, "Black screen (pixels off on OLED)")
        row(true, "Widgets, blur and animations paused")
        if (a.lowRefresh) row(true, "Screen at its lowest refresh rate")
        row(Saving.syncOff(), "Auto-sync off (mail, photos, contacts)")
        val sys = Store.bool("sv_screen")
        row(sys, if (Saving.dim) "Screen dimmer, turns off after 30 s" else "Screen turns off after 30 s") { Saving.askWriteSystem(a) }
        val m = ForceStop.method(a)
        val how = when (m) {
            0 -> "Other apps force stopped and blocked in the background (root)"
            1 -> "Other apps force stopped"
            else -> "Only background work of other apps closed: turn on the force stop helper"
        }
        row(m != 2, how + (if (stopNote.isNotEmpty()) " · $stopNote" else "")) { StopService.ask(a) }
        row(BatteryInfo.saverOn(a), "Android battery saver") {
            open(Intent(if (Build.VERSION.SDK_INT >= 22) Settings.ACTION_BATTERY_SAVER_SETTINGS else Intent.ACTION_POWER_USAGE_SUMMARY))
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
        val u = BatteryInfo.sinceUnplugged(a)
        since.text = u
        since.visibility = if (u.isEmpty()) View.GONE else View.VISIBLE
    }

    /**
     * Force stops every other app (not the ones on this screen, not phone, messages, keyboard or alarms).
     * [auto] = the saver home just opened or you came back: done quietly with root, and with the helper only
     * when apps have started again since the last time.
     */
    fun stopApps(auto: Boolean) {
        if (stopping || StopService.instance?.running == true) return
        val now = System.currentTimeMillis()
        if (auto && now - (Store.str("sv_stop_at", "0").toLongOrNull() ?: 0L) < 15 * 60_000L) return
        stopping = true
        val keep = Saver.apps().map { it.pkg }.toSet()
        Thread {
            val list = try { ForceStop.candidates(a, keep) } catch (_: Exception) { emptyList() }
            val root = if (auto && Root.known == null) false else Root.check()
            if (root) {
                val n = Root.forceStop(list.map { it.first })
                val blocked = Root.blockBackground(list.map { it.first })
                if (blocked.isNotEmpty()) Store.setSet("sv_blocked", Store.set("sv_blocked") + blocked)
                view.post { done(n) }
                return@Thread
            }
            view.post {
                val helper = StopService.instance
                when {
                    list.isEmpty() -> done(0)
                    helper != null && (!auto || list.size >= 3 || Store.str("sv_stop_at", "0") == "0") -> helper.start(list) { n -> done(n) }
                    helper != null -> done(-1)
                    else -> {
                        val n = ForceStop.background(a, list.map { it.first })
                        stopping = false
                        stopNote = "$n apps"
                        showSaving()
                        if (!auto) StopService.ask(a)
                    }
                }
            }
        }.start()
    }

    private fun done(n: Int) {
        stopping = false
        if (n >= 0) {
            Store.setStr("sv_stop_at", System.currentTimeMillis().toString())
            stopNote = if (n == 0) "nothing running" else "$n apps"
            Store.setInt("sv_stopped", Store.int("sv_stopped", 0) + n)
        }
        showSaving()
    }
}

// ===================================================================== text mode

/** Files and folders you pin to the text home (Android's own picker; no storage permission needed). */
object TextFiles {
    class Pin(val uri: Uri, val name: String, val dir: Boolean)

    fun all(): List<Pin> {
        val arr = try { JSONArray(Store.str("text_files", "[]")) } catch (_: Exception) { JSONArray() }
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { o -> Pin(Uri.parse(o.optString("u")), o.optString("n"), o.optBoolean("d")) }
        }
    }

    private fun save(list: List<Pin>) {
        val arr = JSONArray()
        for (p in list) arr.put(JSONObject().put("u", p.uri.toString()).put("n", p.name).put("d", p.dir))
        Store.setStr("text_files", arr.toString())
    }

    fun add(ctx: Context, uri: Uri, dir: Boolean) {
        try { ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        val name = if (dir) {
            val doc = try { DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri)) } catch (_: Exception) { uri }
            nameOf(ctx, doc) ?: uri.lastPathSegment?.substringAfterLast(':') ?: "folder"
        } else nameOf(ctx, uri) ?: "file"
        val list = all().filter { it.uri != uri } + Pin(uri, name, dir)
        save(list)
    }

    fun remove(ctx: Context, p: Pin) {
        try { ctx.contentResolver.releasePersistableUriPermission(p.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        save(all().filter { it.uri != p.uri })
    }

    fun nameOf(ctx: Context, uri: Uri): String? = try {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (_: Exception) {
        null
    }

    fun sizeOf(ctx: Context, uri: Uri): Long = try {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
        } ?: -1L
    } catch (_: Exception) {
        -1L
    }

    fun size(n: Long): String = when {
        n < 0 -> ""
        n < 1024 -> "$n B"
        n < 1024 * 1024 -> "${n / 1024} KB"
        n < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", n / 1048576.0)
        else -> String.format(Locale.US, "%.1f GB", n / 1073741824.0)
    }

    /** One entry of a pinned folder. */
    class Entry(val uri: Uri, val docId: String, val name: String, val mime: String, val size: Long) {
        val dir: Boolean get() = mime == DocumentsContract.Document.MIME_TYPE_DIR
    }

    fun children(ctx: Context, tree: Uri, docId: String): List<Entry> {
        val out = ArrayList<Entry>()
        try {
            val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            ctx.contentResolver.query(kids, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE), null, null, null)?.use { c ->
                while (c.moveToNext() && out.size < 400) {
                    val id = c.getString(0) ?: continue
                    out.add(Entry(DocumentsContract.buildDocumentUriUsingTree(tree, id), id, c.getString(1) ?: id,
                        c.getString(2) ?: "", if (c.isNull(3)) -1L else c.getLong(3)))
                }
            }
        } catch (_: Exception) {
        }
        return out.sortedWith(compareBy<Entry> { !it.dir }.thenBy { it.name.lowercase() })
    }

    fun open(ctx: Context, uri: Uri, mime: String?) {
        val type = mime?.takeIf { it.isNotEmpty() } ?: try { ctx.contentResolver.getType(uri) } catch (_: Exception) { null } ?: "*/*"
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            ctx.startActivity(Intent.createChooser(i, "Open with").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            ctx.toast("No app can open this file")
        }
    }

    /** The first lines of a text file (for `cat`). */
    fun head(ctx: Context, uri: Uri, maxBytes: Int = 16 * 1024): String? = try {
        ctx.contentResolver.openInputStream(uri)?.use { s ->
            val b = ByteArray(maxBytes)
            var n = 0
            while (n < maxBytes) {
                val r = s.read(b, n, maxBytes - n)
                if (r <= 0) break
                n += r
            }
            val t = String(b, 0, n, Charsets.UTF_8)
            if (t.count { it == '\u0000' } > 2) null else t
        }
    } catch (_: Exception) {
        null
    }
}

/**
 * Text mode: a minimal home that looks like a terminal (ideas from kittylauncher, Omalauncher, T-UI and ErcysLauncher).
 * No icons, only text: clock, battery, numbered apps, pinned files and folders, the newest notifications, and a prompt.
 */
class TextHome(private val a: LauncherActivity) {
    val view = FrameLayout(a)
    private val col = a.vbox()
    private val size = if (Store.int("text_size", 0) == 1) 21f else 17f
    private val theme = Store.int("text_theme", 0)
    private val fg = intArrayOf(0xFF8AFFA8.toInt(), 0xFFFFB000.toInt(), 0xFFE6B3FF.toInt(), 0xFFEDEDED.toInt())[theme.coerceIn(0, 3)]
    private val prompt = intArrayOf(0xFFC792EA.toInt(), 0xFFFFD580.toInt(), 0xFFFF79C6.toInt(), 0xFF9CDCFE.toInt())[theme.coerceIn(0, 3)]
    private val hot = intArrayOf(0xFFFF79C6.toInt(), 0xFFFF6E40.toInt(), 0xFF8BE9FD.toInt(), 0xFFFFD60A.toInt())[theme.coerceIn(0, 3)]
    private val bg = intArrayOf(0xFF0B0B10.toInt(), 0xFF100A00.toInt(), 0xFF120A18.toInt(), 0xFF000000.toInt())[theme.coerceIn(0, 3)]
    private val dim = 0xFF7F8896.toInt()
    private val head = line("", prompt)
    private val clock = line("", Color.WHITE, size * 1.8f)
    private val info = line("", dim)
    private val favs = a.vbox()
    private val files = a.vbox()
    private val news = a.vbox()
    private val newsHead = line("── news ─────────────", dim, size * 0.82f)
    private val out = a.vbox()
    private val pwd = line("$ ", hot)
    private val input = EditText(a)

    /** the folder you are in: (tree, document id, name) from the pinned folder down */
    private val path = ArrayList<Triple<Uri, String, String>>()

    private fun line(s: String, color: Int = fg, sz: Float = size): TextView = TextView(a).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sz)
        setTextColor(color)
        typeface = Typeface.MONOSPACE
        setPadding(0, a.dp(3), 0, a.dp(3))
    }

    init {
        view.setBackgroundColor(bg)
        view.isClickable = true
        val sv = ScrollView(a)
        sv.isVerticalScrollBarEnabled = false
        sv.addView(col)
        view.addView(sv, FrameLayout.LayoutParams(MATCH, MATCH))
        val top = a.hbox()
        top.addView(head.lin(0, WRAP, 1f))
        top.addView(line("[settings]", dim, size * 0.82f).apply { setOnClickListener { a.startActivity(Intent(a, SettingsActivity::class.java)) } })
        col.addView(top)
        col.addView(clock)
        col.addView(info.lin(b = a.dp(10)))
        col.addView(line("── apps ─────────────", dim, size * 0.82f))
        col.addView(favs)
        col.addView(line("── files ────────────", dim, size * 0.82f).lin(t = a.dp(6)))
        col.addView(files)
        col.addView(newsHead.lin(t = a.dp(6)))
        col.addView(news)
        col.addView(line("──────────────────────", dim, size * 0.82f).lin(t = a.dp(6), b = a.dp(6)))
        val p = a.hbox()
        p.gravity = Gravity.CENTER_VERTICAL
        p.addView(pwd)
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        input.setTextColor(fg)
        input.setHintTextColor(0xFF4B5262.toInt())
        input.hint = "app name, or 'help'"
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
        p.addView(input.lin(0, WRAP, 1f))
        col.addView(p)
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

    private fun name(app: AppInfo) = app.label.lowercase(Locale.getDefault())

    private fun appLine(prefix: String, app: AppInfo, color: Int = fg): TextView =
        line(prefix + name(app), color).apply {
            val n = Badges.count(app.pkg)
            if (n > 0) text = "$text  ($n new)"
            setOnClickListener { open(app) }
            setOnLongClickListener {
                a.showMenu(this, app, true)
                true
            }
        }

    private fun letter(i: Int) = ('a' + i).toString()

    fun fill() {
        favs.removeAllViews()
        val f = favourites()
        for ((i, app) in f.withIndex()) favs.addView(appLine("[${i + 1}] ", app))
        if (f.isEmpty()) favs.addView(line("(no apps on page 1 · type ls)", dim))
        files.removeAllViews()
        val pins = TextFiles.all()
        for ((i, p) in pins.withIndex()) files.addView(pinLine(i, p))
        if (pins.isEmpty()) files.addView(line("(none · type pin, or pin folder)", dim).apply { setOnClickListener { a.pickFiles(false) } })
        news.removeAllViews()
        val notes = Badges.notes.entries.sortedByDescending { it.value.time }.take(4)
        for ((pkg, n) in notes) {
            val who = Apps.forPackage(pkg)?.let { name(it) } ?: pkg.substringAfterLast('.')
            news.addView(line("$who: " + listOf(n.title, n.text).filter { it.isNotBlank() }.joinToString(" · "), fg).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setOnClickListener {
                    try { n.intent?.send() } catch (_: Exception) { Apps.forPackage(pkg)?.let { open(it) } }
                }
            })
        }
        val showNews = notes.isNotEmpty() && Store.bool("text_news", true)
        news.visibility = if (showNews) View.VISIBLE else View.GONE
        newsHead.visibility = news.visibility
        refresh()
    }

    private fun pinLine(i: Int, p: TextFiles.Pin): TextView =
        line("[${letter(i)}] " + p.name + (if (p.dir) "/" else ""), if (p.dir) prompt else fg).apply {
            setOnClickListener { if (p.dir) cdPin(p) else TextFiles.open(a, p.uri, null) }
            setOnLongClickListener {
                AlertDialog.Builder(a).setTitle(p.name)
                    .setItems(arrayOf(if (p.dir) "Open folder" else "Open", "Unpin")) { _, w ->
                        if (w == 0) { if (p.dir) cdPin(p) else TextFiles.open(a, p.uri, null) } else {
                            TextFiles.remove(a, p)
                            fill()
                        }
                    }.show()
                true
            }
        }

    fun refresh() {
        head.text = "yogi@" + (Build.MODEL ?: "phone").lowercase(Locale.getDefault()).replace(' ', '-') + ":" + where()
        val tf = if (android.text.format.DateFormat.is24HourFormat(a)) "HH:mm" else "h:mm a"
        clock.text = SimpleDateFormat(tf, Locale.getDefault()).format(Date())
        val s = BatteryInfo.read(a)
        val bars = if (s.level >= 0) "#".repeat(s.level / 10) + "-".repeat(10 - s.level / 10) else "----------"
        info.text = SimpleDateFormat("EEE d MMM yyyy", Locale.getDefault()).format(Date()).lowercase(Locale.getDefault()) +
            "\nbatt [" + bars + "] " + (if (s.level >= 0) "${s.level}%" else "?") + (if (s.charging) " charging" else "") +
            "\n" + BatteryInfo.estimate(a).lowercase(Locale.getDefault())
        pwd.text = (if (path.isEmpty()) "" else where() + " ") + "$ "
    }

    private fun where(): String = if (path.isEmpty()) "~" else "~/" + path.joinToString("/") { it.third }

    fun reset() {
        input.setText("")
        out.removeAllViews()
        a.hideKeyboard(input)
    }

    fun back(): Boolean {
        if (path.isNotEmpty()) {
            path.removeAt(path.size - 1)
            out.removeAllViews()
            if (path.isNotEmpty()) listDir()
            refresh()
            return true
        }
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

    /** As you type: matching apps, files, a sum, a unit, a timer… */
    private fun matches(q: String) {
        out.removeAllViews()
        if (q.isEmpty()) {
            if (path.isNotEmpty()) listDir()
            return
        }
        val ql = q.lowercase(Locale.getDefault())
        Calc.eval(ql.removePrefix("calc ").trim())?.let { say("= " + num(it), hot) }
        Units.convert(q)?.let { say(it, hot) }
        if (ql.toIntOrNull() in 1..9) favourites().getOrNull(ql.toInt() - 1)?.let { out.addView(appLine("→ ", it)) }
        for (x in QuickActions.find(q).take(2)) say("↵ " + x.text, prompt)
        if (path.isNotEmpty()) {
            val (tree, id, _) = path.last()
            for (e in TextFiles.children(a, tree, id).filter { it.name.lowercase().contains(ql) }.take(8)) out.addView(entryLine(e))
        }
        for ((i, p) in TextFiles.all().withIndex()) if (p.name.lowercase().contains(ql)) out.addView(pinLine(i, p))
        for (app in find(q).take(8)) out.addView(appLine("→ ", app))
    }

    private fun num(v: Double): String =
        if (v == Math.floor(v) && kotlin.math.abs(v) < 1e15) v.toLong().toString() else String.format(Locale.US, "%.6g", v).trimEnd('0').trimEnd('.')

    private fun say(s: String, color: Int = fg) = out.addView(line(s, color))

    // ---------------- folders

    private fun cdPin(p: TextFiles.Pin) {
        val id = try { DocumentsContract.getTreeDocumentId(p.uri) } catch (_: Exception) { return }
        path.clear()
        path.add(Triple(p.uri, id, p.name))
        input.setText("")
        out.removeAllViews()
        listDir()
        refresh()
    }

    private fun entryLine(e: TextFiles.Entry): TextView =
        line(if (e.dir) "  " + e.name + "/" else "  " + e.name + "  " + TextFiles.size(e.size), if (e.dir) prompt else fg).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setOnClickListener {
                if (e.dir) {
                    val tree = path.lastOrNull()?.first ?: return@setOnClickListener
                    path.add(Triple(tree, e.docId, e.name))
                    out.removeAllViews()
                    listDir()
                    refresh()
                } else TextFiles.open(a, e.uri, e.mime)
            }
        }

    private fun listDir() {
        val (tree, id, _) = path.lastOrNull() ?: return
        val kids = TextFiles.children(a, tree, id)
        say("${kids.size} items in " + where(), dim)
        if (path.size > 1) out.addView(line("  ../", prompt).apply { setOnClickListener { back() } })
        for (e in kids.take(200)) out.addView(entryLine(e))
    }

    private fun findEntry(arg: String): TextFiles.Entry? {
        val (tree, id, _) = path.lastOrNull() ?: return null
        val al = arg.lowercase(Locale.getDefault())
        val kids = TextFiles.children(a, tree, id)
        return kids.firstOrNull { it.name.lowercase() == al } ?: kids.firstOrNull { it.name.lowercase().startsWith(al) }
    }

    private fun findPin(arg: String): TextFiles.Pin? {
        val pins = TextFiles.all()
        val al = arg.lowercase(Locale.getDefault())
        if (al.length == 1 && al[0] in 'a'..'z') pins.getOrNull(al[0] - 'a')?.let { return it }
        return pins.firstOrNull { it.name.lowercase() == al } ?: pins.firstOrNull { it.name.lowercase().startsWith(al) }
    }

    /** Called after Android's file picker. */
    fun picked() {
        fill()
        out.removeAllViews()
        say("pinned · tap a line under files to open it", dim)
    }

    // ---------------- commands

    /** Enter: a command, a number, or the first matching app. */
    private fun run(cmd: String) {
        val c = cmd.lowercase(Locale.getDefault())
        if (c.isEmpty()) return
        val arg = cmd.substringAfter(' ', "").trim()
        val verb = c.substringBefore(' ')
        out.removeAllViews()
        when {
            c == "help" || c == "?" -> for (h in listOf(
                "<name>       open an app (or tap a line)", "1 … 9        open a favourite", "ls           every app (in a folder: its files)",
                "pin          pin files to this screen", "pin folder   pin a folder", "unpin <a>    unpin a file or folder",
                "cd <a|name>  go into a folder · cd .. · cd ~", "cat <file>   show a text file", "open <file>  open a file",
                "news         newest notifications", "call <name>  call a contact", "torch        torch on / off",
                "timer 5 min  alarm 6:30   2+2   5 km in mi", "battery  time  lock  library  settings", "search <x>   search the web",
                "theme green|amber|kitty|white   size normal|large", "gui          back to the normal home", "clear")) say(h)
            c == "clear" || c == "cls" -> reset()
            c == "ls" || c == "dir" || c == "apps" -> if (path.isNotEmpty()) listDir() else
                for (app in Apps.list.filter { it.key !in Prefs.hidden && it.profile != Profiles.PRIVATE }) out.addView(appLine("  ", app))
            c == "files" -> { val pins = TextFiles.all(); if (pins.isEmpty()) say("no pinned files · type pin", dim); for ((i, p) in pins.withIndex()) out.addView(pinLine(i, p)) }
            c == "pin" || c == "pin file" || c == "pin files" -> a.pickFiles(false)
            c == "pin folder" || c == "pin dir" -> a.pickFiles(true)
            verb == "unpin" || verb == "rm" -> {
                val p = findPin(arg)
                if (p == null) say("no pinned file '$arg'", hot) else {
                    TextFiles.remove(a, p)
                    fill()
                    say("unpinned " + p.name)
                }
            }
            c == "pwd" -> say(where())
            c == "cd" || c == "cd ~" || c == "cd /" -> { path.clear(); refresh(); say("~", dim) }
            c == "cd .." -> back()
            verb == "cd" -> {
                val e = if (path.isNotEmpty()) findEntry(arg) else null
                when {
                    e != null && e.dir -> { path.add(Triple(path.last().first, e.docId, e.name)); listDir(); refresh() }
                    else -> {
                        val p = findPin(arg)
                        if (p != null && p.dir) cdPin(p) else say("no folder '$arg' · pinned folders: files", hot)
                    }
                }
            }
            verb == "cat" || verb == "open" -> {
                val e = if (path.isNotEmpty()) findEntry(arg) else null
                val p = if (e == null) findPin(arg) else null
                val uri = e?.uri ?: p?.uri
                when {
                    uri == null -> say("no file '$arg'", hot)
                    e?.dir == true || p?.dir == true -> if (p != null) cdPin(p) else { path.add(Triple(path.last().first, e!!.docId, e.name)); listDir(); refresh() }
                    verb == "open" -> TextFiles.open(a, uri, e?.mime)
                    else -> {
                        val t = TextFiles.head(a, uri)
                        if (t == null) say("not a text file · try open $arg", hot) else for (l in t.lines().take(60)) say(l)
                    }
                }
            }
            c == "news" || c == "notifications" -> {
                val notes = Badges.notes.entries.sortedByDescending { it.value.time }
                if (notes.isEmpty()) say(if (Badges.allowed(a)) "no notifications" else "turn on notification badges in settings", dim)
                for ((pkg, n) in notes.take(20)) say((Apps.forPackage(pkg)?.let { name(it) } ?: pkg) + ": " + n.title + " · " + n.text)
            }
            verb == "call" && arg.isNotEmpty() -> {
                if (!Contacts.allowed(a)) { say("allow contacts first", hot); a.askContacts(); return }
                val hit = Contacts.find(a, arg, 1).firstOrNull()
                if (hit == null || hit.number.isEmpty()) say("no contact '$arg'", hot) else {
                    say("calling " + hit.name + " · " + hit.number)
                    try {
                        a.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(hit.number))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: Exception) {
                        say("no phone app", hot)
                    }
                }
            }
            c == "torch" || c == "flash" || c == "light" -> say(if (Torch.toggle(a)) "torch " + (if (Torch.on) "on" else "off") else "no torch", if (Torch.on) hot else fg)
            c == "battery" || c == "batt" -> {
                val s = BatteryInfo.read(a)
                say("battery " + (if (s.level >= 0) "${s.level}%" else "?") + (if (s.charging) " · charging" else "") +
                    (if (s.tempC > -50) " · " + String.format(Locale.US, "%.0f", s.tempC) + "°C" else ""))
                say(BatteryInfo.estimate(a).lowercase(Locale.getDefault()))
                BatteryInfo.sinceUnplugged(a).takeIf { it.isNotEmpty() }?.let { say(it.lowercase(Locale.getDefault()), dim) }
            }
            c == "time" || c == "date" -> say(SimpleDateFormat("EEEE d MMMM yyyy · HH:mm", Locale.getDefault()).format(Date()))
            c == "lock" -> a.lockNow()
            c == "library" || c == "lib" -> a.openLibrary(false)
            c == "settings" -> a.startActivity(Intent(a, SettingsActivity::class.java))
            verb == "theme" -> {
                val t = listOf("green", "amber", "kitty", "white").indexOf(arg.lowercase(Locale.getDefault()))
                if (t < 0) say("theme green | amber | kitty | white", hot) else { Store.setInt("text_theme", t); a.resetMode() }
            }
            verb == "size" -> { Store.setInt("text_size", if (arg.startsWith("l")) 1 else 0); a.resetMode() }
            c == "gui" || c == "exit" || c == "normal" -> {
                Store.setInt("home_style", 0)
                a.updateMode()
                a.toast("Back to the normal home · Settings → Battery saver & text mode")
            }
            verb == "search" && arg.isNotEmpty() -> {
                try {
                    a.startActivity(Intent(Intent.ACTION_WEB_SEARCH).putExtra(android.app.SearchManager.QUERY, arg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    reset()
                } catch (_: Exception) {
                    say("no app can search the web", hot)
                }
            }
            c.toIntOrNull() in 1..9 -> favourites().getOrNull(c.toInt() - 1)?.let { open(it) } ?: say("no app at $c", hot)
            Calc.eval(c.removePrefix("calc ").trim()) != null -> say("= " + num(Calc.eval(c.removePrefix("calc ").trim()) ?: 0.0), hot)
            Units.convert(cmd) != null -> say(Units.convert(cmd) ?: "", hot)
            else -> {
                val quick = QuickActions.find(cmd).firstOrNull()
                val f = find(cmd)
                when {
                    quick != null && f.isEmpty() -> { if (quick.run(a)) reset() }
                    f.isNotEmpty() -> open(f[0])
                    path.isNotEmpty() && findEntry(cmd) != null -> findEntry(cmd)?.let { e -> if (e.dir) run("cd " + e.name) else TextFiles.open(a, e.uri, e.mime) }
                    findPin(cmd) != null -> findPin(cmd)?.let { p -> if (p.dir) cdPin(p) else TextFiles.open(a, p.uri, null) }
                    else -> {
                        say("not found: $cmd", hot)
                        say("try help, or search $cmd", dim)
                    }
                }
            }
        }
    }
}
