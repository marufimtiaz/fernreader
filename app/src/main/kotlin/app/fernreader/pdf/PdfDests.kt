package app.fernreader.pdf

import android.util.Log
import app.fernreader.core.pdf.PdfDest
import io.legere.pdfiumandroid.PdfPage
import io.legere.pdfiumandroid.core.jni.defaultNativeFactory

/**
 * C-132 (5): where each link of a page points on its destination page. The PDFium binding reports a link's page only;
 * the destination's view (XYZ point, FitH top, FitR rect, ...) comes from PDFium itself through a small JNI shim
 * (app/src/main/cpp/pdfdest.c, library `fernpdfdest`). Engine thread only (PDFium is not thread-safe).
 *
 * If the shim cannot be loaded or the binding changes under it, every link still works and lands at its page's top, as
 * before (logged once).
 */
internal object PdfDests {
    private val loaded: Boolean by lazy {
        try { System.loadLibrary("fernpdfdest"); true } catch (e: Throwable) { Log.w("EPR", "pdf: no link destinations: $e"); false }
    }

    /**
     * The destinations of [page]'s links, in the binding's link order ([PdfPage.getPageLinks], which walks the same
     * FPDFLink_Enumerate list); null where a link has none in this document. [pageHeight] gives a destination page's
     * height in points (destinations are in PDF user space, y up). Null when they cannot be read at all.
     */
    fun of(page: PdfPage, pageHeight: (Int) -> Float?): List<PdfDest?>? {
        if (!loaded) return null
        return try {
            val u = PdfiumPages.unlocked(page)
            val doc = u.doc.mNativeDocPtr
            defaultNativeFactory.getNativePage().getPageLinks(u.pagePtr).map { link: Long -> nativeDest(doc, link)?.let { toDest(it, pageHeight) } }
        } catch (e: Throwable) { // a binding that changed shape: links still go to their pages
            Log.w("EPR", "pdf: link destinations unreadable: $e"); null
        }
    }

    private fun toDest(v: FloatArray, pageHeight: (Int) -> Float?): PdfDest? {
        if (v.size < 13) return null
        val page = v[0].toInt()
        val h = pageHeight(page) ?: return null
        val n = v[2].toInt().coerceIn(0, 4)
        return PdfDest.fromPdfium(
            page, v[1].toInt(), FloatArray(n) { v[3 + it] }, h,
            hasX = v[7] != 0f, hasY = v[8] != 0f, hasZoom = v[9] != 0f, x = v[10], y = v[11], zoom = v[12],
        )
    }

    @JvmStatic private external fun nativeDest(doc: Long, link: Long): FloatArray?
}
