package com.example.floatingk

import rikka.shizuku.Shizuku
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** هدف الضغطة: إحداثيات الشاشة + (اختياري) إحداثيات اللمس الخام + بيانات الشاشة الحالية */
class Target(
    val x: Int, val y: Int,
    val rawX: Int, val rawY: Int,
    val dw: Int, val dh: Int, val rot: Int
)

/** حدث إدخال واحد (type, code, value) */
class Ev(val t: Int, val c: Int, val v: Int)

/** نقطة لمس محجوزة (slot + tracking id + إحداثيات خام) لتكرار المحرك الأصلي */
class Reserved(val path: String, val slot: Int, val tid: Int, val rx: Int, val ry: Int)

/** تشغيل أوامر وفتح ملفات: محلي (shell عبر Shizuku) أو عبر الروت (su). */
interface ShellApi {
    fun run(cmd: String): String
    fun openWriter(path: String): OutputStream
    fun openReader(path: String): InputStream
    fun spawn(cmd: String): Process
    fun close()
}

class LocalShell : ShellApi {
    override fun run(cmd: String): String {
        val p = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
        val s = p.inputStream.bufferedReader().readText()
        p.waitFor()
        return s
    }

    override fun openWriter(path: String): OutputStream = FileOutputStream(path)
    override fun openReader(path: String): InputStream = FileInputStream(path)
    override fun spawn(cmd: String): Process =
        ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()

    override fun close() {}
}

class RootShell : ShellApi {
    private val procs = ArrayList<Process>()

    override fun run(cmd: String): String {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val s = p.inputStream.bufferedReader().readText()
        p.waitFor()
        return s
    }

    @Synchronized
    override fun openWriter(path: String): OutputStream {
        val p = ProcessBuilder("su", "-c", "cat > $path").redirectErrorStream(true).start()
        procs.add(p)
        return p.outputStream
    }

    @Synchronized
    override fun openReader(path: String): InputStream {
        val p = ProcessBuilder("su", "-c", "cat $path").start()
        procs.add(p)
        return p.inputStream
    }

    @Synchronized
    override fun spawn(cmd: String): Process {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        procs.add(p)
        return p
    }

    @Synchronized
    override fun close() {
        procs.forEach { runCatching { it.destroy() } }
        procs.clear()
    }
}

/** نفس RootShell بس عن طريق Shizuku (عملية shell عن بعد). نستعملها من داخل التطبيق. */
class ShizukuShell : ShellApi {
    private val procs = ArrayList<Process>()

    private fun newProc(cmd: String): Process {
        val m = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java
        )
        m.isAccessible = true
        return m.invoke(null, arrayOf("sh", "-c", cmd), null, null) as Process
    }

    override fun run(cmd: String): String {
        val p = newProc("( $cmd ) 2>&1")
        val s = p.inputStream.bufferedReader().readText()
        p.waitFor()
        return s
    }

    @Synchronized
    override fun openWriter(path: String): OutputStream {
        val p = newProc("cat > $path")
        procs.add(p)
        return p.outputStream
    }

    @Synchronized
    override fun openReader(path: String): InputStream {
        val p = newProc("cat $path")
        procs.add(p)
        return p.inputStream
    }

    @Synchronized
    override fun spawn(cmd: String): Process {
        val p = newProc("( $cmd ) 2>&1")
        procs.add(p)
        return p
    }

    @Synchronized
    override fun close() {
        procs.forEach { runCatching { it.destroy() } }
        procs.clear()
    }
}

object Evdev {
    const val EV_SYN = 0
    const val EV_ABS = 3
    const val SYN_REPORT = 0
    const val ABS_MT_SLOT = 0x2f
    const val ABS_MT_TOUCH_MAJOR = 0x30
    const val ABS_MT_POSITION_X = 0x35
    const val ABS_MT_POSITION_Y = 0x36
    const val ABS_MT_TRACKING_ID = 0x39
    const val ABS_MT_PRESSURE = 0x3a

    class Info(val path: String, val maxX: Int, val maxY: Int, val maxSlot: Int)

    /** يحوّل قائمة أحداث لبايتات struct input_event جاهزة للكتابة */
    fun frame(is64: Boolean, evs: List<Ev>): ByteArray {
        val sz = if (is64) 24 else 16
        val b = ByteBuffer.allocate(sz * evs.size).order(ByteOrder.nativeOrder())
        for (x in evs) {
            if (is64) {
                b.putLong(0L); b.putLong(0L)
            } else {
                b.putInt(0); b.putInt(0)
            }
            b.putShort(x.t.toShort()); b.putShort(x.c.toShort()); b.putInt(x.v)
        }
        return b.array()
    }

    /** يفحص bit في قناع hex مثل: "0 0 1000003 0" */
    fun bitSet(mask: String, bit: Int): Boolean {
        val words = mask.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return false
        val wordBits = if (words.size > 1) words[1].length * 4 else 64
        val idxFromEnd = bit / wordBits
        if (idxFromEnd >= words.size) return false
        val w = try {
            java.lang.Long.parseUnsignedLong(words[words.size - 1 - idxFromEnd], 16)
        } catch (_: Exception) {
            return false
        }
        return ((w ushr (bit % wordBits)) and 1L) == 1L
    }

    /** يختار ملف شاشة اللمس من /proc/bus/input/devices */
    fun pickTouchNode(text: String): String? {
        var best: String? = null
        var bestScore = -1
        for (block in text.split(Regex("\\n\\s*\\n"))) {
            var name = ""
            var node: String? = null
            var abs = ""
            var prop = ""
            for (line in block.lines()) {
                val l = line.trim()
                if (l.startsWith("N:")) {
                    name = Regex("Name=\"(.*)\"").find(l)?.groupValues?.get(1) ?: ""
                } else if (l.startsWith("H:")) {
                    node = Regex("event\\d+").find(l)?.value
                } else {
                    val m = Regex("^B:\\s*([A-Z]+)=(.*)$").find(l)
                    if (m != null) {
                        if (m.groupValues[1] == "ABS") abs = m.groupValues[2]
                        if (m.groupValues[1] == "PROP") prop = m.groupValues[2]
                    }
                }
            }
            if (node == null || abs.isEmpty()) continue
            if (!bitSet(abs, ABS_MT_POSITION_X) || !bitSet(abs, ABS_MT_POSITION_Y) ||
                !bitSet(abs, ABS_MT_SLOT)
            ) continue
            var score = 1
            if (prop.isNotEmpty() && bitSet(prop, 1)) score += 10
            val ln = name.lowercase()
            if (ln.contains("touch") || ln.contains("ts")) score += 5
            if (score > bestScore) {
                bestScore = score
                best = "/dev/input/$node"
            }
        }
        return best
    }

    fun parseCaps(path: String, text: String): Info? {
        fun range(label: String): Pair<Int, Int>? {
            val m = Regex(label + "\\s*:\\s*value\\s+-?\\d+,\\s*min\\s+(-?\\d+),\\s*max\\s+(-?\\d+)")
                .find(text) ?: return null
            return m.groupValues[1].toInt() to m.groupValues[2].toInt()
        }
        val x = range("ABS_MT_POSITION_X")
        val y = range("ABS_MT_POSITION_Y")
        val s = range("ABS_MT_SLOT")
        if (x == null || y == null) return null
        return Info(path, x.second, y.second, s?.second ?: 9)
    }

    /** يحوّل إحداثيات الشاشة الحالية لإحداثيات اللمس الخام حسب دوران الشاشة */
    fun toRaw(x: Int, y: Int, dw: Int, dh: Int, rot: Int, i: Info): Pair<Int, Int> {
        if (dw <= 0 || dh <= 0 || i.maxX <= 0 || i.maxY <= 0) {
            error("تعذر تحويل الإحداثيات. اختر الموقع بزر (اختيار الموقع من الشاشة)")
        }
        val fx = x.toFloat() / dw
        val fy = y.toFloat() / dh
        val rx: Float
        val ry: Float
        when (rot) {
            1 -> { ry = fx * i.maxY; rx = (1f - fy) * i.maxX }
            2 -> { rx = (1f - fx) * i.maxX; ry = (1f - fy) * i.maxY }
            3 -> { ry = (1f - fx) * i.maxY; rx = fy * i.maxX }
            else -> { rx = fx * i.maxX; ry = fy * i.maxY }
        }
        return rx.toInt().coerceIn(0, i.maxX) to ry.toInt().coerceIn(0, i.maxY)
    }
}

/**
 * يحقن لمس حقيقي في ملف شاشة اللمس نفسه (/dev/input/eventN) بنقطة (slot) إضافية،
 * فيندمج مع إصبعك الماسك للأيم بدون ما يقطعه. يحتاج shell أو روت.
 */
class TouchInjector(private val sh: ShellApi, private val is64: Boolean) {

    private class E(val t: Int, val c: Int, val v: Int)

    private var info: Evdev.Info? = null
    private var out: OutputStream? = null
    private val active = HashMap<Int, Int>()   // keyId -> slot
    private var tid = 5000

    @Volatile private var capX = -1
    @Volatile private var capY = -1
    @Volatile private var capRun = false
    private var capIn: InputStream? = null

    @Synchronized
    private fun discover(): Evdev.Info {
        info?.let { return it }
        val devs = sh.run("cat /proc/bus/input/devices")
        val path = Evdev.pickTouchNode(devs)
            ?: error("ما لقيت شاشة اللمس في /proc/bus/input/devices")
        var caps = sh.run("getevent -pl $path")
        var i = Evdev.parseCaps(path, caps)
        if (i == null) {
            caps = sh.run("getevent -lp $path")
            i = Evdev.parseCaps(path, caps)
        }
        val res = i ?: Evdev.Info(path, 0, 0, 9)
        info = res
        return res
    }

    @Synchronized
    private fun ensure(): Evdev.Info {
        val i = discover()
        if (out == null) out = sh.openWriter(i.path)
        return i
    }

    fun diagnose(): String {
        val i = ensure()
        return "الملف: ${i.path}\nمدى X: 0..${i.maxX}\nمدى Y: 0..${i.maxY}\nأعلى slot: ${i.maxSlot}\n" +
            "معمارية: " + (if (is64) "64" else "32") + " بت"
    }

    private fun frame(vararg e: E): ByteArray {
        val sz = if (is64) 24 else 16
        val b = ByteBuffer.allocate(sz * e.size).order(ByteOrder.nativeOrder())
        for (x in e) {
            if (is64) {
                b.putLong(0L); b.putLong(0L)
            } else {
                b.putInt(0); b.putInt(0)
            }
            b.putShort(x.t.toShort()); b.putShort(x.c.toShort()); b.putInt(x.v)
        }
        return b.array()
    }

    private fun write(bytes: ByteArray) {
        val o = out ?: error("ملف اللمس غير مفتوح")
        try {
            o.write(bytes)
            o.flush()
        } catch (t: java.io.IOException) {
            out = null
            throw t
        }
    }

    private fun resolve(t: Target, i: Evdev.Info): Pair<Int, Int> =
        if (t.rawX >= 0 && t.rawY >= 0) t.rawX to t.rawY
        else Evdev.toRaw(t.x, t.y, t.dw, t.dh, t.rot, i)

    @Synchronized
    fun down(keyId: Int, t: Target) {
        val i = ensure()
        if (i.maxSlot <= 0) error("شاشة اللمس ما تدعم لمس متعدد")
        val (rx, ry) = resolve(t, i)
        var slot = i.maxSlot
        while (slot > 0 && active.containsValue(slot)) slot--
        active[keyId]?.let { up(keyId) }
        tid = if (tid > 60000) 5000 else tid + 1
        active[keyId] = slot
        write(
            frame(
                E(Evdev.EV_ABS, Evdev.ABS_MT_SLOT, slot),
                E(Evdev.EV_ABS, Evdev.ABS_MT_TRACKING_ID, tid),
                E(Evdev.EV_ABS, Evdev.ABS_MT_POSITION_X, rx),
                E(Evdev.EV_ABS, Evdev.ABS_MT_POSITION_Y, ry),
                E(Evdev.EV_ABS, Evdev.ABS_MT_TOUCH_MAJOR, 6),
                E(Evdev.EV_ABS, Evdev.ABS_MT_PRESSURE, 80),
                E(Evdev.EV_SYN, Evdev.SYN_REPORT, 0)
            )
        )
    }

    @Synchronized
    fun up(keyId: Int) {
        val slot = active.remove(keyId) ?: return
        write(
            frame(
                E(Evdev.EV_ABS, Evdev.ABS_MT_SLOT, slot),
                E(Evdev.EV_ABS, Evdev.ABS_MT_TRACKING_ID, -1),
                E(Evdev.EV_SYN, Evdev.SYN_REPORT, 0)
            )
        )
    }

    fun tap(keyId: Int, t: Target, holdMs: Long) {
        down(keyId, t)
        try {
            Thread.sleep(holdMs.coerceAtLeast(10L))
        } finally {
            up(keyId)
        }
    }

    @Synchronized
    fun devicePath(): String = discover().path

    /** يحوّل مستطيل بإحداثيات الشاشة لمستطيل بإحداثيات اللمس الخام [x0,y0,x1,y1] */
    @Synchronized
    fun rectToRaw(x0: Int, y0: Int, x1: Int, y1: Int, dw: Int, dh: Int, rot: Int): IntArray {
        val i = discover()
        val pts = listOf(
            Evdev.toRaw(x0, y0, dw, dh, rot, i), Evdev.toRaw(x1, y0, dw, dh, rot, i),
            Evdev.toRaw(x0, y1, dw, dh, rot, i), Evdev.toRaw(x1, y1, dw, dh, rot, i)
        )
        return intArrayOf(
            pts.minOf { it.first }, pts.minOf { it.second },
            pts.maxOf { it.first }, pts.maxOf { it.second }
        )
    }

    /** يحجز slot للمس بدون ما يكتب شي (للمحرك الأصلي اللي يكرر الإطارات بنفسه) */
    @Synchronized
    fun reserve(keyId: Int, t: Target): Reserved {
        val i = discover()
        if (i.maxSlot <= 0) error("شاشة اللمس ما تدعم لمس متعدد")
        val (rx, ry) = resolve(t, i)
        active.remove(keyId)
        var slot = i.maxSlot
        while (slot > 0 && active.containsValue(slot)) slot--
        tid = if (tid > 60000) 5000 else tid + 1
        active[keyId] = slot
        return Reserved(i.path, slot, tid, rx, ry)
    }

    @Synchronized
    fun ranges(): IntArray {
        val i = discover()
        return intArrayOf(i.maxX, i.maxY)
    }

    /** إحداثيات خام لنقطة */
    @Synchronized
    fun resolvePoint(t: Target): Pair<Int, Int> = resolve(t, discover())

    /** يحجز slot لمفتاح (لإعادة تشغيل تسجيل بدون ما يتعارض مع أصابعك) */
    @Synchronized
    fun reserveSlot(keyId: Int): Int {
        val i = discover()
        var slot = i.maxSlot
        while (slot > 0 && active.containsValue(slot)) slot--
        active[keyId] = slot
        return slot
    }

    @Synchronized
    fun newTid(): Int {
        tid = if (tid > 60000) 5000 else tid + 1
        return tid
    }

    @Synchronized
    fun releaseKeys(ids: List<Int>) {
        ids.forEach { active.remove(it) }
    }

    /** ينزل عدة أصابع في إطار واحد (SYN_REPORT واحد) عشان تنضغط بنفس اللحظة */
    @Synchronized
    fun downGroup(items: List<Pair<Int, Target>>) {
        val i = ensure()
        if (i.maxSlot <= 0) error("شاشة اللمس ما تدعم لمس متعدد")
        val evs = ArrayList<E>()
        for ((keyId, t) in items) {
            val (rx, ry) = resolve(t, i)
            if (active.containsKey(keyId)) up(keyId)
            var slot = i.maxSlot
            while (slot > 0 && active.containsValue(slot)) slot--
            tid = if (tid > 60000) 5000 else tid + 1
            active[keyId] = slot
            evs.add(E(Evdev.EV_ABS, Evdev.ABS_MT_SLOT, slot))
            evs.add(E(Evdev.EV_ABS, Evdev.ABS_MT_TRACKING_ID, tid))
            evs.add(E(Evdev.EV_ABS, Evdev.ABS_MT_POSITION_X, rx))
            evs.add(E(Evdev.EV_ABS, Evdev.ABS_MT_POSITION_Y, ry))
            evs.add(E(Evdev.EV_ABS, Evdev.ABS_MT_TOUCH_MAJOR, 6))
            evs.add(E(Evdev.EV_ABS, Evdev.ABS_MT_PRESSURE, 80))
        }
        evs.add(E(Evdev.EV_SYN, Evdev.SYN_REPORT, 0))
        write(frame(*evs.toTypedArray()))
    }

    /** يرفع عدة أصابع في إطار واحد */
    @Synchronized
    fun upGroup(keyIds: List<Int>) {
        val evs = ArrayList<E>()
        for (k in keyIds) {
            val slot = active.remove(k) ?: continue
            evs.add(E(Evdev.EV_ABS, Evdev.ABS_MT_SLOT, slot))
            evs.add(E(Evdev.EV_ABS, Evdev.ABS_MT_TRACKING_ID, -1))
        }
        if (evs.isEmpty()) return
        evs.add(E(Evdev.EV_SYN, Evdev.SYN_REPORT, 0))
        write(frame(*evs.toTypedArray()))
    }

    fun tapGroup(items: List<Pair<Int, Target>>, holdMs: Long) {
        downGroup(items)
        try {
            Thread.sleep(holdMs.coerceAtLeast(10L))
        } finally {
            upGroup(items.map { it.first })
        }
    }

    // ---------- التقاط إحداثيات اللمس الخام (للاختيار من الشاشة) ----------
    @Synchronized
    fun startCapture() {
        val i = discover()
        stopCapture()
        capX = -1
        capY = -1
        val inp = sh.openReader(i.path)
        capIn = inp
        capRun = true
        val size = if (is64) 24 else 16
        val th = Thread {
            try {
                val buf = ByteArray(size)
                while (capRun) {
                    var n = 0
                    while (n < size) {
                        val r = inp.read(buf, n, size - n)
                        if (r < 0) return@Thread
                        n += r
                    }
                    val bb = ByteBuffer.wrap(buf).order(ByteOrder.nativeOrder())
                    bb.position(if (is64) 16 else 8)
                    val type = bb.short.toInt() and 0xFFFF
                    val code = bb.short.toInt() and 0xFFFF
                    val value = bb.int
                    if (type == Evdev.EV_ABS) {
                        if (code == Evdev.ABS_MT_POSITION_X) capX = value
                        if (code == Evdev.ABS_MT_POSITION_Y) capY = value
                    }
                }
            } catch (_: Throwable) {
            }
        }
        th.isDaemon = true
        th.start()
    }

    @Synchronized
    fun stopCapture(): IntArray {
        capRun = false
        runCatching { capIn?.close() }
        capIn = null
        return intArrayOf(capX, capY)
    }

    @Synchronized
    fun close() {
        capRun = false
        runCatching { out?.close() }
        out = null
        runCatching { capIn?.close() }
        capIn = null
        sh.close()
    }
}
