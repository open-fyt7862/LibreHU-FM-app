package org.librehu.fm.tuner

import kotlin.math.roundToInt

/**
 * Conversions between [FmTuner]'s MediaTek-shaped values and what a broadcastradio HAL takes and reports. No Android
 * types, so it is tested on the JVM. The vendor keys are those of the open TEF668x HAL
 * (https://github.com/OnlyOneByte/tef668x-radio-hal, android/README.md); another HAL ignores them.
 */
object BroadcastRadioMapping {
    /** Keep-alive (`1`) and power-down (`0`): the HAL powers the tuner down 180 s after the last keep-alive or tune. */
    const val KEY_POWER = "tef668x.power"

    /** Read-only: `ok`, `no_patch`, `no_control`, `i2c_error`, `no_chip`. */
    const val KEY_STATUS = "tef668x.status"

    /** Band plan: `EUROPE`, `AMERICAS`, `JAPAN`, `ITU1`, `ITU2`. */
    const val KEY_REGION = "tef668x.region"

    /** RDS clock, `yyyy-MM-ddTHH:mmZ±HH:MM` (UTC time, then the local offset), in the program info's vendor info. */
    const val KEY_RDS_CLOCK = "tef668x.rds.ct"

    /** Keep-alive period: well inside the HAL's 180 s. */
    const val KEEP_ALIVE_MS = 60_000L

    fun khz(mhz: Float): Int = (mhz * 1000f).roundToInt()

    fun mhz(khz: Int): Float = khz / 1000f

    /** kHz to [FmTuner.autoScan]'s 100 kHz units (875 = 87.5 MHz). */
    fun hundredKhz(khz: Int): Short = ((khz + 50) / 100).toShort()

    /**
     * HAL region for [FmTuner.setRegion]'s band plan (limits in 100 kHz units, [space] 1 = 100 kHz or 2 = 200 kHz).
     * The HAL has no Brazilian extended band: Brazil (from 76.1 MHz, 200 kHz) gets AMERICAS, so 76.1 to 87.7 MHz
     * cannot be tuned.
     */
    fun halRegion(
        low: Int,
        high: Int,
        space: Int,
        deemphasis75: Boolean,
    ): String =
        when {
            high <= 950 -> "JAPAN"
            space == 2 || deemphasis75 -> "AMERICAS"
            else -> "EUROPE"
        }

    /**
     * Signal strength in dBm from the HAL's 0-100 quality. The TEF668x HAL reports quality = level in dBµV / 0.6;
     * dBm = dBµV - 107 puts it on the scale of the app's signal bars (17/27/37/47 dBµV = -90/-80/-70/-60 dBm).
     */
    fun dbmFromQuality(quality: Int): Int = (quality.coerceIn(0, 100) * 0.6f).roundToInt() - 107

    /**
     * RDS clock of the HAL ([KEY_RDS_CLOCK]) as [FmTuner.getClockTime] gives it: year, month, day, hour, minute
     * (UTC), offset sign (1 = minus), offset in half hours. Null when malformed.
     */
    fun parseClock(text: String?): IntArray? {
        val m = CLOCK.matchEntire(text ?: return null) ?: return null
        val (y, mo, d, h, mi, sign, oh, om) = m.destructured
        val halfHours = (oh.toInt() * 60 + om.toInt()) / 30
        return intArrayOf(y.toInt(), mo.toInt(), d.toInt(), h.toInt(), mi.toInt(), if (sign == "-") 1 else 0, halfHours)
    }

    /**
     * Lowest FM channel of a TEF668x HAL region, in 100 kHz units (the HAL's presets, radio_core.cpp): AMERICAS starts
     * at 87.9 MHz, where the app's Americas plan starts at 87.5.
     */
    fun halLowLimit(region: String): Int =
        when (region) {
            "AMERICAS" -> 879
            "JAPAN" -> 760
            else -> 875
        }

    /** True when [found] lies on [region]'s channel raster ([low]..[high] in 100 kHz units, every [space] steps). */
    fun onRaster(
        foundKhz: Int,
        low: Int,
        high: Int,
        space: Int,
    ): Boolean {
        val u = hundredKhz(foundKhz).toInt()
        return u in low..high && (u - low) % space.coerceAtLeast(1) == 0 && foundKhz % 100 == 0
    }

    /** True for the open TEF668x HAL, by the maker, product or service name its module reports. */
    fun isTef668x(vararg names: String?): Boolean = names.any { it?.contains("tef668x", ignoreCase = true) == true }

    private val CLOCK = Regex("""(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})Z([+-])(\d{2}):(\d{2})""")
}
