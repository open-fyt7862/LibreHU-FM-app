package org.librehu.fm

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class RdsTextEncodeTest {
    private fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    @Test
    fun asciiStaysAsciiEvenWhereTheTableHasTheSameSign() {
        // The annex puts $ at 0xAB as well; the ASCII byte wins.
        assertArrayEquals(bytes(0x24, 0x20, 0x7E), RdsText.encode("$ ~"))
    }

    @Test
    fun softHyphenAndAccents() {
        assertArrayEquals(bytes(0x1F, 0x82, 0xA9), RdsText.encode("\u00ADé€"))
    }

    @Test
    fun charactersOutsideTheTableBecomeSpaces() {
        assertArrayEquals(bytes(0x20, 0x20, 0x41), RdsText.encode("\r中A"))
    }

    @Test
    fun oneBytePerCharacterSoTagPositionsHold() {
        val text = "Café – Ça va"
        assertEquals(text.length, RdsText.encode(text).size)
        assertEquals("Caf\u00e9", RdsText.decode(RdsText.encode("Café")))
    }
}
