package app.fernreader.core.ebook.mobi

/** mobi.js `decompressPalmDOC`, byte for byte (an out-of-range back reference gives 0, as `Uint8Array.from([undefined])`). */
internal fun decompressPalmDoc(a: ByteArray): ByteArray {
    val out = ByteBuf(a.size * 2)
    var i = 0
    while (i < a.size) {
        val byte = a[i].toInt() and 0xff
        when {
            byte == 0 -> out.add(0)
            byte <= 8 -> { // copy the next 1-8 bytes (fewer at the end of the record)
                val from = i + 1
                i += byte
                out.add(a, minOf(from, a.size), minOf(i + 1, a.size))
            }
            byte <= 0x7f -> out.add(byte)
            byte <= 0xbf -> {
                val next = if (i + 1 < a.size) a[i + 1].toInt() and 0xff else 0
                i++
                val bytes = (byte shl 8) or next
                val distance = (bytes and 0x3fff) ushr 3
                val length = (bytes and 7) + 3
                repeat(length) { val at = out.size - distance; out.add(if (distance > 0 && at >= 0) out[at] else 0) }
            }
            else -> { out.add(32); out.add(byte xor 0x80) }
        }
        i++
    }
    return out.toArray()
}

/**
 * mobi.js `huffcdic`: the HUFF table and the CDIC dictionary from the records after [huffRecord]. Decompression is
 * bounded where mobi.js would hang or overflow on hostile input (a zero code length, a dictionary entry that refers to
 * itself): those are damaged files.
 */
internal class HuffCdic(huffRecord: ByteArray, cdicRecords: List<ByteArray>) {
    private val found = BooleanArray(256)
    private val codeLen = IntArray(256)
    private val value = LongArray(256)
    private val min = LongArray(34)
    private val max = LongArray(34)
    private val dict = ArrayList<ByteArray>()
    private val dictDone = ArrayList<Boolean>()
    private val expanding = HashSet<Int>()

    init {
        if (huffRecord.str(0, 4) != "HUFF") damaged("Invalid HUFF record")
        val offset1 = huffRecord.u32(8).toInt()
        val offset2 = huffRecord.u32(12).toInt()
        for (i in 0 until 256) {
            val x = huffRecord.u32(offset1 + i * 4)
            found[i] = (x and 0x80) != 0L
            codeLen[i] = (x and 0x1f).toInt()
            value[i] = x ushr 8
        }
        for (i in 0 until 32) {
            min[i + 1] = huffRecord.u32(offset2 + i * 8)
            max[i + 1] = huffRecord.u32(offset2 + i * 8 + 4)
        }
        for (record in cdicRecords) {
            if (record.str(0, 4) != "CDIC") damaged("Invalid CDIC record")
            val length = record.u32(4).toInt()
            val numEntries = record.u32(8)
            val codeLength = record.u32(12).toInt()
            val n = minOf(1L shl (codeLength and 31), numEntries - dict.size).toInt()
            val buffer = record.jsSlice(length)
            for (i in 0 until n) {
                val offset = buffer.u16(i * 2)
                val x = buffer.u16(offset)
                dict += buffer.jsSlice(offset + 2, offset + 2 + (x and 0x7fff))
                dictDone += (x and 0x8000) != 0
            }
        }
    }

    fun decompress(data: ByteArray): ByteArray = ByteBuf(data.size * 4).also { decompress(data, it, 0) }.toArray()

    private fun decompress(data: ByteArray, out: ByteBuf, depth: Int) {
        if (depth > MAX_DEPTH) damaged("HUFF/CDIC entries nested too deep")
        val bitLength = data.size.toLong() * 8
        var i = 0L
        while (i < bitLength) {
            val bits = read32(data, i)
            val top = (bits ushr 24).toInt()
            var len = codeLen[top]
            var v = value[top]
            if (!found[top]) {
                while (len <= 32 && (bits ushr (32 - len)) < min[len]) len++
                if (len > 32) damaged("bad HUFF code")
                v = max[len]
            }
            if (len == 0) damaged("zero-length HUFF code")
            i += len
            if (i > bitLength) break
            val code = v - (bits ushr (32 - len))
            if (code < 0 || code >= dict.size) damaged("HUFF code out of range")
            val c = code.toInt()
            if (!dictDone[c]) {
                // The entry is itself compressed: expand it once and keep the result, as mobi.js does. An entry that
                // refers to itself would recurse until mobi.js's stack overflows: damaged.
                if (!expanding.add(c)) damaged("HUFF/CDIC entry refers to itself")
                val sub = ByteBuf(dict[c].size * 4)
                decompress(dict[c], sub, depth + 1)
                expanding.remove(c)
                dict[c] = sub.toArray()
                dictDone[c] = true
            }
            out.add(dict[c])
        }
    }

    /** 32 bits from bit [from], big-endian, missing bytes as 0 (mobi.js `read32Bits`). */
    private fun read32(a: ByteArray, from: Long): Long {
        val startByte = (from shr 3).toInt()
        val end = from + 32
        val endByte = (end shr 3).toInt()
        var bits = 0L
        for (i in startByte..endByte) bits = (bits shl 8) or (if (i < a.size) a[i].toLong() and 0xff else 0L)
        return (bits ushr (8 - (end and 7).toInt())) and 0xffffffffL
    }

    private companion object { const val MAX_DEPTH = 32 }
}
