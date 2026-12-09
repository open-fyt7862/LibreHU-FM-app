package org.librehu.fm.tuner

import org.junit.Assert.assertEquals
import org.librehu.fm.FmNative
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

/** The service reaches the chip only through [FmTuner], so another backend can stand in for the MediaTek one. */
class TunerBoundaryTest {
    private fun source(name: String): String {
        // Unit tests run with the module directory (app/) as working directory.
        val f = File("src/main/java/org/librehu/fm/$name")
        return f.readText()
    }

    @Test
    fun serviceDoesNotCallTheMediaTekJniDirectly() {
        assertFalse(Regex("""\bFmNative\.""").containsMatchIn(source("FmService.kt")))
    }

    @Test
    fun eventFlagsMatchTheMediaTekDriver() {
        // Const vals: inlined, so FmNative (and its native library) is never loaded here.
        assertEquals(FmNative.RDS_EVENT_FLAGS, FmTuner.RDS_EVENT_FLAGS)
        assertEquals(FmNative.RDS_EVENT_PI_CODE, FmTuner.RDS_EVENT_PI_CODE)
        assertEquals(FmNative.RDS_EVENT_PTY_CODE, FmTuner.RDS_EVENT_PTY_CODE)
        assertEquals(FmNative.RDS_EVENT_PROGRAMNAME, FmTuner.RDS_EVENT_PROGRAMNAME)
        assertEquals(FmNative.RDS_EVENT_UTCDATETIME, FmTuner.RDS_EVENT_UTCDATETIME)
        assertEquals(FmNative.RDS_EVENT_LAST_RADIOTEXT, FmTuner.RDS_EVENT_LAST_RADIOTEXT)
        assertEquals(FmNative.RDS_EVENT_AF, FmTuner.RDS_EVENT_AF)
        assertEquals(FmNative.RDS_EVENT_RTP_TAG, FmTuner.RDS_EVENT_RTP_TAG)
        assertEquals(FmNative.SEARCH_DX, FmTuner.SEARCH_DX)
        assertEquals(FmNative.SEARCH_LOCAL, FmTuner.SEARCH_LOCAL)
    }
}
