package org.librehu.fm.bridge

import android.content.Context
import android.content.Intent
import org.librehu.fm.AudioMode
import org.librehu.fm.Band
import org.librehu.fm.FmService
import org.librehu.fm.LogoLibrary
import org.librehu.fm.R
import org.librehu.fm.RadioSettings
import org.librehu.fm.Region
import org.librehu.fm.Source
import org.librehu.fm.StationLogos
import org.librehu.fm.WebQuality
import org.librehu.fm.dab.DabStatus
import org.librehu.fm.headunit.switchesAntenna

/**
 * The radio for LibreHU's phone app (through LibreHU-service's bridge, [BridgeKitProvider]): the radio itself (on /
 * off, frequency, stations, seek, scan) and every setting (RDS, audio path, internet radio, station logos). Same labels and same
 * settings as the app's screens.
 */
class BridgeProvider : BridgeKitProvider() {
    override fun pages(context: Context): List<KitPage> {
        RadioSettings.get(context) // loads the band plan used by the frequency slider
        return listOf(radio(context), settings(context))
    }

    private fun send(
        c: Context,
        action: String,
        extra: Intent.() -> Unit = {},
    ) {
        runCatching { c.startForegroundService(Intent(c, FmService::class.java).setAction(action).apply(extra)) }
    }

    private fun radio(c: Context): KitPage {
        val r = FmService.state.value
        return page(c, "radio", c.getString(R.string.app_name), "radio") {
            // The source played last (FM or internet) plays and pauses; the choice below switches it.
            switch("on", s(R.string.play), r.playing) { on -> send(c, if (on) FmService.ACTION_PLAY else FmService.ACTION_PAUSE) }
            choice(
                "source",
                s(R.string.web_source),
                r.source.name,
                listOf(Source.FM.name to s(R.string.source_fm), Source.WEB.name to s(R.string.web_radio)) +
                    (if (r.dabStations.isNotEmpty() || r.dabStatus != DabStatus.NO_DONGLE) listOf(Source.DAB.name to s(R.string.dab_radio)) else emptyList()),
            ) { v ->
                when (v) {
                    Source.FM.name -> send(c, FmService.ACTION_PLAY_FM)
                    Source.DAB.name -> send(c, FmService.ACTION_PLAY_DAB)
                    else -> send(c, FmService.ACTION_PLAY_WEB)
                }
            }
            if (r.dabStations.isNotEmpty()) {
                choice(
                    "dab_station",
                    s(R.string.dab_radio),
                    r.dab?.key.orEmpty(),
                    r.dabStations.map { it.key to it.name },
                ) { key -> send(c, FmService.ACTION_PLAY_DAB) { putExtra(FmService.EXTRA_STATION, key) } }
                button("dab_scan", s(R.string.dab_scan), confirm = true) { send(c, FmService.ACTION_DAB_SCAN) }
            }
            if (r.webStations.isNotEmpty()) {
                choice(
                    "web_station",
                    s(R.string.web_stations),
                    r.web?.id.orEmpty(),
                    r.webStations.map { it.id to it.name },
                ) { id -> send(c, FmService.ACTION_PLAY_WEB) { putExtra(FmService.EXTRA_STATION, id) } }
            }
            slider("frequency", "MHz", r.frequency, Band.MIN, Band.MAX, Band.STEP, display = { Band.format(it) }) { f ->
                send(c, FmService.ACTION_TUNE) { putExtra(FmService.EXTRA_FREQUENCY, f) }
            }
            button("previous", s(R.string.previous)) { send(c, FmService.ACTION_PREVIOUS) }
            button("next", s(R.string.next)) { send(c, FmService.ACTION_NEXT) }
            button("seek_down", s(R.string.seek_down)) { send(c, FmService.ACTION_SEEK_DOWN) }
            button("seek_up", s(R.string.seek_up)) { send(c, FmService.ACTION_SEEK_UP) }
            button("scan", s(R.string.scan), confirm = true) { send(c, FmService.ACTION_SCAN) }
        }
    }

    private fun settings(c: Context): KitPage {
        val st = RadioSettings.get(c).value
        val update: ((org.librehu.fm.Settings) -> org.librehu.fm.Settings) -> Unit = { RadioSettings.update(c, it) }
        return page(c, "settings", c.getString(R.string.settings), "settings") {
            section(s(R.string.set_rds))
            switch("rds", s(R.string.set_rds_enable), st.rds, s(R.string.set_rds_hint)) { v -> update { it.copy(rds = v) } }
            if (st.rds) {
                switch("radio_text", s(R.string.set_radio_text), st.radioText) { v -> update { it.copy(radioText = v) } }
                switch("pty", s(R.string.set_pty), st.pty) { v -> update { it.copy(pty = v) } }
                switch("af", s(R.string.set_af), st.af, s(R.string.set_af_hint)) { v -> update { it.copy(af = v) } }
                switch("preset_names", s(R.string.set_preset_names), st.rdsPresetNames) { v -> update { it.copy(rdsPresetNames = v) } }
                switch("rt_plus", s(R.string.set_rt_plus), st.rtPlus, s(R.string.set_rt_plus_hint)) { v -> update { it.copy(rtPlus = v) } }
                switch("ta", s(R.string.set_ta), st.trafficAnnouncements, s(R.string.set_ta_hint)) { v ->
                    update { it.copy(trafficAnnouncements = v) }
                }
                switch("rds_clock", s(R.string.set_rds_clock), st.rdsClock, s(R.string.set_rds_clock_hint)) { v -> update { it.copy(rdsClock = v) } }
            }
            section(s(R.string.set_region))
            val regionName: (Region) -> String = {
                s(
                    when (it) {
                        Region.EUROPE -> R.string.set_region_europe
                        Region.AMERICAS -> R.string.set_region_americas
                        Region.BRAZIL -> R.string.set_region_brazil
                        Region.JAPAN -> R.string.set_region_japan
                    },
                )
            }
            choice(
                "region",
                s(R.string.set_region),
                st.region,
                listOf<Pair<Region?, String>>(
                    null to c.getString(R.string.set_region_auto, st.countryCode, regionName(Region.forCountry(st.countryCode))),
                ) + enumValues<Region>().map { it to regionName(it) },
                s(R.string.set_region_hint),
            ) { v -> update { it.copy(region = v) } }
            section(s(R.string.set_reception))
            switch("force_mono", s(R.string.set_force_mono), st.forceMono, s(R.string.set_force_mono_hint)) { v -> update { it.copy(forceMono = v) } }
            switch("local_search", s(R.string.set_local_search), st.localSearch, s(R.string.set_local_search_hint)) { v ->
                update { it.copy(localSearch = v) }
            }
            if (switchesAntenna(c) && !FmService.state.value.externalAudio) {
                switch("antenna_power", s(R.string.set_antenna_power), st.antennaPower, s(R.string.set_antenna_power_hint)) { v ->
                    update { it.copy(antennaPower = v) }
                }
            }
            // Hidden where the head unit switches the radio's input itself (no audio path to choose).
            if (!FmService.state.value.externalAudio) {
                section(s(R.string.set_audio))
                pick("audio_mode", s(R.string.set_audio), st.audioMode, s(R.string.set_audio_hint), label = {
                    s(
                        when (it) {
                            AudioMode.AUTO -> R.string.set_audio_auto
                            AudioMode.PATCH -> R.string.set_audio_patch
                            AudioMode.RENDER -> R.string.set_audio_render
                        },
                    )
                }) { v -> update { it.copy(audioMode = v) } }
            }
            section(s(R.string.set_web))
            pick("web_quality", s(R.string.set_web), st.webQuality, s(R.string.set_web_quality_hint), label = {
                s(if (it == WebQuality.BEST) R.string.set_web_best else R.string.set_web_eco)
            }) { v -> update { it.copy(webQuality = v) } }
            switch("web_suggest", s(R.string.set_web_suggest), st.webSuggest, s(R.string.set_web_suggest_hint)) { v ->
                update { it.copy(webSuggest = v) }
            }
            section(s(R.string.set_logos))
            switch("logos", s(R.string.set_logos_enable), st.logos, s(R.string.set_logos_hint)) { v -> update { it.copy(logos = v) } }
            switch("logos_offline", s(R.string.set_logos_offline), st.logosOffline, s(R.string.set_logos_offline_hint)) { v ->
                update { it.copy(logosOffline = v) }
            }
            text("server", s(R.string.set_server), st.logoServer, 200, s(R.string.set_server_auto)) { v -> update { it.copy(logoServer = v.trim()) } }
            text("country", s(R.string.set_country), st.country, 2) { v -> update { it.copy(country = v.trim().uppercase()) } }
            for (n in LogoLibrary.LIMITS) {
                button("library_$n", s(R.string.set_library_download) + " · " + if (n == 0) s(R.string.set_library_all) else c.getString(R.string.set_library_top, n)) {
                    LogoLibrary.download(c, n)
                }
            }
            button("library_delete", s(R.string.set_library_delete), confirm = true) { LogoLibrary.clear(c) }
            button("logos_cache", s(R.string.set_logos_clear_cache)) { StationLogos.clearCache(c) }
        }
    }
}
