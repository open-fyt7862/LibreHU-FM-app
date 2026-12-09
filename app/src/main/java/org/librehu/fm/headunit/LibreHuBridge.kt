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
 * - on a head unit whose sound processor takes the tuner on an analog input (FYT 6315 profile: API 12, proposed, and
 *   the capability "audio.claims"), claims that input for the radio ([externalRadioAudio]): the service switches the
 *   input, tells the MCU, holds the audio focus, ducks and mutes, and reports what happens to the claim
 *   ([HeadUnitBridge.RadioSourceListener]).
 *
 * Threads: the radio calls in on its chip thread, the connection runs on the main thread, the service's callback on a
 * binder thread. [lock] serialises the claim state; a claim call holds it across the binder call, so the service's
 * word on a new claim (oneway, possibly delivered before the reply) waits until the claim id is known.
 */
class LibreHuBridge(
    private val context: Context,
) : HeadUnitBridge {
    override val name = "LibreHU-service"

    private val lock = Any()

    @Volatile
    private var service: ILibreHuService? = null

    @Volatile
    private var radioOn = false

    @Volatile
    private var allowed = true

    @Volatile
    private var bound = false

    /** [release] was called: no new claim. */
    @Volatile
    private var released = false

    private val connected = CountDownLatch(1)

    /** The first wait for the service timed out: later power-ups do not wait again. */
    @Volatile
    private var gaveUpWaiting = false

    /** The service offers the claims: the radio's sound is the service's to switch. */
    @Volatile
    private var claims = false

    /** Current claim id (> 0), or 0. Under [lock]. */
    private var claimId = 0

    /** A claim existed when the service went away: claim again when it is back (the radio keeps playing). Under [lock]. */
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
            ) = connected(binder?.let { ILibreHuService.Stub.asInterface(it) })

            override fun onServiceDisconnected(name: ComponentName?) {
                service = null
                synchronized(lock) {
                    if (claimId > 0) reclaim = true
                    claimId = 0
                }
            }

            // The binding is gone for good (the service was updated or its process removed): Android does not
            // reconnect this connection, so bind again. A pending re-claim stays pending.
            override fun onBindingDied(name: ComponentName?) {
                Log.w(TAG, "LibreHU-service binding died: binding again")
                onServiceDisconnected(name)
                unbind()
                if (!released) bind()
            }

            override fun onNullBinding(name: ComponentName?) {
                Log.w(TAG, "LibreHU-service returned no binder")
                connected.countDown()
            }
        }

    init {
        bind()
    }

    private fun bind() {
        bound =
            try {
                context.bindService(Intent(ACTION_BIND).setPackage(PACKAGE), connection, Context.BIND_AUTO_CREATE)
            } catch (e: SecurityException) {
                Log.w(TAG, "LibreHU-service: ${e.message}")
                false
            }
        if (!bound) connected.countDown()
    }

    private fun unbind() {
        if (!bound) return
        bound = false
        try {
            context.unbindService(connection)
        } catch (_: IllegalArgumentException) {
        }
    }

    /** Main thread. */
    private fun connected(s: ILibreHuService?) {
        val wasExternal = claims
        service = s
        claims = s != null && supportsClaims(s)
        if (claims) call("registerCallback", Unit) { s?.registerCallback(callback) }
        Log.i(TAG, "LibreHU-service connected; radio input claims: $claims")
        connected.countDown()
        apply()
        if (!claims) return
        var lost: String? = null
        synchronized(lock) {
            if (reclaim && radioOn && !released) {
                // Back from a service restart while the radio played: same input, not muted.
                reclaim = false
                lost = claimLocked(0)?.let { "radio input not claimed again: $it" }
            } else if (radioOn && claimId == 0 && !wasExternal && !released) {
                // Connected after the radio started on Android's audio path, which is silent on such a unit: stop
                // it; the next play claims the input.
                lost = "LibreHU-service connected after the radio started"
            }
        }
        lost?.let {
            Log.w(TAG, it)
            listener?.onRadioSourceLost()
        }
    }

    override fun awaitReady(timeoutMs: Long) {
        if (gaveUpWaiting) return
        try {
            if (!connected.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                gaveUpWaiting = true
                Log.w(TAG, "LibreHU-service not connected after $timeoutMs ms: not waiting again")
            }
        } catch (_: InterruptedException) {
        }
    }

    override fun onRadioOn() {
        radioOn = true
        apply()
    }

    override fun onRadioOff() {
        radioOn = false
        synchronized(lock) {
            reclaim = false
            releaseLocked()
        }
        apply()
    }

    override fun claimRadioSource(): String? {
        if (!claims) return null
        return synchronized(lock) { claimLocked(ILibreHuService.CLAIM_FLAG_START_MUTED) }
    }

    override fun setRadioMuted(muted: Boolean) {
        synchronized(lock) {
            val id = claimId
            if (id <= 0) return
            call("setClaimMuted", Unit) { service?.setClaimMuted(id, muted) }
        }
    }

    override fun setRadioSourceListener(listener: HeadUnitBridge.RadioSourceListener?) {
        this.listener = listener
    }

    override fun setAntennaPower(allowed: Boolean) {
        this.allowed = allowed
        apply()
    }

    /** Chip thread (FmService.onDestroy), after the power-down. */
    override fun release() {
        released = true
        onRadioOff()
        if (bound) call("unregisterCallback", Unit) { service?.unregisterCallback(callback) }
        unbind()
    }

    /** Under [lock]. Null when the input is claimed, else why not. */
    private fun claimLocked(flags: Int): String? {
        if (released) return "radio stopped"
        val s = service ?: return "LibreHU-service not connected"
        val id =
            try {
                s.claimAudioSource(ILibreHuService.SOURCE_RADIO, token, flags)
            } catch (e: SecurityException) {
                return "permission org.librehu.permission.AUDIO_SOURCE missing"
            } catch (e: RemoteException) {
                return e.message ?: "LibreHU-service error"
            } catch (e: RuntimeException) {
                return e.message ?: "LibreHU-service error"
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
            else -> "LibreHU-service too old (needs the audio source claims)"
        }
    }

    /** Under [lock]. */
    private fun releaseLocked() {
        val id = claimId
        claimId = 0
        if (id <= 0) return
        call("releaseAudioSource", Unit) { service?.releaseAudioSource(id) }
    }

    /** The service's word on the claim (binder thread). */
    private fun sourceChanged(
        id: Int,
        reason: Int,
    ) {
        val l: HeadUnitBridge.RadioSourceListener?
        synchronized(lock) {
            if (id != claimId || id <= 0) return
            if (reason == ILibreHuCallback.REASON_PREEMPTED ||
                reason == ILibreHuCallback.REASON_FOCUS_LOST ||
                reason == ILibreHuCallback.REASON_RELEASED
            ) {
                claimId = 0
            }
            l = listener
        }
        Log.i(TAG, "radio input: reason $reason")
        when (reason) {
            ILibreHuCallback.REASON_PREEMPTED, ILibreHuCallback.REASON_FOCUS_LOST, ILibreHuCallback.REASON_RELEASED ->
                l?.onRadioSourceLost()
            ILibreHuCallback.REASON_SUSPENDED -> l?.onRadioSuspended()
            ILibreHuCallback.REASON_RESUMED -> l?.onRadioResumed()
            ILibreHuCallback.REASON_HW_ERROR -> l?.onRadioSourceError("sound processor error")
            // Calls and prompts (overlay), transient mutes: the service handles the sound; the radio keeps tuning.
            ILibreHuCallback.REASON_OVERLAY_START, ILibreHuCallback.REASON_TRANSIENT_MUTE -> l?.onRadioSourceMuted(true)
            ILibreHuCallback.REASON_OVERLAY_END, ILibreHuCallback.REASON_TRANSIENT_UNMUTE -> l?.onRadioSourceMuted(false)
            else -> {}
        }
    }

    private fun supportsClaims(s: ILibreHuService): Boolean =
        call("getCapabilities", false) {
            s.apiVersion >= CLAIMS_API && offers(s.capabilities?.getString(CAP_CLAIMS))
        }

    private fun apply() {
        val s = service ?: return
        call("setRadioAntenna", Unit) {
            if (s.apiVersion >= 2) s.setRadioAntenna(radioOn && allowed) else Log.w(TAG, "LibreHU-service API < 2: no antenna control")
        }
    }

    /** A binder call that must not take the app down: a dead service, a refused caller, a bug on its side. */
    private inline fun <T> call(
        what: String,
        fallback: T,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (e: RemoteException) {
            Log.w(TAG, "$what: ${e.message}")
            fallback
        } catch (e: RuntimeException) {
            Log.w(TAG, "$what: $e")
            fallback
        }

    internal companion object {
        const val TAG = "LibreHU-FM"
        const val PACKAGE = "org.librehu.service"
        const val ACTION_BIND = "org.librehu.service.BIND"

        /** First API with the claims (proposed: API 11 is main-beta's getPlatformInfo… block). */
        const val CLAIMS_API = 12

        /** getCapabilities() key of the claims (proposed, radio-hal/INTERFACES.md §6). */
        const val CAP_CLAIMS = "audio.claims"

        /** A capability value ("AVAILABLE", "EXPERIMENTAL:why", "ABSENT:why"...) that means it can be used. */
        fun offers(value: String?): Boolean {
            val support = value?.substringBefore(':') ?: return false
            return support == "AVAILABLE" || support == "EXPERIMENTAL"
        }
    }
}
