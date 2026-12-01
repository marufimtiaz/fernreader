package app.fernreader.reader

import app.fernreader.core.data.SourceRef
import app.fernreader.core.ebook.EbookKind
import app.fernreader.core.ebook.OpenedEbook
import app.fernreader.core.ebook.fb2.Fb2Book
import app.fernreader.core.ebook.mobi.MobiBook
import app.fernreader.core.epub.zip.RandomAccessSource
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

/**
 * C-131: one opened MOBI or FB2 book. The reader page converts it itself with foliate's converters from `book` (the
 * MOBI file as it is, or the FB2 document: an archive's `.fb2` entry already unpacked); [book] is core:ebook's mirror of
 * the same conversion, for the search index, section stats and book pages. The image viewer (C-120) asks for a
 * picture by the names reader-web gives it: `res/<index>` (a MOBI resource record), `bin/<id>` (an FB2 binary).
 *
 * [source] is the MOBI file, read positionally from WebView threads and the index builder (null for FB2, whose
 * document is in memory). [closed] stops an index build still reading it (BookUnavailableException, resumed later).
 */
class EbookSession(
    val id: String, val ref: SourceRef, val opened: OpenedEbook, val size: Long,
    private val source: RandomAccessSource?,
) : AutoCloseable {
    @Volatile var closed = false
        private set

    val kind: EbookKind get() = opened.kind

    /** What the server answers for [name] in this session; null = not found. */
    fun serve(name: String): Served? = when {
        name == "book" -> opened.fb2?.let { b -> Served(200, "OK", "application/octet-stream") { ByteArrayInputStream(b) } }
            ?: source?.let { s -> Served(200, "OK", "application/octet-stream") { SourceStream(s) } }
        name.startsWith("res/") -> (opened.book as? MobiBook)?.let { m ->
            val index = name.removePrefix("res/").toLongOrNull() ?: return null
            val bytes = m.resource(index).takeIf { it.isNotEmpty() } ?: return null
            Served(200, "OK", imageType(bytes)) { ByteArrayInputStream(bytes) }
        }
        name.startsWith("bin/") -> (opened.book as? Fb2Book)?.let { f ->
            val binId = name.removePrefix("bin/")
            val bytes = f.binary("#$binId") ?: return null
            Served(200, "OK", f.binaryType(binId) ?: imageType(bytes)) { ByteArrayInputStream(bytes) }
        }
        else -> null
    }

    override fun close() {
        closed = true
        source?.close()
    }

    private class SourceStream(private val src: RandomAccessSource) : InputStream() {
        private var pos = 0L
        private val one = ByteArray(1)
        override fun read(): Int = if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (pos >= src.size) return -1
            val n = try { src.read(pos, b, off, minOf(len.toLong(), src.size - pos).toInt()) } catch (e: Exception) { throw IOException(e) }
            if (n <= 0) return -1
            pos += n
            return n
        }
    }

    private companion object {
        fun imageType(b: ByteArray): String = when {
            b.size > 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() -> "image/jpeg"
            b.size > 8 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() -> "image/png"
            b.size > 6 && b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() -> "image/gif"
            b.size > 2 && b[0] == 'B'.code.toByte() && b[1] == 'M'.code.toByte() -> "image/bmp"
            else -> "application/octet-stream"
        }
    }
}
