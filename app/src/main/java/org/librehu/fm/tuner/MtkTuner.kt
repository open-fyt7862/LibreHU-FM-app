package org.librehu.fm.tuner

import org.librehu.fm.FmNative

/** MediaTek FM driver (`/dev/fm`) through [FmNative]: every call passes straight through, unchanged. */
object MtkTuner : FmTuner {
    override val loadError: Throwable? get() = FmNative.loadError
    override val name = "MtkTuner"

    override fun openDev() = FmNative.openDev()

    override fun closeDev() = FmNative.closeDev()

    override fun powerUp(frequency: Float) = FmNative.powerUp(frequency)

    override fun powerDown(type: Int) = FmNative.powerDown(type)

    override fun tune(frequency: Float) = FmNative.tune(frequency)

    override fun seek(
        frequency: Float,
        up: Boolean,
    ) = FmNative.seek(frequency, up)

    override fun autoScan() = FmNative.autoScan()

    override fun stopScan() = FmNative.stopScan()

    override fun setRds(on: Boolean) = FmNative.setRds(on)

    override fun readRds() = FmNative.readRds()

    override fun getPs() = FmNative.getPs()

    override fun getLrText() = FmNative.getLrText()

    override fun activeAf() = FmNative.activeAf()

    override fun setMute(mute: Boolean) = FmNative.setMute(mute)

    override fun isRdsSupport() = FmNative.isRdsSupport()

    override fun switchAntenna(antenna: Int) = FmNative.switchAntenna(antenna)

    override fun getRdsInfo() = FmNative.getRdsInfo()

    override fun setRegion(
        band: Int,
        space: Int,
        low: Int,
        high: Int,
        deemphasis75: Boolean,
    ) = FmNative.setRegion(band, space, low, high, deemphasis75)

    override fun getRtPlus() = FmNative.getRtPlus()

    override fun readRdsGroups() = FmNative.readRdsGroups()

    override fun getSignal() = FmNative.getSignal()

    override fun setForceMono(mono: Boolean) = FmNative.setForceMono(mono)

    override fun setSearchThreshold(rssi: Int) = FmNative.setSearchThreshold(rssi)

    override fun getClockTime() = FmNative.getClockTime()
}
