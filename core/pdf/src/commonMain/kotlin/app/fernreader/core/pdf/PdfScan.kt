package app.fernreader.core.pdf

import app.fernreader.core.epub.meta.BookIdentity
import app.fernreader.core.epub.sha256Hex
import app.fernreader.core.epub.zip.RandomAccessSource
import app.fernreader.core.epub.zip.readFully

/** What a library scan learns about a PDF (C-118 (1)). */
sealed interface PdfInfo {
    data class Ok(val metadata: PdfMetadata, val pageCount: Int) : PdfInfo
    /** Encrypted with a user password: listed as a scan failure with a clear message (C-118: out of scope for now). */
    data object PasswordProtected : PdfInfo
    data object Damaged : PdfInfo
    /** Not readable right now: the scanner keeps what it knew and tries again on a later scan. */
    data object Unreadable : PdfInfo
}

/** Reads a PDF's metadata for the scanner (core:data), injected so the scanner needs no PDF library. */
fun interface PdfMetadataReader {
    suspend fun read(path: String): PdfInfo
}

/** The scanner's reader over an engine: opens at background priority, reads, closes. */
fun PdfEngine.metadataReader(): PdfMetadataReader = PdfMetadataReader { path ->
    when (val r = open(path, priority = PdfPriority.BACKGROUND)) {
        is PdfOpenResult.Ok -> try { PdfInfo.Ok(r.document.metadata, r.document.pageCount) } finally { r.document.close() }
        PdfOpenResult.PasswordRequired -> PdfInfo.PasswordProtected
        is PdfOpenResult.Damaged -> PdfInfo.Damaged
        is PdfOpenResult.Unreadable -> PdfInfo.Unreadable
    }
}

/**
 * C-118 (1): title and author from the PDF's metadata, else the file name. C-123 (3): a title that a scanner or converter
 * wrote as a placeholder ([isPlaceholder]) counts as missing.
 */
object PdfTitles {
    fun title(meta: PdfMetadata, path: String): String = clean(meta.title)?.takeUnless { isPlaceholder(it, path) } ?: fileName(path)

    /**
     * C-123 (3): whether [title] is a generic placeholder rather than the document's title (case-insensitive): "Untitled",
     * "Document", "Scanned Image" and the like (optionally numbered), an Office printer's "Microsoft Word - …", or a file
     * name with a document or image extension (this file's own name among them). The file name without its extension,
     * what the fallback gives, is never one.
     */
    fun isPlaceholder(title: String, path: String): Boolean {
        val t = title.trim().lowercase()
        if (t.isEmpty() || t == fileName(path).lowercase()) return false
        return GENERIC.matches(t) || OFFICE.containsMatchIn(t) || FILE_NAME.matches(t)
    }

    private val GENERIC = Regex(
        "(untitled|untitled document|no title|title|document|new document|doc|scan|scanned|scanned image|scanned document|" +
            "image|pdf|unknown)[ _-]?\\d*",
    )
    private val OFFICE = Regex("^microsoft (word|powerpoint|excel|office word)( -|-|:)")
    private val FILE_NAME = Regex(".*\\S\\.(pdf|docx?|odt|rtf|txt|pptx?|xlsx?|html?|ps|indd|tex|dvi|tiff?|jpe?g|png|bmp|gif)")

    /** The author as one entry (the Author field is free text; it is not split). Empty when there is none. */
    fun authors(meta: PdfMetadata): List<String> = listOfNotNull(clean(meta.author))

    /** The file name without its extension, as for EPUBs without a title (Review Focus 5). */
    fun fileName(path: String): String = path.substringAfterLast('/').substringBeforeLast('.')

    /** Control characters (PDF strings sometimes end in NUL) dropped, whitespace collapsed; null when nothing is left. */
    private fun clean(s: String?): String? =
        s?.filterNot { it.isISOControl() && it != '\t' && it != '\n' }?.replace(WS, " ")?.trim()?.ifEmpty { null }

    private val WS = Regex("\\s+")
}

/**
 * The library identity of a PDF (F-012/F-015 for PDFs; decided in ADR 0002 part 1). pdfiumandroid does not expose the
 * trailer, so it is read here from the file's bytes:
 *
 * - the identifier half is the first (permanent) element of the trailer's `/ID` (prefixed `pdf:`), which stays the same
 *   when another app saves the PDF with an incremental update, so the scanner's same-path continuity keeps the book;
 *   none when the PDF has no `/ID`;
 * - the content half is a SHA-256 of the size and the first and last [CHUNK] bytes (the whole file when it is small).
 *   Reading 128 KiB per new file keeps the scan fast; two different PDFs agree only if their size and both ends do.
 */
object PdfIdentity {
    const val CHUNK = 64 * 1024

    fun of(src: RandomAccessSource): String = parts(src).let { (id, digest) -> BookIdentity.of(id, digest) }

    /**
     * The two halves before they are combined: the identifier (`pdf:` + the first `/ID` element, null without one) and
     * the content digest. The reader's `opened` carries them as an EPUB's unique identifier and central-directory digest,
     * so an opened PDF gets the same identity as the scanned file.
     */
    fun parts(src: RandomAccessSource): Pair<String?, String> {
        val size = src.size
        val head = src.readFully(0, minOf(size, CHUNK.toLong()).toInt())
        val tailStart = maxOf(CHUNK.toLong(), size - CHUNK)
        val tail = if (size > tailStart) src.readFully(tailStart, (size - tailStart).toInt()) else ByteArray(0)
        val id = documentId(tail) ?: documentId(head)
        val digest = sha256Hex("pdf:$size:".encodeToByteArray() + head + tail)
        return id?.let { "pdf:$it" } to digest
    }

    /**
     * The first element of the last `/ID [<..> <..>]` in [bytes], as lower-case hex (a literal string's bytes are
     * hex-encoded too); null when there is none. The trailer and a cross-reference stream's dictionary are never
     * compressed, so the bytes can be searched as they are.
     */
    fun documentId(bytes: ByteArray): String? {
        val s = latin1(bytes)
        var from = s.length
        while (true) {
            val at = s.lastIndexOf("/ID", from - 1)
            if (at < 0) return null
            from = at
            parseIdArray(s, at + 3)?.let { return it }
            if (at == 0) return null
        }
    }

    private fun parseIdArray(s: String, start: Int): String? {
        var i = start
        if (i >= s.length || !(s[i].isWhitespace() || s[i] == '[')) return null // "/IDTree" and the like
        while (i < s.length && s[i].isWhitespace()) i++
        if (i >= s.length || s[i] != '[') return null
        i++
        while (i < s.length && s[i].isWhitespace()) i++
        if (i >= s.length) return null
        return when (s[i]) {
            '<' -> {
                val end = s.indexOf('>', i + 1).takeIf { it > 0 } ?: return null
                val hex = s.substring(i + 1, end).filterNot { it.isWhitespace() }.lowercase()
                hex.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
            }
            '(' -> literal(s, i + 1)?.takeIf { it.isNotEmpty() }?.let { lit -> lit.map { (it.code and 0xff).toString(16).padStart(2, '0') }.joinToString("") }
            else -> null
        }
    }

    /** A literal string's raw characters up to its closing parenthesis (escapes kept as written; nesting counted). */
    private fun literal(s: String, start: Int): String? {
        var depth = 1
        var i = start
        val out = StringBuilder()
        while (i < s.length) {
            val c = s[i]
            when {
                c == '\\' && i + 1 < s.length -> { out.append(c).append(s[i + 1]); i += 2; continue }
                c == '(' -> depth++
                c == ')' -> { depth--; if (depth == 0) return out.toString() }
            }
            out.append(c); i++
        }
        return null
    }

    private fun latin1(b: ByteArray): String {
        val chars = CharArray(b.size) { (b[it].toInt() and 0xff).toChar() }
        return chars.concatToString()
    }
}
