package org.librehu.fm.headunit

import android.content.Context

/**
 * What the radio needs from the head unit around the FM chip: antenna power and, with Jancar ivi-services, telling
 * the head unit that the radio is the active source. Each branch of this repository provides its implementation:
 * `main` none, `ivi` Jancar ivi-services, `librehu-service` LibreHU-service.
 */
interface HeadUnitBridge {
    /** Radio powered up: switch the antenna on, claim the source. */
    fun onRadioOn() {}

    /** Radio powered down. */
    fun onRadioOff() {}

    /** Antenna amplifier setting: the antenna is powered with the radio only when [allowed]. Applied at once. */
    fun setAntennaPower(allowed: Boolean) {}

    fun release() {}

    /** Shown in the settings / about line. */
    val name: String

    /**
     * True when the head unit arbitrates the audio sources itself and takes the Android audio focus on the radio's
     * behalf (Jancar ivi-services does when the radio opens). The app must then not request the focus, or it
     * immediately loses it to the head unit and stops.
     */
    val managesAudioFocus: Boolean get() = false

    /**
     * True when the tuner's sound reaches the speakers through an analog input of the sound processor that the head
     * unit switches (FYT UIS7862 with LibreHU-service): the app plays nothing for the radio ([org.librehu.fm.FmAudio]
     * path EXTERNAL), claims the input with [claimRadioSource] and mutes it with [setRadioMuted]. Such a bridge also
     * sets [managesAudioFocus], since the head unit holds the focus for its input.
     */
    val externalRadioAudio: Boolean get() = false

    /**
     * Before the tuner powers up: take the radio input, muted until [setRadioMuted] (false) after the first tune.
     * Null when granted; otherwise the reason it was refused, shown to the user.
     */
    fun claimRadioSource(): String? = null

    /** Mute or unmute the claimed radio input (ducking, or the first tune done). */
    fun setRadioMuted(muted: Boolean) {}

    /** What the head unit tells the radio about its claimed input ([externalRadioAudio] bridges only). */
    interface RadioSourceListener {
        /** Another source took the input, or the audio focus was lost: the radio stops. */
        fun onRadioSourceLost()

        /** The unit goes to sleep (ACC off): tuner off, the claim kept. */
        fun onRadioSuspended()

        /** Back from sleep with the radio input: the radio plays again. */
        fun onRadioResumed()

        /** The head unit could not switch its input (sound processor error): shown; the tuner rests, the claim stays. */
        fun onRadioSourceError(reason: String)

        /**
         * The head unit muted the radio input for a moment ([muted] true: a call, a navigation prompt, a transient
         * mute) or gave it back (false). The tuner keeps running; only shown.
         */
        fun onRadioSourceMuted(muted: Boolean) {}
    }

    fun setRadioSourceListener(listener: RadioSourceListener?) {}

    /**
     * Called on the radio's chip thread before each power-up: a bridge whose head unit is reached asynchronously (a
     * bound service) waits here, at most [timeoutMs], so that [externalRadioAudio] and [managesAudioFocus] are known.
     */
    fun awaitReady(timeoutMs: Long) {}

    companion object {
        fun create(context: Context): HeadUnitBridge =
            if (isInstalled(context, "org.librehu.service")) LibreHuBridge(context) else NoHeadUnit

        private fun isInstalled(
            context: Context,
            pkg: String,
        ): Boolean =
            try {
                context.packageManager.getPackageInfo(pkg, 0)
                true
            } catch (_: Exception) {
                false
            }
    }
}

/** Plain Android device: the antenna is not switched (passive antenna or always powered). */
object NoHeadUnit : HeadUnitBridge {
    override val name = "Android"
}

/** True when this edition switches the antenna amplifier power itself: the setting is shown. */
fun switchesAntenna(context: Context): Boolean =
    try {
        context.packageManager.getPackageInfo("org.librehu.service", 0)
        true
    } catch (_: Exception) {
        false
    }
