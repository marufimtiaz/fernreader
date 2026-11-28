package app.fernreader.core.pdf

/**
 * ADR 0002: a position or a text range in a PDF, kept in the `cfi` columns (positions, bookmarks, annotations) next to
 * EPUB CFIs, with `spineIndex` = [page]. Pages are 0-based.
 *
 * - Position: `pdf:p=12;z=1.0;x=0;y=0.25`. [Position.zoom] is the zoom (1 = page fitted); [Position.x] and
 *   [Position.y] are the viewport's top-left as fractions (0..1) of the page's width and height, so they hold on any
 *   screen size.
 * - Range: `pdf:p=12;c=100-240`, chars [start, end) of the page's text (PdfDocument.text). A range may end on a later
 *   page (owner decision for C-118: in Scroll mode a highlight can be dragged across a page break and is one
 *   highlight): then the end is written with its page, `pdf:p=12;c=100-13:40` = from char 100 of page 12 up to (not
 *   including) char 40 of page 13. A range that ends on its own page is always written the short way.
 *
 * Keys are `;`-separated `k=v` pairs after `pdf:`; unknown keys are ignored on parse, so later versions can add some.
 */
sealed interface PdfLocator {
    val page: Int

    data class Position(override val page: Int, val zoom: Double = 1.0, val x: Double = 0.0, val y: Double = 0.0) : PdfLocator {
        override fun toString() = "${PREFIX}p=$page;z=${zoom};x=${num(x)};y=${num(y)}"
    }

    /** From char [start] of [page] up to (not including) char [end] of [endPage] ([endPage] >= [page]). */
    data class Range(override val page: Int, val start: Int, val end: Int, val endPage: Int = page) : PdfLocator {
        init { require(page >= 0 && start >= 0 && end >= 0 && (endPage > page || (endPage == page && end >= start))) { "bad range" } }
        val spansPages: Boolean get() = endPage != page
        override fun toString() = "${PREFIX}p=$page;c=$start-" + (if (spansPages) "$endPage:$end" else "$end")
    }

    companion object {
        const val PREFIX = "pdf:"

        fun isPdf(s: String): Boolean = s.startsWith(PREFIX)

        /** The locator in [s], or null when [s] is not a well-formed `pdf:` locator. */
        fun parse(s: String): PdfLocator? {
            if (!isPdf(s)) return null
            val kv = HashMap<String, String>()
            for (part in s.substring(PREFIX.length).split(';')) {
                if (part.isEmpty()) continue
                val eq = part.indexOf('=')
                if (eq <= 0) return null
                kv[part.substring(0, eq)] = part.substring(eq + 1)
            }
            val page = kv["p"]?.toIntOrNull()?.takeIf { it >= 0 } ?: return null
            val c = kv["c"]
            if (c != null) {
                val dash = c.indexOf('-')
                if (dash <= 0) return null
                val start = c.substring(0, dash).toIntOrNull() ?: return null
                val tail = c.substring(dash + 1)
                val colon = tail.indexOf(':')
                val endPage = if (colon < 0) page else tail.substring(0, colon).toIntOrNull() ?: return null
                val end = tail.substring(colon + 1).toIntOrNull() ?: return null
                if (start < 0 || end < 0 || endPage < page || (endPage == page && end < start)) return null
                return Range(page, start, end, endPage)
            }
            val zoom = kv["z"]?.let { it.toDoubleOrNull()?.takeIf { z -> z > 0 && z.isFinite() } ?: return null } ?: 1.0
            val x = kv["x"]?.let { it.toDoubleOrNull()?.takeIf(Double::isFinite) ?: return null } ?: 0.0
            val y = kv["y"]?.let { it.toDoubleOrNull()?.takeIf(Double::isFinite) ?: return null } ?: 0.0
            return Position(page, zoom, x, y)
        }

        /** Whole numbers without a fraction ("0", not "0.0"), as the ADR writes them. */
        private fun num(d: Double): String = if (d == kotlin.math.floor(d) && kotlin.math.abs(d) < 1e15) d.toLong().toString() else d.toString()
    }
}

/**
 * Document order of `pdf:` locators: by (start) page; on a page a position comes before the ranges, positions by y
 * then x, ranges by start char, then by where they end (end page, then end char). A string that does not parse sorts
 * after every valid one (equal to other malformed ones), like CfiOrder.
 */
object PdfLocatorOrder : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        val la = PdfLocator.parse(a)
        val lb = PdfLocator.parse(b)
        if (la == null || lb == null) return if (la == null && lb == null) 0 else if (la == null) 1 else -1
        if (la.page != lb.page) return la.page.compareTo(lb.page)
        return when {
            la is PdfLocator.Position && lb is PdfLocator.Position -> compareValuesBy(la, lb, { it.y }, { it.x })
            la is PdfLocator.Range && lb is PdfLocator.Range -> compareValuesBy(la, lb, { it.start }, { it.endPage }, { it.end })
            la is PdfLocator.Position -> -1
            else -> 1
        }
    }
}
