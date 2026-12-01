package app.fernreader.core.ebook.mobi

import app.fernreader.core.ebook.Ebook
import app.fernreader.core.ebook.EbookException
import app.fernreader.core.ebook.EbookKind
import app.fernreader.core.ebook.EbookMetadata
import app.fernreader.core.ebook.EbookRejection
import app.fernreader.core.epub.markup.Entities
import app.fernreader.core.epub.zip.RandomAccessSource
import app.fernreader.core.epub.zip.readFully

/**
 * A MOBI file (MOBI 6, KF8, or a combined MOBI/KF8 file: .mobi, .azw, .azw3) read the way foliate-js `mobi.js` reads it
 * (reader-web/vendor/foliate-js/mobi.js at [app.fernreader.core.ebook.CONVERTER_COMMIT]): the same header choice (a
 * combined file's KF8 part when it opens), decompression, section split and section text, so [sectionMarkup] is the
 * string the converter's `createDocument()` parses. Reads records from [src] on demand; the caller closes [src].
 *
 * Rejected with an [EbookException]: encrypted books (DRM), print replica (a PDF in a MOBI container), PalmDOC
 * `TEXtREAd` files (mobi.js does not read them) and anything malformed.
 */
class MobiBook private constructor(private val src: RandomAccessSource, private val offsets: LongArray) : Ebook {
    private lateinit var headers: Headers
    /** Record offset of the active part (a combined file's KF8 part starts at its boundary record). */
    private var start = 0
    /** Resource records are counted from record 0's first resource index, also in a combined file's KF8 part (as mobi.js). */
    private var resourceStart = 0L
    private lateinit var decode: (ByteArray) -> String
    private lateinit var decompress: (ByteArray) -> ByteArray
    private var trailingEntries = 0
    private var multibyte = false

    /** True for KF8 (the `KF8` converter), false for MOBI 6 (`MOBI6`). */
    var isKf8 = false; private set

    override val kind get() = EbookKind.MOBI
    override val identifier: String? get() = headers.mobi.uid.toString()

    override val metadata: EbookMetadata by lazy {
        val m = headers.mobi; val x = headers.exth
        val title = Entities.decode(x?.title?.takeIf { it.isNotEmpty() } ?: decode(m.titleBytes)).let(::clean)
        EbookMetadata(
            title = title,
            authors = x?.creator.orEmpty().map { clean(Entities.decode(it)) }.filter { it.isNotEmpty() },
            language = x?.language?.firstOrNull()?.trim()?.ifEmpty { null } ?: m.language,
            description = x?.description?.let { clean(stripTags(Entities.decode(it))) }?.ifEmpty { null },
            series = null, seriesIndex = null,
        )
    }

    override val sectionCount: Int get() = sections.size

    override fun sectionMarkup(index: Int): String? = sections.getOrNull(index)?.invoke()

    /** mobi.js `getCover`: EXTH 201 (cover), else 202 (thumbnail), as a resource record. */
    override fun coverBytes(): ByteArray? {
        val x = headers.exth ?: return null
        val offset = x.coverOffset?.takeIf { it < 0xffffffffL } ?: x.thumbnailOffset?.takeIf { it < 0xffffffffL } ?: return null
        return resource(offset).takeIf { it.isNotEmpty() }
    }

    /**
     * Resource record [index] (counted from the first resource record) as `MOBI.loadResource` returns it, for the image
     * viewer (C-120) and the cover: images as they are; a font or media record's header is not removed (never asked for).
     */
    fun resource(index: Long): ByteArray {
        val r = resourceStart + index
        if (index < 0 || r >= offsets.size) return ByteArray(0)
        return record(r.toInt())
    }

    // ---- sections ----

    /** The decompressed text of every text record, concatenated (mobi.js MOBI6.init; KF8 loadRaw reads from it). */
    private val text: ByteArray by lazy {
        val out = ByteBuf(maxOf(4096, headers.palmdoc.numTextRecords * 4096))
        for (i in 0 until headers.palmdoc.numTextRecords) out.add(loadText(i))
        out.toArray()
    }

    private val sections: List<() -> String?> by lazy { if (isKf8) kf8Sections() else mobi6Sections() }

    private fun mobi6Sections(): List<() -> String?> {
        val array = text
        val str = latin1(array)
        val starts = ArrayList<Int>().apply { add(0); for (m in PAGEBREAK_BYTES.findAll(str)) add(m.range.first) }
        // `filepos` targets, unique by their digits as written, in number order (stable: first occurrence first)
        val filepos = LinkedHashSet<String>().apply { for (m in FILEPOS.findAll(str)) add(m.groupValues[1]) }
            .map { it to (it.trimStart('0').ifEmpty { "0" }.let { d -> if (d.length > 18) Long.MAX_VALUE else d.toLong() }) }.sortedBy { it.second }
        return starts.indices.map { i ->
            val s = starts[i]; val e = starts.getOrNull(i + 1) ?: array.size
            fun markup(): String {
                val raw = array.copyOfRange(s, e)
                val inSection = filepos.filter { it.second >= s && it.second < e }
                val bytes = if (inSection.isEmpty()) raw else ByteBuf(raw.size + inSection.size * 32).apply {
                    val offs = inSection.map { (it.second - s).toInt() }
                    add(raw, 0, offs[0])
                    inSection.forEachIndexed { k, (digits, _) ->
                        add("<a id=\"filepos$digits\"></a>".encodeToByteArray())
                        add(raw, offs[k], offs.getOrNull(k + 1) ?: raw.size)
                    }
                }.toArray()
                return PAGEBREAK.replace(decode(bytes), "")
            }
            ::markup
        }
    }

    private fun kf8Sections(): List<() -> String?> {
        val kf8 = headers.kf8 ?: damaged("no KF8 header")
        val skel = Kf8Index.read(kf8.skel, ::relRecord).table.map { e ->
            Skel(e.value(1, 0), e.value(6, 0), e.value(6, 1))
        }
        val frags = Kf8Index.read(kf8.frag, ::relRecord).table.map { e ->
            Frag(jsParseInt(e.name), e.value(6, 0), e.value(6, 1))
        }
        val out = ArrayList<() -> String?>(skel.size)
        var fragStart = 0
        for (sk in skel) {
            val fragEnd = fragStart + sk.numFrag.toInt()
            val own = frags.subList(minOf(fragStart, frags.size), minOf(maxOf(fragStart, fragEnd), frags.size))
            fragStart = fragEnd
            if (own.isEmpty()) { out += { null }; continue } // `{ linear: 'no' }`: no document
            out += { kf8Text(sk, own) }
        }
        return out
    }

    /** mobi.js KF8 `loadText`: the skeleton with each fragment inserted at its offset. */
    private fun kf8Text(sk: Skel, frags: List<Frag>): String {
        val length = sk.length + frags.sumOf { it.length }
        val raw = text.jsSlice(sk.offset.toIntClamped(), (sk.offset + length).toIntClamped())
        var skeleton = raw.jsSlice(0, sk.length.toIntClamped())
        for (f in frags) {
            val insert = f.insertOffset?.let { (it - sk.offset).toIntClamped() } ?: 0 // NaN: `slice(0, NaN)` is empty
            val off = (sk.length + f.offset).toIntClamped()
            val fragRaw = raw.jsSlice(off, (off.toLong() + f.length).toIntClamped())
            skeleton = skeleton.jsSlice(0, insert) + fragRaw + skeleton.jsSlice(insert)
        }
        return decode(skeleton)
    }

    private class Skel(val numFrag: Long, val offset: Long, val length: Long)
    private class Frag(val insertOffset: Long?, val offset: Long, val length: Long)

    // ---- records ----

    private fun record(abs: Int): ByteArray {
        if (abs < 0 || abs >= offsets.size) damaged("Record index out of bounds")
        val a = offsets[abs].coerceIn(0, src.size)
        val b = (if (abs + 1 < offsets.size) offsets[abs + 1] else src.size).coerceIn(0, src.size)
        if (b <= a) return ByteArray(0)
        if (b - a > MAX_RECORD) damaged("record $abs too large")
        return src.readFully(a, (b - a).toInt())
    }

    private fun relRecord(index: Long): ByteArray = record((start + index).toIntClamped())

    private fun loadText(index: Int): ByteArray {
        var a = relRecord(index + 1L)
        var len = a.size
        repeat(trailingEntries) {
            val l = varLenFromEnd(a, len)
            len = if (l == 0L) 0 else maxOf(0L, len - l).toInt() // `subarray(0, -0)` is empty
        }
        if (multibyte) {
            val l = (if (len > 0) a[len - 1].toInt() and 3 else 0) + 1
            len = maxOf(0, len - l)
        }
        if (len != a.size) a = a.copyOf(len)
        return decompress(a)
    }

    private fun setup() {
        val p = headers.palmdoc
        decode = decoderFor(headers.mobi.encoding)
        decompress = when (p.compression) {
            1 -> { b -> b }
            2 -> ::decompressPalmDoc
            17480 -> {
                val h = HuffCdic(relRecord(headers.mobi.huffcdic), (1 until headers.mobi.numHuffcdic).map { relRecord(headers.mobi.huffcdic + it) })
                h::decompress
            }
            else -> damaged("Unknown compression type")
        }
        trailingEntries = countBitsSet(headers.mobi.trailingFlags ushr 1)
        multibyte = (headers.mobi.trailingFlags and 1L) != 0L
    }

    companion object {
        /** Records larger than this are not a real MOBI's (text records are 4 KiB; images a few MiB). */
        const val MAX_RECORD = 64L shl 20

        private val PAGEBREAK_BYTES = Regex("<[\\t\\n\\u000B\\f\\r \\u00A0]*(?:mbp:)?pagebreak[^>]*>", RegexOption.IGNORE_CASE)
        /** JS `\s` over a decoded string: the Unicode spaces too. */
        private val PAGEBREAK = Regex("<[\\t\\n\\u000B\\f\\r \\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]*(?:mbp:)?pagebreak[^>]*>", RegexOption.IGNORE_CASE)
        private val FILEPOS = Regex("<[^<>]+filepos=['\"]?(\\d+)[^<>]*>", RegexOption.IGNORE_CASE)

        /**
         * Opens [src] like `new MOBI(...).open(file)`. Throws [EbookException]: [EbookRejection.DRM] for an encrypted book,
         * [EbookRejection.PRINT_REPLICA] for print replica, [EbookRejection.DAMAGED] for anything mobi.js could not open.
         * Reads headers only; sections are decompressed when first asked for.
         */
        fun open(src: RandomAccessSource): MobiBook {
            if (src.size < 78) damaged("too short for a PDB header")
            val head = src.readFully(0, 78)
            val magic = head.str(60, 8)
            if (magic != "BOOKMOBI") damaged(if (magic == "TEXtREAd") "PalmDOC text is not read by the converter" else "not a MOBI file")
            val n = head.u16(76)
            if (78L + n * 8L > src.size) damaged("record table past end")
            val table = src.readFully(78, n * 8)
            val offsets = LongArray(n) { table.u32(it * 8) }
            // a cut download: records that start past the end (mobi.js would read them as empty and show a broken book)
            if (offsets.any { it > src.size }) damaged("records past the end of the file (truncated)")
            val book = MobiBook(src, offsets)
            val first = book.record(0)
            book.headers = Headers.read(first)
            if (book.headers.palmdoc.encryption != 0) throw EbookException(EbookRejection.DRM, "encrypted (type ${book.headers.palmdoc.encryption})")
            book.resourceStart = book.headers.mobi.resourceStart
            var kf8 = book.headers.mobi.version >= 8
            if (!kf8) {
                val boundary = book.headers.exth?.boundary
                if (boundary != null && boundary < 0xffffffffL) {
                    // a combined MOBI/KF8 file: the KF8 part if its header reads, else the MOBI 6 part (as mobi.js)
                    val h = try { Headers.read(book.record(boundary.toIntClamped())) } catch (e: EbookException) { null }
                    if (h != null) {
                        if (h.palmdoc.encryption != 0) throw EbookException(EbookRejection.DRM, "encrypted KF8 part")
                        book.headers = h; book.start = boundary.toIntClamped(); kf8 = true
                    }
                }
            }
            book.isKf8 = kf8
            book.setup()
            if (book.isPrintReplica()) throw EbookException(EbookRejection.PRINT_REPLICA, "print replica")
            return book
        }

        /** Whether [src] starts like a MOBI (PDB type and creator `BOOKMOBI`, what mobi.js's `isMOBI` checks). */
        fun looksLikeMobi(head: ByteArray): Boolean = head.size >= 68 && head.str(60, 8) == "BOOKMOBI"
    }

    /** Print replica (.azw4): its first text record is the `%MOP` header of the embedded PDF. */
    private fun isPrintReplica(): Boolean {
        if (headers.palmdoc.numTextRecords < 1) return false
        val raw = try { relRecord(1) } catch (e: EbookException) { return false }
        if (raw.size >= 4 && raw.str(0, 4) == "%MOP") return true
        val t = try { loadText(0) } catch (e: EbookException) { return false }
        return t.size >= 4 && t.str(0, 4) == "%MOP"
    }
}

private fun Long.toIntClamped(): Int = coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()

/** JavaScript `parseInt(s)` (base 10); null for NaN. */
private fun jsParseInt(s: String): Long? {
    val t = s.trimStart()
    var i = 0
    val neg = t.startsWith('-')
    if (t.startsWith('-') || t.startsWith('+')) i++
    val digits = t.drop(i).takeWhile { it in '0'..'9' }
    if (digits.isEmpty()) return null
    val v = digits.take(18).toLong()
    return if (neg) -v else v
}

/** mobi.js `getVarLenFromEnd` over the first [len] bytes of [a]. */
private fun varLenFromEnd(a: ByteArray, len: Int): Long {
    var value = 0L
    for (i in maxOf(0, len - 4) until len) {
        val byte = a[i].toInt() and 0xff
        if (byte and 0x80 != 0) value = 0
        value = ((value shl 7) or (byte and 0x7f).toLong()) and 0xffffffffL
    }
    return value
}

private val TAG = Regex("<[^>]*>")
private val WS = Regex("\\s+")
private fun stripTags(s: String) = TAG.replace(s, " ")
private fun clean(s: String) = WS.replace(s, " ").trim()

/** Record 0 (or a KF8 part's first record): the PalmDOC, MOBI, EXTH and KF8 headers, as mobi.js `#getHeaders`. */
internal class Headers(val palmdoc: Palmdoc, val mobi: MobiHeader, val exth: Exth?, val kf8: Kf8Header?) {
    class Palmdoc(val compression: Int, val numTextRecords: Int, val encryption: Int)
    class MobiHeader(
        val length: Long, val encoding: Long, val uid: Long, val version: Long, val titleBytes: ByteArray, val language: String?,
        val resourceStart: Long, val huffcdic: Long, val numHuffcdic: Long, val exthFlag: Long, val trailingFlags: Long,
    )
    class Kf8Header(val fdst: Long, val frag: Long, val skel: Long, val guide: Long)

    companion object {
        fun read(buf: ByteArray): Headers {
            val palmdoc = Palmdoc(buf.u16(0), buf.u16(8), buf.u16(12))
            if (buf.str(16, 4) != "MOBI") {
                // an encrypted book's text is unreadable whatever its MOBI header says
                if (buf.size >= 14 && palmdoc.encryption != 0) throw EbookException(EbookRejection.DRM, "encrypted")
                damaged("Missing MOBI header")
            }
            val length = buf.u32(20); val encoding = buf.u32(28); val uid = buf.u32(32); val version = buf.u32(36)
            val titleOffset = buf.u32(84); val titleLength = buf.u32(88)
            val region = buf.u8(94); val lang = buf.u8(95)
            val resourceStart = buf.u32(108); val huffcdic = buf.u32(112); val numHuffcdic = buf.u32(116)
            val exthFlag = buf.u32(128); val trailingFlags = buf.u32(240); buf.u32(244) // indx: read like mobi.js (a short header fails)
            val title = buf.jsSlice(titleOffset.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), (titleOffset + titleLength).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            val names = MobiLanguages.table[lang]
            val language = names?.getOrNull(region shr 2) ?: names?.getOrNull(0)
            val mobi = MobiHeader(length, encoding, uid, version, title, language, resourceStart, huffcdic, numHuffcdic, exthFlag, trailingFlags)
            val exth = if (exthFlag and 0x40L != 0L) Exth.read(buf.jsSlice((length + 16).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()), encoding) else null
            val kf8 = if (version >= 8) Kf8Header(buf.u32(192), buf.u32(248), buf.u32(252), buf.u32(260)) else null
            return Headers(palmdoc, mobi, exth, kf8)
        }
    }
}

/** The EXTH records mobi.js reads (`EXTH_RECORD_TYPE`) that matter here; later single records replace earlier ones. */
internal class Exth(
    val creator: List<String>, val description: String?, val title: String?, val language: List<String>,
    val boundary: Long?, val coverOffset: Long?, val thumbnailOffset: Long?,
) {
    companion object {
        fun read(buf: ByteArray, encoding: Long): Exth {
            if (buf.str(0, 4) != "EXTH") damaged("Invalid EXTH header")
            val count = buf.u32(8)
            val decode = decoderFor(encoding)
            val creator = ArrayList<String>(); val language = ArrayList<String>()
            var description: String? = null; var title: String? = null
            var boundary: Long? = null; var cover: Long? = null; var thumb: Long? = null
            var offset = 12
            var i = 0L
            while (i < count) {
                val type = buf.u32(offset)
                val length = buf.u32(offset + 4)
                if (length < 8 || offset + length > buf.size) damaged("bad EXTH record")
                val data = buf.copyOfRange(offset + 8, offset + length.toInt())
                fun uint(): Long = when (data.size) { 4 -> data.u32(0); 2 -> data.u16(0).toLong(); else -> data.u8(0).toLong() }
                when (type) {
                    100L -> creator += decode(data)
                    103L -> description = decode(data)
                    121L -> boundary = uint()
                    201L -> cover = uint()
                    202L -> thumb = uint()
                    503L -> title = decode(data)
                    524L -> language += decode(data)
                    // the other types mobi.js knows are strings it never needs to fail on, or uints it does not use here
                    125L -> uint()
                }
                offset += length.toInt()
                i++
            }
            return Exth(creator, description, title, language, boundary, cover, thumb)
        }
    }
}
