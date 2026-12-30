package com.example.floatingk

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DevInfo(
    val name: String,
    val node: String,
    val vendor: String,
    val product: String,
    val isTouch: Boolean
)

/** أنواع الأجهزة الافتراضية (تنعمل بأداة uinput حقت النظام) */
object VirtualPresets {
    class Spec(val key: String, val label: String, val name: String, val json: String)

    private fun absInfo(code: Int, value: Int, min: Int, max: Int): JSONObject =
        JSONObject().put("code", code).put(
            "info",
            JSONObject().put("value", value).put("minimum", min).put("maximum", max)
                .put("fuzz", 0).put("flat", 0).put("resolution", 0)
        )

    private fun build(
        name: String, vid: Int, pid: Int, bus: String,
        keys: List<Int>, abs: List<JSONObject>
    ): String {
        val conf = JSONArray()
        val evs = if (abs.isEmpty()) listOf(1) else listOf(1, 3)
        conf.put(JSONObject().put("type", 100).put("data", JSONArray(evs)))
        conf.put(JSONObject().put("type", 101).put("data", JSONArray(keys)))
        if (abs.isNotEmpty()) {
            conf.put(JSONObject().put("type", 103).put("data", JSONArray(abs.map { it.getInt("code") })))
        }
        val absArr = JSONArray()
        abs.forEach { absArr.put(it) }
        return JSONObject()
            .put("id", 1).put("command", "register").put("name", name)
            .put("vid", vid).put("pid", pid).put("bus", bus)
            .put("configuration", conf).put("abs_info", absArr)
            .put("ff_effects_max", 0).toString()
    }

    private val padKeys = listOf(304, 305, 307, 308, 310, 311, 312, 313, 314, 315, 316, 317, 318, 544, 545, 546, 547)

    private fun ps4() = Spec(
        "ps4", "يد سوني PS4 (DualShock 4)", "Wireless Controller",
        build(
            "Wireless Controller", 0x054c, 0x09cc, "bluetooth", padKeys,
            listOf(
                absInfo(0, 128, 0, 255), absInfo(1, 128, 0, 255),
                absInfo(2, 128, 0, 255), absInfo(5, 128, 0, 255),
                absInfo(3, 0, 0, 255), absInfo(4, 0, 0, 255),
                absInfo(16, 0, -1, 1), absInfo(17, 0, -1, 1)
            )
        )
    )

    private fun xbox() = Spec(
        "xbox", "يد Xbox 360", "Microsoft X-Box 360 pad",
        build(
            "Microsoft X-Box 360 pad", 0x045e, 0x028e, "usb", padKeys,
            listOf(
                absInfo(0, 0, -32768, 32767), absInfo(1, 0, -32768, 32767),
                absInfo(3, 0, -32768, 32767), absInfo(4, 0, -32768, 32767),
                absInfo(2, 0, 0, 255), absInfo(5, 0, 0, 255),
                absInfo(16, 0, -1, 1), absInfo(17, 0, -1, 1)
            )
        )
    )

    private fun mouse() = Spec(
        "mouse", "ماوس افتراضي", "FloatingK Mouse",
        JSONObject()
            .put("id", 1).put("command", "register").put("name", "FloatingK Mouse")
            .put("vid", 0x18d1).put("pid", 0x2c42).put("bus", "usb")
            .put(
                "configuration",
                JSONArray()
                    .put(JSONObject().put("type", 100).put("data", JSONArray(listOf(1, 2))))
                    .put(JSONObject().put("type", 101).put("data", JSONArray(listOf(272, 273, 274))))
                    .put(JSONObject().put("type", 102).put("data", JSONArray(listOf(0, 1, 8))))
            )
            .put("abs_info", JSONArray()).put("ff_effects_max", 0).toString()
    )

    private fun keyboard() = Spec(
        "kbd", "كيبورد", "Virtual Keyboard",
        build("Virtual Keyboard", 0x18d1, 0x2c40, "usb", (1..248).toList(), emptyList())
    )

    /** كيبورد داخلي للتطبيق (للروت): يرسل مفاتيح بسرعة بدون ما نشغّل أمر input كل مرة */
    private fun fkbd() = Spec(
        "fkbd", "FloatingK Keyboard", "FloatingK Keyboard",
        build("FloatingK Keyboard", 0x18d1, 0x2c41, "usb", (1..248).toList(), emptyList())
    )

    val all: List<Spec> by lazy { listOf(ps4(), xbox(), keyboard(), mouse()) }

    fun get(key: String): Spec? =
        all.firstOrNull { it.key == key } ?: (if (key == "fkbd") fkbd() else null)
}

/**
 * يرسل أزرار (EV_KEY) مباشرة لجهاز إدخال معيّن بالاسم (رفع الصوت، يد، كيبورد...)،
 * ويقدر ينشئ أجهزة افتراضية. يحتاج shell أو روت.
 */
class DeviceHub(private val sh: ShellApi, private val is64: Boolean) {

    private val nodes = HashMap<String, String>()
    private val writers = HashMap<String, OutputStream>()
    private val virtuals = HashMap<String, Process>()

    fun list(): List<DevInfo> = parse(sh.run("cat /proc/bus/input/devices"))

    /** اسم حزمة التطبيق المفتوح حالياً */
    fun foreground(): String {
        val out = sh.run("dumpsys activity activities | grep -E 'ResumedActivity'")
        return Regex("u\\d+ ([\\w.]+)/").find(out)?.groupValues?.get(1) ?: ""
    }

    fun names(): List<String> =
        list().filter { !it.isTouch && it.name != "FloatingK Keyboard" }.map { it.name }.distinct()

    private fun parse(text: String): List<DevInfo> {
        val out = ArrayList<DevInfo>()
        for (block in text.split(Regex("\\n\\s*\\n"))) {
            var name = ""
            var node: String? = null
            var vendor = ""
            var product = ""
            var ev = ""
            var abs = ""
            for (line in block.lines()) {
                val l = line.trim()
                if (l.startsWith("N:")) {
                    name = Regex("Name=\"(.*)\"").find(l)?.groupValues?.get(1) ?: ""
                } else if (l.startsWith("H:")) {
                    node = Regex("event\\d+").find(l)?.value
                } else if (l.startsWith("I:")) {
                    vendor = Regex("Vendor=(\\w+)").find(l)?.groupValues?.get(1) ?: ""
                    product = Regex("Product=(\\w+)").find(l)?.groupValues?.get(1) ?: ""
                } else {
                    val m = Regex("^B:\\s*([A-Z]+)=(.*)$").find(l)
                    if (m != null) {
                        if (m.groupValues[1] == "EV") ev = m.groupValues[2]
                        if (m.groupValues[1] == "ABS") abs = m.groupValues[2]
                    }
                }
            }
            if (node == null || name.isEmpty()) continue
            if (ev.isEmpty() || !Evdev.bitSet(ev, 1)) continue   // لازم يدعم EV_KEY
            val touch = abs.isNotEmpty() && Evdev.bitSet(abs, Evdev.ABS_MT_POSITION_X)
            out.add(DevInfo(name, "/dev/input/$node", vendor, product, touch))
        }
        return out
    }

    private val misses = HashMap<String, Long>()
    private var lastRefresh = 0L

    /**
     * يرجع ملف الجهاز. نحمي الجوال من عاصفة أوامر: لو الجهاز مو موجود أو الكتابة تفشل
     * ما نعيد قراءة /proc كل ضغطة (كل قراءة تشغّل عملية).
     */
    @Synchronized
    private fun nodeFor(name: String, refresh: Boolean): String {
        val now = System.currentTimeMillis()
        if (!refresh) nodes[name]?.let { return it }
        val missUntil = misses[name]
        if (missUntil != null && now < missUntil) error("الجهاز غير متاح حالياً: $name")
        if (refresh && now - lastRefresh < 2000) error("تعذر الكتابة للجهاز: $name")
        if (refresh) lastRefresh = now
        val d = list().firstOrNull { it.name == name }
        if (d == null) {
            misses[name] = now + 3000
            error("الجهاز غير موجود: $name")
        }
        misses.remove(name)
        nodes[name] = d.node
        return d.node
    }

    private fun frame(code: Int, value: Int): ByteArray {
        val sz = if (is64) 24 else 16
        val b = ByteBuffer.allocate(sz * 2).order(ByteOrder.nativeOrder())
        fun ev(t: Int, c: Int, v: Int) {
            if (is64) {
                b.putLong(0L); b.putLong(0L)
            } else {
                b.putInt(0); b.putInt(0)
            }
            b.putShort(t.toShort()); b.putShort(c.toShort()); b.putInt(v)
        }
        ev(1, code, value)
        ev(0, 0, 0)
        return b.array()
    }

    fun nodePath(name: String): String = nodeFor(name, false)

    private fun frameMulti(codes: List<Int>, value: Int): ByteArray {
        val sz = if (is64) 24 else 16
        val b = ByteBuffer.allocate(sz * (codes.size + 1)).order(ByteOrder.nativeOrder())
        fun ev(t: Int, c: Int, v: Int) {
            if (is64) {
                b.putLong(0L); b.putLong(0L)
            } else {
                b.putInt(0); b.putInt(0)
            }
            b.putShort(t.toShort()); b.putShort(c.toShort()); b.putInt(v)
        }
        codes.forEach { ev(1, it, value) }
        ev(0, 0, 0)
        return b.array()
    }

    @Synchronized
    private fun writeFrame(name: String, bytes: ByteArray) {
        var attempt = 0
        while (true) {
            val node = nodeFor(name, attempt > 0)
            try {
                val w = writers.getOrPut(node) { sh.openWriter(node) }
                w.write(bytes)
                w.flush()
                return
            } catch (e: IOException) {
                writers.remove(node)?.let { runCatching { it.close() } }
                attempt++
                if (attempt >= 2) throw e
            }
        }
    }

    /** value: 1 = ضغط، 0 = إفلات */
    fun key(name: String, code: Int, value: Int) = writeFrame(name, frame(code, value))

    /** عدة أزرار بإطار واحد (بنفس اللحظة) */
    fun keys(name: String, codes: List<Int>, value: Int) = writeFrame(name, frameMulti(codes, value))

    fun pressGroup(name: String, codes: List<Int>, holdMs: Long) {
        keys(name, codes, 1)
        try {
            Thread.sleep(holdMs.coerceAtLeast(10L))
        } finally {
            keys(name, codes, 0)
        }
    }

    fun press(name: String, code: Int, holdMs: Long) {
        key(name, code, 1)
        try {
            Thread.sleep(holdMs.coerceAtLeast(10L))
        } finally {
            key(name, code, 0)
        }
    }

    // ---------------------------------------------------------------- أجهزة افتراضية

    @Synchronized
    fun createVirtual(presetKey: String): String {
        val spec = VirtualPresets.get(presetKey) ?: error("نوع جهاز غير معروف: $presetKey")
        virtuals[spec.name]?.let { if (it.isAlive) return spec.name }
        val p = sh.spawn("uinput -")
        val log = StringBuffer()
        Thread {
            try {
                p.inputStream.bufferedReader().forEachLine { log.append(it).append('\n') }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true }.start()
        val o = p.outputStream
        o.write((spec.json + "\n").toByteArray())
        o.flush()
        virtuals[spec.name] = p
        val end = System.currentTimeMillis() + 3000
        while (System.currentTimeMillis() < end) {
            if (list().any { it.name == spec.name }) {
                nodes.remove(spec.name)
                misses.remove(spec.name)
                return spec.name
            }
            if (!p.isAlive) break
            Thread.sleep(150)
        }
        runCatching { p.destroy() }
        virtuals.remove(spec.name)
        val err = log.toString().trim().take(300)
        error("ما ظهر الجهاز الافتراضي. " + (if (err.isEmpty()) "تأكد أن أمر uinput موجود (أندرويد 10+)" else err))
    }

    @Synchronized
    fun destroyVirtual(name: String) {
        virtuals.remove(name)?.let { runCatching { it.destroy() } }
        nodes.remove(name)
    }

    @Synchronized
    fun close() {
        writers.values.forEach { runCatching { it.close() } }
        writers.clear()
        virtuals.values.forEach { runCatching { it.destroy() } }
        virtuals.clear()
        nodes.clear()
        sh.close()
    }
}
