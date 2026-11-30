package app.fernreader.core.ebook

import app.fernreader.core.ebook.mobi.decompressPalmDoc
import kotlin.test.Test
import kotlin.test.assertEquals

/** mobi.js `decompressPalmDOC`, byte for byte, on the cases its loop distinguishes. */
class DecompressTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun d(vararg v: Int) = decompressPalmDoc(bytes(*v)).decodeToString()

    @Test fun literals_escapes_and_space_pairs() {
        assertEquals("ab", d('a'.code, 'b'.code))
        assertEquals("\u0000x", d(0, 'x'.code))
        assertEquals("é", d(2, 0xC3, 0xA9)) // 1..8: copy the next n bytes as they are
        assertEquals(" A", d('A'.code xor 0x80)) // 0xC0..0xFF: space plus char
    }

    @Test fun back_references() {
        // "abcab": distance 3, length 3 -> (0x80 | distance << 3 | (length - 3)) as two bytes
        val pair = 0x8000 or (3 shl 3) or 0
        assertEquals("abcabc", d('a'.code, 'b'.code, 'c'.code, pair shr 8, pair and 0xff))
        // overlapping copy: "a" then distance 1, length 5 -> "aaaaaa"
        val run = 0x8000 or (1 shl 3) or 2
        assertEquals("aaaaaa", d('a'.code, run shr 8, run and 0xff))
        // a reference before the start gives zeros (mobi.js pushes undefined, Uint8Array makes it 0)
        val bad = 0x8000 or (9 shl 3) or 0
        assertEquals("\u0000\u0000\u0000", d(bad shr 8, bad and 0xff))
    }

    @Test fun truncated_input_ends_quietly() {
        assertEquals("", d(5)) // copy-next with nothing after it
        assertEquals("\u0000\u0000\u0000", d(0x80)) // a pair cut in half: the missing byte reads as 0 (distance 0)
    }
}
