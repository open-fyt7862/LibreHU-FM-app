package org.librehu.fm.tuner

/**
 * The RDS state a broadcastradio backend gets from the HAL's program info (already decoded by the HAL), turned into
 * the MediaTek-style answers [FmTuner] gives: which [FmTuner.RDS_EVENT_FLAGS]-style flags changed, and RT+ tags.
 * No Android types, so it is tested on the JVM.
 */
data class RdsSnapshot(
    val pi: Int = 0,
    val pty: Int = 0,
    val tp: Boolean = false,
    val ta: Boolean = false,
    val ps: String = "",
    val rt: String = "",
    val title: String = "",
    val artist: String = "",
    /** RDS clock as [FmTuner.getClockTime] gives it, or null. */
    val clock: IntArray? = null,
) {
    /** [PI, PTY, TP, TA], as [FmTuner.getRdsInfo]. */
    fun info() = intArrayOf(pi, pty, if (tp) 1 else 0, if (ta) 1 else 0)

    /**
     * RT+ tags for [title] and [artist] in [rt], as [FmTuner.getRtPlus] (toggle, running, then type, start and length
     * marker of two tags); null when neither is in the radiotext. The HAL gives the strings, not the positions, so
     * the positions are found again in the text.
     */
    fun rtPlusTags(): IntArray? {
        val t = tag(RTP_TITLE, title)
        val a = tag(RTP_ARTIST, artist)
        if (t == null && a == null) return null
        return intArrayOf(0, 1) + (t ?: EMPTY_TAG) + (a ?: EMPTY_TAG)
    }

    private fun tag(
        type: Int,
        text: String,
    ): IntArray? {
        if (text.isEmpty()) return null
        val start = rt.indexOf(text)
        return if (start < 0) null else intArrayOf(type, start, text.length - 1)
    }

    override fun equals(other: Any?) =
        other is RdsSnapshot && pi == other.pi && pty == other.pty && tp == other.tp && ta == other.ta &&
            ps == other.ps && rt == other.rt && title == other.title && artist == other.artist &&
            clock.contentEquals(other.clock)

    override fun hashCode() = listOf(pi, pty, tp, ta, ps, rt, title, artist, clock?.contentHashCode()).hashCode()

    companion object {
        // RT+ content types (IEC 62106): ITEM.TITLE and ITEM.ARTIST.
        const val RTP_TITLE = 1
        const val RTP_ARTIST = 4

        /** A tag the decoder skips: content type 0 (DUMMY_CLASS). */
        private val EMPTY_TAG = intArrayOf(0, 0, 0)

        /** The flags that changed from [old] to [new], as [FmTuner.readRds] returns them. */
        fun events(
            old: RdsSnapshot,
            new: RdsSnapshot,
        ): Int {
            var e = 0
            if (old.tp != new.tp || old.ta != new.ta) e = e or FmTuner.RDS_EVENT_FLAGS
            if (old.pi != new.pi) e = e or FmTuner.RDS_EVENT_PI_CODE
            if (old.pty != new.pty) e = e or FmTuner.RDS_EVENT_PTY_CODE
            if (old.ps != new.ps) e = e or FmTuner.RDS_EVENT_PROGRAMNAME
            if (old.rt != new.rt) e = e or FmTuner.RDS_EVENT_LAST_RADIOTEXT
            // A new radiotext that still carries the title (the service clears the song on a new text, and the tag
            // positions moved): the tags count as new too.
            if (old.title != new.title || old.artist != new.artist || (old.rt != new.rt && new.rtPlusTags() != null)) {
                e = e or FmTuner.RDS_EVENT_RTP_TAG
            }
            if (!old.clock.contentEquals(new.clock)) e = e or FmTuner.RDS_EVENT_UTCDATETIME
            return e
        }
    }
}
