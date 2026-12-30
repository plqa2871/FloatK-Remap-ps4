package com.example.floatingk

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import rikka.shizuku.Shizuku

open class MainActivity : Activity() {

    /** وضع المحرر السريع (نافذة صغيرة فوق اللعبة تُفتح من الإشعار) */
    protected open val quick: Boolean get() = false

    private lateinit var status: TextView
    private lateinit var list: LinearLayout
    private lateinit var vlist: LinearLayout
    private lateinit var rlist: LinearLayout
    private lateinit var remapCb: CheckBox
    private var ruleDlg: AlertDialog? = null
    private var ruleSeq = 0

    private val remapListener = CompoundButton.OnCheckedChangeListener { _, v ->
        Store.saveRemap(this, Store.remapRules(this), v)
        notifyService(FloatingService.ACTION_RELOAD)
    }
    private lateinit var profileSpinner: Spinner
    private lateinit var profInfo: TextView
    private var profIds: List<String> = emptyList()
    private var dlg: AlertDialog? = null
    private var stepDlg: AlertDialog? = null

    private val permListener =
        Shizuku.OnRequestPermissionResultListener { _, _ -> runOnUiThread { refresh() } }
    private val binderListener = Shizuku.OnBinderReceivedListener { runOnUiThread { refresh() } }
    private val deadListener = Shizuku.OnBinderDeadListener { runOnUiThread { refresh() } }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun EditText.intOr(d: Int): Int = text.toString().trim().toIntOrNull() ?: d

    private fun label(t: String, size: Float, bold: Boolean = false) = TextView(this).apply {
        text = t
        textSize = size
        if (bold) {
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            if (size >= 16f) setTextColor(0xFF4FC3F7.toInt())
        }
        setPadding(0, dp(8), 0, dp(4))
    }

    private fun btn(t: String, onClick: () -> Unit) = Button(this).apply {
        text = t
        setOnClickListener { onClick() }
    }

    private fun numEt(value: Int, hintText: String = "") = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_NUMBER
        setText(value.toString())
        hint = hintText
    }

    private fun onCreateQuick() {
        status = TextView(this)
        vlist = LinearLayout(this)
        window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        root.addView(label("تعديل الأزرار", 20f, true))
        profileSpinner = Spinner(this)
        root.addView(profileSpinner)
        profInfo = label("", 13f)
        root.addView(profInfo)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(list)
        root.addView(btn("+ إضافة زر جديد") {
            val n = Store.load(this).size
            editButton(
                BtnCfg(id = "b" + System.currentTimeMillis(), label = "K", posX = dp(16) + n * dp(64), posY = dp(220)),
                true
            )
        })
        root.addView(btn("تحريك الأزرار على الشاشة") {
            if (FloatingService.running) {
                notifyService(FloatingService.ACTION_EDIT)
                finish()
            } else {
                toast("الأزرار مو شغّالة")
            }
        })
        root.addView(btn("🎤 المساعد") {
            startActivity(Intent(this, AssistantActivity::class.java))
        })
        root.addView(btn("إيقاف الأزرار") {
            stopService(Intent(this, FloatingService::class.java))
            finish()
        })
        root.addView(btn("إغلاق") { finish() })
        setContentView(ScrollView(this).apply { addView(root) })
        refreshProfiles()
        renderList()
        val eid = intent?.getStringExtra("edit_id")
        if (eid != null) {
            Store.load(this).firstOrNull { it.id == eid }?.let { c ->
                list.post { editButton(c, false) }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (quick) {
            onCreateQuick()
            return
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        header.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_logo)
            layoutParams = LinearLayout.LayoutParams(dp(110), dp(60))
        })
        val titleBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleBox.addView(label("FloatingK", 28f, true))
        titleBox.addView(label("أزرار عائمة · تكرار دقيق · مساعد صوتي", 13f))
        header.addView(titleBox)
        root.addView(header)
        root.addView(label("لكل لعبة ملف خاص. وكل زر ممكن يسوي عدة خطوات: ضغطات شاشة، مفاتيح، أزرار أجهزة، بتوقيت وتكرار تلقائي.", 15f))

        status = label("", 15f)
        root.addView(status)

        // ----- الملفات
        root.addView(label("الملفات (ملف لكل لعبة):", 18f, true))
        profileSpinner = Spinner(this)
        root.addView(profileSpinner)
        profInfo = label("", 14f)
        root.addView(profInfo)
        val prow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        prow.addView(btn("+ جديد") { newProfile() })
        prow.addView(btn("تسمية") { renameProfile() })
        prow.addView(btn("حذف") { deleteProfile() })
        prow.addView(btn("اللعبة") { chooseGame() })
        root.addView(prow)
        root.addView(CheckBox(this).apply {
            text = "تبديل الملف تلقائياً حسب اللعبة المفتوحة"
            isChecked = Store.autoSwitch(this@MainActivity)
            setOnCheckedChangeListener { _, v ->
                Store.setAutoSwitch(this@MainActivity, v)
                notifyService(FloatingService.ACTION_RELOAD)
            }
        })
        root.addView(CheckBox(this).apply {
            text = "إخفاء الأزرار لما تكون خارج الألعاب المربوطة"
            isChecked = Store.hideOutside(this@MainActivity)
            setOnCheckedChangeListener { _, v -> Store.setHideOutside(this@MainActivity, v) }
        })

        // ----- خيارات الأزرار العائمة
        root.addView(CheckBox(this).apply {
            text = "زر صغير متحرك لإخفاء/إظهار كل الأزرار"
            isChecked = Store.toggleBubble(this@MainActivity)
            setOnCheckedChangeListener { _, v ->
                Store.setToggleBubble(this@MainActivity, v)
                notifyService(FloatingService.ACTION_RELOAD)
            }
        })
        root.addView(CheckBox(this).apply {
            text = "اللمس المزدوج مع الألعاب (يخليك تضغط الزر العائم وانت ماسك زر في اللعبة)"
            isChecked = Store.watchTouch(this@MainActivity)
            setOnCheckedChangeListener { _, v ->
                Store.setWatchTouch(this@MainActivity, v)
                notifyService(FloatingService.ACTION_RELOAD)
            }
        })

        // ----- طريقة الإرسال
        root.addView(label("طريقة الإرسال:", 16f, true))
        val rg = RadioGroup(this)
        val rbShizuku = RadioButton(this).apply { text = "Shizuku (بدون روت)"; id = View.generateViewId() }
        val rbRoot = RadioButton(this).apply { text = "روت (su)"; id = View.generateViewId() }
        rg.addView(rbShizuku)
        rg.addView(rbRoot)
        rg.check(if (Store.mode(this) == KeySender.MODE_ROOT) rbRoot.id else rbShizuku.id)
        rg.setOnCheckedChangeListener { _, id ->
            Store.setMode(this, if (id == rbRoot.id) KeySender.MODE_ROOT else KeySender.MODE_SHIZUKU)
        }
        root.addView(rg)

        root.addView(CheckBox(this).apply {
            text = "احتياطي: لو فشل اللمس الخام، استخدم نقطة لمس منفصلة"
            isChecked = Store.separate(this@MainActivity)
            setOnCheckedChangeListener { _, v -> Store.setSeparate(this@MainActivity, v) }
        })

        // ----- الصلاحيات
        root.addView(btn("1) إعطاء صلاحية العرض فوق التطبيقات") {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        })
        root.addView(btn("2) طلب صلاحية Shizuku") { requestShizuku() })
        root.addView(btn("اختبار الروت") { testRoot() })
        root.addView(btn("فحص شاشة اللمس (تشخيص)") { diagnose() })
        root.addView(btn("🎤 المساعد (صوت / ذكاء اصطناعي)") {
            startActivity(Intent(this, AssistantActivity::class.java))
        })

        // ----- أزرار الملف الحالي
        root.addView(label("أزرار هذا الملف:", 18f, true))
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(list)
        root.addView(btn("+ إضافة زر جديد") {
            val n = Store.load(this).size
            editButton(
                BtnCfg(id = "b" + System.currentTimeMillis(), label = "K", posX = dp(16) + n * dp(64), posY = dp(220)),
                true
            )
        })

        // ----- الأجهزة الافتراضية
        root.addView(label("أجهزة افتراضية (تظهر للنظام كأنها مشبوكة):", 18f, true))
        val presetSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                VirtualPresets.all.map { it.label }
            )
        }
        root.addView(presetSpinner)
        root.addView(btn("📖 دليل أزرار الكيبورد (كل الأزرار وكيف تخصصها)") { showKeyGuide() })
        root.addView(btn("إنشاء الجهاز الافتراضي") {
            createVirtual(VirtualPresets.all[presetSpinner.selectedItemPosition].key)
        })
        vlist = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(vlist)

        // ----- الريماب
        root.addView(label("الريماب: تحويل أزرار الأجهزة", 18f, true))
        root.addView(
            label(
                "حوّل أزرار يد أو كيبورد أو ماوس لأزرار ثانية (مثل يد Xbox الافتراضية)، أو للمس باللعبة (جويستك وكاميرا وأزرار) مع ضبط تباطؤ الأيم. القواعد خاصة بالملف الحالي.",
                13f
            )
        )
        remapCb = CheckBox(this).apply {
            text = "تفعيل الريماب لهذا الملف (يحجز أجهزة المصدر ويحوّل أزرارها)"
        }
        root.addView(remapCb)
        rlist = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(rlist)
        root.addView(btn("+ قاعدة ريماب جديدة") { editRule(RRule(id = newRid()), true) })
        root.addView(btn("قالب: يد PS4 الحقيقية ← Xbox 360 الافتراضية") { templatePs4ToXbox() })
        root.addView(btn("قالب: فري فاير بكيبورد وماوس (مع تباطؤ الأيم)") { templateFreeFireKm() })
        root.addView(btn("قالب: فري فاير بيد") { templateFreeFirePad() })

        // ----- التشغيل
        root.addView(label("التشغيل:", 18f, true))
        root.addView(btn("تشغيل الأزرار العائمة") { startFloating() })
        root.addView(btn("وضع تحريك الأزرار / تثبيتها") {
            if (FloatingService.running) notifyService(FloatingService.ACTION_EDIT)
            else toast("شغّل الأزرار أول")
        })
        root.addView(btn("إيقاف الأزرار") {
            stopService(Intent(this, FloatingService::class.java))
        })

        root.addView(label("حقل تجربة: اضغط هنا ثم اضغط زر مفتاح، لازم يطلع الحرف:", 14f))
        root.addView(EditText(this).apply { hint = "اكتب هنا للتجربة" })

        setContentView(ScrollView(this).apply { addView(root) })

        Shizuku.addRequestPermissionResultListener(permListener)
        Shizuku.addBinderReceivedListenerSticky(binderListener)
        Shizuku.addBinderDeadListener(deadListener)

        refreshProfiles()
        renderList()
        renderVdevs()
        renderRules()
    }

    override fun onResume() {
        super.onResume()
        refresh()
        refreshProfiles()
        renderList()
        renderVdevs()
        if (!quick) renderRules()
    }

    override fun onDestroy() {
        dlg?.dismiss()
        stepDlg?.dismiss()
        Shizuku.removeRequestPermissionResultListener(permListener)
        Shizuku.removeBinderReceivedListener(binderListener)
        Shizuku.removeBinderDeadListener(deadListener)
        super.onDestroy()
    }

    // ------------------------------------------------------------ الملفات

    private fun refreshProfiles() {
        val profs = Store.profiles(this)
        val act = Store.activeId(this)
        profIds = profs.map { it.id }
        profileSpinner.onItemSelectedListener = null
        profileSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, profs.map { it.name }
        )
        profileSpinner.setSelection(profIds.indexOf(act).coerceAtLeast(0), false)
        profileSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                val pid = profIds.getOrNull(pos) ?: return
                if (pid != Store.activeId(this@MainActivity)) {
                    Store.setActive(this@MainActivity, pid)
                    notifyService(FloatingService.ACTION_RELOAD)
                    renderList()
                    updateProfInfo()
                }
            }

            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        updateProfInfo()
    }

    private fun updateProfInfo() {
        val p = Store.active(this)
        profInfo.text = "الملف الحالي: ${p.name}\nاللعبة المربوطة: " + (if (p.pkg.isBlank()) "—" else p.pkg)
    }

    private fun newProfile() {
        val et = EditText(this).apply { hint = "اسم الملف، مثلاً PUBG" }
        val cb = CheckBox(this).apply { text = "انسخ أزرار الملف الحالي"; isChecked = false }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            addView(et)
            addView(cb)
        }
        AlertDialog.Builder(this)
            .setTitle("ملف جديد")
            .setView(box)
            .setPositiveButton("إنشاء") { _, _ ->
                val name = et.text.toString().trim().ifBlank { "ملف جديد" }
                Store.addProfile(this, name, cb.isChecked)
                notifyService(FloatingService.ACTION_RELOAD)
                refreshProfiles()
                renderList()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun renameProfile() {
        val cur = Store.active(this)
        val et = EditText(this).apply { setText(cur.name) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(et)
        }
        AlertDialog.Builder(this)
            .setTitle("اسم الملف")
            .setView(box)
            .setPositiveButton("حفظ") { _, _ ->
                Store.updateProfile(this, cur.id, et.text.toString().trim().ifBlank { cur.name }, null)
                notifyService(FloatingService.ACTION_RELOAD)
                refreshProfiles()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun deleteProfile() {
        val cur = Store.active(this)
        if (Store.profiles(this).size <= 1) {
            toast("لازم يبقى ملف واحد على الأقل")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("حذف الملف")
            .setMessage("تبي تحذف \"${cur.name}\" مع كل أزراره؟")
            .setPositiveButton("حذف") { _, _ ->
                Store.deleteProfile(this, cur.id)
                notifyService(FloatingService.ACTION_RELOAD)
                refreshProfiles()
                renderList()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun chooseGame() {
        val items = ArrayList<Pair<String, String>>()
        items.add("PUBG Mobile (عالمية)" to "com.tencent.ig")
        items.add("BGMI" to "com.pubg.imobile")
        items.add("PUBG Mobile (كوريا)" to "com.pubg.krmobile")
        items.add("Free Fire" to "com.dts.freefireth")
        items.add("Free Fire MAX" to "com.dts.freefiremax")
        try {
            val pm = packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            pm.queryIntentActivities(intent, 0)
                .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
                .distinctBy { it.second }
                .sortedBy { it.first.lowercase() }
                .forEach { items.add(it) }
        } catch (_: Throwable) {
        }
        items.add("بدون ربط" to "")
        val names = items.map { if (it.second.isEmpty()) it.first else "${it.first}\n${it.second}" }
        AlertDialog.Builder(this)
            .setTitle("اختر اللعبة لهذا الملف")
            .setItems(names.toTypedArray()) { _, i ->
                Store.updateProfile(this, Store.activeId(this), null, items[i].second)
                updateProfInfo()
            }
            .show()
    }

    // ------------------------------------------------------------ قائمة الأزرار

    private fun renderList() {
        list.removeAllViews()
        Store.load(this).forEach { cfg ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            row.addView(TextView(this).apply {
                text = "● ${cfg.label}  —  ${cfg.summary()}"
                textSize = 15f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(btn("تعديل") { editButton(cfg, false) })
            row.addView(btn("حذف") {
                Store.delete(this, cfg.id)
                notifyService(FloatingService.ACTION_RELOAD)
                renderList()
            })
            list.addView(row)
        }
    }

    private val presets = listOf(
        "اختر مفتاح جاهز…" to "",
        "الحرف K" to "K",
        "رفع الصوت" to "VOLUME_UP",
        "خفض الصوت" to "VOLUME_DOWN",
        "كتم الصوت" to "VOLUME_MUTE",
        "تشغيل / إيقاف الوسائط" to "MEDIA_PLAY_PAUSE",
        "Enter" to "ENTER",
        "Space" to "SPACE",
        "رجوع" to "BACK",
        "Home" to "HOME"
    )

    private val devPresets = listOf(
        "اختر زر جاهز…" to "",
        "رفع الصوت" to "KEY_VOLUMEUP",
        "خفض الصوت" to "KEY_VOLUMEDOWN",
        "Power" to "KEY_POWER",
        "× Cross" to "CROSS",
        "○ Circle" to "CIRCLE",
        "△ Triangle" to "TRIANGLE",
        "□ Square" to "SQUARE",
        "L1" to "L1",
        "R1" to "R1",
        "L2" to "L2",
        "R2" to "R2",
        "Share" to "SHARE",
        "Options" to "OPTIONS",
        "PS" to "PS",
        "L3" to "L3",
        "R3" to "R3"
    )

    private fun presetSpinner(items: List<Pair<String, String>>, target: EditText): Spinner =
        Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items.map { it.first }
            )
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    if (pos > 0) target.setText(items[pos].second)
                }

                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }

    // ------------------------------------------------------------ تعديل زر

    private fun editButton(cfg: BtnCfg, isNew: Boolean) {
        val v = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        val labelEt = EditText(this).apply {
            setText(cfg.label)
            hint = "الاسم على الزر (حتى 4 أحرف)"
        }
        v.addView(label("اسم الزر:", 14f))
        v.addView(labelEt)

        // ----- نوع العنصر: زر أو مربع تتبع
        v.addView(label("نوع العنصر:", 14f, true))
        val rgKind = RadioGroup(this)
        val rbBtn = RadioButton(this).apply { text = "زر عائم"; id = View.generateViewId() }
        val rbPad = RadioButton(this).apply {
            text = "مربع تتبع (يحاكي الماوس أو الأنالوج)"
            id = View.generateViewId()
        }
        rgKind.addView(rbBtn)
        rgKind.addView(rbPad)
        rgKind.check(if (cfg.kind == BtnCfg.KIND_PAD) rbPad.id else rbBtn.id)
        v.addView(rgKind)

        val padGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val rgPad = RadioGroup(this)
        val rbPm = RadioButton(this).apply { text = "ماوس (يحرك مؤشر الماوس)"; id = View.generateViewId() }
        val rbPx = RadioButton(this).apply { text = "أنالوج يمين ليد Xbox الافتراضية"; id = View.generateViewId() }
        val rbPp = RadioButton(this).apply { text = "أنالوج يمين ليد PS4 الافتراضية"; id = View.generateViewId() }
        val rbPc = RadioButton(this).apply {
            text = "كاميرا بالسحب: يحاكي الجيروسكوب مع حركة الجوال الحقيقية (أنصح فيه)"
            id = View.generateViewId()
        }
        val rbPg = RadioButton(this).apply {
            text = "جيروسكوب حقيقي بالمربع فقط (تجريبي، روت): حركة الجوال تتعطل"
            id = View.generateViewId()
        }
        rgPad.addView(rbPm)
        rgPad.addView(rbPx)
        rgPad.addView(rbPp)
        rgPad.addView(rbPc)
        rgPad.addView(rbPg)
        rgPad.check(
            when (cfg.padMode) { 1 -> rbPx.id; 2 -> rbPp.id; 3 -> rbPc.id; 4 -> rbPg.id; else -> rbPm.id }
        )
        padGroup.addView(label("المربع يحاكي:", 14f, true))
        padGroup.addView(rgPad)
        val sensLbl = label("الحساسية: ${cfg.padSens}%", 14f)
        val sensBar = SeekBar(this).apply {
            max = 290
            progress = cfg.padSens - 10
        }
        sensBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                sensLbl.text = "الحساسية: ${p + 10}%"
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        padGroup.addView(sensLbl)
        padGroup.addView(sensBar)
        val padClickCb = CheckBox(this).apply {
            text = "لمسة سريعة داخل المربع = كليك (للماوس)"
            isChecked = cfg.padClick
        }
        padGroup.addView(padClickCb)
        val anchorLbl = label("نقطة الكاميرا: (${cfg.anchorX}, ${cfg.anchorY})", 13f)
        padGroup.addView(anchorLbl)
        padGroup.addView(label("حجم منطقة الكاميرا بالبكسل (لوضع الكاميرا):", 13f))
        val zoneEt = numEt(cfg.zone)
        padGroup.addView(zoneEt)
        val invXCb = CheckBox(this).apply { text = "عكس الاتجاه الأفقي"; isChecked = cfg.invX }
        val invYCb = CheckBox(this).apply { text = "عكس الاتجاه الرأسي"; isChecked = cfg.invY }
        padGroup.addView(invXCb)
        padGroup.addView(invYCb)
        padGroup.addView(
            label(
                "وضع الكاميرا: حرّك إصبعك داخل المربع فتتحرك الكاميرا باللعبة مثل السحب على الشاشة، وحركة الجوال الحقيقية تبقى شغّالة معه. اختر نقطة الكاميرا (مكان السحب في اللعبة) من الزر تحت.\n" +
                    "وضع الجيروسكوب الحقيقي: يحقن قراءات جيروسكوب للنظام (يحتاج روت ودعم الحقن في جوالك). أثناء تشغيله الحساسات الحقيقية تتوقف بما فيها الدوران التلقائي.",
                12f
            )
        )
        padGroup.addView(
            label(
                "ملاحظة: الجيروسكوب الحقيقي ما ينفع تحاكيه بدون صلاحيات النظام. المربع يحاكي الماوس أو الأنالوج اليمين (الكاميرا) وهذا يشتغل في المحاكيات والألعاب اللي تدعم الماوس أو اليد. حرّك إصبعك داخل المربع وكأنك تدير الجيروسكوب.",
                12f
            )
        )
        v.addView(padGroup)

        // ----- الخطوات
        val stepsLbl = label("الخطوات (تنفّذ كلها لما تضغط الزر):", 15f, true)
        v.addView(stepsLbl)
        val stepsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        v.addView(stepsBox)

        val togetherCb = CheckBox(this).apply {
            text = "نفّذ كل الخطوات بنفس اللحظة (مثل زر واحد)"
            isChecked = cfg.allTogether
        }
        v.addView(togetherCb)

        v.addView(label("حجم الزر (30 إلى 140):", 14f))
        val sizeEt = numEt(cfg.size)
        v.addView(sizeEt)

        // ----- اللون والشفافية
        v.addView(label("لون الزر:", 14f, true))
        val colorHolder = intArrayOf(cfg.color)
        val hexEt = EditText(this).apply {
            hint = "#RRGGBB (فاضي = تلقائي)"
            setText(if (cfg.color != 0) String.format("#%06X", cfg.color and 0xFFFFFF) else "")
        }
        val preview = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 20f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(dp(60), dp(60))
        }
        val opLabel = label("الشفافية: ${cfg.opacity}%", 14f)
        val opBar = SeekBar(this).apply {
            max = 90
            progress = cfg.opacity - 10
        }
        fun updatePreview() {
            val tmp = cfg.copy(color = colorHolder[0])
            preview.text = labelEt.text.toString().ifBlank { "K" }.take(4)
            preview.setTextColor(tmp.labelColor())
            preview.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(tmp.effectiveColor() or 0xFF000000.toInt())
                setStroke(dp(2), Color.WHITE)
            }
            preview.alpha = (opBar.progress + 10) / 100f
            opLabel.text = "الشفافية: ${opBar.progress + 10}%"
        }
        hexEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val t = s?.toString()?.trim() ?: ""
                if (t.isEmpty()) {
                    colorHolder[0] = 0
                    updatePreview()
                } else {
                    try {
                        colorHolder[0] = Color.parseColor(if (t.startsWith("#")) t else "#$t") and 0xFFFFFF
                        updatePreview()
                    } catch (_: Exception) {
                    }
                }
            }
        })
        val swatches = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(0, 0x1E88E5, 0xE65100, 0x6A1B9A, 0x00897B, 0xD81B60, 0x43A047, 0xFDD835, 0x212121, 0xFFFFFF)
            .forEach { c ->
                swatches.addView(Button(this).apply {
                    text = if (c == 0) "تلقائي" else ""
                    textSize = 10f
                    layoutParams = LinearLayout.LayoutParams(if (c == 0) dp(64) else dp(40), dp(40)).apply {
                        setMargins(dp(3), 0, dp(3), 0)
                    }
                    if (c != 0) {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(c or 0xFF000000.toInt())
                            setStroke(dp(1), Color.GRAY)
                        }
                    }
                    setOnClickListener {
                        colorHolder[0] = c
                        hexEt.setText(if (c != 0) String.format("#%06X", c) else "")
                        updatePreview()
                    }
                })
            }
        v.addView(HorizontalScrollView(this).apply { addView(swatches) })
        v.addView(hexEt)
        v.addView(preview)
        v.addView(opLabel)
        v.addView(opBar)
        opBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                updatePreview()
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        updatePreview()

        val holdCb = CheckBox(this).apply {
            text = "ثبّت كل الخطوات طالما إصبعك على الزر"
            isChecked = cfg.holdMode
        }
        v.addView(holdCb)

        val autoCb = CheckBox(this).apply {
            text = "تكرار تلقائي لكل الخطوات (Auto click)"
            isChecked = cfg.auto
        }
        v.addView(autoCb)
        val intervalLbl = label("كل كم مللي ثانية (50 = 20 مرة بالثانية):", 14f)
        v.addView(intervalLbl)
        val intervalEt = numEt(cfg.intervalMs)
        v.addView(intervalEt)
        val toggleCb = CheckBox(this).apply {
            text = "التكرار يشتغل ويوقف بلمسة (بدل ما يشتغل وانت ماسك الزر)"
            isChecked = cfg.autoToggle
        }
        v.addView(toggleCb)

        val passCb = CheckBox(this).apply {
            text = "تمرير اللمس: لمس الزر يلمس اللي تحته بالشاشة بنفس الوقت (يحتاج محرك C++)"
            isChecked = cfg.passThrough
        }
        v.addView(passCb)
        val slideCb = CheckBox(this).apply {
            text = "انزلاق: لو كنت ماسك الشاشة وحرّكت إصبعك على الزر يضغطه بدون ما ترفع إصبعك (يحتاج محرك C++)"
            isChecked = cfg.slideTrigger
        }
        v.addView(slideCb)

        fun saveAll() {
            cfg.label = labelEt.text.toString().trim().ifBlank { "K" }.take(4)
            cfg.kind = if (rbPad.isChecked) BtnCfg.KIND_PAD else BtnCfg.KIND_BTN
            cfg.padMode = when {
                rbPx.isChecked -> 1
                rbPp.isChecked -> 2
                rbPc.isChecked -> 3
                rbPg.isChecked -> 4
                else -> 0
            }
            cfg.zone = zoneEt.intOr(400).coerceIn(100, 2000)
            cfg.invX = invXCb.isChecked
            cfg.invY = invYCb.isChecked
            cfg.padSens = sensBar.progress + 10
            cfg.padClick = padClickCb.isChecked
            cfg.passThrough = passCb.isChecked
            cfg.slideTrigger = slideCb.isChecked
            cfg.size = sizeEt.intOr(56).coerceIn(30, if (rbPad.isChecked) 400 else 140)
            cfg.holdMode = holdCb.isChecked
            cfg.auto = autoCb.isChecked
            cfg.intervalMs = intervalEt.intOr(100).coerceIn(10, 60000)
            cfg.autoToggle = toggleCb.isChecked
            cfg.allTogether = togetherCb.isChecked
            cfg.color = colorHolder[0]
            cfg.opacity = opBar.progress + 10
            Store.upsert(this, cfg)
            notifyService(FloatingService.ACTION_RELOAD)
            renderList()
        }

        padGroup.addView(btn("اختيار نقطة الكاميرا من الشاشة (وضع الكاميرا)") {
            if (!Settings.canDrawOverlays(this)) {
                toast("أعطِ صلاحية العرض فوق التطبيقات أول")
            } else {
                saveAll()
                startForegroundService(
                    Intent(this, FloatingService::class.java)
                        .setAction(FloatingService.ACTION_PICK)
                        .putExtra("id", cfg.id)
                        .putExtra("step", -1)
                        .putExtra("which", 0)
                )
                dlg?.dismiss()
                if (quick) finish() else moveTaskToBack(true)
            }
        })

        fun renderSteps() {
            stepsBox.removeAllViews()
            cfg.steps.forEachIndexed { i, st ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                row.addView(TextView(this).apply {
                    text = "${i + 1}) ${st.summary()}"
                    textSize = 14f
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                if (i > 0) {
                    row.addView(btn("↑") {
                        cfg.steps.removeAt(i)
                        cfg.steps.add(i - 1, st)
                        renderSteps()
                    })
                }
                row.addView(btn("تعديل") { editStep(cfg, st, false, { saveAll() }, { renderSteps() }) })
                row.addView(btn("حذف") {
                    if (cfg.steps.size <= 1) {
                        toast("لازم يبقى خطوة وحدة على الأقل")
                    } else {
                        cfg.steps.removeAll { it === st }
                        renderSteps()
                    }
                })
                stepsBox.addView(row)
            }
            stepsBox.addView(btn("+ إضافة خطوة") {
                val s = Step()
                if (cfg.steps.isNotEmpty()) s.parallel = false
                cfg.steps.add(s)
                editStep(cfg, s, true, { saveAll() }, { renderSteps() })
            })
        }
        renderSteps()

        fun applyKind() {
            val pad = rbPad.isChecked
            val bv = if (pad) View.GONE else View.VISIBLE
            padGroup.visibility = if (pad) View.VISIBLE else View.GONE
            for (x in listOf<View>(
                stepsLbl, stepsBox, togetherCb, holdCb, autoCb, intervalLbl, intervalEt, toggleCb, passCb, slideCb
            )) x.visibility = bv
        }
        applyKind()
        rgKind.setOnCheckedChangeListener { _, _ -> applyKind() }

        dlg = AlertDialog.Builder(this)
            .setTitle(if (isNew) "زر جديد" else "تعديل الزر")
            .setView(ScrollView(this).apply { addView(v) })
            .setPositiveButton("حفظ") { _, _ -> saveAll() }
            .setNegativeButton("إلغاء", null)
            .show()
        if (quick && intent?.hasExtra("edit_id") == true) {
            dlg?.setOnDismissListener { finish() }
        }
    }

    // ------------------------------------------------------------ تعديل خطوة

    private fun editStep(cfg: BtnCfg, step: Step, isNew: Boolean, saveAll: () -> Unit, onDone: () -> Unit) {
        val idx = cfg.steps.indexOfFirst { it === step }
        val v = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }

        v.addView(label("نوع الخطوة:", 14f, true))
        val rgType = RadioGroup(this)
        val rbKey = RadioButton(this).apply { text = "مفتاح عادي (يرسله النظام)"; id = View.generateViewId() }
        val rbDev = RadioButton(this).apply { text = "زر من جهاز (رفع الصوت، يد، كيبورد...)"; id = View.generateViewId() }
        val rbTap = RadioButton(this).apply { text = "ضغطة شاشة بإحداثيات"; id = View.generateViewId() }
        val rbApp = RadioButton(this).apply { text = "تشغيل تطبيق / فتح رابط (يوتيوب...)"; id = View.generateViewId() }
        val rbDrag = RadioButton(this).apply {
            text = "سحب / لف الأيم بسرعة معينة (لتحت، يسار...)"
            id = View.generateViewId()
        }
        val rbRec = RadioButton(this).apply { text = "تشغيل تسجيل لمسات إصبعك"; id = View.generateViewId() }
        rgType.addView(rbKey)
        rgType.addView(rbDev)
        rgType.addView(rbTap)
        rgType.addView(rbApp)
        rgType.addView(rbDrag)
        rgType.addView(rbRec)
        rgType.check(
            when (step.type) {
                Step.TYPE_TAP -> rbTap.id
                Step.TYPE_DEVKEY -> rbDev.id
                Step.TYPE_APP -> rbApp.id
                Step.TYPE_DRAG -> rbDrag.id
                Step.TYPE_REC -> rbRec.id
                else -> rbKey.id
            }
        )
        v.addView(rgType)

        // مفتاح عادي
        val keyGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val keyEt = EditText(this).apply {
            setText(step.key)
            hint = "حرف مثل K، أو VOLUME_UP، أو رقم الكود"
        }
        keyGroup.addView(label("المفتاح:", 14f))
        keyGroup.addView(presetSpinner(presets, keyEt))
        keyGroup.addView(btn("كل مفاتيح أندرويد (بحث)") {
            pickFrom("مفاتيح أندرويد", KeyNames.androidKeys(), keyEt, false)
        })
        keyGroup.addView(keyEt)
        v.addView(keyGroup)

        // زر من جهاز
        val devGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val deviceEt = EditText(this).apply {
            setText(step.device)
            hint = "اسم الجهاز، مثلاً gpio-keys أو Wireless Controller"
        }
        val dkeyEt = EditText(this).apply {
            setText(step.dkey)
            hint = "KEY_VOLUMEUP أو BTN_SOUTH أو CROSS أو رقم"
        }
        devGroup.addView(label("الجهاز:", 14f))
        devGroup.addView(deviceEt)
        devGroup.addView(btn("اختيار من الأجهزة المتصلة") { chooseDevice(deviceEt) })
        devGroup.addView(label("الزر (كود Linux):", 14f))
        devGroup.addView(presetSpinner(devPresets, dkeyEt))
        devGroup.addView(btn("كل الأزرار: كيبورد وأيدي (بحث)") {
            pickFrom("كل أزرار الكيبورد واليد", KeyNames.allLinux(), dkeyEt, true)
        })
        devGroup.addView(dkeyEt)
        v.addView(devGroup)

        // ضغطة شاشة
        val tapGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val xEt = numEt(step.x, "X")
        val yEt = numEt(step.y, "Y")
        tapGroup.addView(label("إحداثيات الضغطة (بكسل). الأفضل تختارها بالزر تحت:", 14f))
        tapGroup.addView(xEt)
        tapGroup.addView(yEt)
        v.addView(tapGroup)

        // سحب (بداية السحبة تستعمل خانات X/Y فوق، هنا النهاية)
        val dragGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val x2Et = numEt(step.x2, "X نهاية")
        val y2Et = numEt(step.y2, "Y نهاية")
        dragGroup.addView(
            label(
                "السحب: بداية السحبة هي X/Y فوق، ونهايتها هنا. السرعة = المسافة ÷ المدة (مدة الضغطة تحت). لو سوّيت الزر تكرار أو ثبات يكرر السحبة لين توقفه (مثلاً تنزيل الأيم لتحت باستمرار).",
                13f
            )
        )
        dragGroup.addView(x2Et)
        dragGroup.addView(y2Et)
        v.addView(dragGroup)

        // تسجيل لمسات
        val recGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val recInfo = label("", 13f)
        fun refreshRecInfo() {
            val n = step.rec.lineSequence().count { it.startsWith("F ") }
            recInfo.text = if (n > 0) "التسجيل الحالي: $n إطار (حوالي ${step.durationMs() / 1000.0} ثانية)" else "ما فيه تسجيل بعد"
        }
        refreshRecInfo()
        val secEt = numEt(5)
        recGroup.addView(label("يسجّل لمساتك الحقيقية على الشاشة ويعيد تشغيلها بنفس التوقيت (مثلاً حركة أيم معقدة).", 13f))
        recGroup.addView(recInfo)
        recGroup.addView(label("مدة التسجيل بالثواني:", 14f))
        recGroup.addView(secEt)
        v.addView(recGroup)

        // تشغيل تطبيق
        val appGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val pkgEt = EditText(this).apply {
            setText(step.pkg)
            hint = "اسم الحزمة، مثلاً com.google.android.youtube"
        }
        val urlEt = EditText(this).apply {
            setText(step.url)
            hint = "رابط اختياري (مثلاً رابط فيديو يوتيوب)"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        appGroup.addView(label("التطبيق:", 14f))
        appGroup.addView(btn("اختيار من تطبيقاتك") {
            val apps = AppIndex.list(this)
            AlertDialog.Builder(this)
                .setTitle("اختر التطبيق")
                .setItems(apps.map { it.label + "\n" + it.pkg }.toTypedArray()) { _, i ->
                    pkgEt.setText(apps[i].pkg)
                }
                .show()
        })
        appGroup.addView(pkgEt)
        appGroup.addView(label("رابط (اختياري):", 14f))
        appGroup.addView(urlEt)
        v.addView(appGroup)

        // التوقيت
        v.addView(label("التوقيت:", 14f, true))
        val parallelCb = CheckBox(this).apply {
            text = "تبدأ مع الخطوة السابقة بنفس اللحظة"
            isChecked = step.parallel
            visibility = if (idx > 0) View.VISIBLE else View.GONE
        }
        v.addView(parallelCb)
        v.addView(label("انتظار قبل الخطوة بالمللي ثانية (بعد ما تخلص السابقة، أو بعد بدايتها لو فعّلت مع السابقة):", 13f))
        val delayEt = numEt(step.delayMs)
        v.addView(delayEt)
        v.addView(label("مدة الضغطة بالمللي ثانية:", 14f))
        val holdEt = numEt(step.holdMs)
        v.addView(holdEt)

        fun applyType() {
            keyGroup.visibility = if (rbKey.isChecked) View.VISIBLE else View.GONE
            devGroup.visibility = if (rbDev.isChecked) View.VISIBLE else View.GONE
            tapGroup.visibility = if (rbTap.isChecked || rbDrag.isChecked) View.VISIBLE else View.GONE
            dragGroup.visibility = if (rbDrag.isChecked) View.VISIBLE else View.GONE
            recGroup.visibility = if (rbRec.isChecked) View.VISIBLE else View.GONE
            appGroup.visibility = if (rbApp.isChecked) View.VISIBLE else View.GONE
        }
        applyType()
        rgType.setOnCheckedChangeListener { _, _ -> applyType() }

        fun collect() {
            step.type = when {
                rbTap.isChecked -> Step.TYPE_TAP
                rbDev.isChecked -> Step.TYPE_DEVKEY
                rbApp.isChecked -> Step.TYPE_APP
                rbDrag.isChecked -> Step.TYPE_DRAG
                rbRec.isChecked -> Step.TYPE_REC
                else -> Step.TYPE_KEY
            }
            step.key = keyEt.text.toString().trim().ifBlank { "K" }
            step.device = deviceEt.text.toString().trim()
            step.dkey = dkeyEt.text.toString().trim().ifBlank { "KEY_VOLUMEUP" }
            step.pkg = pkgEt.text.toString().trim()
            step.url = urlEt.text.toString().trim()
            step.x2 = x2Et.intOr(0)
            step.y2 = y2Et.intOr(0)
            val nx = xEt.intOr(0)
            val ny = yEt.intOr(0)
            if (nx != step.x || ny != step.y) {
                step.rawX = -1
                step.rawY = -1
            }
            step.x = nx
            step.y = ny
            step.parallel = idx > 0 && parallelCb.isChecked
            step.delayMs = delayEt.intOr(0).coerceIn(0, 600000)
            step.holdMs = holdEt.intOr(40).coerceIn(5, 5000)
        }

        dragGroup.addView(btn("اختيار نقطة النهاية من الشاشة") {
            if (!Settings.canDrawOverlays(this)) {
                toast("أعطِ صلاحية العرض فوق التطبيقات أول")
            } else {
                collect()
                saveAll()
                startForegroundService(
                    Intent(this, FloatingService::class.java)
                        .setAction(FloatingService.ACTION_PICK)
                        .putExtra("id", cfg.id)
                        .putExtra("step", idx)
                        .putExtra("which", 1)
                )
                stepDlg?.dismiss()
                dlg?.dismiss()
                if (quick) finish() else moveTaskToBack(true)
            }
        })
        recGroup.addView(btn("ابدأ التسجيل (بعد 3 ثواني)") {
            if (!Settings.canDrawOverlays(this)) {
                toast("أعطِ صلاحية العرض فوق التطبيقات أول")
            } else {
                collect()
                saveAll()
                startForegroundService(
                    Intent(this, FloatingService::class.java)
                        .setAction(FloatingService.ACTION_REC)
                        .putExtra("id", cfg.id)
                        .putExtra("step", idx)
                        .putExtra("secs", secEt.intOr(5).coerceIn(1, 60))
                )
                stepDlg?.dismiss()
                dlg?.dismiss()
                if (quick) finish() else moveTaskToBack(true)
            }
        })
        recGroup.addView(btn("مسح التسجيل") {
            step.rec = ""
            refreshRecInfo()
        })
        tapGroup.addView(btn("اختيار الموقع من الشاشة") {
            if (!Settings.canDrawOverlays(this)) {
                toast("أعطِ صلاحية العرض فوق التطبيقات أول")
            } else {
                collect()
                saveAll()
                startForegroundService(
                    Intent(this, FloatingService::class.java)
                        .setAction(FloatingService.ACTION_PICK)
                        .putExtra("id", cfg.id)
                        .putExtra("step", idx)
                )
                stepDlg?.dismiss()
                dlg?.dismiss()
                if (quick) finish() else moveTaskToBack(true)
            }
        })

        stepDlg = AlertDialog.Builder(this)
            .setTitle(if (isNew) "خطوة جديدة" else "تعديل الخطوة")
            .setView(ScrollView(this).apply { addView(v) })
            .setPositiveButton("حفظ") { _, _ ->
                collect()
                if (step.type == Step.TYPE_KEY && Store.parseKeyCode(step.key) == 0) {
                    toast("تنبيه: المفتاح \"${step.key}\" غير معروف")
                }
                if (step.type == Step.TYPE_APP && step.pkg.isBlank() && step.url.isBlank()) {
                    toast("تنبيه: اختر تطبيق أو اكتب رابط")
                }
                if (step.type == Step.TYPE_DEVKEY &&
                    (step.device.isBlank() || Store.linuxCode(step.dkey) <= 0)
                ) {
                    toast("تنبيه: اختر الجهاز وتأكد من زر الجهاز")
                }
                onDone()
            }
            .setNegativeButton("إلغاء") { _, _ ->
                if (isNew) {
                    cfg.steps.removeAll { it === step }
                    onDone()
                }
            }
            .setOnCancelListener {
                if (isNew) {
                    cfg.steps.removeAll { it === step }
                    onDone()
                }
            }
            .show()
    }

    // ------------------------------------------------------------ الريماب

    private fun newRid() = "r" + System.currentTimeMillis() + "_" + (ruleSeq++)

    private fun renderRules() {
        if (!::rlist.isInitialized) return
        remapCb.setOnCheckedChangeListener(null)
        remapCb.isChecked = Store.remapOn(this)
        remapCb.setOnCheckedChangeListener(remapListener)
        rlist.removeAllViews()
        Store.remapRules(this).forEach { r ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            row.addView(TextView(this).apply {
                text = "◆ " + r.summary()
                textSize = 14f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(btn("تعديل") { editRule(r, false) })
            row.addView(btn("حذف") {
                Store.saveRemap(this, Store.remapRules(this).filter { it.id != r.id })
                notifyService(FloatingService.ACTION_RELOAD)
                renderRules()
            })
            rlist.addView(row)
        }
    }

    private fun codeOf(et: EditText): Int {
        val t = et.text.toString().trim()
        return t.toIntOrNull() ?: Store.linuxCode(t)
    }

    /** يتعلّم زر/محور من الجهاز: اضغط الزر على الجهاز خلال 8 ثواني */
    private fun learnCode(srcName: String, target: EditText) {
        if (srcName.isBlank()) {
            toast("اختر جهاز المصدر أول")
            return
        }
        val mode = Store.mode(this)
        toast("اضغط الزر (أو حرّك العصا) على الجهاز الحين… عندك 8 ثواني")
        Thread {
            val r = KeySender.nativeLearn(this, mode, srcName)
            runOnUiThread {
                if (r == null) {
                    toast("ما انتعلّم: " + KeySender.lastErr)
                } else {
                    target.setText(r.split(" ").getOrNull(1) ?: "")
                    toast("تم: $r")
                }
                notifyService(FloatingService.ACTION_RELOAD)
            }
        }.start()
    }

    private fun editRule(rule: RRule, isNew: Boolean) {
        val v = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        val kinds = listOf(
            RRule.TYPE_K2K to "زر ← زر (إلى جهاز افتراضي مثل Xbox أو كيبورد)",
            RRule.TYPE_K2T to "زر ← ضغطة لمس بالشاشة",
            RRule.TYPE_A2A to "محور ← محور (عصا أو زناد)",
            RRule.TYPE_KS to "أزرار WASD ← جويستك لمس",
            RRule.TYPE_AS to "عصا يسار ← جويستك لمس",
            RRule.TYPE_RC to "ماوس ← كاميرا (مع تباطؤ الأيم)",
            RRule.TYPE_AC to "عصا يمين ← كاميرا"
        )
        val typeSp = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity, android.R.layout.simple_spinner_dropdown_item, kinds.map { it.second }
            )
            setSelection(kinds.indexOfFirst { it.first == rule.type }.coerceAtLeast(0))
        }
        v.addView(label("نوع القاعدة:", 14f, true))
        v.addView(typeSp)

        val srcEt = EditText(this).apply {
            setText(rule.src)
            hint = "اسم جهاز المصدر (يد أو كيبورد أو ماوس)"
        }
        v.addView(label("جهاز المصدر:", 14f, true))
        v.addView(srcEt)
        v.addView(btn("اختيار من الأجهزة المتصلة") { chooseDevice(srcEt) })

        // أكواد المصدر
        val lbls = Array(4) { label("", 13f) }
        val ets = Array(4) {
            EditText(this).apply { setText(listOf(rule.a, rule.b, rule.c, rule.d)[it].toString()) }
        }
        val groups = Array(4) { LinearLayout(this).apply { orientation = LinearLayout.VERTICAL } }
        for (i in 0 until 4) {
            groups[i].addView(lbls[i])
            groups[i].addView(ets[i])
            groups[i].addView(btn("تعلّم: اضغط الزر على الجهاز") { learnCode(srcEt.text.toString().trim(), ets[i]) })
            v.addView(groups[i])
        }

        // الوجهة
        val dstGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val dstEt = EditText(this).apply {
            setText(rule.dst)
            hint = "جهاز الوجهة (مثل Microsoft X-Box 360 pad)"
        }
        val dcodeEt = EditText(this).apply { setText(rule.dcode.toString()) }
        dstGroup.addView(label("جهاز الوجهة (لازم تنشئه من الأجهزة الافتراضية أول):", 14f, true))
        dstGroup.addView(dstEt)
        dstGroup.addView(btn("اختيار جهاز الوجهة") { chooseDevice(dstEt) })
        val dcodeLbl = label("كود زر الوجهة:", 13f)
        dstGroup.addView(dcodeLbl)
        dstGroup.addView(dcodeEt)
        dstGroup.addView(btn("كل الأزرار (بحث)") {
            pickFrom("كل الأزرار", KeyNames.allLinux(), dcodeEt, true)
        })
        v.addView(dstGroup)

        val invCb = CheckBox(this).apply { text = "عكس الاتجاه"; isChecked = rule.inv }
        v.addView(invCb)

        // نقطة لمس / مركز / كاميرا
        val ptGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val ptLbl = label("", 14f, true)
        val xEt = numEt(rule.x, "X")
        val yEt = numEt(rule.y, "Y")
        ptGroup.addView(ptLbl)
        ptGroup.addView(xEt)
        ptGroup.addView(yEt)
        v.addView(ptGroup)

        val stickGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val radiusEt = numEt(rule.radius)
        stickGroup.addView(label("نصف قطر الجويستك بالبكسل:", 13f))
        stickGroup.addView(radiusEt)
        v.addView(stickGroup)

        val camGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val zoneEt = numEt(rule.zone)
        camGroup.addView(label("حجم منطقة الكاميرا بالبكسل (لو وصل حدها يعيد الإصبع للنقطة):", 13f))
        camGroup.addView(zoneEt)
        val sensLbl = label("حساسية الكاميرا: ${rule.sens}%", 13f)
        val sensBar = SeekBar(this).apply { max = 290; progress = rule.sens - 10 }
        camGroup.addView(sensLbl)
        camGroup.addView(sensBar)
        val dampLbl = label("تخفيف التسارع: ${rule.damp}% (يمنع السرعات العالية تتضاعف في اللعبة)", 13f)
        val dampBar = SeekBar(this).apply { max = 100; progress = rule.damp }
        camGroup.addView(dampLbl)
        camGroup.addView(dampBar)
        camGroup.addView(label("🎯 تباطؤ الأيم حول منتصف الشاشة: نصف قطر المنطقة بالبكسل (0 = بدون):", 13f))
        val slowREt = numEt(rule.slowR)
        camGroup.addView(slowREt)
        val slowFLbl = label("سرعة الأيم داخل المنطقة: ${rule.slowF}% (أقل = أبطأ)", 13f)
        val slowFBar = SeekBar(this).apply { max = 90; progress = rule.slowF - 10 }
        camGroup.addView(slowFLbl)
        camGroup.addView(slowFBar)
        v.addView(camGroup)
        sensBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, u: Boolean) { sensLbl.text = "حساسية الكاميرا: ${p + 10}%" }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        dampBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, u: Boolean) {
                dampLbl.text = "تخفيف التسارع: $p% (يمنع السرعات العالية تتضاعف في اللعبة)"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        slowFBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, u: Boolean) {
                slowFLbl.text = "سرعة الأيم داخل المنطقة: ${p + 10}% (أقل = أبطأ)"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        fun applyType() {
            val t = kinds[typeSp.selectedItemPosition].first
            fun show(g: View, on: Boolean) { g.visibility = if (on) View.VISIBLE else View.GONE }
            when (t) {
                RRule.TYPE_K2K, RRule.TYPE_K2T -> { lbls[0].text = "زر المصدر (كود أو اسم):" }
                RRule.TYPE_A2A -> { lbls[0].text = "محور المصدر (رقم ABS):" }
                RRule.TYPE_KS -> {
                    lbls[0].text = "زر فوق (W):"; lbls[1].text = "زر يسار (A):"
                    lbls[2].text = "زر تحت (S):"; lbls[3].text = "زر يمين (D):"
                    if (ets[0].text.toString() == "0" && ets[1].text.toString() == "0") {
                        ets[0].setText("17"); ets[1].setText("30"); ets[2].setText("31"); ets[3].setText("32")
                    }
                }
                RRule.TYPE_AS, RRule.TYPE_AC -> { lbls[0].text = "المحور الأفقي (ABS):"; lbls[1].text = "المحور الرأسي (ABS):" }
                else -> { lbls[0].text = "حركة الماوس الأفقية (REL، عادةً 0):"; lbls[1].text = "حركة الماوس الرأسية (REL، عادةً 1):" }
            }
            show(groups[0], true)
            show(groups[1], t == RRule.TYPE_KS || t == RRule.TYPE_AS || t == RRule.TYPE_RC || t == RRule.TYPE_AC)
            show(groups[2], t == RRule.TYPE_KS)
            show(groups[3], t == RRule.TYPE_KS)
            show(dstGroup, t == RRule.TYPE_K2K || t == RRule.TYPE_A2A)
            dcodeLbl.text = if (t == RRule.TYPE_A2A) "محور الوجهة (رقم ABS):" else "كود زر الوجهة:"
            show(invCb, t == RRule.TYPE_A2A || t == RRule.TYPE_AS)
            val pt = t == RRule.TYPE_K2T || t == RRule.TYPE_KS || t == RRule.TYPE_AS || t == RRule.TYPE_RC || t == RRule.TYPE_AC
            show(ptGroup, pt)
            ptLbl.text = when (t) {
                RRule.TYPE_K2T -> "مكان اللمسة بالشاشة (مثلاً زر النار):"
                RRule.TYPE_KS, RRule.TYPE_AS -> "مركز الجويستك بالشاشة:"
                else -> "نقطة الكاميرا (مكان السحب بالشاشة):"
            }
            show(stickGroup, t == RRule.TYPE_KS || t == RRule.TYPE_AS)
            show(camGroup, t == RRule.TYPE_RC || t == RRule.TYPE_AC)
        }
        applyType()
        typeSp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, view: View?, pos: Int, id: Long) { applyType() }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        fun collect() {
            rule.type = kinds[typeSp.selectedItemPosition].first
            rule.src = srcEt.text.toString().trim()
            rule.a = codeOf(ets[0]); rule.b = codeOf(ets[1]); rule.c = codeOf(ets[2]); rule.d = codeOf(ets[3])
            rule.dst = dstEt.text.toString().trim()
            rule.dcode = codeOf(dcodeEt)
            rule.inv = invCb.isChecked
            val nx = xEt.intOr(0)
            val ny = yEt.intOr(0)
            if (nx != rule.x || ny != rule.y) {
                rule.rawX = -1
                rule.rawY = -1
            }
            rule.x = nx
            rule.y = ny
            rule.radius = radiusEt.intOr(150).coerceIn(20, 800)
            rule.zone = zoneEt.intOr(400).coerceIn(100, 2000)
            rule.sens = sensBar.progress + 10
            rule.damp = dampBar.progress
            rule.slowR = slowREt.intOr(0).coerceIn(0, 3000)
            rule.slowF = slowFBar.progress + 10
            val l = Store.remapRules(this)
            val i = l.indexOfFirst { it.id == rule.id }
            if (i >= 0) l[i] = rule else l.add(rule)
            Store.saveRemap(this, l)
            notifyService(FloatingService.ACTION_RELOAD)
            renderRules()
        }

        ptGroup.addView(btn("اختيار المكان من الشاشة") {
            if (!Settings.canDrawOverlays(this)) {
                toast("أعطِ صلاحية العرض فوق التطبيقات أول")
            } else {
                collect()
                startForegroundService(
                    Intent(this, FloatingService::class.java)
                        .setAction(FloatingService.ACTION_PICK)
                        .putExtra("id", rule.id)
                        .putExtra("step", -2)
                        .putExtra("which", 0)
                )
                ruleDlg?.dismiss()
                if (quick) finish() else moveTaskToBack(true)
            }
        })

        ruleDlg = AlertDialog.Builder(this)
            .setTitle(if (isNew) "قاعدة ريماب جديدة" else "تعديل القاعدة")
            .setView(ScrollView(this).apply { addView(v) })
            .setPositiveButton("حفظ") { _, _ ->
                collect()
                if (rule.src.isBlank()) toast("تنبيه: اختر جهاز المصدر")
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    /** يسأل عن أسماء أجهزة (مثل الكيبورد والماوس) قبل إنشاء قالب */
    private fun askDevices(titles: List<String>, onDone: (List<String>) -> Unit) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        val ets = titles.map { t ->
            val et = EditText(this).apply { hint = t }
            box.addView(label(t, 14f, true))
            box.addView(et)
            box.addView(btn("اختيار من الأجهزة المتصلة") { chooseDevice(et) })
            et
        }
        AlertDialog.Builder(this)
            .setTitle("اختر الأجهزة")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("إنشاء") { _, _ -> onDone(ets.map { it.text.toString().trim() }) }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun addRules(rs: List<RRule>) {
        val l = Store.remapRules(this)
        l.addAll(rs)
        Store.saveRemap(this, l)
        notifyService(FloatingService.ACTION_RELOAD)
        renderRules()
        toast("تمت إضافة ${rs.size} قاعدة. عدّل الأماكن لو احتجت، وبعدها فعّل الريماب")
    }

    private fun templatePs4ToXbox() {
        toast("أنشئ يد Xbox 360 افتراضية أول من قسم الأجهزة الافتراضية")
        askDevices(listOf("يد PS4 الحقيقية (جهاز المصدر)")) { d ->
            val src = d[0]
            val xb = "Microsoft X-Box 360 pad"
            val rs = ArrayList<RRule>()
            for (code in listOf(304, 305, 307, 308, 310, 311, 312, 313, 314, 315, 316, 317, 318)) {
                rs.add(RRule(newRid(), RRule.TYPE_K2K, src, a = code, dst = xb, dcode = code))
            }
            // عصا يسار، عصا يمين (Z/RZ في PS4 إلى RX/RY في Xbox)، الأزرار التناظرية (RX/RY في PS4 إلى Z/RZ)، الأسهم
            for ((s, t) in listOf(0 to 0, 1 to 1, 2 to 3, 5 to 4, 3 to 2, 4 to 5, 16 to 16, 17 to 17)) {
                rs.add(RRule(newRid(), RRule.TYPE_A2A, src, a = s, dst = xb, dcode = t))
            }
            addRules(rs)
        }
    }

    private fun screenWH(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        return maxOf(dm.widthPixels, dm.heightPixels) to minOf(dm.widthPixels, dm.heightPixels)
    }

    private fun templateFreeFireKm() {
        askDevices(listOf("الكيبورد (جهاز المصدر)", "الماوس (جهاز المصدر)")) { d ->
            val (w, h) = screenWH()
            val kb = d[0]
            val ms = d[1]
            val rs = ArrayList<RRule>()
            rs.add(RRule(newRid(), RRule.TYPE_KS, kb, a = 17, b = 30, c = 31, d = 32,
                x = (w * 0.16).toInt(), y = (h * 0.70).toInt(), radius = 140))
            rs.add(RRule(newRid(), RRule.TYPE_RC, ms, a = 0, b = 1,
                x = (w * 0.70).toInt(), y = (h * 0.45).toInt(), zone = 500, sens = 60, damp = 40,
                slowR = (minOf(w, h) * 0.25).toInt(), slowF = 35))
            // ماوس: يسار = نار
            rs.add(RRule(newRid(), RRule.TYPE_K2T, ms, a = 272, x = (w * 0.90).toInt(), y = (h * 0.62).toInt()))
            // كيبورد: مسافة = قفز، C = انبطاح/جلوس، R = تعبئة
            rs.add(RRule(newRid(), RRule.TYPE_K2T, kb, a = 57, x = (w * 0.93).toInt(), y = (h * 0.82).toInt()))
            rs.add(RRule(newRid(), RRule.TYPE_K2T, kb, a = 46, x = (w * 0.86).toInt(), y = (h * 0.88).toInt()))
            rs.add(RRule(newRid(), RRule.TYPE_K2T, kb, a = 19, x = (w * 0.80).toInt(), y = (h * 0.70).toInt()))
            addRules(rs)
        }
    }

    private fun templateFreeFirePad() {
        askDevices(listOf("اليد (جهاز المصدر)")) { d ->
            val (w, h) = screenWH()
            val pad = d[0]
            val rs = ArrayList<RRule>()
            rs.add(RRule(newRid(), RRule.TYPE_AS, pad, a = 0, b = 1,
                x = (w * 0.16).toInt(), y = (h * 0.70).toInt(), radius = 140))
            // العصا اليمين: عدّل رقم المحورين بالتعلّم (PS4 غالباً 2 و 5، Xbox غالباً 3 و 4)
            rs.add(RRule(newRid(), RRule.TYPE_AC, pad, a = 2, b = 5,
                x = (w * 0.70).toInt(), y = (h * 0.45).toInt(), zone = 500, sens = 60, damp = 40,
                slowR = (minOf(w, h) * 0.25).toInt(), slowF = 35))
            rs.add(RRule(newRid(), RRule.TYPE_K2T, pad, a = 313, x = (w * 0.90).toInt(), y = (h * 0.62).toInt()))
            rs.add(RRule(newRid(), RRule.TYPE_K2T, pad, a = 304, x = (w * 0.93).toInt(), y = (h * 0.82).toInt()))
            rs.add(RRule(newRid(), RRule.TYPE_K2T, pad, a = 305, x = (w * 0.86).toInt(), y = (h * 0.88).toInt()))
            rs.add(RRule(newRid(), RRule.TYPE_K2T, pad, a = 308, x = (w * 0.80).toInt(), y = (h * 0.70).toInt()))
            addRules(rs)
        }
    }

    /** نافذة بحث بكل الأزرار. linux=true يحط اسم KEY_/BTN_ أو الكود، وإلا اسم مفتاح أندرويد */
    private fun pickFrom(title: String, items: List<Pair<String, Int>>, target: EditText?, linux: Boolean) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        val search = EditText(this).apply { hint = "ابحث بالاسم أو الرقم…" }
        val lv = ListView(this)
        fun filtered(q: String) =
            items.filter { q.isBlank() || it.first.contains(q, true) || it.second.toString() == q.trim() }
        var cur = filtered("")
        val adapter = ArrayAdapter(
            this, android.R.layout.simple_list_item_1,
            cur.map { it.first + "   =   " + it.second }.toMutableList()
        )
        lv.adapter = adapter
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                cur = filtered(s?.toString() ?: "")
                adapter.clear()
                adapter.addAll(cur.map { it.first + "   =   " + it.second })
                adapter.notifyDataSetChanged()
            }
        })
        box.addView(search)
        box.addView(lv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(380)))
        val d = AlertDialog.Builder(this).setTitle(title).setView(box)
            .setNegativeButton("إغلاق", null).create()
        lv.setOnItemClickListener { _, _, pos, _ ->
            val it = cur.getOrNull(pos)
            if (it != null && target != null) {
                val n = it.first
                target.setText(
                    if (!linux) n
                    else if (n.startsWith("KEY_") || n.startsWith("BTN_")) n
                    else it.second.toString()
                )
                d.dismiss()
            }
        }
        d.show()
    }

    private fun showKeyGuide() {
        AlertDialog.Builder(this)
            .setTitle("دليل أزرار الكيبورد الافتراضي")
            .setMessage(
                "كيف تخصص زر يضغط أي زر من الكيبورد الافتراضي:\n\n" +
                    "1) من الشاشة الرئيسية اختر \"كيبورد\" من الأجهزة الافتراضية واضغط إنشاء.\n" +
                    "2) أضف زر عائم، وفي خطواته أضف خطوة نوعها \"زر من جهاز\".\n" +
                    "3) في خانة الجهاز اختر \"Virtual Keyboard\" (زر اختيار من الأجهزة المتصلة).\n" +
                    "4) في خانة الزر اضغط \"كل الأزرار\" وابحث عن الزر (مثلاً KEY_Q أو KEY_SPACE أو KEY_F5) واخترّه، أو اكتب الاسم أو رقمه مباشرة.\n" +
                    "5) احفظ، وشغّل الأزرار. كل زر من 1 إلى 248 مدعوم.\n\n" +
                    "لليد: أنشئ يد Xbox أو PS4، واختر جهازها، وأزرارها مثل BTN_SOUTH (×) و BTN_EAST (○) و BTN_NORTH (△) و BTN_WEST (□) و BTN_TL (L1) و BTN_TR (R1)."
            )
            .setPositiveButton("عرض كل الأزرار") { _, _ ->
                pickFrom("كل الأزرار", KeyNames.allLinux(), null, true)
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun chooseDevice(target: EditText) {
        val mode = Store.mode(this)
        toast("جاري جلب الأجهزة…")
        Thread {
            if (mode == KeySender.MODE_SHIZUKU) {
                KeySender.bindShizuku(this)
                KeySender.waitReady(4000)
            }
            val names = KeySender.listDevices(mode)
            runOnUiThread {
                if (names.isEmpty()) {
                    toast("ما لقيت أجهزة. " + KeySender.lastErr)
                } else {
                    AlertDialog.Builder(this)
                        .setTitle("اختر الجهاز")
                        .setItems(names.toTypedArray()) { _, i -> target.setText(names[i]) }
                        .show()
                }
            }
        }.start()
    }

    // ------------------------------------------------------------ الأجهزة الافتراضية

    private fun renderVdevs() {
        vlist.removeAllViews()
        Store.vdevs(this).forEach { key ->
            val spec = VirtualPresets.get(key) ?: return@forEach
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            row.addView(TextView(this).apply {
                text = "🎮 ${spec.label}  (${spec.name})"
                textSize = 15f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(btn("حذف") { removeVirtual(key) })
            vlist.addView(row)
        }
    }

    private fun createVirtual(presetKey: String) {
        val mode = Store.mode(this)
        toast("جاري إنشاء الجهاز…")
        Thread {
            try {
                if (mode == KeySender.MODE_SHIZUKU) {
                    KeySender.bindShizuku(this)
                    if (!KeySender.waitReady(4000)) error("Shizuku غير جاهز")
                }
                val name = KeySender.createVirtual(mode, presetKey)
                val l = Store.vdevs(this)
                if (!l.contains(presetKey)) {
                    l.add(presetKey)
                    Store.setVdevs(this, l)
                }
                runOnUiThread {
                    toast("تم إنشاء: $name\nتقدر تختاره في خطوة من نوع (زر من جهاز)")
                    renderVdevs()
                }
            } catch (t: Throwable) {
                val m = t.cause?.message ?: t.message ?: "خطأ"
                runOnUiThread { toast("فشل: $m") }
            }
        }.start()
    }

    private fun removeVirtual(presetKey: String) {
        val mode = Store.mode(this)
        val spec = VirtualPresets.get(presetKey) ?: return
        Thread {
            try {
                KeySender.destroyVirtual(mode, spec.name)
            } catch (_: Throwable) {
            }
            val l = Store.vdevs(this)
            l.remove(presetKey)
            Store.setVdevs(this, l)
            runOnUiThread { renderVdevs() }
        }.start()
    }

    private fun notifyService(action: String) {
        if (FloatingService.running) {
            startService(Intent(this, FloatingService::class.java).setAction(action))
        }
    }

    // ------------------------------------------------------------ حالة وصلاحيات

    private fun shizukuState(): String = try {
        when {
            !Shizuku.pingBinder() -> "❌ Shizuku غير شغّال (افتح تطبيق Shizuku وشغّله)"
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> "✅ Shizuku جاهز"
            else -> "⚠️ Shizuku شغّال لكن يحتاج صلاحية (اضغط الزر 2)"
        }
    } catch (t: Throwable) {
        "❌ تعذر قراءة حالة Shizuku"
    }

    private fun refresh() {
        val overlay = if (Settings.canDrawOverlays(this)) "✅" else "❌"
        val nat = if (KeySender.nativeAvailable(this)) "✅ موجود" else "❌ غير موجود (التكرار بالطريقة العادية)"
        status.text = "صلاحية العرض فوق التطبيقات: $overlay\n${shizukuState()}\nمحرك C++: $nat\nآخر طريقة إرسال: ${KeySender.lastPath}\nآخر خطأ: ${KeySender.lastErr.ifBlank { "—" }}"
    }

    private fun requestShizuku() {
        try {
            if (!Shizuku.pingBinder()) {
                toast("شغّل Shizuku أول")
            } else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                toast("الصلاحية موجودة")
            } else if (Shizuku.shouldShowRequestPermissionRationale()) {
                toast("أنت رفضت الصلاحية. فعّلها من إعدادات تطبيق Shizuku")
            } else {
                Shizuku.requestPermission(100)
            }
        } catch (t: Throwable) {
            toast("خطأ: ${t.message}")
        }
    }

    private fun diagnose() {
        val mode = Store.mode(this)
        toast("جاري الفحص…")
        Thread {
            if (mode == KeySender.MODE_SHIZUKU) {
                KeySender.bindShizuku(this)
                KeySender.waitReady(4000)
            }
            val res = KeySender.diagnose(mode)
            runOnUiThread {
                AlertDialog.Builder(this)
                    .setTitle("نتيجة الفحص")
                    .setMessage(res)
                    .setPositiveButton("تمام", null)
                    .show()
            }
        }.start()
    }

    private fun testRoot() {
        Thread {
            val ok = try {
                ProcessBuilder("su", "-c", "id").start().waitFor() == 0
            } catch (t: Throwable) {
                false
            }
            runOnUiThread { toast(if (ok) "✅ الروت شغّال" else "❌ الروت غير متوفر") }
        }.start()
    }

    private fun startFloating() {
        if (!Settings.canDrawOverlays(this)) {
            toast("أعطِ صلاحية العرض فوق التطبيقات أول")
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        if (FloatingService.running) {
            notifyService(FloatingService.ACTION_RELOAD)
        } else {
            startForegroundService(Intent(this, FloatingService::class.java))
        }
        toast("تم تشغيل الأزرار")
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
