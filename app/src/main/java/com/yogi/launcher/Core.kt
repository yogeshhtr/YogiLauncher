package com.yogi.launcher

import android.os.Build

/**
 * Yogi Launcher's core logic. On 64-bit ARM phones with Android 9+ it runs in Blood (the core folder, built into
 * libyogicore.so); on every other phone, or if the library fails its self-test, the same logic runs in Kotlin.
 * Both give the same answers (core/core_tests.blood and the checks below hold for both).
 */
object Core {
    /** true when the Blood library loaded and passed its self-test */
    @Volatile var blood = false
        private set

    /** "Blood (arm64)" or "Kotlin" — shown in Settings → About. */
    val engine: String get() = if (blood) "Blood (arm64)" else "Kotlin"

    init {
        blood = try {
            if (Build.VERSION.SDK_INT >= 28 && Build.SUPPORTED_ABIS.contains("arm64-v8a")) {
                System.loadLibrary("yogicore")
                // the launcher is the home screen: only use the library when it answers correctly
                version() == 1 && nCalc("2+2".toByteArray()) == 4.0 && nCommand("ls".toByteArray()) == 3 &&
                    nFuzzy("whatsapp".toByteArray(), "whtsap".toByteArray()) && nSpan(45 * 60_000L) == "45 min"
            } else false
        } catch (_: Throwable) {
            false
        }
    }

    // ---- Blood (jni.blood)
    @JvmName("version") private external fun version(): Int
    @JvmName("calc") private external fun nCalc(expr: ByteArray): Double
    @JvmName("fuzzy") private external fun nFuzzy(name: ByteArray, query: ByteArray): Boolean
    @JvmName("rank") private external fun nRank(names: ByteArray, query: ByteArray, max: Int): ByteArray?
    @JvmName("batteryLeft") private external fun nBatteryLeft(level: Long, l0: Long, t0: Long, now: Long): Long
    @JvmName("spanNative") private external fun nSpan(ms: Long): String?
    @JvmName("command") private external fun nCommand(line: ByteArray): Int

    private inline fun <T> safe(blood: () -> T, kotlin: () -> T): T =
        if (this.blood) try { blood() } catch (_: Throwable) { kotlin() } else kotlin()

    /** "2+2" → 4.0; null when it is not a sum. */
    fun calc(expr: String): Double? {
        val t = expr.replace('×', '*').replace('÷', '/')
        val v = safe({ nCalc(t.toByteArray()) }, { Calc.evalKotlin(t) ?: Double.NaN })
        return if (v.isNaN()) null else v
    }

    /** Typo-friendly: "whtsap" finds WhatsApp. Both lower case. */
    fun fuzzy(name: String, q: String): Boolean = safe({ nFuzzy(name.toByteArray(), q.toByteArray()) }, { Fuzzy.closeKotlin(name, q) })

    /** Indexes of the names that fit q, best first: starts with it, then a word starts with it, then close (typos). */
    fun rank(names: List<String>, q: String, max: Int): List<Int> {
        val ql = q.lowercase()
        if (ql.isEmpty()) return emptyList()
        val low = names.map { it.lowercase().replace('\n', ' ') }
        return safe({
            val r = nRank(low.joinToString("\n").toByteArray(), ql.toByteArray(), max) ?: ByteArray(0)
            (0 until r.size / 2).map { (r[2 * it].toInt() and 0xFF) or ((r[2 * it + 1].toInt() and 0xFF) shl 8) }
        }, { rankKotlin(low, ql, max) })
    }

    /** Time left (ms) from the drain since unplugging, or -1. */
    fun batteryLeft(level: Int, l0: Int, t0: Long, now: Long): Long =
        safe({ nBatteryLeft(level.toLong(), l0.toLong(), t0, now) }, { batteryLeftKotlin(level.toLong(), l0.toLong(), t0, now) })

    /** "9 h 20 min" */
    fun span(ms: Long): String = safe({ nSpan(ms) ?: spanKotlin(ms) }, { spanKotlin(ms) })

    /** The text-mode command (see TextHome.run); 0 = not a command. */
    fun command(line: String): Int = safe({ nCommand(line.toByteArray()) }, { commandKotlin(line) })

    // ---- Kotlin (same rules as core.blood)

    private fun fit(name: String, q: String): Int = when {
        name.startsWith(q) -> 0
        (1 until name.length).any { name[it - 1] == ' ' && name.startsWith(q, it) } -> 1
        Fuzzy.closeKotlin(name, q) -> 2
        else -> 3
    }

    private fun rankKotlin(names: List<String>, q: String, max: Int): List<Int> {
        val tiers = names.map { fit(it, q) }
        val out = ArrayList<Int>()
        for (t in 0..2) for (i in tiers.indices) if (tiers[i] == t && out.size < max) out.add(i)
        return out
    }

    private fun batteryLeftKotlin(level: Long, l0: Long, t0: Long, now: Long): Long {
        if (level < 0 || l0 < 0 || t0 <= 0) return -1
        val dropped = l0 - level
        val took = now - t0
        if (dropped < 2 || took < 20 * 60_000L) return -1
        return level * (took / dropped)
    }

    private fun spanKotlin(ms: Long): String {
        val m = if (ms > 0) ms / 60_000 else 0
        val d = m / (60 * 24)
        val h = (m / 60) % 24
        val mm = m % 60
        return when {
            d > 0 -> "$d d $h h"
            h > 0 -> "$h h $mm min"
            else -> "$mm min"
        }
    }

    private fun commandKotlin(line: String): Int {
        val c = line.trim()
        val verb = c.substringBefore(' ')
        val hasArg = c.length > verb.length
        when (c) {
            "help", "?" -> return 1
            "clear", "cls" -> return 2
            "ls", "dir", "apps" -> return 3
            "files" -> return 4
            "pin", "pin file", "pin files" -> return 5
            "pin folder", "pin dir" -> return 6
            "pwd" -> return 8
            "cd", "cd ~", "cd /" -> return 9
            "cd .." -> return 10
            "news", "notifications" -> return 14
            "torch", "flash", "light" -> return 16
            "battery", "batt" -> return 17
            "time", "date" -> return 18
            "lock" -> return 19
            "library", "lib" -> return 20
            "settings" -> return 21
            "gui", "exit", "normal" -> return 24
        }
        when (verb) {
            "unpin", "rm" -> return 7
            "cd" -> return 11
            "cat" -> return 12
            "open" -> return 13
            "call" -> return if (hasArg) 15 else 0
            "theme" -> return 22
            "size" -> return 23
            "search" -> return if (hasArg) 25 else 0
        }
        if (c.length == 1 && c[0] in '1'..'9') return 26
        return 0
    }
}
