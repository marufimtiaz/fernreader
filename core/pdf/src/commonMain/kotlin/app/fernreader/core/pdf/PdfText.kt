package app.fernreader.core.pdf

/**
 * C-118 (5), (6) / ADR 0002 part 5: a page's text (PdfDocument.text) as words. A word hyphenated at a line end comes
 * from PDFium either with the hyphen marked (U+FFFE in place of the hyphen and the line break: "docu\uFFFEment", what
 * PDFium makes of a hyphen it finds at a line end) or as printed ("docu-", line break, "ment"). Either is a *join*: a
 * hyphen mark right after a letter, or a printed hyphen right after a letter and then a line break, followed by a
 * lower-case letter. A join is part of its word (a long press selects all of "docu-ment"), is left out of copied and
 * shared text ("document"), and the search index sees the word whole. A marked hyphen that is not a join (an upper-case
 * letter follows) is copied as "-".
 *
 * Char indices are never shifted for locators: a `pdf:` range is always PDFium's own indices. Only the texts made here
 * differ from the page's ([copy], [forIndex]), and [IndexText] maps its offsets back.
 */
object PdfText {
    /** Printed hyphens that may end a line inside a word: ASCII, Unicode hyphen. A line break must follow them. */
    private fun isHyphen(c: Char) = c == '-' || c == '\u2010'

    /** Hyphen marks: PDFium's line-end hyphen (U+FFFE) and the soft hyphen; no line break needed after them. */
    private fun isMark(c: Char) = c == '\uFFFE' || c == '\u00AD'

    /** Where the word continues after a join starting at [i] (the hyphen), or -1 when [i] does not start one. */
    fun joinEnd(text: String, i: Int): Int {
        if (i <= 0 || i >= text.length || !text[i - 1].isLetter()) return -1
        val mark = isMark(text[i])
        if (!mark && !isHyphen(text[i])) return -1
        var j = i + 1
        if (j < text.length && text[j] == '\r') j++
        if (j < text.length && text[j] == '\n') j++
        if (j == i + 1 && !mark) return -1 // a printed hyphen with no line break after it is a real one
        return if (j < text.length && text[j].isLetter() && text[j].isLowerCase()) j else -1
    }

    /** A letter or digit, or an apostrophe between two of them ("don't"). */
    private fun isWordChar(text: String, i: Int): Boolean {
        val c = text[i]
        if (c.isLetterOrDigit()) return true
        if (c != '\'' && c != '\u2019') return false
        return i > 0 && i + 1 < text.length && text[i - 1].isLetterOrDigit() && text[i + 1].isLetterOrDigit()
    }

    /**
     * The word around char [i] as chars [first, last] (inclusive), joins included: a long press. A char that is not part of
     * a word (punctuation, a symbol) is a word of its own; whitespace, or [i] outside the text, is none (null).
     */
    fun wordAt(text: String, i: Int): IntRange? {
        if (i !in text.indices || text[i].isWhitespace() || text[i] == '\u0000') return null
        if (!isWordChar(text, i)) {
            // the hyphen of a join (or its break) belongs to the word around it
            joinStartAt(text, i)?.let { return wordAt(text, it - 1) }
            return i..i
        }
        var first = i
        while (true) {
            if (first > 0 && isWordChar(text, first - 1)) { first--; continue }
            // "docu-\r\n|ment": step back over the join
            val h = joinBefore(text, first)
            if (h > 0) { first = h - 1; continue }
            break
        }
        var last = i
        while (true) {
            if (last + 1 < text.length && isWordChar(text, last + 1)) { last++; continue }
            val e = joinEnd(text, last + 1)
            if (e > 0) { last = e; continue }
            break
        }
        return first..last
    }

    /** The hyphen of the join whose continuation starts at [i], or -1. */
    private fun joinBefore(text: String, i: Int): Int {
        var j = i - 1
        if (j >= 0 && text[j] == '\n') j--
        if (j >= 0 && text[j] == '\r') j--
        if (j == i - 1) return -1
        return if (joinEnd(text, j) == i) j else -1
    }

    /** The hyphen of the join that char [i] (its hyphen, CR or LF) belongs to, or null. */
    private fun joinStartAt(text: String, i: Int): Int? {
        for (h in maxOf(0, i - 2)..i) if (joinEnd(text, h).let { it > i }) return h
        return null
    }

    /**
     * Chars [start, end) of [text] as the user copies or shares them: joins left out, line breaks as `\n`, control
     * characters other than tabs as spaces.
     */
    fun copy(text: String, start: Int, end: Int): String {
        val s = start.coerceIn(0, text.length)
        val e = end.coerceIn(s, text.length)
        val b = StringBuilder(e - s)
        var i = s
        while (i < e) {
            val j = joinEnd(text, i)
            if (j > 0 && j <= e) { i = j; continue }
            val c = text[i]
            when {
                c == '\r' -> { b.append('\n'); if (i + 1 < e && text[i + 1] == '\n') i++ }
                c == '\n' || c == '\t' -> b.append(c)
                c == '\uFFFE' -> b.append('-') // a marked line-end hyphen that is not a join
                c == '\u00AD' -> Unit // a soft hyphen not at a join is invisible
                c < ' ' || c == '\uFFFF' -> b.append(' ')
                else -> b.append(c)
            }
            i++
        }
        return b.toString()
    }

    /**
     * The page's text as the search index stores it, the same length as [text]: each joined word is written whole and
     * the chars its join took are spaces after it ("docu-\r\nment" -> "document   "). [IndexText.rawStart] and
     * [IndexText.rawEnd] turn a hit's offsets back into the page's char indices.
     */
    fun forIndex(text: String): IndexText {
        if (text.indices.none { joinEnd(text, it) > 0 }) return IndexText(text, null)
        val out = CharArray(text.length)
        val map = IntArray(text.length)
        var o = 0
        var pad = 0 // spaces owed after the current word
        var i = 0
        while (i < text.length) {
            val j = joinEnd(text, i)
            if (j > 0) { pad += j - i; i = j; continue }
            if (pad > 0 && !isWordChar(text, i)) {
                // the word ended: its spaces map onto its last char, so an end after it maps right after that char
                val lastRaw = map[o - 1]
                repeat(pad) { out[o] = ' '; map[o] = lastRaw; o++ }
                pad = 0
            }
            out[o] = text[i]; map[o] = i; o++; i++
        }
        if (pad > 0) { val lastRaw = map[o - 1]; repeat(pad) { out[o] = ' '; map[o] = lastRaw; o++ } }
        return IndexText(String(out), map)
    }

    /** [text], the indexed text; [map] its char -> the page's char (null: the same). */
    class IndexText internal constructor(val text: String, private val map: IntArray?) {
        /** The page's char index where indexed offset [i] starts (a hit's start is always a word's first char). */
        fun rawStart(i: Int): Int = if (map == null || i !in map.indices) i else map[i]

        /** The page's end index (exclusive) for indexed end offset [end] (exclusive). */
        fun rawEnd(end: Int): Int = if (map == null || end <= 0 || end > map.size) end else map[end - 1] + 1
    }
}
