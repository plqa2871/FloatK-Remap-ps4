package com.example.floatingk

import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** أمر مفهوم من كلام المستخدم */
data class Cmd(
    val action: String,
    val app: String = "",
    val query: String = "",
    val url: String = "",
    val name: String = "",
    val label: String = "",
    val text: String = ""
)

object Ar {
    /** تطبيع عربي/إنجليزي: تشكيل، همزات، ياء/ألف مقصورة، علامات ترقيم */
    fun norm(s: String): String {
        var t = s.lowercase().trim()
        t = t.replace(Regex("[\\u064B-\\u065F\\u0670\\u0640]"), "")
        t = t.replace('أ', 'ا').replace('إ', 'ا').replace('آ', 'ا')
            .replace('ى', 'ي').replace('ة', 'ه').replace('ؤ', 'و').replace('ئ', 'ي')
        t = t.replace(Regex("[^\\p{L}\\p{Nd} ]"), " ").replace(Regex("\\s+"), " ").trim()
        return t
    }

    /** يشيل "ال" التعريف من بداية كل كلمة */
    fun stripAl(s: String): String =
        s.split(" ").joinToString(" ") { if (it.startsWith("ال") && it.length > 3) it.substring(2) else it }
}

/** فهرس التطبيقات المثبتة + بحث تقريبي بالاسم (عربي أو إنجليزي) */
object AppIndex {
    class App(val label: String, val pkg: String)

    private var cache: List<App>? = null

    fun list(ctx: Context): List<App> {
        cache?.let { return it }
        val pm = ctx.packageManager
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val l = pm.queryIntentActivities(i, 0)
            .map { App(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
            .distinctBy { it.pkg }
            .sortedBy { it.label.lowercase() }
        cache = l
        return l
    }

    fun refresh() {
        cache = null
    }

    /** أسماء عربية شائعة -> كلمات تظهر في اسم التطبيق أو حزمته */
    private val aliases: Map<String, List<String>> = mapOf(
        "يوتيوب" to listOf("youtube"),
        "واتساب" to listOf("whatsapp"), "واتس اب" to listOf("whatsapp"), "واتس" to listOf("whatsapp"),
        "سناب" to listOf("snapchat"), "سناب شات" to listOf("snapchat"),
        "تيك توك" to listOf("tiktok"), "تيكتوك" to listOf("tiktok"),
        "انستقرام" to listOf("instagram"), "انستا" to listOf("instagram"), "انستغرام" to listOf("instagram"),
        "تويتر" to listOf("twitter", "x"), "اكس" to listOf("twitter", "x"),
        "تلقرام" to listOf("telegram"), "تيليجرام" to listOf("telegram"), "تلجرام" to listOf("telegram"),
        "تيليغرام" to listOf("telegram"),
        "كروم" to listOf("chrome"), "متصفح" to listOf("chrome", "browser"), "المتصفح" to listOf("chrome", "browser"),
        "كاميرا" to listOf("camera"), "اعدادات" to listOf("settings"),
        "خرائط" to listOf("maps"), "قوقل ماب" to listOf("maps"), "جوجل ماب" to listOf("maps"),
        "جيميل" to listOf("gmail"), "نتفلكس" to listOf("netflix"), "سبوتيفاي" to listOf("spotify"),
        "ببجي" to listOf("pubg", "tencent.ig", "imobile"),
        "فري فاير" to listOf("free fire", "freefire"),
        "ديسكورد" to listOf("discord"), "ماسنجر" to listOf("messenger"),
        "فيسبوك" to listOf("facebook"), "فيس بوك" to listOf("facebook"),
        "الة حاسبه" to listOf("calculator"), "حاسبه" to listOf("calculator"),
        "ساعه" to listOf("clock"), "معرض" to listOf("gallery", "photos"), "صور" to listOf("photos", "gallery"),
        "متجر" to listOf("play store", "vending"), "بلاي ستور" to listOf("play store", "vending")
    )

    private fun lev(a: String, b: String): Int {
        if (a == b) return 0
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val tmp = dp[j]
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = tmp
            }
        }
        return dp[b.length]
    }

    fun find(ctx: Context, raw: String): App? {
        val q = Ar.stripAl(Ar.norm(raw)).trim()
        if (q.isEmpty()) return null
        val tokens = (aliases[q] ?: listOf(q)).map { it.lowercase() }
        var best: App? = null
        var bestScore = 0
        for (a in list(ctx)) {
            val lab = Ar.stripAl(Ar.norm(a.label))
            val pkg = a.pkg.lowercase()
            var sc = 0
            for (t in tokens) {
                val s = when {
                    lab == t -> 100
                    lab.startsWith(t) -> 80
                    lab.contains(t) && t.length >= 3 -> 60
                    pkg.contains(t.replace(" ", "")) && t.length >= 3 -> 40
                    t.length >= 4 && lev(lab, t) <= 2 -> 30
                    else -> 0
                }
                if (s > sc) sc = s
            }
            if (sc > bestScore) {
                bestScore = sc
                best = a
            }
        }
        return if (bestScore >= 30) best else null
    }
}

/** فهم الأوامر بالقواعد (بدون ذكاء اصطناعي): فوري، بدون إنترنت، وما يصرف بطارية */
object RuleBrain {
    private val openVerbs = listOf(
        "افتح", "شغلي", "شغلني", "شغل", "روح", "ودني", "اطلع", "open", "launch", "run", "start"
    )
    private val junk = setOf("لي", "تطبيق", "برنامج", "لعبه", "التطبيق", "البرنامج", "app", "the", "please", "ياخي", "بسرعه")

    private fun clean(s: String): String =
        s.split(" ").filter { it.isNotBlank() && it !in junk }.joinToString(" ").trim()

    fun parse(text: String): Cmd {
        val raw = text.trim()
        val t = Ar.norm(raw)
        fun has(vararg w: String) = w.any { t.contains(it) }

        if (raw.startsWith("http://") || raw.startsWith("https://")) return Cmd("open_url", url = raw)

        val btn = has("الازرار", "ازرار", "الازارير", "العايمه", "العائمه", "buttons")
        if (btn && has("شغل", "فعل", "ابدا", "start")) return Cmd("start_buttons")
        if (btn && has("وقف", "اطفي", "سكر", "اغلق", "stop")) return Cmd("stop_buttons")
        if (btn && has("حرك", "تحريك", "move")) return Cmd("toggle_move")
        if (has("الملف التالي", "الملف اللي بعده", "بدل الملف", "next profile")) return Cmd("next_profile")

        Regex("(?:سوي|سو|انشئ|اضف|اعمل|create) (?:لي )?زر (?:ل?يفتح |ل?فتح |ل?تشغيل |يشغل |open )?(.+)")
            .find(t)?.let { m ->
                val app = clean(m.groupValues[1])
                return Cmd("create_button", app = app, label = app.take(3).uppercase())
            }

        Regex("(?:ملف|profile) (.+)").find(t)?.let { m ->
            if (!has("ازرار")) return Cmd("switch_profile", name = clean(m.groupValues[1]))
        }

        if (has("يوتيوب", "youtube")) {
            // نستخرج نص البحث من الكلام الأصلي (بدون تطبيع) عشان ما نغيّر الإملاء
            val rl = raw.lowercase()
            val m = Regex("(?:ابحث|دور|search|find).*?(?:عن|for) (.+)").find(rl)
                ?: Regex("(?:شغل|شغلي|play) (.+?) (?:في|على|in|on) (?:اليوتيوب|يوتيوب|youtube)").find(rl)
            if (m != null) {
                val q = m.groupValues[1].replace(Regex("(?:في|على|ب)?(?:اليوتيوب|يوتيوب|youtube)"), "").trim()
                if (q.isNotEmpty()) return Cmd("youtube_search", query = q)
            }
        }

        for (v in openVerbs) {
            if (t.startsWith("$v ")) return Cmd("open_app", app = clean(t.removePrefix("$v ")))
        }
        // مثلاً قال "يوتيوب" بس
        if (t.isNotEmpty() && t.split(" ").size <= 3) return Cmd("open_app", app = clean(t), text = "guess")
        return Cmd("say", text = "ما فهمت الأمر. جرّب: افتح يوتيوب، ابحث في يوتيوب عن كذا، شغّل الأزرار")
    }
}

/** فهم الأوامر عن طريق نموذج ذكاء اصطناعي خلف واجهة OpenAI-compatible (محلي أو سحابي) */
object LlmBrain {
    private const val SYS = "You convert a phone voice command (Arabic or English) into exactly ONE JSON object. " +
        "Output ONLY the JSON, no explanation.\n" +
        "Actions:\n" +
        "{\"action\":\"open_app\",\"app\":\"<app name as the user said it>\"}\n" +
        "{\"action\":\"youtube_search\",\"query\":\"<search text>\"}\n" +
        "{\"action\":\"open_url\",\"url\":\"<https url>\"}\n" +
        "{\"action\":\"start_buttons\"}  start the floating buttons\n" +
        "{\"action\":\"stop_buttons\"}\n" +
        "{\"action\":\"toggle_move\"}  move/lock the floating buttons\n" +
        "{\"action\":\"next_profile\"}\n" +
        "{\"action\":\"switch_profile\",\"name\":\"<profile name>\"}\n" +
        "{\"action\":\"create_button\",\"label\":\"<1-4 chars>\",\"app\":\"<app name>\"}\n" +
        "{\"action\":\"say\",\"text\":\"<short reply in the user's language>\"}  use when none of the above fits\n" +
        "Examples:\n" +
        "User: افتح لي اليوتيوب -> {\"action\":\"open_app\",\"app\":\"YouTube\"}\n" +
        "User: ابحث في يوتيوب عن وصفة كبسة -> {\"action\":\"youtube_search\",\"query\":\"وصفة كبسة\"}\n" +
        "User: شغل الأزرار -> {\"action\":\"start_buttons\"}\n" +
        "User: سوي زر يفتح واتساب -> {\"action\":\"create_button\",\"label\":\"WA\",\"app\":\"WhatsApp\"}"

    fun ask(endpoint: String, model: String, key: String, user: String): Cmd {
        var url = endpoint.trim().trimEnd('/')
        if (!url.endsWith("/chat/completions")) {
            url += if (url.endsWith("/v1")) "/chat/completions" else "/v1/chat/completions"
        }
        val msgs = JSONArray()
            .put(JSONObject().put("role", "system").put("content", SYS))
            .put(JSONObject().put("role", "user").put("content", user))
        val body = JSONObject()
            .put("model", model.ifBlank { "local" })
            .put("temperature", 0)
            .put("max_tokens", 150)
            .put("messages", msgs)
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 8000
            c.readTimeout = 45000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            if (key.isNotBlank()) c.setRequestProperty("Authorization", "Bearer $key")
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            val txt = (if (code in 200..299) c.inputStream else c.errorStream)
                ?.bufferedReader()?.readText() ?: ""
            if (code !in 200..299) error("HTTP $code: " + txt.take(120))
            val content = JSONObject(txt).getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content")
            return parseJson(content)
        } finally {
            c.disconnect()
        }
    }

    fun parseJson(content: String): Cmd {
        val a = content.indexOf('{')
        val b = content.lastIndexOf('}')
        if (a < 0 || b <= a) return Cmd("say", text = content.trim().take(300))
        return try {
            val o = JSONObject(content.substring(a, b + 1))
            Cmd(
                o.optString("action", "say"),
                app = o.optString("app"), query = o.optString("query"), url = o.optString("url"),
                name = o.optString("name"), label = o.optString("label"), text = o.optString("text")
            )
        } catch (_: Exception) {
            Cmd("say", text = content.trim().take(300))
        }
    }
}
