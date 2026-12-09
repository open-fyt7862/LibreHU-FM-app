package org.librehu.fm.tuner

import android.content.Context
import android.hardware.radio.ProgramSelector
import android.hardware.radio.RadioManager
import android.hardware.radio.RadioMetadata
import android.hardware.radio.RadioTuner
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import org.librehu.fm.RdsText
import org.librehu.fm.tuner.BroadcastRadioMapping.KEEP_ALIVE_MS
import org.librehu.fm.tuner.BroadcastRadioMapping.KEY_POWER
import org.librehu.fm.tuner.BroadcastRadioMapping.KEY_RDS_CLOCK
import org.librehu.fm.tuner.BroadcastRadioMapping.KEY_REGION
import org.librehu.fm.tuner.BroadcastRadioMapping.KEY_STATUS
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * An FM tuner behind Android's broadcastradio HAL ([RadioManager], `@SystemApi`: needs ACCESS_BROADCAST_RADIO, so a
 * privileged install). Written for FYT UIS7862 units with the open TEF668x HAL, and works with any AM/FM HAL.
 *
 * The HAL is asynchronous; [FmTuner] is blocking (the MediaTek JNI's shape), so [tune] and [seek] wait for the
 * HAL's program info or failure, and [readRds] waits for the next program info. The HAL decodes RDS itself: the
 * decoded state is turned into the driver's event flags by [RdsSnapshot]. What the HAL does not give: raw RDS groups
 * (no eRT), forced mono, a search threshold, AF switching on request. The radio's sound never goes through this
 * class: on FYT it is an analog input that LibreHU-service switches ([org.librehu.fm.headunit.HeadUnitBridge]).
 */
class BroadcastRadioTuner private constructor(
    private val manager: RadioManager?,
    private val module: RadioManager.ModuleProperties?,
    override val loadError: Throwable?,
) : FmTuner {
    override val name = "BroadcastRadioTuner(${module?.let { "${it.getImplementor()} / ${it.getServiceName()}" }})"

    private val callbackThread = HandlerThread("fm-radio").apply { start() }
    private val handler = Handler(callbackThread.looper)
    private val keepAlive = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "fm-radio-keepalive") }
    private var keepAliveTask: ScheduledFuture<*>? = null

    @Volatile
    private var session: RadioTuner? = null
    private var region = "EUROPE"
    private var regionLow = 875
    private var regionHigh = 1080
    private var regionSpace = 1

    @Volatile
    private var rdsOn = true

    @Volatile
    private var scanStopped = false

    // Everything below is guarded by lock, written by the HAL's callbacks (fm-radio thread).
    private val lock = Object()
    private var freqKhz = 0
    private var tuned = false
    private var stereo = false
    private var quality = 0
    private var infoSeq = 0L
    private var failSeq = 0L
    private var lastFail = RadioTuner.TUNER_RESULT_OK
    private var rds = RdsSnapshot()

    // The RDS state the service last read (readRds caller's thread only).
    private var read = RdsSnapshot()
    private var readFreq = 0

    private val callback =
        object : RadioTuner.Callback() {
            override fun onProgramInfoChanged(info: RadioManager.ProgramInfo) = programInfo(info)

            override fun onTuneFailed(
                result: Int,
                selector: ProgramSelector?,
            ) {
                Log.w(TAG, "tune failed: $result")
                synchronized(lock) {
                    lastFail = result
                    failSeq++
                    lock.notifyAll()
                }
            }

            override fun onError(status: Int) {
                // The HAL or its service died: the next call opens a new session.
                Log.e(TAG, "tuner error $status: session closed")
                session = null
                synchronized(lock) {
                    lastFail = RadioTuner.TUNER_RESULT_CANCELED
                    failSeq++
                    lock.notifyAll()
                }
            }
        }

    override fun openDev(): Boolean {
        if (session != null) return true
        val m = manager ?: return false
        val mod = module ?: return false
        session =
            try {
                m.openTuner(mod.getId(), null, true, callback, handler)
            } catch (e: Exception) {
                Log.e(TAG, "openTuner: ${e.message}")
                null
            }
        session?.let { setParameter(KEY_REGION, region) }
        Log.i(TAG, "session ${if (session != null) "open" else "refused"}; HAL status ${parameter(KEY_STATUS)}")
        return session != null
    }

    override fun closeDev(): Boolean {
        stopKeepAlive()
        session?.close()
        session = null
        return true
    }

    override fun powerUp(frequency: Float): Boolean {
        if (!openDev()) return false
        setParameter(KEY_POWER, "1")
        startKeepAlive()
        // The HAL powers and patches the chip on the first tune.
        return tune(frequency)
    }

    override fun powerDown(type: Int): Boolean {
        stopKeepAlive()
        setParameter(KEY_POWER, "0")
        return true
    }

    override fun tune(frequency: Float): Boolean {
        val s = session ?: return false
        val target = BroadcastRadioMapping.khz(frequency)
        // Already there (the service tunes again to what a seek found): a HAL that reports changes only would not
        // answer, and the wait would time out.
        if (synchronized(lock) { tuned && freqKhz == target && infoSeq > 0 }) return true
        val (seq, fails) = marks()
        try {
            s.tune(ProgramSelector.createAmFmSelector(RadioManager.BAND_FM, target))
        } catch (e: Exception) {
            Log.w(TAG, "tune $target kHz: ${e.message}")
            return false
        }
        return waitFor(TUNE_TIMEOUT_MS, seq, fails) { freqKhz == target }
    }

    override fun seek(
        frequency: Float,
        up: Boolean,
    ): Float {
        val s = session ?: return frequency
        val start = BroadcastRadioMapping.khz(frequency)
        val (seq, fails) = marks()
        val dir = if (up) RadioTuner.DIRECTION_UP else RadioTuner.DIRECTION_DOWN
        try {
            // seek() is API 34+; before, scan() does the same.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) s.seek(dir, true) else s.scan(dir, true)
        } catch (e: Exception) {
            Log.w(TAG, "seek: ${e.message}")
            return frequency
        }
        val found = waitFor(SEEK_TIMEOUT_MS, seq, fails) { freqKhz != start }
        return if (found) BroadcastRadioMapping.mhz(synchronized(lock) { freqKhz }) else frequency
    }

    /** Seek up through the whole band from its lower limit; stops at the first station found again. */
    override fun autoScan(): ShortArray? {
        scanStopped = false
        if (!tune(BroadcastRadioMapping.mhz(regionLow * 100))) return null
        val found = mutableListOf<Short>()
        var at = regionLow * 100
        repeat(MAX_SCAN_STATIONS) {
            if (scanStopped) return@repeat
            val next = BroadcastRadioMapping.khz(seek(BroadcastRadioMapping.mhz(at), true))
            // Nothing found, or the seek wrapped around the band end: the scan is over.
            if (next <= at) return found.toShortArray()
            if (BroadcastRadioMapping.onRaster(next, regionLow, regionHigh, regionSpace)) {
                found += BroadcastRadioMapping.hundredKhz(next)
            }
            at = next
        }
        return found.toShortArray()
    }

    override fun stopScan(): Boolean {
        scanStopped = true
        try {
            session?.cancel()
        } catch (_: Exception) {
        }
        return true
    }

    override fun setRds(on: Boolean): Int {
        rdsOn = on
        return 0
    }

    override fun readRds(): Short {
        val current: RdsSnapshot
        val freq: Int
        try {
            synchronized(lock) {
                if (!rdsOn || rds == read && freqKhz == readFreq) lock.wait(RDS_WAIT_MS)
                current = rds
                freq = freqKhz
            }
        } catch (_: InterruptedException) {
            return 0
        }
        if (!rdsOn) return 0
        // A new station: everything it sends is new, even a name equal to the last station's.
        val old = if (freq != readFreq) RdsSnapshot() else read
        read = current
        readFreq = freq
        return RdsSnapshot.events(old, current).toShort()
    }

    override fun getPs(): ByteArray = RdsText.encode(read.ps)

    override fun getLrText(): ByteArray = RdsText.encode(read.rt)

    /** The HAL switches to an alternative frequency itself (or not at all): nothing to do on request. */
    override fun activeAf(): Short = 0

    /** No-op: on FYT the sound is an analog input; mute is LibreHU-service's (the head-unit bridge). */
    override fun setMute(mute: Boolean): Int = 0

    override fun isRdsSupport(): Int = 1

    override fun switchAntenna(antenna: Int): Int = 0

    override fun getRdsInfo(): IntArray = read.info()

    override fun setRegion(
        band: Int,
        space: Int,
        low: Int,
        high: Int,
        deemphasis75: Boolean,
    ) {
        region = BroadcastRadioMapping.halRegion(low, high, space, deemphasis75)
        regionLow = low
        regionHigh = high
        regionSpace = space
        if (low < 875 && region == "AMERICAS") Log.w(TAG, "the HAL has no extended band: tuning starts at 87.9 MHz")
        if (session != null) setParameter(KEY_REGION, region)
    }

    override fun getRtPlus(): IntArray? = read.rtPlusTags()

    override fun readRdsGroups(): ShortArray? = null

    override fun getSignal(): IntArray? =
        synchronized(lock) {
            if (!tuned) null else intArrayOf(BroadcastRadioMapping.dbmFromQuality(quality), if (stereo) 1 else 0)
        }

    override fun setForceMono(mono: Boolean): Boolean = !mono

    override fun setSearchThreshold(rssi: Int): Boolean = rssi == FmTuner.SEARCH_DX

    override fun getClockTime(): IntArray? = read.clock

    // --- HAL callbacks (fm-radio thread) -------------------------------------------------------------------------

    private fun programInfo(info: RadioManager.ProgramInfo) {
        val f = frequencyOf(info) ?: return
        val md = info.getMetadata()
        val snap =
            RdsSnapshot(
                pi = idOf(info.getSelector(), ProgramSelector.IDENTIFIER_TYPE_RDS_PI)?.toInt() ?: 0,
                pty = md.intOr(RadioMetadata.METADATA_KEY_RDS_PTY) ?: md.intOr(RadioMetadata.METADATA_KEY_RBDS_PTY) ?: 0,
                tp = info.isTrafficProgram(),
                ta = info.isTrafficAnnouncementActive(),
                ps = md.stringOr(RadioMetadata.METADATA_KEY_RDS_PS),
                rt = md.stringOr(RadioMetadata.METADATA_KEY_RDS_RT),
                title = md.stringOr(RadioMetadata.METADATA_KEY_TITLE),
                artist = md.stringOr(RadioMetadata.METADATA_KEY_ARTIST),
                clock = BroadcastRadioMapping.parseClock(info.getVendorInfo()?.get(KEY_RDS_CLOCK)),
            )
        synchronized(lock) {
            freqKhz = f
            tuned = info.isTuned()
            stereo = info.isStereo()
            quality = info.getSignalStrength()
            rds = snap
            infoSeq++
            lock.notifyAll()
        }
    }

    private fun frequencyOf(info: RadioManager.ProgramInfo): Int? {
        info.getLogicallyTunedTo()?.let {
            if (it.getType() == ProgramSelector.IDENTIFIER_TYPE_AMFM_FREQUENCY) return it.getValue().toInt()
        }
        return idOf(info.getSelector(), ProgramSelector.IDENTIFIER_TYPE_AMFM_FREQUENCY)?.toInt()
    }

    private fun idOf(
        s: ProgramSelector?,
        type: Int,
    ): Long? {
        if (s == null) return null
        val p = s.getPrimaryId()
        if (p.getType() == type) return p.getValue()
        return s.getSecondaryIds().firstOrNull { it.getType() == type }?.getValue()
    }

    private fun RadioMetadata?.stringOr(key: String): String =
        if (this != null && containsKey(key)) getString(key).orEmpty() else ""

    private fun RadioMetadata?.intOr(key: String): Int? = if (this != null && containsKey(key)) getInt(key) else null

    // --- Helpers -------------------------------------------------------------------------------------------------

    private fun marks(): Pair<Long, Long> = synchronized(lock) { infoSeq to failSeq }

    /** Waits until a program info after [seq] satisfies [done] (true), or a failure after [fails] (false). */
    private fun waitFor(
        timeoutMs: Long,
        seq: Long,
        fails: Long,
        done: () -> Boolean,
    ): Boolean {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        synchronized(lock) {
            while (true) {
                if (infoSeq > seq && done()) return true
                if (failSeq > fails) return false
                val left = TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime())
                if (left <= 0) {
                    Log.w(TAG, "no answer from the HAL in $timeoutMs ms")
                    return false
                }
                try {
                    lock.wait(left)
                } catch (_: InterruptedException) {
                    return false
                }
            }
        }
    }

    private fun setParameter(
        key: String,
        value: String,
    ) {
        try {
            session?.setParameters(mapOf(key to value))
        } catch (e: Exception) {
            // Another HAL (or an older framework) without vendor parameters.
            Log.d(TAG, "setParameters $key: ${e.message}")
        }
    }

    private fun parameter(key: String): String? =
        try {
            session?.getParameters(listOf(key))?.get(key)
        } catch (_: Exception) {
            null
        }

    private fun startKeepAlive() {
        stopKeepAlive()
        keepAliveTask =
            keepAlive.scheduleWithFixedDelay({ setParameter(KEY_POWER, "1") }, KEEP_ALIVE_MS, KEEP_ALIVE_MS, TimeUnit.MILLISECONDS)
    }

    private fun stopKeepAlive() {
        keepAliveTask?.cancel(false)
        keepAliveTask = null
    }

    /** What [find] saw: the FM module to use, and whether it is the open TEF668x HAL. */
    class Probe(
        val manager: RadioManager,
        val module: RadioManager.ModuleProperties,
        val isTef668x: Boolean,
    )

    companion object {
        private const val TAG = "LibreHU-FM-BR"
        private const val TUNE_TIMEOUT_MS = 3_000L

        // A full-band seek with nothing on air takes about a second per MHz on the TEF668x HAL.
        private const val SEEK_TIMEOUT_MS = 25_000L
        private const val RDS_WAIT_MS = 1_000L
        private const val MAX_SCAN_STATIONS = 60

        /** The broadcastradio FM module, preferring the open TEF668x HAL; null when there is none (or no service). */
        fun find(context: Context): Probe? =
            try {
                val m = context.getSystemService(RadioManager::class.java)
                val modules = ArrayList<RadioManager.ModuleProperties>()
                if (m == null || m.listModules(modules) != RadioManager.STATUS_OK) {
                    null
                } else {
                    val fm =
                        modules.filter { mod ->
                            mod.getClassId() == RadioManager.CLASS_AM_FM && mod.getBands().orEmpty().any { it.isFmBand() }
                        }
                    for (mod in fm) Log.i(TAG, "module ${mod.getId()}: ${mod.getImplementor()} / ${mod.getProduct()} / ${mod.getServiceName()}")
                    val tef =
                        fm.firstOrNull {
                            BroadcastRadioMapping.isTef668x(it.getImplementor(), it.getProduct(), it.getServiceName())
                        }
                    (tef ?: fm.firstOrNull())?.let { Probe(m, it, tef != null) }
                }
            } catch (e: Throwable) {
                // No broadcastradio service, or the permission is missing (not a privileged install).
                Log.i(TAG, "no broadcastradio module: ${e.message}")
                null
            }

        fun create(probe: Probe?): BroadcastRadioTuner =
            BroadcastRadioTuner(
                probe?.manager,
                probe?.module,
                if (probe == null) IllegalStateException("No broadcastradio FM module") else null,
            )
    }
}
