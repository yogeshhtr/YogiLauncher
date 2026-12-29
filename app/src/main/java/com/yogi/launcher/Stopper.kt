package com.yogi.launcher

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.TimeUnit

/**
 * Force-stopping other apps. Android only lets system apps do this directly, so we use what the phone allows:
 *  1. root (`am force-stop`), when the phone is rooted and you allow it;
 *  2. the "Yogi Launcher app stopper" accessibility helper, which opens each app's App info page and presses
 *     Force stop → OK for you, behind a black cover (the way Greenify and SD Maid do it);
 *  3. otherwise only the apps' background work is closed.
 */
object ForceStop {
    /** 0 root · 1 helper · 2 background only */
    fun method(ctx: Context): Int = when {
        Root.known == true -> 0
        StopService.instance != null -> 1
        else -> 2
    }

    fun methodName(ctx: Context): String = when (method(ctx)) {
        0 -> "Root"
        1 -> "Force stop helper"
        else -> "Background only"
    }

    /** Apps that must keep running: phone, messages, keyboard, clock (alarms!), calendar (reminders), Android itself. */
    fun protectedPkgs(ctx: Context): Set<String> {
        val out = HashSet<String>()
        out.add(ctx.packageName)
        out.addAll(listOf("com.android.settings", "com.android.systemui", "com.google.android.gms", "com.google.android.gsf",
            "com.android.vending", "com.android.phone", "com.android.server.telecom", "com.google.android.dialer",
            "com.android.providers.telephony", "com.miui.securitycenter", "com.android.bluetooth", "com.android.nfc"))
        out.addAll(Apps.clockPackages)
        out.addAll(Apps.calendarPackages)
        try {
            val tm = ctx.getSystemService(Context.TELECOM_SERVICE) as android.telecom.TelecomManager
            if (Build.VERSION.SDK_INT >= 23) tm.defaultDialerPackage?.let { out.add(it) }
        } catch (_: Exception) {
        }
        try { android.provider.Telephony.Sms.getDefaultSmsPackage(ctx)?.let { out.add(it) } } catch (_: Exception) {}
        try {
            Settings.Secure.getString(ctx.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)?.substringBefore('/')?.let { out.add(it) }
        } catch (_: Exception) {
        }
        // accessibility helpers the person uses (screen readers…) and the current live wallpaper
        try {
            Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                ?.split(':')?.forEach { s -> s.substringBefore('/').takeIf { it.isNotBlank() }?.let { out.add(it) } }
        } catch (_: Exception) {
        }
        try { android.app.WallpaperManager.getInstance(ctx).wallpaperInfo?.packageName?.let { out.add(it) } } catch (_: Exception) {}
        return out
    }

    /**
     * Apps to stop: every app of yours that is not already stopped, not kept, and not protected.
     * Apps you used most recently come first (they are the most likely to be running).
     */
    fun candidates(ctx: Context, keep: Set<String>): List<Pair<String, String>> {
        val skip = protectedPkgs(ctx) + keep
        val pm = ctx.packageManager
        val seen = HashSet<String>()
        val out = ArrayList<Pair<String, String>>()
        for (app in Apps.list) {
            if (app.profile != Profiles.PERSONAL || app.pkg in skip || !seen.add(app.pkg)) continue
            val info = try { pm.getApplicationInfo(app.pkg, 0) } catch (_: Exception) { continue }
            if ((info.flags and ApplicationInfo.FLAG_STOPPED) != 0) continue   // already stopped
            if ((info.flags and ApplicationInfo.FLAG_PERSISTENT) != 0) continue
            out.add(app.pkg to app.label)
        }
        val recent = lastUsed(ctx)
        return out.sortedByDescending { recent[it.first] ?: 0L }
    }

    private fun lastUsed(ctx: Context): Map<String, Long> = try {
        val um = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as android.app.usage.UsageStatsManager
        val now = System.currentTimeMillis()
        um.queryAndAggregateUsageStats(now - 3 * 86_400_000L, now).mapValues { it.value.lastTimeUsed }
    } catch (_: Exception) {
        emptyMap()
    }

    /** Closes background work only (what any app may do). */
    fun background(ctx: Context, pkgs: List<String>): Int {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        var n = 0
        for (p in pkgs) try {
            am.killBackgroundProcesses(p)
            n++
        } catch (_: Exception) {
        }
        return n
    }
}

/** Root, if the phone has it. Asked once, only when you start stopping apps. */
object Root {
    /** null = not asked yet */
    @Volatile var known: Boolean? = null

    /** Runs on a background thread: asks su once (the root app may show its own prompt). */
    fun check(): Boolean {
        known?.let { return it }
        val ok = try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
            val done = if (Build.VERSION.SDK_INT >= 26) p.waitFor(8, TimeUnit.SECONDS) else { p.waitFor(); true }
            done && p.exitValue() == 0 && p.inputStream.bufferedReader().readText().contains("uid=0")
        } catch (_: Exception) {
            false
        }
        known = ok
        return ok
    }

    /** `am force-stop` for each package, in one root shell. Returns how many were stopped. */
    fun forceStop(pkgs: List<String>): Int = try {
        val p = Runtime.getRuntime().exec("su")
        p.outputStream.bufferedWriter().use { w ->
            for (k in pkgs) w.write("am force-stop $k\n")
            w.write("exit\n")
        }
        p.waitFor()
        if (p.exitValue() == 0) pkgs.size else 0
    } catch (_: Exception) {
        0
    }
}

/** Root extras: keep stopped apps from running in the background at all (Android 9+), and undo it later. */
fun Root.blockBackground(pkgs: List<String>): Set<String> {
    if (Build.VERSION.SDK_INT < 28 || pkgs.isEmpty()) return emptySet()
    return if (sh(pkgs.map { "cmd appops set $it RUN_ANY_IN_BACKGROUND ignore" })) pkgs.toSet() else emptySet()
}

fun Root.allowBackground(pkgs: List<String>) {
    if (pkgs.isNotEmpty()) sh(pkgs.map { "cmd appops set $it RUN_ANY_IN_BACKGROUND allow" })
}

/** Runs [lines] in one root shell. */
fun Root.sh(lines: List<String>): Boolean = try {
    val p = Runtime.getRuntime().exec("su")
    p.outputStream.bufferedWriter().use { w ->
        for (l in lines) w.write(l + "\n")
        w.write("exit\n")
    }
    p.waitFor() == 0
} catch (_: Exception) {
    false
}

/**
 * The accessibility helper that presses Force stop for you. It does nothing at all until a stop is started
 * from the battery saver home; then, behind a black cover with a Cancel button, it opens each app's App info
 * page, taps Force stop and confirms with OK. It only reads the App info screens while it does this.
 */
class StopService : AccessibilityService() {
    private val h = Handler(Looper.getMainLooper())
    private val queue = ArrayDeque<Pair<String, String>>()
    private var total = 0
    private var stopped = 0
    /** 0 idle · 1 waiting for the App info page · 2 waiting for the OK box · 3 between apps */
    private var step = 0
    private var stepAt = 0L
    private var current: Pair<String, String>? = null
    private var finish: ((Int) -> Unit)? = null
    private var cover: View? = null
    private var status: TextView? = null
    private var forceWords: List<String> = emptyList()
    private var okWords: List<String> = emptyList()

    val running: Boolean get() = step != 0

    override fun onServiceConnected() {
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // the screen changed while we work: look again soon
        if (step == 1 || step == 2) {
            h.removeCallbacks(tick)
            h.postDelayed(tick, 150)
        }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        stopJob(false)
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    /** Words the phone's Settings uses for "Force stop" and "OK", in the phone's language. */
    private fun learnWords() {
        val f = LinkedHashSet<String>()
        val o = LinkedHashSet<String>()
        for (pkg in listOf("com.android.settings", "com.miui.securitycenter")) {
            try {
                val r = packageManager.getResourcesForApplication(pkg)
                for (n in listOf("force_stop", "app_manager_force_stop", "force_stop_dlg_title")) {
                    val id = r.getIdentifier(n, "string", pkg)
                    if (id != 0) f.add(r.getString(id).trim())
                }
                for (n in listOf("dlg_ok", "okay", "force_stop_dlg_ok")) {
                    val id = r.getIdentifier(n, "string", pkg)
                    if (id != 0) o.add(r.getString(id).trim())
                }
            } catch (_: Exception) {
            }
        }
        f.addAll(listOf("Force stop", "Force Stop", "FORCE STOP", "Stop", "End", "Force close"))
        o.add(try { resources.getString(android.R.string.ok) } catch (_: Exception) { "OK" })
        o.addAll(listOf("OK", "Ok", "Force stop", "Stop"))
        forceWords = f.toList()
        okWords = o.toList()
    }

    /** Starts stopping [apps] (package, name). [done] gets how many were stopped. */
    fun start(apps: List<Pair<String, String>>, done: (Int) -> Unit) {
        if (running || apps.isEmpty()) {
            if (apps.isEmpty()) done(0)
            return
        }
        learnWords()
        queue.clear()
        queue.addAll(apps)
        total = apps.size
        stopped = 0
        finish = done
        showCover()
        next()
    }

    fun cancel() = stopJob(true)

    private fun next() {
        h.removeCallbacks(tick)
        val app = queue.removeFirstOrNull()
        if (app == null) {
            stopJob(true)
            return
        }
        current = app
        status?.text = "${total - queue.size} of $total  ·  ${app.second}"
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", app.first, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS))
        } catch (_: Exception) {
            h.post { next() }
            return
        }
        step = 1
        stepAt = System.currentTimeMillis()
        h.postDelayed(tick, 500)
    }

    private val tick = Runnable { look() }

    private fun look() {
        if (step != 1 && step != 2) return
        val root = try { rootInActiveWindow } catch (_: Exception) { null }
        val waited = System.currentTimeMillis() - stepAt
        val app = current
        if (step == 1) {
            // the page must be this app's (its name is on it); after 2.5 s any App info page will do
            val right = root != null && app != null && (waited > 2500 || has(root, app.second))
            val b = if (right && root != null) find(root, forceWords, listOf("com.android.settings:id/force_stop_button",
                "com.android.settings:id/right_button", "com.miui.securitycenter:id/am_force_stop")) else null
            if (b != null) {
                if (!b.isEnabled) {
                    // grey button: the app is already stopped
                    step = 3
                    h.postDelayed({ next() }, 150)
                    return
                }
                click(b)
                step = 2
                stepAt = System.currentTimeMillis()
                h.postDelayed(tick, 350)
                return
            }
            if (waited > 6000) {
                step = 3
                next()
                return
            }
        } else {
            val ok = root?.let { r ->
                r.findAccessibilityNodeInfosByViewId("android:id/button1").firstOrNull { it.isEnabled }
                    ?: find(r, okWords, emptyList(), dialogOnly = true)
            }
            if (ok != null) {
                click(ok)
                stopped++
                step = 3
                h.postDelayed({ next() }, 350)
                return
            }
            if (waited > 3500) {
                // some phones stop at once without asking
                val b = root?.let { find(it, forceWords, listOf("com.android.settings:id/force_stop_button")) }
                if (b != null && !b.isEnabled) stopped++
                step = 3
                next()
                return
            }
        }
        h.postDelayed(tick, 250)
    }

    private fun has(root: AccessibilityNodeInfo, text: String): Boolean = try {
        root.findAccessibilityNodeInfosByText(text.take(24)).isNotEmpty()
    } catch (_: Exception) {
        false
    }

    /** A button whose text (or description) is exactly one of [words], or one of [ids]. */
    private fun find(root: AccessibilityNodeInfo, words: List<String>, ids: List<String>, dialogOnly: Boolean = false): AccessibilityNodeInfo? {
        for (id in ids) {
            try {
                root.findAccessibilityNodeInfosByViewId(id).firstOrNull()?.let { return it }
            } catch (_: Exception) {
            }
        }
        for (w in words) {
            val hits = try { root.findAccessibilityNodeInfosByText(w) } catch (_: Exception) { emptyList<AccessibilityNodeInfo>() }
            for (n in hits) {
                val t = (n.text ?: n.contentDescription)?.toString()?.trim() ?: continue
                if (!t.equals(w, ignoreCase = true)) continue
                if (dialogOnly && n.className?.toString()?.contains("Button") != true && !n.isClickable) continue
                return n
            }
        }
        return null
    }

    /** Taps the node, or the nearest parent that can be tapped. */
    private fun click(n: AccessibilityNodeInfo) {
        var x: AccessibilityNodeInfo? = n
        var guard = 0
        while (x != null && !x.isClickable && guard++ < 6) x = x.parent
        (x ?: n).performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun stopJob(goHome: Boolean) {
        val was = step != 0
        step = 0
        h.removeCallbacks(tick)
        queue.clear()
        hideCover()
        if (was && goHome) {
            try {
                startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage(packageName)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {
            }
        }
        val f = finish
        finish = null
        if (was) f?.invoke(stopped)
    }

    /** A black cover over the App info pages, so you only see the progress (and Cancel). */
    private fun showCover() {
        if (Build.VERSION.SDK_INT < 22 || cover != null) return
        try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val box = LinearLayout(this)
            box.orientation = LinearLayout.VERTICAL
            box.gravity = Gravity.CENTER
            box.setBackgroundColor(Color.BLACK)
            fun t(s: String, size: Float, c: Int) = TextView(this).apply {
                text = s
                textSize = size
                setTextColor(c)
                gravity = Gravity.CENTER
                setPadding(dp(24), dp(6), dp(24), dp(6))
            }
            box.addView(t("🔋", 44f, Color.WHITE))
            box.addView(t("Stopping other apps to save battery", 20f, Color.WHITE))
            val st = t("", 16f, 0xFFB0B0B5.toInt())
            status = st
            box.addView(st)
            val cancel = t("Cancel", 18f, Color.WHITE)
            cancel.background = rounded(0xFF2C2C2E.toInt(), dpf(22f))
            cancel.setPadding(dp(34), dp(12), dp(34), dp(12))
            cancel.setOnClickListener { cancel() }
            box.addView(cancel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(28) })
            val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.OPAQUE)
            wm.addView(box, lp)
            cover = box
        } catch (_: Exception) {
            cover = null
        }
    }

    private fun hideCover() {
        val c = cover ?: return
        cover = null
        status = null
        try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(c) } catch (_: Exception) {}
    }

    companion object {
        @Volatile var instance: StopService? = null

        /** Explains and opens Accessibility for the helper. */
        fun ask(a: android.app.Activity) {
            val restricted = if (Build.VERSION.SDK_INT >= 33)
                "\n\nIf Android says “Restricted setting”: App info → ⋮ (top right) → “Allow restricted settings”, then try again." else ""
            androidx.appcompat.app.AlertDialog.Builder(a)
                .setTitle("Force stop other apps")
                .setMessage("Android only lets the phone itself force stop apps. Yogi Launcher's helper can press Force stop for you, " +
                    "app by app, behind a black screen (you can cancel any time).\n\nTurn on: Accessibility → Installed apps → " +
                    "“Yogi Launcher app stopper” → On. It does nothing until you stop apps from the battery saver home." + restricted)
                .setPositiveButton("Open settings") { _, _ ->
                    try { a.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } catch (_: Exception) {}
                }
                .setNeutralButton("App info") { _, _ ->
                    try { a.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + a.packageName))) } catch (_: Exception) {}
                }
                .setNegativeButton("Later", null)
                .show()
        }
    }
}
