package org.librehu.fm.tuner

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.librehu.fm.RdsText
import org.librehu.fm.Region

class BroadcastRadioMappingTest {
    @Test
    fun halLowLimitPerRegion() {
        // Android's ITU-2 band starts at 87.9 MHz; the HAL refuses to tune below it.
        assertEquals(879, BroadcastRadioMapping.halLowLimit("AMERICAS"))
        assertEquals(760, BroadcastRadioMapping.halLowLimit("JAPAN"))
        assertEquals(875, BroadcastRadioMapping.halLowLimit("EUROPE"))
    }

    @Test
    fun frequenciesRoundTripThroughKhz() {
        assertEquals(98_100, BroadcastRadioMapping.khz(98.1f))
        assertEquals(87_900, BroadcastRadioMapping.khz(87.9f))
        assertEquals(98.1f, BroadcastRadioMapping.mhz(98_100), 0.0001f)
        assertEquals(981.toShort(), BroadcastRadioMapping.hundredKhz(98_100))
        // A HAL answering 98 095 kHz still lands on the 100 kHz channel.
        assertEquals(981.toShort(), BroadcastRadioMapping.hundredKhz(98_095))
    }

    @Test
    fun everyLibreHuRegionMapsToAHalRegion() {
        fun hal(r: Region) = BroadcastRadioMapping.halRegion(r.min, r.max, r.step, r.deemphasis75)
        assertEquals("EUROPE", hal(Region.EUROPE))
        assertEquals("AMERICAS", hal(Region.AMERICAS))
        // No extended band in the HAL: Brazil gets the Americas plan.
        assertEquals("AMERICAS", hal(Region.BRAZIL))
        assertEquals("JAPAN", hal(Region.JAPAN))
    }

    @Test
    fun signalQualityLandsOnTheAppsBars() {
        // 17/27/37/47 dBµV = quality 28/45/62/78 on the TEF668x HAL: the -90/-80/-70/-60 dBm bar edges.
        assertEquals(-90, BroadcastRadioMapping.dbmFromQuality(28))
        assertEquals(-80, BroadcastRadioMapping.dbmFromQuality(45))
        assertEquals(-70, BroadcastRadioMapping.dbmFromQuality(62))
        assertEquals(-60, BroadcastRadioMapping.dbmFromQuality(78))
        assertEquals(-107, BroadcastRadioMapping.dbmFromQuality(-5))
        assertEquals(-47, BroadcastRadioMapping.dbmFromQuality(250))
    }

    @Test
    fun rdsClockOfTheHal() {
        // The HAL's format: UTC time, then the local offset.
        assertArrayEquals(intArrayOf(2026, 12, 9, 14, 5, 0, 2), BroadcastRadioMapping.parseClock("2026-12-09T14:05Z+01:00"))
        assertArrayEquals(intArrayOf(2026, 1, 31, 23, 59, 1, 11), BroadcastRadioMapping.parseClock("2026-01-31T23:59Z-05:30"))
        assertNull(BroadcastRadioMapping.parseClock("2026-12-09 14:05"))
        assertNull(BroadcastRadioMapping.parseClock(null))
    }

    @Test
    fun rasterOfTheRegion() {
        val a = Region.AMERICAS
        assertTrue(BroadcastRadioMapping.onRaster(87_900, a.min, a.max, a.step))
        assertFalse(BroadcastRadioMapping.onRaster(88_000, a.min, a.max, a.step))
        assertFalse(BroadcastRadioMapping.onRaster(108_100, a.min, a.max, a.step))
        // 50 kHz off the grid: not a channel of the region.
        assertFalse(BroadcastRadioMapping.onRaster(98_150, Region.EUROPE.min, Region.EUROPE.max, Region.EUROPE.step))
    }

    @Test
    fun halTextRoundTripsThroughTheRdsDecoder() {
        for (s in listOf("RADIO FM", "Vous écoutez Ça €", "Ünal ½ – x")) {
            val back = RdsText.decode(RdsText.encode(s))
            // Characters outside the RDS table (the dash) become spaces, everything else is kept at its position.
            assertEquals(s.length, back.length)
            assertEquals(s.replace('–', ' '), back)
        }
    }

    @Test
    fun theTef668xHalIsFoundByName() {
        assertTrue(BroadcastRadioMapping.isTef668x("tef668x-radio-hal", "NXP TEF668x AM/FM tuner", "amfm"))
        assertFalse(BroadcastRadioMapping.isTef668x("Unisoc", "broadcastradio", "default", null))
    }
}
