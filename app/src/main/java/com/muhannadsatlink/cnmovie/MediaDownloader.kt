package com.muhannadsatlink.cnmovie

// CN.MOVIE — تحميل الأفلام والترجمة بعدة صيغ (SRT / VTT / ASS)
// تطوير: مهند سات لنك

import android.app.DownloadManager
import android.content.ContentValues
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.CookieManager
import android.webkit.WebView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Collections
import kotlin.math.min
import com.muhannadsatlink.cnmovie.SubUtil.decode
import com.muhannadsatlink.cnmovie.SubUtil.parse
import com.muhannadsatlink.cnmovie.SubUtil.toSrt
import com.muhannadsatlink.cnmovie.SubUtil.toVtt
import com.muhannadsatlink.cnmovie.SubUtil.toAss

class MediaDownloader(private val act: AppCompatActivity, private val web: WebView) {

    // نقراها مرة وحدة على الخيط الرئيسي؛ قراءة إعدادات WebView من خيط ثاني تطيّح العملية
    private val ua: String = web.settings.userAgentString

    private data class Sub(val url: String, val label: String)

    /** روابط الفيديو والترجمة اللي مرّت بالشبكة أثناء التصفح */
    val seen: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())

    /** طلبات API الموقع (منها نقرأ كل الجودات والترجمات) */
    private val apiSeen: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())

    fun onRequest(url: String) {
        val p = url.substringBefore('?').lowercase()
        if (p.contains("/api/") && (p.contains("shabakaty") || p.contains("earthlink"))) {
            synchronized(apiSeen) {
                apiSeen.remove(url); apiSeen.add(url)
                while (apiSeen.size > 40) apiSeen.remove(apiSeen.first())
            }
        }
        if (VIDEO_EXT.any { p.endsWith(it) } || SUB_EXT.any { p.endsWith(it) }) {
            synchronized(seen) {
                seen.remove(url); seen.add(url)
                while (seen.size > 40) seen.remove(seen.first())
            }
        }
    }

    fun clear() { seen.clear(); apiSeen.clear() }

    // ---------- تقرير التشخيص ----------
    private val diag: MutableList<String> = Collections.synchronizedList(ArrayList())
    private fun log(s: String) { synchronized(diag) { diag += s; while (diag.size > 80) diag.removeAt(0) } }
    private fun diagText(): String = buildString {
        append("CN.MOVIE ${BuildConfigInfo.version(act)} • Android ${Build.VERSION.SDK_INT}\n")
        append("page: ${web.url}\n")
        synchronized(apiSeen) { apiSeen.forEach { append("API $it\n".take(240)) } }
        synchronized(diag) { diag.forEach { append(it.take(300)).append('\n') } }
        append(CrashLog.notes(act))
    }
    /** يجمع التقرير (ويّا الطلبات الفاشلة من الصفحة) وينسخه */
    fun copyDiagWithFails() {
        web.evaluateJavascript("(function(){var M=window.__cnMedia||{};return JSON.stringify({f:M.fail||[],l:M.log||[],hook:!!window.__cnHook})})()") { raw ->
            try {
                val j = JSONObject(org.json.JSONTokener(raw).nextValue() as String)
                log("HOOK=${j.optBoolean("hook")} ORIGINAL_MODE=${Prefs.get(act, "original", false)}")
                j.optJSONArray("f")?.let { a -> for (i in 0 until a.length()) log("FAIL ${a.optString(i)}") }
            } catch (e: Throwable) { log("DIAG ${e.message}") }
            copyDiag()
        }
    }

    private fun copyDiag() {
        val cm = act.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("CN.MOVIE diag", diagText()))
        toast("انتسخ تقرير التشخيص، الصقه ودزّه")
    }

    // ---------- الترجمة عن طريق الصفحة نفسها ----------
    private class PendingSub(val url: String, val format: String, val base: String, val wantAr: Boolean, val videoId: String? = null)
    private fun hasArabic(c: List<Cue>) = c.take(400).sumOf { q -> q.text.count { it in '\u0600'..'\u06FF' } } > 30
    private val pending = HashMap<String, PendingSub>()

    fun onSubResult(id: String, kind: String, data: String) {
        val p = synchronized(pending) { pending.remove(id) } ?: return
        Thread {
            try {
                val cues: List<Cue> = when (kind) {
                    "text" -> parse(data)
                    "cues" -> {
                        val arr = org.json.JSONArray(data)
                        (0 until arr.length()).map { i -> val c = arr.getJSONArray(i)
                            Cue((c.getDouble(0) * 1000).toLong(), (c.getDouble(1) * 1000).toLong(), c.getString(2).replace(Regex("<[^>]+>"), "")) }
                    }
                    else -> { log("SUB page-fail ${data.take(150)} ${p.url}"); parse(decode(fetch(p.url))) }
                }
                log("SUB ok via $kind cues=${cues.size} arabic=${hasArabic(cues)} want=${p.wantAr}")
                if (p.wantAr && !hasArabic(cues)) {
                    act.runOnUiThread { toast("الترجمة العربية بعدها ما وصلت. فعّل الترجمة العربية بالمشغّل، خليها تشتغل كم ثانية، وارجع حمّل.") }
                    return@Thread
                }
                writeSub(cues, p.format, p.base, p.videoId)
            } catch (e: Throwable) {
                log("SUB ERR ${e.javaClass.simpleName}: ${e.message} ${p.url}")
                act.runOnUiThread { toast("تعذّر تحميل الترجمة — اضغط «نسخ تقرير التشخيص» ودزّه") }
            }
        }.start()
    }

    private fun writeSub(cues: List<Cue>, format: String, base0: String, videoId: String? = null) {
        val out = when (format) { "VTT" -> toVtt(cues); "ASS" -> toAss(cues); else -> toSrt(cues) }
        // ننتظر الفيلم ينحفظ وناخذ اسمه الفعلي (إذا النظام ضاف «(1)» الترجمة تاخذ نفس الشي)
        var base = base0
        if (videoId != null) {
            for (i in 0 until 40) {
                val t = DlStore.get(act, videoId) ?: break
                if (t.uri.isNotEmpty()) { base = t.name.substringBeforeLast('.'); break }
                Thread.sleep(500)
            }
        }
        val name = safe("$base.${format.lowercase()}")
        save(name, out.toByteArray(Charsets.UTF_8))
        act.runOnUiThread { toast(if (cues.isEmpty()) "الترجمة فارغة" else "انحفظت الترجمة: Download/CN.MOVIE/$name") }
    }

    // ---------- النافذة ----------
    // ---------- اسم الفيلم الحقيقي ----------
    @Volatile private var cachedTitle = ""
    @Volatile private var cachedPoster = ""

    private fun loadTitle(then: () -> Unit) {
        web.evaluateJavascript(TITLE_JS) { raw ->
            try {
                val j = JSONObject(org.json.JSONTokener(raw).nextValue() as String)
                cachedTitle = buildTitle(j)
                cachedPoster = j.optJSONObject("m")?.optString("poster")?.takeIf { it.startsWith("http") } ?: cachedPoster
                log("TITLE '$cachedTitle' ${raw.take(300)}")
            } catch (e: Throwable) { log("TITLE ERR ${e.message}") }
            then()
        }
    }

    private fun bad(t: String) = t.isBlank() || t.length < 2 ||
        t.lowercase().let { it == "video" || it == "cinemana" || it == "cn.movie" || it.startsWith("http") } || t == "سينمانا"

    private fun clean(t: String) = t.replace(Regex("\\s*[|\\-–]\\s*(سينمانا|Cinemana|CN\\.MOVIE|شبكتي).*$", RegexOption.IGNORE_CASE), "")
        .replace(Regex("^(مشاهدة|تحميل|Watch)\\s+", RegexOption.IGNORE_CASE), "").trim()

    private fun buildTitle(j: JSONObject): String {
        j.optJSONObject("m")?.let { m ->
            val en = m.optString("en").trim(); val ar = m.optString("ar").trim()
            var name = if (!bad(en)) en else ar
            if (!bad(name)) {
                val s = m.optString("season").toIntOrNull(); val e = m.optString("ep").toIntOrNull()
                if (s != null && e != null && s > 0 && e > 0) name += String.format(" S%02dE%02d", s, e)
                else if (e != null && e > 0 && m.optString("series").contains("series")) name += String.format(" E%02d", e)
                else m.optString("year").takeIf { it.length == 4 }?.let { name += " ($it)" }
                return name
            }
        }
        listOf("og", "h", "d").forEach { k -> val t = clean(j.optString(k)); if (!bad(t)) return t }
        return ""
    }

    fun show() {
        loadTitle {
            val id = Regex("\\d{3,}").findAll(web.url ?: "").lastOrNull()?.value
            Thread {
                val list = if (id != null) seasonEpisodes(id) else emptyList()
                val me = list.firstOrNull { it.id == id }
                seasonEps = if (me == null) emptyList() else list.filter { it.season == me.season }.map { Triple(it.id, it.season, it.ep) }
                act.runOnUiThread { showNow() }
            }.start()
        }
    }

    // ---------- حلقات المسلسل من سينمانا نفسها (videoSeason) ----------
    data class Ep(val id: String, val season: Int, val ep: Int)
    private val seasonCache = java.util.concurrent.ConcurrentHashMap<String, List<Ep>>()

    private fun collectEps(node: Any?, out: MutableMap<String, Ep>) {
        when (node) {
            is org.json.JSONArray -> for (i in 0 until node.length()) collectEps(node.opt(i), out)
            is JSONObject -> {
                val id = node.optString("nb").ifBlank { node.optString("id") }
                val e = (node.opt("episodeNummer") ?: node.opt("episodeNumber") ?: node.opt("episode"))?.toString()?.toIntOrNull()
                val s = (node.opt("season") ?: node.opt("seasonNumber"))?.toString()?.toIntOrNull()
                // نتجاهل موسم/حلقة 0 (معلومات المسلسل نفسه) وما نكتب فوق حلقة صحيحة
                if (id.isNotBlank() && e != null && s != null && e > 0 && s > 0 && !out.containsKey(id)) out[id] = Ep(id, s, e)
                node.keys().forEach { k -> val v = node.opt(k); if (v is JSONObject || v is org.json.JSONArray) collectEps(v, out) }
            }
        }
    }

    private fun apiJson(path: String): Any? = try {
        org.json.JSONTokener(String(fetch("https://cinemana.shabakaty.com/api/android/$path", 10000), Charsets.UTF_8).trim()).nextValue()
    } catch (e: Throwable) { log("API $path ${e.message}"); null }

    /** كل حلقات المسلسل اللي ينتمي إله هذا الفيديو، مرتّبة (يشتغل على خيط جانبي فقط) */
    fun seasonEpisodes(id: String): List<Ep> {
        seasonCache[id]?.let { return it }
        val out = LinkedHashMap<String, Ep>()
        collectEps(apiJson("videoSeason/id/$id"), out)
        if (out.isEmpty()) {
            // إذا يحتاج رقم المسلسل الأصلي نجيبه من معلومات الفيديو
            val info = apiJson("allVideoInfo/id/$id") as? JSONObject
            val root = listOf("rootSeries", "rootSeriesId", "seriesId", "parentId", "series_id").firstNotNullOfOrNull { k ->
                info?.optString(k)?.takeIf { it.isNotBlank() && it != "0" && it != "null" } }
            if (root != null) collectEps(apiJson("videoSeason/id/$root"), out)
        }
        val list = out.values.sortedWith(compareBy({ it.season }, { it.ep }))
        log("SEASON id=$id episodes=${list.size} me=${list.firstOrNull { it.id == id }} seasons=${list.map { it.season }.distinct()}")
        if (list.isNotEmpty()) list.forEach { seasonCache[it.id] = list }
        return list
    }

    // ---------- تحميل موسم كامل ----------
    private fun downloadSeason(eps: List<Pair<String, Int>>, season: Int, quality: String, withSub: Boolean) {
        val series = title().replace(Regex("\\s*S\\d{1,2}E\\d{1,3}.*$", RegexOption.IGNORE_CASE), "").replace(Regex("\\s*\\(\\d{4}\\)$"), "").trim()
        val fmt = subFormat
        toast("جارِ تجهيز ${eps.size} حلقة…")
        Thread {
            var ok = 0
            for ((id, ep) in eps) {
                try {
                    val vids = LinkedHashMap<String, String>(); val subs = LinkedHashMap<String, String>()
                    listOf("transcoddedFiles", "translationFiles").forEach { kind ->
                        try {
                            val body = String(fetch("https://cinemana.shabakaty.com/api/android/$kind/id/$id", 10000), Charsets.UTF_8).trim()
                            walk(org.json.JSONTokener(body).nextValue(), vids, subs)
                        } catch (e: Throwable) { log("SEASON $kind $id ${e.message}") }
                    }
                    val pick = pickQuality(vids, quality)
                    if (pick == null) { log("SEASON no video $id"); continue }
                    val name = String.format("%s S%02dE%02d", series, season, ep)
                    val sub = if (withSub) oneArabic(subs).firstOrNull() else null
                    act.runOnUiThread {
                        val vid = downloadFile(pick, "$name.${ext(pick, "mp4")}", quiet = true)
                        if (sub != null) downloadSub(sub.url, fmt, name, true, vid)
                    }
                    ok++
                    Thread.sleep(300)
                } catch (e: Throwable) { log("SEASON ERR $id ${e.message}") }
            }
            act.runOnUiThread { toast(if (ok > 0) "انضافت $ok حلقة للتحميلات" else "تعذّر تجهيز الحلقات — جرّب مرة ثانية") }
        }.start()
    }

    private fun pickQuality(v: Map<String, String>, want: String): String? {
        if (v.isEmpty()) return null
        fun num(l: String) = Regex("(\\d{3,4})").find(l)?.value?.toIntOrNull() ?: 0
        val sorted = v.entries.sortedByDescending { num(it.value) }
        val w = num(want)
        if (w == 0) return sorted.first().key
        return (sorted.firstOrNull { num(it.value) == w } ?: sorted.firstOrNull { num(it.value) in 1 until w } ?: sorted.last()).key
    }

    private fun showNow() {
        web.evaluateJavascript(SCAN_JS) { raw ->
            val videos = LinkedHashMap<String, String>()
            val subs = LinkedHashMap<String, String>()
            try {
                val json = JSONObject(org.json.JSONTokener(raw).nextValue() as String)
                val v = json.getJSONArray("v")
                for (i in 0 until v.length()) {
                    val o = v.getJSONObject(i)
                    addVideo(videos, o.optString("src"), o.optString("label"))
                }
                log("JS hook=${json.optBoolean("hook")} videos=${v.length()} subs=${json.getJSONArray("s").length()}")
                json.optJSONArray("log")?.let { l -> for (i in 0 until l.length()) log("XHR ${l.optString(i)}") }
                val s = json.getJSONArray("s")
                for (i in 0 until s.length()) {
                    val o = s.getJSONObject(i)
                    addSub(subs, o.getString("src"), o.optString("label"))
                }
            } catch (e: Exception) { log("SCAN ERR ${e.javaClass.simpleName}: ${e.message} raw=${raw.take(200)}") }
            synchronized(seen) {
                seen.reversed().forEach { u ->
                    val p = u.substringBefore('?').lowercase()
                    if (SUB_EXT.any { p.endsWith(it) }) addSub(subs, u, "") else addVideo(videos, u)
                    log("NET $u".take(220))
                }
            }
            toast("جارِ جمع الجودات والترجمات…")
            val pageUrl = web.url ?: ""
            lastReferer = pageUrl
            val apis = synchronized(apiSeen) { apiSeen.toList().reversed() }
            Thread {
                val apiVideos = LinkedHashMap<String, String>()
                val apiSubs = LinkedHashMap<String, String>()
                try { fromApis(pageUrl, apis, apiVideos, apiSubs) } catch (_: Throwable) { }
                act.runOnUiThread {
                    // نتائج الـ API أولاً (أدق تسمية)، بعدها اللي التقطناه من المشغّل
                    val v = LinkedHashMap<String, String>(); v.putAll(apiVideos); videos.forEach { (k, x) -> if (!v.containsKey(k)) v[k] = x }
                    val s = LinkedHashMap<String, String>(); s.putAll(apiSubs); subs.forEach { (k, x) -> if (!s.containsKey(k)) s[k] = x }
                    openDialog(v, s)
                }
            }.start()
        }
    }

    /** ترجمة عربية وحدة بس: الخاصة بالفيلم المفتوح، ونفضّل SRT */
    private fun oneArabic(subs: Map<String, String>): List<Sub> {
        fun isAr(u: String, l: String) = l.contains("عرب") || l.lowercase().let { it == "ar" || it.startsWith("arab") } ||
            Regex("[_./-](ar|ara|arabic)[_./-]", RegexOption.IGNORE_CASE).containsMatchIn(u.substringBefore('?'))
        val ar = subs.entries.filter { isAr(it.key, it.value) }
        // الأولوية بترتيب الخريطة: أول اللي إجت من API الفيلم الحالي
        val firstId = ar.firstOrNull()?.key?.substringBefore('?')?.substringAfterLast('/')?.substringBeforeLast('.') ?: return emptyList()
        val same = ar.filter { it.key.substringBefore('?').substringAfterLast('/').substringBeforeLast('.') == firstId }
        val pick = same.firstOrNull { it.key.substringBefore('?').lowercase().endsWith(".srt") } ?: same.first()
        log("SUB pick ${pick.key.take(160)} (arabic candidates=${ar.size})")
        return listOf(Sub(pick.key, "عربي"))
    }

    private fun openDialog(videos: Map<String, String>, subs: Map<String, String>) {
        run {
            try {
                buildDialog(videos, oneArabic(subs))
            } catch (e: Throwable) {
                CrashLog.save(act, e)
                toast("صار خطأ بنافذة التحميل، انحفظ تقريره")
            }
        }
    }

    // ---------- فتح الفيديو بتطبيق ثاني (MX / VLC / غيرها) ----------
    fun share() { loadTitle { shareNow() } }

    private fun shareNow() {
        web.evaluateJavascript(SCAN_JS) { raw ->
            var video: String? = null
            var sub: String? = null
            try {
                val json = JSONObject(org.json.JSONTokener(raw).nextValue() as String)
                val v = json.getJSONArray("v")
                for (i in 0 until v.length()) {
                    val u = v.getJSONObject(i).optString("src")
                    val p = u.substringBefore('?').lowercase()
                    if (u.startsWith("http") && !p.endsWith(".m3u8")) { video = u; break }
                }
                val s = json.getJSONArray("s")
                for (i in 0 until s.length()) {
                    val o = s.getJSONObject(i)
                    if (o.optString("label").contains("عرب") || o.optString("label").lowercase().startsWith("ar")) { sub = o.optString("src"); break }
                }
            } catch (e: Exception) { log("SHARE scan ${e.message}") }
            if (video == null) synchronized(seen) {
                video = seen.reversed().firstOrNull { u -> val p = u.substringBefore('?').lowercase(); VIDEO_EXT.any { p.endsWith(it) } && !p.endsWith(".m3u8") }
            }
            val url = video
            if (url == null) { toast("شغّل الفيلم أولاً، بعدين اضغط مشاركة"); return@evaluateJavascript }
            val subUrl = sub?.takeIf { it.startsWith("http") }
            val items = arrayOf("فتح بتطبيق مشغّل آخر", "مشاركة رابط الفيديو", "نسخ رابط الفيديو")
            AlertDialog.Builder(act, R.style.Theme_CNMovie_Dialog)
                .setTitle("مشاركة الفيديو")
                .setItems(items) { _, w ->
                    when (w) {
                        0 -> openWith(url, subUrl)
                        1 -> act.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_SUBJECT, title()).putExtra(Intent.EXTRA_TEXT, url), "مشاركة الرابط"))
                        else -> {
                            val cm = act.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("video", url)); toast("انتسخ الرابط")
                        }
                    }
                }
                .setNegativeButton(R.string.close, null)
                .show().window?.decorView?.setBackgroundColor(Color.parseColor("#12101F"))
        }
    }

    private fun openWith(url: String, sub: String?) {
        val page = web.url ?: ""
        val cookie = CookieManager.getInstance().getCookie(url) ?: ""
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(url), "video/*").apply {
            putExtra("title", title())
            // MX Player
            putExtra("headers", arrayOf("Referer", page, "User-Agent", ua, "Cookie", cookie))
            putExtra("secure_uri", true)
            if (sub != null) {
                putExtra("subs", arrayOf<android.os.Parcelable>(Uri.parse(sub)))
                putExtra("subs.name", arrayOf("عربي"))
                putExtra("subs.enable", arrayOf<android.os.Parcelable>(Uri.parse(sub)))
                // VLC
                putExtra("subtitles_location", sub)
            }
            // متصفحات ومشغّلات ثانية
            putExtra(android.provider.Browser.EXTRA_HEADERS, android.os.Bundle().apply {
                putString("Referer", page); putString("User-Agent", ua); if (cookie.isNotEmpty()) putString("Cookie", cookie)
            })
        }
        pickPlayer(i)
    }

    /** قائمة بكل تطبيقات الفيديو المنصّبة، حتى اللي ما تعلن دعمها لروابط النت */
    private fun pickPlayer(base: Intent) {
        val pm = act.packageManager
        val probes = listOf(
            Intent(Intent.ACTION_VIEW).setDataAndType(base.data, "video/*"),
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("file:///sdcard/a.mp4"), "video/*"),
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("content://x/a.mp4"), "video/mp4"),
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("https://x/a.m3u8"), "application/x-mpegURL")
        )
        val apps = LinkedHashMap<String, android.content.pm.ResolveInfo>()
        probes.forEach { p ->
            try {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(p, 0).forEach { r ->
                    val pkg = r.activityInfo.packageName
                    if (pkg != act.packageName && !apps.containsKey(pkg)) apps[pkg] = r
                }
            } catch (_: Throwable) { }
        }
        if (apps.isEmpty()) {
            try { act.startActivity(Intent.createChooser(base, "فتح الفيديو بواسطة")) } catch (_: Throwable) { toast("ما لگينا تطبيق مشغّل فيديو") }
            return
        }
        val list = apps.values.sortedBy { it.loadLabel(pm).toString() }
        val dp = act.resources.displayMetrics.density
        val box = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt()); layoutDirection = View.LAYOUT_DIRECTION_RTL }
        lateinit var d: AlertDialog
        list.forEach { r ->
            val row = LinearLayout(act).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding((8 * dp).toInt(), (10 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt())
                isClickable = true
                setOnClickListener {
                    d.dismiss()
                    val i = Intent(base).setClassName(r.activityInfo.packageName, r.activityInfo.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try { act.startActivity(i) } catch (_: Throwable) {
                        try { act.startActivity(Intent(base).setPackage(r.activityInfo.packageName)) } catch (_: Throwable) { toast("هذا التطبيق ما قبل يفتح الرابط") }
                    }
                }
            }
            row.addView(android.widget.ImageView(act).apply { setImageDrawable(r.loadIcon(pm)) }, LinearLayout.LayoutParams((40 * dp).toInt(), (40 * dp).toInt()))
            row.addView(TextView(act).apply {
                text = r.loadLabel(pm); setTextColor(Color.WHITE); textSize = 16f; setPadding((14 * dp).toInt(), 0, 0, 0)
            })
            box.addView(row)
        }
        d = AlertDialog.Builder(act, R.style.Theme_CNMovie_Dialog)
            .setTitle("فتح الفيديو بواسطة")
            .setView(ScrollView(act).apply { addView(box) })
            .setNegativeButton(R.string.close, null)
            .show()
        d.window?.decorView?.setBackgroundColor(Color.parseColor("#12101F"))
    }

    // ---------- قراءة الجودات والترجمات من API الموقع ----------
    private fun fromApis(pageUrl: String, apis: List<String>, videos: MutableMap<String, String>, subs: MutableMap<String, String>) {
        val urls = LinkedHashSet<String>()
        // معرّف الفيلم من رابط الصفحة، ونجرّب روابط API المعروفة لسينمانا
        Regex("(\\d{4,})").findAll(pageUrl).map { it.value }.toList().takeLast(2).forEach { id ->
            urls += "https://cinemana.shabakaty.com/api/android/transcoddedFiles/id/$id"
            urls += "https://cinemana.shabakaty.com/api/android/translationFiles/id/$id"
        }
        urls.addAll(apis.take(15))
        for (u in urls) {
            try {
                val body = String(fetch(u, 6000), Charsets.UTF_8).trim()
                if (!body.startsWith("{") && !body.startsWith("[")) continue
                walk(org.json.JSONTokener(body).nextValue(), videos, subs)
            } catch (_: Throwable) { }
        }
    }

    private fun walk(node: Any?, videos: MutableMap<String, String>, subs: MutableMap<String, String>) {
        when (node) {
            is org.json.JSONArray -> for (i in 0 until node.length()) walk(node.opt(i), videos, subs)
            is JSONObject -> {
                val keys = node.keys().asSequence().toList()
                for (k in keys) {
                    val v = node.opt(k)
                    if (v is String && v.startsWith("http")) {
                        val p = v.substringBefore('?').lowercase()
                        if (VIDEO_EXT.any { p.endsWith(it) } && !p.endsWith(".m3u8")) {
                            val q = listOf("resolution", "quality", "name", "label", "title").firstNotNullOfOrNull { f ->
                                node.optString(f).takeIf { it.isNotBlank() && it.length < 20 && !it.startsWith("http") } }
                            if (!videos.containsKey(v)) videos[v] = q?.let { if (it.matches(Regex("\\d+"))) "${it}p" else it } ?: ""
                        } else if (SUB_EXT.any { p.endsWith(it) }) {
                            val raw = listOf("name", "lang", "language", "label", "title").firstNotNullOfOrNull { f ->
                                node.optString(f).takeIf { it.isNotBlank() && it.length < 30 && !it.startsWith("http") } } ?: ""
                            val lab = when {
                                raw.contains("عرب") || raw.lowercase().let { it == "ar" || it.startsWith("arab") } -> "عربي"
                                raw.lowercase().let { it == "en" || it.startsWith("eng") } -> "إنجليزي"
                                else -> raw
                            }
                            if (!subs.containsKey(v)) subs[v] = lab
                        }
                    } else if (v is JSONObject || v is org.json.JSONArray) walk(v, videos, subs)
                }
            }
        }
    }

    // ---------- قائمة التحميلات داخل التطبيق ----------
    var onPickVideo: (() -> Unit)? = null

    fun showDownloads() { act.startActivity(Intent(act, LibraryActivity::class.java)) }

    @Suppress("unused")
    fun showDownloadsDialog() {
        val dp = act.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val list = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(px(18), px(6), px(18), px(10)); layoutDirection = View.LAYOUT_DIRECTION_RTL }
        val outer = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        outer.addView(TextView(act).apply {
            text = "▶  فتح فيديو من الجهاز بمشغّل CN"
            setTextColor(Color.WHITE); textSize = 15f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
            setPadding(px(12), px(12), px(12), px(12))
            background = GradientDrawable().apply { cornerRadius = 14 * dp; colors = intArrayOf(Color.parseColor("#FF2BD6"), Color.parseColor("#A23BFF")); orientation = GradientDrawable.Orientation.LEFT_RIGHT }
            setOnClickListener { onPickVideo?.invoke() }
        }, LinearLayout.LayoutParams(-1, -2).apply { setMargins(px(18), px(8), px(18), px(6)) })
        outer.addView(list)
        val scroll = ScrollView(act).apply { addView(outer) }
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        lateinit var dialog: AlertDialog
        var sig = ""

        fun refresh() {
            val tasks = DlStore.all(act)
            val now = tasks.joinToString("|") { "${it.id}${it.status}${it.done / (512 * 1024)}" }
            if (now == sig) return
            sig = now
            list.removeAllViews()
            tasks.forEach { t ->
                val pct = if (t.total > 0) (t.done * 100 / t.total).toInt() else 0
                val sz = DownloadService.formatSize(t.done) + " / " + (if (t.total > 0) DownloadService.formatSize(t.total) else "؟")
                val status = when (t.status) {
                    "done" -> "مكتمل • ${DownloadService.formatSize(t.done)} • اضغط للتشغيل"
                    "running" -> "جارِ التحميل $pct% • $sz • اضغط للإيقاف"
                    "paused" -> "متوقف $pct% • $sz • اضغط للاستئناف"
                    "wifi" -> "بالانتظار للواي فاي • اضغط للاستئناف"
                    "queued" -> "بالانتظار"
                    else -> "فشل • اضغط للاستئناف" + if (t.error.isNotBlank()) " (${t.error.take(40)})" else ""
                }
                val card = LinearLayout(act).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(px(14), px(10), px(14), px(10))
                    background = GradientDrawable().apply { setColor(Color.parseColor("#0E0C1A")); cornerRadius = 14 * dp; setStroke(px(1), Color.parseColor(if (t.status == "running") "#22E4FF" else "#2A2540")) }
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(8) }
                }
                card.addView(TextView(act).apply { text = t.name; setTextColor(Color.WHITE); textSize = 15f; setTypeface(typeface, Typeface.BOLD) })
                card.addView(TextView(act).apply { text = "\u200F$status"; setTextColor(if (t.status == "failed") Color.parseColor("#FF7B93") else Color.parseColor("#A9A4C6")); textSize = 13f })
                if (t.status != "done") {
                    card.addView(android.widget.ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal).apply {
                        max = 100; progress = pct; isIndeterminate = t.status == "running" && t.total <= 0
                        progressDrawable = act.getDrawable(R.drawable.neon_progress)
                    }, LinearLayout.LayoutParams(-1, px(5)).apply { topMargin = px(6) })
                }
                val uri = if (t.uri.isNotEmpty()) Uri.parse(t.uri) else null
                fun openExternal() {
                    if (uri == null) return
                    try {
                        act.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "تشغيل بواسطة"))
                    } catch (_: Throwable) { toast("ما لگينا تطبيق يفتح الملف") }
                }
                card.setOnClickListener {
                    when (t.status) {
                        "done" -> if (uri != null) {
                            val sub = SubFinder.find(act, t.name)
                            dialog.dismiss()
                            PlayerActivity.start(act, uri, sub?.first, sub?.second, t.name)
                        }
                        "running", "queued" -> DownloadService.send(act, DownloadService.PAUSE, t.id)
                        else -> DownloadService.send(act, DownloadService.START, t.id)
                    }
                    handler.postDelayed({ refresh() }, 400)
                }
                card.setOnLongClickListener {
                    val opts = if (t.status == "done") arrayOf("تشغيل بتطبيق آخر", "حذف الملف") else arrayOf("إلغاء وحذف")
                    AlertDialog.Builder(act, R.style.Theme_CNMovie_Dialog).setTitle(t.name)
                        .setItems(opts) { _, w ->
                            if (t.status == "done" && w == 0) openExternal()
                            else { DownloadService.send(act, DownloadService.CANCEL, t.id); handler.postDelayed({ sig = ""; refresh() }, 500) }
                        }.show()
                    true
                }
                list.addView(card)
            }
            if (tasks.isEmpty()) list.addView(TextView(act).apply {
                text = "ماكو تحميلات بعد. شغّل فيلم واضغط زر التحميل."; setTextColor(Color.WHITE); textSize = 15f; setPadding(0, px(12), 0, px(12))
            })
        }

        refresh()
        dialog = AlertDialog.Builder(act, R.style.Theme_CNMovie_Dialog)
            .setTitle("التحميلات")
            .setView(scroll)
            .setNegativeButton(R.string.close, null)
            .setNeutralButton("فتح المجلد") { _, _ -> openFolder() }
            .show()
        dialog.window?.decorView?.setBackgroundColor(Color.parseColor("#12101F"))
        val tick = object : Runnable {
            override fun run() { if (dialog.isShowing) { try { refresh() } catch (_: Throwable) { }; handler.postDelayed(this, 1000) } }
        }
        handler.postDelayed(tick, 1000)
    }

    /** يدوّر على ملف ترجمة بنفس اسم الفيلم بمجلد CN.MOVIE */
    private fun findSubtitle(base: String): Pair<Uri, String>? {
        val names = listOf("srt", "vtt", "ass", "ssa").map { "$base.$it" }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val col = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                act.contentResolver.query(col, arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME),
                    "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?", arrayOf("%CN.MOVIE%"),
                    "${MediaStore.Downloads.DATE_ADDED} DESC")?.use { c ->
                    while (c.moveToNext()) {
                        val n = c.getString(1) ?: continue
                        // MediaStore قد يضيف (1) للاسم المكرر
                        val clean = n.replace(Regex(" \\(\\d+\\)(?=\\.[a-z]+$)"), "")
                        if (names.any { it.equals(clean, true) }) return android.content.ContentUris.withAppendedId(col, c.getLong(0)) to n
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "CN.MOVIE")
                names.map { File(dir, it) }.firstOrNull { it.exists() }?.let { return Uri.fromFile(it) to it.name }
            }
        } catch (e: Throwable) { log("FINDSUB ERR ${e.message}") }
        return null
    }

    private fun openFolder() {
        try {
            val uri = Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload%2FCN.MOVIE")
            act.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "vnd.android.document/directory").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: Throwable) {
            try { act.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)) } catch (_: Throwable) { }
        }
    }

    private fun addVideo(map: MutableMap<String, String>, u: String, label: String = "") {
        if (!u.startsWith("http")) return
        val p = u.substringBefore('?').lowercase()
        if (p.endsWith(".m3u8")) return // بث مجزّأ؛ ما ينحفظ كملف واحد
        val fromLabel = Regex("(\\d{3,4})").find(label)?.value
        val q = fromLabel ?: Regex("(2160|1440|1080|720|576|480|360|240)p?").find(p)?.groupValues?.get(1)
        val name = if (q != null) "${q}p" else label.ifBlank { "" }
        if (map.containsKey(u) && (map[u]!!.isNotBlank() || name.isBlank())) return
        map[u] = name
    }

    private fun addSub(map: MutableMap<String, String>, u: String, label: String) {
        if (!u.startsWith("http") || map.containsKey(u)) return
        val name = label.ifBlank {
            val p = u.substringBefore('?').lowercase()
            when {
                Regex("(^|[^a-z])(ar|ara|arabic)([^a-z]|$)").containsMatchIn(p) -> "عربي"
                Regex("(^|[^a-z])(en|eng|english)([^a-z]|$)").containsMatchIn(p) -> "إنجليزي"
                else -> "ترجمة ${map.size + 1}"
            }
        }
        map[u] = name
    }

    // ---------- النافذة الاحترافية ----------
    private class VInfo(val url: String, var quality: String) {
        var ext = "MP4"; var size = -1L; var w = 0; var h = 0; var done = false
    }

    private var subFormat = "SRT"

    /** حلقات الموسم: (رقم الفيديو، الموسم، الحلقة) */
    private var seasonEps: List<Triple<String, Int, Int>> = emptyList()

    private fun buildDialog(videos: Map<String, String>, subs: List<Sub>) {
        val dp = act.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val cyan = Color.parseColor("#22E4FF"); val pink = Color.parseColor("#FF2BD6")
        val muted = Color.parseColor("#A9A4C6")

        // الترجمة العربية أولاً
        val ordered = subs.sortedBy { if (it.label.contains("عرب") || it.label.lowercase().startsWith("ar")) 0 else 1 }
        val arabic = ordered.firstOrNull()
        val infos = videos.entries.mapIndexed { i, (u, q) -> VInfo(u, q.ifBlank { "جودة ${i + 1}" }).also { it.ext = ext(u, "mp4").uppercase() } }

        val root = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(px(18), px(6), px(18), px(10)); layoutDirection = View.LAYOUT_DIRECTION_RTL }
        val scroll = ScrollView(act).apply { addView(root) }

        fun section(t: String) = TextView(act).apply {
            text = t; setTextColor(cyan); textSize = 14f; setTypeface(typeface, Typeface.BOLD)
            setPadding(0, px(14), 0, px(6)); setShadowLayer(10f, 0f, 0f, cyan)
        }
        fun card() = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(14), px(12), px(14), px(12))
            background = GradientDrawable().apply { setColor(Color.parseColor("#0E0C1A")); cornerRadius = 14 * dp; setStroke(px(1), Color.parseColor("#2A2540")) }
            isClickable = true; isFocusable = true
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(8) }
        }

        // خيارات الترجمة
        val withSub = CheckBox(act).apply {
            text = if (arabic != null) "مع ترجمة ${arabic.label} (نفس اسم الفيلم)" else "لا توجد ترجمة لهذا الفيلم"
            isChecked = arabic != null; isEnabled = arabic != null
            setTextColor(Color.WHITE); textSize = 15f
            buttonTintList = android.content.res.ColorStateList.valueOf(pink)
        }
        val chips = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, px(4), 0, px(4)) }
        val chipViews = ArrayList<TextView>()
        fun paintChips() = chipViews.forEach { c ->
            val on = c.text == subFormat
            c.setTextColor(if (on) Color.WHITE else muted)
            c.background = GradientDrawable().apply {
                cornerRadius = 18 * dp
                if (on) { colors = intArrayOf(pink, Color.parseColor("#A23BFF")); orientation = GradientDrawable.Orientation.LEFT_RIGHT }
                else { setColor(Color.parseColor("#12101F")); setStroke(px(1), Color.parseColor("#2A2540")) }
            }
        }
        listOf("SRT", "VTT", "ASS").forEach { f ->
            val c = TextView(act).apply {
                text = f; textSize = 14f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
                setPadding(px(18), px(7), px(18), px(7))
                setOnClickListener { subFormat = f; paintChips() }
            }
            chipViews += c
            chips.addView(c, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(8) })
        }
        paintChips()

        lateinit var dialog: AlertDialog
        val videoBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }

        fun detail(v: VInfo): String {
            if (!v.done) return "${v.ext}  •  جارِ فحص الحجم والدقة…"
            val parts = arrayListOf(v.ext)
            if (v.w > 0 && v.h > 0) parts += "${v.w}×${v.h}"
            if (v.size > 0) parts += size(v.size)
            return parts.joinToString("  •  ")
        }
        fun renderVideos() {
            videoBox.removeAllViews()
            fun rank(v: VInfo) = if (v.h > 0) min(v.w, v.h) else (Regex("(\\d{3,4})").find(v.quality)?.value?.toIntOrNull() ?: 0)
            val sorted = infos.sortedByDescending { rank(it) }
            sorted.forEach { v ->
                val c = card()
                c.addView(TextView(act).apply {
                    text = "تحميل الفيلم — ${v.quality}"; setTextColor(Color.WHITE); textSize = 16f; setTypeface(typeface, Typeface.BOLD)
                })
                c.addView(TextView(act).apply { text = "\u200F" + detail(v); setTextColor(muted); textSize = 13f; setPadding(0, px(3), 0, 0) })
                c.setOnClickListener {
                    // اسم الفيلم فقط، والترجمة بنفس الاسم بالضبط
                    val base = title()
                    val vid = downloadFile(v.url, "$base.${v.ext.lowercase()}")
                    if (withSub.isChecked && arabic != null) downloadSub(arabic.url, subFormat, base, true, vid)
                    dialog.dismiss()
                }
                videoBox.addView(c)
            }
        }

        if (infos.isNotEmpty()) {
            root.addView(section("الفيلم"))
            root.addView(videoBox)
            renderVideos()
        }
        // ---------- تحميل الموسم كامل ----------
        if (seasonEps.size > 1) {
            val s = seasonEps.first().second
            root.addView(section("الموسم $s كامل"))
            val qualities = listOf("أعلى جودة", "1080p", "720p", "480p")
            var qIdx = 0
            val qRow = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
            val qViews = ArrayList<TextView>()
            fun paintQ() = qViews.forEachIndexed { i, v ->
                val on = i == qIdx
                v.setTextColor(if (on) Color.WHITE else muted)
                v.background = GradientDrawable().apply { cornerRadius = 18 * dp
                    if (on) { colors = intArrayOf(cyan, Color.parseColor("#2A7BFF")); orientation = GradientDrawable.Orientation.LEFT_RIGHT }
                    else { setColor(Color.parseColor("#12101F")); setStroke(px(1), Color.parseColor("#2A2540")) } }
            }
            qualities.forEachIndexed { i, q ->
                val v = TextView(act).apply { text = q; textSize = 13f; setPadding(px(12), px(6), px(12), px(6)); setOnClickListener { qIdx = i; paintQ() } }
                qViews += v; qRow.addView(v, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(6) })
            }
            paintQ()
            root.addView(qRow)
            val sc = card()
            sc.background = GradientDrawable().apply { setColor(Color.parseColor("#0E0C1A")); cornerRadius = 14 * dp; setStroke(px(2), cyan) }
            sc.addView(TextView(act).apply { text = "تحميل الموسم $s كامل — ${seasonEps.size} حلقة"; setTextColor(Color.WHITE); textSize = 16f; setTypeface(typeface, Typeface.BOLD) })
            sc.addView(TextView(act).apply { text = "كل حلقة ويّا ترجمتها العربية بنفس الاسم • تحميلين بنفس الوقت والباقي بالدور"; setTextColor(muted); textSize = 12f })
            sc.setOnClickListener {
                downloadSeason(seasonEps.map { it.first to it.third }, s, qualities[qIdx], withSub.isChecked || arabic == null)
                dialog.dismiss()
            }
            root.addView(sc, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(8); bottomMargin = px(8) })
        }

        if (ordered.isNotEmpty()) {
            root.addView(withSub)
            root.addView(section("صيغة الترجمة"))
            root.addView(chips)
            root.addView(section("الترجمة فقط"))
            ordered.forEach { sb ->
                val c = card()
                c.addView(TextView(act).apply { text = "ترجمة ${sb.label}"; setTextColor(Color.WHITE); textSize = 15f; setTypeface(typeface, Typeface.BOLD) })
                c.addView(TextView(act).apply { text = "تنحفظ بالصيغة المختارة أعلاه"; setTextColor(muted); textSize = 12f })
                c.setOnClickListener { downloadSub(sb.url, subFormat, title(), true); dialog.dismiss() }
                root.addView(c)
            }
        }
        if (infos.isEmpty() && ordered.isEmpty()) {
            root.addView(TextView(act).apply {
                text = "شغّل الفيلم أولاً لثواني، بعدين اضغط تحميل حتى نلقى روابط الفيديو والترجمة."
                setTextColor(Color.WHITE); textSize = 15f; setPadding(0, px(10), 0, px(10))
            })
        }

        root.addView(TextView(act).apply {
            text = "نسخ تقرير التشخيص"
            setTextColor(Color.parseColor("#8C88A8")); textSize = 13f; gravity = Gravity.CENTER
            setPadding(0, px(14), 0, px(4))
            paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
            setOnClickListener { copyDiagWithFails() }
        })
        dialog = AlertDialog.Builder(act, R.style.Theme_CNMovie_Dialog)
            .setTitle("تحميل")
            .setView(scroll)
            .setNegativeButton(R.string.close, null)
            .setNeutralButton("مجلد التحميلات") { _, _ ->
                try { act.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)) } catch (_: Exception) { }
            }
            .show()
        dialog.window?.decorView?.setBackgroundColor(Color.parseColor("#12101F"))

        // فحص الحجم والدقة بالخلفية
        infos.forEach { v ->
            Thread {
                try { probe(v) } catch (_: Throwable) { v.done = true }
                act.runOnUiThread {
                    try { if (dialog.isShowing) renderVideos() } catch (e: Throwable) { CrashLog.save(act, e) }
                }
            }.start()
        }
    }

    private fun probe(v: VInfo) {
        val headers = HashMap<String, String>().apply {
            CookieManager.getInstance().getCookie(v.url)?.let { put("Cookie", it) }
            put("User-Agent", ua)
            lastReferer?.let { put("Referer", it) }
        }
        try {
            val c = URL(v.url).openConnection() as HttpURLConnection
            c.requestMethod = "GET"; c.connectTimeout = 8000; c.readTimeout = 8000
            headers.forEach { (k, x) -> c.setRequestProperty(k, x) }
            c.setRequestProperty("Range", "bytes=0-0")
            val cr = c.getHeaderField("Content-Range")
            val code = c.responseCode
            v.size = cr?.substringAfter('/')?.toLongOrNull() ?: c.getHeaderField("Content-Length")?.toLongOrNull() ?: -1
            log("PROBE $code size=${v.size} ${v.url}".take(240))
            c.disconnect()
        } catch (e: Exception) { log("PROBE ERR ${e.javaClass.simpleName}: ${e.message} ${v.url}".take(260)) }
        try {
            mp4Dims(v.url, headers)?.let { (w, h) ->
                v.w = w; v.h = h
                if (v.quality.startsWith("جودة")) v.quality = "${std(min(w, h))}p"
            }
        } catch (e: Throwable) { log("DIMS ERR ${e.javaClass.simpleName}: ${e.message}") }
        v.done = true
    }

    // ---------- قراءة دقة MP4 بدون مكتبات: نمشي على صناديق الملف لحد moov ونقرأ tkhd ----------
    private fun rangeGet(url: String, headers: Map<String, String>, start: Long, len: Int): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 10000
        headers.forEach { (k, x) -> c.setRequestProperty(k, x) }
        c.setRequestProperty("Range", "bytes=$start-${start + len - 1}")
        try {
            if (c.responseCode != 206 && start > 0) return ByteArray(0)
            val out = java.io.ByteArrayOutputStream()
            c.inputStream.use { inp ->
                val buf = ByteArray(16384)
                while (out.size() < len) {
                    val n = inp.read(buf, 0, minOf(buf.size, len - out.size()))
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
            return out.toByteArray()
        } finally { c.disconnect() }
    }

    private fun u32(b: ByteArray, i: Int): Long =
        ((b[i].toLong() and 0xFF) shl 24) or ((b[i + 1].toLong() and 0xFF) shl 16) or ((b[i + 2].toLong() and 0xFF) shl 8) or (b[i + 3].toLong() and 0xFF)

    private fun mp4Dims(url: String, headers: Map<String, String>): Pair<Int, Int>? {
        var off = 0L
        repeat(12) {
            val hdr = rangeGet(url, headers, off, 16)
            if (hdr.size < 8) return null
            var size = u32(hdr, 0)
            val type = String(hdr, 4, 4, Charsets.ISO_8859_1)
            if (size == 1L && hdr.size >= 16) size = (u32(hdr, 8) shl 32) or u32(hdr, 12)
            if (size < 8) return null
            if (type == "moov") {
                val data = rangeGet(url, headers, off, minOf(size, 262144L).toInt())
                var i = 4
                while (i + 4 <= data.size) {
                    if (data[i] == 't'.code.toByte() && data[i + 1] == 'k'.code.toByte() && data[i + 2] == 'h'.code.toByte() && data[i + 3] == 'd'.code.toByte()) {
                        val end = i - 4 + u32(data, i - 4).toInt()
                        if (end in (i + 8)..data.size) {
                            val w = (u32(data, end - 8) ushr 16).toInt()
                            val h = (u32(data, end - 4) ushr 16).toInt()
                            if (w > 0 && h > 0) return w to h
                        }
                    }
                    i++
                }
                return null
            }
            if (type !in listOf("ftyp", "free", "skip", "mdat", "wide", "uuid", "pdin", "styp", "sidx", "moof")) return null
            off += size
        }
        return null
    }

    private fun std(h: Int) = listOf(2160, 1440, 1080, 720, 576, 480, 360, 240).firstOrNull { h >= it * 0.85 } ?: h

    private fun size(b: Long): String = when {
        b >= 1L shl 30 -> String.format("%.2f GB", b / 1073741824.0)
        b >= 1L shl 20 -> String.format("%.0f MB", b / 1048576.0)
        else -> String.format("%.0f KB", b / 1024.0)
    }

    // ---------- تحميل الملفات ----------
    private fun downloadFile(url: String, name: String, quiet: Boolean = false): String? {
        return try {
            val clean = safe(name)
            val t = DownloadService.enqueue(act, url, clean, CookieManager.getInstance().getCookie(url) ?: "", ua, web.url ?: "", cachedPoster)
            if (Build.VERSION.SDK_INT >= 33 && androidx.core.content.ContextCompat.checkSelfPermission(act, android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                androidx.core.app.ActivityCompat.requestPermissions(act, arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 41)
            if (!quiet) toast(if (Prefs.get(act, Prefs.WIFI_ONLY, false)) "انضاف للتحميلات (واي فاي فقط): $clean" else "بدأ التحميل: $clean")
            t.id
        } catch (e: Exception) {
            log("DL ERR ${e.message}")
            toast("تعذّر التحميل")
            null
        }
    }

    private fun downloadSub(url: String, format: String, base: String, arabicHint: Boolean? = null, videoId: String? = null) {
        toast("جارِ تجهيز الترجمة…")
        val id = "s" + System.nanoTime()
        val wantAr = arabicHint ?: base.contains("عربي")
        // 1) تحميل مباشر من السيرفر (الأسرع، وما يتأثر بقيود المتصفح)
        Thread {
            try {
                val cues = parse(decode(fetch(url)))
                if (cues.isNotEmpty() && (!wantAr || hasArabic(cues))) {
                    log("SUB ok direct cues=${cues.size}")
                    writeSub(cues, format, base, videoId)
                    return@Thread
                }
                log("SUB direct not usable cues=${cues.size} arabic=${hasArabic(cues)}")
            } catch (e: Throwable) { log("SUB direct ${e.javaClass.simpleName}: ${e.message}") }
            // 2) احتياط: عن طريق الصفحة (الملف اللي نزّله المشغّل أو النص المعروض)
            act.runOnUiThread {
                synchronized(pending) { pending[id] = PendingSub(url, format, base, wantAr, videoId) }
                val q = org.json.JSONObject.quote(url)
                web.evaluateJavascript("window.CNSub ? (CNSub('$id', $q, $wantAr), 'ok') : 'no'") { r ->
                    if (!r.contains("ok")) onSubResult(id, "error", "no CNSub")
                }
                web.postDelayed({ if (synchronized(pending) { pending.containsKey(id) }) onSubResult(id, "error", "timeout") }, 12000)
            }
        }.start()
    }

    private var lastReferer: String? = null

    private fun fetch(url: String, timeout: Int = 15000): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = timeout; c.readTimeout = timeout + 5000
        lastReferer?.let { c.setRequestProperty("Referer", it) }
        CookieManager.getInstance().getCookie(url)?.let { c.setRequestProperty("Cookie", it) }
        c.setRequestProperty("User-Agent", ua)
        return c.inputStream.use { it.readBytes() }.also { c.disconnect() }
    }

    private fun save(name: String, data: ByteArray) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // إذا موجود بنفس الاسم نكتب فوقه (حتى ما يصير «(1)» ويختلف الاسم عن الفيلم)
            val col = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val existing = act.contentResolver.query(col, arrayOf(MediaStore.Downloads._ID),
                "${MediaStore.Downloads.DISPLAY_NAME}=? AND ${MediaStore.Downloads.RELATIVE_PATH} LIKE ?", arrayOf(name, "%CN.MOVIE%"), null)?.use { c ->
                if (c.moveToFirst()) android.content.ContentUris.withAppendedId(col, c.getLong(0)) else null }
            if (existing != null) {
                act.contentResolver.openOutputStream(existing, "wt")!!.use { it.write(data) }
                return
            }
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                // نوع عام حتى أندرويد ما يضيف .txt لآخر الاسم
                put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/CN.MOVIE")
            }
            val uri = act.contentResolver.insert(col, values) ?: error("no uri")
            act.contentResolver.openOutputStream(uri)!!.use { it.write(data) }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "CN.MOVIE")
            dir.mkdirs()
            File(dir, name).writeBytes(data)
        }
    }

    // ---------- أدوات ----------
    private fun title(): String {
        if (!bad(cachedTitle)) return cachedTitle
        val t = clean(web.title ?: "")
        return if (bad(t)) "CN.MOVIE ${java.text.SimpleDateFormat("yyyy-MM-dd HH-mm", java.util.Locale.US).format(java.util.Date())}" else t
    }

    /** تحميلات زر الموقع نفسه: نسمّيها باسم الفيلم بدل video */
    fun siteDownload(url: String, contentDisposition: String?, mime: String?) {
        loadTitle {
            val guess = android.webkit.URLUtil.guessFileName(url, contentDisposition, mime)
            val ext = guess.substringAfterLast('.', "mp4")
            downloadFile(url, "${title()}.$ext")
        }
    }

    private fun ext(u: String, def: String): String {
        val e = u.substringBefore('?').substringAfterLast('.', "").lowercase()
        return if (e.length in 2..4) e else def
    }

    private fun safe(n: String) = n.replace(Regex("[\\\\/:*?\"<>|]"), " ").replace(Regex("\\s+"), " ").trim().take(120)

    private fun toast(s: String) = Toast.makeText(act, s, Toast.LENGTH_LONG).show()

    companion object {
        val VIDEO_EXT = listOf(".mp4", ".mkv", ".webm", ".m4v", ".mov", ".m3u8")
        val SUB_EXT = listOf(".vtt", ".srt", ".ass", ".ssa")

        // يجمع روابط الفيديو والترجمة من الصفحة (وداخل iframe من نفس الموقع)
        private const val TITLE_JS = "(function(){var M=window.__cnMedia||{};var og=document.querySelector('meta[property=\\\"og:title\\\"]');" +
            "var h='';var hs=document.querySelectorAll('h1,h2,h3,[class*=title]');for(var i=0;i<hs.length;i++){var e=hs[i];if(!e.getClientRects().length)continue;" +
            "var t=(e.innerText||'').replace(/\\s+/g,' ').trim();if(t.length>1&&t.length<90&&t!=='سينمانا'&&t.indexOf('CN.MOVIE')<0&&!/الإصدارات|رحلة داخل|أضيف مؤخر|المزيد/.test(t)){h=t;break}}" +
            "return JSON.stringify({m:M.meta||null,og:og?og.content:'',h:h,d:document.title});})()"
        private const val SCAN_JS = "(function(){var V=[],S=[];function w(d){try{" +
            "d.querySelectorAll('video').forEach(function(v){if(v.currentSrc)V.push({src:v.currentSrc,label:v.videoHeight?v.videoHeight+'p':''});if(v.src)V.push({src:v.src,label:''});" +
            "v.querySelectorAll('source').forEach(function(s){V.push({src:s.src,label:s.getAttribute('label')||s.getAttribute('size')||s.getAttribute('res')||s.getAttribute('title')||''})});" +
            "v.querySelectorAll('track').forEach(function(t){if(t.src)S.push({src:t.src,label:t.label||t.srclang||''})})});" +
            "d.querySelectorAll('a[href]').forEach(function(a){var h=a.href.split('?')[0].toLowerCase();" +
            "if(/\\.(mp4|mkv|webm)$/.test(h))V.push({src:a.href,label:(a.innerText||'').trim().slice(0,20)});if(/\\.(vtt|srt|ass|ssa)$/.test(h))S.push({src:a.href,label:(a.innerText||'').trim().slice(0,20)})});" +
            "d.querySelectorAll('iframe').forEach(function(f){try{w(f.contentDocument)}catch(e){}})}catch(e){}}" +
            "w(document);var M=window.__cnMedia||{v:{},s:{},log:[]};for(var k in M.v)V.push({src:k,label:M.v[k]});for(var k2 in M.s)S.push({src:k2,label:M.s[k2]});" +
            "return JSON.stringify({v:V.filter(function(x){return x.src&&x.src.indexOf('blob:')!==0}),s:S,log:M.log,hook:!!window.__cnHook});})()"
    }
}
