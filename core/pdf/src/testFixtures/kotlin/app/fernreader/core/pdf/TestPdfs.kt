package app.fernreader.core.pdf

/**
 * Small PDFs written by hand for tests (no copyrighted or downloaded files; the corpus is not in git). Each page is
 * 300 x 400 pt with a dark square in its top half and the text "Page n" in Helvetica, so a rendered cover is visibly
 * not blank and the text layer has known content. Shared by core:pdf and core:data tests and the app's instrumented
 * tests.
 */
object TestPdfs {
    /**
     * [title]/[author]: the Info dictionary entries (none when null). [id]: the first `/ID` element as hex (no `/ID`
     * when null). [encrypted]: a Standard security handler whose user password is not empty, so opening needs one.
     */
    fun bytes(
        pages: Int = 1,
        title: String? = null,
        author: String? = null,
        id: String? = "0123456789abcdef0123456789abcdef",
        encrypted: Boolean = false,
    ): ByteArray {
        require(pages >= 1)
        val objs = ArrayList<String>() // object n is objs[n - 1]
        val pageIds = (0 until pages).map { 4 + it * 2 }
        objs += "<< /Type /Catalog /Pages 2 0 R >>"
        objs += "<< /Type /Pages /Kids [${pageIds.joinToString(" ") { "$it 0 R" }}] /Count $pages >>"
        objs += "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"
        for (p in 0 until pages) {
            val content = "0.1 0.3 0.2 rg 50 220 200 150 re f BT /F1 36 Tf 0 0 0 rg 80 120 Td (Page ${p + 1}) Tj ET"
            objs += "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 400] /Resources << /Font << /F1 3 0 R >> >> /Contents ${pageIds[p] + 1} 0 R >>"
            objs += "<< /Length ${content.length} >>\nstream\n$content\nendstream"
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

    /** ASCII as a literal string; anything else as UTF-16BE with a byte-order mark, in hex. */
    private fun pdfString(s: String): String =
        if (s.all { it.code in 32..126 && it != '(' && it != ')' && it != '\\' }) "($s)"
        else "<FEFF" + s.map { it.code.toString(16).padStart(4, '0') }.joinToString("") + ">"
}
