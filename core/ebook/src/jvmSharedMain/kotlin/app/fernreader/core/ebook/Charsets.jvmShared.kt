package app.fernreader.core.ebook

import app.fernreader.core.ebook.mobi.decodeCp1252
import java.nio.charset.Charset

private val LATIN1 = setOf("iso-8859-1", "iso8859-1", "latin1", "latin-1", "l1", "us-ascii", "ascii", "cp1252", "windows-1252", "x-cp1252", "cp819", "ibm819")

internal actual fun decodeCharset(bytes: ByteArray, label: String): String? {
    val l = label.trim().lowercase()
    if (l in LATIN1) return decodeCp1252(bytes)
    return try { String(bytes, Charset.forName(l)) } catch (e: Exception) { null }
}
