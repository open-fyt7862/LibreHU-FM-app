package org.librehu.fm.tuner

import android.content.Context
import android.util.Log
import java.io.File

/** Picks the FM tuner backend once, when the radio service starts. */
object Tuners {
    enum class Choice { MEDIATEK, BROADCAST_RADIO }

    /** The backend the radio service picked, for the journal; null before the service first started. */
    @Volatile
    var current: FmTuner? = null
        private set

    /**
     * Rules, in order:
     * 1. the open TEF668x broadcastradio HAL (FYT UIS7862, Stage 3): broadcastradio. Checked first because such a unit
     *    may also have a `/dev/fm` for an internal FM chip that is not wired to anything;
     * 2. a MediaTek `/dev/fm` with its library loaded: MediaTek, as before (Jancar UJC201 and other MediaTek units);
     * 3. any other broadcastradio FM module: broadcastradio;
     * 4. otherwise MediaTek, which reports why it cannot start.
     */
    fun choose(
        broadcastRadio: Boolean,
        broadcastRadioIsTef668x: Boolean,
        mediatekLoaded: Boolean,
        devFm: Boolean,
    ): Choice =
        when {
            broadcastRadio && broadcastRadioIsTef668x -> Choice.BROADCAST_RADIO
            mediatekLoaded && devFm -> Choice.MEDIATEK
            broadcastRadio -> Choice.BROADCAST_RADIO
            else -> Choice.MEDIATEK
        }

    fun select(context: Context): FmTuner {
        val probe = BroadcastRadioTuner.find(context)
        val devFm = File("/dev/fm").exists()
        val choice = choose(probe != null, probe?.isTef668x == true, MtkTuner.loadError == null, devFm)
        val tuner = if (choice == Choice.BROADCAST_RADIO) BroadcastRadioTuner.create(probe) else MtkTuner
        current = tuner
        Log.i("LibreHU-FM", "tuner: ${tuner.name} (broadcastradio=${probe != null}, tef668x=${probe?.isTef668x}, /dev/fm=$devFm)")
        return tuner
    }
}
