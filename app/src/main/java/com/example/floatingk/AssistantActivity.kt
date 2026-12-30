package com.example.floatingk

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** مساعد صوتي/نصي: تكلمه أو تكتب له يفتح تطبيقات، يبحث في يوتيوب، ويتحكم بالأزرار العائمة. */
class AssistantActivity : Activity() {

    private lateinit var input: EditText
    private lateinit var log: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var endpointEt: EditText
    private lateinit var modelEt: EditText
    private lateinit var keyEt: EditText
    private val prefs by lazy { getSharedPreferences("assistant", MODE_PRIVATE) }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(t: String, size: Float, bold: Boolean = false) = TextView(this).apply {
        text = t
        textSize = size
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, dp(8), 0, dp(4))
    }

    private fun btn(t: String, onClick: () -> Unit) = Button(this).apply {
        text = t
        setOnClickListener { onClick() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(16))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        root.addView(label("المساعد", 24f, true))
        root.addView(label("قل أو اكتب: افتح يوتيوب · ابحث في يوتيوب عن كذا · شغّل الأزرار · سوي زر يفتح واتساب · ملف ببجي", 14f))

        input = EditText(this).apply {
            hint = "اكتب الأمر هنا"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        root.addView(input)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(btn("🎤 تكلّم") { listen() })
        row.addView(btn("نفّذ") {
            val t = input.text.toString().trim()
            if (t.isNotEmpty()) run(t)
        })
        root.addView(row)

        logScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220))
        }
        log = TextView(this).apply { textSize = 15f }
        logScroll.addView(log)
        root.addView(logScroll)

        // ----- الذكاء الاصطناعي
        root.addView(label("طريقة الفهم:", 16f, true))
        val rg = RadioGroup(this)
        val rbRules = RadioButton(this).apply { text = "قواعد (فوري، بدون إنترنت، بدون بطارية)"; id = View.generateViewId() }
        val rbLlm = RadioButton(this).apply { text = "ذكاء اصطناعي عبر خادم (محلي أو سحابي)"; id = View.generateViewId() }
        rg.addView(rbRules)
        rg.addView(rbLlm)
        rg.check(if (prefs.getString("mode", "rules") == "llm") rbLlm.id else rbRules.id)
        rg.setOnCheckedChangeListener { _, id ->
            prefs.edit().putString("mode", if (id == rbLlm.id) "llm" else "rules").apply()
        }
        root.addView(rg)

        root.addView(label("عنوان الخادم (OpenAI-compatible):", 14f))
        endpointEt = EditText(this).apply {
            setText(prefs.getString("endpoint", "http://127.0.0.1:8080"))
            inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        root.addView(endpointEt)
        root.addView(label("اسم النموذج (اختياري للخادم المحلي):", 14f))
        modelEt = EditText(this).apply { setText(prefs.getString("model", "local")) }
        root.addView(modelEt)
        root.addView(label("مفتاح API (فاضي للخادم المحلي):", 14f))
        keyEt = EditText(this).apply {
            setText(prefs.getString("key", ""))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        root.addView(keyEt)
        root.addView(btn("حفظ + اختبار الاتصال") { saveAndTest() })
        root.addView(
            label(
                "لتشغيل نموذج خفيف على جوالك: ثبّت llama.cpp في Termux وشغّل llama-server على المنفذ 8080 بنموذج صغير (مثل Qwen2.5 1.5B Instruct بصيغة GGUF). البطارية والذاكرة تروح أكثر مع النماذج، فاستخدم القواعد لو كفتك.",
                12f
            )
        )

        setContentView(ScrollView(this).apply { addView(root) })
        addLog("جاهز. اضغط 🎤 أو اكتب أمر.")
    }

    private fun savePrefs() {
        prefs.edit()
            .putString("endpoint", endpointEt.text.toString().trim())
            .putString("model", modelEt.text.toString().trim())
            .putString("key", keyEt.text.toString().trim())
            .apply()
    }

    private fun saveAndTest() {
        savePrefs()
        addLog("⏳ أختبر الاتصال…")
        val ep = endpointEt.text.toString()
        val md = modelEt.text.toString()
        val ky = keyEt.text.toString()
        Thread {
            val res = try {
                val c = LlmBrain.ask(ep, md, ky, "افتح يوتيوب")
                "✅ اشتغل. فهم: ${c.action} ${c.app}"
            } catch (t: Throwable) {
                "❌ فشل: " + (t.message ?: t.javaClass.simpleName)
            }
            runOnUiThread { addLog(res) }
        }.start()
    }

    private fun addLog(s: String) {
        log.append(s + "\n")
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    // ------------------------------------------------------------ صوت

    @Suppress("DEPRECATION")
    private fun listen() {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-SA")
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "تكلّم…")
        try {
            startActivityForResult(i, 77)
        } catch (e: ActivityNotFoundException) {
            toast("ما فيه خدمة تعرّف على الصوت بجوالك. اكتب الأمر بدالها.")
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 77 && resultCode == RESULT_OK) {
            val t = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!t.isNullOrBlank()) {
                input.setText(t)
                run(t)
            }
        }
    }

    // ------------------------------------------------------------ فهم وتنفيذ

    private fun run(text: String) {
        addLog("🗣 $text")
        val useLlm = prefs.getString("mode", "rules") == "llm" &&
            endpointEt.text.toString().isNotBlank()
        if (!useLlm) {
            exec(RuleBrain.parse(text))
            return
        }
        savePrefs()
        val ep = endpointEt.text.toString()
        val md = modelEt.text.toString()
        val ky = keyEt.text.toString()
        Thread {
            var note: String? = null
            val cmd = try {
                LlmBrain.ask(ep, md, ky, text)
            } catch (t: Throwable) {
                note = "⚠️ فشل الذكاء الاصطناعي (${t.message ?: t.javaClass.simpleName}). استخدمت القواعد."
                RuleBrain.parse(text)
            }
            runOnUiThread {
                note?.let { addLog(it) }
                exec(cmd)
            }
        }.start()
    }

    private fun exec(c: Cmd) {
        val msg = try {
            doAction(c)
        } catch (t: Throwable) {
            "تعذر التنفيذ: " + (t.message ?: t.javaClass.simpleName)
        }
        addLog("🤖 $msg")
    }

    private fun launch(pkg: String): Boolean {
        val i = packageManager.getLaunchIntentForPackage(pkg) ?: return false
        startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }

    private fun doAction(c: Cmd): String {
        when (c.action) {
            "open_app" -> {
                val app = AppIndex.find(this, c.app)
                    ?: return if (c.text == "guess") "ما فهمت الأمر. جرّب: افتح يوتيوب" else "ما لقيت تطبيق باسم \"${c.app}\""
                return if (launch(app.pkg)) "فتحت ${app.label}" else "ما قدرت أفتح ${app.label}"
            }
            "youtube_search" -> {
                val q = c.query.trim()
                if (q.isEmpty()) return "وش تبي أبحث عنه؟"
                val yt = Intent(Intent.ACTION_SEARCH).setPackage("com.google.android.youtube")
                    .putExtra("query", q).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                return try {
                    startActivity(yt)
                    "أبحث في يوتيوب عن: $q"
                } catch (_: Exception) {
                    startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(q)))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                    "فتحت بحث يوتيوب عن: $q"
                }
            }
            "open_url" -> {
                val u = c.url.trim()
                if (!(u.startsWith("https://") || u.startsWith("http://"))) return "رابط غير صالح"
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return "فتحت الرابط"
            }
            "start_buttons" -> {
                if (!Settings.canDrawOverlays(this)) return "أعطِ صلاحية العرض فوق التطبيقات أول (من الشاشة الرئيسية)"
                if (FloatingService.running) {
                    startService(Intent(this, FloatingService::class.java).setAction(FloatingService.ACTION_RELOAD))
                } else {
                    startForegroundService(Intent(this, FloatingService::class.java))
                }
                return "شغّلت الأزرار العائمة"
            }
            "stop_buttons" -> {
                stopService(Intent(this, FloatingService::class.java))
                return "وقفت الأزرار"
            }
            "toggle_move" -> {
                if (!FloatingService.running) return "الأزرار مو شغّالة"
                startService(Intent(this, FloatingService::class.java).setAction(FloatingService.ACTION_EDIT))
                return "بدّلت وضع تحريك الأزرار"
            }
            "next_profile" -> {
                val l = Store.profiles(this)
                val cur = Store.activeId(this)
                val nx = l[(l.indexOfFirst { it.id == cur } + 1) % l.size]
                Store.setActive(this, nx.id)
                reload()
                return "الملف الحالي: ${nx.name}"
            }
            "switch_profile" -> {
                val q = Ar.norm(c.name)
                val p = Store.profiles(this).firstOrNull { Ar.norm(it.name).contains(q) && q.isNotEmpty() }
                    ?: return "ما لقيت ملف باسم \"${c.name}\""
                Store.setActive(this, p.id)
                reload()
                return "الملف الحالي: ${p.name}"
            }
            "create_button" -> {
                val app = AppIndex.find(this, c.app) ?: return "ما لقيت تطبيق باسم \"${c.app}\""
                val n = Store.load(this).size
                val cfg = BtnCfg(
                    id = "b" + System.currentTimeMillis(),
                    label = c.label.ifBlank { app.label.take(3) }.take(4),
                    steps = mutableListOf(Step(type = Step.TYPE_APP, pkg = app.pkg)),
                    posX = dp(16) + n * dp(64), posY = dp(220)
                )
                Store.upsert(this, cfg)
                reload()
                return "سويت زر \"${cfg.label}\" يفتح ${app.label} في الملف الحالي"
            }
            else -> return c.text.ifBlank { "ما فهمت الأمر" }
        }
    }

    private fun reload() {
        if (FloatingService.running) {
            startService(Intent(this, FloatingService::class.java).setAction(FloatingService.ACTION_RELOAD))
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
