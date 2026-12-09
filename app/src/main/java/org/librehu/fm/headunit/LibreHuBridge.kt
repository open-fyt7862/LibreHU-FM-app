package org.librehu.fm.headunit

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import org.librehu.service.ILibreHuCallback
import org.librehu.service.ILibreHuService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * LibreHU-service integration (https://github.com/LibreHU/LibreHU-service):
 * - asks for the radio antenna power while the radio plays (API 2 `setRadioAntenna`), unless the antenna amplifier
 *   setting is off. The service keeps it off while the ignition is off;
 * - on a head unit whose sound processor takes the tuner on an analog input (FYT 6315 profile, API 11), claims that
 *   input for the radio ([externalRadioAudio]): the service switches the input, tells the MCU, holds the audio focus,
 *   ducks and mutes, and reports what happens to the claim ([HeadUnitBridge.RadioSourceListener]).
 */
class LibreHuBridge(
    private val context: Context,
) : HeadUnitBridge {
    override val name = "LibreHU-service"

    @Volatile
    private var service: ILibreHuService? = null

    @Volatile
    private var radioOn = false

    @Volatile
    private var allowed = true
    private var bound = false
    private val connected = CountDownLatch(1)

    /** API 11 and an FYT profile: the radio's sound is the service's to switch. */
    @Volatile
    private var claims = false

    /** Current claim id (> 0), or 0. */
    @Volatile
    private var claimId = 0

    /** A claim existed when the service went away: claim again when it is back (the radio keeps playing). */
    @Volatile
    private var reclaim = false

    @Volatile
    private var listener: HeadUnitBridge.RadioSourceListener? = null

    /** Identifies this app's claim: the service ends it if this process dies. */
    private val token = Binder()

    override val externalRadioAudio: Boolean get() = claims

    // The service holds Android's audio focus on the radio input's behalf.
    override val managesAudioFocus: Boolean get() = claims

    private val callback =
        object : ILibreHuCallback.Stub() {
            override fun onVehicleFlags(flags: Int) {}

            override fun onAudioChanged() {}

            override fun onMcuFrame(
                cmd: Int,
                data: ByteArray?,
                fromMcu: Boolean,
            ) {}

            override fun onKey(
                channel: Int,
                values: IntArray?,
                released: Boolean,
                learning: Boolean,
            ) {}

            override fun onCanData(data: ByteArray?) {}

            override fun onAudioSourceChanged(
                source: Int,
                id: Int,
                reason: Int,
            ) = sourceChanged(id, reason)
        }

    private val connection =
        object : ServiceConnection {
            override fun onServiceConnected(
                name: ComponentName?,
                binder: IBinder?,
            ) {
                val s = binder?.let { ILibreHuService.Stub.asInterface(it) }
                service = s
                claims = s != null && supportsClaims(s)
                if (claims) {
                    try {
                        s?.registerCallback(callback)
                    } catch (e: RemoteException) {
                        Log.w(TAG, "registerCallback: ${e.message}")
                    }
                }
                Log.i(TAG, "LibreHU-service connected; radio input claims: $claims")
                connected.countDown()
                apply()
                if (reclaim && radioOn) {
                    reclaim = false
                    // Back from a service restart while the radio played: same input, not muted.
                    claim(0)?.let { Log.w(TAG, "radio input not claimed again: $it") }
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                service = null
                if (claimId > 0) reclaim = true
                claimId = 0
            }
        }

    init {
        bound =
            try {
                context.bindService(Intent(ACTION_BIND).setPackage(PACKAGE), connection, Context.BIND_AUTO_CREATE)
            } catch (e: SecurityException) {
                Log.w(TAG, "LibreHU-service: ${e.message}")
                false
            }
        if (!bound) connected.countDown()
    }

    override fun awaitReady(timeoutMs: Long) {
        try {
            connected.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        }
    }

    override fun onRadioOn() {
        radioOn = true
        apply()
    }

    override fun onRadioOff() {
        radioOn = false
        reclaim = false
        releaseClaim()
        apply()
    }

    override fun claimRadioSource(): String? {
        if (!claims) return null
        return claim(ILibreHuService.CLAIM_FLAG_START_MUTED)
    }

    override fun setRadioMuted(muted: Boolean) {
        val id = claimId
        if (id <= 0) return
        try {
            service?.setClaimMuted(id, muted)
        } catch (e: RemoteException) {
            Log.w(TAG, "setClaimMuted: ${e.message}")
        }
    }

    override fun setRadioSourceListener(listener: HeadUnitBridge.RadioSourceListener?) {
        this.listener = listener
    }

    override fun setAntennaPower(allowed: Boolean) {
        this.allowed = allowed
        apply()
    }

    override fun release() {
        onRadioOff()
        if (bound) {
            try {
                service?.unregisterCallback(callback)
            } catch (_: RemoteException) {
            }
            try {
                context.unbindService(connection)
            } catch (_: IllegalArgumentException) {
            }
        }
        bound = false
    }

    private fun claim(flags: Int): String? {
        val s = service ?: return "LibreHU-service not connected"
        val id =
            try {
                s.claimAudioSource(ILibreHuService.SOURCE_RADIO, token, flags)
            } catch (e: RemoteException) {
                return e.message ?: "LibreHU-service error"
            } catch (e: SecurityException) {
                return "permission org.librehu.permission.AUDIO_SOURCE missing"
            }
        if (id > 0) {
            claimId = id
            return null
        }
        return when (id) {
            ILibreHuService.CLAIM_ERR_HW -> "sound processor error"
            ILibreHuService.CLAIM_ERR_NOT_POWERED -> "head unit asleep"
            ILibreHuService.CLAIM_ERR_DENIED -> "refused"
            ILibreHuService.CLAIM_ERR_BAD_SOURCE -> "no radio input"
            else -> "LibreHU-service too old (needs API 11)"
        }
    }

    private fun releaseClaim() {
        val id = claimId
        claimId = 0
        if (id <= 0) return
        try {
            service?.releaseAudioSource(id)
        } catch (e: RemoteException) {
            Log.w(TAG, "releaseAudioSource: ${e.message}")
        }
    }

    /** The service's word on the claim (binder thread). */
    private fun sourceChanged(
        id: Int,
        reason: Int,
    ) {
        if (id != claimId || id <= 0) return
        Log.i(TAG, "radio input: reason $reason")
        when (reason) {
            ILibreHuCallback.REASON_PREEMPTED, ILibreHuCallback.REASON_FOCUS_LOST, ILibreHuCallback.REASON_RELEASED -> {
                claimId = 0
                listener?.onRadioSourceLost()
            }
            ILibreHuCallback.REASON_SUSPENDED -> listener?.onRadioSuspended()
            ILibreHuCallback.REASON_RESUMED -> listener?.onRadioResumed()
            // Granted, calls (overlay), transient mute: the service handles the sound; the radio keeps tuning.
            ILibreHuCallback.REASON_HW_ERROR -> Log.w(TAG, "radio input: sound processor error")
            else -> {}
        }
    }

    private fun supportsClaims(s: ILibreHuService): Boolean =
        try {
            s.apiVersion >= 11 && s.mcuProtocol.orEmpty().contains(FYT_PROFILE, ignoreCase = true)
        } catch (e: RemoteException) {
            false
        }

    private fun apply() {
        val s = service ?: return
        try {
            if (s.apiVersion >= 2) s.setRadioAntenna(radioOn && allowed) else Log.w(TAG, "LibreHU-service API < 2: no antenna control")
        } catch (e: RemoteException) {
            Log.w(TAG, "setRadioAntenna: ${e.message}")
        }
    }

    private companion object {
        const val TAG = "LibreHU-FM"
        const val PACKAGE = "org.librehu.service"
        const val ACTION_BIND = "org.librehu.service.BIND"

        /**
         * In the MCU profile's name (getMcuProtocol returns it, e.g. "FYT 6315 (UIS7862, ...)"): FYT units take the
         * tuner on an analog input. A dedicated capability flag in LibreHU-service would be better (open item).
         */
        const val FYT_PROFILE = "FYT"
    }
}
