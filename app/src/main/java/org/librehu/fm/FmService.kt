package org.librehu.fm

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import io.github.jvspier.dabplay.core.Reception
import io.github.jvspier.dabplay.data.ServiceKey
import io.github.jvspier.dabplay.data.Snapshot
import io.github.jvspier.dabplay.engine.EngineState
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.librehu.fm.dab.DabRadio
import org.librehu.fm.dab.DabScan
import org.librehu.fm.dab.DabStatus
import org.librehu.fm.dab.dabLine
import org.librehu.fm.dab.serviceKey
import org.librehu.fm.headunit.HeadUnitBridge
import org.librehu.fm.tuner.BroadcastRadioTuner
import org.librehu.fm.tuner.FmTuner
import org.librehu.fm.tuner.MtkTuner
import org.librehu.fm.tuner.Tuners
import org.librehu.fm.web.CatalogStore
import org.librehu.fm.web.WebCatalog
import org.librehu.fm.web.WebLogos
import org.librehu.fm.web.WebPlayer
import org.librehu.fm.web.WebStation

/**
 * Owns the FM chip: power, tuning, seek, scan, RDS, audio, audio focus and the media session (used by the
 * launcher, the steering wheel keys and the notification). All chip calls run on one thread. Also plays the internet
 * stations ([WebPlayer], main thread): one source at a time, behind the same media session.
 */
class FmService : Service() {
    // The FM chip backend, chosen once in onCreate (Tuners.select): MediaTek /dev/fm, or Android's broadcastradio HAL.
    private lateinit var tuner: FmTuner
    private val chip = Executors.newSingleThreadExecutor { r -> Thread(r, "fm-chip") }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val audio: FmAudio =
        FmAudio { mute ->
            chip.execute {
                if (!state.value.poweredOn) return@execute
                // External input (FYT): the head unit mutes it; otherwise the chip itself.
                if (audio.external) bridge.setRadioMuted(mute) else tuner.setMute(mute)
            }
        }

    /** The head unit put the radio to sleep (ACC off) while it kept the claim (chip thread). */
    private var suspended = false
    private lateinit var store: RadioStore
    private lateinit var logos: StationLogos
    private lateinit var bridge: HeadUnitBridge
    private lateinit var dab: DabRadio

    /** The DAB engine played at its last report: a stop afterwards (another player took the sound) ends the wish. */
    private var dabWasPlaying = false
    private var lastDabSong = ""
    private lateinit var session: MediaSession
    private lateinit var audioManager: AudioManager
    private lateinit var settings: StateFlow<Settings>
    private lateinit var web: WebPlayer
    private lateinit var catalog: CatalogStore
    private var network: ConnectivityManager.NetworkCallback? = null
    private var focusRequest: AudioFocusRequest? = null
    private var deviceOpen = false

    @Volatile
    private var rdsThread: Thread? = null

    /** Chip kept on while another source plays, for the traffic announcements of the station (chip thread). */
    @Volatile
    private var standby = false
    private var taFocus: AudioFocusRequest? = null

    /** Radio playing: its volume before the announcement (ducked by another app), given back after. */
    private var taVolume: Float? = null
    private var announceSince = 0L
    private var taBlocked = false

    /** The chip forced to mono by [applyReception], the search threshold changed (chip thread). */
    private var monoSet = false
    private var searchSet = false
    private val signalPending = AtomicBoolean(false)
    private var lastClock = 0L
    private var lastClockAt = 0L

    override fun onCreate() {
        super.onCreate()
        store = RadioStore(this)
        logos = StationLogos(this)
        settings = RadioSettings.get(this)
        audioManager = getSystemService(AudioManager::class.java)
        tuner = Tuners.select(this)
        // An earlier version sent AudioFmPreStop=1 at each stop, which mutes the media of the whole unit until reboot.
        chip.execute { clearFmPreStop() }
        // Band plan before any power-up (queued first on the chip thread).
        chip.execute { applyRegion(settings.value.band) }
        bridge = HeadUnitBridge.create(this)
        bridge.setAntennaPower(settings.value.antennaPower)
        audio.external = bridge.externalRadioAudio
        bridge.setRadioSourceListener(radioSourceListener)
        dab = DabRadio.get(this)
        dab.announcements = settings.value.trafficAnnouncements
        val webStations = store.webStations
        _state.update {
            it.copy(
                available = tuner.loadError == null,
                error = tuner.loadError?.message.orEmpty(),
                externalAudio = audio.external,
                frequency = store.frequency,
                presets = store.presets,
                stations = store.stations,
                source = store.source,
                webStations = webStations,
                web = webStations.firstOrNull { st -> st.id == store.webCurrent } ?: webStations.firstOrNull(),
            )
        }
        web = WebPlayer(this, userAgent(), ::onWebStatus)
        catalog = CatalogStore(this)
        watchNetwork()
        // Internet stream of the FM station played, once its name is stable: offered on the FM screen.
        scope.launch {
            combine(state.map { Triple(it.frequency, it.logoName, it.poweredOn) }, settings) { st, set ->
                Triple(st, set.webSuggest, set.webQuality)
            }.distinctUntilChanged()
                .collectLatest { (st, suggest, quality) ->
                    val (freq, name, on) = st
                    if (!suggest || !on || name.isEmpty()) {
                        _state.update { it.copy(fmWeb = null) }
                        return@collectLatest
                    }
                    delay(LOGO_NAME_STABLE_MS)
                    val found = withContext(Dispatchers.IO) { fmStream(name, quality) }
                    _state.update { if (it.frequency == freq) it.copy(fmWeb = found) else it }
                }
        }
        // Logo of the internet station played: chosen by hand, or kept per station and downloaded once.
        scope.launch {
            combine(state.map { it.web }.distinctUntilChanged(), WebLogos.changed, settings.map { it.logos && !it.logosOffline }) { st, _, dl ->
                st to dl
            }.collectLatest { (st, download) ->
                val bitmap = if (st == null) null else withContext(Dispatchers.IO) { WebLogos.load(this@FmService, st, download) }
                _state.update { if (it.web?.id == st?.id) it.copy(webLogo = bitmap) else it }
            }
        }
        session =
            MediaSession(this, "LibreHU-FM").apply {
                setCallback(sessionCallback)
                setSessionActivity(
                    PendingIntent.getActivity(
                        this@FmService,
                        0,
                        Intent(this@FmService, MainActivity::class.java),
                        PendingIntent.FLAG_IMMUTABLE,
                    ),
                )
            }
        // Station logo: cached one at once, network lookup once the RDS name is stable (some stations scroll it).
        scope.launch {
            combine(state.map { it.frequency to it.logoName }, settings, StationLogos.changed) { key, set, changed ->
                Triple(key, set.logos, Triple(set.logosOffline, set.serverUrl, set.countryCode to changed))
            }.distinctUntilChanged()
                .map { it.first }
                .collectLatest { (freq, name) ->
                    val cached = withContext(Dispatchers.IO) { logos.cached(freq) }
                    _state.update { if (it.frequency == freq) it.copy(logo = cached) else it }
                    if (name.isEmpty()) return@collectLatest
                    delay(LOGO_NAME_STABLE_MS)
                    val found = withContext(Dispatchers.IO) { logos.find(freq, name) }
                    if (found != null) _state.update { if (it.frequency == freq) it.copy(logo = found) else it }
                }
        }
        // RDS settings applied at once while the radio plays.
        scope.launch {
            settings
                .map { listOf(it.rds, it.radioText, it.pty, it.rtPlus) }
                .distinctUntilChanged()
                .collect { (rds, radioText, pty, rtPlus) ->
                    if (!radioText) _state.update { it.copy(radioText = "") }
                    if (!pty) _state.update { it.copy(pty = 0) }
                    if (!rtPlus) _state.update { it.copy(song = "", artist = "") }
                    chip.execute {
                        if (!state.value.poweredOn) return@execute
                        if (rds && rdsThread == null) {
                            tuner.setRds(true)
                            startRds()
                        } else if (!rds && rdsThread != null) {
                            stopRds()
                            tuner.setRds(false)
                            _state.update {
                                it.copy(ps = "", radioText = "", song = "", artist = "", callSign = "", pty = 0, tp = false, ta = false)
                            }
                        }
                    }
                }
        }
        // Band plan changed: frequency moved onto the new band's channels; a playing radio is powered again, the
        // driver sets the de-emphasis at power-up.
        scope.launch {
            settings
                .map { it.band }
                .distinctUntilChanged()
                .drop(1)
                .collect { region ->
                    chip.execute {
                        applyRegion(region)
                        val f = Band.clamp(state.value.frequency)
                        if (f != state.value.frequency) setFrequency(f)
                        if (state.value.poweredOn) {
                            powerOff(keepTa = false)
                            powerOn()
                        } else if (standby) {
                            powerDownChip()
                        }
                    }
                }
        }
        scope.launch {
            // Not on each signal reading (every second): the session, widget and notification do not show it.
            state.map { it.copy(rssi = null, stereo = false) }.distinctUntilChanged().collect { s ->
                updateSession(s)
                RadioWidget.updateAll(this@FmService, s)
                if (s.playing || s.standby) notify(s)
            }
        }
        // Forced mono and search threshold applied at once while the chip is on.
        scope.launch {
            settings
                .map { it.forceMono to it.localSearch }
                .distinctUntilChanged()
                .drop(1)
                .collect { chip.execute { if (state.value.poweredOn || standby) applyReception() } }
        }
        // DAB+ dongle: the engine's state and the stations found into the radio state; its pictures decoded aside.
        scope.launch {
            combine(dab.engine.state, dab.store.state) { e, st -> e to st }.collect { (e, st) -> onDabState(e, st) }
        }
        scope.launch {
            dab.engine.state
                .map { it.slide }
                .distinctUntilChanged()
                .collectLatest { bytes ->
                    val picture = bytes?.let { b -> withContext(Dispatchers.Default) { runCatching { BitmapFactory.decodeByteArray(b, 0, b.size) }.getOrNull() } }
                    _state.update { it.copy(dabSlide = picture) }
                }
        }
        scope.launch { settings.map { it.trafficAnnouncements }.distinctUntilChanged().collect { dab.announcements = it } }
        // A dongle plugged in before the radio started: connected now (Android asks once for the USB access).
        dab.connect()
        // Antenna amplifier setting applied at once (chip thread, in order with the power up / down).
        scope.launch {
            settings
                .map { it.antennaPower }
                .distinctUntilChanged()
                .drop(1)
                .collect { on -> chip.execute { bridge.setAntennaPower(on) } }
        }
        // Traffic announcements turned off during the standby: the chip goes off.
        scope.launch {
            settings
                .map { it.trafficAnnouncements }
                .distinctUntilChanged()
                .drop(1)
                .collect { on -> if (!on) chip.execute { if (standby) powerDownChip() } }
        }
        // Signal and stereo of the tuned station, every second while the chip is on.
        scope.launch {
            while (true) {
                delay(SIGNAL_POLL_MS)
                val s = state.value
                if (!s.poweredOn && !s.standby) {
                    if (s.rssi != null) _state.update { it.copy(rssi = null, stereo = false) }
                    continue
                }
                if (s.scanning || s.busy || !signalPending.compareAndSet(false, true)) continue
                chip.execute {
                    signalPending.set(false)
                    if (!state.value.poweredOn && !standby) return@execute
                    val sig = tuner.getSignal()
                    _state.update { it.copy(rssi = sig?.getOrNull(0), stereo = sig?.getOrNull(1) == 1) }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        // Started with startForegroundService(): always go foreground first.
        startForegroundCompat(state.value)
        when (intent?.action) {
            ACTION_PLAY -> {
                play()
            }

            ACTION_PAUSE -> {
                pause()
            }

            ACTION_TOGGLE -> {
                if (state.value.playing) pause() else play()
            }

            ACTION_PLAY_WEB -> {
                val id = intent.getStringExtra(EXTRA_STATION)
                // A station of the catalogue (not saved) comes whole; a saved one by its id.
                val given = intent.getStringExtra(EXTRA_STATION_JSON)?.let { runCatching { WebStation.fromJson(org.json.JSONObject(it)) }.getOrNull() }
                val st = given ?: state.value.webStations.firstOrNull { it.id == id } ?: state.value.web
                val fromFm = intent.getIntExtra(EXTRA_FROM_FM, 0)
                if (st != null) playWeb(st, fromFm)
            }

            ACTION_PLAY_FM -> {
                playFm()
            }

            ACTION_PLAY_DAB -> {
                playDab(intent.getStringExtra(EXTRA_STATION))
            }

            ACTION_DAB_SCAN -> {
                dab.connect()
                dab.engine.scan()
            }

            ACTION_DAB_FAVOURITE -> {
                (intent.getStringExtra(EXTRA_STATION) ?: state.value.dab?.key)?.let(::serviceKey)?.let { dab.store.toggleFavourite(it) }
            }

            ACTION_NEXT -> {
                next(true)
            }

            ACTION_PREVIOUS -> {
                next(false)
            }

            ACTION_SEEK_UP -> {
                seek(true)
            }

            ACTION_SEEK_DOWN -> {
                seek(false)
            }

            ACTION_STEP_UP -> {
                tune(state.value.frequency + Band.STEP)
            }

            ACTION_STEP_DOWN -> {
                tune(state.value.frequency - Band.STEP)
            }

            ACTION_TUNE -> {
                tune(intent.getIntExtra(EXTRA_FREQUENCY, state.value.frequency))
                // An FM station chosen while an internet or DAB station plays: the radio goes back to FM.
                if (state.value.source != Source.FM && state.value.playing) playFm()
            }

            ACTION_SCAN -> {
                scan()
            }

            ACTION_STOP_SCAN -> {
                tuner.stopScan()
            }

            ACTION_TOGGLE_PRESET -> {
                togglePreset()
            }

            ACTION_STOP_STANDBY -> {
                chip.execute { if (standby) powerDownChip() }
            }

            else -> {}
        }
        chip.execute { if (!state.value.playing && !standby) scope.launch { stopForeground(STOP_FOREGROUND_REMOVE) } }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // No more head-unit events: they would queue work on the chip thread after its shutdown.
        bridge.setRadioSourceListener(null)
        // On the chip thread, after the power-down: the claim on the head unit's input is released before the bridge.
        chip.execute {
            if (state.value.poweredOn || standby) powerDownChip()
            bridge.release()
            tuner.release()
        }
        chip.shutdown()
        web.release()
        network?.let { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) }
        session.release()
        scope.cancel()
        super.onDestroy()
    }

    // --- Source: FM or internet (main thread) ----------------------------------------------------------------------

    /** Play: the source played last. */
    private fun play() {
        val s = state.value
        val st = s.web
        when {
            s.source == Source.WEB && st != null -> playWeb(st)
            s.source == Source.DAB -> playDab(s.dab?.key)
            else -> playFm()
        }
    }

    private fun pause() {
        when (state.value.source) {
            Source.WEB -> web.stop()
            Source.DAB -> pauseDab()
            Source.FM -> powerOff()
        }
    }

    /** FM again: the internet stream or the DAB station stopped, then the chip powered. */
    private fun playFm() {
        // Source first: the stream's stop must not take the service out of the foreground that FM now needs.
        setSource(Source.FM)
        if (web.current.wanted) web.stop()
        if (dab.wanted || state.value.dabWanted) pauseDab()
        powerOn()
    }

    /**
     * A DAB station ([key], else the last one played, else the first found): the FM chip and the internet stream stop,
     * then the dongle plays it. Without a dongle yet, it plays as soon as one is ready (car start, plugged in later).
     */
    private fun playDab(key: String?) {
        val store = dab.store.state.value
        val k = key?.let(::serviceKey) ?: store.lastPlayed ?: store.stations.firstOrNull()?.key
        setSource(Source.DAB)
        if (web.current.wanted) web.stop()
        dab.wanted = true
        _state.update { it.copy(dabWanted = true, error = "") }
        chip.execute {
            if (state.value.poweredOn || standby) powerDownChip()
            scope.launch {
                startForegroundCompat(state.value)
                if (k != null) {
                    // Remembered at once: without a dongle yet, this is the station the engine resumes once it is ready.
                    if (!dab.engine.state.value.dongle) dab.store.played(k)
                    dab.engine.play(k)
                }
                if (!dab.engine.state.value.dongle) dab.connect()
            }
        }
    }

    private fun pauseDab() {
        dab.wanted = false
        dab.engine.pause()
        _state.update { it.copy(dabWanted = false, dabPlaying = false) }
    }

    /** What the DAB engine and its station list report (main thread). */
    private fun onDabState(
        e: EngineState,
        st: Snapshot,
    ) {
        val playing = e.playing || e.tuning
        // Sound stopped while the dongle stays: paused here or by another player (focus lost); no resume later.
        if (dabWasPlaying && !playing && e.dongle && e.scan == null) dab.wanted = false
        dabWasPlaying = playing
        val status =
            when {
                e.unsupportedDongle -> DabStatus.UNSUPPORTED
                e.notResponding -> DabStatus.NOT_RESPONDING
                !e.dongle -> DabStatus.NO_DONGLE
                e.scan != null -> DabStatus.SCANNING
                e.problem != null -> DabStatus.UNPLAYABLE
                e.tuning -> DabStatus.TUNING
                e.playing && e.reception == Reception.LOST -> DabStatus.NO_SIGNAL
                e.playing && e.reception == Reception.WEAK -> DabStatus.WEAK
                e.playing -> DabStatus.PLAYING
                else -> DabStatus.READY
            }
        val np = e.nowPlaying
        val station = e.current ?: st.lastPlayed?.let(st::station)
        if (np != null && np.isSong && np.display != lastDabSong) {
            lastDabSong = np.display
            TitleHistory.add(this, HeardTitle(System.currentTimeMillis(), 0, station?.label.orEmpty().trim(), np.artist.orEmpty(), np.title.orEmpty()))
        }
        _state.update {
            it.copy(
                dabStatus = status,
                dabStations = st.stations.map(DabRadio::station),
                dabFavourites = st.favourites.map { k -> k.toString() },
                dab = station?.let(DabRadio::station) ?: it.dab,
                // Waiting for a dongle (or for it to come back) still counts as playing: the station starts once it is there.
                dabWanted = playing || (dab.wanted && !e.dongle),
                dabPlaying = e.playing && !e.tuning && e.reception != Reception.LOST,
                dabText = np?.display.orEmpty(),
                dabBars = e.signalBars,
                dabScan = e.scan?.let { p -> DabScan(p.channel, p.index, p.total, p.services) },
            )
        }
        if (!state.value.dabWanted && state.value.source == Source.DAB && !standby) stopForeground(STOP_FOREGROUND_REMOVE)
    }

    /**
     * An internet station: the FM chip is switched off (the traffic announcement standby too), then the stream plays.
     * The state says "playing" at once so that the service stays in the foreground meanwhile.
     */
    private fun playWeb(
        st: WebStation,
        fromFm: Int = 0,
    ) {
        setSource(Source.WEB)
        if (dab.wanted || state.value.dabWanted) pauseDab()
        store.webCurrent = st.id
        _state.update {
            it.copy(web = st, webWanted = true, webTitle = if (it.web?.id == st.id) it.webTitle else "", error = "", webFromFm = fromFm)
        }
        if (st.rbUuid.isNotBlank()) {
            val server = settings.value.serverUrl
            scope.launch(Dispatchers.IO) { runCatching { catalog.countClick(server, st.rbUuid) } }
        }
        chip.execute {
            if (state.value.poweredOn || standby) powerDownChip()
            scope.launch {
                startForegroundCompat(state.value)
                web.play(st)
            }
        }
    }

    private fun setSource(source: Source) {
        if (state.value.source == source) return
        store.source = source
        _state.update { it.copy(source = source) }
    }

    /** What the internet player reports (main thread). */
    private fun onWebStatus(w: WebPlayer.Status) {
        // A new song title sent by the stream: into the history of the titles heard ("Artist - Title").
        if (w.playing && w.title.isNotBlank() && w.title != state.value.webTitle) {
            val parts = w.title.split(" - ", limit = 2).map { it.trim() }
            val (artist, song) = if (parts.size == 2 && parts.all { it.isNotEmpty() }) parts[0] to parts[1] else "" to w.title
            TitleHistory.add(this, HeardTitle(System.currentTimeMillis(), 0, w.station?.name.orEmpty(), artist, song))
        }
        _state.update {
            it.copy(
                webWanted = w.wanted,
                webPlaying = w.playing,
                webBuffering = w.buffering,
                webRetrying = w.retrying,
                webTitle = w.title,
                webCodec = codecLabel(w.mime),
                webBitrate = w.bitrate,
            )
        }
        if (!w.wanted && state.value.source == Source.WEB && !standby) stopForeground(STOP_FOREGROUND_REMOVE)
    }

    /** Next / previous internet station, in the list order (wraps around). */
    private fun nextWeb(forward: Boolean) {
        val s = state.value
        val list = s.webStations
        if (list.isEmpty()) return
        val i = list.indexOfFirst { it.id == s.web?.id }
        val target = if (i < 0) list.first() else list[(i + if (forward) 1 else list.size - 1) % list.size]
        playWeb(target)
    }

    /**
     * Internet stream of the FM station named [name]: the catalogue kept for the country when there is one, else a
     * search by name on Radio Browser (as for the logos); only a good name match ([WebCatalog.matchFm]).
     */
    private fun fmStream(
        name: String,
        quality: WebQuality,
    ): WebStation? {
        val set = settings.value
        val kept = catalog.cached(set.countryCode)?.first
        val candidates =
            kept ?: StationLogos.queries(name).flatMap { q ->
                runCatching { catalog.search(set.serverUrl, set.countryCode, q) }.getOrDefault(emptyList())
            }
        return WebCatalog.matchFm(name, candidates, quality)?.toWebStation()
    }

    /** "online" follows the network that has a validated internet connection (offer of the FM stations' streams). */
    private fun watchNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb =
            object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(
                    n: Network,
                    caps: NetworkCapabilities,
                ) {
                    val ok = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    val was = state.value.online
                    _state.update { it.copy(online = ok) }
                    // Back online while a stream waits to reconnect (tunnel, no coverage): at once.
                    if (ok && !was) scope.launch { web.retryNow() }
                }

                override fun onLost(n: Network) {
                    _state.update { it.copy(online = false) }
                }
            }
        try {
            cm.registerDefaultNetworkCallback(cb)
            network = cb
        } catch (e: Exception) {
            Log.w(TAG, "network callback: ${e.message}")
        }
    }

    private fun userAgent(): String {
        val version =
            try {
                packageManager.getPackageInfo(packageName, 0).versionName
            } catch (_: Exception) {
                null
            }
        return "LibreHU-FM/${version ?: "dev"}"
    }

    // --- Chip ----------------------------------------------------------------------------------------------------

    private fun powerOn() =
        chip.execute {
            if (tuner.loadError != null) return@execute
            if (standby) {
                resumeFromStandby()
                return@execute
            }
            if (state.value.poweredOn) return@execute
            setBusy(true)
            // The head unit may be reached asynchronously: know whether it switches the radio's input before starting.
            bridge.awaitReady(BRIDGE_READY_MS)
            if (audio.external != bridge.externalRadioAudio) {
                audio.external = bridge.externalRadioAudio
                _state.update { it.copy(externalAudio = audio.external) }
            }
            // The TEF668x tuner's sound is an analog input only the head unit can switch: without that, silence.
            if ((tuner as? BroadcastRadioTuner)?.isTef668x == true && !audio.external) {
                fail(getString(R.string.error_radio_source, "LibreHU-service with the FYT profile is needed"))
                return@execute
            }
            if (!bridge.managesAudioFocus && !requestFocus()) {
                fail(getString(R.string.error_focus))
                return@execute
            }
            // External input (FYT): take it first, muted, so nothing else is heard switching over.
            if (audio.external) {
                bridge.claimRadioSource()?.let { reason ->
                    abandonFocus()
                    fail(getString(R.string.error_radio_source, reason))
                    return@execute
                }
            }
            val mode = settings.value.audioMode
            audio.preparePatch(mode)
            if (!deviceOpen) deviceOpen = tuner.openDev()
            val freq = state.value.frequency
            var powered = deviceOpen && tuner.powerUp(Band.mhz(freq))
            if (deviceOpen && !powered) {
                // The combo chip's FM function may not be up yet (WMT): close, wait, open again and retry once.
                Log.w(TAG, "powerUp failed, retrying")
                tuner.closeDev()
                Thread.sleep(POWER_UP_RETRY_MS)
                deviceOpen = tuner.openDev()
                powered = deviceOpen && tuner.powerUp(Band.mhz(freq))
            }
            if (!powered) {
                val opened = deviceOpen
                if (opened) tuner.closeDev()
                deviceOpen = false
                audio.stop()
                abandonFocus()
                // Gives the external input back (onRadioOff releases the claim).
                if (audio.external) bridge.onRadioOff()
                fail(getString(if (opened) R.string.error_power_up else R.string.error_open))
                return@execute
            }
            bridge.onRadioOn()
            tuner.setRds(settings.value.rds)
            // Tune once powered, like Jancar (powerUp in 100 kHz units, tune in 10 kHz units on the AC8257).
            tuner.tune(Band.mhz(freq))
            tuner.setMute(false)
            if (audio.external) bridge.setRadioMuted(false)
            suspended = false
            // The chip starts in stereo.
            monoSet = false
            applyReception()
            audio.start(mode)
            _state.update { it.copy(poweredOn = true, busy = false, error = "", audioPath = audio.path) }
            startRds()
            // The render thread reports a missing capture permission asynchronously.
            Thread.sleep(500)
            if (audio.lastError.isNotEmpty()) _state.update { it.copy(error = audio.lastError) }
        }

    /**
     * Pause, or another source took the audio focus. With the traffic announcements on and a station that has them
     * (TP), the chip stays on in standby for the announcements; otherwise it goes off.
     */
    private fun powerOff(keepTa: Boolean = true) =
        chip.execute {
            if (!state.value.poweredOn) return@execute
            if (keepTa && taStandbyAllowed()) enterStandby() else powerDownChip()
        }

    /** Chip off, the radio playing or in standby (chip thread). */
    private fun powerDownChip() {
        if (state.value.announcing) endAnnouncement()
        stopRds()
        audio.stop()
        // Head unit first (INTERFACES.md order: release the source, then the chip), so its input switches away from
        // the tuner before the tuner goes quiet.
        bridge.onRadioOff()
        tuner.setRds(false)
        tuner.powerDown(0)
        if (deviceOpen) {
            tuner.closeDev()
            deviceOpen = false
        }
        clearFmPreStop()
        abandonFocus()
        standby = false
        suspended = false
        _state.update {
            it.copy(
                poweredOn = false,
                standby = false,
                announcing = false,
                busy = false,
                audioPath = FmAudio.Path.NONE,
                rssi = null,
                sourceMuted = false,
                stereo = false,
                alarm = false,
            )
        }
        scope.launch {
            cancelAlarm()
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
    }

    // --- Traffic announcements (TA) ------------------------------------------------------------------------------

    /**
     * Standby only on a traffic programme (TP), with RDS, and not when the head unit arbitrates the audio focus
     * (ivi-services: the radio cannot take the focus back for an announcement).
     */
    private fun taStandbyAllowed(): Boolean {
        val s = settings.value
        return s.trafficAnnouncements && s.rds && state.value.tp && !bridge.managesAudioFocus && rdsThread != null
    }

    /** Another source plays: sound off and focus given back; chip, RDS and antenna kept (chip thread). */
    private fun enterStandby() {
        audio.stop()
        muteRadio(true)
        abandonFocus()
        standby = true
        _state.update { it.copy(poweredOn = false, standby = true, busy = false, audioPath = FmAudio.Path.NONE) }
        Log.i(TAG, "traffic announcements: standby on ${Band.format(state.value.frequency)}")
    }

    /** Play pressed during the standby: the radio plays again without powering the chip up (chip thread). */
    private fun resumeFromStandby() {
        if (state.value.announcing) endAnnouncement()
        if (!bridge.managesAudioFocus && !requestFocus()) {
            fail(getString(R.string.error_focus))
            return
        }
        standby = false
        muteRadio(false)
        audio.start(settings.value.audioMode)
        _state.update { it.copy(poweredOn = true, standby = false, error = "", audioPath = audio.path) }
    }

    /**
     * TA flag of the station (TP and TA: an announcement on air). In standby the radio takes a transient audio focus
     * (the other app pauses) and plays; while the radio plays ducked, its volume goes back to full (chip thread).
     */
    private fun trafficAnnouncement(on: Boolean) {
        if (!on) {
            taBlocked = false
            if (state.value.announcing) endAnnouncement()
            return
        }
        if (!settings.value.trafficAnnouncements || state.value.announcing || taBlocked) return
        if (standby) {
            if (!requestTaFocus()) return
            muteRadio(false)
            audio.start(settings.value.audioMode)
        } else if (state.value.poweredOn) {
            taVolume = audio.volume
            audio.volume = 1f
        } else {
            return
        }
        announceSince = SystemClock.elapsedRealtime()
        _state.update { it.copy(announcing = true, audioPath = audio.path) }
        Log.i(TAG, "traffic announcement on ${state.value.title}")
        // A TA flag stuck on (some stations): the announcement ends after TA_MAX_MS, until the flag drops.
        scope.launch {
            delay(TA_MAX_MS)
            chip.execute {
                if (state.value.announcing && SystemClock.elapsedRealtime() - announceSince >= TA_MAX_MS) {
                    Log.w(TAG, "traffic announcement longer than ${TA_MAX_MS / 60_000} min: ended")
                    taBlocked = true
                    endAnnouncement()
                }
            }
        }
    }

    private fun endAnnouncement() {
        if (standby) {
            muteRadio(true)
            audio.stop()
            abandonTaFocus()
            _state.update { it.copy(announcing = false, audioPath = FmAudio.Path.NONE) }
        } else {
            taVolume?.let { audio.volume = it }
            taVolume = null
            _state.update { it.copy(announcing = false) }
        }
    }

    private val taFocusListener =
        AudioManager.OnAudioFocusChangeListener { change ->
            if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                chip.execute { if (standby && state.value.announcing) endAnnouncement() }
            }
        }

    private fun requestTaFocus(): Boolean {
        val req =
            AudioFocusRequest
                .Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(
                    AudioAttributes
                        .Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                ).setOnAudioFocusChangeListener(taFocusListener)
                .build()
        taFocus = req
        return audioManager.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonTaFocus() {
        taFocus?.let { audioManager.abandonAudioFocusRequest(it) }
        taFocus = null
    }

    // --- Reception, clock, alarm ---------------------------------------------------------------------------------

    /** Forced mono and seek / scan threshold of the settings, after each power-up and change (chip thread). */
    private fun applyReception() {
        val s = settings.value
        val monoOk = if (s.forceMono || monoSet) tuner.setForceMono(s.forceMono) else true
        monoSet = s.forceMono && monoOk
        if (s.localSearch || searchSet) {
            tuner.setSearchThreshold(if (s.localSearch) FmTuner.SEARCH_LOCAL else FmTuner.SEARCH_DX)
            searchSet = s.localSearch
        }
        _state.update { it.copy(monoUnsupported = s.forceMono && !monoOk) }
    }

    /**
     * RDS clock time (group 4A, once a minute): the head unit's clock is set when it is more than a minute off, after
     * two clock times one minute apart (a corrupted group is not taken). RDS thread.
     */
    private fun clockTime(ct: IntArray) {
        if (ct.size < 5) return
        val (y, mo, d, h, mi) = ct
        if (y !in 2024..2099 || mo !in 1..12 || d !in 1..31 || h !in 0..23 || mi !in 0..59) return
        val utc =
            Calendar
                .getInstance(TimeZone.getTimeZone("UTC"))
                .apply {
                    clear()
                    set(y, mo - 1, d, h, mi, 0)
                }.timeInMillis
        val at = SystemClock.elapsedRealtime()
        val consistent = lastClock != 0L && abs((utc - lastClock) - (at - lastClockAt)) < CLOCK_TOLERANCE_MS
        lastClock = utc
        lastClockAt = at
        if (!consistent) return
        val off = utc - System.currentTimeMillis()
        if (abs(off) < CLOCK_MAX_OFFSET_MS) return
        if (setClock(utc)) Log.i(TAG, "clock set from the RDS of ${state.value.title}: ${off / 1000} s")
    }

    /** AlarmManager.setTime with SET_TIME (privileged install), else `date` as root and TIME_SET for the apps. */
    private fun setClock(utc: Long): Boolean {
        try {
            getSystemService(AlarmManager::class.java).setTime(utc)
            return true
        } catch (_: SecurityException) {
        }
        val stamp = SimpleDateFormat("MMddHHmmyyyy.ss", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(utc))
        return try {
            val p =
                ProcessBuilder(*Su.argv("date -u $stamp && am broadcast -a android.intent.action.TIME_SET"))
                    .redirectErrorStream(true)
                    .start()
            p.inputStream.readBytes()
            p.waitFor() == 0
        } catch (e: Exception) {
            Log.w(TAG, "clock not set: ${e.message}")
            false
        }
    }

    /** Programme type 31 on air: a heads-up notification (alarm / emergency). */
    private fun showAlarm(s: RadioState) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(ALERT_CHANNEL_ID, getString(R.string.notif_alerts), NotificationManager.IMPORTANCE_HIGH),
        )
        val station = s.title.ifBlank { "FM ${Band.format(s.frequency)}" }
        nm.notify(
            ALERT_NOTIFICATION_ID,
            Notification
                .Builder(this, ALERT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_radio)
                .setContentTitle(getString(R.string.alarm_title, station))
                .setContentText(s.nowPlaying.ifBlank { getString(R.string.alarm_text) })
                .setCategory(Notification.CATEGORY_ALARM)
                .setContentIntent(session.controller.sessionActivity)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setAutoCancel(true)
                .build(),
        )
    }

    private fun cancelAlarm() = getSystemService(NotificationManager::class.java).cancel(ALERT_NOTIFICATION_ID)

    /**
     * MediaTek's audio policy mutes the media strategy of the primary output on `AudioFmPreStop=1` ("mute for FM app
     * with Handle 13" in the logcat): every app goes silent, phone calls aside, until `AudioFmPreStop=0`. Jancar's radio
     * only ever sends 0 (FmService.onDestroy); the mute may have been counted several times, so it is sent a few times
     * (a 0 without a pending mute does nothing).
     */
    private fun clearFmPreStop() {
        // MediaTek audio HAL parameter: meaningless to another platform's HAL.
        if (tuner !== MtkTuner) return
        repeat(FM_PRESTOP_CLEARS) { audioManager.setParameters("AudioFmPreStop=0") }
    }

    /**
     * MediaTek's FM driver mutes the chip while it tunes, seeks or scans and leaves it muted: AOSP's FmService calls
     * setMute(false) after each tune, otherwise the radio stays silent until a power cycle (pause / play). Not while
     * the audio is ducked to nothing (focus loss mutes the chip on the hardware path).
     */
    private fun unmuteAfterTune() {
        if (audio.volume > 0f) muteRadio(false)
    }

    /** Mute the radio's sound where it is: the head unit's input (external) or the chip (chip thread). */
    private fun muteRadio(mute: Boolean) {
        if (audio.external) bridge.setRadioMuted(mute) else tuner.setMute(mute)
    }

    private fun tune(frequency: Int) =
        chip.execute {
            val f = Band.clamp(frequency)
            // Asleep (head unit suspended): only remember it; the resume tunes there and powers the tuner up.
            if ((state.value.poweredOn && !suspended) || standby) {
                if (!tuner.tune(Band.mhz(f))) Log.w(TAG, "tune $f failed")
                unmuteAfterTune()
            }
            setFrequency(f)
        }

    private fun seek(up: Boolean) =
        chip.execute {
            if (!state.value.poweredOn || suspended) return@execute
            setBusy(true)
            val found = tuner.seek(Band.mhz(state.value.frequency), up)
            val f = (found * 10).roundToInt()
            if (f in Band.MIN..Band.MAX) {
                tuner.tune(Band.mhz(f))
                setFrequency(f)
            }
            unmuteAfterTune()
            setBusy(false)
        }

    private fun scan() =
        chip.execute {
            if (!state.value.poweredOn || suspended) return@execute
            _state.update { it.copy(scanning = true) }
            tuner.setRds(false)
            val found = tuner.autoScan()
            tuner.setRds(settings.value.rds)
            val stations =
                found
                    ?.map { it.toInt() }
                    ?.filter { it in Band.MIN..Band.MAX }
                    ?.distinct()
                    ?.map { Station(it) }
                    .orEmpty()
            if (stations.isNotEmpty()) store.stations = stations
            val target = stations.firstOrNull()?.frequency ?: state.value.frequency
            tuner.tune(Band.mhz(target))
            unmuteAfterTune()
            _state.update { it.copy(scanning = false, stations = stations.ifEmpty { it.stations }) }
            setFrequency(target)
        }

    /** Next / previous preset, or seek when there is none; next / previous internet station on the internet. */
    private fun next(forward: Boolean) {
        val s = state.value
        if (s.source == Source.WEB) {
            nextWeb(forward)
            return
        }
        if (s.source == Source.DAB) {
            // Next / previous favourite (all the stations without favourites), as in DABplay+.
            if (!s.dabWanted || s.dabStations.isEmpty()) {
                playDab(s.dab?.key)
            } else {
                dab.wanted = true
                dab.engine.skip(if (forward) 1 else -1)
            }
            return
        }
        if (!s.poweredOn) {
            powerOn()
            return
        }
        val list =
            s.presets
                .ifEmpty { s.stations }
                .map { it.frequency }
                .sorted()
        if (list.isEmpty()) {
            seek(forward)
            return
        }
        val target =
            if (forward) {
                list.firstOrNull { it > s.frequency } ?: list.first()
            } else {
                list.lastOrNull { it < s.frequency } ?: list.last()
            }
        tune(target)
    }

    private fun togglePreset() {
        val s = state.value
        val presets =
            if (s.isPreset) {
                s.presets.filterNot { it.frequency == s.frequency }
            } else {
                (s.presets + Station(s.frequency, s.ps.trim())).sortedBy { it.frequency }
            }
        store.presets = presets
        _state.update { it.copy(presets = presets) }
    }

    private fun setFrequency(f: Int) {
        store.frequency = f
        _state.update {
            it.copy(frequency = f, ps = "", radioText = "", song = "", artist = "", callSign = "", pty = 0, tp = false, ta = false)
        }
    }

    /** Band, step, limits and de-emphasis of [r] for the native library (chip thread). */
    private fun applyRegion(r: Region) {
        if (tuner.loadError != null) return
        tuner.setRegion(r.chipBand, r.step, r.min, r.max, r.deemphasis75)
        Log.i(TAG, "band plan ${r.name}: ${Band.format(r.min)}-${Band.format(r.max)} MHz, step ${r.step * 100} kHz, " +
            "de-emphasis ${if (r.deemphasis75) 75 else 50} µs")
    }

    private fun setBusy(busy: Boolean) = _state.update { it.copy(busy = busy) }

    private fun fail(message: String) {
        Log.e(TAG, message)
        _state.update { it.copy(busy = false, error = message) }
    }

    // --- RDS -----------------------------------------------------------------------------------------------------

    private fun startRds() {
        if (!settings.value.rds || tuner.isRdsSupport() != 1) return
        var lastPs = ""
        // Last radiotext, one character per byte: the RT+ tags give positions in it.
        var rt = ""
        // Enhanced RadioText, rebuilt from the raw groups; preferred to the radiotext once the station sent one.
        val ert = Ert()
        var ertFrequency = state.value.frequency
        // Last TA and alarm states seen, to act on their changes only.
        var traffic = false
        var alarm = false
        rdsThread =
            Thread({
                while (rdsThread === Thread.currentThread()) {
                    val events = tuner.readRds().toInt()
                    val set = settings.value
                    if (state.value.frequency != ertFrequency) {
                        ert.reset()
                        ertFrequency = state.value.frequency
                    }
                    if (events and FmTuner.RDS_EVENT_PROGRAMNAME != 0) {
                        val ps = tuner.getPs()?.let { RdsText.clean(RdsText.decode(it)) }.orEmpty()
                        _state.update { it.copy(ps = ps) }
                        // Same name twice in a row: not a half-received or scrolling one.
                        if (set.rdsPresetNames && ps.isNotBlank() && ps == lastPs) namePreset(ps)
                        lastPs = ps
                    }
                    if ((set.radioText || set.rtPlus) && events and FmTuner.RDS_EVENT_LAST_RADIOTEXT != 0) {
                        tuner.getLrText()?.let(RdsText::decode)?.let { text ->
                            // A new text: the tags received for the last one do not fit it, wait for its own.
                            if (text != rt) _state.update { it.copy(song = "", artist = "") }
                            rt = text
                            if (set.radioText && ert.text.isEmpty()) _state.update { it.copy(radioText = RdsText.clean(text)) }
                        }
                    }
                    if (set.radioText || set.rtPlus) {
                        tuner.readRdsGroups()?.let { groups ->
                            if (ert.feed(groups)) {
                                if (set.radioText && ert.text.isNotBlank()) _state.update { it.copy(radioText = ert.text) }
                                // eRT+: artist and title tagged in the eRT, preferred to those of the RT+.
                                if (set.rtPlus && (ert.title.isNotEmpty() || ert.artist.isNotEmpty())) {
                                    _state.update { it.copy(song = ert.title, artist = ert.artist) }
                                    heard(ert.title, ert.artist)
                                }
                            }
                        }
                    }
                    // RT+ (tags given by the driver once the radiotext is stable): artist and title of the song.
                    val ertPlus = ert.title.isNotEmpty() || ert.artist.isNotEmpty()
                    if (set.rtPlus && !ertPlus && events and FmTuner.RDS_EVENT_RTP_TAG != 0) {
                        val item = tuner.getRtPlus()?.let { RdsText.rtPlus(rt, it) }
                        _state.update { it.copy(song = item?.first.orEmpty(), artist = item?.second.orEmpty()) }
                        if (item != null) heard(item.first, item.second)
                    }
                    if (set.rdsClock && events and FmTuner.RDS_EVENT_UTCDATETIME != 0) {
                        tuner.getClockTime()?.let(::clockTime)
                    }
                    val infoEvents =
                        FmTuner.RDS_EVENT_FLAGS or FmTuner.RDS_EVENT_PI_CODE or FmTuner.RDS_EVENT_PTY_CODE or
                            FmTuner.RDS_EVENT_PROGRAMNAME
                    if (events and infoEvents != 0) {
                        tuner.getRdsInfo()?.takeIf { it.size >= 4 }?.let { info ->
                            // US stations: call letters from the PI code (RBDS, NRSC-4-B annex D).
                            val call = if (Rbds.appliesTo(set.countryCode)) Rbds.callSign(info[0]) else ""
                            // PTY 31: alarm (RDS) / emergency (RBDS), whatever the PTY display setting.
                            val nowAlarm = info[1] == PTY_ALARM
                            _state.update {
                                it.copy(
                                    callSign = call,
                                    pty = if (set.pty) info[1].coerceIn(0, 31) else 0,
                                    tp = info[2] != 0,
                                    ta = info[3] != 0,
                                    alarm = nowAlarm,
                                )
                            }
                            if (nowAlarm != alarm) {
                                alarm = nowAlarm
                                val st = state.value
                                scope.launch { if (nowAlarm) showAlarm(st) else cancelAlarm() }
                            }
                            // Traffic announcement: TP and TA together.
                            val nowTraffic = info[2] != 0 && info[3] != 0
                            if (nowTraffic != traffic) {
                                traffic = nowTraffic
                                chip.execute { trafficAnnouncement(nowTraffic) }
                            }
                        }
                    }
                    if (set.af && events and FmTuner.RDS_EVENT_AF != 0) followAf()
                    try {
                        Thread.sleep(RDS_POLL_MS)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }, "fm-rds").apply { start() }
    }

    /** Signal too weak: the chip tries the RDS alternative frequencies and keeps the best one. */
    private fun followAf() =
        chip.execute {
            if (!state.value.poweredOn) return@execute
            val raw = tuner.activeAf().toInt() and 0xFFFF
            val f = if (raw > Band.MAX * 2) raw / 10 else raw
            if (f in Band.MIN..Band.MAX && f != state.value.frequency) {
                Log.i(TAG, "RDS AF: ${state.value.frequency} -> $f")
                store.frequency = f
                // Same programme: name and logo stay.
                _state.update { it.copy(frequency = f) }
            }
        }

    /** A song tagged by the station (RT+ / eRT+): into the history of the titles heard. */
    private fun heard(
        title: String,
        artist: String,
    ) {
        val s = state.value
        TitleHistory.add(this, HeardTitle(System.currentTimeMillis(), s.frequency, s.title, artist, title))
    }

    /** Names the current favourite with the RDS name when it has none. */
    private fun namePreset(ps: String) {
        val s = state.value
        if (s.presets.none { it.frequency == s.frequency && it.name.isBlank() }) return
        val presets = s.presets.map { if (it.frequency == s.frequency && it.name.isBlank()) it.copy(name = ps) else it }
        store.presets = presets
        _state.update { it.copy(presets = presets) }
    }

    private fun stopRds() {
        val t = rdsThread
        rdsThread = null
        t?.interrupt()
        t?.join(500)
    }

    // --- External radio input (head unit switches it: FYT UIS7862 with LibreHU-service) --------------------------

    private val radioSourceListener =
        object : HeadUnitBridge.RadioSourceListener {
            override fun onRadioSourceLost() {
                Log.i(TAG, "radio input taken by another source: radio stopped")
                powerOff(keepTa = false)
            }

            override fun onRadioSuspended() =
                chip.execute {
                    if (!state.value.poweredOn || suspended) return@execute
                    // Sleep: tuner off, claim and the session's state kept for the resume.
                    Log.i(TAG, "head unit asleep: tuner off")
                    stopRds()
                    tuner.powerDown(0)
                    suspended = true
                    _state.update { it.copy(rssi = null, stereo = false) }
                }

            override fun onRadioResumed() =
                chip.execute {
                    if (!suspended) return@execute
                    suspended = false
                    val f = state.value.frequency
                    Log.i(TAG, "head unit awake: back on ${Band.format(f)}")
                    if (!tuner.powerUp(Band.mhz(f))) {
                        // Off for good: the claim is released and play starts over.
                        powerDownChip()
                        fail(getString(R.string.error_power_up))
                        return@execute
                    }
                    bridge.setRadioMuted(false)
                    startRds()
                }

            override fun onRadioSourceError(reason: String) =
                chip.execute {
                    // The head unit cannot switch its input: say so, tuner off (no keep-alive), the claim kept so that
                    // a later resume or play can retry.
                    Log.w(TAG, "radio input error: $reason")
                    if (state.value.poweredOn && !suspended) {
                        stopRds()
                        tuner.powerDown(0)
                        suspended = true
                    }
                    fail(getString(R.string.error_radio_source, reason))
                }

            override fun onRadioSourceMuted(muted: Boolean) {
                _state.update { it.copy(sourceMuted = muted && it.poweredOn) }
            }
        }

    // --- Audio focus ---------------------------------------------------------------------------------------------

    private val focusListener =
        AudioManager.OnAudioFocusChangeListener { change ->
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> {
                    Log.i(TAG, "audio focus lost: radio stopped")
                    powerOff()
                }

                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    focusVolume(0f)
                }

                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    focusVolume(DUCK_VOLUME)
                }

                AudioManager.AUDIOFOCUS_GAIN -> {
                    focusVolume(1f)
                }
            }
        }

    /** Volume asked by the focus; during a traffic announcement it is the one given back after it. */
    private fun focusVolume(v: Float) {
        if (state.value.announcing && !standby) taVolume = v else audio.volume = v
    }

    private fun requestFocus(): Boolean {
        val req =
            AudioFocusRequest
                .Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes
                        .Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                ).setOnAudioFocusChangeListener(focusListener)
                .build()
        focusRequest = req
        return audioManager.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonFocus() {
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        focusRequest = null
    }

    // --- Media session, notification -----------------------------------------------------------------------------

    private val sessionCallback =
        object : MediaSession.Callback() {
            override fun onPlay() = play()

            override fun onPause() = pause()

            override fun onStop() {
                web.stop()
                powerOff(keepTa = false)
                chip.execute { if (standby) powerDownChip() }
            }

            override fun onSkipToNext() = next(true)

            override fun onSkipToPrevious() = next(false)
        }

    /** Station name for the session and the notification, with a fallback per source. */
    private fun shownName(s: RadioState): String =
        s.shownTitle.ifBlank {
            when (s.source) {
                Source.WEB -> getString(R.string.web_radio)
                Source.DAB -> getString(R.string.dab_radio)
                Source.FM -> "FM ${Band.format(s.frequency)}"
            }
        }

    private fun shownLine(s: RadioState): String =
        s.shownNowPlaying.ifBlank {
            when (s.source) {
                Source.WEB -> webLine(s)
                Source.DAB -> dabLine(this, s)
                Source.FM -> "FM ${Band.format(s.frequency)} MHz"
            }
        }

    /** Internet station without a song title: its state (connection, reconnection) or the stream's audio. */
    private fun webLine(s: RadioState): String =
        when {
            s.webRetrying -> getString(R.string.web_reconnecting)
            s.webBuffering -> getString(R.string.web_connecting)
            else -> listOf(s.webCodec, if (s.webBitrate > 0) "${s.webBitrate} kbit/s" else "").filter { it.isNotBlank() }
                .joinToString(" ").ifBlank { getString(R.string.web_radio) }
        }

    private fun updateSession(s: RadioState) {
        session.setMetadata(
            MediaMetadata
                .Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, shownName(s))
                .putString(MediaMetadata.METADATA_KEY_ARTIST, shownLine(s))
                .putString(MediaMetadata.METADATA_KEY_ALBUM, getString(R.string.app_name))
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, s.shownLogo)
                .putBitmap(MediaMetadata.METADATA_KEY_ART, s.shownLogo)
                .build(),
        )
        session.setPlaybackState(
            PlaybackState
                .Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_STOP,
                ).setState(
                    if (s.playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                    1f,
                ).build(),
        )
        session.isActive = s.playing
    }

    private fun buildNotification(s: RadioState): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW),
        )

        fun action(
            icon: Int,
            title: Int,
            act: String,
        ) = Notification.Action
            .Builder(
                android.graphics.drawable.Icon
                    .createWithResource(this, icon),
                getString(title),
                servicePending(this, act),
            ).build()
        return Notification
            .Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_radio)
            .setContentTitle(
                when {
                    s.announcing -> getString(R.string.ta_announcing)
                    s.standby -> getString(R.string.ta_standby)
                    else -> shownName(s)
                },
            ).setContentText(
                if (s.standby && !s.announcing) {
                    s.title.ifBlank { "FM ${Band.format(s.frequency)}" }
                } else {
                    shownLine(s)
                },
            )
            .setLargeIcon(s.shownLogo)
            .setContentIntent(session.controller.sessionActivity)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(action(R.drawable.ic_skip_previous, R.string.previous, ACTION_PREVIOUS))
            .addAction(
                if (s.playing) {
                    action(R.drawable.ic_pause, R.string.pause, ACTION_PAUSE)
                } else {
                    action(R.drawable.ic_play, R.string.play, ACTION_PLAY)
                },
            ).addAction(action(R.drawable.ic_skip_next, R.string.next, ACTION_NEXT))
            .apply { if (s.standby) addAction(action(R.drawable.ic_pause, R.string.ta_stop, ACTION_STOP_STANDBY)) }
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1, 2))
            .build()
    }

    private fun startForegroundCompat(s: RadioState) {
        val n = buildNotification(s)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    private fun notify(s: RadioState) = getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(s))

    companion object {
        private const val TAG = "LibreHU-FM"
        private const val POWER_UP_RETRY_MS = 600L

        /** Longest wait for the head-unit bridge (a bound service) before the first power-up. */
        private const val BRIDGE_READY_MS = 2_000L
        private const val CHANNEL_ID = "radio"
        private const val NOTIFICATION_ID = 1
        private const val RDS_POLL_MS = 200L
        private const val DUCK_VOLUME = 0.3f
        private const val LOGO_NAME_STABLE_MS = 3000L
        private const val FM_PRESTOP_CLEARS = 8
        private const val SIGNAL_POLL_MS = 1000L
        private const val TA_MAX_MS = 10 * 60_000L
        private const val CLOCK_TOLERANCE_MS = 30_000L
        private const val CLOCK_MAX_OFFSET_MS = 60_000L
        private const val PTY_ALARM = 31
        private const val ALERT_CHANNEL_ID = "alerts"
        private const val ALERT_NOTIFICATION_ID = 2

        const val ACTION_PLAY = "org.librehu.fm.PLAY"
        const val ACTION_PAUSE = "org.librehu.fm.PAUSE"
        const val ACTION_TOGGLE = "org.librehu.fm.TOGGLE"
        const val ACTION_NEXT = "org.librehu.fm.NEXT"
        const val ACTION_PREVIOUS = "org.librehu.fm.PREVIOUS"
        const val ACTION_SEEK_UP = "org.librehu.fm.SEEK_UP"
        const val ACTION_SEEK_DOWN = "org.librehu.fm.SEEK_DOWN"
        const val ACTION_STEP_UP = "org.librehu.fm.STEP_UP"
        const val ACTION_STEP_DOWN = "org.librehu.fm.STEP_DOWN"
        const val ACTION_TUNE = "org.librehu.fm.TUNE"
        const val ACTION_SCAN = "org.librehu.fm.SCAN"
        const val ACTION_STOP_SCAN = "org.librehu.fm.STOP_SCAN"
        const val ACTION_TOGGLE_PRESET = "org.librehu.fm.TOGGLE_PRESET"
        const val ACTION_STOP_STANDBY = "org.librehu.fm.STOP_STANDBY"
        const val EXTRA_FREQUENCY = "frequency"

        /** Plays the internet station [EXTRA_STATION] (its id; the last one played without it). */
        const val ACTION_PLAY_WEB = "org.librehu.fm.PLAY_WEB"

        /** Back to FM (the internet stream stops). */
        const val ACTION_PLAY_FM = "org.librehu.fm.PLAY_FM"
        const val ACTION_PLAY_DAB = "org.librehu.fm.PLAY_DAB"
        const val ACTION_DAB_SCAN = "org.librehu.fm.DAB_SCAN"
        const val ACTION_DAB_FAVOURITE = "org.librehu.fm.DAB_FAVOURITE"
        const val EXTRA_STATION = "station"
        const val EXTRA_STATION_JSON = "station_json"
        const val EXTRA_FROM_FM = "from_fm"

        /** Codec label from a MIME type ("audio/mp4a-latm" -> "AAC"). */
        fun codecLabel(mime: String): String =
            when (mime.lowercase(Locale.ROOT)) {
                "" -> ""
                "audio/mpeg", "audio/mpeg-l2", "audio/mpeg-l1" -> "MP3"
                "audio/mp4a-latm", "audio/aac" -> "AAC"
                "audio/opus" -> "Opus"
                "audio/vorbis" -> "Vorbis"
                "audio/flac" -> "FLAC"
                else -> mime.substringAfter('/').uppercase(Locale.ROOT)
            }

        /** Internet stations added (by hand or from a playlist file): kept, shown at once. Same process as the UI. */
        fun addWebStations(
            context: Context,
            added: List<WebStation>,
        ) {
            if (added.isEmpty()) return
            val store = RadioStore(context)
            val known = store.webStations
            val list = known + added.filter { a -> known.none { it.url == a.url } }
            store.webStations = list
            _state.update { it.copy(webStations = list, web = it.web ?: list.firstOrNull()) }
        }

        fun removeWebStation(
            context: Context,
            id: String,
        ) {
            val store = RadioStore(context)
            val list = store.webStations.filterNot { it.id == id }
            store.webStations = list
            Thread({ WebLogos.forget(context.applicationContext, id) }, "web-logo").start()
            _state.update { it.copy(webStations = list, web = if (it.web?.id == id && !it.webWanted) list.firstOrNull() else it.web) }
        }

        fun playWeb(
            context: Context,
            id: String,
        ) {
            context.startForegroundService(Intent(context, FmService::class.java).setAction(ACTION_PLAY_WEB).putExtra(EXTRA_STATION, id))
        }

        /** Plays a station that may not be saved (catalogue, offer of an FM station's stream from [fromFm]). */
        /** Plays the DAB station [key] (null: the last one played). */
        fun playDab(
            context: Context,
            key: String?,
        ) {
            context.startForegroundService(Intent(context, FmService::class.java).setAction(ACTION_PLAY_DAB).putExtra(EXTRA_STATION, key))
        }

        fun playWebStation(
            context: Context,
            st: WebStation,
            fromFm: Int = 0,
        ) {
            context.startForegroundService(
                Intent(context, FmService::class.java)
                    .setAction(ACTION_PLAY_WEB)
                    .putExtra(EXTRA_STATION, st.id)
                    .putExtra(EXTRA_STATION_JSON, st.toJson().toString())
                    .putExtra(EXTRA_FROM_FM, fromFm),
            )
        }

        private val _state = MutableStateFlow(RadioState())

        /** Radio state, shared with the activity and the widget (same process). */
        val state: StateFlow<RadioState> = _state.asStateFlow()

        fun send(
            context: Context,
            action: String,
            frequency: Int? = null,
        ) {
            val i = Intent(context, FmService::class.java).setAction(action)
            if (frequency != null) i.putExtra(EXTRA_FREQUENCY, frequency)
            context.startForegroundService(i)
        }

        fun servicePending(
            context: Context,
            action: String,
        ): PendingIntent =
            PendingIntent.getForegroundService(
                context,
                action.hashCode(),
                Intent(context, FmService::class.java).setAction(action),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
    }
}
