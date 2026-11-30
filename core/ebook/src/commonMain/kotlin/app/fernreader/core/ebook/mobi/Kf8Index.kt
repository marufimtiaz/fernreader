package app.fernreader.core.ebook.mobi

/**
 * mobi.js `getIndexData`: an INDX index (KF8 skeleton and fragment tables) with its TAGX tag table and CNCX strings.
 * Loops that mobi.js would run for ever on hostile input (a variable-length value with no bytes, a zero mask) fail.
 */
internal class Kf8Index(val table: List<Entry>, val cncx: Map<Int, String>) {
    class Entry(val name: String, val tags: Map<Int, List<Long>>) {
        /** `tagMap[tag][i]`; a missing one is a TypeError in mobi.js: damaged. */
        fun value(tag: Int, i: Int): Long = tags[tag]?.getOrNull(i) ?: damaged("index entry $name has no tag $tag[$i]")
    }

    companion object {
        private const val MAX_ENTRIES = 1_000_000

        fun read(indxIndex: Long, record: (Long) -> ByteArray): Kf8Index {
            val indx = record(indxIndex)
            if (indx.str(0, 4) != "INDX") damaged("Invalid INDX record")
            val length = indx.u32(4).toInt()
            val numRecords = indx.u32(24)
            val encoding = indx.u32(28)
            val numCncx = indx.u32(52)
            val decode = decoderFor(encoding)

            val tagx = indx.jsSlice(length)
            if (tagx.str(0, 4) != "TAGX") damaged("Invalid TAGX section")
            val numTags = ((tagx.u32(4) - 12) / 4).toInt()
            val numControlBytes = tagx.u32(8).toInt()
            if (numTags < 0 || numTags > 1024) damaged("bad TAGX length")
            val tagTable = (0 until numTags).map { i -> IntArray(4) { k -> tagx.u8(12 + i * 4 + k) } }

            val cncx = HashMap<Int, String>()
            var cncxRecordOffset = 0
            for (i in 0 until numCncx) {
                val rec = record(indxIndex + numRecords + i + 1)
                var pos = 0
                while (pos < rec.size) {
                    val index = pos
                    val (value, len) = varLen(rec, pos)
                    if (len == 0) break
                    pos += len
                    cncx[cncxRecordOffset + index] = decode(rec.jsSlice(pos, (pos + value).toIntClamp()))
                    pos = (pos + value).toIntClamp()
                }
                cncxRecordOffset += 0x10000
            }

            val table = ArrayList<Entry>()
            for (i in 0 until numRecords) {
                val rec = record(indxIndex + 1 + i)
                if (rec.str(0, 4) != "INDX") damaged("Invalid INDX record")
                val idxt = rec.u32(20).toInt()
                val n = rec.u32(24)
                for (j in 0 until n) {
                    if (table.size >= MAX_ENTRIES) damaged("index too large")
                    val offset = rec.u16(idxt + 4 + 2 * j.toInt())
                    val nameLen = rec.u8(offset)
                    val name = rec.str(offset + 1, nameLen)
                    val startPos = offset + 1 + nameLen
                    var controlByteIndex = 0
                    var pos = startPos + numControlBytes
                    class Tag(val tag: Int, val count: Int?, val bytes: Long?, val numValues: Int)
                    val tags = ArrayList<Tag>()
                    for ((tag, numValues, mask, end) in tagTable) {
                        if (end and 1 != 0) { controlByteIndex++; continue }
                        val value = rec.u8(startPos + controlByteIndex) and mask
                        if (value == mask) {
                            if (mask.countOneBits() > 1) {
                                val (v, len) = varLen(rec, pos)
                                tags += Tag(tag, null, v, numValues); pos += len
                            } else tags += Tag(tag, 1, null, numValues)
                        } else {
                            if (mask == 0) damaged("zero TAGX mask")
                            tags += Tag(tag, value shr mask.countTrailingZeroBits(), null, numValues)
                        }
                    }
                    val tagMap = HashMap<Int, List<Long>>()
                    for (t in tags) {
                        val values = ArrayList<Long>()
                        if (t.count != null) {
                            repeat(t.count * t.numValues) { val (v, len) = varLen(rec, pos); values += v; pos += len }
                        } else {
                            var count = 0L
                            while (count < t.bytes!!) {
                                val (v, len) = varLen(rec, pos)
                                if (len == 0) damaged("index value past end")
                                values += v; pos += len; count += len
                            }
                        }
                        tagMap[t.tag] = values
                    }
                    table += Entry(name, tagMap)
                }
            }
            return Kf8Index(table, cncx)
        }

        /** mobi.js `getVarLen`: up to 4 bytes from [i], the last one marked by its high bit; (value, bytes read). */
        private fun varLen(a: ByteArray, i: Int): Pair<Long, Int> {
            var value = 0L
            var length = 0
            var k = i
            while (k < minOf(a.size, i + 4)) {
                val byte = a[k].toInt() and 0xff
                value = ((value shl 7) or (byte and 0x7f).toLong()) and 0xffffffffL
                length++; k++
                if (byte and 0x80 != 0) break
            }
            return value to length
        }

        private fun Long.toIntClamp(): Int = coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    }
}
