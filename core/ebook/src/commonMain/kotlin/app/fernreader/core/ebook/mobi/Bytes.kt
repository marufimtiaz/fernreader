package app.fernreader.core.ebook.mobi

import app.fernreader.core.ebook.EbookException
import app.fernreader.core.ebook.EbookRejection

/** Malformed MOBI data: the file is reported as damaged (never a crash). */
internal fun damaged(message: String): Nothing = throw EbookException(EbookRejection.DAMAGED, message)

/** Big-endian reads that fail like mobi.js's `getUint` on a short buffer (it throws a RangeError). */
internal fun ByteArray.u8(at: Int): Int = if (at in indices) this[at].toInt() and 0xff else damaged("read past end at $at")
internal fun ByteArray.u16(at: Int): Int = if (at >= 0 && at + 2 <= size) (u8(at) shl 8) or u8(at + 1) else damaged("read past end at $at")
internal fun ByteArray.u32(at: Int): Long =
    if (at >= 0 && at + 4 <= size) (u8(at).toLong() shl 24) or (u8(at + 1).toLong() shl 16) or (u8(at + 2).toLong() shl 8) or u8(at + 3).toLong()
    else damaged("read past end at $at")

/** mobi.js `getString` over [len] bytes at [at] (UTF-8, as `TextDecoder()`), clamped like `slice`. */
internal fun ByteArray.str(at: Int, len: Int): String {
    val a = at.coerceIn(0, size); val b = (at + len).coerceIn(a, size)
    return decodeToString(a, b)
}

/** JavaScript `slice(start, end)` semantics: negative indices count from the end, everything clamped. */
internal fun ByteArray.jsSlice(start: Int, end: Int = size): ByteArray {
    fun norm(i: Int) = if (i < 0) maxOf(0, size + i) else minOf(i, size)
    val a = norm(start); val b = norm(end)
    return if (b <= a) ByteArray(0) else copyOfRange(a, b)
}

/** WHATWG windows-1252 (what `TextDecoder('windows-1252')` does: 0x80..0x9F per CP1252, its five holes as C1 controls). */
internal fun decodeCp1252(b: ByteArray): String = buildString(b.size) {
    for (x in b) { val v = x.toInt() and 0xff; append(if (v in 0x80..0x9F) CP1252_80_9F[v - 0x80] else v.toChar()) }
}

private const val CP1252_80_9F = "€\u0081‚ƒ„…†‡ˆ‰Š‹Œ\u008DŽ\u008F\u0090‘’“”•–—˜™š›œ\u009DžŸ"

/** mobi.js `getDecoder`: 1252 is windows-1252, everything else (65001 and unknown codes) UTF-8. */
internal fun decoderFor(encoding: Long): (ByteArray) -> String = if (encoding == 1252L) ::decodeCp1252 else { b -> b.decodeToString() }

/** Each byte as one char (mobi.js `rawBytesToString`): regexes over it find byte offsets. */
internal fun latin1(b: ByteArray): String = buildString(b.size) { for (x in b) append((x.toInt() and 0xff).toChar()) }

internal fun countBitsSet(x: Long): Int = (x and 0xffffffffL).countOneBits()

/** A growable byte buffer. */
internal class ByteBuf(capacity: Int = 4096) {
    var bytes = ByteArray(maxOf(16, capacity)); private set
    var size = 0; private set
    fun add(b: Int) { ensure(1); bytes[size++] = b.toByte() }
    fun add(src: ByteArray, from: Int = 0, to: Int = src.size) {
        if (to <= from) return
        ensure(to - from); src.copyInto(bytes, size, from, to); size += to - from
    }
    operator fun get(i: Int): Int = bytes[i].toInt() and 0xff
    fun toArray(): ByteArray = bytes.copyOf(size)
    private fun ensure(n: Int) {
        if (size + n <= bytes.size) return
        if (size.toLong() + n > MAX_BYTES) damaged("decompressed text larger than $MAX_BYTES bytes")
        var c = bytes.size.toLong()
        while (c < size + n) c *= 2
        bytes = bytes.copyOf(minOf(c, MAX_BYTES.toLong()).toInt())
    }
    companion object { const val MAX_BYTES = 256 shl 20 }
}
