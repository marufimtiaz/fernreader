package app.fernreader.core.ebook

import app.fernreader.core.ebook.fb2.Fb2Book
import app.fernreader.core.ebook.mobi.MobiBook
import app.fernreader.core.epub.meta.BookIdentity
import app.fernreader.core.epub.sha256Hex
import app.fernreader.core.epub.zip.RandomAccessSource
import app.fernreader.core.epub.zip.ZipReader
import app.fernreader.core.epub.zip.readFully

/** What a file's first bytes say it is (C-131). */
enum class EbookSniff { MOBI, FB2, ZIP, KFX, TOPAZ, PALMDOC, OTHER }

/**
 * A MOBI or FB2 file opened for the library or the reader: the parsed [book]; for FB2, [fb2] is the document's bytes
 * (an archive's `.fb2` entry, decompressed), which the reader page gets instead of the archive. [identityKey] is the
 * library identity (F-012/F-015: the converter's identifier plus a digest of the file), [sessionDigest] the key of
 * everything derived from the converted documents (search index, page data): it changes with [CONVERTER_VERSION].
 */
class OpenedEbook(
    val book: Ebook,
    val fileDigest: String,
    val fb2: ByteArray? = null,
) {
    val kind: EbookKind get() = book.kind
    val identityKey: String get() = EbookIdentity.identityKey(book, fileDigest)
    val sessionDigest: String get() = EbookIdentity.sessionDigest(fileDigest)
}

object EbookIdentity {
    /** The bytes hashed from each end of a file: the size and both ends tell different books apart (as for PDFs, ADR 0002). */
    const val CHUNK = 64 * 1024

    /** The identifier half: the converter's identifier, prefixed by the format so a MOBI uid never equals an FB2 id. */
    fun identifier(book: Ebook): String = (if (book.kind == EbookKind.MOBI) "mobi:" else "fb2:") + (book.identifier ?: "")

    fun identityKey(book: Ebook, fileDigest: String): String = BookIdentity.of(identifier(book), fileDigest)

    fun sessionDigest(fileDigest: String): String = sha256Hex("$fileDigest|converter:$CONVERTER_VERSION".encodeToByteArray())

    /** SHA-256 of the size and the first and last [CHUNK] bytes (the whole file when it is small). */
    fun fileDigest(src: RandomAccessSource): String {
        val size = src.size
        val head = src.readFully(0, minOf(size, CHUNK.toLong()).toInt())
        val tail = if (size > CHUNK) src.readFully(maxOf(CHUNK.toLong(), size - CHUNK), (size - maxOf(CHUNK.toLong(), size - CHUNK)).toInt()) else ByteArray(0)
        return sha256Hex(size.toString().encodeToByteArray() + byteArrayOf(0) + head + tail)
    }
}

object EbookFiles {
    /** Names the folder scan picks up as MOBI-family files: readable ones and the Kindle formats it reports as unsupported. */
    private val MOBI_EXT = listOf(".mobi", ".azw", ".azw3", ".azw4", ".kfx", ".azw1", ".tpz")
    private val FB2_EXT = listOf(".fb2", ".fb2.zip", ".fbz")

    fun isMobiName(name: String): Boolean = MOBI_EXT.any { name.endsWith(it, ignoreCase = true) }
    fun isFb2Name(name: String): Boolean = FB2_EXT.any { name.endsWith(it, ignoreCase = true) }
    fun isEbookName(name: String): Boolean = isMobiName(name) || isFb2Name(name)

    /** Largest FB2 document read whole (a 50 MB FB2 is mostly images). */
    const val MAX_FB2_BYTES = 64L shl 20

    fun sniff(src: RandomAccessSource): EbookSniff {
        val head = src.readFully(0, minOf(src.size, 1024L).toInt())
        fun at(i: Int, s: String) = head.size >= i + s.length && s.indices.all { head[i + it].toInt() and 0xff == s[it].code }
        return when {
            at(0, "TPZ") -> EbookSniff.TOPAZ
            at(0, "êDRMIONî") || at(0, "CONT") -> EbookSniff.KFX
            MobiBook.looksLikeMobi(head) -> EbookSniff.MOBI
            at(60, "TEXtREAd") -> EbookSniff.PALMDOC
            at(0, "PK\u0003\u0004") -> EbookSniff.ZIP
            Fb2Book.looksLikeFb2(head) -> EbookSniff.FB2
            else -> EbookSniff.OTHER
        }
    }

    /** The `.fb2` entry foliate's `makeBook` would read from an archive: the first entry whose name ends in `.fb2`. */
    fun fb2Entry(zip: ZipReader) = zip.entries.firstOrNull { !it.isDirectory && it.name.endsWith(".fb2") }

    /**
     * Opens a MOBI-family or FB2 file. Throws [EbookException] with the reason it cannot be shown (DRM, KFX, Topaz, print
     * replica, damaged); I/O failures propagate as they are (the caller retries later). An archive that is not an FB2
     * archive is [EbookRejection.DAMAGED] here: the caller decides what else it may be (an EPUB) before asking.
     */
    fun open(src: RandomAccessSource): OpenedEbook = when (sniff(src)) {
        EbookSniff.TOPAZ -> throw EbookException(EbookRejection.TOPAZ, "Topaz")
        EbookSniff.KFX -> throw EbookException(EbookRejection.KFX, "KFX")
        EbookSniff.MOBI -> OpenedEbook(MobiBook.open(src), EbookIdentity.fileDigest(src))
        EbookSniff.FB2 -> {
            if (src.size > MAX_FB2_BYTES) throw EbookException(EbookRejection.DAMAGED, "FB2 too large")
            val bytes = src.readFully(0, src.size.toInt())
            OpenedEbook(Fb2Book.open(bytes), EbookIdentity.fileDigest(src), bytes)
        }
        EbookSniff.ZIP -> {
            val zip = try { ZipReader.open(src) } catch (e: app.fernreader.core.epub.zip.ZipFormatException) { throw EbookException(EbookRejection.DAMAGED, "bad archive: ${e.message}") }
            openFb2Archive(zip)
        }
        EbookSniff.PALMDOC -> throw EbookException(EbookRejection.DAMAGED, "PalmDOC text")
        EbookSniff.OTHER -> throw EbookException(EbookRejection.DAMAGED, "not a MOBI or FB2 file")
    }

    /**
     * The FB2 document of an archive (.fbz, .fb2.zip): its first `.fb2` entry, read whole. Identity digest: the archive's
     * central directory digest. Throws [EbookException] ([EbookRejection.DAMAGED]) when there is none or it can't be read.
     */
    fun openFb2Archive(zip: ZipReader): OpenedEbook {
        val entry = fb2Entry(zip) ?: throw EbookException(EbookRejection.DAMAGED, "no .fb2 in the archive")
        if (entry.size > MAX_FB2_BYTES) throw EbookException(EbookRejection.DAMAGED, "FB2 too large")
        val bytes = try { zip.readBytes(entry, MAX_FB2_BYTES) } catch (e: app.fernreader.core.epub.zip.ZipFormatException) { throw EbookException(EbookRejection.DAMAGED, "bad entry: ${e.message}") }
        return OpenedEbook(Fb2Book.open(bytes), zip.centralDirectoryDigest, bytes)
    }

    /** Whether an archive is an FB2 archive rather than an EPUB: it has a `.fb2` entry and no EPUB package. */
    fun isFb2Archive(zip: ZipReader): Boolean =
        fb2Entry(zip) != null && zip.entry("META-INF/container.xml") == null && zip.entries.none { it.name.endsWith(".opf", ignoreCase = true) }
}

/** Title for the library: the book's own, else the file name without its extension (`.fb2.zip` counts as one). */
fun ebookTitle(meta: EbookMetadata, path: String): String {
    meta.title?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    val name = path.substringAfterLast('/')
    return if (name.endsWith(".fb2.zip", ignoreCase = true)) name.dropLast(8) else name.substringBeforeLast('.')
}
