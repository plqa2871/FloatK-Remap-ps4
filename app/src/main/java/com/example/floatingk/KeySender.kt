package com.example.floatingk

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import rikka.shizuku.Shizuku
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

/** يرسل المفاتيح وضغطات الشاشة: Shizuku (حقن) أو روت. الأفضل للمس: evdev الخام. */
object KeySender {
    const val MODE_SHIZUKU = "shizuku"
    const val MODE_ROOT = "root"

    @Volatile var lastPath: String = "—"
    @Volatile var lastErr: String = ""
    @Volatile private var lastMsg: String = ""

    @Volatile private var injector: IBinder? = null
    private var args: Shizuku.UserServiceArgs? = null
    private var bound = false
    private val held = ConcurrentHashMap<Int, Boolean>()

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            injector = service
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            injector = null
            bound = false
        }
    }

    private var rootProc: Process? = null
    private var rootOut: OutputStream? = null
    /** كيبورد افتراضي داخلي للروت: 0 غير جاهز، 1 جاهز، -1 فشل (ما نعيد المحاولة) */
    @Volatile private var rootKbd = 0
    private const val KBD_NAME = "FloatingK Keyboard"
    @Volatile private var lastCmdAt = 0L

    private var rootTouchInj: TouchInjector? = null
    private var rootHubInj: DeviceHub? = null
    private var rootNativeInj: NativeLoops? = null
    private var shizNativeInj: NativeLoops? = null

    /** مساعد C++ عن طريق Shizuku: نفس شغل الروت بس العمليات تنفتح بصلاحية shell */
    private fun shizNative(): NativeLoops {
        shizNativeInj?.let { return it }
        val sh = ShizukuShell()
        val is64 = Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()
        val n = NativeLoops(sh, is64, TouchInjector(sh, is64), DeviceHub(sh, is64))
        shizNativeInj = n
        return n
    }

    private fun nat(mode: String): NativeLoops = if (mode == MODE_ROOT) rootNative() else shizNative()

    private fun rootNative(): NativeLoops =
        rootNativeInj ?: NativeLoops(
            RootShell(), Build.SUPPORTED_64_BIT_ABIS.isNotEmpty(), rootTouch(), rootHub()
        ).also { rootNativeInj = it }

    private fun rootHub(): DeviceHub =
        rootHubInj ?: DeviceHub(RootShell(), Build.SUPPORTED_64_BIT_ABIS.isNotEmpty())
            .also { rootHubInj = it }

    private fun rootTouch(): TouchInjector =
        rootTouchInj ?: TouchInjector(RootShell(), Build.SUPPORTED_64_BIT_ABIS.isNotEmpty())
            .also { rootTouchInj = it }

    // ------------------------------------------------------------ ربط Shizuku

    fun bindShizuku(ctx: Context) {
        if (bound) return
        try {
            if (!Shizuku.pingBinder()) return
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) return
            val a = Shizuku.UserServiceArgs(
                ComponentName(ctx.applicationContext.packageName, InjectService::class.java.name)
            ).processNameSuffix("inject").daemon(false).version(3)
            args = a
            Shizuku.bindUserService(a, conn)
            bound = true
        } catch (_: Throwable) {
        }
    }

    fun unbindShizuku() {
        try {
            args?.let { Shizuku.unbindUserService(it, conn, true) }
        } catch (_: Throwable) {
        }
        bound = false
        injector = null
        runCatching { rootTouchInj?.close() }
        rootTouchInj = null
        runCatching { rootNativeInj?.close() }
        rootNativeInj = null
        runCatching { shizNativeInj?.close() }
        shizNativeInj = null
        runCatching { rootHubInj?.close() }
        rootHubInj = null
        rootKbd = 0
    }

    /**
     * ضغط مفتاح أندرويد في وضع الروت بسرعة: عن طريق كيبورد افتراضي (evdev)
     * بدل ما نشغّل أمر input (كل أمر يشغّل عملية Java ثقيلة وتتراكم وتعلّق الجوال).
     * action: 0 ضغطة كاملة، 1 نزول، 2 رفع
     */
    private fun rootKey(scan: Int, action: Int, holdMs: Int): Boolean {
        if (scan <= 0 || rootKbd < 0) return false
        return try {
            val hub = rootHub()
            if (rootKbd == 0) {
                synchronized(this) {
                    if (rootKbd == 0) {
                        hub.createVirtual("fkbd")
                        rootKbd = 1
                    }
                }
            }
            when (action) {
                0 -> hub.press(KBD_NAME, scan, holdMs.toLong())
                1 -> hub.key(KBD_NAME, scan, 1)
                else -> hub.key(KBD_NAME, scan, 0)
            }
            lastPath = "روت: كيبورد افتراضي (سريع)"
            true
        } catch (e: Throwable) {
            lastErr = e.cause?.message ?: e.message ?: e.javaClass.simpleName
            if (rootKbd == 0) rootKbd = -1
            false
        }
    }

    fun waitReady(ms: Long): Boolean {
        val end = System.currentTimeMillis() + ms
        while (injector == null && System.currentTimeMillis() < end) Thread.sleep(50)
        return injector != null
    }

    private fun call(code: Int, write: (Parcel) -> Unit, read: ((Parcel) -> Unit)? = null): Boolean {
        val b = injector
        if (b == null) {
            lastErr = "حاقن Shizuku غير جاهز"
            return false
        }
        val d = Parcel.obtain()
        val r = Parcel.obtain()
        return try {
            write(d)
            b.transact(code, d, r, 0)
            val ok = r.readInt() == 1
            val msg = r.readString() ?: ""
            lastMsg = msg
            if (ok) read?.invoke(r) else lastErr = msg
            ok
        } catch (t: Throwable) {
            lastErr = t.message ?: t.javaClass.simpleName
            false
        } finally {
            d.recycle()
            r.recycle()
        }
    }

    // ------------------------------------------------------------ مفاتيح

    fun pressKey(mode: String, keyCode: Int, scan: Int, holdMs: Int) {
        if (mode == MODE_ROOT && rootKey(scan, 0, holdMs)) return
        if (mode == MODE_SHIZUKU && call(1, {
                it.writeInt(keyCode); it.writeInt(holdMs); it.writeInt(scan)
            })) {
            lastPath = "حقن مباشر (مفتاح)"
            return
        }
        runCmd(mode, "input", "keyevent", keyCode.toString())
    }

    fun keyDown(mode: String, keyCode: Int, scan: Int) {
        if (mode == MODE_ROOT && rootKey(scan, 1, 0)) return
        if (mode == MODE_SHIZUKU && call(3, { it.writeInt(keyCode); it.writeInt(scan) })) {
            lastPath = "حقن مباشر (مفتاح مثبّت)"
            return
        }
        runCmd(mode, "input", "keyevent", keyCode.toString())
    }

    fun keyUp(mode: String, keyCode: Int, scan: Int) {
        if (mode == MODE_ROOT) {
            rootKey(scan, 2, 0)
        } else if (mode == MODE_SHIZUKU) {
            call(4, { it.writeInt(keyCode); it.writeInt(scan) })
        }
    }

    // ------------------------------------------------------------ لمس الشاشة

    private fun writeTarget(p: Parcel, key: Int, t: Target) {
        p.writeInt(key)
        p.writeInt(t.x); p.writeInt(t.y)
        p.writeInt(t.rawX); p.writeInt(t.rawY)
        p.writeInt(t.dw); p.writeInt(t.dh); p.writeInt(t.rot)
    }

    private fun evdev(mode: String, keyId: Int, t: Target, holdMs: Int, downOnly: Boolean): Boolean {
        return try {
            if (mode == MODE_ROOT) {
                val ti = rootTouch()
                if (downOnly) ti.down(keyId, t) else ti.tap(keyId, t, holdMs.toLong())
                true
            } else {
                call(if (downOnly) 5 else 7, {
                    writeTarget(it, keyId, t)
                    if (!downOnly) it.writeInt(holdMs)
                })
            }
        } catch (e: Throwable) {
            lastErr = e.cause?.message ?: e.message ?: e.javaClass.simpleName
            false
        }
    }

    /** ضغطة لمس عادية (تنزل وترفع بعد holdMs) */
    fun touch(mode: String, keyId: Int, t: Target, holdMs: Int, separate: Boolean) {
        if (evdev(mode, keyId, t, holdMs, false)) {
            lastPath = "لمس خام evdev ✅"
            return
        }
        val evErr = lastErr
        if (mode == MODE_SHIZUKU && call(2, {
                it.writeFloat(t.x.toFloat()); it.writeFloat(t.y.toFloat())
                it.writeInt(holdMs); it.writeInt(0); it.writeInt(if (separate) 1 else 0)
            })) {
            lastPath = (if (separate) "InputManager: نقطة منفصلة" else "InputManager: عادية") +
                " | evdev فشل: $evErr"
            return
        }
        runCmd(mode, "input", "tap", t.x.toString(), t.y.toString())
        lastPath += " | evdev فشل: $evErr"
    }

    /** لمس مثبّت: ينزل عند لمس الزر ويبقى لين ترفع إصبعك */
    fun touchDown(mode: String, keyId: Int, t: Target, holdMs: Int, separate: Boolean) {
        if (evdev(mode, keyId, t, holdMs, true)) {
            held[keyId] = true
            lastPath = "لمس خام evdev ✅ (مثبّت)"
            return
        }
        touch(mode, keyId, t, holdMs, separate)
    }

    fun touchUp(mode: String, keyId: Int) {
        if (held.remove(keyId) == null) return
        try {
            if (mode == MODE_ROOT) rootTouch().up(keyId) else call(6, { it.writeInt(keyId) })
        } catch (e: Throwable) {
            lastErr = e.message ?: e.javaClass.simpleName
        }
    }

    class TapItem(val keyId: Int, val t: Target)

    /** عدة ضغطات شاشة بنفس اللحظة تماماً (إطار لمس واحد) */
    fun touchGroup(mode: String, items: List<TapItem>, holdMs: Int, separate: Boolean) {
        if (items.size == 1) {
            touch(mode, items[0].keyId, items[0].t, holdMs, separate)
            return
        }
        var ok = false
        try {
            if (mode == MODE_ROOT) {
                rootTouch().tapGroup(items.map { it.keyId to it.t }, holdMs.toLong())
                ok = true
            } else {
                ok = call(17, { p ->
                    p.writeInt(items.size)
                    items.forEach { writeTarget(p, it.keyId, it.t) }
                    p.writeInt(holdMs)
                })
            }
        } catch (e: Throwable) {
            lastErr = e.cause?.message ?: e.message ?: e.javaClass.simpleName
        }
        if (ok) {
            lastPath = "لمس خام evdev ✅ (${items.size} نقاط بإطار واحد)"
            return
        }
        val err = lastErr
        items.forEach { touch(mode, it.keyId, it.t, holdMs, separate) }
        lastPath += " | المجموعة فشلت: $err"
    }

    fun touchDownGroup(mode: String, items: List<TapItem>, holdMs: Int, separate: Boolean) {
        if (items.size == 1) {
            touchDown(mode, items[0].keyId, items[0].t, holdMs, separate)
            return
        }
        var ok = false
        try {
            if (mode == MODE_ROOT) {
                rootTouch().downGroup(items.map { it.keyId to it.t })
                ok = true
            } else {
                ok = call(19, { p ->
                    p.writeInt(items.size)
                    items.forEach { writeTarget(p, it.keyId, it.t) }
                })
            }
        } catch (e: Throwable) {
            lastErr = e.cause?.message ?: e.message ?: e.javaClass.simpleName
        }
        if (ok) {
            items.forEach { held[it.keyId] = true }
            lastPath = "لمس خام evdev ✅ (${items.size} نقاط مثبّتة بإطار واحد)"
            return
        }
        items.forEach { touchDown(mode, it.keyId, it.t, holdMs, separate) }
    }

    fun touchUpGroup(mode: String, keyIds: List<Int>) {
        val ids = keyIds.filter { held.remove(it) != null }
        if (ids.isEmpty()) return
        try {
            if (mode == MODE_ROOT) rootTouch().upGroup(ids)
            else call(20, { p ->
                p.writeInt(ids.size)
                ids.forEach { p.writeInt(it) }
            })
        } catch (e: Throwable) {
            lastErr = e.message ?: e.javaClass.simpleName
        }
    }

    /** عدة أزرار من نفس الجهاز بنفس اللحظة */
    fun devPressGroup(mode: String, device: String, codes: List<Int>, holdMs: Int) {
        if (mode == MODE_ROOT) {
            rootHub().pressGroup(device, codes, holdMs.toLong())
        } else if (!call(18, {
                it.writeString(device)
                it.writeInt(codes.size)
                codes.forEach { c -> it.writeInt(c) }
                it.writeInt(holdMs)
            })) {
            error(lastErr.ifBlank { "فشل إرسال أزرار الجهاز" })
        }
        lastPath = "جهاز: $device (${codes.size} أزرار بإطار واحد)"
    }

    // ------------------------------------------------------------ محرك C++ (تكرار، مراقبة، تسجيل، مربعات تتبع)

    private fun libFile(ctx: Context) = java.io.File(ctx.applicationInfo.nativeLibraryDir, "libfkd.so")

    fun nativeAvailable(ctx: Context): Boolean = libFile(ctx).exists()

    private fun noLib(): Boolean {
        lastErr = "مساعد C++ مو موجود بالتطبيق (البناء كان بدون native)"
        return false
    }

    /** يشغّل تكرار بمساعد C++ (بدون JVM وبتوقيت دقيق). once = مرة وحدة. يرجع false لو غير ممكن. */
    fun nativeAutoStart(
        ctx: Context, mode: String, loopId: Int, intervalMs: Long,
        steps: List<NativeLoops.NStep>, once: Boolean = false
    ): Boolean {
        val lib = libFile(ctx)
        if (!lib.exists()) return noLib()
        return try {
            nat(mode).start(lib.absolutePath, loopId, intervalMs, steps, once)
            lastPath = "محرك C++ ✅ (بدون JVM)"
            true
        } catch (e: Throwable) {
            lastErr = e.cause?.message ?: e.message ?: e.javaClass.simpleName
            false
        }
    }

    fun nativeAutoStop(mode: String, loopId: Int) {
        try {
            val n = if (mode == MODE_ROOT) rootNativeInj else shizNativeInj
            n?.stop(loopId)
        } catch (_: Throwable) {
        }
    }

    @Volatile private var watching = false

    /** مراقبة اللمس الخام. cb(id, down, kind): kind 0 إصبع ثاني، 1 تمرير اللمس، 2 انزلاق */
    fun nativeWatch(
        ctx: Context, mode: String, dw: Int, dh: Int, rot: Int,
        rects: List<NativeLoops.WRect>, cb: (Int, Boolean, Int) -> Unit
    ): Boolean {
        val lib = libFile(ctx)
        if (!lib.exists()) return false
        return try {
            nat(mode).watch(lib.absolutePath, dw, dh, rot, rects, cb)
            watching = true
            true
        } catch (e: Throwable) {
            lastErr = e.cause?.message ?: e.message ?: e.javaClass.simpleName
            false
        }
    }

    fun nativeUnwatch(mode: String) {
        if (!watching) return
        watching = false
        try {
            val n = if (mode == MODE_ROOT) rootNativeInj else shizNativeInj
            n?.unwatch()
        } catch (_: Throwable) {
        }
    }

    fun nativeRecStart(ctx: Context, mode: String): Boolean {
        val lib = libFile(ctx)
        if (!lib.exists()) return noLib()
        return try {
            nat(mode).recStart(lib.absolutePath)
            true
        } catch (e: Throwable) {
            lastErr = e.cause?.message ?: e.message ?: e.javaClass.simpleName
            false
        }
    }

    /** يرجع نص التسجيل أو null */
    fun nativeRecStop(mode: String): String? {
        return try {
            nat(mode).recStop()
        } catch (e: Throwable) {
            lastErr = e.cause?.message ?: e.message ?: e.javaClass.simpleName
            null
        }
    }

    fun nativePadStart(ctx: Context, mode: String, spec: NativeLoops.PadSpec): Boolean {
        val lib = libFile(ctx)
        if (!lib.exists()) return noLib()
        return try {
            nat(mode).padStart(lib.absolutePath, spec)
            true
        } catch (e: Throwable) {
            lastErr = e.cause?.message ?: e.message ?: e.javaClass.simpleName
            false
        }
    }

    fun nativeRemapStart(
        ctx: Context, mode: String, rules: List<RRule>, dw: Int, dh: Int, rot: Int
    ): Boolean {
        val lib = libFile(ctx)
        if (!lib.exists()) return noLib()
        return try {
            nat(mode).remapStart(lib.absolutePath, rules, dw, dh, rot, true)
            lastPath = "ريماب C++ ✅ (${rules.size} قاعدة)"
            true
        } catch (e: Throwable) {
            lastErr = e.cause?.message ?: e.message ?: e.javaClass.simpleName
            false
        }
    }

    fun nativeRemapStop(mode: String) {
        try {
            val n = if (mode == MODE_ROOT) rootNativeInj else shizNativeInj
            n?.remapStop()
        } catch (_: Throwable) {
        }
    }

    /** يرجع مثل "KEY 304" أو null */
    fun nativeLearn(ctx: Context, mode: String, dev: String, timeoutMs: Int = 8000): String? {
        val lib = libFile(ctx)
        if (!lib.exists()) {
            noLib()
            return null
        }
        return try {
            nat(mode).learn(lib.absolutePath, dev, timeoutMs)
        } catch (e: Throwable) {
            lastErr = e.cause?.message ?: e.message ?: e.javaClass.simpleName
            null
        }
    }

    fun nativePadStopAll(mode: String) {
        try {
            val n = if (mode == MODE_ROOT) rootNativeInj else shizNativeInj
            n?.padStopAll()
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------ التقاط الإحداثيات الخام وتشخيص

    fun startCapture(mode: String) {
        if (mode == MODE_ROOT) rootTouch().startCapture() else call(8, {})
    }

    /** يرجع [rawX, rawY] أو null */
    fun stopCapture(mode: String): IntArray? {
        if (mode == MODE_ROOT) {
            val r = rootTouch().stopCapture()
            return if (r[0] >= 0 && r[1] >= 0) r else null
        }
        var res: IntArray? = null
        call(9, {}, { res = intArrayOf(it.readInt(), it.readInt()) })
        val r = res
        return if (r != null && r[0] >= 0 && r[1] >= 0) r else null
    }

    fun diagnose(mode: String): String {
        return try {
            if (mode == MODE_ROOT) {
                rootTouch().diagnose()
            } else if (call(10, {})) {
                lastMsg
            } else {
                "فشل التشخيص: $lastErr"
            }
        } catch (e: Throwable) {
            "فشل التشخيص: " + (e.cause?.message ?: e.message ?: e.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------ أجهزة إدخال وأجهزة افتراضية

    fun listDevices(mode: String): List<String> {
        return try {
            if (mode == MODE_ROOT) rootHub().names()
            else if (call(11, {})) lastMsg.split("\n").filter { it.isNotBlank() }
            else emptyList()
        } catch (e: Throwable) {
            lastErr = e.cause?.message ?: e.message ?: e.javaClass.simpleName
            emptyList()
        }
    }

    /** value: 1 ضغط، 0 إفلات */
    fun devKey(mode: String, device: String, code: Int, value: Int) {
        if (mode == MODE_ROOT) {
            rootHub().key(device, code, value)
        } else if (!call(12, { it.writeString(device); it.writeInt(code); it.writeInt(value) })) {
            error(lastErr.ifBlank { "فشل إرسال زر الجهاز" })
        }
        lastPath = "جهاز: $device"
    }

    fun devPress(mode: String, device: String, code: Int, holdMs: Int) {
        if (mode == MODE_ROOT) {
            rootHub().press(device, code, holdMs.toLong())
        } else if (!call(13, { it.writeString(device); it.writeInt(code); it.writeInt(holdMs) })) {
            error(lastErr.ifBlank { "فشل إرسال زر الجهاز" })
        }
        lastPath = "جهاز: $device"
    }

    fun createVirtual(mode: String, presetKey: String): String {
        if (mode == MODE_ROOT) return rootHub().createVirtual(presetKey)
        if (call(14, { it.writeString(presetKey) })) return lastMsg
        error(lastErr.ifBlank { "فشل إنشاء الجهاز الافتراضي" })
    }

    /** حزمة التطبيق المفتوح الحين (فاضي إذا ما قدر) */
    fun foregroundPackage(mode: String): String {
        return try {
            if (mode == MODE_ROOT) rootHub().foreground()
            else if (call(16, {})) lastMsg
            else ""
        } catch (e: Throwable) {
            ""
        }
    }

    fun destroyVirtual(mode: String, name: String) {
        if (mode == MODE_ROOT) rootHub().destroyVirtual(name)
        else call(15, { it.writeString(name) })
    }

    // ------------------------------------------------------------ أوامر احتياطية

    private fun runCmd(mode: String, vararg a: String) {
        // حماية: كل أمر input يشغّل عملية ثقيلة. لو الأمر السابق لسا قريب نتخطى بدل ما نكدّس أوامر ونعلّق الجوال.
        val now = System.currentTimeMillis()
        if (now - lastCmdAt < 250) {
            lastPath = "تخطي ضغطة: الطريقة البطيئة (input) ما تلحق، جرّب كيبورد افتراضي/Shizuku"
            return
        }
        lastCmdAt = now
        if (mode == MODE_ROOT) {
            sendRootLine(a.joinToString(" "))
            lastPath = "روت: أمر input"
        } else {
            shizukuProcess(arrayOf(*a))
            lastPath = "Shizuku: أمر input (احتياطي)"
        }
    }

    private fun shizukuProcess(cmd: Array<String>) {
        val m = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java
        )
        m.isAccessible = true
        val p = m.invoke(null, cmd, null, null) as Process
        p.waitFor()
        p.destroy()
    }

    @Synchronized
    private fun sendRootLine(line: String) {
        val cur = rootProc
        if (cur == null || !cur.isAlive) {
            val proc = ProcessBuilder("su").redirectErrorStream(true).start()
            rootProc = proc
            rootOut = proc.outputStream
            Thread {
                try {
                    val buf = ByteArray(1024)
                    while (proc.inputStream.read(buf) >= 0) { }
                } catch (_: Exception) { }
            }.apply { isDaemon = true }.start()
        }
        val out = rootOut!!
        out.write((line + "\n").toByteArray())
        out.flush()
    }
}
