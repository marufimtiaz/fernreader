package spike.pdf

import android.app.Activity
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.ViewTreeObserver
import java.io.File

/**
 * SPIKE (C-118 engine choice). Driven by adb:
 *   am start -S -W -n spike.pdf/.MainActivity --es mode open|bench|view --es engine pdfium|platform --es file <name in files dir>
 * Results go to logcat (tag PDFSPIKE) and to <external files>/results.txt. Throwaway code.
 */
class MainActivity : Activity() {
    private val worker = HandlerThread("pdf", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val bg = Handler(worker.looper)
    private lateinit var view: PageView
    private var engine: Engine? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val created = SystemClock.uptimeMillis()
        view = PageView(this)
        setContentView(view)
        val mode = intent.getStringExtra("mode") ?: "view"
        val engineName = intent.getStringExtra("engine") ?: "pdfium"
        val file = File(getExternalFilesDir(null), intent.getStringExtra("file") ?: "moby-374.pdf")
        view.post {
            val w = view.width; val h = view.height
            bg.post {
                try {
                    when (mode) {
                        "open" -> openRun(engineName, file, w, h, created)
                        "bench" -> Bench(this::out).run(this, engineName, file, w, h)
                        else -> {
                            val e = Engines.open(this, engineName, file); engine = e
                            runOnUiThread { view.attach(e, bg, ::out) }
                        }
                    }
                } catch (t: Throwable) { out("ERROR ${t.stackTraceToString().take(600)}") }
            }
        }
    }

    /** Time to first page: library load, document open, first render, first frame with the page on screen. */
    private fun openRun(name: String, file: File, w: Int, h: Int, created: Long) {
        val procStart = Process.getStartUptimeMillis()
        val t0 = SystemClock.uptimeMillis()
        if (name == "pdfium") loadEngineLib() // the .so load, once per process (the app would do it ahead of time)
        val tOpen0 = SystemClock.uptimeMillis()
        val e = Engines.open(this, name, file); engine = e
        val tOpen = SystemClock.uptimeMillis()
        val (pw, ph) = e.pageSize(0)
        val dh = (w.toLong() * ph / pw).toInt()
        val bmp = Bitmap.createBitmap(w, dh, Bitmap.Config.ARGB_8888)
        e.render(0, bmp, 0, 0, w, dh)
        val tRender = SystemClock.uptimeMillis()
        runOnUiThread {
            view.viewTreeObserver.addOnDrawListener(object : ViewTreeObserver.OnDrawListener {
                var done = false
                override fun onDraw() {
                    if (done) return; done = true
                    view.post {
                        val tFrame = SystemClock.uptimeMillis()
                        out("OPEN engine=$name pages=${e.pageCount} libload=${tOpen0 - t0}ms open=${tOpen - tOpen0}ms render0=${tRender - tOpen}ms toFrame=${tFrame - tOpen0}ms sinceActivityCreate=${tFrame - created}ms sinceProcStart=${tFrame - procStart}ms")
                    }
                }
            })
            view.showStatic(bmp)
        }
    }

    fun out(s: String) {
        Log.i("PDFSPIKE", s)
        runCatching { File(getExternalFilesDir(null), "results.txt").appendText(s + "\n") }
    }

    override fun onDestroy() { bg.post { engine?.close(); worker.quitSafely() }; super.onDestroy() }
}

/** In-process measurements of one engine over one file. */
class Bench(private val out: (String) -> Unit) {
    private fun ms(t0: Long) = (System.nanoTime() - t0) / 1e6
    private fun stats(xs: List<Double>): String {
        val s = xs.sorted()
        return "median=%.1f p90=%.1f max=%.1f n=%d".format(s[s.size / 2], s[(s.size * 9 / 10).coerceAtMost(s.size - 1)], s.last(), s.size)
    }
    private fun nativeMb() = Debug.getNativeHeapAllocatedSize() / 1048576.0
    private fun pssMb() = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }.totalPss / 1024.0

    fun run(a: Activity, name: String, file: File, w: Int, h: Int) {
        out("BENCH engine=$name file=${file.name} view=${w}x$h sdk=${android.os.Build.VERSION.SDK_INT}")
        val n0 = nativeMb(); val p0 = pssMb()
        // Library load (first touch) + first open
        var t = System.nanoTime()
        var e = Engines.open(a, name, file)
        out("first open (incl. lib load) %.1f ms".format(ms(t)))
        e.close()
        val opens = (1..5).map { t = System.nanoTime(); Engines.open(a, name, file).also { it.pageCount }.close(); ms(t) }
        out("open doc: ${stats(opens)}")
        e = Engines.open(a, name, file)
        val pages = e.pageCount
        val (pw, ph) = e.pageSize(0)
        val dh = (w.toLong() * ph / pw).toInt()
        out("pages=$pages pageSize=${pw}x$ph pt, screen fit ${w}x$dh px; ${e.meta()}; outline=${e.outlineCount()}")
        // First render of page 0 after open
        val bmp = Bitmap.createBitmap(w, dh, Bitmap.Config.ARGB_8888)
        t = System.nanoTime(); e.render(0, bmp, 0, 0, w, dh); out("first render p0 %.1f ms".format(ms(t)))
        // Screen-resolution renders of 40 fresh pages (each page first time), then re-render (page already parsed)
        val first = (1..40).map { i -> t = System.nanoTime(); e.render(i, bmp, 0, 0, w, dh); ms(t) }
        out("render screen fit, fresh pages 1-40: ${stats(first)}")
        val again = (1..40).map { i -> t = System.nanoTime(); e.render(40, bmp, 0, 0, w, dh); ms(t) }
        out("render screen fit, same page again: ${stats(again)}")
        val mid = (pages / 2 until pages / 2 + 20).map { i -> t = System.nanoTime(); e.render(i, bmp, 0, 0, w, dh); ms(t) }
        out("render screen fit, fresh middle pages: ${stats(mid)}")
        out("mem after renders: native=%.1f MB (+%.1f) pss=%.1f MB (+%.1f)".format(nativeMb(), nativeMb() - n0, pssMb(), pssMb() - p0))
        // Zoom: full-page bitmaps vs a screen-sized tile of the zoomed page
        for (z in listOf(2, 3)) {
            val zw = w * z; val zh = dh * z
            val full = runCatching {
                val big = Bitmap.createBitmap(zw, zh, Bitmap.Config.ARGB_8888)
                val ts = (0..4).map { t = System.nanoTime(); e.render(10, big, 0, 0, zw, zh); ms(t) }
                big.recycle(); ts
            }
            out("zoom ${z}x full page ${zw}x$zh (%.0f MB): %s".format(zw.toLong() * zh * 4 / 1048576.0, full.map { stats(it) }.getOrElse { "FAILED $it" }))
            val tile = Bitmap.createBitmap(w, h.coerceAtMost(zh), Bitmap.Config.ARGB_8888)
            val ts = (0..4).map { k -> t = System.nanoTime(); e.render(10 + k, tile, (zw - w) / 2, (zh - tile.height) / 2, zw, zh); ms(t) }
            out("zoom ${z}x viewport tile ${tile.width}x${tile.height}: ${stats(ts)}")
            tile.recycle()
        }
        // Text extraction over the whole book
        t = System.nanoTime()
        val texts = (0 until pages).map { e.text(it) }
        val textMs = ms(t)
        if (texts.first() == null) out("text: not supported") else {
            out("text all pages: %.0f ms, %d chars".format(textMs, texts.sumOf { it!!.length }))
            t = System.nanoTime()
            var hits = 0
            texts.forEach { s -> var k = s!!.indexOf("whale", ignoreCase = true); while (k >= 0) { hits++; k = s.indexOf("whale", k + 1, ignoreCase = true) } }
            out("kotlin search 'whale' over extracted text: %.1f ms, %d hits".format(ms(t), hits))
        }
        t = System.nanoTime()
        val engineHits = (0 until pages).sumOf { e.search(it, "whale") }
        out(if (engineHits < 0) "engine search: not supported" else "engine search 'whale' all pages: %.0f ms, %d hits".format(ms(t), engineHits))
        // Selection: rects for a 300-char range, and hit testing
        val sel = (0..9).map { k -> t = System.nanoTime(); val r = e.selectionRects(20 + k, 100, 300, w, dh); ms(t) to (r?.size ?: -1) }
        out("selection rects 300 chars: ${stats(sel.map { it.first })} rects=${sel.map { it.second }}")
        val hit = (0..9).map { k -> t = System.nanoTime(); e.charAt(20 + k, 200.0, 400.0 - k * 10); ms(t) }
        out("char at point: ${stats(hit)}")
        out("mem end: native=%.1f MB (+%.1f) pss=%.1f MB (+%.1f)".format(nativeMb(), nativeMb() - n0, pssMb(), pssMb() - p0))
        e.close()
        out("BENCH done")
    }
}
