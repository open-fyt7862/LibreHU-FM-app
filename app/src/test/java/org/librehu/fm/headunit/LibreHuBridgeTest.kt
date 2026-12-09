package org.librehu.fm.headunit

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibreHuBridgeTest {
    @Test
    fun claimsOnlyWhenTheServiceSaysSo() {
        assertTrue(LibreHuBridge.offers("AVAILABLE"))
        assertTrue(LibreHuBridge.offers("EXPERIMENTAL:turn it on in LibreHU"))
        assertFalse(LibreHuBridge.offers("ABSENT:no analog radio input"))
        assertFalse(LibreHuBridge.offers("BLOCKED_BY_VENDOR:com.syu.ms"))
        assertFalse(LibreHuBridge.offers("NEEDS_SYSTEM"))
        assertFalse(LibreHuBridge.offers(""))
        // A service without the key (main-beta API 11) or without getCapabilities.
        assertFalse(LibreHuBridge.offers(null))
    }
}
