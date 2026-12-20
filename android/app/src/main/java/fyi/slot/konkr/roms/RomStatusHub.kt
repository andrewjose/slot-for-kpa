package fyi.slot.konkr.roms

/** What the status bar's ROM Sync icon shows (40-app.md 2a). */
internal enum class RomIndicator { HIDDEN, DOWNLOADING, UPLOADING, PAUSED, FAILED }

/**
 * The ROM icon's state: pure functions of [RomLive] plus two hooks `RomUi` sets. The transfer thread writes
 * [RomLiveState]; the 100 ms status pulse reads one volatile copy, so nothing here does I/O.
 *
 * Rules: running -> a down arrow (download) or an up arrow (upload); paused by Andrew, for a game, or waiting for
 * Wi-Fi or the charger, or for the server (unreachable, or busy with a 409 retry) -> a pause bar, never the cross; idle -> hidden; a failure since the Transfers page was last
 * opened -> a cross whenever nothing is running. Hidden while no server is set up.
 */
internal object RomStatusHub {
    /** Set by RomUi: the live state of the transfer thread. */
    @Volatile var source: (() -> RomLive)? = null

    /** Set by RomUi: false while no Cloud Saves server is set up (nothing to show). */
    @Volatile var enabled: () -> Boolean = { false }

    fun indicatorOf(live: RomLive): RomIndicator = when (live.state) {
        RomRunState.RUNNING -> if (live.op == "push") RomIndicator.UPLOADING else RomIndicator.DOWNLOADING
        RomRunState.PAUSED, RomRunState.PLAYING, RomRunState.WAITING_WIFI, RomRunState.WAITING_CHARGE,
        RomRunState.OFFLINE, RomRunState.WAITING_SERVER ->
            if (live.failedSinceOpened) RomIndicator.FAILED else RomIndicator.PAUSED
        RomRunState.ERROR -> RomIndicator.FAILED
        RomRunState.IDLE -> if (live.failedSinceOpened) RomIndicator.FAILED else RomIndicator.HIDDEN
    }

    fun indicator(): RomIndicator {
        val src = source ?: return RomIndicator.HIDDEN
        if (!enabled()) return RomIndicator.HIDDEN
        return indicatorOf(src())
    }

    /** 0..4 lit segments of the download bar: 0 for no size yet, 4 when done. */
    fun barLevel(live: RomLive): Int {
        if (live.total <= 0L || live.done <= 0L) return 0
        val q = (live.done * 4L + live.total - 1L) / live.total
        return q.coerceIn(1L, 4L).toInt()
    }

    fun barLevel(): Int = source?.let { barLevel(it()) } ?: 0
}
