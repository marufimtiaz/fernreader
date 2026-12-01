package app.fernreader.core.ebook

/**
 * [bytes] decoded as the WHATWG encoding [label] names (what `new TextDecoder(label)` does), or null for a label this
 * platform does not know. Latin-1 labels mean windows-1252, as in the browser.
 */
internal expect fun decodeCharset(bytes: ByteArray, label: String): String?
