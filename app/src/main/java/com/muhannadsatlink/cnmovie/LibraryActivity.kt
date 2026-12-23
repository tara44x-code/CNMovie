package com.muhannadsatlink.cnmovie

// CN.MOVIE — مكتبة المحمّلات: بوسترات، والمسلسلات مجمّعة بالمواسم
// تطوير: مهند سات لنك

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class LibraryActivity : AppCompatActivity() {

    private val dp by lazy { resources.displayMetrics.density }
    private fun px(v: Int) = (v * dp).toInt()
    private val cyan = Color.parseColor("#22E4FF")
    private val pink = Color.parseColor("#FF2BD6")
    private val muted = Color.parseColor("#A9A4C6")
    private val epRx = Regex("^(.*?)[ ._-]+S(\\d{1,2})E(\\d{1,3})", RegexOption.IGNORE_CASE)

    private lateinit var body: LinearLayout
    private val handler = Handler(Looper.getMainLooper())
    private var sig = ""
    private val pool = Executors.newFixedThreadPool(3)
    private val mem = HashMap<String, Bitmap>()

    private val pickVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val name = try {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null }
        } catch (_: Throwable) { null } ?: "فيديو"
        PlayerActivity.start(this, uri, null, null, name)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#07060F")
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#07060F")); layoutDirection = View.LAYOUT_DIRECTION_RTL }

        // الشريط العلوي
        val top = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(px(8), 0, px(14), 0)
            setBackgroundResource(R.drawable.topbar_bg)
        }
        top.addView(android.widget.ImageButton(this).apply {
            setImageResource(androidx.appcompat.R.drawable.abc_ic_ab_back_material); setColorFilter(Color.WHITE); background = null
            contentDescription = "رجوع"; scaleX = -1f; setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(px(48), px(48)))
        top.addView(TextView(this).apply {
            text = "مكتبة التحميلات"; setTextColor(Color.WHITE); textSize = 20f; setTypeface(typeface, Typeface.BOLD)
            setShadowLayer(14f, 0f, 0f, cyan)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(top, LinearLayout.LayoutParams(-1, px(60)))

        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(14), px(10), px(14), px(24)) }
        root.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        render()
    }

    override fun onResume() {
        super.onResume()
        sig = ""; render()
        handler.post(tick)
    }

    override fun onPause() { super.onPause(); handler.removeCallbacks(tick) }
    override fun onDestroy() { super.onDestroy(); pool.shutdownNow() }

    private val tick = object : Runnable {
        override fun run() { try { render() } catch (_: Throwable) { }; handler.postDelayed(this, 1000) }
    }

    // ---------- الرسم ----------
    private fun render() {
        val tasks = DlStore.all(this)
        val now = tasks.joinToString("|") { "${it.id}${it.status}${it.done / (1024 * 1024)}" }
        if (now == sig) return
        sig = now
        body.removeAllViews()

        body.addView(button("▶  فتح فيديو من الجهاز بمشغّل CN") { pickVideo.launch(arrayOf("video/*")) })

        val active = tasks.filter { it.status != "done" }
        val done = tasks.filter { it.status == "done" && it.uri.isNotEmpty() }
        if (active.isNotEmpty()) {
            body.addView(section("جارِ التحميل (${active.size})"))
            active.forEach { body.addView(progressRow(it)) }
        }

        val (eps, movies) = done.partition { epRx.containsMatchIn(it.name) }
        if (movies.isNotEmpty()) {
            body.addView(section("الأفلام"))
            body.addView(grid(movies.map { t -> Card(t.name.substringBeforeLast('.'), "", t.poster) { play(t) } .also { it.long = { options(t) } } }))
        }
        if (eps.isNotEmpty()) {
            body.addView(section("المسلسلات"))
            val groups = eps.groupBy { epRx.find(it.name)!!.groupValues[1].trim() }
            body.addView(grid(groups.map { (name, list) ->
                Card(name, "${list.size} حلقة", list.firstOrNull { it.poster.isNotEmpty() }?.poster ?: "") { openSeries(name, list) }
            }))
        }
        if (tasks.isEmpty()) body.addView(TextView(this).apply {
            text = "ماكو تحميلات بعد.\nافتح فيلم، شغّله كم ثانية، واضغط زر التحميل."
            setTextColor(muted); textSize = 15f; gravity = Gravity.CENTER; setPadding(0, px(40), 0, 0)
        })
    }

    private class Card(val title: String, val sub: String, val poster: String, val click: () -> Unit) { var long: (() -> Unit)? = null }

    private fun grid(cards: List<Card>): View {
        val cols = if (resources.configuration.screenWidthDp >= 600) 5 else 3
        val g = GridLayout(this).apply { columnCount = cols; layoutDirection = View.LAYOUT_DIRECTION_RTL }
        val w = (resources.displayMetrics.widthPixels - px(28) - px(8) * cols) / cols
        cards.forEach { c ->
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setOnClickListener { c.click() }
                c.long?.let { l -> setOnLongClickListener { l(); true } }
            }
            val frame = FrameLayout(this).apply {
                background = GradientDrawable().apply { setColor(Color.parseColor("#12101F")); cornerRadius = 12 * dp; setStroke(px(1), Color.parseColor("#2A2540")) }
                clipToOutline = true
                outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            }
            val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
            frame.addView(TextView(this).apply {
                text = c.title.take(2).uppercase(); setTextColor(Color.parseColor("#3A3552")); textSize = 30f; gravity = Gravity.CENTER
                setTypeface(typeface, Typeface.BOLD)
            }, FrameLayout.LayoutParams(-1, -1))
            frame.addView(img, FrameLayout.LayoutParams(-1, -1))
            loadPoster(c.poster, img)
            box.addView(frame, LinearLayout.LayoutParams(w, (w * 1.45).toInt()))
            box.addView(TextView(this).apply {
                text = c.title; setTextColor(Color.WHITE); textSize = 13f; maxLines = 2; setTypeface(typeface, Typeface.BOLD)
                ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, px(5), 0, 0)
            }, LinearLayout.LayoutParams(w, -2))
            if (c.sub.isNotEmpty()) box.addView(TextView(this).apply { text = c.sub; setTextColor(cyan); textSize = 12f })
            g.addView(box, GridLayout.LayoutParams().apply { width = w; setMargins(px(4), px(4), px(4), px(12)) })
        }
        return g
    }

    private fun openSeries(name: String, list: List<DlTask>) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(16), px(6), px(16), px(6)); layoutDirection = View.LAYOUT_DIRECTION_RTL }
        lateinit var d: AlertDialog
        list.map { it to epRx.find(it.name)!! }
            .sortedWith(compareBy({ it.second.groupValues[2].toInt() }, { it.second.groupValues[3].toInt() }))
            .groupBy { it.second.groupValues[2].toInt() }
            .forEach { (season, items) ->
                box.addView(section("الموسم $season"))
                items.forEach { (t, m) ->
                    box.addView(TextView(this).apply {
                        text = "▶  الحلقة ${m.groupValues[3].toInt()}"
                        setTextColor(Color.WHITE); textSize = 16f; setPadding(px(12), px(12), px(12), px(12))
                        background = GradientDrawable().apply { setColor(Color.parseColor("#0E0C1A")); cornerRadius = 12 * dp; setStroke(px(1), Color.parseColor("#2A2540")) }
                        setOnClickListener { d.dismiss(); play(t) }
                        setOnLongClickListener { options(t); true }
                    }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(6) })
                }
            }
        d = AlertDialog.Builder(this, R.style.Theme_CNMovie_Dialog).setTitle(name)
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton(R.string.close, null).show()
        d.window?.decorView?.setBackgroundColor(Color.parseColor("#12101F"))
    }

    private fun play(t: DlTask) {
        val sub = SubFinder.find(this, t.name)
        PlayerActivity.start(this, Uri.parse(t.uri), sub?.first, sub?.second, t.name)
    }

    private fun options(t: DlTask) {
        AlertDialog.Builder(this, R.style.Theme_CNMovie_Dialog).setTitle(t.name)
            .setItems(arrayOf("تشغيل بتطبيق آخر", "حذف الملف")) { _, w ->
                if (w == 0) try {
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(t.uri), "video/*")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "تشغيل بواسطة"))
                } catch (_: Throwable) { Toast.makeText(this, "ما لگينا تطبيق يفتح الملف", Toast.LENGTH_SHORT).show() }
                else { DownloadService.send(this, DownloadService.CANCEL, t.id); handler.postDelayed({ sig = ""; render() }, 600) }
            }.show()
    }

    private fun progressRow(t: DlTask): View {
        val pct = if (t.total > 0) (t.done * 100 / t.total).toInt() else 0
        val sz = DownloadService.formatSize(t.done) + " / " + (if (t.total > 0) DownloadService.formatSize(t.total) else "؟")
        val status = when (t.status) {
            "running" -> "جارِ التحميل $pct% • $sz • اضغط للإيقاف"
            "paused" -> "متوقف $pct% • $sz • اضغط للاستئناف"
            "queued" -> "بالدور… • اضغط للاستئناف"
            "wifi" -> "بالانتظار للواي فاي • اضغط للاستئناف"
            else -> "فشل • اضغط للاستئناف"
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(px(14), px(10), px(14), px(10))
            background = GradientDrawable().apply { setColor(Color.parseColor("#0E0C1A")); cornerRadius = 14 * dp
                setStroke(px(1), if (t.status == "running") cyan else Color.parseColor("#2A2540")) }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(8) }
            addView(TextView(this@LibraryActivity).apply { text = t.name; setTextColor(Color.WHITE); textSize = 15f; setTypeface(typeface, Typeface.BOLD) })
            addView(TextView(this@LibraryActivity).apply { text = "\u200F$status"; setTextColor(if (t.status == "failed") Color.parseColor("#FF7B93") else muted); textSize = 13f })
            addView(ProgressBar(this@LibraryActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100; progress = pct; progressDrawable = getDrawable(R.drawable.neon_progress)
            }, LinearLayout.LayoutParams(-1, px(5)).apply { topMargin = px(6) })
            setOnClickListener {
                if (t.status == "running") DownloadService.send(this@LibraryActivity, DownloadService.PAUSE, t.id)
                else DownloadService.send(this@LibraryActivity, DownloadService.START, t.id)
                handler.postDelayed({ sig = ""; render() }, 500)
            }
            setOnLongClickListener {
                AlertDialog.Builder(this@LibraryActivity, R.style.Theme_CNMovie_Dialog).setTitle(t.name)
                    .setItems(arrayOf("إلغاء وحذف")) { _, _ -> DownloadService.send(this@LibraryActivity, DownloadService.CANCEL, t.id); handler.postDelayed({ sig = ""; render() }, 600) }
                    .show(); true
            }
        }
    }

    private fun section(t: String) = TextView(this).apply {
        text = t; setTextColor(cyan); textSize = 16f; setTypeface(typeface, Typeface.BOLD)
        setShadowLayer(10f, 0f, 0f, cyan); setPadding(px(4), px(16), px(4), px(8))
    }

    private fun button(t: String, click: () -> Unit) = TextView(this).apply {
        text = t; setTextColor(Color.WHITE); textSize = 15f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
        setPadding(px(12), px(12), px(12), px(12))
        background = GradientDrawable().apply { cornerRadius = 14 * dp; colors = intArrayOf(pink, Color.parseColor("#A23BFF")); orientation = GradientDrawable.Orientation.LEFT_RIGHT }
        setOnClickListener { click() }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(6) }
    }

    // ---------- البوسترات (مع تخزين مؤقت) ----------
    private fun loadPoster(url: String, iv: ImageView) {
        if (!url.startsWith("http")) return
        mem[url]?.let { iv.setImageBitmap(it); return }
        iv.tag = url
        pool.execute {
            try {
                val f = File(cacheDir, "posters/" + url.hashCode().toString(16) + ".jpg").apply { parentFile?.mkdirs() }
                if (!f.exists()) {
                    val c = URL(url).openConnection() as HttpURLConnection
                    c.connectTimeout = 8000; c.readTimeout = 10000
                    c.inputStream.use { inp -> f.outputStream().use { inp.copyTo(it) } }
                    c.disconnect()
                }
                val o = BitmapFactory.Options().apply { inSampleSize = 2 }
                val b = BitmapFactory.decodeFile(f.absolutePath, o) ?: return@execute
                runOnUiThread { mem[url] = b; if (iv.tag == url) iv.setImageBitmap(b) }
            } catch (_: Throwable) { }
        }
    }
}
