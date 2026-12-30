package com.example.floatingk

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.view.KeyEvent
import org.json.JSONArray
import org.json.JSONObject

/** خطوة واحدة داخل الزر: ضغطة شاشة أو مفتاح أو زر من جهاز */
data class Step(
    var type: String = TYPE_KEY,
    var key: String = "K",
    var device: String = "",
    var dkey: String = "KEY_VOLUMEUP",
    var x: Int = 0,
    var y: Int = 0,
    var rawX: Int = -1,
    var rawY: Int = -1,
    var holdMs: Int = 40,
    var delayMs: Int = 0,           // انتظار قبل الخطوة
    var parallel: Boolean = false,  // تبدأ مع الخطوة السابقة بنفس اللحظة
    var pkg: String = "",           // لنوع تشغيل تطبيق: اسم الحزمة
    var url: String = "",           // رابط اختياري يفتح (داخل التطبيق لو محدد)
    var x2: Int = 0,                // نهاية السحبة (لنوع drag)
    var y2: Int = 0,
    var rec: String = ""            // تسجيل لمسات (لنوع rec): أسطر F dt t,c,v ...
) {
    /** مدة تنفيذ الخطوة تقريباً بالمللي ثانية */
    fun durationMs(): Int = when (type) {
        TYPE_REC -> {
            val last = rec.lineSequence().lastOrNull { it.startsWith("F ") }
            ((last?.split(" ")?.getOrNull(1)?.toLongOrNull() ?: 0L) / 1000L).toInt() + 20
        }
        TYPE_DRAG -> holdMs + 30
        else -> holdMs
    }

    fun summary(): String {
        val core = when (type) {
            TYPE_TAP -> "ضغطة شاشة ($x, $y)"
            TYPE_DEVKEY -> "زر $dkey من [$device]"
            TYPE_APP -> "تشغيل " + (if (url.isNotBlank()) url else pkg)
            TYPE_DRAG -> "سحب ($x, $y) إلى ($x2, $y2) خلال ${holdMs}ms"
            TYPE_REC -> "تشغيل تسجيل لمسات (" + rec.lineSequence().count { it.startsWith("F ") } + " إطار)"
            else -> "مفتاح $key"
        }
        return core + " | مدة ${holdMs}ms" +
            (if (parallel) " | مع السابقة" else "") +
            (if (delayMs > 0) " | انتظار ${delayMs}ms" else "")
    }

    fun toJson(): JSONObject = JSONObject()
        .put("type", type).put("key", key).put("device", device).put("dkey", dkey)
        .put("x", x).put("y", y).put("rawX", rawX).put("rawY", rawY)
        .put("holdMs", holdMs).put("delayMs", delayMs).put("parallel", parallel)
        .put("pkg", pkg).put("url", url)
        .put("x2", x2).put("y2", y2).put("rec", rec)

    companion object {
        const val TYPE_KEY = "key"
        const val TYPE_TAP = "tap"
        const val TYPE_DEVKEY = "devkey"
        const val TYPE_APP = "app"
        const val TYPE_DRAG = "drag"
        const val TYPE_REC = "rec"

        fun fromJson(o: JSONObject) = Step(
            type = o.optString("type", TYPE_KEY),
            key = o.optString("key", "K"),
            device = o.optString("device", ""),
            dkey = o.optString("dkey", "KEY_VOLUMEUP"),
            x = o.optInt("x", 0),
            y = o.optInt("y", 0),
            rawX = o.optInt("rawX", -1),
            rawY = o.optInt("rawY", -1),
            holdMs = o.optInt("holdMs", 40),
            delayMs = o.optInt("delayMs", 0),
            parallel = o.optBoolean("parallel", false),
            pkg = o.optString("pkg", ""),
            url = o.optString("url", ""),
            x2 = o.optInt("x2", 0),
            y2 = o.optInt("y2", 0),
            rec = o.optString("rec", "")
        )
    }
}

/** زر عائم واحد: عدة خطوات تنفّذ لما تضغطه */
data class BtnCfg(
    var id: String,
    var label: String = "K",
    var steps: MutableList<Step> = mutableListOf(Step()),
    var holdMode: Boolean = false,   // ثبّت كل الخطوات طالما إصبعك على الزر
    var auto: Boolean = false,       // تكرار تلقائي
    var intervalMs: Int = 100,
    var autoToggle: Boolean = false, // تشغيل/إيقاف بلمسة بدل المسك
    var allTogether: Boolean = false, // كل الخطوات بنفس اللحظة (مثل زر واحد)
    var color: Int = 0,              // لون الزر RGB (0 = تلقائي حسب النوع)
    var opacity: Int = 87,           // الشفافية 10..100
    var size: Int = 56,
    var posX: Int = 40,
    var posY: Int = 300,
    var kind: String = KIND_BTN,        // زر أو مربع تتبع
    var padMode: Int = 0,               // 0 ماوس، 1 أنالوج Xbox، 2 أنالوج PS4
    var padSens: Int = 100,             // حساسية %
    var padClick: Boolean = true,       // لمسة سريعة = كليك (للماوس)
    var passThrough: Boolean = false,   // لمس الزر يلمس اللي تحته بالشاشة
    var slideTrigger: Boolean = false,  // الإصبع الماسك اللعبة لو دخل الزر يضغطه بدون ما ترفعه
    var anchorX: Int = 0,               // نقطة الكاميرا في اللعبة (لوضع الكاميرا بالسحب)
    var anchorY: Int = 0,
    var anchorRawX: Int = -1,
    var anchorRawY: Int = -1,
    var zone: Int = 400,                // حجم منطقة الكاميرا بالبكسل
    var invX: Boolean = false,          // عكس المحور الأفقي
    var invY: Boolean = false           // عكس المحور الرأسي
) {
    fun summary(): String {
        if (kind == KIND_PAD) {
            val m = when (padMode) {
                0 -> "ماوس"
                1 -> "أنالوج Xbox"
                2 -> "أنالوج PS4"
                3 -> "كاميرا بالسحب"
                else -> "جيروسكوب حقيقي"
            }
            return "مربع تتبع ($m) حساسية $padSens%"
        }
        val core = if (steps.size == 1) steps[0].summary() else "${steps.size} خطوات"
        val extra = when {
            auto -> " | تكرار كل ${intervalMs}ms" + (if (autoToggle) " (تشغيل/إيقاف)" else "")
            holdMode -> " | ثبات"
            else -> ""
        }
        return core + (if (allTogether && steps.size > 1) " | مع بعض" else "") + extra
    }

    /** لون الزر الفعلي (RGB) */
    fun effectiveColor(): Int {
        if (color != 0) return color and 0xFFFFFF
        if (kind == KIND_PAD) return 0x00ACC1
        return if (steps.size > 1) 0x00897B else when (steps.firstOrNull()?.type) {
            Step.TYPE_TAP -> 0xE65100
            Step.TYPE_DEVKEY -> 0x6A1B9A
            Step.TYPE_APP -> 0x2E7D32
            else -> 0x1E88E5
        }
    }

    /** لون النص: أسود لو الزر فاتح */
    fun labelColor(): Int {
        val c = effectiveColor()
        val lum = (0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)) / 255.0
        return if (lum > 0.72) Color.BLACK else Color.WHITE
    }

    fun toJson(): JSONObject {
        val arr = JSONArray()
        steps.forEach { arr.put(it.toJson()) }
        return JSONObject()
            .put("id", id).put("label", label).put("steps", arr)
            .put("holdMode", holdMode).put("auto", auto)
            .put("intervalMs", intervalMs).put("autoToggle", autoToggle)
            .put("allTogether", allTogether).put("color", color).put("opacity", opacity)
            .put("kind", kind).put("padMode", padMode).put("padSens", padSens)
            .put("padClick", padClick).put("passThrough", passThrough).put("slideTrigger", slideTrigger)
            .put("anchorX", anchorX).put("anchorY", anchorY)
            .put("anchorRawX", anchorRawX).put("anchorRawY", anchorRawY)
            .put("zone", zone).put("invX", invX).put("invY", invY)
            .put("size", size).put("posX", posX).put("posY", posY)
    }

    companion object {
        const val KIND_BTN = "btn"
        const val KIND_PAD = "pad"

        fun fromJson(o: JSONObject): BtnCfg {
            val steps = mutableListOf<Step>()
            val arr = o.optJSONArray("steps")
            if (arr != null && arr.length() > 0) {
                for (i in 0 until arr.length()) steps.add(Step.fromJson(arr.getJSONObject(i)))
            } else {
                // ترحيل من النسخ القديمة (زر بإجراء واحد)
                steps.add(Step.fromJson(o))
            }
            return BtnCfg(
                id = o.getString("id"),
                label = o.optString("label", "K"),
                steps = steps,
                holdMode = o.optBoolean("holdMode", false),
                auto = o.optBoolean("auto", false),
                intervalMs = o.optInt("intervalMs", 100),
                autoToggle = o.optBoolean("autoToggle", false),
                allTogether = o.optBoolean("allTogether", false),
                color = o.optInt("color", 0),
                opacity = o.optInt("opacity", 87).coerceIn(10, 100),
                size = o.optInt("size", 56),
                posX = o.optInt("posX", 40),
                posY = o.optInt("posY", 300),
                kind = o.optString("kind", KIND_BTN),
                padMode = o.optInt("padMode", 0),
                padSens = o.optInt("padSens", 100),
                padClick = o.optBoolean("padClick", true),
                passThrough = o.optBoolean("passThrough", false),
                slideTrigger = o.optBoolean("slideTrigger", false),
                anchorX = o.optInt("anchorX", 0),
                anchorY = o.optInt("anchorY", 0),
                anchorRawX = o.optInt("anchorRawX", -1),
                anchorRawY = o.optInt("anchorRawY", -1),
                zone = o.optInt("zone", 400),
                invX = o.optBoolean("invX", false),
                invY = o.optBoolean("invY", false)
            )
        }
    }
}

/** قاعدة ريماب: تحويل زر/محور/ماوس من جهاز إلى زر أو لمس أو كاميرا */
data class RRule(
    var id: String,
    var type: String = TYPE_K2K,
    var src: String = "",               // اسم جهاز المصدر (يد، كيبورد، ماوس)
    var a: Int = 0,                     // كود المصدر 1 (زر/محور/REL_X)
    var b: Int = 0,
    var c: Int = 0,
    var d: Int = 0,
    var dst: String = "",               // جهاز الوجهة (للزر/المحور)
    var dcode: Int = 0,                 // كود الوجهة
    var inv: Boolean = false,
    var x: Int = 0,                     // نقطة اللمس / مركز الجويستك / نقطة الكاميرا (بالشاشة)
    var y: Int = 0,
    var rawX: Int = -1,
    var rawY: Int = -1,
    var radius: Int = 150,              // نصف قطر الجويستك بالبكسل
    var zone: Int = 400,                // منطقة الكاميرا بالبكسل
    var sens: Int = 100,                // حساسية الكاميرا %
    var damp: Int = 0,                  // تخفيف تسارع السرعات العالية 0..100
    var slowR: Int = 0,                 // نصف قطر منطقة التباطؤ حول منتصف الشاشة (بكسل)
    var slowF: Int = 40                 // سرعة الأيم داخل المنطقة %
) {
    fun summary(): String = when (type) {
        TYPE_K2K -> "زر $a من [$src] ← زر $dcode في [$dst]"
        TYPE_K2T -> "زر $a من [$src] ← ضغطة لمس ($x, $y)"
        TYPE_A2A -> "محور $a من [$src] ← محور $dcode في [$dst]"
        TYPE_KS -> "أزرار ($a,$b,$c,$d) من [$src] ← جويستك لمس ($x, $y)"
        TYPE_AS -> "عصا ($a,$b) من [$src] ← جويستك لمس ($x, $y)"
        TYPE_RC -> "ماوس [$src] ← كاميرا حساسية $sens%" +
            (if (slowR > 0) " | تباطؤ $slowF% حول المنتصف" else "")
        else -> "عصا يمين ($a,$b) من [$src] ← كاميرا حساسية $sens%"
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("type", type).put("src", src)
        .put("a", a).put("b", b).put("c", c).put("d", d)
        .put("dst", dst).put("dcode", dcode).put("inv", inv)
        .put("x", x).put("y", y).put("rawX", rawX).put("rawY", rawY)
        .put("radius", radius).put("zone", zone).put("sens", sens)
        .put("damp", damp).put("slowR", slowR).put("slowF", slowF)

    companion object {
        const val TYPE_K2K = "k2k"
        const val TYPE_K2T = "k2tap"
        const val TYPE_A2A = "a2a"
        const val TYPE_KS = "keys2stick"
        const val TYPE_AS = "axes2stick"
        const val TYPE_RC = "rel2cam"
        const val TYPE_AC = "axes2cam"

        fun fromJson(o: JSONObject) = RRule(
            id = o.getString("id"),
            type = o.optString("type", TYPE_K2K),
            src = o.optString("src", ""),
            a = o.optInt("a", 0), b = o.optInt("b", 0), c = o.optInt("c", 0), d = o.optInt("d", 0),
            dst = o.optString("dst", ""),
            dcode = o.optInt("dcode", 0),
            inv = o.optBoolean("inv", false),
            x = o.optInt("x", 0), y = o.optInt("y", 0),
            rawX = o.optInt("rawX", -1), rawY = o.optInt("rawY", -1),
            radius = o.optInt("radius", 150), zone = o.optInt("zone", 400),
            sens = o.optInt("sens", 100), damp = o.optInt("damp", 0),
            slowR = o.optInt("slowR", 0), slowF = o.optInt("slowF", 40)
        )
    }
}

/** ملف إعدادات للعبة معيّنة */
data class Profile(
    var id: String,
    var name: String,
    var pkg: String = "",
    var buttons: MutableList<BtnCfg> = mutableListOf(),
    var remapOn: Boolean = false,
    var remap: MutableList<RRule> = mutableListOf()
) {
    fun toJson(): JSONObject {
        val arr = JSONArray()
        buttons.forEach { arr.put(it.toJson()) }
        val ra = JSONArray()
        remap.forEach { ra.put(it.toJson()) }
        return JSONObject().put("id", id).put("name", name).put("pkg", pkg).put("buttons", arr)
            .put("remapOn", remapOn).put("remap", ra)
    }

    companion object {
        fun fromJson(o: JSONObject): Profile {
            val b = mutableListOf<BtnCfg>()
            val arr = o.optJSONArray("buttons")
            if (arr != null) for (i in 0 until arr.length()) b.add(BtnCfg.fromJson(arr.getJSONObject(i)))
            val rm = mutableListOf<RRule>()
            val ra = o.optJSONArray("remap")
            if (ra != null) for (i in 0 until ra.length()) rm.add(RRule.fromJson(ra.getJSONObject(i)))
            return Profile(
                o.getString("id"), o.optString("name", "ملف"), o.optString("pkg", ""), b,
                o.optBoolean("remapOn", false), rm
            )
        }
    }
}

object Store {
    private fun prefs(c: Context): SharedPreferences =
        c.getSharedPreferences("cfg", Context.MODE_PRIVATE)

    fun mode(c: Context): String =
        prefs(c).getString("mode", KeySender.MODE_SHIZUKU) ?: KeySender.MODE_SHIZUKU

    fun setMode(c: Context, m: String) = prefs(c).edit().putString("mode", m).apply()

    fun separate(c: Context): Boolean = prefs(c).getBoolean("separate", true)

    fun setSeparate(c: Context, v: Boolean) = prefs(c).edit().putBoolean("separate", v).apply()

    fun autoSwitch(c: Context): Boolean = prefs(c).getBoolean("autoSwitch", false)

    fun setAutoSwitch(c: Context, v: Boolean) = prefs(c).edit().putBoolean("autoSwitch", v).apply()

    /** زر الإخفاء السريع الصغير */
    fun toggleBubble(c: Context): Boolean = prefs(c).getBoolean("toggleBubble", true)

    fun setToggleBubble(c: Context, v: Boolean) = prefs(c).edit().putBoolean("toggleBubble", v).apply()

    /** مراقبة اللمس الخام عشان نقدر نضغط الزر العائم وانت ماسك اللعبة */
    fun watchTouch(c: Context): Boolean = prefs(c).getBoolean("watchTouch", true)

    fun setWatchTouch(c: Context, v: Boolean) = prefs(c).edit().putBoolean("watchTouch", v).apply()

    fun bubblePos(c: Context, defX: Int, defY: Int): Pair<Int, Int> =
        prefs(c).getInt("bubbleX", defX) to prefs(c).getInt("bubbleY", defY)

    fun setBubblePos(c: Context, x: Int, y: Int) =
        prefs(c).edit().putInt("bubbleX", x).putInt("bubbleY", y).apply()

    fun hideOutside(c: Context): Boolean = prefs(c).getBoolean("hideOutside", false)

    fun setHideOutside(c: Context, v: Boolean) = prefs(c).edit().putBoolean("hideOutside", v).apply()

    /** الأجهزة الافتراضية المحفوظة (مفاتيح الـ presets) */
    fun vdevs(c: Context): MutableList<String> {
        val s = prefs(c).getString("vdevs", "") ?: ""
        return s.split(",").filter { it.isNotBlank() }.toMutableList()
    }

    fun setVdevs(c: Context, l: List<String>) =
        prefs(c).edit().putString("vdevs", l.joinToString(",")).apply()

    // ---------- الملفات (Profiles) ----------

    @Synchronized
    private fun writeProfiles(c: Context, list: List<Profile>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        prefs(c).edit().putString("profiles", arr.toString()).apply()
    }

    @Synchronized
    private fun readProfiles(c: Context): MutableList<Profile> {
        val p = prefs(c)
        val s = p.getString("profiles", null)
        val out = mutableListOf<Profile>()
        if (s != null) {
            try {
                val arr = JSONArray(s)
                for (i in 0 until arr.length()) out.add(Profile.fromJson(arr.getJSONObject(i)))
            } catch (_: Exception) {
            }
        }
        if (out.isEmpty()) {
            // ترحيل الأزرار القديمة لملف افتراضي
            val btns = mutableListOf<BtnCfg>()
            val old = p.getString("buttons", null)
            if (old != null) {
                try {
                    val arr = JSONArray(old)
                    for (i in 0 until arr.length()) btns.add(BtnCfg.fromJson(arr.getJSONObject(i)))
                } catch (_: Exception) {
                }
            } else {
                btns.add(BtnCfg(id = "b1"))
            }
            out.add(Profile("p1", "الافتراضي", "", btns))
            writeProfiles(c, out)
            p.edit().putString("active", "p1").apply()
        }
        return out
    }

    fun profiles(c: Context): List<Profile> = readProfiles(c)

    fun activeId(c: Context): String {
        val l = readProfiles(c)
        val id = prefs(c).getString("active", null)
        return if (id != null && l.any { it.id == id }) id else l[0].id
    }

    fun active(c: Context): Profile {
        val id = activeId(c)
        return readProfiles(c).first { it.id == id }
    }

    fun setActive(c: Context, id: String) = prefs(c).edit().putString("active", id).apply()

    @Synchronized
    fun addProfile(c: Context, name: String, copyButtons: Boolean): Profile {
        val l = readProfiles(c)
        val buttons = if (copyButtons) {
            active(c).buttons.map { BtnCfg.fromJson(it.toJson()) }.toMutableList()
        } else {
            mutableListOf(BtnCfg(id = "b" + System.currentTimeMillis()))
        }
        val p = Profile("p" + System.currentTimeMillis(), name, "", buttons)
        if (copyButtons) {
            val src = active(c)
            p.remap = src.remap.map { RRule.fromJson(it.toJson()) }.toMutableList()
            p.remapOn = src.remapOn
        }
        l.add(p)
        writeProfiles(c, l)
        setActive(c, p.id)
        return p
    }

    @Synchronized
    fun deleteProfile(c: Context, id: String) {
        val l = readProfiles(c)
        if (l.size <= 1) return
        l.removeAll { it.id == id }
        writeProfiles(c, l)
        if (activeId(c) == id || l.none { it.id == activeId(c) }) setActive(c, l[0].id)
    }

    @Synchronized
    fun updateProfile(c: Context, id: String, name: String?, pkg: String?) {
        val l = readProfiles(c)
        l.firstOrNull { it.id == id }?.let {
            if (name != null) it.name = name
            if (pkg != null) it.pkg = pkg
        }
        writeProfiles(c, l)
    }

    // ---------- الريماب للملف الحالي ----------

    fun remapRules(c: Context): MutableList<RRule> = active(c).remap

    fun remapOn(c: Context): Boolean = active(c).remapOn

    @Synchronized
    fun saveRemap(c: Context, rules: List<RRule>, on: Boolean? = null) {
        val l = readProfiles(c)
        val id = activeId(c)
        val p = l.first { it.id == id }
        p.remap = rules.toMutableList()
        if (on != null) p.remapOn = on
        writeProfiles(c, l)
    }

    // ---------- أزرار الملف الحالي ----------

    @Synchronized
    fun load(c: Context): MutableList<BtnCfg> = active(c).buttons

    @Synchronized
    fun save(c: Context, list: List<BtnCfg>) {
        val l = readProfiles(c)
        val id = activeId(c)
        l.first { it.id == id }.buttons = list.toMutableList()
        writeProfiles(c, l)
    }

    @Synchronized
    fun upsert(c: Context, cfg: BtnCfg) {
        val l = load(c)
        val i = l.indexOfFirst { it.id == cfg.id }
        if (i >= 0) l[i] = cfg else l.add(cfg)
        save(c, l)
    }

    @Synchronized
    fun delete(c: Context, id: String) {
        save(c, load(c).filter { it.id != id })
    }

    // ---------- مفاتيح أندرويد ----------

    /** يقبل: حرف (K)، أو اسم (VOLUME_UP / KEYCODE_VOLUME_UP)، أو رقم الكود */
    fun parseKeyCode(s: String): Int {
        val t = s.trim().uppercase()
        if (t.isEmpty()) return 0
        if (t.all { it.isDigit() }) return t.toIntOrNull() ?: 0
        val name = if (t.startsWith("KEYCODE_")) t else "KEYCODE_$t"
        return KeyEvent.keyCodeFromString(name)
    }

    private val scan: Map<Int, Int> = buildScan()

    private fun buildScan(): Map<Int, Int> {
        val m = HashMap<Int, Int>()
        fun row(letters: String, start: Int) {
            letters.forEachIndexed { i, ch -> m[KeyEvent.KEYCODE_A + (ch - 'A')] = start + i }
        }
        row("QWERTYUIOP", 16)
        row("ASDFGHJKL", 30)
        row("ZXCVBNM", 44)
        for (d in 1..9) m[KeyEvent.KEYCODE_0 + d] = 1 + d
        m[KeyEvent.KEYCODE_0] = 11
        m[KeyEvent.KEYCODE_VOLUME_UP] = 115
        m[KeyEvent.KEYCODE_VOLUME_DOWN] = 114
        m[KeyEvent.KEYCODE_VOLUME_MUTE] = 113
        m[KeyEvent.KEYCODE_ENTER] = 28
        m[KeyEvent.KEYCODE_SPACE] = 57
        m[KeyEvent.KEYCODE_ESCAPE] = 1
        m[KeyEvent.KEYCODE_DEL] = 14
        m[KeyEvent.KEYCODE_TAB] = 15
        m[KeyEvent.KEYCODE_HOME] = 102
        m[KeyEvent.KEYCODE_BACK] = 158
        m[KeyEvent.KEYCODE_MENU] = 139
        m[KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE] = 164
        m[KeyEvent.KEYCODE_MEDIA_NEXT] = 163
        m[KeyEvent.KEYCODE_MEDIA_PREVIOUS] = 165
        m[KeyEvent.KEYCODE_DPAD_UP] = 103
        m[KeyEvent.KEYCODE_DPAD_DOWN] = 108
        m[KeyEvent.KEYCODE_DPAD_LEFT] = 105
        m[KeyEvent.KEYCODE_DPAD_RIGHT] = 106
        return m
    }

    fun scanCodeFor(keyCode: Int): Int = scan[keyCode] ?: 0

    // ---------- أكواد Linux (للأجهزة) ----------

    private val keyTable: Map<String, Int> = buildKeyTable()

    private fun buildKeyTable(): Map<String, Int> {
        val m = HashMap<String, Int>()
        fun row(letters: String, start: Int) {
            letters.forEachIndexed { i, ch -> m[ch.toString()] = start + i }
        }
        row("QWERTYUIOP", 16)
        row("ASDFGHJKL", 30)
        row("ZXCVBNM", 44)
        for (d in 1..9) m[d.toString()] = 1 + d
        m["0"] = 11
        for (f in 1..10) m["F$f"] = 58 + f
        m["F11"] = 87; m["F12"] = 88
        m["ESC"] = 1; m["MINUS"] = 12; m["EQUAL"] = 13; m["BACKSPACE"] = 14; m["TAB"] = 15
        m["ENTER"] = 28; m["LEFTCTRL"] = 29; m["LEFTSHIFT"] = 42; m["RIGHTSHIFT"] = 54
        m["LEFTALT"] = 56; m["SPACE"] = 57; m["CAPSLOCK"] = 58
        m["HOME"] = 102; m["UP"] = 103; m["PAGEUP"] = 104; m["LEFT"] = 105; m["RIGHT"] = 106
        m["END"] = 107; m["DOWN"] = 108; m["PAGEDOWN"] = 109; m["INSERT"] = 110; m["DELETE"] = 111
        m["MUTE"] = 113; m["VOLUMEDOWN"] = 114; m["VOLUMEUP"] = 115; m["POWER"] = 116
        m["MENU"] = 139; m["BACK"] = 158
        m["NEXTSONG"] = 163; m["PLAYPAUSE"] = 164; m["PREVIOUSSONG"] = 165
        return m
    }

    private val btnTable: Map<String, Int> = mapOf(
        "SOUTH" to 304, "A" to 304, "EAST" to 305, "B" to 305, "C" to 306,
        "NORTH" to 307, "X" to 307, "WEST" to 308, "Y" to 308, "Z" to 309,
        "TL" to 310, "TR" to 311, "TL2" to 312, "TR2" to 313,
        "SELECT" to 314, "START" to 315, "MODE" to 316, "THUMBL" to 317, "THUMBR" to 318,
        "DPAD_UP" to 544, "DPAD_DOWN" to 545, "DPAD_LEFT" to 546, "DPAD_RIGHT" to 547
    )

    /** كل أسماء Linux الكاملة (KEY_* و BTN_*) */
    private val fullKeys: Map<String, Int> by lazy { (KeyNames.keys + KeyNames.buttons).toMap() }

    private val aliasTable: Map<String, Int> = mapOf(
        "CROSS" to 304, "CIRCLE" to 305, "TRIANGLE" to 307, "SQUARE" to 308,
        "L1" to 310, "R1" to 311, "L2" to 312, "R2" to 313,
        "SHARE" to 314, "OPTIONS" to 315, "PS" to 316, "L3" to 317, "R3" to 318
    )

    /** يقبل: رقم (115 أو 0x73)، أو اسم مثل KEY_VOLUMEUP / BTN_SOUTH / CROSS / L1 */
    fun linuxCode(s: String): Int {
        val t = s.trim().uppercase()
        if (t.isEmpty()) return 0
        t.toIntOrNull()?.let { return it }
        if (t.startsWith("0X")) t.substring(2).toIntOrNull(16)?.let { return it }
        if (t.startsWith("BTN_")) return btnTable[t.removePrefix("BTN_")] ?: fullKeys[t] ?: 0
        if (t.startsWith("KEY_")) return keyTable[t.removePrefix("KEY_")] ?: fullKeys[t] ?: 0
        return aliasTable[t] ?: keyTable[t] ?: btnTable[t] ?: fullKeys["KEY_$t"] ?: fullKeys["BTN_$t"] ?: 0
    }
}
