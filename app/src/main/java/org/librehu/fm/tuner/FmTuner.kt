package org.librehu.fm.tuner

/**
 * The FM chip, as [org.librehu.fm.FmService] uses it. Frequencies are in MHz.
 *
 * The shape follows the MediaTek FM JNI ([MtkTuner]), so the MediaTek path keeps its exact behaviour. Other backends
 * (the Android broadcastradio HAL on FYT UIS7862 units with the open TEF668x HAL) adapt to it.
 *
 * Not thread safe: call from the service's chip thread only, except [stopScan].
 */
interface FmTuner {
    /** Null when the backend can be used; otherwise why not (library, driver or service missing). */
    val loadError: Throwable?

    /** Short name for logs and the info screen, e.g. "MtkTuner". */
    val name: String

    fun openDev(): Boolean

    fun closeDev(): Boolean

    fun powerUp(frequency: Float): Boolean

    fun powerDown(type: Int): Boolean

    fun tune(frequency: Float): Boolean

    /** Next station from [frequency] (up or down); returns its frequency in MHz. */
    fun seek(
        frequency: Float,
        up: Boolean,
    ): Float

    /** Full band scan; stations in 100 kHz units (875 = 87.5 MHz), or null. */
    fun autoScan(): ShortArray?

    fun stopScan(): Boolean

    fun setRds(on: Boolean): Int

    /** Waits for RDS data; returns the [RDS_EVENT_FLAGS]-style flags that changed. */
    fun readRds(): Short

    fun getPs(): ByteArray?

    fun getLrText(): ByteArray?

    fun activeAf(): Short

    fun setMute(mute: Boolean): Int

    /** 1 when the backend decodes RDS. */
    fun isRdsSupport(): Int

    fun switchAntenna(antenna: Int): Int

    /** [PI, PTY, TP, TA] of the last RDS data read by [readRds]. */
    fun getRdsInfo(): IntArray?

    /** Band plan for the next power-up, seek and scan; see [org.librehu.fm.FmNative.setRegion]. */
    fun setRegion(
        band: Int,
        space: Int,
        low: Int,
        high: Int,
        deemphasis75: Boolean,
    )

    /** RT+ tags of the last RDS data read: [toggle, running, type, start, length of tag 1, then tag 2], or null. */
    fun getRtPlus(): IntArray?

    /** Raw RDS groups `[A, B, C, D, crc]` per group, or null when the backend has none ([org.librehu.fm.Ert]). */
    fun readRdsGroups(): ShortArray?

    /** [RSSI in dBm, 1 stereo / 0 mono] of the tuned station, or null. */
    fun getSignal(): IntArray?

    /** Forced mono; false when the backend refused. */
    fun setForceMono(mono: Boolean): Boolean

    /** RSSI threshold of seek and scan, in the MediaTek chip's units of 6/16 dB ([SEARCH_DX], [SEARCH_LOCAL]). */
    fun setSearchThreshold(rssi: Int): Boolean

    /** RDS clock of the last data read: [year, month, day, hour, minute (UTC), offset sign (1 = minus), half hours]. */
    fun getClockTime(): IntArray?

    /** The service is going away: close everything and stop the backend's own threads. Nothing to do on MediaTek. */
    fun release() {}

    companion object {
        /** Search thresholds: the driver's default (about -4 dBµV) and about 25 dBµV for strong (local) stations only. */
        const val SEARCH_DX = -296
        const val SEARCH_LOCAL = -219

        const val RDS_EVENT_FLAGS = 0x0001
        const val RDS_EVENT_PI_CODE = 0x0002
        const val RDS_EVENT_PTY_CODE = 0x0004
        const val RDS_EVENT_PROGRAMNAME = 0x0008
        const val RDS_EVENT_UTCDATETIME = 0x0010
        const val RDS_EVENT_LAST_RADIOTEXT = 0x0040
        const val RDS_EVENT_AF = 0x0080
        const val RDS_EVENT_RTP_TAG = 0x4000
    }
}
