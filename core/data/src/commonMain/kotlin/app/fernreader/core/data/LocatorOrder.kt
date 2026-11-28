package app.fernreader.core.data

import app.fernreader.core.pdf.PdfLocator
import app.fernreader.core.pdf.PdfLocatorOrder

/**
 * Document order of the strings in the `cfi` columns: EPUB CFIs by [CfiOrder], PDF locators (`pdf:`, ADR 0002) by
 * [PdfLocatorOrder]. One book holds one kind; should the two ever meet, PDF locators sort first.
 */
object LocatorOrder : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        val pa = PdfLocator.isPdf(a)
        val pb = PdfLocator.isPdf(b)
        return when {
            pa && pb -> PdfLocatorOrder.compare(a, b)
            pa -> -1
            pb -> 1
            else -> CfiOrder.compare(a, b)
        }
    }
}
