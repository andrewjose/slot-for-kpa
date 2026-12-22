package fyi.slot.konkr.roms

/** What the status bar's ROM Sync icon shows (40-app.md 2a; T6). CHECKING: a pass or a listing runs, nothing moves yet. */
internal enum class RomIndicator { HIDDEN, DOWNLOADING, UPLOADING, CHECKING, PAUSED, FAILED }

/**
 * The ROM icon's state: pure functions of [RomLive] plus two hooks `RomUi` sets. The transfer thread writes
 * [RomLiveState]; the 100 ms status pulse reads one volatile copy, so nothing here does I/O.
 *
 * Rules, first match wins: running -> a down arrow (download) or an up arrow (upload); a check of the server -> an
 * arrow with dots; a failure since the Transfers page was last opened, or a last check that got no list -> a cross;
 * paused by Andrew, for a game, or waiting for Wi-Fi or the charger, or for the server (unreachable, or busy with a
 * 409 retry), or transfers left that nothing works on now -> a pause bar; else hidden. Hidden while no server is set up.
 */
internal object RomStatusHub {
    /** Set by RomUi: the live state of the transfer thread. */
    @Volatile var source: (() -> RomLive)? = null

    /** Set by RomUi: false while no Cloud Saves server is set up (nothing to show). */
    @Volatile var enabled: () -> Boolean = { false }

    /** A pass or a listing of the ROM server runs. Set by whoever runs it. */
    @Volatile var checking: Boolean = false

    /** The queue and the last check, read once a second off the UI thread by the status bar. */
    @Volatile var work: RomWork = RomWork(RomWorkState.NONE)

    fun indicatorOf(live: RomLive, checking: Boolean = false, work: RomWork = RomWork(RomWorkState.NONE)): RomIndicator = when {
        live.state == RomRunState.RUNNING -> if (live.op == "push") RomIndicator.UPLOADING else RomIndicator.DOWNLOADING
        checking -> RomIndicator.CHECKING
        live.state == RomRunState.ERROR || live.failedSinceOpened || work.checkFailed -> RomIndicator.FAILED
        live.state != RomRunState.IDLE || work.open > 0 -> RomIndicator.PAUSED
        else -> RomIndicator.HIDDEN
    }

    fun indicator(): RomIndicator {
        val src = source ?: return RomIndicator.HIDDEN
        if (!enabled()) return RomIndicator.HIDDEN
        return indicatorOf(src(), checking, work)
    }

    /** 0..4 lit segments of the download bar: 0 for no size yet, 4 when done. */
    fun barLevel(live: RomLive): Int {
        if (live.total <= 0L || live.done <= 0L) return 0
        val q = (live.done * 4L + live.total - 1L) / live.total
        return q.coerceIn(1L, 4L).toInt()
    }

    fun barLevel(): Int = source?.let { barLevel(it()) } ?: 0
}
