package app.fernreader.core.ebook

import app.fernreader.core.epub.zip.ByteArraySource
import java.io.File

/** The books tools/gen_ebooks.py writes (generated before the tests run, see build.gradle.kts). */
object TestEbooks {
    val dir: File get() = File(System.getProperty("ebooks.dir") ?: error("ebooks.dir not set"))
    fun file(name: String) = File(dir, name).also { require(it.isFile) { "missing test book $it" } }
    fun bytes(name: String) = file(name).readBytes()
    fun open(name: String): OpenedEbook = EbookFiles.open(ByteArraySource(bytes(name)))
    fun rejection(name: String): EbookRejection? = try { open(name); null } catch (e: EbookException) { e.rejection }
}
