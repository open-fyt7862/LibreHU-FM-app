package org.librehu.fm.tuner

import org.junit.Assert.assertEquals
import org.junit.Test
import org.librehu.fm.tuner.Tuners.Choice

class TunersTest {
    private fun choose(
        br: Boolean = false,
        tef: Boolean = false,
        mtk: Boolean = false,
        devFm: Boolean = false,
    ) = Tuners.choose(br, tef, mtk, devFm)

    @Test
    fun mediatekUnitsKeepTheirPath() {
        // Jancar UJC201: /dev/fm and the library, even if the vendor also has a radio HAL.
        assertEquals(Choice.MEDIATEK, choose(mtk = true, devFm = true))
        assertEquals(Choice.MEDIATEK, choose(br = true, mtk = true, devFm = true))
    }

    @Test
    fun theTef668xHalWinsOverAnUnwiredDevFm() {
        // FYT UIS7862: the internal FM's /dev/fm exists but is connected to nothing.
        assertEquals(Choice.BROADCAST_RADIO, choose(br = true, tef = true, mtk = true, devFm = true))
    }

    @Test
    fun anyRadioHalWhenThereIsNoMediatekDriver() {
        assertEquals(Choice.BROADCAST_RADIO, choose(br = true, mtk = true))
        assertEquals(Choice.BROADCAST_RADIO, choose(br = true))
    }

    @Test
    fun nothingFoundFallsBackToMediatekAndItsError() {
        assertEquals(Choice.MEDIATEK, choose())
        assertEquals(Choice.MEDIATEK, choose(mtk = true))
        // /dev/fm without the library: MediaTek, which reports the library error.
        assertEquals(Choice.MEDIATEK, choose(devFm = true))
    }
}
