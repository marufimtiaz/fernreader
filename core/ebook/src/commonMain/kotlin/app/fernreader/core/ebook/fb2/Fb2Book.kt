package app.fernreader.core.ebook.fb2

import app.fernreader.core.ebook.Ebook
import app.fernreader.core.ebook.EbookException
import app.fernreader.core.ebook.EbookKind
import app.fernreader.core.ebook.EbookMetadata
import app.fernreader.core.ebook.EbookRejection
import app.fernreader.core.ebook.decodeCharset
import app.fernreader.core.epub.markup.XmlElement
import app.fernreader.core.epub.markup.XmlTree
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * An FB2 document read the way foliate-js `fb2.js` reads it (reader-web/vendor/foliate-js/fb2.js at
 * [app.fernreader.core.ebook.CONVERTER_COMMIT]): the same decoding (UTF-8, or the XML declaration's encoding), the same
 * sections (each top-level element of the first `<body>` the converter keeps, then one per further `<body>`, the notes)
 * and the same element mapping, so [sectionMarkup] has the text of the document the converter's `createDocument()`
 * builds. [bytes] is the `.fb2` itself (for `.fbz` / `.fb2.zip`, the archive's first `*.fb2` entry, as foliate's `makeBook`).
 *
 * Rejected as [EbookRejection.DAMAGED]: a document that is not well-formed XML (the browser's parser fails on it and the
 * converter would show its error page), one with no `<body>` (the converter throws), or one with no section at all.
 */
class Fb2Book private constructor(private val root: XmlElement) : Ebook {
    override val kind get() = EbookKind.FB2

    private val description = root.elements().firstOrNull { local(it) == "description" }

    override val identifier: String? = text(first(root, "document-info", "id")).ifEmpty { null }

    override val metadata: EbookMetadata by lazy {
        val seq = first(root, "title-info", "sequence")
        EbookMetadata(
            title = text(first(root, "title-info", "book-title")).ifEmpty { null },
            authors = all(root, "title-info", "author").map(::person).filter { it.isNotEmpty() },
            language = text(first(root, "title-info", "lang")).ifEmpty { null },
            description = first(root, "title-info", "annotation")?.let { normalize(it.text()) }?.ifEmpty { null },
            series = seq?.attr("name")?.let(::normalize)?.ifEmpty { null },
            seriesIndex = seq?.attr("number")?.let(::normalize)?.ifEmpty { null },
        )
    }

    /** `getElementsByTagName('binary')` by id; a later one with the same id wins, as in the converter's Map. */
    private val binaries: Map<String, XmlElement> by lazy {
        HashMap<String, XmlElement>().apply { for (b in root.descendants()) if (b.name == "binary") b.attr("id")?.let { put(it, b) } }
    }

    private val sections: List<() -> String> by lazy {
        val bodies = root.descendants().filter { local(it) == "body" }.toList()
        val first = bodies.firstOrNull() ?: throw EbookException(EbookRejection.DAMAGED, "no <body>")
        val conv = Fb2Converter()
        // first body: one section per element the BODY rules keep; the others: one section each, the whole body
        first.elements().filter { Fb2Converter.BODY[it.name] != null }.map { el -> { conv.document(conv.convert(el, Fb2Converter.BODY)) } } +
            bodies.drop(1).map { b -> { conv.document(conv.convertBody(b, notes = true)) } }
    }

    override val sectionCount: Int get() = sections.size

    override fun sectionMarkup(index: Int): String? = sections.getOrNull(index)?.invoke()

    /** `coverpage image`'s `#id` binary, decoded; null for none, an external one, or one that is not valid base64. */
    @OptIn(ExperimentalEncodingApi::class)
    override fun coverBytes(): ByteArray? {
        val img = first(root, "coverpage", "image") ?: return null
        return binary(href(img) ?: return null)
    }

    /** The bytes of the binary an `l:href="#id"` names (C-120's image viewer, the cover); null when there is none. */
    @OptIn(ExperimentalEncodingApi::class)
    fun binary(href: String): ByteArray? {
        val id = href.split('#').getOrNull(1)?.takeIf { it.isNotEmpty() } ?: return null
        val b = binaries[id] ?: return null
        return try { Base64.Default.decode(b.text().filterNot { it.isWhitespace() }) } catch (e: IllegalArgumentException) { null }
    }

    /** The content type of binary [id], for serving it. */
    fun binaryType(id: String): String? = binaries[id]?.attr("content-type")

    companion object {
        private val XML_ENCODING = Regex("""^<\?xml\s+version\s*=\s*["']1.\d+"\s+encoding\s*=\s*["']([A-Za-z0-9._-]*)["']""")
        private val DECL_ENCODING = Regex("""^<\?xml[^>]*?\sencoding\s*=\s*["']([A-Za-z0-9._-]+)["']""")
        /** An entity the browser's XML parser does not know (no DTD): a fatal error there. */
        private val ENTITY = Regex("&([A-Za-z_][\\w.-]*);")
        private val XML_ENTITIES = setOf("amp", "lt", "gt", "quot", "apos")

        /** Parses [bytes]; throws [EbookException] ([EbookRejection.DAMAGED]) for a document the converter cannot show. */
        fun open(bytes: ByteArray): Fb2Book {
            val text = decode(bytes)
            ENTITY.find(text)?.let { m -> if (m.groupValues[1] !in XML_ENTITIES) throw EbookException(EbookRejection.DAMAGED, "unknown entity &${m.groupValues[1]};") }
            val doc = XmlTree.parse(text)
            val root = doc.root ?: throw EbookException(EbookRejection.DAMAGED, "no root element")
            if (!doc.wellFormed) throw EbookException(EbookRejection.DAMAGED, "not well-formed: ${doc.errors.firstOrNull()}")
            if (root.descendants().none { local(it) == "body" }) throw EbookException(EbookRejection.DAMAGED, "no <body>")
            return Fb2Book(root).also { if (it.sectionCount == 0) throw EbookException(EbookRejection.DAMAGED, "no sections") }
        }

        /** Whether [head] (the file's first bytes) looks like an FB2 document: XML whose root is `FictionBook`. */
        fun looksLikeFb2(head: ByteArray): Boolean {
            val s = head.decodeToString().removePrefix("﻿")
            if (!s.trimStart().startsWith("<")) return false
            return Regex("<(?:[A-Za-z_][\\w.-]*:)?FictionBook[\\s>]").containsMatchIn(s)
        }

        /** fb2.js `parseXML`: UTF-8, unless the XML declaration names another encoding (BOM dropped as `TextDecoder` does). */
        internal fun decode(bytes: ByteArray): String {
            val utf8 = bytes.decodeToString().removePrefix("﻿")
            val enc = (XML_ENCODING.find(utf8) ?: DECL_ENCODING.find(utf8))?.groupValues?.get(1)?.lowercase()
            if (enc == null || enc == "utf-8" || enc == "utf8") return utf8
            return decodeCharset(bytes, enc)?.removePrefix("﻿") ?: utf8
        }

        internal fun local(e: XmlElement) = e.name.substringAfter(':')

        /** `querySelector('<a> <b>')`: the first [b] in document order with an [a] ancestor. */
        internal fun first(root: XmlElement, a: String, b: String): XmlElement? = all(root, a, b).firstOrNull()

        internal fun all(root: XmlElement, a: String, b: String): List<XmlElement> {
            val out = ArrayList<XmlElement>()
            val seen = HashSet<XmlElement>()
            for (anc in root.descendants().filter { local(it) == a }) for (d in anc.descendants()) if (local(d) == b && seen.add(d)) out += d
            // document order: descendants are visited per ancestor; nested ancestors could reorder, so sort by position
            return out.sortedBy { it.start }
        }

        /** fb2.js `normalizeWhitespace`: runs of tab, newline, form feed, CR and space to one space, trimmed. */
        internal fun normalize(s: String?): String = s?.replace(Regex("[\\t\\n\\u000C\\r ]+"), " ")?.trim('\t', '\n', '\u000C', '\r', ' ') ?: ""

        private fun text(e: XmlElement?): String = normalize(e?.text())

        /** fb2.js `getPerson`: the nickname, else first, middle and last name. */
        private fun person(e: XmlElement): String {
            fun part(n: String) = text(e.descendants().firstOrNull { local(it) == n })
            part("nickname").takeIf { it.isNotEmpty() }?.let { return it }
            return listOf(part("first-name"), part("middle-name"), part("last-name")).filter { it.isNotEmpty() }.joinToString(" ")
        }

        /** The xlink `href` of an FB2 element (any prefix bound to xlink; `l:` and `xlink:` in practice). */
        internal fun href(e: XmlElement): String? =
            e.attrs.firstOrNull { it.localName == "href" && it.name.contains(':') }?.value
    }
}
