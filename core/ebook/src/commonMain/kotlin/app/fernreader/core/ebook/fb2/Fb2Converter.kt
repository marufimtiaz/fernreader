package app.fernreader.core.ebook.fb2

import app.fernreader.core.epub.markup.XmlElement

/**
 * fb2.js `FB2Converter` as markup: the same rules (`STYLE`, `TABLE`, `POEM`, `SECTION`, `BODY`) decide which FB2
 * elements become which XHTML elements and which are dropped (with their text), and text is kept wherever the converter
 * keeps it (every text node of a converted element, whitespace included; a stanza's `v` lines after its other content).
 * Attributes other than `id`, `class` and the copied table ones are left out: they carry no text.
 */
internal class Fb2Converter {
    sealed interface Rule
    /** A converter method: `image`, `anchor` or `stanza`. */
    class Handler(val name: String) : Rule
    /** `[tag, opts, attrs]`: [self] = `'self'` (children use the same rules), else [children] (null = none: text only). */
    class El(val tag: String, val self: Boolean = false, val attrs: List<String> = emptyList(), val children: (() -> Map<String, Rule>)? = null) : Rule

    /** The whole document a section's string becomes (fb2.js `template`), around [element]'s markup. */
    fun document(element: String): String = "<html xmlns=\"http://www.w3.org/1999/xhtml\"><head></head><body>$element</body></html>"

    fun convert(node: XmlElement, def: Map<String, Rule>): String = StringBuilder().also { convertElement(node, def, it) }.toString()

    /** `convert(body, { body: ['body', BODY] })`, plus the `notesBodyType` class of a further body. */
    fun convertBody(body: XmlElement, notes: Boolean): String {
        val sb = StringBuilder()
        open(sb, "body", body, listOf("body") + if (notes) listOf("notesBodyType") else emptyList(), emptyList())
        children(body, BODY, sb)
        sb.append("</body>")
        return sb.toString()
    }

    private fun convertElement(node: XmlElement, def: Map<String, Rule>?, sb: StringBuilder) {
        when (val d = def?.get(node.name) ?: return) {
            is Handler -> when (d.name) {
                "image" -> sb.append("<img/>")
                "anchor" -> {
                    open(sb, "a", node, listOf(node.name), emptyList())
                    children(node, STYLE, sb)
                    sb.append("</a>")
                }
                "stanza" -> stanza(node, sb)
            }
            is El -> {
                open(sb, d.tag, node, listOf(node.name), d.attrs)
                children(node, if (d.self) def else d.children?.invoke(), sb)
                close(sb, d.tag)
            }
        }
    }

    private fun children(node: XmlElement, def: Map<String, Rule>?, sb: StringBuilder) {
        for (c in node.children) when (c) {
            is String -> escape(c, sb)
            is XmlElement -> convertElement(c, def, sb)
        }
    }

    /** fb2.js `stanza`: the stanza's title and subtitle (and its text nodes), then each `v` line's text and a line break. */
    private fun stanza(node: XmlElement, sb: StringBuilder) {
        open(sb, "p", node, listOf(node.name), emptyList())
        children(node, STANZA, sb)
        for (c in node.children) if (c is XmlElement && c.name == "v") { escape(c.text(), sb); sb.append("<br/>") }
        sb.append("</p>")
    }

    private fun open(sb: StringBuilder, tag: String, node: XmlElement, classes: List<String>, attrs: List<String>) {
        sb.append('<').append(tag)
        node.attr("id")?.takeIf { it.isNotEmpty() }?.let { sb.append(" id=\"").append(attr(it)).append('"') }
        sb.append(" class=\"").append(attr(classes.joinToString(" "))).append('"')
        for (a in attrs) node.attrs.firstOrNull { it.name == a }?.value?.takeIf { it.isNotEmpty() }?.let { sb.append(' ').append(a).append("=\"").append(attr(it)).append('"') }
        sb.append('>')
    }

    private fun close(sb: StringBuilder, tag: String) { sb.append("</").append(tag).append('>') }

    private fun escape(s: String, sb: StringBuilder) {
        for (ch in s) when (ch) { '&' -> sb.append("&amp;"); '<' -> sb.append("&lt;"); '>' -> sb.append("&gt;"); else -> sb.append(ch) }
    }

    private fun attr(s: String) = buildString { for (ch in s) when (ch) { '&' -> append("&amp;"); '"' -> append("&quot;"); '<' -> append("&lt;"); else -> append(ch) } }

    companion object {
        private val CELL = listOf("colspan", "rowspan", "align", "valign")

        val STYLE: Map<String, Rule> by lazy {
            mapOf(
                "strong" to El("strong", self = true), "emphasis" to El("em", self = true), "style" to El("span", self = true),
                "a" to Handler("anchor"), "strikethrough" to El("s", self = true), "sub" to El("sub", self = true),
                "sup" to El("sup", self = true), "code" to El("code", self = true), "image" to Handler("image"),
            )
        }
        private val TABLE: Map<String, Rule> by lazy {
            mapOf("tr" to El("tr", attrs = listOf("align"), children = { mapOf("th" to El("th", attrs = CELL, children = { STYLE }), "td" to El("td", attrs = CELL, children = { STYLE })) }))
        }
        private val TITLE: Map<String, Rule> by lazy { mapOf("p" to El("h1", children = { STYLE }), "empty-line" to El("br")) }
        private val POEM: Map<String, Rule> by lazy {
            mapOf(
                "epigraph" to El("blockquote", children = { SECTION }), // POEM['epigraph'].push(SECTION)
                "subtitle" to El("h2", children = { STYLE }), "text-author" to El("p", children = { STYLE }),
                "date" to El("p", children = { STYLE }), "stanza" to Handler("stanza"),
            )
        }
        val SECTION: Map<String, Rule> by lazy {
            mapOf(
                "title" to El("header", children = { TITLE }), "epigraph" to El("blockquote", self = true), "image" to Handler("image"),
                "annotation" to El("aside"), "section" to El("section", self = true), "p" to El("p", children = { STYLE }),
                "poem" to El("blockquote", children = { POEM }), "subtitle" to El("h2", children = { STYLE }),
                "cite" to El("blockquote", self = true), "empty-line" to El("br"), "table" to El("table", children = { TABLE }),
                "text-author" to El("p", children = { STYLE }),
            )
        }
        val BODY: Map<String, Rule> by lazy {
            mapOf(
                "image" to Handler("image"), "title" to El("section", children = { TITLE }),
                "epigraph" to El("section", children = { SECTION }), "section" to El("section", children = { SECTION }),
            )
        }
        /** The rules `stanza` converts a stanza's own children with. */
        private val STANZA: Map<String, Rule> by lazy {
            mapOf("title" to El("header", children = { mapOf("p" to El("strong", children = { STYLE }), "empty-line" to El("br")) }), "subtitle" to El("p", children = { STYLE }))
        }
    }
}
