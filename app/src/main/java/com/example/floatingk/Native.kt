package com.example.floatingk

import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * يدير مساعد C++ (libfkd.so) اللي يشتغل بصلاحية root أو shell:
 *  - تكرار تلقائي دقيق (ضغطات شاشة، أزرار أجهزة، مفاتيح، سحب، إعادة تسجيل)
 *  - مراقبة اللمس الخام (لمس الزر وانت ماسك اللعبة، تمرير اللمس، الانزلاق على الزر)
 *  - تسجيل لمسات الإصبع
 *  - مربعات تتبع (ماوس / أنالوج)
 */
class NativeLoops(
    private val sh: ShellApi,
    private val is64: Boolean,
    private val touch: TouchInjector,
    private val hub: DeviceHub
) {
    /** type: 0 ضغطة شاشة، 1 زر جهاز، 2 مفتاح عادي (كيبورد افتراضي)، 3 سحب، 4 تشغيل تسجيل */
    class NStep(
        val type: Int,
        val keyId: Int,
        val target: Target?,
        val device: String,
        val code: Int,
        val startMs: Long,
        val holdMs: Int,
        val target2: Target? = null,
        val extra: String = ""
    )

    /** مستطيل زر بإحداثيات الشاشة. flags: 1 تمرير اللمس، 2 انزلاق */
    class WRect(val id: Int, val x0: Int, val y0: Int, val x1: Int, val y1: Int, val flags: Int = 0)

    /** مربع تتبع. mode: 0 ماوس، 1 أنالوج Xbox، 2 أنالوج PS4، 3 كاميرا بالسحب، 4 جيروسكوب حقيقي */
    class PadSpec(
        val id: Int, val mode: Int,
        val x0: Int, val y0: Int, val x1: Int, val y1: Int,
        val dw: Int, val dh: Int, val rot: Int,
        val sens: Float, val click: Boolean,
        val ax: Int = 0, val ay: Int = 0, val axRaw: Int = -1, val ayRaw: Int = -1,
        val zone: Int = 400, val invX: Boolean = false, val invY: Boolean = false,
        val apk: String = ""
    )

    private class WatchArgs(
        val dw: Int, val dh: Int, val rot: Int, val rects: List<WRect>
    )

    private class Op(val offUs: Long, val path: String, val rel: Boolean, val evs: ArrayList<Ev>)
    private class LoopInfo(val keyIds: List<Int>)

    private var proc: Process? = null
    private var out: OutputStream? = null
    private val replies = LinkedBlockingQueue<String>()
    private val handles = HashMap<String, Int>()
    private val loops = HashMap<Int, LoopInfo>()
    private val pads = HashSet<Int>()
    private val padKeys = ArrayList<Int>()
    private val remapKeys = ArrayList<Int>()
    private var remapActive = false
    private var gyroUsed = false
    private var libPathUsed = ""
    @Volatile private var watchSink: ((Int, Boolean, Int) -> Unit)? = null
    private var lastWatch: WatchArgs? = null
    private val timer = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r).apply { isDaemon = true }
    }

    // ------------------------------------------------------------ اتصال بالمساعد

    private fun hex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        val d = "0123456789abcdef"
        for (x in b) {
            val v = x.toInt() and 0xFF
            sb.append(d[v shr 4]).append(d[v and 15])
        }
        return sb.toString()
    }

    @Synchronized
    private fun request(line: String, timeoutMs: Long = 3000): String {
        val o = out ?: error("المساعد مو شغّال")
        replies.clear()
        o.write((line + "\n").toByteArray())
        o.flush()
        return replies.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: error("انتهت مهلة رد المساعد")
    }

    @Synchronized
    private fun requestBatch(lines: List<String>, timeoutMs: Long = 20000): List<String> {
        val o = out ?: error("المساعد مو شغّال")
        replies.clear()
        val sb = StringBuilder()
        for (l in lines) sb.append(l).append('\n')
        o.write(sb.toString().toByteArray())
        o.flush()
        val res = ArrayList<String>()
        val end = System.currentTimeMillis() + timeoutMs
        while (res.size < lines.size) {
            val left = (end - System.currentTimeMillis()).coerceAtLeast(1L)
            res.add(replies.poll(left, TimeUnit.MILLISECONDS) ?: error("انتهت مهلة رد المساعد"))
        }
        return res
    }

    @Synchronized
    private fun ensureStarted(libPath: String) {
        val p = proc
        if (p != null && p.isAlive) return
        handles.clear()
        loops.clear()
        pads.clear()
        replies.clear()
        libPathUsed = libPath
        val dst = "/data/local/tmp/fkd_" + System.currentTimeMillis()
        val r = sh.run("rm -f /data/local/tmp/fkd_*; cp '$libPath' $dst && chmod 755 $dst && echo FKD_OK")
        if (!r.contains("FKD_OK")) error("تعذر تجهيز مساعد C++: " + r.trim().take(120))
        val np = sh.spawn(dst)
        proc = np
        out = np.outputStream
        Thread {
            try {
                np.inputStream.bufferedReader().forEachLine { l ->
                    if (l.startsWith("HIT ")) {
                        val parts = l.split(" ")
                        val id = if (parts.size >= 3) parts[2].toIntOrNull() else null
                        val kind = parts.getOrNull(3)?.toIntOrNull() ?: 0
                        if (id != null) watchSink?.invoke(id, parts[1] == "D", kind)
                    } else {
                        replies.put(l)
                    }
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true }.start()
        val pong = try {
            request("PING")
        } catch (t: Throwable) {
            runCatching { np.destroy() }
            proc = null
            throw t
        }
        if (!pong.startsWith("OK")) {
            runCatching { np.destroy() }
            proc = null
            error("مساعد C++ ما رد صح: $pong")
        }
        // دقة التوقيت: تدوير نشط 150 مايكرو ثانية قبل الموعد + أولوية realtime
        request("PREC 150 1")
        lastWatch?.let { w ->
            try {
                sendWatch(w)
            } catch (_: Throwable) {
            }
        }
    }

    private fun handleFor(path: String): Int = handles.getOrPut(path) {
        val r = request("OPEN $path")
        if (!r.startsWith("OK ")) error(r)
        r.substring(3).trim().toInt()
    }

    // ------------------------------------------------------------ بناء الأحداث

    private fun touchDown(r: Reserved) = listOf(
        Ev(Evdev.EV_ABS, Evdev.ABS_MT_SLOT, r.slot),
        Ev(Evdev.EV_ABS, Evdev.ABS_MT_TRACKING_ID, r.tid),
        Ev(Evdev.EV_ABS, Evdev.ABS_MT_POSITION_X, r.rx),
        Ev(Evdev.EV_ABS, Evdev.ABS_MT_POSITION_Y, r.ry),
        Ev(Evdev.EV_ABS, Evdev.ABS_MT_TOUCH_MAJOR, 6),
        Ev(Evdev.EV_ABS, Evdev.ABS_MT_PRESSURE, 80)
    )

    private fun touchUp(r: Reserved) = listOf(
        Ev(Evdev.EV_ABS, Evdev.ABS_MT_SLOT, r.slot),
        Ev(Evdev.EV_ABS, Evdev.ABS_MT_TRACKING_ID, -1)
    )

    private fun addOp(ops: ArrayList<Op>, off: Long, path: String, rel: Boolean, evs: List<Ev>) {
        val ex = ops.firstOrNull { it.offUs == off && it.path == path && it.rel == rel }
        if (ex != null) ex.evs.addAll(evs) else ops.add(Op(off, path, rel, ArrayList(evs)))
    }

    private fun dragOps(ops: ArrayList<Op>, s: NStep, keyIds: ArrayList<Int>) {
        val t1 = s.target ?: error("ما فيه بداية للسحبة")
        val t2 = s.target2 ?: error("ما فيه نهاية للسحبة")
        val r = touch.reserve(s.keyId, t1)
        keyIds.add(s.keyId)
        val end = touch.resolvePoint(t2)
        val tick = 8L
        val dur = s.holdMs.toLong().coerceAtLeast(16L)
        val n = (dur / tick).toInt().coerceAtLeast(1)
        val st = s.startMs * 1000
        addOp(ops, st, r.path, false, touchDown(r))
        for (k in 1..n) {
            val f = k.toFloat() / n
            val x = (r.rx + (end.first - r.rx) * f).toInt()
            val y = (r.ry + (end.second - r.ry) * f).toInt()
            addOp(
                ops, st + k * tick * 1000, r.path, false,
                listOf(
                    Ev(Evdev.EV_ABS, Evdev.ABS_MT_SLOT, r.slot),
                    Ev(Evdev.EV_ABS, Evdev.ABS_MT_POSITION_X, x),
                    Ev(Evdev.EV_ABS, Evdev.ABS_MT_POSITION_Y, y)
                )
            )
        }
        addOp(ops, st + (n + 1) * tick * 1000, r.path, true, touchUp(r))
    }

    private fun parseRec(text: String): List<Pair<Long, List<Ev>>> {
        val res = ArrayList<Pair<Long, List<Ev>>>()
        for (line in text.lineSequence()) {
            if (!line.startsWith("F ")) continue
            val parts = line.split(" ")
            val dt = parts.getOrNull(1)?.toLongOrNull() ?: continue
            val evs = ArrayList<Ev>()
            for (k in 2 until parts.size) {
                val c = parts[k].split(",")
                if (c.size != 3) continue
                val t = c[0].toIntOrNull()
                val cc = c[1].toIntOrNull()
                val v = c[2].toIntOrNull()
                if (t != null && cc != null && v != null) evs.add(Ev(t, cc, v))
            }
            res.add(dt to evs)
        }
        return res
    }

    private fun recOps(ops: ArrayList<Op>, s: NStep, keyIds: ArrayList<Int>) {
        val frames = parseRec(s.extra)
        if (frames.isEmpty()) error("ما فيه تسجيل. سجّل لمساتك أول")
        val path = touch.devicePath()
        val slotMap = HashMap<Int, Int>()
        val tidMap = HashMap<Int, Int>()
        val st = s.startMs * 1000
        for ((dt, evs) in frames) {
            val outEvs = ArrayList<Ev>()
            var rel = false
            for (e in evs) {
                if (e.t == Evdev.EV_SYN) continue
                if (e.t == Evdev.EV_ABS && e.c == Evdev.ABS_MT_SLOT) {
                    val m = slotMap.getOrPut(e.v) {
                        val key = s.keyId * 31 + e.v
                        keyIds.add(key)
                        touch.reserveSlot(key)
                    }
                    outEvs.add(Ev(e.t, e.c, m))
                } else if (e.t == Evdev.EV_ABS && e.c == Evdev.ABS_MT_TRACKING_ID) {
                    if (e.v < 0) {
                        rel = true
                        outEvs.add(e)
                    } else {
                        outEvs.add(Ev(e.t, e.c, tidMap.getOrPut(e.v) { touch.newTid() }))
                    }
                } else {
                    outEvs.add(e)
                }
            }
            if (outEvs.isNotEmpty()) addOp(ops, st + dt, path, rel, outEvs)
        }
    }

    // ------------------------------------------------------------ تكرار

    /** يشغّل تكرار. once = مرة وحدة (يوقف نفسه بعد ما يخلص). */
    @Synchronized
    fun start(libPath: String, loopId: Int, intervalMs: Long, steps: List<NStep>, once: Boolean = false) {
        ensureStarted(libPath)
        stop(loopId)
        val ops = ArrayList<Op>()
        val keyIds = ArrayList<Int>()
        try {
            for (s in steps) {
                val st = s.startMs * 1000
                val en = (s.startMs + s.holdMs) * 1000
                when (s.type) {
                    0 -> {
                        val tg = s.target ?: error("ما فيه هدف للضغطة")
                        val r = touch.reserve(s.keyId, tg)
                        keyIds.add(s.keyId)
                        addOp(ops, st, r.path, false, touchDown(r))
                        addOp(ops, en, r.path, true, touchUp(r))
                    }
                    3 -> dragOps(ops, s, keyIds)
                    4 -> recOps(ops, s, keyIds)
                    else -> {
                        val path = if (s.type == 2) {
                            // مفتاح عادي: عن طريق كيبورد افتراضي داخلي (code هنا = scancode)
                            hub.createVirtual("fkbd")
                            hub.nodePath("FloatingK Keyboard")
                        } else {
                            hub.nodePath(s.device)
                        }
                        addOp(ops, st, path, false, listOf(Ev(1, s.code, 1)))
                        addOp(ops, en, path, true, listOf(Ev(1, s.code, 0)))
                    }
                }
            }
            if (ops.isEmpty()) error("ما فيه شي ينفّذ")
            ops.sortBy { it.offUs }
            val lastOffMs = ops.last().offUs / 1000
            val intervalUs = (if (once) lastOffMs + 1000 else intervalMs) * 1000
            val lines = ArrayList<String>()
            lines.add("LB $loopId $intervalUs")
            for (op in ops) {
                val h = handleFor(op.path)
                op.evs.add(Ev(Evdev.EV_SYN, Evdev.SYN_REPORT, 0))
                lines.add(
                    "LA ${op.offUs} $h ${if (op.rel) 1 else 0} ${hex(Evdev.frame(is64, op.evs))}"
                )
            }
            lines.add("LE")
            val rs = requestBatch(lines)
            val bad = rs.firstOrNull { !it.startsWith("OK") }
            if (bad != null) error("فشل تشغيل التكرار: $bad")
            loops[loopId] = LoopInfo(keyIds)
            if (once) {
                timer.schedule(Runnable { stop(loopId) }, lastOffMs + 150, TimeUnit.MILLISECONDS)
            }
        } catch (t: Throwable) {
            touch.releaseKeys(keyIds)
            throw t
        }
    }

    @Synchronized
    fun stop(loopId: Int) {
        val info = loops.remove(loopId) ?: return
        try {
            request("STOP $loopId")
        } catch (_: Throwable) {
        }
        touch.releaseKeys(info.keyIds)
    }

    // ------------------------------------------------------------ مراقبة اللمس

    private fun sendWatch(w: WatchArgs) {
        val path = touch.devicePath()
        val sb = StringBuilder("WATCH $path ${w.rects.size}")
        for (r in w.rects) {
            val raw = touch.rectToRaw(r.x0, r.y0, r.x1, r.y1, w.dw, w.dh, w.rot)
            sb.append(' ').append(r.id).append(' ').append(raw[0]).append(' ').append(raw[1])
                .append(' ').append(raw[2]).append(' ').append(raw[3]).append(' ').append(r.flags)
        }
        val r = request(sb.toString())
        if (!r.startsWith("OK")) error("فشل تشغيل المراقبة: $r")
    }

    /** sink(id, down, kind): kind 0 إصبع ثاني، 1 تمرير اللمس، 2 انزلاق */
    @Synchronized
    fun watch(
        libPath: String, dw: Int, dh: Int, rot: Int, rects: List<WRect>,
        sink: (Int, Boolean, Int) -> Unit
    ) {
        ensureStarted(libPath)
        watchSink = sink
        val w = WatchArgs(dw, dh, rot, rects)
        lastWatch = w
        sendWatch(w)
    }

    @Synchronized
    fun unwatch() {
        lastWatch = null
        watchSink = null
        if (proc?.isAlive == true) {
            try {
                request("UNWATCH")
            } catch (_: Throwable) {
            }
        }
    }

    // ------------------------------------------------------------ تسجيل اللمس

    @Synchronized
    fun recStart(libPath: String) {
        ensureStarted(libPath)
        val r = request("REC " + touch.devicePath())
        if (!r.startsWith("OK")) error("فشل بدء التسجيل: $r")
    }

    /** يوقف التسجيل ويرجع الإطارات (أسطر F ...) */
    @Synchronized
    fun recStop(): String {
        val o = out ?: error("المساعد مو شغّال")
        replies.clear()
        o.write("RECSTOP\n".toByteArray())
        o.flush()
        val sb = StringBuilder()
        val end = System.currentTimeMillis() + 15000
        while (true) {
            val left = (end - System.currentTimeMillis()).coerceAtLeast(1L)
            val l = replies.poll(left, TimeUnit.MILLISECONDS) ?: error("انتهت مهلة إيقاف التسجيل")
            if (l == "RECEND") break
            if (l.startsWith("ERR")) error(l)
            if (l.startsWith("F ")) sb.append(l).append('\n')
        }
        return sb.toString().trim()
    }

    // ------------------------------------------------------------ مربعات التتبع

    @Synchronized
    fun padStart(libPath: String, p: PadSpec) {
        ensureStarted(libPath)
        val tpath = touch.devicePath()
        val raw = touch.rectToRaw(p.x0, p.y0, p.x1, p.y1, p.dw, p.dh, p.rot)
        val cmd: String = when (p.mode) {
            0 -> {
                hub.createVirtual("mouse")
                val outp = hub.nodePath("FloatingK Mouse")
                val rg = touch.ranges()
                val sx = p.dw.toFloat() / rg[0]
                val sy = p.dh.toFloat() / rg[1]
                val sw = p.dw.toFloat() / rg[1]
                val sh2 = p.dh.toFloat() / rg[0]
                val s = p.sens / 100f
                val m = when (p.rot) {
                    1 -> floatArrayOf(0f, sw * s, -sh2 * s, 0f)
                    2 -> floatArrayOf(-sx * s, 0f, 0f, -sy * s)
                    3 -> floatArrayOf(0f, -sw * s, sh2 * s, 0f)
                    else -> floatArrayOf(sx * s, 0f, 0f, sy * s)
                }
                "PADM ${p.id} $tpath $outp ${raw[0]} ${raw[1]} ${raw[2]} ${raw[3]} " +
                    "${m[0]} ${m[1]} ${m[2]} ${m[3]} ${if (p.click) 1 else 0}"
            }
            1 -> {
                val outp = hub.nodePath("Microsoft X-Box 360 pad")
                "PADS ${p.id} $tpath $outp ${raw[0]} ${raw[1]} ${raw[2]} ${raw[3]} 3 4 -32768 32767 0"
            }
            3 -> {
                // كاميرا بالسحب: إصبع افتراضي على نقطة الكاميرا يتحرك بحركة إصبعك داخل المربع
                val a = touch.resolvePoint(Target(p.ax, p.ay, p.axRaw, p.ayRaw, p.dw, p.dh, p.rot))
                val half = p.zone / 2
                val z = touch.rectToRaw(p.ax - half, p.ay - half, p.ax + half, p.ay + half, p.dw, p.dh, p.rot)
                val key = p.id * 131 + 7
                val slot = touch.reserveSlot(key)
                padKeys.add(key)
                val g = p.sens / 100f
                val gx = if (p.invX) -g else g
                val gy = if (p.invY) -g else g
                "PADT ${p.id} $tpath $tpath ${raw[0]} ${raw[1]} ${raw[2]} ${raw[3]} ${a.first} ${a.second} " +
                    "${z[0]} ${z[1]} ${z[2]} ${z[3]} $gx $gy $slot"
            }
            4 -> {
                // جيروسكوب حقيقي: نكتب سرعات لـ FIFO ويقرأها حاقن الحساسات (root)
                val rg = touch.ranges()
                val fifo = "/data/local/tmp/fkgyro"
                GyroBridge.prepareFifo(sh, fifo)
                val g = p.sens / 100f
                val gx = (if (p.invX) -3f else 3f) / rg[0] * g
                val gy = (if (p.invY) -3f else 3f) / rg[1] * g
                val r1 = request("PADG ${p.id} $tpath $fifo ${raw[0]} ${raw[1]} ${raw[2]} ${raw[3]} $gx $gy")
                if (!r1.startsWith("OK")) error("فشل مربع الجيروسكوب: $r1")
                val err = GyroBridge.start(sh, p.apk, fifo)
                if (err != null) {
                    request("PADSTOP ${p.id}")
                    error(err)
                }
                gyroUsed = true
                pads.add(p.id)
                return
            }
            else -> {
                val outp = hub.nodePath("Wireless Controller")
                "PADS ${p.id} $tpath $outp ${raw[0]} ${raw[1]} ${raw[2]} ${raw[3]} 2 5 0 255 0"
            }
        }
        val r = request(cmd)
        if (!r.startsWith("OK")) error("فشل مربع التتبع: $r")
        pads.add(p.id)
    }

    @Synchronized
    fun padStopAll() {
        if (pads.isEmpty() && !gyroUsed) return
        pads.clear()
        if (proc?.isAlive == true) {
            try {
                request("PADSTOPALL")
            } catch (_: Throwable) {
            }
        }
        touch.releaseKeys(padKeys.toList())
        padKeys.clear()
        if (gyroUsed) {
            gyroUsed = false
            GyroBridge.stop(sh)
        }
    }

    // ------------------------------------------------------------ ريماب (تحويل أزرار الأجهزة)

    private fun axisRange(dst: String, code: Int): Pair<Int, Int> {
        val xbox = dst.contains("X-Box", true) || dst.contains("xbox", true)
        return when {
            code == 16 || code == 17 -> -1 to 1
            xbox && (code == 2 || code == 5) -> 0 to 255
            xbox -> -32768 to 32767
            else -> 0 to 255
        }
    }

    @Synchronized
    fun remapStart(libPath: String, rules: List<RRule>, dw: Int, dh: Int, rot: Int, grab: Boolean) {
        ensureStarted(libPath)
        remapStop()
        val tpath = touch.devicePath()
        val rg = touch.ranges()
        // مصفوفة تحويل اتجاه الشاشة (بكسل) إلى اتجاه اللمس الخام حسب دوران الشاشة
        val sx = rg[0].toFloat() / dw
        val sy = rg[1].toFloat() / dh
        val sxr = rg[0].toFloat() / dh
        val syr = rg[1].toFloat() / dw
        val m: FloatArray = when (rot) {
            1 -> floatArrayOf(0f, -sxr, syr, 0f)
            2 -> floatArrayOf(-sx, 0f, 0f, -sy)
            3 -> floatArrayOf(0f, sxr, -syr, 0f)
            else -> floatArrayOf(sx, 0f, 0f, sy)
        }
        val mtx = "${m[0]} ${m[1]} ${m[2]} ${m[3]}"
        val rb = request("RMB")
        if (!rb.startsWith("OK")) error("فشل بدء الريماب: $rb")
        val srcIdx = HashMap<String, Int>()
        fun srcOf(name: String): Int = srcIdx.getOrPut(name) {
            val path = hub.nodePath(name)
            val r = request("RMS $path ${if (grab) 1 else 0}")
            if (!r.startsWith("OK ")) error(r)
            r.substring(3).trim().toInt()
        }
        val lines = ArrayList<String>()
        val newKeys = ArrayList<Int>()
        try {
            for (r in rules) {
                if (r.src.isBlank()) error("اختر جهاز المصدر للقاعدة: " + r.summary())
                val si = srcOf(r.src)
                val line: String = when (r.type) {
                    RRule.TYPE_K2K -> {
                        val h = handleFor(hub.nodePath(r.dst))
                        "RMR K2K $si ${r.a} $h ${r.dcode}"
                    }
                    RRule.TYPE_K2T -> {
                        val key = r.id.hashCode()
                        val slot = touch.reserveSlot(key)
                        newKeys.add(key)
                        val pt = touch.resolvePoint(Target(r.x, r.y, r.rawX, r.rawY, dw, dh, rot))
                        "RMR K2T $si ${r.a} $slot ${pt.first} ${pt.second}"
                    }
                    RRule.TYPE_A2A -> {
                        val h = handleFor(hub.nodePath(r.dst))
                        val rgn = axisRange(r.dst, r.dcode)
                        "RMR A2A $si ${r.a} $h ${r.dcode} ${rgn.first} ${rgn.second} ${if (r.inv) 1 else 0}"
                    }
                    RRule.TYPE_KS, RRule.TYPE_AS -> {
                        val key = r.id.hashCode()
                        val slot = touch.reserveSlot(key)
                        newKeys.add(key)
                        val pt = touch.resolvePoint(Target(r.x, r.y, r.rawX, r.rawY, dw, dh, rot))
                        if (r.type == RRule.TYPE_KS) {
                            "RMR KS $si ${r.a} ${r.b} ${r.c} ${r.d} $slot ${pt.first} ${pt.second} ${r.radius} $mtx"
                        } else {
                            "RMR AS $si ${r.a} ${r.b} $slot ${pt.first} ${pt.second} ${r.radius} " +
                                "${if (r.inv) 1 else 0} $mtx"
                        }
                    }
                    RRule.TYPE_RC, RRule.TYPE_AC -> {
                        val key = r.id.hashCode()
                        val slot = touch.reserveSlot(key)
                        newKeys.add(key)
                        val a = touch.resolvePoint(Target(r.x, r.y, r.rawX, r.rawY, dw, dh, rot))
                        val half = r.zone / 2
                        val z = touch.rectToRaw(r.x - half, r.y - half, r.x + half, r.y + half, dw, dh, rot)
                        val gain = r.sens / 100f
                        val damp = r.damp / 20f
                        val slowF = r.slowF / 100f
                        val name = if (r.type == RRule.TYPE_RC) "RC" else "AC"
                        "RMR $name $si ${r.a} ${r.b} $slot ${a.first} ${a.second} ${z[0]} ${z[1]} ${z[2]} ${z[3]} " +
                            "$gain $damp ${dw / 2f} ${dh / 2f} ${r.slowR} $slowF $dw $dh $mtx"
                    }
                    else -> error("نوع قاعدة غير معروف: " + r.type)
                }
                lines.add(line)
            }
            val rs = requestBatch(lines)
            val bad = rs.firstOrNull { !it.startsWith("OK") }
            if (bad != null) error("قاعدة مرفوضة: $bad")
            val re = request("RME $tpath")
            if (!re.startsWith("OK")) error("فشل تشغيل الريماب: $re")
            remapKeys.addAll(newKeys)
            remapActive = true
        } catch (t: Throwable) {
            touch.releaseKeys(newKeys)
            throw t
        }
    }

    @Synchronized
    fun remapStop() {
        if (!remapActive) return
        remapActive = false
        if (proc?.isAlive == true) {
            try {
                request("RMSTOP")
            } catch (_: Throwable) {
            }
        }
        touch.releaseKeys(remapKeys.toList())
        remapKeys.clear()
    }

    /** ينتظر زر/محور من الجهاز ويرجع مثل "KEY 304" أو "ABS 0" أو "REL 0". يوقف الريماب أول (لأنه يحجز الجهاز). */
    @Synchronized
    fun learn(libPath: String, devName: String, timeoutMs: Int): String {
        ensureStarted(libPath)
        remapStop()
        val path = hub.nodePath(devName)
        val r = request("LEARN $path $timeoutMs", timeoutMs + 4000L)
        if (!r.startsWith("LEARNED")) error(r)
        return r.removePrefix("LEARNED").trim()
    }

    @Synchronized
    fun close() {
        loops.keys.toList().forEach { stop(it) }
        try {
            request("QUIT", 1000)
        } catch (_: Throwable) {
        }
        runCatching { proc?.destroy() }
        proc = null
        out = null
        handles.clear()
        pads.clear()
        remapActive = false
        if (gyroUsed) {
            gyroUsed = false
            GyroBridge.stop(sh)
        }
        timer.shutdownNow()
        sh.close()
    }
}
