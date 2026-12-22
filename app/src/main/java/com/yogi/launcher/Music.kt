package com.yogi.launcher

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * "Now playing" widget: what any music / video / podcast app is playing, with ⏮ ⏯ ⏭.
 * Uses the notification access the launcher already has for badges; nothing runs when it is off screen.
 */
class MusicWidget(ctx: Context, private val tall: Boolean) : LinearLayout(ctx) {
    private val h = Handler(Looper.getMainLooper())
    private val art = ImageView(ctx)
    private val title = TextView(ctx)
    private val sub = TextView(ctx)
    private val play = button("⏯")
    private var ctrl: MediaController? = null
    private var listening = false

    private val cb = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) { show() }
        override fun onMetadataChanged(metadata: MediaMetadata?) { show() }
        override fun onSessionDestroyed() { h.post { pick(null) } }
    }

    private val sessions = MediaSessionManager.OnActiveSessionsChangedListener { list -> h.post { pick(list) } }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(ctx.dp(10), ctx.dp(6), ctx.dp(10), ctx.dp(6))
        art.scaleType = ImageView.ScaleType.CENTER_CROP
        art.background = rounded(0x33FFFFFF, ctx.dpf(14f))
        if (Build.VERSION.SDK_INT >= 21) art.clipToOutline = true
        val side = if (tall) ctx.dp(84) else ctx.dp(48)
        addView(art, LayoutParams(side, side))
        val col = LinearLayout(ctx)
        col.orientation = VERTICAL
        for (t in listOf(title, sub)) {
            t.setTextColor(Color.WHITE)
            t.maxLines = 1
            t.ellipsize = TextUtils.TruncateAt.END
            t.setShadowLayer(6f, 0f, 1f, 0x66000000)
            t.typeface = Prefs.typeface()
        }
        title.textSize = 15f
        title.paint.isFakeBoldText = true
        sub.textSize = 13f
        sub.alpha = 0.8f
        col.addView(title)
        col.addView(sub)
        val btns = LinearLayout(ctx)
        btns.gravity = Gravity.CENTER_VERTICAL
        btns.addView(button("⏮") { ctrl?.transportControls?.skipToPrevious() })
        btns.addView(play.apply { setOnClickListener { toggle() } })
        btns.addView(button("⏭") { ctrl?.transportControls?.skipToNext() })
        if (tall) {
            col.addView(btns, LayoutParams(WRAP, WRAP).apply { topMargin = ctx.dp(6) })
            addView(col, LayoutParams(0, WRAP, 1f).apply { leftMargin = ctx.dp(12) })
        } else {
            addView(col, LayoutParams(0, WRAP, 1f).apply { leftMargin = ctx.dp(10) })
            addView(btns)
        }
        setOnClickListener { openPlayer() }
        show()
    }

    private fun button(s: String, onClick: (() -> Unit)? = null): TextView = TextView(context).apply {
        text = s
        textSize = 20f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        setShadowLayer(6f, 0f, 1f, 0x66000000)
        background = context.ripple(0x00000000, 22f)
        val p = context.dp(8)
        setPadding(p, p / 2, p, p / 2)
        if (onClick != null) setOnClickListener { onClick() }
    }

    private fun manager(): MediaSessionManager? = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
    private fun me() = ComponentName(context, BadgeService::class.java)

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        listen()
    }

    /** starts following the music apps (again after notification access was given) */
    fun listen() {
        if (listening) return
        try {
            manager()?.addOnActiveSessionsChangedListener(sessions, me(), h)
            listening = true
            pick(manager()?.getActiveSessions(me()))
        } catch (_: Exception) {   // no notification access yet
            listening = false
            pick(null)
        }
    }

    override fun onDetachedFromWindow() {
        if (listening) try { manager()?.removeOnActiveSessionsChangedListener(sessions) } catch (_: Exception) {}
        listening = false
        try { ctrl?.unregisterCallback(cb) } catch (_: Exception) {}
        ctrl = null
        super.onDetachedFromWindow()
    }

    /** the session that is playing, else the most recent one */
    private fun pick(list: List<MediaController>?) {
        val all = list ?: try { manager()?.getActiveSessions(me()) } catch (_: Exception) { null } ?: emptyList()
        val best = all.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: all.firstOrNull()
        if (best?.sessionToken != ctrl?.sessionToken) {
            try { ctrl?.unregisterCallback(cb) } catch (_: Exception) {}
            ctrl = best
            try { best?.registerCallback(cb, h) } catch (_: Exception) {}
        }
        show()
    }

    private fun show() {
        val c = ctrl
        if (c == null) {
            art.setImageBitmap(null)
            title.text = if (Badges.connected || listening) "Nothing playing" else "🎵 Now playing"
            sub.text = if (Badges.connected || listening) "Tap to open your music app" else "Tap to allow notification access"
            play.text = "▶"
            return
        }
        val m = c.metadata
        val app = Apps.forPackage(c.packageName)?.label ?: c.packageName
        title.text = m?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: m?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) ?: app
        sub.text = listOfNotNull(m?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: m?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST), app)
            .filter { it.isNotBlank() }.distinct().joinToString(" · ")
        val bmp: Bitmap? = m?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: m?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: m?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        if (bmp != null) art.setImageBitmap(bmp) else art.setImageBitmap(Apps.forPackage(c.packageName)?.let { Icons.get(context, it) })
        play.text = if (c.playbackState?.state == PlaybackState.STATE_PLAYING) "⏸" else "▶"
    }

    private fun toggle() {
        val c = ctrl
        if (c == null) { openPlayer(); return }
        if (c.playbackState?.state == PlaybackState.STATE_PLAYING) c.transportControls.pause() else c.transportControls.play()
    }

    private fun openPlayer() {
        if (!listening && !Badges.connected) {
            context.toast("Allow Yogi Launcher, then come back")
            try {
                context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {
            }
            return
        }
        val c = ctrl
        try {
            if (c?.sessionActivity != null) { c.sessionActivity!!.send(); return }
            if (c != null) {
                context.packageManager.getLaunchIntentForPackage(c.packageName)?.let {
                    context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return
                }
            }
            context.startActivity(Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_MUSIC)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            context.toast("No music app found")
        }
    }

    private companion object {
        const val WRAP = LayoutParams.WRAP_CONTENT
    }
}

/** The flashlight, for "torch" in search. */
object Torch {
    @Volatile var on = false
    private var watching = false

    fun toggle(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 23) return false
        return try {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            if (!watching) {
                watching = true
                cm.registerTorchCallback(object : android.hardware.camera2.CameraManager.TorchCallback() {
                    override fun onTorchModeChanged(cameraId: String, enabled: Boolean) { on = enabled }
                }, Handler(Looper.getMainLooper()))
            }
            val id = cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return false
            cm.setTorchMode(id, !on)
            on = !on
            true
        } catch (_: Exception) {
            false
        }
    }
}

/** Typed things the search box can act on: a number, a timer, an alarm, a website, an email address, the torch. */
object QuickActions {
    class Action(val text: String, val run: (Context) -> Boolean)

    private val phone = Regex("^\\+?[0-9][0-9 ()-]{4,18}$")
    private val email = Regex("^[\\w.+-]+@[\\w-]+(\\.[\\w-]+)+$")
    private val site = Regex("^(https?://)?([\\w-]+\\.)+[a-z]{2,}(/\\S*)?$", RegexOption.IGNORE_CASE)
    private val timer = Regex("^(?:timer\\s*)?(\\d{1,3})\\s*(s|sec|secs|seconds?|m|min|mins|minutes?|h|hr|hrs|hours?)(?:\\s*timer)?$")
    private val timerOnly = Regex("^timer\\s*(\\d{1,3})$")
    private val alarm = Regex("^(alarm\\s*)?(\\d{1,2})(?:[:.](\\d{2}))?\\s*(am|pm)?(\\s*alarm)?$")

    private fun start(ctx: Context, i: Intent): Boolean = try {
        ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
    } catch (_: Exception) {
        ctx.toast("No app can do this"); false
    }

    fun find(q0: String): List<Action> {
        val q = q0.trim()
        val ql = q.lowercase()
        val out = ArrayList<Action>()
        if (phone.matches(q) && q.count { it.isDigit() } >= 5) {
            val n = q.filter { it.isDigit() || it == '+' }
            out.add(Action("📞  Call $n") { start(it, Intent(Intent.ACTION_DIAL, android.net.Uri.parse("tel:" + android.net.Uri.encode(n)))) })
            out.add(Action("💬  Message $n") { start(it, Intent(Intent.ACTION_SENDTO, android.net.Uri.parse("smsto:" + android.net.Uri.encode(n)))) })
            out.add(Action("👤  Save $n as a contact") {
                start(it, Intent(Intent.ACTION_INSERT).setType(android.provider.ContactsContract.Contacts.CONTENT_TYPE)
                    .putExtra(android.provider.ContactsContract.Intents.Insert.PHONE, n))
            })
        }
        if (email.matches(q)) out.add(Action("✉  Write to $q") { start(it, Intent(Intent.ACTION_SENDTO, android.net.Uri.parse("mailto:$q"))) })
        else if (site.matches(q) && !q.contains(' ') && !ql.endsWith(".apk")) {
            val url = if (ql.startsWith("http")) q else "https://$q"
            out.add(Action("🌐  Open $q") { start(it, Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) })
        }
        val tm = timer.matchEntire(ql)
        val to = timerOnly.matchEntire(ql)
        if (tm != null || to != null) {
            val n = (tm?.groupValues?.get(1) ?: to!!.groupValues[1]).toInt()
            val u = tm?.groupValues?.get(2) ?: "m"
            val secs = when {
                u.startsWith("h") -> n * 3600
                u.startsWith("s") -> n
                else -> n * 60
            }
            val label = when {
                u.startsWith("h") -> "$n hour" + (if (n == 1) "" else "s")
                u.startsWith("s") -> "$n second" + (if (n == 1) "" else "s")
                else -> "$n minute" + (if (n == 1) "" else "s")
            }
            if (secs in 1..86399) out.add(Action("⏱  Start a $label timer") {
                start(it, Intent(android.provider.AlarmClock.ACTION_SET_TIMER)
                    .putExtra(android.provider.AlarmClock.EXTRA_LENGTH, secs)
                    .putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true))
            })
        }
        val am = alarm.matchEntire(ql)
        if (am != null && (am.groupValues[1].isNotEmpty() || am.groupValues[5].isNotEmpty() || am.groupValues[4].isNotEmpty() ||
                am.groupValues[3].isNotEmpty() && ql.contains(':'))) {
            var hr = am.groupValues[2].toInt()
            val min = am.groupValues[3].ifEmpty { "0" }.toInt()
            val ap = am.groupValues[4]
            if (ap == "pm" && hr < 12) hr += 12
            if (ap == "am" && hr == 12) hr = 0
            if (hr in 0..23 && min in 0..59) {
                val shown = String.format(java.util.Locale.US, "%d:%02d", if (hr % 12 == 0) 12 else hr % 12, min) + if (hr < 12) " am" else " pm"
                out.add(Action("⏰  Set an alarm for $shown") {
                    start(it, Intent(android.provider.AlarmClock.ACTION_SET_ALARM)
                        .putExtra(android.provider.AlarmClock.EXTRA_HOUR, hr)
                        .putExtra(android.provider.AlarmClock.EXTRA_MINUTES, min))
                })
            }
        }
        if (ql in setOf("torch", "flashlight", "flash", "light", "tor", "flash light", "torch light", "टर्च", "बत्ती")) {
            out.add(Action(if (Torch.on) "🔦  Turn the flashlight off" else "🔦  Turn the flashlight on") { c ->
                if (!Torch.toggle(c)) c.toast("This phone's flashlight can't be switched from here")
                false
            })
        }
        return out
    }
}
