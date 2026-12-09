package org.librehu.fm.tuner

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.librehu.fm.RdsText

class RdsSnapshotTest {
    private val base = RdsSnapshot(pi = 0x1234, pty = 10, tp = true, ps = "Z100", rt = "Z100 - Fireflies - OWL CITY")

    @Test
    fun noChangeNoEvents() {
        assertEquals(0, RdsSnapshot.events(base, base.copy()))
    }

    @Test
    fun eachFieldRaisesItsFlag() {
        assertEquals(FmTuner.RDS_EVENT_PI_CODE, RdsSnapshot.events(base, base.copy(pi = 0x4321)))
        assertEquals(FmTuner.RDS_EVENT_PTY_CODE, RdsSnapshot.events(base, base.copy(pty = 1)))
        assertEquals(FmTuner.RDS_EVENT_FLAGS, RdsSnapshot.events(base, base.copy(ta = true)))
        assertEquals(FmTuner.RDS_EVENT_PROGRAMNAME, RdsSnapshot.events(base, base.copy(ps = "KISS")))
        assertEquals(FmTuner.RDS_EVENT_LAST_RADIOTEXT, RdsSnapshot.events(base, base.copy(rt = "news")))
        assertEquals(FmTuner.RDS_EVENT_RTP_TAG, RdsSnapshot.events(base, base.copy(title = "Fireflies")))
        val clock = intArrayOf(2026, 12, 9, 13, 30, 1, 12)
        assertEquals(FmTuner.RDS_EVENT_UTCDATETIME, RdsSnapshot.events(base, base.copy(clock = clock)))
        assertEquals(0, RdsSnapshot.events(base.copy(clock = clock), base.copy(clock = clock.clone())))
    }

    @Test
    fun aNewRadiotextWithTheSameSongRaisesTheTagsToo() {
        val old = base.copy(title = "Fireflies", artist = "OWL CITY")
        val new = old.copy(rt = "Now: Fireflies by OWL CITY")
        assertEquals(FmTuner.RDS_EVENT_LAST_RADIOTEXT or FmTuner.RDS_EVENT_RTP_TAG, RdsSnapshot.events(old, new))
        // No song in either: only the text.
        assertEquals(FmTuner.RDS_EVENT_LAST_RADIOTEXT, RdsSnapshot.events(base, base.copy(rt = "news")))
    }

    @Test
    fun rtPlusTagsRoundTripThroughTheServiceDecoder() {
        val s = base.copy(title = "Fireflies", artist = "OWL CITY")
        val tags = s.rtPlusTags()!!
        assertArrayEquals(intArrayOf(0, 1, 1, 7, 8, 4, 19, 7), tags)
        assertEquals("Fireflies" to "OWL CITY", RdsText.rtPlus(s.rt, tags))
    }

    @Test
    fun rtPlusOnlyArtist() {
        val s = base.copy(artist = "OWL CITY")
        assertEquals("" to "OWL CITY", RdsText.rtPlus(s.rt, s.rtPlusTags()!!))
    }

    @Test
    fun rtPlusNullWhenNotInTheText() {
        assertNull(base.rtPlusTags())
        assertNull(base.copy(title = "Other song").rtPlusTags())
    }

    @Test
    fun infoIsPiPtyTpTa() {
        assertArrayEquals(intArrayOf(0x1234, 10, 1, 0), base.info())
    }
}
