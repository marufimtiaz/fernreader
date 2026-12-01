package app.fernreader.core.ebook

/**
 * Version of the converted documents this module mirrors: foliate-js `mobi.js` and `fb2.js` at the commit in
 * reader-web/vendor/foliate-js/VERSION (also [CONVERTER_COMMIT]), with the patches listed in PATCHES.md. Highlights and
 * bookmarks are CFIs into the converted documents, and search hits are offsets into their text, so a converter update
 * is a locator migration (C-131 (2)): bump this together with reader-web's `CONVERTER_VERSION`, migrate stored
 * locators of MOBI and FB2 books, and the session digests ([EbookIdentity.sessionDigest]) change, which rebuilds
 * the search indexes and the cached page data.
 */
const val CONVERTER_VERSION = 1

/** The foliate-js commit the converters come from (reader-web/vendor/foliate-js/VERSION). */
const val CONVERTER_COMMIT = "78914aef4466eb960965702401634c2cb348e9b1"

/** C-131: the kinds of book this module reads. [MOBI] covers MOBI 6 and KF8 (.mobi, .azw, .azw3); [FB2] plain or zipped. */
enum class EbookKind { MOBI, FB2 }

/**
 * Why a file of one of these formats is not a book the app can show (C-131 (3)). Each is a scan failure with its own
 * reason and an open failure with its own message.
 */
enum class EbookRejection {
    /** Encrypted (Mobipocket or Kindle DRM): "This book is protected by DRM and can't be opened". */
    DRM,
    /** Amazon KFX (KF10), DRM-wrapped or not: no converter exists for it. */
    KFX,
    /** Amazon Topaz (.tpz, .azw1): page images and glyphs, no text the converter can read. */
    TOPAZ,
    /** Print replica (.azw4): a PDF inside a MOBI container. */
    PRINT_REPLICA,
    /** Truncated, corrupt, or not the format it claims; also MOBI variants the converter does not read (PalmDOC TEXtREAd). */
    DAMAGED,
}

class EbookException(val rejection: EbookRejection, message: String) : Exception(message)

/** [series] and [seriesIndex] only where the format records them (FB2 `sequence`); MOBI has none. */
data class EbookMetadata(
    val title: String?,
    val authors: List<String>,
    val language: String?,
    val description: String?,
    val series: String?,
    val seriesIndex: String?,
)

/**
 * An opened MOBI or FB2 file as foliate-js's converter sees it: one entry per section of the converter's `book.sections`
 * (same count and order), each with the markup of the document the converter creates for it (`createDocument()`), or
 * null for a section that has none (a KF8 skeleton without fragments). The markup's text is the text the reader's DOM
 * has (reader-web textpos.ts), so search hits and book pages computed from it address the reader's documents.
 */
interface Ebook {
    val kind: EbookKind
    /** What foliate reports as `book.metadata.identifier` (the MOBI header's uid; the FB2 `document-info id`), or null. */
    val identifier: String?
    val metadata: EbookMetadata
    val sectionCount: Int
    /** The section's markup; null for a section without a document. Throws for a section that cannot be decoded. */
    fun sectionMarkup(index: Int): String?
    /** The cover image's bytes as the converter's `getCover()` gives them; null when the book names none. */
    fun coverBytes(): ByteArray?
}
