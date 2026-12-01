package app.fernreader.core.pdf

/**
 * Small PDFs written by hand for tests (no copyrighted or downloaded files; the corpus is not in git). Each page is
 * 300 x 400 pt with a dark square in its top half and the text "Page n" in Helvetica, so a rendered cover is visibly
 * not blank and the text layer has known content. Shared by core:pdf and core:data tests and the app's instrumented
 * tests.
 */
object TestPdfs {
    /**
     * A link annotation on page [page] (0-based) over [rect] (PDF points, origin bottom-left: x0, y0, x1, y1): to page
     * [toPage] (a /Dest) or to [uri] (a URI action). C-132 (5): [view] is the destination's view after the page (PDF
     * syntax, user space: "/XYZ 0 250 null", "/FitH 300", "/FitR 10 20 110 120"); [goToAction]: the destination is a
     * GoTo action's /D instead of the annotation's /Dest.
     */
    data class Link(
        val page: Int, val rect: List<Int>, val toPage: Int? = null, val uri: String? = null,
        val view: String = "/Fit", val goToAction: Boolean = false,
    )

    /**
     * [title]/[author]: the Info dictionary entries (none when null). [id]: the first `/ID` element as hex (no `/ID`
     * when null). [encrypted]: a Standard security handler whose user password is not empty, so opening needs one.
     * [outline]: the bookmarks tree (each item's page is 0-based). [annotation]: every page carries a Square annotation
     * (made "in another app") with its own appearance: a red box at x 200..280, y 20..80 pt from the bottom.
     * [text]: more lines of 10 pt Helvetica on page n, from (20, 100) down, 12 pt apart (C-118 (5) search tests).
     * [scanned]: no text at all, the page is a picture (an image XObject over the square), as a scan without OCR.
     * [links]: link annotations ([Link]).
     */
    fun bytes(
        pages: Int = 1,
        title: String? = null,
        author: String? = null,
        id: String? = "0123456789abcdef0123456789abcdef",
        encrypted: Boolean = false,
        outline: List<PdfOutlineItem> = emptyList(),
        annotation: Boolean = false,
        text: (Int) -> List<String> = { emptyList() },
        scanned: Boolean = false,
        links: List<Link> = emptyList(),
    ): ByteArray {
        require(pages >= 1)
        val objs = ArrayList<String>() // object n is objs[n - 1]
        val pageIds = (0 until pages).map { 4 + it * 2 }
        val annotBase = 4 + pages * 2 // annotation of page p: annotBase + 2p, its appearance stream: annotBase + 2p + 1
        val imageRef = annotBase + (if (annotation) pages * 2 else 0) // the scan picture, when [scanned]
        val linkBase = imageRef + (if (scanned) 1 else 0)
        val outlineRoot = linkBase + links.size
        objs += "<< /Type /Catalog /Pages 2 0 R" + (if (outline.isNotEmpty()) " /Outlines $outlineRoot 0 R" else "") + " >>"
        objs += "<< /Type /Pages /Kids [${pageIds.joinToString(" ") { "$it 0 R" }}] /Count $pages >>"
        objs += "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"
        for (p in 0 until pages) {
            val lines = text(p)
            val content = if (scanned) "0.1 0.3 0.2 rg 50 220 200 150 re f q 200 0 0 150 50 220 cm /Im1 Do Q"
                else "0.1 0.3 0.2 rg 50 220 200 150 re f BT /F1 36 Tf 0 0 0 rg 80 120 Td (Page ${p + 1}) Tj ET" +
                    (if (lines.isEmpty()) "" else " BT /F1 10 Tf 12 TL 0 0 0 rg 20 100 Td " + lines.joinToString(" ") { "(${escape(it)}) Tj T*" } + " ET")
            val annotRefs = (if (annotation) listOf(annotBase + 2 * p) else emptyList()) +
                links.indices.filter { links[it].page == p }.map { linkBase + it }
            val annots = if (annotRefs.isEmpty()) "" else " /Annots [${annotRefs.joinToString(" ") { "$it 0 R" }}]"
            val xobj = if (scanned) " /XObject << /Im1 $imageRef 0 R >>" else ""
            objs += "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 400] /Resources << /Font << /F1 3 0 R >>$xobj >> /Contents ${pageIds[p] + 1} 0 R$annots >>"
            objs += "<< /Length ${content.length} >>\nstream\n$content\nendstream"
        }
        if (annotation) for (p in 0 until pages) {
            val ap = "1 0 0 rg 0 0 80 60 re f"
            objs += "<< /Type /Annot /Subtype /Square /Rect [200 20 280 80] /C [1 0 0] /IC [1 0 0] /F 4 /AP << /N ${annotBase + 2 * p + 1} 0 R >> >>"
            objs += "<< /Type /XObject /Subtype /Form /BBox [0 0 80 60] /Length ${ap.length} >>\nstream\n$ap\nendstream"
        }
        if (scanned) {
            val px = "00 40 80 c0 ff c0 80 40 00 40 80 c0 ff c0 80 40>"
            objs += "<< /Type /XObject /Subtype /Image /Width 4 /Height 4 /ColorSpace /DeviceGray /BitsPerComponent 8 /Filter /ASCIIHexDecode /Length ${px.length} >>\nstream\n$px\nendstream"
        }
        for (l in links) {
            val dest = l.toPage?.let { "[${pageIds[it]} 0 R ${l.view}]" }
            val target = when {
                dest != null && l.goToAction -> "/A << /S /GoTo /D $dest >>"
                dest != null -> "/Dest $dest"
                else -> "/A << /S /URI /URI (${escape(l.uri!!)}) >>"
            }
            objs += "<< /Type /Annot /Subtype /Link /Rect [${l.rect.joinToString(" ")}] /Border [0 0 0] $target >>"
        }
        if (outline.isNotEmpty()) {
            // Ids in tree order after the root; each item's /Count is its open descendants.
            var next = outlineRoot + 1
            fun ids(items: List<PdfOutlineItem>): List<Pair<Int, Any>> = items.map { val n = next++; n to ids(it.children) }
            @Suppress("UNCHECKED_CAST")
            val tree = ids(outline)
            fun count(items: List<PdfOutlineItem>): Int = items.size + items.sumOf { count(it.children) }
            val bodies = HashMap<Int, String>()
            @Suppress("UNCHECKED_CAST")
            fun emit(items: List<PdfOutlineItem>, nodes: List<Pair<Int, Any>>, parent: Int) {
                items.forEachIndexed { i, item ->
                    val (n, kids) = nodes[i]
                    val kidNodes = kids as List<Pair<Int, Any>>
                    val b = StringBuilder("<< /Title ${pdfString(item.title)} /Parent $parent 0 R")
                    if (i > 0) b.append(" /Prev ${nodes[i - 1].first} 0 R")
                    if (i < items.size - 1) b.append(" /Next ${nodes[i + 1].first} 0 R")
                    if (kidNodes.isNotEmpty()) b.append(" /First ${kidNodes.first().first} 0 R /Last ${kidNodes.last().first} 0 R /Count ${count(item.children)}")
                    if (item.page >= 0) b.append(" /Dest [${pageIds[item.page]} 0 R /Fit]")
                    bodies[n] = b.append(" >>").toString()
                    emit(item.children, kidNodes, n)
                }
            }
            emit(outline, tree, outlineRoot)
            objs += "<< /Type /Outlines /First ${tree.first().first} 0 R /Last ${tree.last().first} 0 R /Count ${count(outline)} >>"
            for (n in outlineRoot + 1 until next) objs += bodies.getValue(n)
        }
        var infoRef: Int? = null
        if (title != null || author != null) {
            objs += "<< " + listOfNotNull(title?.let { "/Title ${pdfString(it)}" }, author?.let { "/Author ${pdfString(it)}" }).joinToString(" ") + " >>"
            infoRef = objs.size
        }
        var encRef: Int? = null
        if (encrypted) {
            val o = "ab".repeat(32); val u = "cd".repeat(32) // U matches no password, so the empty user password fails
            objs += "<< /Filter /Standard /V 1 /R 2 /Length 40 /P -44 /O <$o> /U <$u> >>"
            encRef = objs.size
        }
        val out = StringBuilder("%PDF-1.4\n%âãÏÓ\n")
        val offsets = IntArray(objs.size)
        objs.forEachIndexed { i, body ->
            offsets[i] = out.length
            out.append("${i + 1} 0 obj\n").append(body).append("\nendobj\n")
        }
        val xref = out.length
        out.append("xref\n0 ${objs.size + 1}\n0000000000 65535 f \n")
        for (off in offsets) out.append(off.toString().padStart(10, '0')).append(" 00000 n \n")
        val fileId = id ?: if (encrypted) "00112233445566778899aabbccddeeff" else null
        out.append("trailer\n<< /Size ${objs.size + 1} /Root 1 0 R")
        infoRef?.let { out.append(" /Info $it 0 R") }
        encRef?.let { out.append(" /Encrypt $it 0 R") }
        fileId?.let { out.append(" /ID [<$it> <$it>]") }
        out.append(" >>\nstartxref\n$xref\n%%EOF\n")
        // Latin-1: every char above is below U+0100 (titles go through pdfString, which hex-encodes the rest).
        return ByteArray(out.length) { out[it].code.toByte() }
    }

    private fun escape(s: String) = s.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")

    /** ASCII as a literal string; anything else as UTF-16BE with a byte-order mark, in hex. */
    private fun pdfString(s: String): String =
        if (s.all { it.code in 32..126 && it != '(' && it != ')' && it != '\\' }) "($s)"
        else "<FEFF" + s.map { it.code.toString(16).padStart(4, '0') }.joinToString("") + ">"
}
