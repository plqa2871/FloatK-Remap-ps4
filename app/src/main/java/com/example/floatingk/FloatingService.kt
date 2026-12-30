package com.example.floatingk

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks
import android.content.Context
import android.content.IntentFilter
import android.content.res.Configuration
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.net.Uri
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

class FloatingService : Service() {

    private lateinit var wm: WindowManager
    private val views = HashMap<String, TextView>()
    private val cfgs = HashMap<String, BtnCfg>()
    private val autos = HashMap<String, ScheduledExecutorService>()
    /** حالة التكرار لكل زر: 1 يتجهز، 2 محرك C++، 3 تكرار عادي */
    private val autoState = HashMap<String, Int>()
    private val helds = HashMap<String, Held>()
    private var editMode = false
    private var hidden = false
    private var picker: View? = null
    private var userHidden = false
    private var screenOn = true
    private var watching = false
    private var toggleView: TextView? = null
    private var toggleLp: WindowManager.LayoutParams? = null
    private val lps = HashMap<String, WindowManager.LayoutParams>()
    private val overlayDown = HashSet<String>()
    private val rawPending = HashSet<String>()
    private val rawHeld = HashSet<String>()
    @Volatile private var watchIds: List<String> = emptyList()
    private var screenReceiver: BroadcastReceiver? = null
    private var cfgCallbacks: ComponentCallbacks? = null

    private val io = Executors.newSingleThreadExecutor()
    private val pollEx = Executors.newSingleThreadExecutor()
    private val pool = ScheduledThreadPoolExecutor(12)
    private val fails = ConcurrentHashMap<String, Int>()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var lastToast = 0L

    private class Held {
        val futures = ArrayList<ScheduledFuture<*>>()
        val ran: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        running = true
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        rebuild()
        val mode = Store.mode(this)
        if (mode == KeySender.MODE_SHIZUKU) KeySender.bindShizuku(this)
        // نرجّع الأجهزة الافتراضية المحفوظة
        val vd = Store.vdevs(this)
        if (vd.isNotEmpty()) {
            io.execute {
                try {
                    if (mode == KeySender.MODE_SHIZUKU) KeySender.waitReady(4000)
                    vd.forEach { runCatching { KeySender.createVirtual(mode, it) } }
                } catch (_: Throwable) {
                }
            }
        }
        addToggleBubble()
        registerScreenReceiver()
        schedulePoll()
        applyWatchSoon()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RELOAD -> if (::wm.isInitialized) {
                ptDisabled = false
                rebuild()
                addToggleBubble()
                schedulePoll()
                updateNotification()
            }
            ACTION_TOGGLE -> if (::wm.isInitialized) toggleUserHidden()
            ACTION_EDIT -> if (::wm.isInitialized) {
                editMode = !editMode
                rebuild()
                updateNotification()
                toast(if (editMode) "وضع التحريك: اسحب الأزرار وين تبي" else "تم تثبيت الأزرار")
            }
            ACTION_NEXT -> if (::wm.isInitialized) {
                val l = Store.profiles(this)
                val cur = Store.activeId(this)
                val i = l.indexOfFirst { it.id == cur }
                val nx = l[(i + 1) % l.size]
                Store.setActive(this, nx.id)
                rebuild()
                updateNotification()
                toast("الملف: ${nx.name}")
            }
            ACTION_PICK -> {
                val id = intent?.getStringExtra("id")
                val step = intent?.getIntExtra("step", 0) ?: 0
                val which = intent?.getIntExtra("which", 0) ?: 0
                if (id != null && ::wm.isInitialized) startPick(id, step, which)
            }
            ACTION_REC -> {
                val id = intent?.getStringExtra("id")
                val step = intent?.getIntExtra("step", 0) ?: 0
                val secs = intent?.getIntExtra("secs", 5) ?: 5
                if (id != null && ::wm.isInitialized) startRecord(id, step, secs)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        main.removeCallbacks(pollRunnable)
        stopAllAutos()
        helds.clear()
        if (::wm.isInitialized) {
            views.values.forEach { runCatching { wm.removeView(it) } }
            picker?.let { runCatching { wm.removeView(it) } }
        }
        views.clear()
        picker = null
        unregisterScreenReceiver()
        removeToggleBubble()
        main.removeCallbacks(watchRunnable)
        pool.shutdownNow()
        pollEx.shutdownNow()
        KeySender.unbindShizuku()
        io.shutdown()
        super.onDestroy()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) {
        main.post { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
    }

    // ---------------------------------------------------------------- تبديل الملف حسب اللعبة

    private val pollRunnable = object : Runnable {
        override fun run() {
            // لو الميزة مطفية ما نعيد الجدولة أبداً (صفر استيقاظات)
            if (!Store.autoSwitch(this@FloatingService)) {
                if (hidden) {
                    hidden = false
                    if (::wm.isInitialized) rebuild()
                }
                return
            }
            if (!screenOn) return
            val mode = Store.mode(this@FloatingService)
            pollEx.execute {
                val pkg = try {
                    KeySender.foregroundPackage(mode)
                } catch (_: Throwable) {
                    ""
                }
                main.post { applyForeground(pkg) }
            }
            main.postDelayed(this, 4500)
        }
    }

    private fun schedulePoll() {
        main.removeCallbacks(pollRunnable)
        if (Store.autoSwitch(this) && screenOn) main.postDelayed(pollRunnable, 4500)
    }

    // ---------------------------------------------------------------- توفير الطاقة: إيقاف التكرار لما الشاشة تطفي

    private fun registerScreenReceiver() {
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                when (i?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        screenOn = false
                        stopAllAutos()
                        val mode = Store.mode(this@FloatingService)
                        val sep = Store.separate(this@FloatingService)
                        helds.entries.toList().forEach { (id, h) ->
                            cfgs[id]?.let { macroUpInternal(it, h, mode, sep) }
                        }
                        helds.clear()
                        main.removeCallbacks(pollRunnable)
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        screenOn = true
                        schedulePoll()
                        applyWatchSoon()
                    }
                }
            }
        }
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        registerReceiver(r, f)
        screenReceiver = r
        val cb = object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                main.post { applyWatchSoon() }
            }

            override fun onLowMemory() {}
        }
        registerComponentCallbacks(cb)
        cfgCallbacks = cb
    }

    private fun unregisterScreenReceiver() {
        screenReceiver?.let { runCatching { unregisterReceiver(it) } }
        screenReceiver = null
        cfgCallbacks?.let { runCatching { unregisterComponentCallbacks(it) } }
        cfgCallbacks = null
    }

    // ---------------------------------------------------------------- زر الإخفاء السريع

    private fun removeToggleBubble() {
        toggleView?.let { runCatching { wm.removeView(it) } }
        toggleView = null
        toggleLp = null
        overlayDown.remove("__toggle__")
    }

    private fun addToggleBubble() {
        removeToggleBubble()
        if (!Store.toggleBubble(this)) {
            applyWatchSoon()
            return
        }
        val size = dp(30)
        val tv = TextView(this).apply {
            text = if (userHidden) "○" else "●"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 12f
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF37474F.toInt())
                setStroke(dp(1), Color.WHITE)
            }
            alpha = if (userHidden) 0.35f else 0.6f
        }
        val (px, py) = Store.bubblePos(this, dp(4), dp(120))
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_SPLIT_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = px
            y = py
        }
        tv.setOnTouchListener(object : View.OnTouchListener {
            var sx = 0
            var sy = 0
            var tx = 0f
            var ty = 0f
            var moved = false
            var active = false

            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        active = true
                        moved = false
                        overlayDown.add("__toggle__")
                        sx = lp.x; sy = lp.y
                        tx = e.rawX; ty = e.rawY
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (active) {
                            val dx = e.rawX - tx
                            val dy = e.rawY - ty
                            if (Math.abs(dx) + Math.abs(dy) > dp(8)) moved = true
                            if (moved) {
                                lp.x = sx + dx.toInt()
                                lp.y = sy + dy.toInt()
                                wm.updateViewLayout(v, lp)
                            }
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (active) {
                            active = false
                            overlayDown.remove("__toggle__")
                            if (moved) {
                                Store.setBubblePos(this@FloatingService, lp.x, lp.y)
                                applyWatchSoon()
                            } else if (e.actionMasked == MotionEvent.ACTION_UP) {
                                toggleUserHidden()
                            }
                        }
                    }
                }
                return true
            }
        })
        wm.addView(tv, lp)
        toggleView = tv
        toggleLp = lp
        applyWatchSoon()
    }

    private fun toggleUserHidden() {
        userHidden = !userHidden
        rebuild()
        toggleView?.text = if (userHidden) "○" else "●"
        toggleView?.alpha = if (userHidden) 0.35f else 0.6f
        updateNotification()
    }

    // ---------------------------------------------------------------- لمس الزر وانت ماسك اللعبة (مراقبة اللمس الخام)

    private val watchRunnable = Runnable { applyWatch() }

    private fun applyWatchSoon() {
        main.removeCallbacks(watchRunnable)
        main.postDelayed(watchRunnable, 250)
    }

    @Suppress("DEPRECATION")
    private fun applyWatch() {
        if (!::wm.isInitialized) return
        val mode = Store.mode(this)
        val native = KeySender.nativeAvailable(this)
        val ids = ArrayList<String>()
        val rects = ArrayList<NativeLoops.WRect>()
        val pads = ArrayList<NativeLoops.PadSpec>()
        val dm = android.util.DisplayMetrics()
        val d = wm.defaultDisplay
        d.getRealMetrics(dm)
        val dw = dm.widthPixels
        val dh = dm.heightPixels
        val rot = d.rotation
        if (native && Store.watchTouch(this)) {
            for ((id, lp) in lps) {
                val c = cfgs[id] ?: continue
                if (!views.containsKey(id) || c.kind == BtnCfg.KIND_PAD) continue
                val flags = (if (c.passThrough) 1 else 0) or (if (c.slideTrigger) 2 else 0)
                ids.add(id)
                rects.add(NativeLoops.WRect(ids.size - 1, lp.x, lp.y, lp.x + lp.width, lp.y + lp.height, flags))
            }
            val tl = toggleLp
            if (tl != null && toggleView != null) {
                ids.add("__toggle__")
                rects.add(NativeLoops.WRect(ids.size - 1, tl.x, tl.y, tl.x + tl.width, tl.y + tl.height, 0))
            }
        }
        if (native && !editMode) {
            for ((id, lp) in lps) {
                val c = cfgs[id] ?: continue
                if (c.kind != BtnCfg.KIND_PAD || !views.containsKey(id)) continue
                pads.add(
                    NativeLoops.PadSpec(
                        id.hashCode(), c.padMode, lp.x, lp.y, lp.x + lp.width, lp.y + lp.height,
                        dw, dh, rot, c.padSens.toFloat(), c.padClick,
                        c.anchorX, c.anchorY, c.anchorRawX, c.anchorRawY, c.zone, c.invX, c.invY,
                        applicationInfo.sourceDir
                    )
                )
            }
        }
        watchIds = ids
        val prof = try {
            Store.active(this)
        } catch (_: Throwable) {
            null
        }
        val remapRules =
            if (native && !editMode && !hidden && prof != null && prof.remapOn) prof.remap.toList()
            else emptyList()
        io.execute {
            try {
                KeySender.nativeRemapStop(mode)
                if (remapRules.isNotEmpty() && !KeySender.nativeRemapStart(this, mode, remapRules, dw, dh, rot)) {
                    toast("الريماب: " + KeySender.lastErr)
                }
                KeySender.nativePadStopAll(mode)
                if (rects.isEmpty()) {
                    if (watching) {
                        KeySender.nativeUnwatch(mode)
                        watching = false
                    }
                } else {
                    if (mode == KeySender.MODE_SHIZUKU) KeySender.bindShizuku(this)
                    watching = KeySender.nativeWatch(this, mode, dw, dh, rot, rects) { rid, down, kind ->
                        onWatchHit(rid, down, kind)
                    }
                    if (!watching && rects.any { (it.flags and 1) != 0 }) {
                        // المراقب ما اشتغل: نرجّع أزرار التمرير تستقبل اللمس عشان ما تصير ميتة
                        ptDisabled = true
                        toast("تمرير اللمس ما اشتغل: " + KeySender.lastErr)
                        main.post { rebuild() }
                    }
                }
                for (p in pads) {
                    if (!KeySender.nativePadStart(this, mode, p)) {
                        toast("مربع التتبع: " + KeySender.lastErr)
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * جاء من المراقب. kind: 0 إصبع ثاني نزل على الزر وانت ماسك اللعبة، 1 زر تمرير لمس، 2 انزلاق على الزر.
     * في النوع 0 لو التراكب استقبل اللمسة بنفسه (لعبة تدعم اللمس المتعدد) نتجاهل عشان ما تتنفذ مرتين.
     */
    private fun onWatchHit(rid: Int, down: Boolean, kind: Int) {
        val id = watchIds.getOrNull(rid) ?: return
        main.post {
            if (editMode) return@post
            if (down) {
                if (kind == 0) {
                    rawPending.add(id)
                    main.postDelayed({
                        if (rawPending.remove(id) && !overlayDown.contains(id)) rawPress(id, true)
                    }, 25)
                } else {
                    rawPress(id, true)
                }
            } else {
                if (kind == 0) {
                    main.postDelayed({
                        rawPending.remove(id)
                        rawPress(id, false)
                    }, 30)
                } else {
                    rawPress(id, false)
                }
            }
        }
    }

    private fun rawPress(id: String, down: Boolean) {
        if (down) {
            rawHeld.add(id)
            views[id]?.let { it.scaleX = 0.88f; it.scaleY = 0.88f }
            if (id == "__toggle__") toggleUserHidden() else cfgs[id]?.let { fire(it, true) }
        } else if (rawHeld.remove(id)) {
            views[id]?.let { it.scaleX = 1f; it.scaleY = 1f }
            if (id != "__toggle__") cfgs[id]?.let { fire(it, false) }
        }
    }

    private fun applyForeground(pkg: String) {
        if (pkg.isEmpty() || !::wm.isInitialized) return
        if (pkg == packageName) {
            if (hidden) {
                hidden = false
                rebuild()
            }
            return
        }
        val match = Store.profiles(this).firstOrNull { it.pkg == pkg }
        if (match != null) {
            var changed = false
            if (match.id != Store.activeId(this)) {
                Store.setActive(this, match.id)
                changed = true
                toast("الملف: ${match.name}")
            }
            if (hidden) {
                hidden = false
                changed = true
            }
            if (changed) {
                rebuild()
                updateNotification()
            }
        } else if (Store.hideOutside(this)) {
            if (!hidden) {
                hidden = true
                rebuild()
            }
        } else if (hidden) {
            hidden = false
            rebuild()
        }
    }

    // ---------------------------------------------------------------- الأزرار

    private fun rebuild() {
        stopAllAutos()
        helds.values.forEach { h -> h.futures.forEach { it.cancel(false) } }
        helds.clear()
        views.values.forEach { runCatching { wm.removeView(it) } }
        views.clear()
        lps.clear()
        cfgs.clear()
        overlayDown.clear()
        rawPending.clear()
        rawHeld.clear()
        if (!hidden && !userHidden) Store.load(this).forEach { addButton(it) }
        applyWatchSoon()
    }

    @Volatile private var ptDisabled = false

    private fun passThroughOn(cfg: BtnCfg): Boolean =
        cfg.kind != BtnCfg.KIND_PAD && cfg.passThrough && !editMode && !ptDisabled &&
            Store.watchTouch(this) && KeySender.nativeAvailable(this)

    private fun hasMotion(cfg: BtnCfg): Boolean =
        cfg.steps.any { it.type == Step.TYPE_DRAG || it.type == Step.TYPE_REC }

    @Suppress("DEPRECATION")
    private fun targetXY(x: Int, y: Int, rawX: Int = -1, rawY: Int = -1): Target {
        val dm = android.util.DisplayMetrics()
        val d = wm.defaultDisplay
        d.getRealMetrics(dm)
        return Target(x, y, rawX, rawY, dm.widthPixels, dm.heightPixels, d.rotation)
    }

    private fun circle(cfg: BtnCfg, active: Boolean = false): GradientDrawable = GradientDrawable().apply {
        if (cfg.kind == BtnCfg.KIND_PAD) {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14).toFloat()
        } else {
            shape = GradientDrawable.OVAL
        }
        setColor(cfg.effectiveColor() or 0xFF000000.toInt())
        when {
            editMode -> setStroke(dp(3), 0xFFFFEB3B.toInt())
            active -> setStroke(dp(4), 0xFF00E676.toInt())
            else -> setStroke(dp(2), Color.WHITE)
        }
    }

    private fun addButton(cfg: BtnCfg) {
        cfgs[cfg.id] = cfg
        val size = dp(cfg.size)
        val tv = TextView(this).apply {
            text = cfg.label
            gravity = Gravity.CENTER
            setTextColor(cfg.labelColor())
            textSize = when (cfg.label.length) { 1 -> 22f; 2 -> 18f; else -> 14f }
            typeface = Typeface.DEFAULT_BOLD
            background = circle(cfg)
            alpha = cfg.opacity / 100f
        }
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                // مهم: يخلي الزر يستقبل لمستك حتى لو إصبعك الثاني ماسك اللعبة (الأيم)
                WindowManager.LayoutParams.FLAG_SPLIT_TOUCH or
                // تمرير اللمس: الزر ما يستقبل لمس، والمساعد (evdev) يكتشف اللمسة وينفّذ، واللعبة تستقبلها
                (if (passThroughOn(cfg)) WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else 0),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = cfg.posX
            y = cfg.posY
        }

        lps[cfg.id] = lp
        tv.setOnTouchListener(object : View.OnTouchListener {
            var sx = 0
            var sy = 0
            var tx = 0f
            var ty = 0f
            var active = false

            override fun onTouch(v: View, e: MotionEvent): Boolean {
                val c = cfgs[cfg.id] ?: return true
                if (c.kind == BtnCfg.KIND_PAD && !editMode) return true
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        active = true
                        overlayDown.add(cfg.id)
                        sx = lp.x; sy = lp.y
                        tx = e.rawX; ty = e.rawY
                        if (!editMode) {
                            v.scaleX = 0.88f
                            v.scaleY = 0.88f
                            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            fire(c, true)
                        }
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (editMode && active) {
                            lp.x = sx + (e.rawX - tx).toInt()
                            lp.y = sy + (e.rawY - ty).toInt()
                            wm.updateViewLayout(v, lp)
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (active) {
                            active = false
                            overlayDown.remove(cfg.id)
                            v.scaleX = 1f
                            v.scaleY = 1f
                            if (editMode) {
                                c.posX = lp.x
                                c.posY = lp.y
                                Store.upsert(this@FloatingService, c)
                                applyWatchSoon()
                                val moved = Math.abs(lp.x - sx) + Math.abs(lp.y - sy)
                                if (moved < dp(8) && e.actionMasked == MotionEvent.ACTION_UP) {
                                    openEditor(c.id)
                                }
                            } else {
                                fire(c, false)
                            }
                        }
                    }
                }
                return true
            }
        })

        wm.addView(tv, lp)
        views[cfg.id] = tv
    }

    // ---------------------------------------------------------------- تنفيذ الخطوات (ماكرو)

    @Suppress("DEPRECATION")
    private fun target(s: Step): Target {
        val dm = android.util.DisplayMetrics()
        val d = wm.defaultDisplay
        d.getRealMetrics(dm)
        return Target(s.x, s.y, s.rawX, s.rawY, dm.widthPixels, dm.heightPixels, d.rotation)
    }

    private fun stepTargets(cfg: BtnCfg): List<Target?> =
        cfg.steps.map { if (it.type == Step.TYPE_TAP) target(it) else null }

    /** وقت بداية كل خطوة بالمللي ثانية */
    private fun planStarts(cfg: BtnCfg): LongArray {
        val steps = cfg.steps
        val starts = LongArray(steps.size)
        if (cfg.allTogether) {
            steps.forEachIndexed { i, s -> starts[i] = s.delayMs.toLong() }
            return starts
        }
        var prevStart = 0L
        var prevEnd = 0L
        steps.forEachIndexed { i, s ->
            val st = when {
                i == 0 -> s.delayMs.toLong()
                s.parallel -> prevStart + s.delayMs
                else -> prevEnd + s.delayMs
            }
            starts[i] = st
            prevStart = st
            prevEnd = st + s.durationMs()
        }
        return starts
    }

    private fun safeRun(block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            val now = System.currentTimeMillis()
            if (now - lastToast > 2000) {
                lastToast = now
                toast("تعذر التنفيذ: " + (t.cause?.message ?: t.message ?: "خطأ"))
            }
        }
    }

    /** سحب أو إعادة تشغيل تسجيل مرة وحدة عن طريق مساعد C++ */
    private fun playMotion(btnId: String, idx: Int, s: Step, mode: String) {
        val drag = s.type == Step.TYPE_DRAG
        val t1 = if (drag) targetXY(s.x, s.y, s.rawX, s.rawY) else null
        val t2 = if (drag) targetXY(s.x2, s.y2) else null
        val ns = NativeLoops.NStep(
            if (drag) 3 else 4, (btnId + "#" + idx).hashCode(), t1, "", 0, 0L, s.holdMs, t2, s.rec
        )
        val ok = KeySender.nativeAutoStart(this, mode, (btnId + "#m" + idx).hashCode(), 100L, listOf(ns), true)
        if (!ok) error(KeySender.lastErr.ifBlank { "السحب والتسجيل يحتاجون محرك C++ (root أو Shizuku)" })
    }

    /** يشغّل تطبيق أو يفتح رابط (خطوة من نوع تشغيل تطبيق) */
    private fun launchApp(s: Step) {
        val intent: Intent? = when {
            s.url.isNotBlank() -> Intent(Intent.ACTION_VIEW, Uri.parse(s.url)).also {
                if (s.pkg.isNotBlank()) it.setPackage(s.pkg)
            }
            s.pkg.isNotBlank() -> packageManager.getLaunchIntentForPackage(s.pkg)
            else -> null
        }
        if (intent == null) error("التطبيق غير موجود: ${s.pkg}")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
    }

    /** act: 0 = ضغطة كاملة، 1 = نزول فقط، 2 = رفع فقط */
    private fun doStep(btnId: String, idx: Int, s: Step, mode: String, separate: Boolean, tgt: Target?, act: Int) {
        val keyId = (btnId + "#" + idx).hashCode()
        when (s.type) {
            Step.TYPE_TAP -> {
                val t = tgt ?: error("ما فيه هدف للضغطة")
                when (act) {
                    0 -> KeySender.touch(mode, keyId, t, s.holdMs, separate)
                    1 -> KeySender.touchDown(mode, keyId, t, s.holdMs, separate)
                    else -> KeySender.touchUp(mode, keyId)
                }
            }
            Step.TYPE_APP -> {
                if (act != 2) launchApp(s)
            }
            Step.TYPE_DRAG, Step.TYPE_REC -> {
                if (act != 2) playMotion(btnId, idx, s, mode)
            }
            Step.TYPE_DEVKEY -> {
                val code = Store.linuxCode(s.dkey)
                if (s.device.isBlank()) error("اختر الجهاز في إعدادات الخطوة")
                if (code <= 0) error("زر الجهاز غير معروف: ${s.dkey}")
                when (act) {
                    0 -> KeySender.devPress(mode, s.device, code, s.holdMs)
                    1 -> KeySender.devKey(mode, s.device, code, 1)
                    else -> KeySender.devKey(mode, s.device, code, 0)
                }
            }
            else -> {
                val code = Store.parseKeyCode(s.key)
                if (code == 0) error("مفتاح غير معروف: ${s.key}")
                val scan = Store.scanCodeFor(code)
                when (act) {
                    0 -> KeySender.pressKey(mode, code, scan, s.holdMs)
                    1 -> KeySender.keyDown(mode, code, scan)
                    else -> KeySender.keyUp(mode, code, scan)
                }
            }
        }
    }

    private fun keyIdOf(cfg: BtnCfg, i: Int) = (cfg.id + "#" + i).hashCode()

    /** يجدول مهمة، ولو تكررت الأخطاء في تكرار تلقائي نوقفه بدل ما نغرق الجوال */
    private fun later(btnId: String, delayMs: Long, block: () -> Unit) {
        pool.schedule(
            Runnable {
                try {
                    block()
                    fails[btnId] = 0
                } catch (t: Throwable) {
                    val n = (fails[btnId] ?: 0) + 1
                    fails[btnId] = n
                    val now = System.currentTimeMillis()
                    if (now - lastToast > 2000) {
                        lastToast = now
                        toast("تعذر التنفيذ: " + (t.cause?.message ?: t.message ?: "خطأ"))
                    }
                    if (n >= 5) {
                        main.post {
                            if (autoState.containsKey(btnId)) {
                                stopAuto(btnId)
                                toast("وقف التكرار بعد 5 أخطاء متتالية")
                            }
                        }
                    }
                }
            },
            delayMs, TimeUnit.MILLISECONDS
        )
    }

    private fun groupByStart(starts: LongArray): LinkedHashMap<Long, MutableList<Int>> {
        val m = LinkedHashMap<Long, MutableList<Int>>()
        starts.indices.forEach { m.getOrPut(starts[it]) { mutableListOf() }.add(it) }
        return m
    }

    /**
     * يجدول كل الخطوات مرة وحدة حسب التوقيت.
     * الخطوات اللي تبدأ بنفس اللحظة تنكتب كلها في إطار لمس واحد، فتنضغط فعلاً مع بعض
     * (بدل ما كل وحدة تنضغط من خيط منفصل وتتغير الأولوية).
     */
    private fun runOnce(cfg: BtnCfg, mode: String, separate: Boolean, tgts: List<Target?>) {
        val starts = planStarts(cfg)
        for ((st, idxs) in groupByStart(starts)) {
            val singles = ArrayList<Int>()

            val taps = idxs.filter { cfg.steps[it].type == Step.TYPE_TAP }
                .groupBy { cfg.steps[it].holdMs }
            for ((hold, list) in taps) {
                if (list.size >= 2) {
                    val items = list.map { KeySender.TapItem(keyIdOf(cfg, it), tgts[it]!!) }
                    later(cfg.id, st) { KeySender.touchGroup(mode, items, hold, separate) }
                } else {
                    singles.addAll(list)
                }
            }

            val devs = idxs.filter { cfg.steps[it].type == Step.TYPE_DEVKEY }
                .groupBy { cfg.steps[it].device to cfg.steps[it].holdMs }
            for ((k, list) in devs) {
                val codes = list.map { Store.linuxCode(cfg.steps[it].dkey) }
                if (list.size >= 2 && k.first.isNotBlank() && codes.all { it > 0 }) {
                    later(cfg.id, st) { KeySender.devPressGroup(mode, k.first, codes, k.second) }
                } else {
                    singles.addAll(list)
                }
            }

            idxs.filter {
                cfg.steps[it].type != Step.TYPE_TAP && cfg.steps[it].type != Step.TYPE_DEVKEY
            }.forEach { singles.add(it) }
            singles.forEach { i ->
                later(cfg.id, st) { doStep(cfg.id, i, cfg.steps[i], mode, separate, tgts[i], 0) }
            }
        }
    }

    private fun macroDown(cfg: BtnCfg, mode: String, separate: Boolean, tgts: List<Target?>) {
        helds.remove(cfg.id)?.let { macroUpInternal(cfg, it, mode, separate) }
        val h = Held()
        helds[cfg.id] = h
        val starts = planStarts(cfg)
        for ((st, idxs) in groupByStart(starts)) {
            val taps = idxs.filter { cfg.steps[it].type == Step.TYPE_TAP }
            val rest = if (taps.size >= 2) idxs.filter { cfg.steps[it].type != Step.TYPE_TAP } else idxs
            if (taps.size >= 2) {
                val items = taps.map { KeySender.TapItem(keyIdOf(cfg, it), tgts[it]!!) }
                val hold = cfg.steps[taps[0]].holdMs
                h.futures.add(
                    pool.schedule(
                        Runnable {
                            taps.forEach { h.ran.add(it) }
                            safeRun { KeySender.touchDownGroup(mode, items, hold, separate) }
                        },
                        st, TimeUnit.MILLISECONDS
                    )
                )
            }
            rest.forEach { i ->
                h.futures.add(
                    pool.schedule(
                        Runnable {
                            h.ran.add(i)
                            safeRun { doStep(cfg.id, i, cfg.steps[i], mode, separate, tgts[i], 1) }
                        },
                        st, TimeUnit.MILLISECONDS
                    )
                )
            }
        }
    }

    private fun macroUp(cfg: BtnCfg, mode: String, separate: Boolean) {
        val h = helds.remove(cfg.id) ?: return
        macroUpInternal(cfg, h, mode, separate)
    }

    private fun macroUpInternal(cfg: BtnCfg, h: Held, mode: String, separate: Boolean) {
        h.futures.forEach { it.cancel(false) }
        val ran = cfg.steps.indices.filter { h.ran.contains(it) }
        val tapIds = ran.filter { cfg.steps[it].type == Step.TYPE_TAP }.map { keyIdOf(cfg, it) }
        if (tapIds.isNotEmpty()) {
            pool.execute { safeRun { KeySender.touchUpGroup(mode, tapIds) } }
        }
        ran.filter { cfg.steps[it].type != Step.TYPE_TAP }.forEach { i ->
            pool.execute { safeRun { doStep(cfg.id, i, cfg.steps[i], mode, separate, null, 2) } }
        }
    }

    /** ينفذ الزر. down=true عند لمس الزر، false عند رفع الإصبع. */
    private fun fire(cfg: BtnCfg, down: Boolean) {
        val mode = Store.mode(this)
        val separate = Store.separate(this)
        if (mode == KeySender.MODE_SHIZUKU) KeySender.bindShizuku(this)
        if (cfg.auto || (cfg.holdMode && hasMotion(cfg))) {
            handleAuto(cfg, down)
            return
        }
        if (cfg.holdMode) {
            if (down) macroDown(cfg, mode, separate, stepTargets(cfg)) else macroUp(cfg, mode, separate)
        } else if (down) {
            runOnce(cfg, mode, separate, stepTargets(cfg))
        }
    }

    // ---------------------------------------------------------------- تكرار تلقائي (Auto click)

    private fun handleAuto(cfg: BtnCfg, down: Boolean) {
        if (cfg.autoToggle) {
            if (down) {
                if (autoState.containsKey(cfg.id)) stopAuto(cfg.id) else startAuto(cfg)
            }
        } else {
            if (down) startAuto(cfg) else stopAuto(cfg.id)
        }
    }

    /** يحاول يشغّل التكرار بمحرك C++. يرجع false لو غير ممكن فنرجع للتكرار العادي. */
    private fun startNative(run: BtnCfg, tgts: List<Target?>, mode: String, interval: Long): Boolean {
        if (run.steps.any { it.type == Step.TYPE_APP }) return false
        val starts = planStarts(run)
        val specs = ArrayList<NativeLoops.NStep>()
        run.steps.forEachIndexed { i, s ->
            when (s.type) {
                Step.TYPE_TAP ->
                    specs.add(NativeLoops.NStep(0, keyIdOf(run, i), tgts[i], "", 0, starts[i], s.holdMs))
                Step.TYPE_DRAG ->
                    specs.add(
                        NativeLoops.NStep(
                            3, keyIdOf(run, i), targetXY(s.x, s.y, s.rawX, s.rawY), "", 0, starts[i],
                            s.holdMs, targetXY(s.x2, s.y2)
                        )
                    )
                Step.TYPE_REC ->
                    specs.add(NativeLoops.NStep(4, keyIdOf(run, i), null, "", 0, starts[i], s.holdMs, null, s.rec))
                Step.TYPE_DEVKEY -> {
                    val code = Store.linuxCode(s.dkey)
                    if (s.device.isBlank() || code <= 0) return false
                    specs.add(NativeLoops.NStep(1, keyIdOf(run, i), null, s.device, code, starts[i], s.holdMs))
                }
                else -> {
                    val scan = Store.scanCodeFor(Store.parseKeyCode(s.key))
                    if (scan <= 0) return false
                    specs.add(NativeLoops.NStep(2, keyIdOf(run, i), null, "", scan, starts[i], s.holdMs))
                }
            }
        }
        return KeySender.nativeAutoStart(this, mode, run.id.hashCode(), interval, specs)
    }

    private fun startAuto(cfg: BtnCfg) {
        stopAuto(cfg.id)
        val mode = Store.mode(this)
        val separate = Store.separate(this)
        if (mode == KeySender.MODE_SHIZUKU) KeySender.bindShizuku(this)
        // أحداث الأزرار (Key) لو كثرت تخلي أندرويد يأخر اللمس: نحدد حد أدنى 50ms لها
        val hasKeys = cfg.steps.any { it.type == Step.TYPE_KEY || it.type == Step.TYPE_DEVKEY }
        val motion = hasMotion(cfg)
        val st0 = planStarts(cfg)
        val motionMs = cfg.steps.indices.maxOfOrNull { st0[it] + cfg.steps[it].durationMs() } ?: 0L
        val base = if (cfg.auto) cfg.intervalMs.toLong() else motionMs + 30L
        val interval = (if (motion) maxOf(base, motionMs + 20L) else base)
            .coerceAtLeast(if (hasKeys) 50L else 10L)
        // مدة الضغطة: لأحداث الأزرار نخليها ما تقل عن 30ms وفاصل الرفع ما يقل عن 20ms (عشان التطبيقات ما تفوّتها)
        val maxHold = if (hasKeys) (interval - 20).toInt().coerceAtLeast(30) else (interval - 4).toInt().coerceAtLeast(8)
        val minHold = if (hasKeys) 30 else 8
        val run = cfg.copy(
            steps = cfg.steps.map {
                if (it.type == Step.TYPE_DRAG || it.type == Step.TYPE_REC || it.type == Step.TYPE_APP) it
                else it.copy(holdMs = it.holdMs.coerceIn(minHold, maxHold))
            }.toMutableList()
        )
        val tgts = stepTargets(run)
        views[cfg.id]?.background = circle(cfg, true)
        fails[cfg.id] = 0
        autoState[cfg.id] = 1
        io.execute {
            val ok = try {
                if (mode == KeySender.MODE_SHIZUKU) KeySender.waitReady(3000)
                startNative(run, tgts, mode, interval)
            } catch (t: Throwable) {
                false
            }
            main.post {
                val st = autoState[cfg.id]
                if (st != 1) {
                    // انلغى أثناء التجهيز
                    if (ok) io.execute { runCatching { KeySender.nativeAutoStop(mode, cfg.id.hashCode()) } }
                } else if (ok) {
                    autoState[cfg.id] = 2
                } else if (motion) {
                    autoState.remove(cfg.id)
                    views[cfg.id]?.background = circle(cfg, false)
                    toast("السحب والتسجيل يحتاجون محرك C++: " + KeySender.lastErr)
                } else {
                    autoState[cfg.id] = 3
                    startKotlinLoop(cfg.id, run, mode, separate, tgts, interval)
                }
            }
        }
    }

    /** الطريقة الاحتياطية (أثقل على البطارية): تكرار من خيوط Kotlin */
    private fun startKotlinLoop(
        id: String, run: BtnCfg, mode: String, separate: Boolean, tgts: List<Target?>, interval: Long
    ) {
        val ex = Executors.newSingleThreadScheduledExecutor()
        autos[id] = ex
        // FixedDelay (مو FixedRate) عشان ما تتجمع نبضات وتنفجر مرة وحدة. ونتخطى النبضة لو في مهام متراكمة.
        ex.scheduleWithFixedDelay({
            try {
                if (pool.queue.size <= 40) runOnce(run, mode, separate, tgts)
            } catch (_: Throwable) {
            }
        }, 0L, interval, TimeUnit.MILLISECONDS)
    }

    private fun stopAuto(id: String) {
        val st = autoState.remove(id)
        if (st == 2) {
            val mode = Store.mode(this)
            try {
                io.execute { runCatching { KeySender.nativeAutoStop(mode, id.hashCode()) } }
            } catch (_: Throwable) {
            }
        }
        autos.remove(id)?.shutdownNow()
        val c = cfgs[id]
        if (c != null) views[id]?.background = circle(c, false)
    }

    private fun stopAllAutos() {
        autoState.keys.toList().forEach { stopAuto(it) }
        autos.values.forEach { runCatching { it.shutdownNow() } }
        autos.clear()
    }

    // ---------------------------------------------------------------- اختيار الموقع

    /** حفظ نقطة لمس لقاعدة ريماب (الاختيار من الشاشة) */
    private fun saveRuleCoord(ruleId: String, px: Int, py: Int, raw: IntArray?) {
        val prof = Store.active(this)
        val r = prof.remap.firstOrNull { it.id == ruleId } ?: return
        r.x = px
        r.y = py
        r.rawX = raw?.get(0) ?: -1
        r.rawY = raw?.get(1) ?: -1
        Store.saveRemap(this, prof.remap)
    }

    private fun startRecord(id: String, stepIdx: Int, secs: Int) {
        val mode = Store.mode(this)
        toast("بعد 3 ثواني يبدأ التسجيل ($secs ثواني). افتح اللعبة وجهّز إصبعك!")
        main.postDelayed({
            Thread {
                if (!KeySender.nativeRecStart(this, mode)) {
                    toast("فشل بدء التسجيل: " + KeySender.lastErr)
                    return@Thread
                }
                toast("● يسجّل الحين… سوّ لمساتك")
                try {
                    Thread.sleep(secs * 1000L)
                } catch (_: Throwable) {
                }
                val text = KeySender.nativeRecStop(mode)
                if (text == null) {
                    toast("فشل إيقاف التسجيل: " + KeySender.lastErr)
                    return@Thread
                }
                val c = Store.load(this).firstOrNull { it.id == id }
                val st = c?.steps?.getOrNull(stepIdx)
                if (c != null && st != null) {
                    st.rec = text
                    Store.upsert(this, c)
                    cfgs[id] = c
                }
                toast("تم التسجيل: " + text.lineSequence().count { it.startsWith("F ") } + " إطار")
            }.start()
        }, 3000)
    }

    private fun startPick(id: String, step: Int, which: Int) {
        toast("بعد 5 ثواني يظهر غطاء الاختيار. افتح اللعبة الحين!")
        main.postDelayed({ showPicker(id, step, which) }, 5000)
    }

    private fun showPicker(id: String, stepIdx: Int, which: Int) {
        picker?.let { runCatching { wm.removeView(it) } }
        val hint = "اضغط على مكان الهدف ثم ارفع إصبعك"
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            strokeWidth = dp(3).toFloat()
            style = Paint.Style.STROKE
            textAlign = Paint.Align.CENTER
        }
        val v = object : View(this) {
            var cx = -1f
            var cy = -1f

            override fun onDraw(canvas: Canvas) {
                canvas.drawColor(0x66000000)
                val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    textSize = dp(18).toFloat()
                    textAlign = Paint.Align.CENTER
                    style = Paint.Style.FILL
                }
                canvas.drawText(hint, width / 2f, dp(80).toFloat(), tp)
                if (cx >= 0) {
                    canvas.drawCircle(cx, cy, dp(16).toFloat(), paint)
                    canvas.drawLine(cx - dp(30), cy, cx + dp(30), cy, paint)
                    canvas.drawLine(cx, cy - dp(30), cx, cy + dp(30), paint)
                }
            }

            override fun onTouchEvent(e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                        cx = e.x; cy = e.y
                        invalidate()
                    }
                    MotionEvent.ACTION_UP -> {
                        val px = e.rawX.toInt()
                        val py = e.rawY.toInt()
                        runCatching { wm.removeView(this) }
                        picker = null
                        val mode = Store.mode(this@FloatingService)
                        io.execute {
                            try {
                                Thread.sleep(80)
                            } catch (_: Throwable) {
                            }
                            val raw = try {
                                KeySender.stopCapture(mode)
                            } catch (t: Throwable) {
                                null
                            }
                            val c = if (stepIdx == -2) null
                            else Store.load(this@FloatingService).firstOrNull { it.id == id }
                            val st = c?.steps?.getOrNull(stepIdx)
                            if (c != null && stepIdx < 0) {
                                // نقطة الكاميرا لمربع التتبع
                                c.anchorX = px
                                c.anchorY = py
                                c.anchorRawX = raw?.get(0) ?: -1
                                c.anchorRawY = raw?.get(1) ?: -1
                                Store.upsert(this@FloatingService, c)
                                cfgs[id] = c
                            } else if (c != null && st != null) {
                                if (which == 1) {
                                    st.x2 = px
                                    st.y2 = py
                                } else {
                                    st.x = px
                                    st.y = py
                                    st.rawX = raw?.get(0) ?: -1
                                    st.rawY = raw?.get(1) ?: -1
                                }
                                Store.upsert(this@FloatingService, c)
                                cfgs[id] = c
                            }
                            if (stepIdx == -2) saveRuleCoord(id, px, py, raw)
                            toast(
                                "تم حفظ الموقع: ($px, $py)" +
                                    (if (raw != null) "\nلمس خام: (${raw[0]}, ${raw[1]}) ✅"
                                    else "\nبدون إحداثيات خام (راح يتحول تلقائياً)")
                            )
                        }
                    }
                }
                return true
            }
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        wm.addView(v, lp)
        picker = v
        val mode = Store.mode(this)
        io.execute {
            try {
                if (mode == KeySender.MODE_SHIZUKU) {
                    KeySender.bindShizuku(this)
                    KeySender.waitReady(3000)
                }
                KeySender.startCapture(mode)
            } catch (t: Throwable) {
            }
        }
    }

    // ---------------------------------------------------------------- إشعار

    private fun editorIntent(editId: String?): Intent {
        val i = Intent(this, QuickEditActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        if (editId != null) i.putExtra("edit_id", editId)
        return i
    }

    private fun openEditor(editId: String?) {
        try {
            startActivity(editorIntent(editId))
        } catch (t: Throwable) {
            toast("تعذر فتح المحرر: " + (t.message ?: ""))
        }
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "الأزرار العائمة", NotificationManager.IMPORTANCE_LOW)
        )
        fun svc(code: Int, action: String) = PendingIntent.getService(
            this, code,
            Intent(this, FloatingService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE
        )
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val quick = PendingIntent.getActivity(
            this, 4, editorIntent(null), PendingIntent.FLAG_IMMUTABLE
        )
        fun act(icon: Int, title: String, pi: PendingIntent) =
            Notification.Action.Builder(Icon.createWithResource(this, icon), title, pi).build()

        val profName = try {
            Store.active(this).name
        } catch (_: Throwable) {
            ""
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("الأزرار العائمة شغّالة")
            .setContentText(
                "الملف: $profName" + (if (editMode) " | وضع التحريك" else "")
            )
            .setContentIntent(open)
            .addAction(act(android.R.drawable.ic_menu_manage, "تعديل", quick))
            .addAction(act(android.R.drawable.ic_menu_edit, if (editMode) "تثبيت" else "تحريك", svc(2, ACTION_EDIT)))
            .addAction(
                act(
                    android.R.drawable.ic_menu_view,
                    if (userHidden) "إظهار" else "إخفاء",
                    svc(5, ACTION_TOGGLE)
                )
            )
            .setOngoing(true)
            .build()
    }

    companion object {
        const val ACTION_STOP = "com.example.floatingk.STOP"
        const val ACTION_RELOAD = "com.example.floatingk.RELOAD"
        const val ACTION_EDIT = "com.example.floatingk.EDIT"
        const val ACTION_PICK = "com.example.floatingk.PICK"
        const val ACTION_NEXT = "com.example.floatingk.NEXT"
        const val ACTION_TOGGLE = "com.example.floatingk.TOGGLE"
        const val ACTION_REC = "com.example.floatingk.REC"
        private const val CHANNEL = "floating_k"
        private const val NOTIF_ID = 1

        @Volatile var running = false
    }
}
