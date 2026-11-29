package app.fernreader.reader

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import app.fernreader.reader.selection.TextAppAction

/** One PROCESS_TEXT activity as the package manager lists it. */
internal data class TextAppEntry(val packageName: String, val activityName: String, val label: String) {
    val key: String get() = "$packageName/$activityName"
}

/**
 * C-124 (3): the entries the card's More list offers, in the package manager's order: not this app's own, no blank
 * labels, each activity once.
 */
internal fun textAppEntries(found: List<TextAppEntry>, ownPackage: String): List<TextAppEntry> {
    val seen = HashSet<String>()
    return found.filter { it.packageName != ownPackage && it.label.isNotBlank() && seen.add(it.key) }
}

/** The key's package and activity, or null when it is not one of ours ("package/activity"). */
internal fun textAppTarget(key: String): Pair<String, String>? {
    val i = key.indexOf('/')
    if (i <= 0 || i == key.length - 1) return null
    return key.substring(0, i) to key.substring(i + 1)
}

/**
 * C-124 (3): the installed system text actions (Translate, Read aloud, dictionaries: activities answering PROCESS_TEXT
 * for plain text; the manifest's <queries> makes them visible), with their icons. Kept until [invalidate] (the activity
 * resumes: an app may have been installed or removed meanwhile). C-128: [prefetch] reads them ahead on a background
 * thread (the reader shows a book, or resumes onto one), so the first card after it does not wait for the package manager
 * (about 50 ms on the emulator); [get] still reads them at once when they are not there yet. Main thread.
 */
internal class TextApps(private val context: Context) {
    private var cached: List<TextAppAction>? = null
    private var gen = 0
    private var reading = false
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    fun get(): List<TextAppAction> = cached ?: read().also { cached = it }

    fun prefetch() {
        if (cached != null || reading) return
        reading = true
        val g = gen
        Thread({
            val list = read()
            main.post { if (g == gen) { reading = false; if (cached == null) cached = list } }
        }, "text-apps").start()
    }

    fun invalidate() { cached = null; gen++; reading = false }

    private fun read(): List<TextAppAction> {
        val pm = context.packageManager
        val found = try { pm.queryIntentActivities(query(), 0) } catch (e: Exception) { Log.w("EPR", "text actions: $e"); emptyList() }
        val byKey = found.associateBy { "${it.activityInfo.packageName}/${it.activityInfo.name}" }
        val entries = textAppEntries(found.map { TextAppEntry(it.activityInfo.packageName, it.activityInfo.name, it.loadLabel(pm).toString()) }, context.packageName)
        val px = (24 * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        return entries.map { e ->
            val icon = try { byKey[e.key]?.loadIcon(pm)?.toBitmap(px, px)?.asImageBitmap() } catch (x: Exception) { null }
            TextAppAction(e.key, e.label, icon)
        }
    }

    /** Starts [key]'s activity with [text] (read-only: nothing comes back into the book). */
    fun launch(key: String, text: String): Boolean {
        val (pkg, cls) = textAppTarget(key) ?: return false
        val i = query().setClassName(pkg, cls)
            .putExtra(Intent.EXTRA_PROCESS_TEXT, text)
            .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
        if (context !is android.app.Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try { context.startActivity(i); true } catch (e: Exception) { Log.w("EPR", "text action $key failed: $e"); false }
    }

    private fun query() = Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain")
}
